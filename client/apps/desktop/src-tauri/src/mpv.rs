//! mpv 原画播放路径：外置窗口 + JSON IPC。
//!
//! ## 为什么是外部进程，不是 libmpv
//!
//! libmpv 要把 ffmpeg 全家编译进 Tauri，构建时间和包体都不可控；而本机 mpv
//! 已经带齐 HEVC/AV1/10-bit/AC3/DTS 的解码器。这里只负责把地址和自己的请求头
//! 交给它，播放在另一个进程里发生 —— 网页里**没有**嵌入画面，也不假装有。
//!
//! ## 为什么 URL 走 IPC 而不是拼进命令行
//!
//! URL 来自源站，可能带引号、空格、`--`、中文；只要进 shell 或命令行参数就有
//! 注入风险。这里用 `Command` 的**独立 argv** 起进程（不经过 shell），地址本身
//! 则通过 JSON IPC 的 `loadfile` 传，mpv 只把它当数据。
//!
//! ## 生命周期
//!
//! 一次 `mpv_open` 对应一个 mpv 进程和一个唯一 socket。关闭窗口（mpv 自己退出）
//! 由读线程把 running 置 false；应用退出 / 主窗口关闭由 `shutdown()` 统一回收，
//! 不把 mpv 和 socket 留在系统里。

use serde::Serialize;
use serde_json::{json, Value};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};

#[cfg(unix)]
use std::io::{BufRead, BufReader, Write};
#[cfg(unix)]
use std::os::unix::net::UnixStream;
#[cfg(unix)]
use std::process::{Child, Stdio};
#[cfg(unix)]
use std::time::{Duration, Instant};

const MAX_HEADERS: usize = 24;
const MAX_HEADER_NAME: usize = 64;
const MAX_HEADER_VALUE: usize = 2048;
const FORBIDDEN_HEADERS: [&str; 11] = [
    "host",
    "connection",
    "content-length",
    "content-type",
    "transfer-encoding",
    "range",
    "accept-encoding",
    "te",
    "upgrade",
    "proxy-authorization",
    "proxy-connection",
];

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// `mpv_available` 的返回：不可用时 `reason` 必须是用户能读懂的原因。
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MpvAvailability {
    pub available: bool,
    pub path: String,
    pub version: String,
    pub reason: String,
}

/// 播放器状态。前端只读这个快照，不直接碰 IPC。
#[derive(Debug, Clone, Default, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MpvStatus {
    pub running: bool,
    pub loaded: bool,
    pub paused: bool,
    pub idle: bool,
    pub ended: bool,
    pub time_pos: Option<f64>,
    pub duration: Option<f64>,
    pub volume: Option<f64>,
    pub media_title: Option<String>,
    pub url: Option<String>,
    pub error: Option<String>,
}

/// 探测本机 mpv。`MEOW_MPV` 是给测试/非标准安装位置用的显式覆盖。
pub fn available() -> MpvAvailability {
    let path = match resolve_mpv() {
        Ok(p) => p,
        Err(reason) => {
            return MpvAvailability {
                available: false,
                path: String::new(),
                version: String::new(),
                reason,
            }
        }
    };
    match Command::new(&path).arg("--version").output() {
        Ok(out) if out.status.success() => {
            let text = String::from_utf8_lossy(&out.stdout);
            let version = parse_version(&text);
            if version.is_empty() {
                return MpvAvailability {
                    available: false,
                    path: path.to_string_lossy().to_string(),
                    version: String::new(),
                    reason: "mpv --version 的输出无法识别".to_string(),
                };
            }
            MpvAvailability {
                available: true,
                path: path.to_string_lossy().to_string(),
                version,
                reason: String::new(),
            }
        }
        Ok(out) => MpvAvailability {
            available: false,
            path: path.to_string_lossy().to_string(),
            version: String::new(),
            reason: format!(
                "mpv --version 退出码 {}：{}",
                out.status.code().unwrap_or(-1),
                first_line(&String::from_utf8_lossy(&out.stderr))
            ),
        },
        Err(e) => MpvAvailability {
            available: false,
            path: path.to_string_lossy().to_string(),
            version: String::new(),
            reason: format!("mpv 无法执行：{e}"),
        },
    }
}

