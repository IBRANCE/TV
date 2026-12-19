//! 下载线路排序与进度换算（无外部依赖）。
//!
//! 为什么单独成文件：PC 的插件安装器（`installer.rs`）的下载循环里，
//! 2026-12-08 漂出过两个问题 —— 漏了慢线路切换、靠解析 `curl --progress-bar`
//! 文本拿进度（curl 用 `\r` 刷新，`lines()` 按 `\n` 切，整段下载只解析到一次，
//! 读条看起来卡死）。
//!
//! 这里只放纯函数：候选排序、进度换算、速度格式化。`cargo test` 在本仓库跑不起来
//! （GNU 测试二进制缺 comctl32 v6 manifest，会弹 TaskDialogIndirect），所以这些
//! 函数刻意不依赖任何 crate，方便用 `rustc` 直接编个小 harness 验证 —— 见
//! `tmp/2026-12-08-download-plan-check/main.rs`。

use std::collections::HashSet;
use std::time::Duration;

/// 是否是允许挂公共代理的公开 GitHub 地址。
///
/// <p>只覆盖 raw / release 资产；`api.github.com` **不在内**——清单/资产走 API
/// 端点时通常带 token，公共代理不会转发 Authorization（实测 403/404）。
pub fn is_public_github_url(url: &str) -> bool {
    let u = url.to_ascii_lowercase();
    if u.starts_with("https://raw.githubusercontent.com/")
        || u.starts_with("https://gist.githubusercontent.com/")
    {
        return true;
    }
    if u.starts_with("https://github.com/") {
        return u.contains("/releases/download/") || u.contains("/releases/latest/download/");
    }
    // 公开仓的 API（匿名）也可以走代理；私有仓在 expand 里已因 token 非空短路
    if u.starts_with("https://api.github.com/") {
        return u.contains("/releases/");
    }
    false
}

pub fn apply_proxy_prefix(prefix: &str, url: &str) -> Option<String> {
    let p = prefix.trim();
    if !p.starts_with("https://") || p.chars().any(|c| c.is_whitespace()) {
        return None;
    }
    if p.contains("{url}") {
        return Some(p.replace("{url}", url));
    }
    if p.ends_with('/') {
        Some(format!("{p}{url}"))
    } else {
        Some(format!("{p}/{url}"))
    }
}

/// 公开地址 → 候选列表；私有/非 GitHub 原样返回。
///
/// `direct_first` 来自设置页「先试直连」：true = 直连排第一（失败再走代理），
/// false = 代理优先。**两种情况下直连都保留在列表里**：代理全挂时还能兜底，
/// 只是位置不同。
pub fn expand_public_candidates(url: &str, proxies: &[String], direct_first: bool) -> Vec<String> {
    // ★ 不要再判 source_token()（2026-11-27）：公开库根本不需要 token，但历史上
    //   只要 token 文件存在这里就「只走直连」→ 直连 objects.githubusercontent.com
    //   一抖动就整条失败（curl 35，实测连 drpy/apiserver 能下、node/pyrt 挂）。
    //   token 的边界由 download_one 里的 token_allowed_for 保证：只发给 GitHub
    //   自己的域名，代理候选天然不带凭证；私有源的直连（带 token）排第一，成功即停。
    if !is_public_github_url(url) {
        return vec![url.to_string()];
    }
    let mut out: Vec<String> = Vec::new();
    let mut seen: HashSet<String> = HashSet::new();
    let mut push = |u: String, out: &mut Vec<String>| {
        if seen.insert(u.clone()) {
            out.push(u);
        }
    };
    if direct_first {
        push(url.to_string(), &mut out);
    }
    for p in proxies {
        if let Some(u) = apply_proxy_prefix(p, url) {
            push(u, &mut out);
        }
    }
    if !direct_first {
        push(url.to_string(), &mut out);
    }
    out
}

/// 从落盘字节数算 `(percent, bytes_per_sec)`。
///
/// percent 封顶 99：100 留给「校验/解压通过」那一刻，避免包下完但校验还没跑时
/// 显示 100% 骗人。total 未知（0）时 percent 固定 0，调用方应改显示已下载量。
pub fn progress_from(len: u64, total: u64, prev_len: u64, elapsed: Duration) -> (f64, u64) {
    let secs = elapsed.as_secs_f64();
    let bps = if secs > 0.0 {
        ((len.saturating_sub(prev_len)) as f64 / secs) as u64
    } else {
        0
    };
    if total == 0 {
        return (0.0, bps);
    }
    let pct = (len as f64 / total as f64 * 100.0).min(99.0);
    (pct, bps)
}

/// `8.2 MB/s` / `640 KB/s` / `12 B/s`。只用于进度文案，不参与判断。
pub fn fmt_speed(bps: u64) -> String {
    const MB: f64 = 1024.0 * 1024.0;
    const KB: f64 = 1024.0;
    let v = bps as f64;
    if v >= MB {
        format!("{:.1} MB/s", v / MB)
    } else if v >= KB {
        format!("{:.0} KB/s", v / KB)
    } else {
        format!("{} B/s", bps)
    }
}

pub fn fmt_bytes(n: u64) -> String {
    const MB: f64 = 1024.0 * 1024.0;
    const KB: f64 = 1024.0;
    let v = n as f64;
    if v >= MB {
        format!("{:.1} MB", v / MB)
    } else if v >= KB {
        format!("{:.0} KB", v / KB)
    } else {
        format!("{n} B")
    }
}
