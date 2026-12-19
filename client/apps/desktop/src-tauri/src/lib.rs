mod browser_sniff;
mod download_plan;
mod egress;
mod installer;
mod mcp;
mod mpv;
mod plugins;
mod proc;
mod single_instance;
mod tray;
#[cfg(target_os = "linux")]
mod webkit_bridge;

use installer::{Index, Installer, Progress, SourceList};
use plugins::{Phase, PluginManager, PluginState};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use tauri::Manager;

/// 插件目录位置。
///
/// **插件全部外置下载**（v0.7.0 起），安装包里不带 plugins/。
/// 只有两个可能的位置：
/// 1. `TV_PLUGINS` 环境变量 —— 开发调试，显式指定
/// 2. `{appData}/plugins`（Linux `~/.local/share/com.tv.player/plugins`）—— 下载安装的唯一主位置
///
/// 为什么去掉了 `resource_dir()/plugins` 兼容分支：
/// dev 模式下 resource_dir 就是 `target/.../debug/`，而旧版 tauri.conf
/// 配过 `resources`，会在那里留一份 plugins/。保留这个分支会让
/// 「已清空 %APPDATA% 的裸安装」仍然"发现有插件"，掩盖真实状态，
/// 排查时会怀疑人生。既然确定走全外置，就不留这条路径。
///
/// 为什么主位置必须是 %APPDATA% 而不是安装目录：
/// 实测 `C:\Program Files` 不可写，装进安装目录的话下载完没法解压。
fn resolve_plugins_root(app_data: &PathBuf) -> PathBuf {
    if let Ok(p) = std::env::var("TV_PLUGINS") {
        let pb = PathBuf::from(p);
        if pb.exists() {
            return pb;
        }
    }
    app_data.join("plugins")
}

/// 数据目录：由 Tauri 的 app_data_dir 决定（Linux 为 ~/.local/share/<identifier>）。
///
/// 2026-12-14 产品改名 TV，identifier 定为 `com.tv.player`。
/// 新目录为空且存在换品牌前的旧目录时，把旧目录整体复制过来（插件、data、
/// 桌面偏好都在里面），避免老用户升级后变成空壳。只复制一次；新目录已有内容就不动。
fn resolve_app_data(app: &tauri::AppHandle) -> PathBuf {
    use tauri::Manager;
    if let Ok(d) = app.path().app_data_dir() {
        migrate_legacy_app_data(&d);
        return d;
    }
    PathBuf::from(".")
}

/// 旧 identifier 的数据目录 → 新目录。失败只告警，不阻塞启动。
///
/// 旧目录名不硬编码：品牌换过多次，硬编码会把旧品牌名重新带进源码。
/// 改为在同级目录里找 `com.*.tv` / `com.*.player`，排除当前目录；只认带
/// `data/` 或 `plugins/` 的目录，避免误迁移同名前缀的其它应用。
fn migrate_legacy_app_data(new: &Path) {
    let Some(parent) = new.parent() else { return };
    let Some(old) = find_legacy_app_data(parent, new) else { return };
    let new_empty = std::fs::read_dir(new)
        .map(|mut it| it.next().is_none())
        .unwrap_or(true);
    if !new_empty { return; }
    if let Err(e) = copy_dir_all(&old, new) {
        eprintln!("[migrate] {} → {} 失败：{e}", old.display(), new.display());
    } else {
        println!("[migrate] 旧数据已迁移：{} → {}", old.display(), new.display());
    }
}

fn find_legacy_app_data(parent: &Path, new: &Path) -> Option<PathBuf> {
    let current = new.file_name()?;
    let mut best: Option<(std::time::SystemTime, PathBuf)> = None;
    for entry in std::fs::read_dir(parent).ok()?.flatten() {
        let is_dir = entry.file_type().map(|t| t.is_dir()).unwrap_or(false);
        if !is_dir || entry.file_name() == current {
            continue;
        }
        let name = entry.file_name();
        let Some(name) = name.to_str() else { continue };
        if !name.starts_with("com.") || !(name.ends_with(".tv") || name.ends_with(".player")) {
            continue;
        }
        let path = entry.path();
        if !path.join("data").is_dir() && !path.join("plugins").is_dir() {
            continue;
        }
        // 多个候选时取最近使用过的那个；旧品牌的残留目录可能同时存在。
        let mtime = entry
            .metadata()
            .and_then(|m| m.modified())
            .unwrap_or(std::time::UNIX_EPOCH);
        if best.as_ref().map_or(true, |(t, _)| mtime > *t) {
            best = Some((mtime, path));
        }
    }
    best.map(|(_, path)| path)
}

fn copy_dir_all(src: &Path, dst: &Path) -> std::io::Result<()> {
    std::fs::create_dir_all(dst)?;
    for entry in std::fs::read_dir(src)? {
        let entry = entry?;
        let to = dst.join(entry.file_name());
        if entry.file_type()?.is_dir() {
            copy_dir_all(&entry.path(), &to)?;
        } else {
            std::fs::copy(entry.path(), to)?;
        }
    }
    Ok(())
}

/// 把主窗口从托盘/最小化状态拉回前台。
///
/// 单实例的第二实例、托盘「显示主窗口」、托盘双击三处共用，避免三份
/// show/unminimize/set_focus 各自漏一步。
fn show_main_window(app: &tauri::AppHandle) {
    use tauri::Manager;
    if let Some(w) = app.get_webview_window("main") {
        let _ = w.show();
        let _ = w.unminimize();
        let _ = w.set_focus();
        #[cfg(windows)]
        force_foreground(&w);
    }
}

/// 在 Windows 上强制把窗口拉到前台。
///
/// 只靠 tauri 的 `set_focus()` 会被前台锁（foreground lock）拦住：
/// 第二个实例如果没有前台权限（例如从后台脚本启动），
/// `AllowSetForegroundWindow` 也授权不了首实例。
/// AttachThreadInput 先附到当前前台线程的输入队列，再 SetForegroundWindow，
/// 是 Win32 下绕开该限制的常用做法；失败也只是窗口不抢焦点，不崩。
#[cfg(windows)]
fn force_foreground(w: &tauri::WebviewWindow) {
    use windows_sys::Win32::Foundation::HWND;
    use windows_sys::Win32::System::Threading::{AttachThreadInput, GetCurrentThreadId};
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        BringWindowToTop, GetForegroundWindow, GetWindowThreadProcessId, SetForegroundWindow,
        SetWindowPos, HWND_NOTOPMOST, HWND_TOPMOST, SWP_NOMOVE, SWP_NOSIZE, SWP_SHOWWINDOW,
    };

    if let Ok(hwnd) = w.hwnd() {
        let raw = hwnd.0 as HWND;
        unsafe {
            let fg = GetForegroundWindow();
            let mut fg_pid = 0u32;
            let fg_thread = if fg.is_null() {
                0
            } else {
                GetWindowThreadProcessId(fg, &mut fg_pid)
            };
            let this_thread = GetCurrentThreadId();
            let attached = if fg_thread != 0 && fg_thread != this_thread {
                AttachThreadInput(this_thread, fg_thread, 1)
            } else {
                0
            };
            let _ = BringWindowToTop(raw);
            // topmost 脉冲是 SetForegroundWindow 被前台锁拒绝时的兜底：
            // 即使拿不到焦点，也先把窗口压到最上层，用户能看见它被唤出。
            let _ = SetWindowPos(
                raw,
                HWND_TOPMOST,
                0,
                0,
                0,
                0,
                SWP_NOMOVE | SWP_NOSIZE | SWP_SHOWWINDOW,
            );
            let _ = SetForegroundWindow(raw);
            let _ = SetWindowPos(
                raw,
                HWND_NOTOPMOST,
                0,
                0,
                0,
                0,
                SWP_NOMOVE | SWP_NOSIZE,
            );
            if attached != 0 {
                let _ = AttachThreadInput(this_thread, fg_thread, 0);
            }
        }
    }
}

#[tauri::command]
fn plugin_list(mgr: tauri::State<'_, Arc<PluginManager>>) -> Vec<PluginState> {
    mgr.discover()
}

#[tauri::command]
fn plugin_start(
    mgr: tauri::State<'_, Arc<PluginManager>>,
    id: String,
) -> Result<PluginState, String> {
    mgr.start(&id)
}

#[tauri::command]
fn plugin_stop(mgr: tauri::State<'_, Arc<PluginManager>>, id: String) -> Result<(), String> {
    mgr.stop(&id)
}

/// 切换"随应用启动"并持久化到 {appData}/enabled.json。
#[tauri::command]
fn plugin_set_enabled(
    mgr: tauri::State<'_, Arc<PluginManager>>,
    id: String,
    enabled: bool,
) -> Result<bool, String> {
    mgr.set_enabled(&id, enabled)
}

/// 前端启动时拿后端基地址；None 表示本地没起后端（可能用远端地址）。
#[tauri::command]
fn backend_base(mgr: tauri::State<'_, Arc<PluginManager>>) -> Option<String> {
    mgr.backend_base()
}