fn resolve_mpv() -> Result<PathBuf, String> {
    if let Some(raw) = std::env::var_os("MEOW_MPV") {
        let p = PathBuf::from(raw);
        if is_executable(&p) {
            return Ok(p);
        }
        return Err(format!("MEOW_MPV 指向的文件不可执行：{}", p.display()));
    }
    let Some(path) = std::env::var_os("PATH") else {
        return Err("PATH 为空，找不到 mpv".to_string());
    };
    for dir in std::env::split_paths(&path) {
        let cand = dir.join("mpv");
        if is_executable(&cand) {
            return Ok(cand);
        }
    }
    Err("未找到 mpv：请先安装（如 pacman -S mpv / apt install mpv）".to_string())
}

fn is_executable(path: &Path) -> bool {
    let Ok(meta) = std::fs::metadata(path) else {
        return false;
    };
    if !meta.is_file() {
        return false;
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        meta.permissions().mode() & 0o111 != 0
    }
    #[cfg(not(unix))]
    {
        true
    }
}

fn first_line(text: &str) -> String {
    text.lines().next().unwrap_or("").trim().to_string()
}

/// 从 `mpv v0.42.0 Copyright ...` 里取 `0.42.0`。
pub(crate) fn parse_version(text: &str) -> String {
    first_line(text)
        .split_whitespace()
        .find(|w| {
            w.strip_prefix('v')
                .and_then(|s| s.chars().next())
                .map(|c| c.is_ascii_digit())
                .unwrap_or(false)
        })
        .map(|w| w.trim_start_matches('v').to_string())
        .unwrap_or_default()
}

/// 把前端给的 header（对象 / JSON 字符串 / `Key: value` 行）收敛成安全的小列表。
///
/// 换行等于请求头注入，必须丢；`Range`/`Host` 这类由 mpv 自己决定，透传会把播放
/// 弄坏（与后端 `HeaderPass` 同一口径）。
pub(crate) fn normalize_headers(raw: Option<&Value>) -> Vec<(String, String)> {
    let mut out: Vec<(String, String)> = Vec::new();
    match raw {
        Some(Value::Object(map)) => {
            for (k, v) in map {
                if let Some(s) = v.as_str() {
                    push_header(&mut out, k, s);
                }
            }
        }
        Some(Value::String(text)) => {
            let text = text.trim();
            if text.is_empty() {
                return out;
            }
            if text.starts_with('{') {
                if let Ok(Value::Object(map)) = serde_json::from_str::<Value>(text) {
                    for (k, v) in map {
                        if let Some(s) = v.as_str() {
                            push_header(&mut out, &k, s);
                        }
                    }
                }
            } else {
                for line in text.split(['\r', '\n']) {
                    if let Some((k, v)) = line.split_once(':') {
                        push_header(&mut out, k, v);
                    }
                }
            }
        }
        _ => {}
    }
    out
}

fn push_header(out: &mut Vec<(String, String)>, name: &str, value: &str) {
    if out.len() >= MAX_HEADERS {
        return;
    }
    let name = name.trim();
    let value = value.trim();
    if name.is_empty() || name.len() > MAX_HEADER_NAME {
        return;
    }
    if value.is_empty() || value.len() > MAX_HEADER_VALUE {
        return;
    }
    if !name.chars().all(is_header_name_char) {
        return;
    }
    if value.chars().any(|c| c.is_control()) {
        return;
    }
    if FORBIDDEN_HEADERS.contains(&name.to_ascii_lowercase().as_str()) {
        return;
    }
    if let Some(existing) = out.iter_mut().find(|(k, _)| k.eq_ignore_ascii_case(name)) {
        existing.1 = value.to_string();
        return;
    }
    out.push((name.to_string(), value.to_string()));
}

fn is_header_name_char(c: char) -> bool {
    c.is_ascii_alphanumeric() || "!#$%&'*+-.^_`|~".contains(c)
}

/// 每个头单独一条 `-append`。mpv 的 string list 用逗号分隔，而 Cookie/Accept 的
/// 值里经常自带逗号；`-append` 不解释转义，正好避免把一条头拆成两条。
pub(crate) fn header_args(headers: &[(String, String)]) -> Vec<String> {
    headers
        .iter()
        .map(|(k, v)| format!("--http-header-fields-append={k}: {v}"))
        .collect()
}

