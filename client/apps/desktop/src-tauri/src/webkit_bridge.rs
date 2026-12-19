//! Linux 自动化调试桥：用 WebKitGTK 的 evaluate_javascript / snapshot 顶替 Windows 的
//! WebView2/CDP 两个原语，让 MCP 的 pc_* / meow_* 工具在 Linux 真机上可用。
//!
//! 为什么只需两个原语：MCP 工具除健康探测外，都是「拼 JS → evaluate / 截图」（见 mcp.rs
//! 的 bridge 门面）。工具层一行不改，只把这两步在 WebKit 上实现。
//!
//! ★ 线程模型（踩点）：WebKit 的 evaluate_javascript / snapshot 断言「调用线程拥有 GTK
//! MainContext」，只能跑在主线程。`with_webview` 会把闭包 post 到事件循环、在**主线程**执行，
//! 其回调也在主线程触发。所以：MCP 请求线程只负责 `with_webview` 派发 + `rx.recv_timeout`
//! 阻塞收结果；绝不能在主线程里阻塞等 future（会死锁）。
//!
//! ★ 为什么回传的是 String / Vec<u8> 而不是原始对象：`cairo::Surface` 不是 Send，跨线程
//! 通过 mpsc 传会编译失败；所以截图在**主线程回调里**就转成 PNG 字节再发回。
//!
//! ★ Promise：WebKit 的 evaluate_javascript **不会** await Promise，所以这里用包装脚本
//! 把同步结果或 Promise 落定值写进 `window.__mcpEval_<id>`，Promise 时轮询取回。语义对齐
//! 现有 CDP 的 `returnByValue + awaitPromise`。
#![cfg(target_os = "linux")]

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc;
use std::time::{Duration, Instant};

use base64::Engine as _;
use tauri::Manager;
use webkit2gtk::WebViewExt;

const EVAL_TIMEOUT: Duration = Duration::from_secs(30);
static EVAL_SEQ: AtomicU64 = AtomicU64::new(1);

/// 在主线程调用 WebKit 异步 API。`with_webview` 内部把闭包 post 到事件循环、在主线程执行，
/// 因此闭包内直接调用 `evaluate_javascript` / `snapshot` 满足「拥有 MainContext」的断言。
fn on_webview<F>(app: &tauri::AppHandle, f: F) -> Result<(), String>
where
    F: FnOnce(webkit2gtk::WebView) + Send + 'static,
{
    let w = app
        .get_webview_window("main")
        .ok_or_else(|| "找不到主窗口 main".to_string())?;
    w.with_webview(move |pw| {
        let wv = pw.inner();
        f(wv);
    })
    .map_err(|e| format!("with_webview 失败: {e}"))
}

/// 单次 evaluate_javascript，返回 JS 结果的字符串形式（Display 走 to_str）。
/// 不 await Promise —— Promise 的等待由 `evaluate` 的包装脚本负责。
fn raw_eval(app: &tauri::AppHandle, js: &str) -> Result<String, String> {
    let (tx, rx) = mpsc::channel::<Result<String, String>>();
    let js = js.to_string();
    on_webview(app, move |wv| {
        wv.evaluate_javascript(
            &js,
            None,
            None,
            None::<&webkit2gtk::gio::Cancellable>,
            move |res| {
                let out = match res {
                    Ok(v) => Ok(format!("{v}")),
                    Err(e) => Err(format!("evaluate_javascript: {e}")),
                };
                let _ = tx.send(out);
            },
        );
    })?;
    match rx.recv_timeout(EVAL_TIMEOUT) {
        Ok(r) => r,
        Err(_) => Err("evaluate 超时(30s)".into()),
    }
}