// ---------------------------------------------------------------- 桌面端行为（托盘 / 关闭）
//
// 关闭窗口的判据由 Rust 在 CloseRequested 里同步读取，所以偏好必须落到
// 应用数据目录（不能只存在 WebView 的 localStorage）。前端在启动时和
// `tv:prefs` 变更时调用 `desktop_set_close_to_tray` 把值递过来。

/// 写入「关闭窗口时隐藏到托盘」偏好（{appData}/desktop-prefs.json）。
#[tauri::command]
fn desktop_set_close_to_tray(app: tauri::AppHandle, enabled: bool) -> Result<(), String> {
    tray::set_close_to_tray(&app, enabled)
}

/// 首次关闭提示里的「隐藏到托盘」按钮。
#[tauri::command]
fn desktop_hide_to_tray(app: tauri::AppHandle) -> Result<(), String> {
    use tauri::Manager;
    let w = app
        .get_webview_window("main")
        .ok_or_else(|| "找不到主窗口".to_string())?;
    // 实测 WebView2 在 hide() 后仍报 visibilityState=visible，visibilitychange
    // 不会触发；先让前端把媒体暂停，再收窗口。
    let _ = w.eval("window.__tvPauseMedia?.()");
    w.hide().map_err(|e| format!("隐藏主窗口失败: {e}"))
}

/// 首次关闭提示里的「退出应用」按钮，以及后续「真正退出」的统一入口。
///
/// 必须走 `app.exit(0)` 而不是 `std::process::exit`：前者会触发
/// `RunEvent::ExitRequested`，lib.rs 末尾的 `shutdown_all()` 才会执行。
#[tauri::command]
fn desktop_quit(app: tauri::AppHandle) {
    app.exit(0);
}

/// 首次关闭提示真的显示出来了（前端弹层 onMounted 调用）。
///
/// 不在 CloseRequested 里提前写标记：页面钩子可能还没就绪，
/// 那样会写下一个"已提示"但其实从没弹过，用户永远看不到这个提示。
#[tauri::command]
fn desktop_tray_hint_shown(app: tauri::AppHandle) {
    tray::mark_hint_seen(&app);
}

/// 设置页「再次显示关闭提示」：只删 `tray-hint-seen`，不动 closeToTray。
#[tauri::command]
fn desktop_reset_tray_hint(app: tauri::AppHandle) -> Result<(), String> {
    tray::reset_hint(&app)
}

/// 播放页恢复全屏用的**窗口级**开关（2026-11-09）。
///
/// WebView2 的 HTML 全屏由 Tauri 运行时翻译成窗口全屏；播放器元素离开 DOM
/// 时运行时会自动把窗口退回窗口态，而重建后的 `requestFullscreen` 没有
/// 用户手势必被拒。这个命令让前端在重建后无手势恢复真全屏（伪全屏只能
/// 撑满 WebView，补不回标题栏）。只由播放器的伪全屏路径调用；真全屏
/// 仍由运行时管理，两边不要同时设置。
#[tauri::command]
fn desktop_set_fullscreen(app: tauri::AppHandle, enabled: bool) -> Result<(), String> {
    use tauri::Manager;
    let w = app
        .get_webview_window("main")
        .ok_or_else(|| "找不到主窗口".to_string())?;
    w.set_fullscreen(enabled)
        .map_err(|e| format!("切换全屏失败: {e}"))?;
    #[cfg(windows)]
    set_dwm_frame_mode(&app, enabled);
    Ok(())
}

// ---------------------------------------------------------------- 自绘标题栏（B4）
//
// Windows 上 Tauri 的 titleBarStyle 不生效（那是 macOS 配置），
// 要画左上角红黄绿只能 decorations:false 后全部自己接管。
// 下面这组命令就是网页侧窗口按钮/拖拽/缩放/全屏的入口。

/// 最小化（红黄绿里的黄）。
#[tauri::command]
fn desktop_window_minimize(app: tauri::AppHandle) -> Result<(), String> {
    use tauri::Manager;
    let w = app
        .get_webview_window("main")
        .ok_or_else(|| "找不到主窗口".to_string())?;
    w.minimize().map_err(|e| format!("最小化失败: {e}"))
}

/// 用系统默认浏览器打开链接。
///
/// ★ 不能靠页面里的 `window.open(url, '_blank')`：Tauri 的 WebView2 没有
///   多窗口支持，`_blank` 会被直接丢弃且不报错 —— 用户看到的就是「点了没反应」
///   （issue #22 反馈）。这里交给系统 shell 打开默认浏览器。
///
/// 只接受 http(s)、不带空白/控制字符，且作为**单个参数**传给 explorer/open，
/// 不经过 cmd/sh，所以不存在命令拼接。
#[tauri::command]
fn desktop_open_url(url: String) -> Result<(), String> {
    let u = url.trim();
    let ok = (u.starts_with("https://") || u.starts_with("http://"))
        && u.len() <= 2048
        && !u.chars().any(|c| c.is_control() || c.is_whitespace());
    if !ok {
        return Err("只允许打开 http(s) 链接".to_string());
    }
    #[cfg(target_os = "windows")]
    let spawned = std::process::Command::new("explorer").arg(u).spawn();
    #[cfg(target_os = "macos")]
    let spawned = std::process::Command::new("open").arg(u).spawn();
    #[cfg(all(not(target_os = "windows"), not(target_os = "macos")))]
    let spawned = std::process::Command::new("xdg-open").arg(u).spawn();
    spawned
        .map(|_| ())
        .map_err(|e| format!("打开浏览器失败: {e}"))
}

// ---------------------------------------------------------------- 网盘扫码登录

/// 支持的网盘 → 登录页（扫码/账号登录都在这个页面里）。
///
/// 115 的 `?ct=login` 现在直接回错误页（2026-12-18 实测），主页自带
/// 登录卡片（二维码），所以用主页。
fn netdisk_login_url(provider: &str) -> Option<&'static str> {
    match provider {
        "quark" => Some("https://pan.quark.cn/"),
        "uc" => Some("https://drive.uc.cn/"),
        "115" => Some("https://115.com/"),
        _ => None,
    }
}

/// 登录窗标题（用网盘名，避免三个窗口长得一样）。
fn netdisk_login_title(provider: &str) -> &'static str {
    match provider {
        "quark" => "登录夸克网盘（扫码后会自动完成）",
        "uc" => "登录 UC 网盘（扫码后会自动完成）",
        "115" => "登录 115 网盘（扫码后会自动完成）",
        _ => "登录网盘（扫码后会自动完成）",
    }
}

fn netdisk_login_label(provider: &str) -> String {
    format!("netdisk-login-{provider}")
}

/// 登录成功后要拿的 cookie 所属域（滤掉登录窗里其它第三方 cookie）。
fn netdisk_cookie_domain(provider: &str) -> &'static str {
    match provider {
        "quark" => "quark.cn",
        "uc" => "uc.cn",
        "115" => "115.com",
        _ => "",
    }
}

/// 登录态判据：这些 Cookie **全部**非空才算登录完成。
///
/// 夸克/UC 的登录态是 `__puus`；115 用官方 QR 登录 SDK 的同一条判据
/// （`desktop_qr_login_service.js` 里的 `m()`：UID + CID + SEID 三者齐全），
/// 只看到一两个说明扫码/手机确认还没走完。
fn netdisk_ready_cookies(provider: &str) -> &'static [&'static str] {
    match provider {
        "quark" | "uc" => &["__puus"],
        "115" => &["UID", "CID", "SEID"],
        _ => &[],
    }
}

fn netdisk_ready(provider: &str, cookies: &[(&str, &str)]) -> bool {
    let required = netdisk_ready_cookies(provider);
    !required.is_empty()
        && required.iter().all(|need| {
            cookies
                .iter()
                .any(|(name, value)| name == need && !value.is_empty())
        })
}

#[derive(serde::Serialize)]
struct NetdiskCookieOut {
    cookie: String,
    /// 出现网盘登录态所需的关键 cookie 全部非空才置 true（见 netdisk_ready_cookies）。
    ready: bool,
}

/// 打开一个内嵌 WebView 登录窗（用户在里面扫码/登录）。
fn do_netdisk_login_open(app: &tauri::AppHandle, provider: &str) -> Result<(), String> {
    let url_s = netdisk_login_url(provider).ok_or_else(|| format!("不支持的网盘：{provider}"))?;
    let label = netdisk_login_label(provider);
    if let Some(w) = app.get_webview_window(&label) {
        // 已经开着就复用并拉到前台。
        // ★ 不能 close() 后立刻 build：close 是异步的，同 label 还挂在窗口表里，
        //   实测会报「a webview with label `netdisk-login-115` already exists」。
        let _ = w.show();
        let _ = w.set_focus();
        return Ok(());
    }
    let url = url_s.parse::<tauri::Url>().map_err(|e| e.to_string())?;
    tauri::WebviewWindowBuilder::new(app, label.as_str(), tauri::WebviewUrl::External(url))
        .title(netdisk_login_title(provider))
        .inner_size(980.0, 760.0)
        .min_inner_size(640.0, 480.0)
        .build()
        .map_err(|e| format!("打开登录窗口失败：{e}"))?;
    Ok(())
}