pub(crate) fn start_arg(start_seconds: Option<f64>) -> Option<String> {
    let s = start_seconds?;
    if !s.is_finite() || s < 0.0 {
        return None;
    }
    Some(format!("--start={s:.3}"))
}

/// mpv 只接 http(s)：本应用里的相对 `/api/...` 由前端先补成绝对地址。
pub(crate) fn validate_url(url: &str) -> Result<String, String> {
    let u = url.trim();
    if u.len() < 8 || u.len() > 8192 {
        return Err("播放地址长度不合法".to_string());
    }
    let lower = u.to_ascii_lowercase();
    if !(lower.starts_with("http://") || lower.starts_with("https://")) {
        return Err("mpv 只接受 http(s) 播放地址".to_string());
    }
    if u.chars().any(|c| c.is_control() || c.is_whitespace()) {
        return Err("播放地址含空白或控制字符".to_string());
    }
    Ok(u.to_string())
}

#[derive(Debug, PartialEq)]
pub(crate) enum MpvEvent {
    Property { name: String, data: Value },
    FileLoaded,
    EndFile { error: Option<String> },
    Idle,
    Shutdown,
    Other,
}

/// 解析 IPC 的一行。mpv 的回复（`request_id`）和未知事件都归 Other，读线程忽略。
pub(crate) fn parse_event_line(line: &str) -> Option<MpvEvent> {
    let v: Value = serde_json::from_str(line.trim()).ok()?;
    let event = v.get("event")?.as_str()?;
    Some(match event {
        "property-change" => {
            let name = v
                .get("name")
                .and_then(Value::as_str)
                .unwrap_or("")
                .to_string();
            if name.is_empty() {
                MpvEvent::Other
            } else {
                MpvEvent::Property {
                    name,
                    data: v.get("data").cloned().unwrap_or(Value::Null),
                }
            }
        }
        "file-loaded" => MpvEvent::FileLoaded,
        "end-file" => {
            let reason = v.get("reason").and_then(Value::as_str).unwrap_or("");
            let error = if reason == "error" {
                Some(
                    v.get("error")
                        .and_then(Value::as_str)
                        .filter(|s| !s.is_empty())
                        .unwrap_or("mpv 无法播放这个地址")
                        .to_string(),
                )
            } else {
                None
            };
            MpvEvent::EndFile { error }
        }
        "idle" => MpvEvent::Idle,
        "shutdown" => MpvEvent::Shutdown,
        _ => MpvEvent::Other,
    })
}

pub(crate) fn apply_event(status: &mut MpvStatus, event: MpvEvent) {
    match event {
        MpvEvent::Property { name, data } => match name.as_str() {
            "time-pos" => status.time_pos = data.as_f64(),
            "duration" => status.duration = data.as_f64(),
            "pause" => status.paused = data.as_bool().unwrap_or(false),
            "volume" => status.volume = data.as_f64(),
            "media-title" => status.media_title = data.as_str().map(|s| s.to_string()),
            "path" => status.url = data.as_str().map(|s| s.to_string()),
            "idle-active" => status.idle = data.as_bool().unwrap_or(status.idle),
            "eof-reached" => status.ended = data.as_bool().unwrap_or(status.ended),
            _ => {}
        },
        MpvEvent::FileLoaded => {
            status.loaded = true;
            status.idle = false;
            status.ended = false;
            status.error = None;
        }
        MpvEvent::EndFile { error } => {
            status.ended = true;
            status.paused = false;
            if let Some(e) = error {
                status.error = Some(e);
            }
        }
        MpvEvent::Idle => {
            status.idle = true;
            status.paused = true;
        }
        MpvEvent::Shutdown => {
            status.running = false;
        }
        MpvEvent::Other => {}
    }
}

#[cfg(unix)]
struct Shared {
    status: Mutex<MpvStatus>,
    alive: AtomicBool,
}

#[cfg(unix)]
impl Shared {
    fn new() -> Self {
        Self {
            status: Mutex::new(MpvStatus {
                running: true,
                ..Default::default()
            }),
            alive: AtomicBool::new(true),
        }
    }

    fn snapshot(&self) -> MpvStatus {
        lock(&self.status).clone()
    }
}

#[cfg(unix)]
struct Session {
    child: Child,
    socket: PathBuf,
    writer: UnixStream,
    shared: Arc<Shared>,
}