/// 执行 JS 并返回字符串；支持 await Promise（对齐 CDP returnByValue+awaitPromise）。
pub fn evaluate(app: &tauri::AppHandle, js: &str) -> Result<String, String> {
    let id = EVAL_SEQ.fetch_add(1, Ordering::Relaxed);
    let key = format!("__mcpEval_{id}");
    let wrapped = format!(
        r#"(function(){{
  try {{ window.{key} = null; }} catch(e) {{}}
  var r;
  try {{ r = ({js}); }}
  catch(e) {{ window.{key} = {{done:true, err:String((e&&e.message)||e)}}; return '1'; }}
  if (r && typeof r.then === 'function') {{
    window.{key} = {{done:false}};
    r.then(
      function(v){{ var s; try{{ s=(typeof v==='string')?v:JSON.stringify(v); }}catch(_){{ s=String(v); }} window.{key}={{done:true,val:s}}; }},
      function(e){{ window.{key}={{done:true,err:String((e&&e.message)||e)}}; }}
    );
    return '0';
  }}
  var s; try{{ s=(typeof r==='string')?r:JSON.stringify(r); }}catch(_){{ s=String(r); }}
  window.{key} = {{done:true, val:s}};
  return '1';
}})()"#,
        key = key,
        js = js
    );
    let marker = raw_eval(app, &wrapped)?;
    if marker == "1" {
        let rj = raw_eval(app, &format!("JSON.stringify(window.{key})"))?;
        let v: serde_json::Value = serde_json::from_str(&rj).unwrap_or(serde_json::Value::Null);
        return finish_eval(&v);
    }
    if marker == "0" {
        let started = Instant::now();
        loop {
            if started.elapsed() > EVAL_TIMEOUT {
                return Err("evaluate 等待 Promise 超时".into());
            }
            std::thread::sleep(Duration::from_millis(30));
            let rj = raw_eval(
                app,
                &format!("(window.{key}?JSON.stringify(window.{key}):'')"),
            )?;
            if rj.is_empty() || rj == "''" {
                continue;
            }
            let v: serde_json::Value =
                serde_json::from_str(&rj).unwrap_or(serde_json::Value::Null);
            if v.get("done").and_then(|d| d.as_bool()) == Some(true) {
                return finish_eval(&v);
            }
        }
    }
    Ok(marker)
}

fn finish_eval(v: &serde_json::Value) -> Result<String, String> {
    if let Some(err) = v.get("err").and_then(|e| e.as_str()) {
        return Err(format!("JS 异常: {err}"));
    }
    Ok(match v.get("val") {
        Some(serde_json::Value::String(s)) => s.clone(),
        Some(other) => other.to_string(),
        None => "undefined".to_string(),
    })
}

fn eval_json(app: &tauri::AppHandle, js: &str) -> Result<serde_json::Value, String> {
    let s = evaluate(app, js)?;
    serde_json::from_str(&s).map_err(|e| format!("解析测量结果失败: {e}; raw={s}"))
}

/// 把一张 ImageSurface 按 scale 编码成 PNG。
fn encode_image(src: &cairo::ImageSurface, scale: f64) -> Result<Vec<u8>, String> {
    let mut png: Vec<u8> = Vec::new();
    if (scale - 1.0).abs() < 1e-6 {
        src.write_to_png(&mut png)
            .map_err(|e| format!("write png: {e:?}"))?;
    } else {
        let w = ((src.width() as f64) * scale).round().max(1.0) as i32;
        let h = ((src.height() as f64) * scale).round().max(1.0) as i32;
        let t = cairo::ImageSurface::create(cairo::Format::ARgb32, w, h)
            .map_err(|e| format!("create scaled: {e:?}"))?;
        {
            let ctx = cairo::Context::new(&t).map_err(|e| format!("ctx: {e:?}"))?;
            ctx.scale(scale, scale);
            ctx.set_source_surface(src, 0.0, 0.0)
                .map_err(|e| format!("set_source: {e:?}"))?;
            ctx.paint().map_err(|e| format!("paint: {e:?}"))?;
        }
        t.write_to_png(&mut png)
            .map_err(|e| format!("write png: {e:?}"))?;
    }
    Ok(png)
}

/// 快照结果 →（可选裁剪）→（可选缩放）→ PNG 字节。只能在主线程调用（cairo Surface 非 Send）。
fn surface_to_png(
    surface: cairo::Surface,
    clip: Option<(f64, f64, f64, f64)>,
    dpr: f64,
    scale: f64,
) -> Result<Vec<u8>, String> {
    let img = surface
        .map_to_image(None)
        .map_err(|e| format!("map_to_image: {e:?}"))?;
    if let Some((x, y, w, h)) = clip {
        let dpr = if dpr > 0.0 { dpr } else { 1.0 };
        let tw = ((w * dpr).round() as i32).max(1);
        let th = ((h * dpr).round() as i32).max(1);
        let t = cairo::ImageSurface::create(cairo::Format::ARgb32, tw, th)
            .map_err(|e| format!("create image: {e:?}"))?;
        {
            let ctx = cairo::Context::new(&t).map_err(|e| format!("ctx: {e:?}"))?;
            ctx.set_source_surface(&*img, -x * dpr, -y * dpr)
                .map_err(|e| format!("set_source: {e:?}"))?;
            ctx.paint().map_err(|e| format!("paint: {e:?}"))?;
        }
        encode_image(&t, scale)
    } else {
        encode_image(&*img, scale)
    }
}