#[tauri::command]
async fn netdisk_login_open(app: tauri::AppHandle, provider: String) -> Result<(), String> {
    do_netdisk_login_open(&app, &provider)
}

/// 读登录窗里的网盘 cookie；`ready=true` 表示登录态已出现。
#[tauri::command]
async fn netdisk_login_cookies(
    app: tauri::AppHandle,
    provider: String,
) -> Result<NetdiskCookieOut, String> {
    let label = netdisk_login_label(&provider);
    let w = app
        .get_webview_window(&label)
        .ok_or_else(|| "登录窗口已关闭".to_string())?;
    let domain = netdisk_cookie_domain(&provider);
    let all = w.cookies().map_err(|e| format!("读取 cookie 失败：{e}"))?;
    let mut parts: Vec<String> = Vec::new();
    let mut pairs: Vec<(&str, &str)> = Vec::new();
    // 同一 Cookie 名可能在多个子域上各有一份（实测 115 首页的 `acw_tc` 有 6 份），
    // 拼进同一个 Cookie 头会产生重复名；保留第一份就够了。
    let mut seen_names: std::collections::HashSet<&str> = std::collections::HashSet::new();
    for c in &all {
        let d = c.domain().unwrap_or("");
        if !domain.is_empty() && !d.contains(domain) {
            continue;
        }
        let (name, value) = (c.name(), c.value());
        // 空值 Cookie 塞进请求头没有意义，还会让源里的解析器把登录态误判成有值。
        if value.is_empty() {
            continue;
        }
        if !seen_names.insert(name) {
            continue;
        }
        parts.push(format!("{name}={value}"));
        pairs.push((name, value));
    }
    Ok(NetdiskCookieOut {
        cookie: parts.join("; "),
        ready: netdisk_ready(&provider, &pairs),
    })
}

/// 关闭登录窗（前端拿完 cookie 后调用）。
#[tauri::command]
async fn netdisk_login_close(app: tauri::AppHandle, provider: String) -> Result<(), String> {
    if let Some(w) = app.get_webview_window(&netdisk_login_label(&provider)) {
        let _ = w.close();
    }
    Ok(())
}


/// 最大化/还原，返回切换后的状态（绿点图标要跟着变）。
#[tauri::command]
fn desktop_window_toggle_maximize(app: tauri::AppHandle) -> Result<bool, String> {
    use tauri::Manager;
    let w = app
        .get_webview_window("main")
        .ok_or_else(|| "找不到主窗口".to_string())?;
    let maximized = w.is_maximized().map_err(|e| format!("读取最大化状态失败: {e}"))?;
    if maximized {
        w.unmaximize().map_err(|e| format!("还原窗口失败: {e}"))?;
    } else {
        w.maximize().map_err(|e| format!("最大化失败: {e}"))?;
    }
    Ok(!maximized)
}

/// 关闭（红点）。走 `close()` 才会触发既有的 CloseRequested
/// → 关闭到托盘 / 退出，不要在这里直接 hide/exit。
#[tauri::command]
fn desktop_window_close(app: tauri::AppHandle) -> Result<(), String> {
    use tauri::Manager;
    let w = app
        .get_webview_window("main")
        .ok_or_else(|| "找不到主窗口".to_string())?;
    w.close().map_err(|e| format!("关闭窗口失败: {e}"))
}

/// 开始拖拽窗口（`data-tauri-drag-region` 的替代，供自定义拖拽条用）。
#[tauri::command]
fn desktop_window_start_drag(app: tauri::AppHandle) -> Result<(), String> {
    use tauri::Manager;
    let w = app
        .get_webview_window("main")
        .ok_or_else(|| "找不到主窗口".to_string())?;
    w.start_dragging().map_err(|e| format!("拖拽窗口失败: {e}"))
}

/// 8 向缩放。direction 取 n/s/e/w/ne/nw/se/sw。
///
/// ★ 无边框窗口没有原生边框，必须由网页在边缘放热区调这个。
/// ★ 不用 `Window::start_resize_dragging`：它要 `tauri::Manager::get_window`，
///   而 get_window 在 stable 上是 `unstable` feature 才有的。这里直接发
///   Win32 的 `WM_NCLBUTTONDOWN`（经典做法，也和原生标题栏行为一致）。
#[tauri::command]
fn desktop_window_start_resize(app: tauri::AppHandle, direction: String) -> Result<(), String> {
    #[cfg(windows)]
    {
        use tauri::Manager;
        use windows_sys::Win32::UI::Input::KeyboardAndMouse::ReleaseCapture;
        use windows_sys::Win32::UI::WindowsAndMessaging::{
            SendMessageW, HTBOTTOM, HTBOTTOMLEFT, HTBOTTOMRIGHT, HTLEFT, HTRIGHT, HTTOP,
            HTTOPLEFT, HTTOPRIGHT, WM_NCLBUTTONDOWN,
        };

        // HT* 命中码：交给系统自己做缩放拖拽
        let hit = match direction.as_str() {
            "n" => HTTOP,
            "s" => HTBOTTOM,
            "e" => HTRIGHT,
            "w" => HTLEFT,
            "ne" => HTTOPRIGHT,
            "nw" => HTTOPLEFT,
            "se" => HTBOTTOMRIGHT,
            "sw" => HTBOTTOMLEFT,
            other => return Err(format!("未知的缩放方向: {other}")),
        };
        let w = app
            .get_webview_window("main")
            .ok_or_else(|| "找不到主窗口".to_string())?;
        let hwnd = w.hwnd().map_err(|e| format!("取窗口句柄失败: {e}"))?.0;
        unsafe {
            ReleaseCapture();
            SendMessageW(hwnd, WM_NCLBUTTONDOWN, hit as usize, 0);
        }
        Ok(())
    }
    #[cfg(not(windows))]
    {
        let _ = (app, direction);
        Err("仅支持 Windows".to_string())
    }
}

/// F11：切换窗口全屏，返回切换后的状态。
#[tauri::command]
fn desktop_window_toggle_fullscreen(app: tauri::AppHandle) -> Result<bool, String> {
    use tauri::Manager;
    let w = app
        .get_webview_window("main")
        .ok_or_else(|| "找不到主窗口".to_string())?;
    let full = w.is_fullscreen().map_err(|e| format!("读取全屏状态失败: {e}"))?;
    w.set_fullscreen(!full)
        .map_err(|e| format!("切换全屏失败: {e}"))?;
    #[cfg(windows)]
    set_dwm_frame_mode(&app, !full);
    Ok(!full)
}

/// Ctrl+0：WebView2 缩放复位（用户 Ctrl+滚轮放大过头时的逃生口）。
#[tauri::command]
fn desktop_window_reset_zoom(app: tauri::AppHandle) -> Result<(), String> {
    use tauri::Manager;
    let w = app
        .get_webview_window("main")
        .ok_or_else(|| "找不到主窗口".to_string())?;
    w.set_zoom(1.0).map_err(|e| format!("重置缩放失败: {e}"))
}

/// 把 Web 当前主题底色同步到原生窗口。
///
/// 为什么需要：窗口在 WebView 首帧之前、以及拖拽缩放时会露出原生底色。
/// `tauri.conf.json` 里写死 `#12141d`（猫窝深色底），用户切到浅色/暖纸主题后
/// 这里会闪一块深 navy。命令只接受 `#rrggbb`，非法输入直接拒绝，
/// 避免把窗口刷成透明/黑色导致更难看。
#[tauri::command]
fn desktop_set_window_bg(app: tauri::AppHandle, color: String) -> Result<(), String> {
    use tauri::Manager;
    let hex = color.trim().trim_start_matches('#');
    if hex.len() != 6 || !hex.chars().all(|c| c.is_ascii_hexdigit()) {
        return Err(format!("颜色必须是 #rrggbb：{color}"));
    }
    let channel = |i: usize| {
        u8::from_str_radix(&hex[i..i + 2], 16).map_err(|_| "非法颜色".to_string())
    };
    let (r, g, b) = (channel(0)?, channel(2)?, channel(4)?);
    let w = app
        .get_webview_window("main")
        .ok_or_else(|| "找不到主窗口".to_string())?;
    w.set_background_color(Some(tauri::window::Color(r, g, b, 255)))
        .map_err(|e| format!("设置窗口底色失败: {e}"))
}