/// 会话被丢弃时也要收掉 mpv：open 覆盖旧会话、错误路径提前 return 时，
/// 不能留下孤儿窗口和 socket（只靠显式 close 一定会漏）。
impl Drop for Session {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
        let _ = std::fs::remove_file(&self.socket);
    }
}

/// 全局一个 mpv 会话：同一时间只允许一个原画窗口，第二次 open 会先关旧的。
pub struct MpvManager {
    #[cfg(unix)]
    session: Mutex<Option<Session>>,
    /// 串行化 open：双击/双页面同时 open 时，后一个不能在前一个建 socket 的中途覆盖会话。
    open_lock: Mutex<()>,
}

impl MpvManager {
    pub fn new() -> Self {
        Self {
            #[cfg(unix)]
            session: Mutex::new(None),
            open_lock: Mutex::new(()),
        }
    }
}

#[cfg(unix)]
impl MpvManager {
    pub fn open(
        &self,
        url: &str,
        headers: Option<&Value>,
        start_seconds: Option<f64>,
    ) -> Result<MpvStatus, String> {
        let _opening = lock(&self.open_lock);
        let url = validate_url(url)?;
        let mpv = resolve_mpv()?;
        let headers = normalize_headers(headers);
        // 旧会话先关：新片不能和旧片抢同一个窗口/IPC。
        let _ = self.close();

        let socket = unique_socket_path();
        let _ = std::fs::remove_file(&socket);
        let mut cmd = Command::new(&mpv);
        // --no-config：用户配置可能覆盖 IPC/窗口行为，也会加载脚本；原画路径要可预测。
        // --hwdec=auto-safe：4K HEVC 软解可能追不上，失败时 mpv 自己回退软解。
        cmd.arg("--no-config")
            .arg("--no-terminal")
            .arg("--really-quiet")
            .arg("--hwdec=auto-safe")
            .arg("--idle=yes")
            .arg("--force-window=yes")
            .arg("--title=TV 原画")
            .arg(format!("--input-ipc-server={}", socket.to_string_lossy()));
        for arg in header_args(&headers) {
            cmd.arg(arg);
        }
        if let Some(arg) = start_arg(start_seconds) {
            cmd.arg(arg);
        }
        cmd.stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null());
        let mut child = cmd.spawn().map_err(|e| format!("启动 mpv 失败：{e}"))?;

        let stream = match connect_socket(&mut child, &socket) {
            Ok(s) => s,
            Err(e) => {
                let _ = child.kill();
                let _ = child.wait();
                let _ = std::fs::remove_file(&socket);
                return Err(e);
            }
        };
        let reader = match stream.try_clone() {
            Ok(r) => r,
            Err(e) => {
                let _ = child.kill();
                let _ = child.wait();
                let _ = std::fs::remove_file(&socket);
                return Err(format!("复制 mpv IPC 句柄失败：{e}"));
            }
        };

        let shared = Arc::new(Shared::new());
        let session = Session {
            child,
            socket,
            writer: stream,
            shared: shared.clone(),
        };
        *lock(&self.session) = Some(session);

        if let Err(e) = spawn_reader(reader, shared) {
            let _ = self.close();
            return Err(format!("启动 mpv IPC 读线程失败：{e}"));
        }

