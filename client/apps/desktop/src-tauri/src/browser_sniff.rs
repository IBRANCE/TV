//! type 0（WebView 嗅探）的桌面端真浏览器实现。
//!
//! 服务端的 type 0 只能抓 HTML 用正则找地址（`ApiServer.tryPageSniff`），纯 JS 拼出来的
//! 播放地址永远拿不到。桌面端本来就跑在 GTK 主循环里，这里用 WebKitGTK 开一个**离屏**
//! WebView 打开播放页，监听 `resource-load-started` / `decide-policy` 收媒体请求。
//!
//! ★ 为什么必须回主线程建 WebView：WebKit 的 widget 生命周期绑定 GTK 主上下文，
//!   在命令线程创建会直接断言失败。命令线程只负责 `run_on_main_thread` 派发 + 阻塞收结果
//!   （与 `webkit_bridge.rs` 的线程模型一致）。
//!
//! ★ 为什么用临时 `WebContext::new_ephemeral()`：主 WebView 的 cookie / 缓存不能
//!   被嗅探页面污染，反过来也一样。ephemeral 上下文自带独立的 WebsiteDataManager 与
//!   网络进程，销毁 WebView 后随之释放，不落盘。
// 命令函数按 target_os 分两支，Linux 分支必须显式 return（否则另一支会变成尾表达式，
// 在 Linux 上函数返回类型对不上）。clippy 会误报 needless_return。
#![allow(clippy::needless_return)]

use std::sync::mpsc;
use std::time::{Duration, Instant};

use serde::Serialize;

/// 与前端约定的来源标记：前端据此显示「内置浏览器」。
const FROM: &str = "webkit";
const DEFAULT_TIMEOUT_MS: u64 = 10_000;
/// 下限防调用方传 0；上限保证即使前端传错也不会把页面挂十几分钟。
const MIN_TIMEOUT_MS: u64 = 2_000;
const MAX_TIMEOUT_MS: u64 = 20_000;
/// 首个媒体请求到达后继续收一段时间：HLS 先请求 master.m3u8 再请求分片，
/// 立刻收工会把优先级更低的 .ts 当成结果。
const SETTLE_MS: u64 = 700;
/// 页面 load-finished 后再等一会儿：很多播放器在 DOMContentLoaded 之后才发 XHR。
const LATE_MS: u64 = 2_000;
const DEFAULT_UA: &str =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15";

/// `sniff_media` 的返回结构（字段名与前端 `BrowserSniffResult` 对齐）。
#[derive(Clone, Debug, Serialize, PartialEq)]
pub struct SniffResult {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub url: Option<String>,
    /// 采集到的全部候选（去重、按发现顺序），排错时比单个 url 有用。
    pub candidates: Vec<String>,
    pub from: String,
    /// 从发起嗅探到收工的总耗时，报告与用户提示都用它。
    pub ms: u64,
    /// 播放器直接可用的 JSON header 字符串（Referer=播放页 + 嗅探用的 UA）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub header: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub msg: Option<String>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum MediaKind {
    Hls,
    Dash,
    Mp4,
    Webm,
    Flv,
    Mkv,
    Ts,
}

impl MediaKind {
    /// 数值越大越优先。单个 .ts 分片离开清单播不了，所以排在最后；
    /// .m3u8 是唯一能直接喂给 hls.js 的入口，排第一。
    fn rank(self) -> u8 {
        match self {
            MediaKind::Hls => 6,
            MediaKind::Dash => 5,
            MediaKind::Mp4 => 4,
            MediaKind::Webm => 3,
            MediaKind::Flv => 2,
            MediaKind::Mkv => 1,
            MediaKind::Ts => 0,
        }
    }
}

#[derive(Clone, Debug, PartialEq)]
struct Candidate {
    url: String,
    kind: MediaKind,
}

/// 把任意请求 URL 归一成媒体类型；不是媒体返回 None。
///
/// 只认 http(s)：`blob:` / `data:` / `about:` 都不是能交给播放器的地址。
/// MIME 只作兜底——很多 CDN 的媒体 URL 没有扩展名（`/stream?id=1`），
/// 但响应头会写 `application/vnd.apple.mpegurl`。
fn classify_media(url: &str, mime: Option<&str>) -> Option<MediaKind> {
    let u = url.trim();
    let lower = u.to_ascii_lowercase();
    if !(lower.starts_with("http://") || lower.starts_with("https://")) {
        return None;
    }
    if let Some(k) = kind_from_path(&lower) {
        return Some(k);
    }
    mime.and_then(kind_from_mime)
}