/// 全屏播放时隐藏/恢复系统鼠标指针。
///
/// 为什么需要原生调用：CSS `cursor: none` 在 WebView2 的全屏合成场景里
/// 不一定传给窗口系统，指针会残留；`set_cursor_visible` 直接问窗口系统要。
/// 只在前端判定「全屏 + 指针空闲」后调用，退出全屏/卸载必须传 true。
#[tauri::command]
fn desktop_set_cursor_visible(app: tauri::AppHandle, visible: bool) -> Result<(), String> {
    use tauri::Manager;
    let w = app
        .get_webview_window("main")
        .ok_or_else(|| "找不到主窗口".to_string())?;
    w.set_cursor_visible(visible)
        .map_err(|e| format!("设置光标可见性失败: {e}"))
}

/// 手动/自动化触发「重启后端」，与托盘菜单共用 `PluginManager::restart_backend`。
///
/// 同步命令会跑在主线程，而 start 的健康检查最长 45 秒，所以这里必须
/// 用 spawn_blocking。返回 true 表示端口变了（已触发前端 reload）。
#[tauri::command]
async fn desktop_restart_backend(
    app: tauri::AppHandle,
    mgr: tauri::State<'_, Arc<PluginManager>>,
) -> Result<bool, String> {
    let mgr = mgr.inner().clone();
    let (old_port, new_port) = tauri::async_runtime::spawn_blocking(move || mgr.restart_backend())
        .await
        .map_err(|e| format!("重启任务异常: {e}"))??;
    let changed = old_port != new_port;
    if changed {
        use tauri::Manager;
        if let Some(w) = app.get_webview_window("main") {
            let _ = w.eval("location.reload()");
        }
    }
    Ok(changed)
}

/// MCP 服务状态，供设置页「远程调试」分区展示。
///
/// 端口不落盘（见 mcp.rs 的 write_info_file 说明），但 UI 要知道
/// "现在能不能被外部工具连上、该给什么地址"，所以读进程内的静态值。
#[derive(serde::Serialize)]
struct McpStatus {
    /// 0 表示没起来
    port: u16,
    /// 给用户直接抄的完整地址；没起来时为空串
    url: String,
    /// 端口探测区间：客户端按这个范围找，不依赖任何文件
    port_range: [u16; 2],
}

#[tauri::command]
fn mcp_status() -> McpStatus {
    let port = mcp::active_port();
    McpStatus {
        port,
        url: if port == 0 {
            String::new()
        } else {
            format!("http://127.0.0.1:{port}/mcp")
        },
        port_range: [mcp::PORT_MIN, mcp::PORT_MIN + mcp::PORT_COUNT - 1],
    }
}

/// 一次性拿状态 + 基地址，减少前端启动时的 IPC 往返。
#[derive(serde::Serialize)]
struct BootInfo {
    backend_base: Option<String>,
    plugins: Vec<PluginState>,
    /// 本地后端是否就绪。false 不代表出错——用户可能配置了远端地址。
    ok: bool,
    /// 本应运行却没起来的原因（仅供提示，不阻止使用远端地址）
    fatal_reason: Option<String>,
    /// 应用版本，取自编译期的包版本。
    ///
    /// ★ 插件安装要用它做 `min_app_version` 校验，所以必须是**这个 exe 的真实版本**。
    /// 之前前端用的是 Vite 注入的 `__APP_VERSION__`，读的是 `apps/web/package.json`
    /// 里的 `0.2.0`（Web 应用自己的版本，与桌面端两个号），结果装 0.7.1 的插件时
    /// 报「需要应用 0.6.0 或更高（当前 0.2.0）」，明明版本是够的。
    /// 由 Rust 提供后只有一处来源，不会再有第二个号。
    app_version: String,

    /// 本壳的平台身份，与 packages.json 的 platform 值对齐（Linux 目标为 `linux-x64`）。
    /// 插件列表用它过滤"能在本机装的包"。
    platform: String,
}

#[tauri::command]
fn boot_info(mgr: tauri::State<'_, Arc<PluginManager>>) -> BootInfo {
    let plugins = mgr.discover();
    let backend_base = mgr.backend_base();
    // fatal_reason 只表达"本该跑却跑不起来"（真正的故障）。
    //
    // 不算故障的两种情况：
    //   - enabled=false：用户关掉了开关，想用远端地址
    //   - phase=Stopped：用户手动点了「停止」，是主动行为
    // 这两种如果也报错，用户每次主动操作都会看到红色告警，反而麻木了。
    let broken = plugins
        .iter()
        .find(|p| p.required && p.enabled && p.phase == Phase::Failed);
    BootInfo {
        ok: backend_base.is_some(),
        fatal_reason: broken.and_then(|p| {
            p.error
                .clone()
                .or_else(|| Some(format!("{} 启动失败", p.name)))
        }),
        backend_base,
        plugins,
        app_version: env!("CARGO_PKG_VERSION").to_string(),
        platform: desktop_platform(),
    }
}

/// 与 packages.json 的 platform 值对齐。
/// Windows 我们只发 x64；macOS 发 arm64 / x64 两份 dmg。
fn desktop_platform() -> String {
    let arch = match std::env::consts::ARCH {
        "aarch64" => "arm64",
        _ => "x64",
    };
    match std::env::consts::OS {
        "macos" => format!("darwin-{arch}"),
        _ => format!("{}-{arch}", std::env::consts::OS),
    }
}

/// 触发系统睡眠（睡眠定时到点时的"系统级"收尾，前端 VideoPlayer 调用）。
///
/// Linux 走 `systemctl suspend`；Windows 走 rundll32 的 powrprof 入口。
/// 两者都用系统自带进程，不新增 Rust 依赖。命令失败时前端降级为只暂停。
///
/// ★ Windows 已知边界：SetSuspendState(0,1,0) 的行为取决于系统电源选项——
/// **开了休眠(Hibernate)的机器会休眠而不是睡眠**（快照写盘再断电），
/// 这是 powrprof 的固有行为，参数关不掉；想要真睡眠需
/// `powercfg /hibernate off` 或在电源选项里关闭休眠。
///
/// 标 `(async)`：同步命令在 Tauri 里跑主线程，而挂起命令会一直挂到机器
/// 真正醒来（或被拒）才退出；放主线程会把整个窗口卡住。异步只挪线程，
/// 不改变命令语义。
#[tauri::command(async)]
fn system_sleep() -> Result<(), String> {
    #[cfg(target_os = "linux")]
    {
        // logind 需要当前会话有权限；无 systemd 的桌面会失败，前端会降级为「仅暂停」。
        let out = std::process::Command::new("systemctl")
            .arg("suspend")
            .output()
            .map_err(|e| format!("启动 systemctl 失败: {e}"))?;
        if out.status.success() {
            return Ok(());
        }
        return Err(format!(
            "systemctl suspend 退出码 {:?} stderr={:?}",
            out.status.code(),
            String::from_utf8_lossy(&out.stderr)
        ));
    }

    #[cfg(target_os = "windows")]
    {
        // args 必须是两段：`powrprof.dll,SetSuspendState` 是一个整体（逗号后不能有空格），
        // `0,1,0` 是传给入口点的参数（Hibernate=0, Force=1, DisableWake=0）
        let out = std::process::Command::new("rundll32.exe")
            .args(["powrprof.dll,SetSuspendState", "0,1,0"])
            .output()
            .map_err(|e| format!("启动 rundll32 失败: {e}"))?;
        if out.status.success() {
            return Ok(());
        }
        return Err(format!(
            "SetSuspendState 退出码 {:?} stderr={:?}",
            out.status.code(),
            String::from_utf8_lossy(&out.stderr)
        ));
    }

    #[cfg(not(any(target_os = "linux", target_os = "windows")))]
    {
        Err("当前平台未实现系统休眠".into())
    }
}

// ---------------------------------------------------------------- 插件下载 / 更新

/// 当前插件源地址。
#[tauri::command]
fn plugin_source(inst: tauri::State<'_, Arc<Installer>>) -> String {
    inst.source()
}

/// 全部插件源 + 当前选中项。
#[tauri::command]
fn plugin_sources(inst: tauri::State<'_, Arc<Installer>>) -> SourceList {
    inst.sources()
}

/// 插件源访问令牌文件的位置（私有仓用）。
///
/// <p>为什么单独一个文件而不是塞进 plugin-sources.json：那个结构会整体
/// 序列化后回传前端（`plugin_sources` 命令），token 混在里面容易被界面误显示。
///
/// <p>用 `OnceLock` 缓存：`source_token()` 每拉一次清单都会调，
/// 没必要每次都走一遍路径拼接。
pub(crate) fn installer_token_path() -> Option<std::path::PathBuf> {
    static P: std::sync::OnceLock<Option<std::path::PathBuf>> = std::sync::OnceLock::new();
    P.get_or_init(|| {
        // 与 resolve_app_data 同源：Linux ~/.local/share/com.tv.player
        #[cfg(target_os = "linux")]
        {
            std::env::var_os("HOME").map(|h| {
                std::path::PathBuf::from(h)
                    .join(".local/share/com.tv.player/plugin-token.txt")
            })
        }
        #[cfg(not(target_os = "linux"))]
        {
            std::env::var("APPDATA").ok().map(|d| {
                std::path::PathBuf::from(d)
                    .join("com.tv.player")
                    .join("plugin-token.txt")
            })
        }
    })
    .clone()
}