        // 先订阅属性，再 loadfile：否则首个 time-pos/duration 可能落在订阅之前。
        for (id, name) in [
            (1, "time-pos"),
            (2, "duration"),
            (3, "pause"),
            (4, "volume"),
            (5, "media-title"),
            (6, "path"),
            (7, "idle-active"),
            (8, "eof-reached"),
        ] {
            let _ = self.send(&json!({ "command": ["observe_property", id, name] }));
        }
        self.send(&json!({ "command": ["loadfile", url, "replace"] }))?;
        Ok(self.status())
    }

    pub fn control(&self, action: &str, value: Option<f64>) -> Result<MpvStatus, String> {
        let act = action.trim().to_ascii_lowercase();
        let command = match act.as_str() {
            "pause" => json!({ "command": ["set_property", "pause", true] }),
            "resume" | "play" => json!({ "command": ["set_property", "pause", false] }),
            "seek" => {
                let sec = value.ok_or_else(|| "seek 需要秒数".to_string())?;
                if !sec.is_finite() || sec < 0.0 {
                    return Err("seek 秒数必须是 ≥0 的有限数".to_string());
                }
                json!({ "command": ["seek", sec, "absolute"] })
            }
            "volume" => {
                let v = value.ok_or_else(|| "volume 需要 0–100".to_string())?;
                if !v.is_finite() {
                    return Err("volume 必须是有限数".to_string());
                }
                json!({ "command": ["set_property", "volume", v.clamp(0.0, 100.0)] })
            }
            _ => {
                return Err(format!(
                    "不支持的 mpv 操作：{action}（可用 pause/resume/seek/volume）"
                ))
            }
        };
        self.send(&command)?;
        // 乐观更新：属性事件通常几毫秒就到，但 UI 不该等它。
        if let Some(sess) = lock(&self.session).as_ref() {
            let mut st = lock(&sess.shared.status);
            match act.as_str() {
                "pause" => st.paused = true,
                "resume" | "play" => st.paused = false,
                "seek" => st.time_pos = value,
                "volume" => st.volume = value.map(|v| v.clamp(0.0, 100.0)),
                _ => {}
            }
        }
        Ok(self.status())
    }

    pub fn status(&self) -> MpvStatus {
        let mut guard = lock(&self.session);
        let Some(sess) = guard.as_mut() else {
            return MpvStatus::default();
        };
        let dead = !sess.shared.alive.load(Ordering::SeqCst)
            || matches!(sess.child.try_wait(), Ok(Some(_)));
        let mut st = sess.shared.snapshot();
        if dead {
            st.running = false;
            st.paused = true;
            if let Some(sess) = guard.take() {
                reap(sess);
            }
            return st;
        }
        st.running = true;
        st
    }

    pub fn close(&self) -> Result<(), String> {
        let mut guard = lock(&self.session);
        let Some(mut sess) = guard.take() else {
            return Ok(());
        };
        drop(guard);
        let mut line = serde_json::to_string(&json!({ "command": ["quit"] }))
            .map_err(|e| format!("序列化 mpv quit 失败：{e}"))?;
        line.push('\n');
        let _ = sess.writer.write_all(line.as_bytes());
        let _ = sess.writer.flush();
        let deadline = Instant::now() + Duration::from_millis(1500);
        loop {
            match sess.child.try_wait() {
                Ok(Some(_)) => break,
                Ok(None) if Instant::now() < deadline => {
                    std::thread::sleep(Duration::from_millis(25));
                }
                _ => {
                    let _ = sess.child.kill();
                    let _ = sess.child.wait();
                    break;
                }
            }
        }
        let _ = std::fs::remove_file(&sess.socket);
        let mut st = lock(&sess.shared.status);
        st.running = false;
        st.paused = true;
        Ok(())
    }

    pub fn shutdown(&self) {
        let _ = self.close();
    }

    fn send(&self, command: &Value) -> Result<(), String> {
        let mut guard = lock(&self.session);
        let Some(sess) = guard.as_mut() else {
            return Err("mpv 没有在运行".to_string());
        };
        let mut line = serde_json::to_string(command).map_err(|e| format!("序列化 IPC 命令失败：{e}"))?;
        line.push('\n');
        sess.writer
            .write_all(line.as_bytes())
            .map_err(|e| format!("写入 mpv IPC 失败：{e}"))?;
        sess.writer
            .flush()
            .map_err(|e| format!("刷新 mpv IPC 失败：{e}"))
    }
}

#[cfg(unix)]
fn spawn_reader(stream: UnixStream, shared: Arc<Shared>) -> std::io::Result<()> {
    std::thread::Builder::new()
        .name("mpv-ipc".to_string())
        .spawn(move || {
            let reader = BufReader::new(stream);
            for line in reader.lines() {
                let Ok(line) = line else { break };
                if line.trim().is_empty() {
                    continue;
                }
                if let Some(event) = parse_event_line(&line) {
                    let mut st = lock(&shared.status);
                    apply_event(&mut st, event);
                }
            }
            shared.alive.store(false, Ordering::SeqCst);
            let mut st = lock(&shared.status);
            st.running = false;
            st.paused = true;
        })
        .map(|_| ())
}