fn kind_from_path(lower: &str) -> Option<MediaKind> {
    // 先去掉 fragment 再去 query：分片地址常见 `seg.ts?token=…`，
    // 反过来先切 query 也能对，但没有 query 时 `#t=10` 会把后缀吃掉。
    let no_frag = lower.split('#').next().unwrap_or(lower);
    let path = no_frag.split('?').next().unwrap_or(no_frag);
    let last = path.rsplit('/').next().unwrap_or(path);
    let ext = last.rsplit_once('.')?.1;
    match ext {
        "m3u8" => Some(MediaKind::Hls),
        "mpd" => Some(MediaKind::Dash),
        "mp4" | "m4v" => Some(MediaKind::Mp4),
        "webm" => Some(MediaKind::Webm),
        "flv" => Some(MediaKind::Flv),
        "mkv" => Some(MediaKind::Mkv),
        "ts" => Some(MediaKind::Ts),
        _ => None,
    }
}

fn kind_from_mime(raw: &str) -> Option<MediaKind> {
    let m = raw.split(';').next().unwrap_or("").trim().to_ascii_lowercase();
    match m.as_str() {
        "application/vnd.apple.mpegurl" | "application/x-mpegurl" | "audio/mpegurl"
        | "audio/x-mpegurl" => Some(MediaKind::Hls),
        "application/dash+xml" => Some(MediaKind::Dash),
        "video/mp4" | "video/x-m4v" => Some(MediaKind::Mp4),
        "video/webm" => Some(MediaKind::Webm),
        "video/x-flv" | "video/flv" => Some(MediaKind::Flv),
        "video/x-matroska" => Some(MediaKind::Mkv),
        "video/mp2t" => Some(MediaKind::Ts),
        _ => None,
    }
}

fn push_candidate(list: &mut Vec<Candidate>, url: &str, mime: Option<&str>) {
    let Some(kind) = classify_media(url, mime) else {
        return;
    };
    if list.iter().any(|c| c.url == url) {
        return;
    }
    list.push(Candidate {
        url: url.to_string(),
        kind,
    });
}

fn best_candidate(list: &[Candidate]) -> Option<&Candidate> {
    list.iter()
        .enumerate()
        .max_by_key(|(i, c)| (c.kind.rank(), std::cmp::Reverse(*i)))
        .map(|(_, c)| c)
}

fn candidate_urls(list: &[Candidate]) -> Vec<String> {
    list.iter().map(|c| c.url.clone()).collect()
}

fn build_header(page_url: &str, ua: &str) -> String {
    serde_json::json!({ "Referer": page_url, "User-Agent": ua }).to_string()
}