/// 读插件源令牌（空串 = 匿名）。私有 GitHub 仓需要它才能读清单/下载。
#[tauri::command]
fn plugin_token_get() -> String {
    installer_token_path()
        .and_then(|p| std::fs::read_to_string(p).ok())
        .map(|s| s.trim().to_string())
        .unwrap_or_default()
}

/// 设插件源令牌（空串 = 清除）。
#[tauri::command]
fn plugin_token_set(token: String) -> Result<(), String> {
    let p = installer_token_path().ok_or("找不到应用数据目录")?;
    if let Some(dir) = p.parent() {
        std::fs::create_dir_all(dir).map_err(|e| format!("建目录失败：{e}"))?;
    }
    let t = token.trim();
    if t.is_empty() {
        let _ = std::fs::remove_file(&p);
        return Ok(());
    }
    std::fs::write(&p, t).map_err(|e| format!("写令牌失败：{e}"))
}

/// 全局 GitHub 加速前缀文件（与 plugin-token.txt 同目录）
fn git_proxies_path() -> Option<std::path::PathBuf> {
    installer_token_path().and_then(|p| p.parent().map(|d| d.join("git-proxies.json")))
}

fn clean_proxies(list: Vec<String>) -> Vec<String> {
    list.into_iter()
        .map(|x| x.trim().to_string())
        .filter(|x| x.starts_with("https://") && !x.chars().any(|c| c.is_whitespace()))
        .collect()
}

/// 只返回前缀列表（不含「先试直连」）。兼容新旧两种文件格式：
/// 新格式 `{ directFirst, proxies: [] }`，旧格式就是纯数组。
#[tauri::command]
fn git_proxies_get() -> Vec<String> {
    let Some(p) = git_proxies_path() else { return Vec::new() };
    let Ok(t) = std::fs::read_to_string(p) else { return Vec::new() };
    let t = t.trim_start_matches('\u{feff}');
    if let Ok(v) = serde_json::from_str::<serde_json::Value>(t) {
        if let Some(list) = v.get("proxies").and_then(|x| x.as_array()) {
            return clean_proxies(
                list.iter()
                    .filter_map(|x| x.as_str().map(|s| s.to_string()))
                    .collect(),
            );
        }
        if let Some(list) = v.as_array() {
            return clean_proxies(
                list.iter()
                    .filter_map(|x| x.as_str().map(|s| s.to_string()))
                    .collect(),
            );
        }
    }
    Vec::new()
}

/// 写入加速配置。`direct_first` 是设置页的「先试直连」——
/// 2026-12-08 起原生的插件安装器也读它（此前只写前缀列表，开关对 PC 下载无效）。
#[tauri::command]
fn git_proxies_set(direct_first: bool, proxies: Vec<String>) -> Result<(), String> {
    let p = git_proxies_path().ok_or("找不到应用数据目录")?;
    if let Some(dir) = p.parent() {
        std::fs::create_dir_all(dir).map_err(|e| format!("建目录失败：{e}"))?;
    }
    let list = clean_proxies(proxies);
    // 空列表也落盘：保留 directFirst 偏好，用户下次只填前缀时不用重新勾。
    let out = serde_json::json!({
        "directFirst": direct_first,
        "proxies": list,
    });
    let text = serde_json::to_string_pretty(&out).map_err(|e| e.to_string())?;
    std::fs::write(&p, text).map_err(|e| format!("写加速列表失败：{e}"))
}

#[tauri::command]
fn plugin_add_source(
    inst: tauri::State<'_, Arc<Installer>>,
    url: String,
    name: String,
) -> Result<SourceList, String> {
    inst.add_source(&url, &name)
}

#[tauri::command]
fn plugin_update_source(
    inst: tauri::State<'_, Arc<Installer>>,
    id: String,
    url: String,
    name: String,
) -> Result<SourceList, String> {
    inst.update_source(&id, &url, &name)
}

#[tauri::command]
fn plugin_remove_source(
    inst: tauri::State<'_, Arc<Installer>>,
    id: String,
) -> Result<SourceList, String> {
    inst.remove_source(&id)
}

#[tauri::command]
fn plugin_select_source(
    inst: tauri::State<'_, Arc<Installer>>,
    id: String,
) -> Result<SourceList, String> {
    inst.select_source(&id)
}

/// 测试源连通性（拉一次清单回报包数）。
#[tauri::command]
async fn plugin_test_source(
    inst: tauri::State<'_, Arc<Installer>>,
    url: String,
) -> Result<String, String> {
    // 同 plugin_index：内部起 curl，同步命令会卡主线程
    let inst = inst.inner().clone();
    tauri::async_runtime::spawn_blocking(move || inst.test_source(&url))
        .await
        .map_err(|e| format!("测试源任务失败：{e}"))?
}

/// 直接导入一份清单 JSON 文本（没有服务器也能用）。
#[tauri::command]
fn plugin_import_manifest(
    inst: tauri::State<'_, Arc<Installer>>,
    text: String,
    name: String,
) -> Result<SourceList, String> {
    inst.import_manifest_text(&text, &name)
}

#[tauri::command]
fn plugin_set_source(inst: tauri::State<'_, Arc<Installer>>, url: String) -> Result<(), String> {
    inst.set_source(&url)
}

/// 拉远端索引，供 UI 显示"可下载/可更新"。
///
/// <p>★ **必须是 async + spawn_blocking**。内部走 curl 子进程，同步命令在
/// Tauri 里跑在**主线程**上 —— 用户看到的是"一进设置页整个应用卡死，
/// 黑框消失后才恢复"。实测最坏路径是 2 个候选地址 × 3 次重试 × 30s 超时，
/// 主线程能被占住几分钟。
#[tauri::command]
async fn plugin_index(inst: tauri::State<'_, Arc<Installer>>) -> Result<Index, String> {
    let inst = inst.inner().clone();
    tauri::async_runtime::spawn_blocking(move || inst.fetch_index())
        .await
        .map_err(|e| format!("拉取索引任务失败：{e}"))?
}

/// 已安装记录（版本号 / 安装时间），用于判断有无更新。
#[tauri::command]
fn plugin_installed(inst: tauri::State<'_, Arc<Installer>>) -> serde_json::Value {
    serde_json::to_value(inst.installed_map()).unwrap_or(serde_json::Value::Null)
}

/// 下载并安装/升级。**阻塞**，前端应在异步调用后轮询 `plugin_progress`。
#[tauri::command]
async fn plugin_install(
    inst: tauri::State<'_, Arc<Installer>>,
    mgr: tauri::State<'_, Arc<PluginManager>>,
    id: String,
    app_version: String,
) -> Result<serde_json::Value, String> {
    let inst = inst.inner().clone();
    let mgr = mgr.inner().clone();
    // 放到阻塞线程池：下载可能几分钟，不能占 async runtime
    let res = tauri::async_runtime::spawn_blocking(move || {
        // ★ 升级前必须先停掉旧进程。
        // Windows 下运行中的 exe/dll 会被锁住，rename 目录会报
        // "另一个程序正在使用此文件 (os error 32)"，
        // 表现为"点了升级但什么都没发生"。
        let was_running = mgr
            .discover()
            .iter()
            .any(|p| p.id == id && p.phase == plugins::Phase::Ready);
        if was_running {
            mgr.stop(&id).map_err(|e| format!("停止旧版本失败: {e}"))?;
            // 给 OS 一点时间释放文件句柄（进程 kill 后句柄不是瞬间消失）
            std::thread::sleep(std::time::Duration::from_millis(800));
        }
        // 再清一次：was_running 只看"本实例托管的"，而升级失败的真正常见原因
        // 是上一轮留下的孤儿（新实例的 child 是 None，stop 根本管不到它）
        mgr.kill_orphans(&id);

        let info = match inst.install(&id, &app_version) {
            Ok(v) => v,
            Err(e) => {
                // 安装失败：把旧版本拉起来，别让用户"升个级反而没后端了"
                if was_running {
                    let _ = mgr.start(&id);
                }
                /*
                 * 文件被占用是升级路径上最常见的一种失败，而 `os error 32` /
                 * "另一个程序正在使用此文件" 对用户没有意义。
                 * 翻译成「发生了什么 + 现在能做什么」，原始错误附在括号里
                 * 供反馈时粘贴（不能丢，否则排查又得复现一次）。
                 */
                let msg = if e.contains("os error 32")
                    || e.contains("另一个程序正在使用此文件")
                    || e.contains("being used by another process")
                {
                    format!(
                        "插件文件仍被占用，升级没完成。已尝试自动停止旧版本；\
                         若反复失败，请关闭 TV 后重新打开再试一次。\n（原始错误：{e}）"
                    )
                } else {
                    e
                };
                return Err(msg);
            }
        };

        // 装完立刻启用 + 启动验证，失败就回滚
        let _ = mgr.set_enabled(&id, true);
        let started = mgr.start(&id).is_ok();
        let finalize = inst.finalize(&id, started);
        if !started {
            return Err("新版本启动失败，已回滚".to_string());
        }
        // finalize 失败不影响安装结果（只是备份没删掉）
        let _ = finalize;
        serde_json::to_value(info).map_err(|e| e.to_string())
    })
    .await
    .map_err(|e| format!("任务异常: {e}"))?;
    res
}