#[cfg(unix)]
fn connect_socket(child: &mut Child, socket: &Path) -> Result<UnixStream, String> {
    let deadline = Instant::now() + Duration::from_secs(3);
    loop {
        match UnixStream::connect(socket) {
            Ok(s) => return Ok(s),
            Err(e) => {
                if let Ok(Some(status)) = child.try_wait() {
                    return Err(format!("mpv 启动后立即退出（{status}）"));
                }
                if Instant::now() >= deadline {
                    return Err(format!("连接 mpv IPC 超时（3s）：{e}"));
                }
                std::thread::sleep(Duration::from_millis(40));
            }
        }
    }
}

#[cfg(unix)]
fn unique_socket_path() -> PathBuf {
    static SEQ: AtomicU64 = AtomicU64::new(0);
    let seq = SEQ.fetch_add(1, Ordering::Relaxed);
    let name = format!("meow-mpv-{}-{seq}.sock", std::process::id());
    let dir = std::env::temp_dir();
    // Unix socket 路径有 ~108 字节上限；TMPDIR 很长时退回 /tmp，否则 bind 会静默失败。
    if dir.join(&name).as_os_str().len() <= 100 {
        dir.join(name)
    } else {
        PathBuf::from("/tmp").join(name)
    }
}

#[cfg(unix)]
fn reap(mut sess: Session) {
    let _ = sess.child.kill();
    let _ = sess.child.wait();
    let _ = std::fs::remove_file(&sess.socket);
}

#[cfg(not(unix))]
impl MpvManager {
    pub fn open(
        &self,
        _url: &str,
        _headers: Option<&Value>,
        _start_seconds: Option<f64>,
    ) -> Result<MpvStatus, String> {
        Err("mpv 原画路径暂只支持 Unix 桌面".to_string())
    }

    pub fn control(&self, _action: &str, _value: Option<f64>) -> Result<MpvStatus, String> {
        Err("mpv 原画路径暂只支持 Unix 桌面".to_string())
    }

    pub fn status(&self) -> MpvStatus {
        MpvStatus::default()
    }

    pub fn close(&self) -> Result<(), String> {
        Ok(())
    }

    pub fn shutdown(&self) {}
}

// ---------------------------------------------------------------- Tauri 命令

#[tauri::command]
pub async fn mpv_available() -> MpvAvailability {
    // 每次进播放页都会探测；mpv 卡住时不能冻结 Tauri 主线程。
    match tauri::async_runtime::spawn_blocking(available).await {
        Ok(v) => v,
        Err(e) => MpvAvailability {
            available: false,
            path: String::new(),
            version: String::new(),
            reason: format!("mpv 探测任务异常：{e}"),
        },
    }
}

#[tauri::command]
pub async fn mpv_open(
    state: tauri::State<'_, Arc<MpvManager>>,
    url: String,
    headers: Option<Value>,
    start_seconds: Option<f64>,
) -> Result<MpvStatus, String> {
    // 同步命令跑在 Tauri 主线程；连接 IPC 最长 3s、close 1.5s，必须下放到阻塞池。
    let mgr = state.inner().clone();
    tauri::async_runtime::spawn_blocking(move || mgr.open(&url, headers.as_ref(), start_seconds))
        .await
        .map_err(|e| format!("mpv 打开任务异常：{e}"))?
}

#[tauri::command]
pub async fn mpv_control(
    state: tauri::State<'_, Arc<MpvManager>>,
    action: String,
    value: Option<f64>,
) -> Result<MpvStatus, String> {
    let mgr = state.inner().clone();
    tauri::async_runtime::spawn_blocking(move || mgr.control(&action, value))
        .await
        .map_err(|e| format!("mpv 控制任务异常：{e}"))?
}

#[tauri::command]
pub fn mpv_status(state: tauri::State<'_, Arc<MpvManager>>) -> MpvStatus {
    // 只读快照 + try_wait，不碰 IPC；保持同步命令，避免 async + State 的借用约束。
    state.status()
}