fn effective_timeout(ms: Option<u64>) -> u64 {
    ms.unwrap_or(DEFAULT_TIMEOUT_MS)
        .clamp(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
}

#[cfg(test)]
fn is_http_url(url: &str) -> bool {
    let l = url.trim().to_ascii_lowercase();
    l.starts_with("http://") || l.starts_with("https://")
}

/// 命令入口：`sniff_media(url, timeout_ms)`。
///
/// 同步命令默认跑在主线程，这里必须 `async` + `spawn_blocking`：命令线程要阻塞等
/// GTK 主线程回包，占住主线程会直接死锁。
#[tauri::command]
pub async fn sniff_media(
    app: tauri::AppHandle,
    url: String,
    timeout_ms: Option<u64>,
) -> Result<SniffResult, String> {
    #[cfg(target_os = "linux")]
    {
        return tauri::async_runtime::spawn_blocking(move || linux::sniff(&app, &url, timeout_ms))
            .await
            .map_err(|e| format!("内置浏览器任务异常: {e}"))?;
    }
    #[cfg(not(target_os = "linux"))]
    {
        let _ = (app, url, timeout_ms);
        Err("内置浏览器解析仅支持 Linux 桌面端".to_string())
    }
}

/// 可用性探测：前端在接入解析链路前先问一次，命令不存在（旧桌面端）时静默降级。
///
/// 只看 GTK 是否初始化——WebKitGTK 是 Tauri 的硬依赖，能跑到这里就说明动态库在；
/// 真正建 WebView 失败会在 `sniff_media` 里返回可读错误。
#[tauri::command]
pub fn browser_sniff_available() -> bool {
    #[cfg(target_os = "linux")]
    {
        return linux::available();
    }
    #[cfg(not(target_os = "linux"))]
    {
        false
    }
}

#[cfg(target_os = "linux")]
mod linux {
    use super::*;
    use std::cell::RefCell;
    use std::rc::Rc;

    use gtk::prelude::*;
    use webkit2gtk::glib::{self, ControlFlow};
    use webkit2gtk::{
        PolicyDecisionExt, PolicyDecisionType, ResponsePolicyDecisionExt, SettingsExt,
        URIResponseExt, URIRequestExt, WebResourceExt, WebViewExt,
    };

    /// 同一次嗅探的收工原因。区分「页面正常但没媒体」和「基础设施失败」，
    /// 前端前者可以继续换线，后者要提示用户环境问题。
    enum Outcome {
        Media,
        NoMedia,
        Failed(String),
    }

    struct SniffRun {
        wv: Option<webkit2gtk::WebView>,
        win: Option<gtk::OffscreenWindow>,
        tx: Option<mpsc::Sender<Result<SniffResult, String>>>,
        started: Instant,
        page_url: String,
        ua: String,
        candidates: Vec<Candidate>,
        done: bool,
        settle_scheduled: bool,
        late_scheduled: bool,
    }

    pub fn available() -> bool {
        gtk::is_initialized()
    }

    /// 播放页地址安全判定：与后端 UrlSafety 的底线一致，拒绝回环/私网/link-local。
    /// 只判字面 IP 与 localhost；域名交给 WebKit 自己的 DNS（服务端 DoH 不在这里复用）。
    pub(crate) fn is_safe_page_url(raw: &str) -> bool {
        use std::net::IpAddr;
        // 集成测试用 127.0.0.1 的 mock server；只让测试构建显式放行，生产代码永远走下面的拒绝。
        #[cfg(test)]
        if std::env::var("MEOW_SNIFF_ALLOW_PRIVATE").ok().as_deref() == Some("1") {
            return is_http_url(raw);
        }
        let Ok(u) = url::Url::parse(raw) else {
            return false;
        };
        if !matches!(u.scheme(), "http" | "https") {
            return false;
        }
        let Some(host) = u.host_str() else {
            return false;
        };
        let host = host.trim_matches(['[', ']']);
        if host.eq_ignore_ascii_case("localhost")
            || host.ends_with(".localhost")
            || host.ends_with(".local")
            || host.ends_with(".internal")
        {
            return false;
        }
        if let Ok(ip) = host.parse::<IpAddr>() {
            return is_public_ip(ip);
        }
        true
    }

    fn is_public_ip(ip: std::net::IpAddr) -> bool {
        use std::net::IpAddr;
        match ip {
            IpAddr::V4(v4) => {
                let o = v4.octets();
                !(v4.is_private()
                    || v4.is_loopback()
                    || v4.is_link_local()
                    || v4.is_broadcast()
                    || v4.is_unspecified()
                    || v4.is_multicast()
                    // CGNAT 100.64/10
                    || (o[0] == 100 && (o[1] & 0b1100_0000) == 64)
                    // benchmark 198.18/15
                    || (o[0] == 198 && (o[1] & 0b1111_1110) == 18))
            }
            IpAddr::V6(v6) => {
                if let Some(v4) = v6.to_ipv4_mapped() {
                    return is_public_ip(IpAddr::V4(v4));
                }
                let s = v6.segments();
                !(v6.is_loopback()
                    || v6.is_unspecified()
                    || v6.is_multicast()
                    // unique local fc00::/7
                    || (s[0] & 0xfe00) == 0xfc00
                    // link-local fe80::/10
                    || (s[0] & 0xffc0) == 0xfe80)
            }
        }
    }

    pub fn sniff(
        app: &tauri::AppHandle,
        url: &str,
        timeout_ms: Option<u64>,
    ) -> Result<SniffResult, String> {
        let page = url.trim().to_string();
        if !is_safe_page_url(&page) {
            return Err("播放页不是 http(s) 地址，内置浏览器无法打开".to_string());
        }
        let started = Instant::now();
        // 调用方已经拿到媒体地址（极少数源会把直链写进 parse 线路）就别再开浏览器。
        if let Some(kind) = classify_media(&page, None) {
            let c = Candidate {
                url: page.clone(),
                kind,
            };
            return Ok(SniffResult {
                ok: true,
                url: Some(page.clone()),
                candidates: candidate_urls(&[c]),
                from: FROM.to_string(),
                ms: started.elapsed().as_millis() as u64,
                // 没开浏览器，不知道播放页的 Referer；宁可留空让调用方保留原 header，
                // 也不要把媒体地址自己当 Referer（部分 CDN 会因此 403）。
                header: None,
                msg: None,
            });
        }
        if !available() {
            return Err("内置浏览器不可用（GTK 主循环未初始化）".to_string());
        }
        let timeout = effective_timeout(timeout_ms);
        let (tx, rx) = mpsc::channel();
        let page_for_main = page.clone();
        app.run_on_main_thread(move || {
            if let Err(e) = start(&page_for_main, timeout, started, tx.clone()) {
                let _ = tx.send(Err(e));
            }
        })
        .map_err(|e| format!("无法调度内置浏览器到 GTK 主线程: {e}"))?;
        // 比内部定时器多留 2 秒：主循环偶发卡顿时不至于把已成功的嗅探判超时；
        // 真超时了内部定时器也会销毁 WebView，这里只负责先给用户回包。
        match rx.recv_timeout(Duration::from_millis(timeout + 2_000)) {
            Ok(r) => r,
            Err(_) => Err(format!("内置浏览器解析超时（{}ms）", timeout)),
        }
    }

    /// 在 GTK 主线程创建离屏 WebView 并挂信号；立即返回，不阻塞事件循环。
    fn start(
        page: &str,
        timeout: u64,
        started: Instant,
        tx: mpsc::Sender<Result<SniffResult, String>>,
    ) -> Result<(), String> {
        if !gtk::is_initialized() {
            return Err("GTK 未初始化，无法创建内置浏览器".to_string());
        }
        let ctx = webkit2gtk::WebContext::new_ephemeral();
        let settings = webkit2gtk::Settings::builder()
            .enable_javascript(true)
            .enable_mediasource(true)
            // 纯嗅探不渲染：关掉硬件加速可以避开无 GPU/无 DMA-BUF 环境的崩溃，
            // 也少一层显存占用（POC 在无显示环境必须额外关 DMABUF 才能跑）。
            .hardware_acceleration_policy(webkit2gtk::HardwareAccelerationPolicy::Never)
            // 播放器脚本必须能无手势 play()，否则 @click 之前不会请求清单。
            .media_playback_requires_user_gesture(false)
            .media_playback_allows_inline(true)
            .build();
        let wv = webkit2gtk::WebView::builder()
            .web_context(&ctx)
            .settings(&settings)
            .build();
        let win = gtk::OffscreenWindow::new();
        win.set_default_size(1280, 900);
        win.add(&wv);

        let ua = WebViewExt::settings(&wv)
            .and_then(|s| s.user_agent())
            .map(|s| s.to_string())
            .unwrap_or_else(|| DEFAULT_UA.to_string());
        let run = Rc::new(RefCell::new(SniffRun {
            wv: Some(wv.clone()),
            win: Some(win.clone()),
            tx: Some(tx),
            started,
            page_url: page.to_string(),
            ua,
            candidates: Vec::new(),
            done: false,
            settle_scheduled: false,
            late_scheduled: false,
        }));

        // 主资源与 XHR 都会走这里；request 的 uri 比 resource 更早可用。
        let r = run.clone();
        wv.connect_resource_load_started(move |_wv, resource, request| {
            let uri = request
                .uri()
                .or_else(|| resource.uri())
                .map(|s| s.to_string());
            let mime = resource
                .response()
                .and_then(|resp| resp.mime_type())
                .map(|s| s.to_string());
            if let Some(uri) = uri {
                on_candidate(&r, &uri, mime.as_deref());
            }
        });

        // 有些媒体请求没有扩展名，只有响应头（application/vnd.apple.mpegurl）。
        // 另外 window.open 弹窗没有 create 处理器，统一拒掉，避免广告窗抢占。
        let r = run.clone();
        wv.connect_decide_policy(move |_wv, decision, kind| {
            match kind {
                PolicyDecisionType::Response => {
                    if let Some(resp) = decision.downcast_ref::<webkit2gtk::ResponsePolicyDecision>() {
                        if let Some(response) = resp.response() {
                            let uri = response.uri().map(|s| s.to_string());
                            let mime = response.mime_type().map(|s| s.to_string());
                            if let Some(uri) = uri {
                                on_candidate(&r, &uri, mime.as_deref());
                            }
                        }
                    }
                    false
                }
                PolicyDecisionType::NewWindowAction => {
                    decision.ignore();
                    true
                }
                _ => false,
            }
        });

        let r = run.clone();
        wv.connect_load_changed(move |_wv, event| {
            if event != webkit2gtk::LoadEvent::Finished {
                return;
            }
            let mut run = r.borrow_mut();
            if run.done || run.late_scheduled || !run.candidates.is_empty() {
                return;
            }
            run.late_scheduled = true;
            drop(run);
            // 页面本身加载完了，但播放器常常在 load 之后才发 XHR。
            let r2 = r.clone();
            glib::timeout_add_local(Duration::from_millis(LATE_MS), move || {
                finish(&r2, Outcome::NoMedia);
                ControlFlow::Break
            });
        });

        let r = run.clone();
        wv.connect_load_failed(move |_wv, _event, uri, err| {
            // 已经收工或已经抓到候选：这次失败可能只是某个 iframe/子资源，别推翻结果。
            let skip = {
                let run = r.borrow();
                run.done || !run.candidates.is_empty()
            };
            if !skip {
                finish(
                    &r,
                    Outcome::Failed(format!("播放页加载失败：{uri}（{err}）")),
                );
            }
            false
        });

        let r = run.clone();
        wv.connect_web_process_terminated(move |_wv, reason| {
            finish(
                &r,
                Outcome::Failed(format!("内置浏览器进程退出：{reason:?}")),
            );
        });

        win.show_all();
        wv.load_uri(page);

        // 总超时：无论加载卡在哪一步，都必须销毁 WebView 并回包。
        let r = run.clone();
        glib::timeout_add_local(Duration::from_millis(timeout), move || {
            finish(&r, Outcome::Failed(format!("内置浏览器解析超时（{timeout}ms）")));
            ControlFlow::Break
        });
        Ok(())
    }

    fn on_candidate(run: &Rc<RefCell<SniffRun>>, url: &str, mime: Option<&str>) {
        let mut r = run.borrow_mut();
        if r.done {
            return;
        }
        let before = r.candidates.len();
        push_candidate(&mut r.candidates, url, mime);
        if r.settle_scheduled || r.candidates.len() == before {
            return;
        }
        r.settle_scheduled = true;
        drop(r);
        let r2 = run.clone();
        glib::timeout_add_local(Duration::from_millis(SETTLE_MS), move || {
            finish(&r2, Outcome::Media);
            ControlFlow::Break
        });
    }

    /// 收工：先把 `done` 置位（信号可能重入），再拆 WebView 并回传结果。
    ///
    /// 先 `take()` 掉 wv/win 再 drop，是为了断开 `WebView → 信号闭包 → Rc<Run>` 的
    /// 引用环；否则每嗅探一次都会把 WebView 泄漏到进程退出。
    fn finish(run: &Rc<RefCell<SniffRun>>, outcome: Outcome) {
        let (tx, wv, win, result) = {
            let mut r = run.borrow_mut();
            if r.done {
                return;
            }
            r.done = true;
            let ms = r.started.elapsed().as_millis() as u64;
            let candidates = std::mem::take(&mut r.candidates);
            let result = match outcome {
                Outcome::Media if !candidates.is_empty() => {
                    let best = best_candidate(&candidates).expect("非空候选必然有最优");
                    Ok(SniffResult {
                        ok: true,
                        url: Some(best.url.clone()),
                        candidates: candidate_urls(&candidates),
                        from: FROM.to_string(),
                        ms,
                        header: Some(build_header(&r.page_url, &r.ua)),
                        msg: None,
                    })
                }
                Outcome::NoMedia => Ok(SniffResult {
                    ok: false,
                    url: None,
                    candidates: Vec::new(),
                    from: FROM.to_string(),
                    ms,
                    header: None,
                    msg: Some("内置浏览器没有捕获到媒体请求（页面可能没有触发播放）".to_string()),
                }),
                Outcome::Failed(e) => Err(e),
                // Media 但候选为空（理论上不会发生）：按没抓到处理，别给前端空 url。
                Outcome::Media => Ok(SniffResult {
                    ok: false,
                    url: None,
                    candidates: Vec::new(),
                    from: FROM.to_string(),
                    ms,
                    header: None,
                    msg: Some("内置浏览器没有捕获到媒体地址".to_string()),
                }),
            };
            (r.tx.take(), r.wv.take(), r.win.take(), result)
        };
        // 拆 WebView 必须在**释放 RefCell 借用之后**：try_close / close 会同步触发
        // load-failed / web-process-terminated，回调里还要 borrow() 检查 done。
        if let Some(wv) = &wv {
            wv.stop_loading();
            wv.try_close();
        }
        if let Some(win) = &win {
            // close() 是安全封装，等价于 destroy()；gtk 0.18 里 destroy 标了 unsafe。
            win.close();
        }
        // wv/win 是最后一批 Rust 引用：drop 后 WebView 才能 finalize，
        // 挂在它上面的信号闭包（持有 Rc<SniffRun>）也随之释放。
        drop(wv);
        drop(win);
        if let Some(tx) = tx {
            let _ = tx.send(result);
        }
    }

    /// 引擎级回归：真实创建离屏 WebView，验证 JS fetch 的 m3u8 能被抓到。
    ///
    /// 默认 ignore：需要可用的 GTK 显示（本机 DISPLAY=:0 / Wayland）。CI 或纯
    /// headless 环境没有显示，跳过不影响常规 `cargo test`。手动跑：
    /// `DISPLAY=:0 cargo test --ignored browser_sniff::linux`。
    #[cfg(test)]
    mod runtime_tests {
        use super::*;
        use std::io::{Read, Write};
        use std::net::{SocketAddr, TcpListener, TcpStream};
        use std::sync::atomic::{AtomicBool, Ordering};
        use std::sync::Arc;
        use std::thread;

        const PAGE: &str = r#"<html><body><h1>sniff</h1><script>
setTimeout(function(){ fetch("/stream.m3u8").then(function(r){ return r.text() }) }, 150)
</script></body></html>"#;
        const EMPTY_PAGE: &str = "<html><body><h1>no media here</h1></body></html>";

        struct Server {
            addr: SocketAddr,
            stop: Arc<AtomicBool>,
            handle: Option<thread::JoinHandle<()>>,
        }

        impl Drop for Server {
            fn drop(&mut self) {
                self.stop.store(true, Ordering::Relaxed);
                let _ = TcpStream::connect(self.addr);
                if let Some(h) = self.handle.take() {
                    let _ = h.join();
                }
            }
        }

        fn serve() -> (Server, String) {
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            std::env::set_var("MEOW_SNIFF_ALLOW_PRIVATE", "1");
            let addr = listener.local_addr().unwrap();
            listener.set_nonblocking(true).unwrap();
            let stop = Arc::new(AtomicBool::new(false));
            let stop2 = stop.clone();
            let handle = thread::spawn(move || {
                while !stop2.load(Ordering::Relaxed) {
                    match listener.accept() {
                        Ok((mut s, _)) => {
                            let mut buf = [0u8; 4096];
                            let n = s.read(&mut buf).unwrap_or(0);
                            let req = String::from_utf8_lossy(&buf[..n]).to_string();
                            let (ctype, body) = if req.contains("stream.m3u8") {
                                ("application/vnd.apple.mpegurl", "#EXTM3U\n".to_string())
                            } else if req.contains("empty") {
                                ("text/html; charset=utf-8", EMPTY_PAGE.to_string())
                            } else if req.contains("hang") {
                                // 拖住响应，让总超时路径真的被触发；分片 sleep 以便 Drop 时能退出。
                                for _ in 0..160 {
                                    if stop2.load(Ordering::Relaxed) {
                                        break;
                                    }
                                    thread::sleep(Duration::from_millis(50));
                                }
                                continue;
                            } else {
                                ("text/html; charset=utf-8", PAGE.to_string())
                            };
                            let resp = format!(
                                "HTTP/1.1 200 OK\r\nContent-Type: {ctype}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                                body.len()
                            );
                            let _ = s.write_all(resp.as_bytes());
                        }
                        Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                            thread::sleep(Duration::from_millis(5));
                        }
                        Err(_) => break,
                    }
                }
            });
            (
                Server {
                    addr,
                    stop,
                    handle: Some(handle),
                },
                format!("http://127.0.0.1:{}", addr.port()),
            )
        }

        /// 进程树 RSS（KB）：WebKit 的 WebProcess / NetworkProcess 是子进程，只看自身会低估。
        fn tree_rss_kb() -> u64 {
            use std::collections::HashMap;
            let me = std::process::id();
            let mut rows: HashMap<u32, (u32, u64)> = HashMap::new();
            let Ok(rd) = std::fs::read_dir("/proc") else {
                return 0;
            };
            for e in rd.flatten() {
                let Some(pid) = e
                    .file_name()
                    .to_str()
                    .and_then(|s| s.parse::<u32>().ok())
                else {
                    continue;
                };
                let Ok(status) = std::fs::read_to_string(format!("/proc/{pid}/status")) else {
                    continue;
                };
                let mut ppid = 0u32;
                let mut rss = 0u64;
                for line in status.lines() {
                    if let Some(v) = line.strip_prefix("PPid:") {
                        ppid = v.trim().parse().unwrap_or(0);
                    } else if let Some(v) = line.strip_prefix("VmRSS:") {
                        rss = v
                            .split_whitespace()
                            .next()
                            .and_then(|s| s.parse().ok())
                            .unwrap_or(0);
                    }
                }
                rows.insert(pid, (ppid, rss));
            }
            let mut total = rows.get(&me).map(|r| r.1).unwrap_or(0);
            let mut frontier = vec![me];
            while let Some(parent) = frontier.pop() {
                for (pid, (ppid, rss)) in &rows {
                    if *ppid == parent && *pid != me {
                        total += rss;
                        frontier.push(*pid);
                    }
                }
            }
            total
        }

        fn pump(
            rx: &mpsc::Receiver<Result<SniffResult, String>>,
            secs: u64,
        ) -> (Result<SniffResult, String>, u64) {
            let deadline = Instant::now() + Duration::from_secs(secs);
            let ctx = glib::MainContext::default();
            let mut peak_kb = 0;
            loop {
                while ctx.iteration(false) {}
                peak_kb = peak_kb.max(tree_rss_kb());
                match rx.try_recv() {
                    Ok(r) => return (r, peak_kb),
                    Err(mpsc::TryRecvError::Empty) => {}
                    Err(mpsc::TryRecvError::Disconnected) => {
                        return (Err("通道断开".into()), peak_kb)
                    }
                }
                if Instant::now() > deadline {
                    return (Err("等待结果超时".into()), peak_kb);
                }
                thread::sleep(Duration::from_millis(5));
            }
        }

        fn sniff_once(
            page: &str,
            timeout: u64,
            wait_secs: u64,
        ) -> (Result<SniffResult, String>, u64) {
            let (tx, rx) = mpsc::channel();
            start(page, timeout, Instant::now(), tx).expect("创建离屏 WebView");
            pump(&rx, wait_secs)
        }

        /// 等 WebView 销毁后的进程树回落，返回回落后的 RSS（KB）。
        fn wait_release(peak_kb: u64) -> u64 {
            let ctx = glib::MainContext::default();
            let deadline = Instant::now() + Duration::from_secs(5);
            let mut after_kb = tree_rss_kb();
            while Instant::now() < deadline {
                while ctx.iteration(false) {}
                after_kb = tree_rss_kb();
                if after_kb * 2 < peak_kb {
                    break;
                }
                thread::sleep(Duration::from_millis(20));
            }
            after_kb
        }

        /// Gtk 只能在同一个线程初始化，三种场景必须放在同一个 #[test] 里顺序跑。
        #[test]
        #[ignore = "需要 GTK 显示；DISPLAY=:0 cargo test --ignored browser_sniff::linux"]
        fn 离屏_webview_的三种收工路径() {
            if gtk::init().is_err() {
                panic!("gtk init 失败（需要 DISPLAY / WAYLAND_DISPLAY）");
            }
            let (_server, base) = serve();

            // 1) 成功：页面 JS fetch 的 m3u8 被 resource-load-started 抓到。
            let page = format!("{base}/page.html");
            let (r, peak_kb) = sniff_once(&page, 8_000, 12);
            let r = r.expect("应拿到嗅探结果");
            println!(
                "[sniff] ok={} ms={} peak_tree_rss={}MB url={:?}",
                r.ok,
                r.ms,
                peak_kb / 1024,
                r.url
            );
            assert!(r.ok, "应成功：{r:?}");
            assert_eq!(r.from, "webkit");
            let url = r.url.expect("必须有 url");
            assert!(url.ends_with("/stream.m3u8"), "url={url}");
            assert!(r.ms < 8_000, "应在超时前收工: {}ms", r.ms);
            let header: serde_json::Value =
                serde_json::from_str(r.header.as_deref().unwrap()).unwrap();
            assert_eq!(header["Referer"], page);

            // 销毁验证：WebProcess / NetworkProcess 应退出，进程树至少回落到峰值一半。
            let after_kb = wait_release(peak_kb);
            println!(
                "[sniff] released: peak={}MB after={}MB",
                peak_kb / 1024,
                after_kb / 1024
            );
            assert!(
                after_kb * 2 < peak_kb,
                "销毁后进程树未回落：peak={}MB after={}MB",
                peak_kb / 1024,
                after_kb / 1024
            );

            // 2) 页面正常加载但没有媒体请求 → ok:false（调用方继续换线）。
            let empty = format!("{base}/empty.html");
            let (r, _) = sniff_once(&empty, 8_000, 12);
            let r = r.expect("没有媒体也应正常收工，而不是抛错");
            assert!(!r.ok);
            assert!(r.url.is_none());
            assert!(
                r.msg.as_deref().unwrap_or("").contains("没有捕获"),
                "msg={:?}",
                r.msg
            );

            // 3) 页面永不响应 → 总超时返回可读错误并销毁。
            let hang = format!("{base}/hang.html");
            let (r, _) = sniff_once(&hang, MIN_TIMEOUT_MS, 8);
            let err = r.expect_err("卡住的页面应超时");
            assert!(err.contains("超时"), "err={err}");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(target_os = "linux")]
    #[test]
    fn 内置浏览器拒绝内网回环地址() {
        assert!(!linux::is_safe_page_url("http://127.0.0.1:9979/x"));
        assert!(!linux::is_safe_page_url("http://192.168.1.1/"));
        assert!(!linux::is_safe_page_url("http://10.0.0.1/"));
        assert!(!linux::is_safe_page_url("http://[::1]/"));
        assert!(!linux::is_safe_page_url("http://localhost:8080/"));
        assert!(!linux::is_safe_page_url("ftp://example.com/x"));
        assert!(linux::is_safe_page_url("https://example.com/v/1"));
        assert!(linux::is_safe_page_url("http://8.8.8.8/x"));
    }

    fn cand(url: &str) -> Candidate {
        Candidate {
            url: url.to_string(),
            kind: classify_media(url, None).expect("测试地址应是媒体"),
        }
    }

    #[test]
    fn 识别常见媒体扩展名() {
        assert_eq!(
            classify_media("https://cdn.x/a/index.m3u8?t=1", None),
            Some(MediaKind::Hls)
        );
        assert_eq!(classify_media("https://cdn.x/a/play.mpd", None), Some(MediaKind::Dash));
        assert_eq!(classify_media("https://cdn.x/a/v.mp4", None), Some(MediaKind::Mp4));
        assert_eq!(classify_media("https://cdn.x/a/v.flv", None), Some(MediaKind::Flv));
        assert_eq!(classify_media("https://cdn.x/a/seg-001.ts", None), Some(MediaKind::Ts));
        assert_eq!(classify_media("https://cdn.x/a/V.M3U8", None), Some(MediaKind::Hls));
    }

    #[test]
    fn 非媒体与非_http_地址被过滤() {
        assert_eq!(classify_media("blob:https://x/abc", None), None);
        assert_eq!(classify_media("data:application/vnd.apple.mpegurl;base64,xx", None), None);
        assert_eq!(classify_media("https://x/page.html", None), None);
        assert_eq!(classify_media("https://x/api?u=a.m3u8", None), None);
        assert_eq!(classify_media("wss://x/live", None), None);
    }

    #[test]
    fn 无扩展名时按响应_mime_兜底() {
        assert_eq!(
            classify_media("https://cdn.x/stream?id=1", Some("application/vnd.apple.mpegurl")),
            Some(MediaKind::Hls)
        );
        assert_eq!(
            classify_media("https://cdn.x/live", Some("application/dash+xml; charset=utf-8")),
            Some(MediaKind::Dash)
        );
        assert_eq!(
            classify_media("https://cdn.x/live", Some("video/mp4")),
            Some(MediaKind::Mp4)
        );
        assert_eq!(classify_media("https://cdn.x/live", Some("text/html")), None);
    }

    #[test]
    fn 候选去重且_m3u8_优先于_ts() {
        let mut list = Vec::new();
        push_candidate(&mut list, "https://cdn/a/seg1.ts", None);
        push_candidate(&mut list, "https://cdn/a/index.m3u8", None);
        push_candidate(&mut list, "https://cdn/a/seg1.ts", None);
        assert_eq!(list.len(), 2);
        assert_eq!(best_candidate(&list).unwrap().url, "https://cdn/a/index.m3u8");
    }

    #[test]
    fn 同优先级取先到的() {
        let list = vec![
            cand("https://cdn/a/1.mp4"),
            cand("https://cdn/a/2.mp4"),
        ];
        assert_eq!(best_candidate(&list).unwrap().url, "https://cdn/a/1.mp4");
    }

    #[test]
    fn header_带_referer_与_ua_且是合法_json() {
        let h = build_header("https://site/v/1.html", "UA/1.0");
        let v: serde_json::Value = serde_json::from_str(&h).unwrap();
        assert_eq!(v["Referer"], "https://site/v/1.html");
        assert_eq!(v["User-Agent"], "UA/1.0");
    }

    #[test]
    fn 超时有默认值与上下限() {
        assert_eq!(effective_timeout(None), DEFAULT_TIMEOUT_MS);
        assert_eq!(effective_timeout(Some(8_000)), 8_000);
        assert_eq!(effective_timeout(Some(0)), MIN_TIMEOUT_MS);
        assert_eq!(effective_timeout(Some(600_000)), MAX_TIMEOUT_MS);
    }

    #[test]
    fn http_地址判据() {
        assert!(is_http_url(" HTTPS://x/a "));
        assert!(!is_http_url("ftp://x/a"));
        assert!(!is_http_url("xfy-encrypted-string"));
    }
}