/// 轮询下载进度。
#[tauri::command]
fn plugin_progress(inst: tauri::State<'_, Arc<Installer>>) -> Progress {
    inst.progress()
}

#[tauri::command]
fn plugin_cancel(inst: tauri::State<'_, Arc<Installer>>) {
    inst.cancel()
}

/// 从本地 zip 导入（离线安装）。
///
/// <p>★ async：内部要 `extract_zip`（起 `tar.exe` 子进程解压），
/// 同步命令会把主线程占住到大包解压完 —— 用户看到"点导入后界面冻结"。
#[tauri::command]
async fn plugin_import(
    inst: tauri::State<'_, Arc<Installer>>,
    mgr: tauri::State<'_, Arc<PluginManager>>,
    path: String,
) -> Result<String, String> {
    let inst = inst.inner().clone();
    let mgr = mgr.inner().clone();
    tauri::async_runtime::spawn_blocking(move || {
        let id = inst.import_zip(std::path::Path::new(&path))?;
        let _ = mgr.start(&id);
        Ok(id)
    })
    .await
    .map_err(|e| format!("导入任务失败：{e}"))?
}

#[tauri::command]
async fn plugin_uninstall(
    inst: tauri::State<'_, Arc<Installer>>,
    mgr: tauri::State<'_, Arc<PluginManager>>,
    id: String,
) -> Result<(), String> {
    let inst = inst.inner().clone();
    let mgr = mgr.inner().clone();
    tauri::async_runtime::spawn_blocking(move || {
        // 先停进程再删目录，否则 Windows 会锁文件
        let _ = mgr.stop(&id);
        inst.uninstall(&id)
    })
    .await
    .map_err(|e| format!("卸载任务失败：{e}"))?
}

/// B4：无边框窗口的 Win11 圆角 + DWM 阴影。
///
/// tao 的 `decorations=false` 会同时去掉 `WS_CAPTION` 和 `WS_THICKFRAME`
/// （`window_state.rs` 实测），窗口既没有原生圆角也没有阴影。这里补两件：
/// 1) `DWMWA_WINDOW_CORNER_PREFERENCE = DWMWCP_ROUND`（Win11）
/// 2) `DwmExtendFrameIntoClientArea` 1px —— 让 DWM 继续画投影
///
/// 只在 main 窗口创建后调用。Win10 上这两个调用都会失败，忽略即可
/// （Win10 没有圆角，也不会多出 1px 边框）。
#[cfg(windows)]
fn apply_undecorated_frame(app: &tauri::AppHandle) {
    use tauri::Manager;
    use windows_sys::Win32::Graphics::Dwm::{
        DwmExtendFrameIntoClientArea, DwmSetWindowAttribute, DWMWA_WINDOW_CORNER_PREFERENCE,
    };
    use windows_sys::Win32::UI::Controls::MARGINS;

    let Some(w) = app.get_webview_window("main") else {
        return;
    };
    let Ok(hwnd) = w.hwnd() else {
        return;
    };
    // tauri 用 windows crate 的 HWND（newtype），windows-sys 是裸指针，同一个值。
    let hwnd = hwnd.0;

    unsafe {
        // 去掉 Win11 的 1px 窗口边框（2026-11-18「全屏四边漏光」的真凶）。
        // DWMWA_BORDER_COLOR=34，DWMWA_COLOR_NONE=0xFFFFFFFE。
        // 不影响圆角与投影；不设的话视频全屏时四条边各有一条浅色细线。
        let none: u32 = 0xFFFF_FFFE;
        let _ = DwmSetWindowAttribute(
            hwnd,
            34,
            &none as *const u32 as *const core::ffi::c_void,
            std::mem::size_of::<u32>() as u32,
        );
        // DWMWCP_ROUND = 2
        let pref: i32 = 2;
        let _ = DwmSetWindowAttribute(
            hwnd,
            DWMWA_WINDOW_CORNER_PREFERENCE as u32,
            &pref as *const i32 as *const core::ffi::c_void,
            std::mem::size_of::<i32>() as u32,
        );
        let margins = MARGINS {
            cxLeftWidth: 1,
            cxRightWidth: 1,
            cyTopHeight: 1,
            cyBottomHeight: 1,
        };
        let _ = DwmExtendFrameIntoClientArea(hwnd, &margins);
    }
}

/// 全屏时去掉 DWM 的 1px 边框（2026-11-18 用户报「播放页全屏四边漏光」）。
///
/// 根因：`apply_undecorated_frame` 为了拿 Win11 的圆角与投影，调了
/// `DwmExtendFrameIntoClientArea(1,1,1,1)` —— 代价是 DWM 会在窗口四周画
/// **1px 边框**。普通页面看不出来，全屏放视频时就是四条浅色细线。
///
/// 全屏期间把 margins 归零、圆角关掉（DONOTROUND）；退出全屏再按原样恢复，
/// 圆角与投影都还在。Win10 上这两个调用失败，忽略即可。
#[cfg(windows)]
fn set_dwm_frame_mode(app: &tauri::AppHandle, fullscreen: bool) {
    use tauri::Manager;
    use windows_sys::Win32::Graphics::Dwm::{
        DwmExtendFrameIntoClientArea, DwmSetWindowAttribute, DWMWA_WINDOW_CORNER_PREFERENCE,
    };
    use windows_sys::Win32::UI::Controls::MARGINS;

    let Some(w) = app.get_webview_window("main") else {
        return;
    };
    let Ok(hwnd) = w.hwnd() else {
        return;
    };
    let hwnd = hwnd.0;
    unsafe {
        // 边框色始终 NONE：全屏/窗口态都不要那 1px 浅线
        let none: u32 = 0xFFFF_FFFE;
        let _ = DwmSetWindowAttribute(
            hwnd,
            34,
            &none as *const u32 as *const core::ffi::c_void,
            std::mem::size_of::<u32>() as u32,
        );
        // DWMWCP_DONOTROUND = 1 / DWMWCP_ROUND = 2
        let pref: i32 = if fullscreen { 1 } else { 2 };
        let _ = DwmSetWindowAttribute(
            hwnd,
            DWMWA_WINDOW_CORNER_PREFERENCE as u32,
            &pref as *const i32 as *const core::ffi::c_void,
            std::mem::size_of::<i32>() as u32,
        );
        let edge = if fullscreen { 0 } else { 1 };
        let margins = MARGINS {
            cxLeftWidth: edge,
            cxRightWidth: edge,
            cyTopHeight: edge,
            cyBottomHeight: edge,
        };
        let _ = DwmExtendFrameIntoClientArea(hwnd, &margins);
    }
}

/// 监听窗口全屏状态（HTML 全屏、F11、窗口级命令三条路都覆盖）。
///
/// ★ 只改命令里的 DWM margins 不够：PC 点播走的是容器 `requestFullscreen()`，
///   由 Tauri 运行时把窗口切全屏，**不经过** `desktop_set_fullscreen`。
///   这里统一监听窗口事件，`is_fullscreen()` 变了就同步边框模式。
///
/// Linux 的缩放档位感知另见 `install_scale_watcher`（本函数只管 DWM 边框）。
#[cfg(windows)]
fn install_frame_mode_watcher(app: &tauri::AppHandle) {
    use std::sync::atomic::{AtomicBool, Ordering};
    use tauri::Manager;

    static LAST: AtomicBool = AtomicBool::new(false);
    let Some(w) = app.get_webview_window("main") else {
        return;
    };
    let handle = app.clone();
    w.on_window_event(move |event| {
        if !matches!(
            event,
            tauri::WindowEvent::Resized(_) | tauri::WindowEvent::ScaleFactorChanged { .. }
        ) {
            return;
        }
        let Some(win) = handle.get_webview_window("main") else {
            return;
        };
        let Ok(full) = win.is_fullscreen() else {
            return;
        };
        // 普通拖动缩放也会触发 Resized：只在真的跨过全屏边界时动 DWM
        if LAST.swap(full, Ordering::Relaxed) != full {
            set_dwm_frame_mode(&handle, full);
        }
    });
}

/// 壳 → 前端的缩放档位变化事件名。与前端 compat/deviceProfile.ts 的
/// SCALE_CHANGED_EVENT 同源；两端字面量由 tests/ui-scale.test.ts 锁住。
const SCALE_CHANGED_EVENT: &str = "tv-scale-changed";

