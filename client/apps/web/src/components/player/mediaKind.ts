/**
 * 判断一个播放地址该交给哪个引擎。
 *
 * <p>背景（2026-11-04 真机实测）：大量源给的播放地址是 `wmm.php?...`、
 * `api.php?url=...` 这种形态，**内容是 m3u8，但字符串里没有 `.m3u8`**。
 * 以前只按 `url.includes('.m3u8')` 判断，于是：
 *   · TV / Android WebView：落到原生 `v.src`，内核自己嗅探清单 → 能播；
 *   · PC / WebView2：没有原生 HLS → `MEDIA_ERR_SRC_NOT_SUPPORTED`，
 *     用户看到"格式不支持或地址已失效"。
 * 同一个源在 TV 能播、PC 播不了，就是这么来的。
 */

import { isAndroid } from '@/compat/ua'

/** 明确是"单个媒体文件"的扩展名（不是播放清单） */
const DIRECT_MEDIA_EXT = /\.(mp4|mkv|flv|ts|m4s|mov|webm|avi|wmv|mp3|m4a|aac)(\?|#|$)/i

/** 地址里已经写明是 HLS 清单 */
const HLS_HINT = /\.m3u8|mpegurl/i

/**
 * 网盘源的"本地分片代理"：壳里的 Java 代理固定监听 19979–19989，
 * 播放地址形如 `http://127.0.0.1:19979/chunk?id=<uuid>&thread=32&chunk=64`。
 *
 * <p>它回的**永远是一个媒体文件**（mp4/mkv 字节流，带 Range），不是清单。
 * 地址里没有扩展名，按"无扩展名当清单试"的规则会被误判成 HLS → hls.js 拿
 * mp4 当 m3u8 解析，MediaSource 永远 readyState=0，播放器报「清单/首帧一直
 * 没就绪」（2026-12-14 实测）。可能被包成 `/api/proxy/stream?url=...
 * chunk%3Fid%3D...`，所以两种形态都要认。
 */
const PAN_CHUNK_HINT = /\/chunk[?%]|%2fchunk%3f/i

/**
 * 取我方 `/api/proxy/stream?url=...` 里的真实地址。
 *
 * <p>外层 query 会把 `?` 编码成 `%3F`，于是 115 这类带签名的直链变成
 * `...mp4%3Ft=...` —— 直接拿外层地址匹配 `DIRECT_MEDIA_EXT` 会漏，
 * 把单文件误判成清单交给 hls.js，最终报「清单/首帧一直没就绪」。
 */
function proxiedMediaUrl(raw: string): string {
  const m = /\/api\/proxy\/stream\?(.*)$/i.exec(raw)
  if (!m) return ''
  try {
    return new URLSearchParams(m[1]).get('url') || ''
  } catch {
    return ''
  }
}

/**
 * 该不该走 hls.js。
 *
 * @param url 真正交给播放器的地址（可能是我方 `/api/proxy/stream?url=...`）
 * @param nativeHls 当前内核是否支持原生 HLS（Android WebView 为真，WebView2 为假）
 *
 * <p>三条规则：
 *   1. 地址里写了 `.m3u8` → 走 hls.js（两端一致）
 *   2. 内核有原生 HLS → 交回原生（**保持 TV 现有行为不变**，避免回退）
 *   3. 其余情况：没有明确媒体扩展名 → 按清单试。
 *      猜错也不怕：hls.js 对非清单内容会报 `manifestParsingError`，
 *      VideoPlayer 会回退到原生 `v.src`（代理对非清单内容是原样透传的）。
 */
export function looksLikeHls(url: string, nativeHls: boolean): boolean {
  const u = (url || '').toLowerCase()
  if (!u) return false
  if (HLS_HINT.test(u)) return true
  const inner = proxiedMediaUrl(url)
  const target = (inner || u).toLowerCase()
  if (inner && HLS_HINT.test(target)) return true
  // 网盘分片代理：确定是单个媒体文件，别当清单试
  if (PAN_CHUNK_HINT.test(u) || PAN_CHUNK_HINT.test(target)) return false
  if (nativeHls) return false
  return !DIRECT_MEDIA_EXT.test(target)
}

/** 地址看起来是单个媒体文件（诊断与回退判据用） */
export function looksLikeDirectMedia(url: string): boolean {
  const inner = proxiedMediaUrl(url)
  return DIRECT_MEDIA_EXT.test((inner || url || '').toLowerCase())
}

/**
 * 这个内核的原生 HLS 能不能信。
 *
 * <p>★ 只认 Android WebView。Windows / macOS 的 Chromium 对
 * `canPlayType('application/vnd.apple.mpegurl')` 也会回 `"maybe"`，
 * 但实际 `<video src=x.m3u8>` 直接 `MEDIA_ERR_SRC_NOT_SUPPORTED`
 * （2026-11-04 在 Edge 实测：回 "maybe"、播不了）。
 * 用它当判据会让 PC 继续落到原生分支——正是要修的那个 bug。
 */
export function hasNativeHls(v: { canPlayType?: (t: string) => string } | null): boolean {
  if (!v || typeof v.canPlayType !== 'function') return false
  if (!isAndroid()) return false
  return !!v.canPlayType('application/vnd.apple.mpegurl')
}