#[tauri::command]
pub async fn mpv_close(state: tauri::State<'_, Arc<MpvManager>>) -> Result<(), String> {
    let mgr = state.inner().clone();
    tauri::async_runtime::spawn_blocking(move || mgr.close())
        .await
        .map_err(|e| format!("mpv 关闭任务异常：{e}"))?
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn version_is_parsed_from_first_line() {
        assert_eq!(parse_version("mpv v0.42.0 Copyright (C) 2000-2026 mpv"), "0.42.0");
        assert_eq!(parse_version("no version here"), "");
    }

    #[test]
    fn headers_accept_object_and_json_string() {
        let object = json!({ "Referer": "https://a.example/", "User-Agent": "UA/1" });
        let h = normalize_headers(Some(&object));
        assert_eq!(
            h,
            vec![
                ("Referer".to_string(), "https://a.example/".to_string()),
                ("User-Agent".to_string(), "UA/1".to_string()),
            ]
        );

        let text = json!(r#"{"Referer":"https://b.example/","Cookie":"a=1"}"#);
        let h = normalize_headers(Some(&text));
        assert_eq!(
            h,
            vec![
                ("Cookie".to_string(), "a=1".to_string()),
                ("Referer".to_string(), "https://b.example/".to_string()),
            ]
        );
    }

    #[test]
    fn headers_accept_raw_lines() {
        let raw = json!("Referer: https://c.example/\r\nUser-Agent: UA/2");
        let h = normalize_headers(Some(&raw));
        assert_eq!(
            h,
            vec![
                ("Referer".to_string(), "https://c.example/".to_string()),
                ("User-Agent".to_string(), "UA/2".to_string()),
            ]
        );
    }

    #[test]
    fn headers_drop_injection_forbidden_and_bad_names() {
        let raw = json!({
            "Referer": "https://ok.example/",
            "Range": "bytes=0-1",
            "X-Bad": "a\r\nInjected: 1",
            "Bad Name": "x",
            "Empty": "",
            "Host": "evil.example"
        });
        let h = normalize_headers(Some(&raw));
        assert_eq!(h, vec![("Referer".to_string(), "https://ok.example/".to_string())]);
    }

    #[test]
    fn header_args_keep_commas_in_one_item() {
        let h = vec![(
            "Accept".to_string(),
            "text/html,application/json".to_string(),
        )];
        assert_eq!(
            header_args(&h),
            vec!["--http-header-fields-append=Accept: text/html,application/json".to_string()]
        );
    }

    #[test]
    fn start_arg_ignores_invalid_values() {
        assert_eq!(start_arg(Some(12.3456)).as_deref(), Some("--start=12.346"));
        assert_eq!(start_arg(Some(-1.0)), None);
        assert_eq!(start_arg(Some(f64::NAN)), None);
        assert_eq!(start_arg(None), None);
    }

    #[test]
    fn url_validation_only_allows_http() {
        assert_eq!(validate_url("https://a.example/x.m3u8").unwrap(), "https://a.example/x.m3u8");
        assert!(validate_url("/api/cache/x.m3u8").is_err());
        assert!(validate_url("file:///etc/passwd").is_err());
        assert!(validate_url("https://a.example/a b").is_err());
    }

    #[test]
    fn ipc_parser_reads_property_file_loaded_and_end_file() {
        assert_eq!(
            parse_event_line(r#"{"event":"property-change","name":"time-pos","data":12.5}"#),
            Some(MpvEvent::Property {
                name: "time-pos".to_string(),
                data: json!(12.5),
            })
        );
        assert_eq!(
            parse_event_line(r#"{"event":"file-loaded"}"#),
            Some(MpvEvent::FileLoaded)
        );
        assert_eq!(
            parse_event_line(r#"{"event":"end-file","reason":"error","error":"loading failed"}"#),
            Some(MpvEvent::EndFile {
                error: Some("loading failed".to_string()),
            })
        );
        assert_eq!(
            parse_event_line(r#"{"event":"end-file","reason":"eof"}"#),
            Some(MpvEvent::EndFile { error: None })
        );
    }

    #[test]
    fn ipc_parser_ignores_garbage_and_replies() {
        assert_eq!(parse_event_line("not json"), None);
        assert_eq!(parse_event_line("{\"request_id\":1,\"error\":\"success\"}"), None);
    }

    /// 真 mpv 往返：需要本机 mpv、可用的图形/空输出，以及 MPV_TEST_FILE 指向一个视频。
    ///
    /// 默认 ignore；验收时用 `cargo test --lib mpv::tests::real_mpv_roundtrip -- --ignored`。
    /// 起一个只回一次完整文件的本地 HTTP 服务，避免测试依赖外网。
    #[test]
    #[ignore = "需要本机 mpv 与 MPV_TEST_FILE"]
    fn real_mpv_roundtrip() {
        use std::io::{Read, Write};
        use std::net::TcpListener;
        use std::time::Duration;

        let Ok(file) = std::env::var("MPV_TEST_FILE") else {
            eprintln!("skip: 未设置 MPV_TEST_FILE");
            return;
        };
        let body = std::fs::read(&file).expect("读取 MPV_TEST_FILE");
        let listener = TcpListener::bind("127.0.0.1:0").expect("绑定测试端口");
        let port = listener.local_addr().unwrap().port();
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                let Ok(mut s) = stream else { break };
                let mut buf = [0u8; 4096];
                let _ = s.read(&mut buf);
                let header = format!(
                    "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nContent-Type: video/mp4\r\nConnection: close\r\n\r\n",
                    body.len()
                );
                let _ = s.write_all(header.as_bytes());
                let _ = s.write_all(&body);
            }
        });

        let av = available();
        if !av.available {
            eprintln!("skip: {}", av.reason);
            return;
        }
        let mgr = MpvManager::new();
        let url = format!("http://127.0.0.1:{port}/hevc10.mp4");
        let headers = json!({
            "Referer": "https://example.com/",
            "User-Agent": "meow-test",
        });
        let t0 = std::time::Instant::now();
        let st = mgr.open(&url, Some(&headers), Some(1.0)).expect("mpv_open");
        let open_ms = t0.elapsed().as_millis();
        assert!(st.running);

        let mut loaded = false;
        let mut loaded_ms = 0u128;
        let mut pos = 0.0f64;
        let mut dur = 0.0f64;
        let t1 = std::time::Instant::now();
        for _ in 0..120 {
            std::thread::sleep(Duration::from_millis(100));
            let s = mgr.status();
            if let Some(err) = s.error {
                panic!("mpv 播放失败：{err}");
            }
            if !loaded && s.loaded {
                loaded_ms = t1.elapsed().as_millis();
            }
            loaded |= s.loaded;
            if let Some(t) = s.time_pos {
                pos = t;
            }
            if let Some(d) = s.duration {
                dur = d;
            }
            if loaded && pos > 1.0 {
                break;
            }
        }
        mgr.control("pause", None).expect("pause");
        std::thread::sleep(Duration::from_millis(150));
        let paused = mgr.status().paused;
        mgr.control("volume", Some(55.0)).expect("volume");
        mgr.control("seek", Some(0.5)).expect("seek");
        let _ = mgr.close();
        eprintln!(
            "mpv={} open_ms={open_ms} loaded_ms={loaded_ms} total_ms={} loaded={loaded} pos={pos:.2} dur={dur:.2}",
            av.version,
            t1.elapsed().as_millis()
        );
        assert!(loaded, "没有收到 file-loaded");
        assert!(pos > 1.0, "time-pos 没有推进：{pos}");
        assert!(dur > 1.0, "duration 没有拿到：{dur}");
        assert!(paused, "pause 没有生效");
    }

    #[test]
    fn events_update_status() {
        let mut st = MpvStatus::default();
        apply_event(
            &mut st,
            parse_event_line(r#"{"event":"property-change","name":"time-pos","data":12.5}"#)
                .unwrap(),
        );
        apply_event(
            &mut st,
            parse_event_line(r#"{"event":"property-change","name":"duration","data":100}"#).unwrap(),
        );
        apply_event(
            &mut st,
            parse_event_line(r#"{"event":"property-change","name":"pause","data":true}"#).unwrap(),
        );
        assert_eq!(st.time_pos, Some(12.5));
        assert_eq!(st.duration, Some(100.0));
        assert!(st.paused);

        apply_event(
            &mut st,
            parse_event_line(r#"{"event":"file-loaded"}"#).unwrap(),
        );
        assert!(st.loaded);
        assert!(!st.ended);

        apply_event(
            &mut st,
            parse_event_line(r#"{"event":"end-file","reason":"error","error":"loading failed"}"#)
                .unwrap(),
        );
        assert!(st.ended);
        assert_eq!(st.error.as_deref(), Some("loading failed"));
    }
}