/// 做一次 snapshot 并转成 PNG 字节（在主线程回调里完成转换，只回传 Send 的 Vec<u8>）。
fn snapshot_png(
    app: &tauri::AppHandle,
    region: webkit2gtk::SnapshotRegion,
    clip: Option<(f64, f64, f64, f64)>,
    dpr: f64,
    scale: f64,
) -> Result<Vec<u8>, String> {
    let (tx, rx) = mpsc::channel::<Result<Vec<u8>, String>>();
    on_webview(app, move |wv| {
        wv.snapshot(
            region,
            webkit2gtk::SnapshotOptions::empty(),
            None::<&webkit2gtk::gio::Cancellable>,
            move |res| {
                let out = match res {
                    Ok(surface) => surface_to_png(surface, clip, dpr, scale),
                    Err(e) => Err(format!("snapshot: {e}")),
                };
                let _ = tx.send(out);
            },
        );
    })?;
    match rx.recv_timeout(EVAL_TIMEOUT) {
        Ok(r) => r,
        Err(_) => Err("snapshot 超时(30s)".into()),
    }
}

/// 截图，返回与 cdp::screenshot 相同格式 `"png:100:<base64>"`（handler 按首段取 mime）。
pub fn screenshot(app: &tauri::AppHandle, opts: &crate::mcp::ShotOpts) -> Result<String, String> {
    // 1) 决定裁剪矩形（CSS 像素）
    let mut clip: Option<(f64, f64, f64, f64)> = opts.clip;
    if clip.is_none() {
        if let Some(sel) = &opts.selector {
            let sel_js = serde_json::to_string(sel).unwrap();
            let js = format!(
                r#"(function(){{
  var e=document.querySelector({sel_js});
  if(!e) return JSON.stringify({{err:'not found'}});
  e.scrollIntoView({{block:'center',inline:'center'}});
  var r=e.getBoundingClientRect();
  return JSON.stringify({{x:Math.round(r.left+window.scrollX),y:Math.round(r.top+window.scrollY),w:Math.round(r.width),h:Math.round(r.height)}});
}})()"#,
                sel_js = sel_js
            );
            let d = eval_json(app, &js)?;
            if d.get("err").is_some() {
                return Err(format!("找不到元素: {sel}"));
            }
            let x = d.get("x").and_then(|v| v.as_f64()).unwrap_or(0.0);
            let y = d.get("y").and_then(|v| v.as_f64()).unwrap_or(0.0);
            let w = d.get("w").and_then(|v| v.as_f64()).unwrap_or(0.0);
            let h = d.get("h").and_then(|v| v.as_f64()).unwrap_or(0.0);
            if w < 1.0 || h < 1.0 {
                return Err(format!("元素尺寸为 0（可能被隐藏）: {sel}"));
            }
            clip = Some((x, y, w, h));
        } else if opts.full_page {
            let d = eval_json(
                app,
                r#"JSON.stringify({w:Math.max(document.body.scrollWidth,document.documentElement.scrollWidth),h:Math.max(document.body.scrollHeight,document.documentElement.scrollHeight)})"#,
            )?;
            let w = d.get("w").and_then(|v| v.as_f64()).unwrap_or(1280.0);
            let h = d.get("h").and_then(|v| v.as_f64()).unwrap_or(720.0);
            clip = Some((0.0, 0.0, w, h.min(20000.0)));
        }
    }

    // 2) 裁剪用的设备像素比（页面 dpr）：在主线程外先取好，避免回调里再嵌套 evaluate 死锁
    let dpr = if clip.is_some() {
        evaluate(app, "window.devicePixelRatio")
            .ok()
            .and_then(|s| s.trim().parse::<f64>().ok())
            .unwrap_or(1.0)
    } else {
        1.0
    };

    // 3) 快照（有裁剪取整文档，否则可见区）；体积超限就按比例缩 scale 重截
    let region = if clip.is_some() {
        webkit2gtk::SnapshotRegion::FullDocument
    } else {
        webkit2gtk::SnapshotRegion::Visible
    };
    let max_bytes = opts.max_bytes.unwrap_or(3 * 1024 * 1024);
    let mut scale = opts.scale.unwrap_or(1.0);
    loop {
        let png = snapshot_png(app, region, clip, dpr, scale)?;
        if png.len() <= max_bytes || scale <= 0.25 {
            return Ok(format!(
                "png:100:{}",
                base64::engine::general_purpose::STANDARD.encode(&png)
            ));
        }
        let shrink = ((max_bytes as f64) / (png.len() as f64)).sqrt() * 0.85;
        scale = (scale * shrink).max(0.25);
    }
}

/// 判活：能拿到主窗口即视为桥可用。
pub fn probe(app: &tauri::AppHandle) -> bool {
    app.get_webview_window("main").is_some()
}
