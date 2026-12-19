//! 出站代理：让原生发起的 curl 子进程跟随应用内代理配置。
//!
//! ## 为什么读 policy.json 而不是走前端
//!
//! PC 的「插件源 / 插件包下载」都在 Rust 里用 curl 子进程完成，
//! 不经过 WebView，也不经过 Java 后端。用户配的应用内代理存在后端
//! `policy.json`（`{appData}/data/policy.json`），这里直接读同一份文件，
//! 保证「设置页填的代理」对原生下载同样生效。
//!
//! ## 为什么局域网目标不加 --proxy
//!
//! 与 `server/host` 的 `core.Outbound.isLocal()` 同一口径：本机/局域网
//! （自建插件源、NAS）永远直连。代理配错一次就再也连不上本机后端，
//! 是这类功能最容易造成的"配完直接失联"。
//!
//! ## SOCKS 为什么改写成 socks5h
//!
//! Java 端用 `InetSocketAddress.createUnresolved()` 把域名交给代理解析
//! （socks5h 语义）；curl 的 `socks5://` 是本地解析，`socks5h://` 才是
//! 代理解析。不转换的话，DNS 污染场景下"配了代理仍然解析错"。

use std::path::PathBuf;
use std::process::Command;
use std::sync::OnceLock;

static POLICY: OnceLock<PathBuf> = OnceLock::new();

/// 启动时由 `lib.rs` 调一次，传入 `{appData}/data/policy.json`。
pub fn init(policy_path: PathBuf) {
    let _ = POLICY.set(policy_path);
}

/// 给 curl 命令加 `--proxy`（目标为局域网/本机时不动）。
pub fn apply(cmd: &mut Command, url: &str) {
    if is_local_url(url) {
        return;
    }
    let Some(raw) = proxy_url() else { return };
    let proxy = curl_proxy(&raw);
    // 目标就是代理自身时不走代理，避免自己连自己
    if let (Some(target), Some(ph)) = (host_of(url), host_of(&proxy)) {
        if target.eq_ignore_ascii_case(ph) {
            return;
        }
    }
    cmd.arg("--proxy").arg(proxy);
}

fn proxy_url() -> Option<String> {
    let path = POLICY.get()?;
    let raw = std::fs::read_to_string(path).ok()?;
    let v: serde_json::Value = serde_json::from_str(&raw).ok()?;
    let url = v.get("proxy")?.get("url")?.as_str()?.trim();
    if url.is_empty() {
        None
    } else {
        Some(url.to_string())
    }
}

/// curl 的 SOCKS 代理要 `socks5h://` 才是"域名交给代理解析"。
fn curl_proxy(raw: &str) -> String {
    let lower = raw.to_ascii_lowercase();
    if lower.starts_with("socks5://") {
        return format!("socks5h://{}", &raw["socks5://".len()..]);
    }
    if lower.starts_with("socks://") {
        return format!("socks5h://{}", &raw["socks://".len()..]);
    }
    raw.to_string()
}

/// 与后端 Outbound 同口径的局域网/本机判定。
fn is_local_url(url: &str) -> bool {
    let Some(host) = host_of(url) else { return true };
    let h = host
        .trim_matches(|c| c == '[' || c == ']')
        .to_ascii_lowercase();
    if h == "localhost" || h == "::1" || h == "0.0.0.0" {
        return true;
    }
    if h.starts_with("127.")
        || h.starts_with("10.")
        || h.starts_with("192.168.")
        || h.starts_with("169.254.")
    {
        return true;
    }
    if h.starts_with("172.") {
        if let Some(second) = h.split('.').nth(1) {
            if let Ok(n) = second.parse::<u8>() {
                if (16..=31).contains(&n) {
                    return true;
                }
            }
        }
    }
    h.ends_with(".local") || h.ends_with(".lan")
}

/// 从 URL 里取 host（支持 user:pass@ 与 IPv6 方括号）。
fn host_of(url: &str) -> Option<&str> {
    let rest = url.split_once("://")?.1;
    let rest = rest.split(['/', '?', '#']).next().unwrap_or(rest);
    let host_port = rest.rsplit_once('@').map(|(_, b)| b).unwrap_or(rest);
    if host_port.starts_with('[') {
        let end = host_port.find(']')?;
        return Some(&host_port[..=end]);
    }
    Some(host_port.split(':').next().unwrap_or(host_port))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn local_hosts_are_not_proxied() {
        for u in [
            "http://127.0.0.1:9979/api/health",
            "http://localhost/x",
            "http://192.168.1.10:30010/x",
            "http://10.0.0.5/x",
            "http://172.20.1.2/x",
            "http://169.254.169.254/latest/meta-data",
            "http://nas.local/x",
            "not a url",
        ] {
            assert!(is_local_url(u), "{u}");
        }
    }

    #[test]
    fn public_hosts_can_be_proxied() {
        for u in [
            "https://api.github.com/repos/x/y/releases/latest",
            "https://github.com/x/y/releases/download/v1/a.zip",
            "http://172.32.0.1/x",
            "https://user:pass@example.com:8443/x",
        ] {
            assert!(!is_local_url(u), "{u}");
        }
    }

    #[test]
    fn socks_scheme_is_rewritten_to_socks5h() {
        assert_eq!(curl_proxy("socks5://127.0.0.1:1080"), "socks5h://127.0.0.1:1080");
        assert_eq!(curl_proxy("socks://127.0.0.1:1080"), "socks5h://127.0.0.1:1080");
        assert_eq!(
            curl_proxy("http://user:pass@127.0.0.1:7890"),
            "http://user:pass@127.0.0.1:7890"
        );
    }

    #[test]
    fn host_parsing_handles_userinfo_and_ipv6() {
        assert_eq!(host_of("https://user:pass@example.com:8443/x"), Some("example.com"));
        assert_eq!(host_of("http://[::1]:9979/x"), Some("[::1]"));
    }
}