/// 监听 device scale factor 变化，向前端派发一次缩放档位变化事件。
///
/// 前端事件契约（另一侧按此消费，字段名不要改）：
/// - `window.dispatchEvent(new CustomEvent(SCALE_CHANGED_EVENT, { detail }))`
/// - `detail.scale: number` —— 变化后的 device scale factor（如 1.0 / 1.25 / 1.5）
/// - 尾沿去抖：连续变化只在最后一次稳定 200ms 后派发一次。
///
/// ★ 为什么只派事件、不动 WebView 渲染缩放：WebKitGTK 按 device scale 渲染是
///   正确行为；页面 zoom（set_zoom / Ctrl+滚轮）与 device scale 正交，混用会
///   双重缩放 —— 两者绝不能互相模拟。
/// ★ 为什么不碰 `new_inner_size`、不做逻辑尺寸钳制：tao/tauri 在该事件后已按
///   默认值重设窗口内尺寸，Wayland 下窗口尺寸由合成器管理，逻辑尺寸会自然
///   跟随；按 tauri-runtime-wry 2.12 源码核对，本应用没有「逻辑尺寸不跟随」
///   的路径，壳侧再钳制反而多余（真机跨屏拖动待验收矩阵人工确认）。
/// ★ 为什么用尾沿去抖：跨缩放不同的屏幕拖动窗口（Hyprland 分数缩放
///   1.0/1.25/1.5 混插）时 ScaleFactorChanged 会连续触发甚至来回弹。每个事件
///   自增 GENERATION，到期线程只有代号仍等于当前值时才派发 —— 旧任务被新
///   事件作废，拖动途中不会每隔 200ms 派一发；LAST_DISPATCHED 再做一次幂等，
///   回弹到原档位不派发。
fn install_scale_watcher(app: &tauri::AppHandle) {
    use std::sync::atomic::{AtomicU32, AtomicU64, Ordering};
    use std::sync::Mutex;
    use tauri::Manager;

    // scale 存成 milli（×1000 的 u32），避免拿浮点当共享状态比较。
    static LAST_DISPATCHED: AtomicU32 = AtomicU32::new(0);
    static PENDING: Mutex<u32> = Mutex::new(0);
    // 事件代号：每次变化自增；到期线程核对，旧任务作废。
    static GENERATION: AtomicU64 = AtomicU64::new(0);

    let Some(w) = app.get_webview_window("main") else {
        return;
    };
    let Ok(cur) = w.scale_factor() else {
        return;
    };
    let cur_milli = (cur * 1000.0).round() as u32;
    LAST_DISPATCHED.store(cur_milli, Ordering::Relaxed);
    *PENDING.lock().unwrap() = cur_milli;

    let handle = app.clone();
    w.on_window_event(move |event| {
        let tauri::WindowEvent::ScaleFactorChanged { scale_factor, .. } = event else {
            return;
        };
        *PENDING.lock().unwrap() = (scale_factor * 1000.0).round() as u32;
        let gen = GENERATION.fetch_add(1, Ordering::SeqCst) + 1;
        let h = handle.clone();
        std::thread::spawn(move || {
            std::thread::sleep(std::time::Duration::from_millis(200));
            // 尾沿：期间又来事件则本任务直接作废，只有最后一个到期任务派发。
            let pending = *PENDING.lock().unwrap();
            if GENERATION.load(Ordering::SeqCst) != gen {
                return;
            }
            if LAST_DISPATCHED.swap(pending, Ordering::Relaxed) == pending {
                return;
            }
            let Some(wv) = h.get_webview_window("main") else {
                return;
            };
            let scale = pending as f64 / 1000.0;
            let _ = wv.eval(&format!(
                "window.dispatchEvent(new CustomEvent('{}',{{detail:{{scale:{scale}}}}}))",
                SCALE_CHANGED_EVENT
            ));
        });
    });
}

/// Linux 桌面：让 WebKit 的 MSE 用 OpenH264 解 H.264，而不是 gst-libav 的 avdec_h264。
///
/// 实测（webkit2gtk 2.54.3 + gstreamer 1.28.9）：默认 avdec_h264（rank 256）在 seek 后报
/// "Failed to send data for decoding"，整条管线作废、MediaSource sourceclose；
/// openh264dec（rank 64）提到它之前后，seek 恢复正常。VA-API 硬解仍排最前。
/// 最小复现与数据见 tmp/2026-12-19-webkit-kernel-research/。
#[cfg(target_os = "linux")]
fn prefer_openh264_decoder() {
    const RANK: &str = "vah264dec:280,vaapih264dec:280,openh264dec:260";
    let merged = match std::env::var("GST_PLUGIN_FEATURE_RANK") {
        Ok(prev) if !prev.trim().is_empty() => format!("{prev},{RANK}"),
        _ => RANK.to_string(),
    };
    // WebKit 的 web process 从父进程继承环境，必须在建 webview 之前设置。
    std::env::set_var("GST_PLUGIN_FEATURE_RANK", merged)
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    #[cfg(target_os = "linux")]
    prefer_openh264_decoder();
    tauri::Builder::default()
        // 文件选择器（导入插件包选 zip）。前端调 plugin:dialog|open，
        // 未注册时前端会退回 window.prompt 手打路径（2026-11-12 补）。
        .plugin(tauri_plugin_dialog::init())
        /*
         * 窗口状态（B3）：只存尺寸/位置/最大化。
         *
         * ★ 不能直接 .build()：默认 StateFlags::all() 含 VISIBLE。
         *   本应用「关闭 = 隐藏到托盘」（CloseRequested 里 hide），退出时窗口
         *   是 hidden，下次启动会恢复成 hidden —— 用户看不到窗口。
         * ★ 也不存 FULLSCREEN / DECORATIONS：播放器会切窗口全屏，
         *   存下来会让下次启动直接全屏；装饰由 B4 自己接管。
         *
         * ★ Wayland + 分数缩放单位审计（2026-12-17，按插件 2.5.0 源码核对）：
         *   保存走 inner_size()/outer_position()，恢复走
         *   set_size(PhysicalSize)/set_position(PhysicalPosition) —— 两端都是
         *   **物理像素**，不存在逻辑/物理错配。跨缩放会话（1.25 下关、1.0 下开）
         *   恢复同一物理足迹，内容逻辑密度随目标屏 scale 自然变化，这是预期语义，
         *   不做 scale 换算。Wayland 下 set_position 本就被合成器忽略，POSITION
         *   只是尽力而为，同样不算错配 —— 结论：插件行为正确，不加补偿代码。
         */
        .plugin(
            tauri_plugin_window_state::Builder::default()
                .with_state_flags(
                    tauri_plugin_window_state::StateFlags::SIZE
                        | tauri_plugin_window_state::StateFlags::POSITION
                        | tauri_plugin_window_state::StateFlags::MAXIMIZED,
                )
                .build(),
        )
        .setup(|app| {
            use tauri::Manager;

            // ★ 单实例必须最先：PluginManager::new 会按插件目录清理孤儿进程，
            // 第二个实例走到那里就会把第一个实例的 Java 后端杀掉。
            // 第二实例在这里直接结束，连插件目录都不会碰。
            if !single_instance::ensure(app.handle()) {
                println!("[single-instance] 已有实例在运行，已唤到前台并退出");
                std::process::exit(0);
            }

            let handle = app.handle().clone();

            // B4：无边框窗口的 Win11 圆角 + DWM 阴影。
            // 必须在这里做：窗口已由配置创建，但还没显示首帧。
            #[cfg(windows)]
            apply_undecorated_frame(&handle);
            #[cfg(windows)]
            install_frame_mode_watcher(&handle);

            // 分数缩放（Omarchy/Hyprland）：scale 档位变化通知前端重排。
            // 平台无关实现，DPI 档位切换同样受益。
            install_scale_watcher(&handle);

            let app_data = resolve_app_data(&handle);
            // curl 子进程（更新/插件下载）跟随应用内代理；与后端共用 policy.json
            egress::init(app_data.join("data").join("policy.json"));
            let root = resolve_plugins_root(&app_data);
            println!("[plugin] root = {}", root.display());
            println!("[plugin] data = {}", app_data.display());

            let mgr = Arc::new(PluginManager::new(root.clone(), app_data.clone()));
            app.manage(mgr.clone());

            // 托盘图标 + 右键菜单。失败只记日志：托盘不是应用能否使用的
            // 前提，不能因为图标资源缺失就让整个窗口起不来。
            match tray::init(&handle) {
                Ok(()) => println!("[tray] ready"),
                Err(e) => eprintln!("[tray] init failed: {e}"),
            }

            // 插件安装器：负责下载/校验/解压/原子替换/回滚。
            // 插件源优先读上次保存的 plugin-source.txt，便于自建镜像。
            let inst = Arc::new(Installer::new(root, app_data.clone()));
            if let Ok(saved) = std::fs::read_to_string(app_data.join("plugin-source.txt")) {
                let s = saved.trim();
                if !s.is_empty() {
                    let _ = inst.set_source(s);
                }
            }
            println!("[plugin] source = {}", inst.source());
            app.manage(inst);

            // 原画（mpv）会话：进程与 socket 在这里统一回收，前端只拿状态快照。
            app.manage(Arc::new(mpv::MpvManager::new()));

            // MCP 服务：给自动化冒烟用（截图/DOM/点击/插件控制）。
            // Linux 走 webkit_bridge（见 mcp.rs 的 bridge 门面），不需要端口。
            let mcp_state = Arc::new(mcp::McpState {
                plugins: mgr.clone(),
                app: handle.clone(),
            });
            match mcp::start(mcp_state) {
                Ok(p) => println!("[mcp] listening on http://127.0.0.1:{p}/mcp"),
                Err(e) => eprintln!("[mcp] start failed: {e}"),
            }

            // 自动启动「用户启用了」的插件。
            //
            // 注意不再无条件启动 required：用户可以把 apiserver 关掉、
            // 改连远端地址（NAS / 别人的服务器），这是合法形态。
            // 启没启用看 enabled.json（缺省取 manifest 的 autostart）。
            // 放在独立线程：JVM 启动要几秒，不能阻塞窗口显示。
            std::thread::spawn(move || {
                let list = mgr.discover();
                println!("[plugin] discovered {} plugin(s)", list.len());
                for p in &list {
                    println!(
                        "[plugin]   {} installed={} enabled={} required={} phase={:?}",
                        p.id, p.installed, p.enabled, p.required, p.phase
                    );
                }
                for p in list {
                    if !p.installed || !p.enabled {
                        continue;
                    }
                    println!("[plugin] starting {} ...", p.id);
                    // 注意：要用 start() 的返回值，不能用循环里 discover 出来的
                    // 旧 PluginState——那个的 port 还是 manifest 的默认值，
                    // 端口协商后的真实端口只在 start() 的返回里。
                    match mgr.start(&p.id) {
                        Err(e) => eprintln!("[plugin] start {} failed: {e}", p.id),
                        Ok(st) => println!("[plugin] {} ready on {}", st.id, st.port),
                    }
                }
            });
            // 冒烟/验收用：TV_NETDISK_LOGIN=quark|uc|115 时启动即弹登录窗（免手动点开）。
            if let Ok(prov) = std::env::var("TV_NETDISK_LOGIN") {
                if !prov.trim().is_empty() {
                    let handle = app.handle().clone();
                    let p = prov.trim().to_string();
                    std::thread::spawn(move || {
                        std::thread::sleep(std::time::Duration::from_millis(1200));
                        if let Err(e) = do_netdisk_login_open(&handle, &p) {
                            eprintln!("[netdisk] auto login window failed: {e}");
                        }
                    });
                }
            }
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            plugin_list,
            plugin_start,
            plugin_stop,
            plugin_set_enabled,
            backend_base,
            // 桌面端行为（托盘 / 关闭 / 重启后端）
            desktop_set_close_to_tray,
            desktop_hide_to_tray,
            desktop_quit,
            desktop_set_window_bg,
            desktop_set_cursor_visible,
            desktop_tray_hint_shown,
            desktop_reset_tray_hint,
            desktop_set_fullscreen,
            // 自绘标题栏（B4）：窗口按钮 / 拖拽 / 8 向缩放 / F11 / Ctrl+0
            desktop_window_minimize,
            desktop_window_toggle_maximize,
            desktop_window_close,
            desktop_window_start_drag,
            desktop_window_start_resize,
            desktop_window_toggle_fullscreen,
            desktop_window_reset_zoom,
            desktop_open_url,
            // 网盘扫码登录（内嵌 WebView 登录窗）
            netdisk_login_open,
            netdisk_login_cookies,
            netdisk_login_close,
            desktop_restart_backend,
            boot_info,
            mcp_status,
            // type 0 真浏览器解析（WebKitGTK 离屏 WebView）
            browser_sniff::sniff_media,
            browser_sniff::browser_sniff_available,
            // 原画（mpv）：外置窗口 + JSON IPC
            mpv::mpv_available,
            mpv::mpv_open,
            mpv::mpv_control,
            mpv::mpv_status,
            mpv::mpv_close,
            // 电源
            system_sleep,
            // 下载 / 更新 / 导入
            plugin_source,
            plugin_sources,
            // 私有仓令牌（插件源靠它读私有 GitHub）
            plugin_token_get,
            plugin_token_set,
            git_proxies_get,
            git_proxies_set,
            plugin_add_source,
            plugin_update_source,
            plugin_remove_source,
            plugin_select_source,
            plugin_test_source,
            plugin_import_manifest,
            plugin_set_source,
            plugin_index,
            plugin_installed,
            plugin_install,
            plugin_progress,
            plugin_cancel,
            plugin_import,
            plugin_uninstall
        ])
        .on_window_event(|window, event| {
            use tauri::Manager;
            if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                if window.label() != "main" {
                    return;
                }
                let app = window.app_handle();

                if tray::hint_seen(app) {
                    if tray::close_to_tray(app) {
                        // 默认行为：关闭 = 隐藏到托盘。
                        api.prevent_close();
                        // 真正隐藏到托盘时才收原画：首次关窗只是弹一次提示，窗口还开着，
                        // 这时候杀 mpv 会留下"网页已暂停、画面停在原地"的假死状态。
                        if let Some(m) = app.try_state::<Arc<mpv::MpvManager>>() {
                            m.shutdown();
                        }
                        if let Some(w) = app.get_webview_window(window.label()) {
                            let _ = w.eval("window.__tvPauseMedia?.()");
                        }
                        let _ = window.hide();
                    } else {
                        // 用户关了「最小化到托盘」→ 点 X 就是真退出。
                        // 显式 exit 而不是放任窗口关闭，是为了确保
                        // ExitRequested 一定触发、shutdown_all() 一定执行。
                        api.prevent_close();
                        app.exit(0);
                    }
                    return;
                }

                // 首次关闭：不隐藏，弹一次提示。标记由弹层挂载后回写
                // （desktop_tray_hint_shown）——先 eval，弹出来了才算展示过。
                api.prevent_close();
                if let Some(w) = app.get_webview_window(window.label()) {
                    let _ = w.eval("window.__tvTrayHint?.()");
                }
            }
        })
        .build(tauri::generate_context!())
        .expect("error while building tauri application")
        .run(|app_handle, event| {
            // 退出时杀掉所有 sidecar，避免留孤儿 Java 进程
            if let tauri::RunEvent::ExitRequested { .. } = event {
                use tauri::Manager;
                if let Some(mgr) = app_handle.try_state::<Arc<PluginManager>>() {
                    mgr.shutdown_all();
                }
                if let Some(m) = app_handle.try_state::<Arc<mpv::MpvManager>>() {
                    m.shutdown();
                }
            }
        });
}

#[cfg(test)]
mod netdisk_login_tests {
    use super::*;

    #[test]
    fn login_pages_cover_supported_providers() {
        assert_eq!(netdisk_login_url("quark"), Some("https://pan.quark.cn/"));
        assert_eq!(netdisk_login_url("uc"), Some("https://drive.uc.cn/"));
        assert_eq!(netdisk_login_url("115"), Some("https://115.com/"));
        // 只有接入扫码登录的这三家；其余网盘走手动粘贴，不该误开登录窗。
        assert_eq!(netdisk_login_url("baidu"), None);
    }

    #[test]
    fn cookie_domain_filters_third_party_cookies() {
        assert_eq!(netdisk_cookie_domain("115"), "115.com");
        assert_eq!(netdisk_cookie_domain("quark"), "quark.cn");
        assert_eq!(netdisk_cookie_domain("uc"), "uc.cn");
    }

    #[test]
    fn ready_115_requires_uid_cid_seid() {
        // 官方 QR SDK 的判据：UID/CID/SEID 齐全；只有一部分 = 扫码/手机确认还没走完。
        assert!(!netdisk_ready("115", &[("UID", "1"), ("CID", "2")]));
        assert!(!netdisk_ready(
            "115",
            &[("UID", "1"), ("CID", "2"), ("SEID", "")]
        ));
        assert!(!netdisk_ready("115", &[("__puus", "x")]));
        assert!(netdisk_ready(
            "115",
            &[("UID", "1"), ("CID", "2"), ("SEID", "3"), ("KID", "4")]
        ));
    }

    #[test]
    fn ready_quark_uc_still_only_needs_puus() {
        assert!(netdisk_ready("quark", &[("__puus", "x")]));
        assert!(netdisk_ready("uc", &[("__puus", "y")]));
        assert!(!netdisk_ready("quark", &[("__puus", "")]));
        // 未接入扫码登录的网盘不会被误判成 ready。
        assert!(!netdisk_ready("unknown", &[("__puus", "x")]));
    }
}
