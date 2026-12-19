/**
 * 内置浏览器解析（type 0）的 Tauri 桥。
 *
 * 播放页里纯 JS 算出来的地址，服务端 `/api/parse` 的 HTML 正则永远拿不到；
 * 桌面端用 WebKitGTK 开离屏 WebView 拦截媒体请求（实现见
 * `client/apps/desktop/src-tauri/src/browser_sniff.rs`）。
 *
 * 只在 Tauri 壳里可用：普通浏览器没有 `__TAURI_INTERNALS__`，
 * 这里直接返回不可用，调用方按既有换线逻辑降级。
 */
import { isDesktopShell } from '@/compat/shell'
import { tauriInvoke } from './index'

/** 与 Rust `SniffResult` 对齐（字段名一致）。 */
export interface BrowserSniffResult {
  ok: boolean
  url?: string
  /** 全部候选（去重、按发现顺序），排错用 */
  candidates?: string[]
  /** 来源标记，Rust 侧固定 `webkit` */
  from?: string
  /** 从发起嗅探到收工的总耗时（毫秒） */
  ms?: number
  /** 可直接交给播放器的 JSON header 字符串（Referer=播放页） */
  header?: string
  msg?: string
}

const DEFAULT_TIMEOUT_MS = 10_000

/**
 * 这个壳有没有内置浏览器解析能力。
 *
 * 旧桌面端没有 `browser_sniff_available` 命令，invoke 会 reject —— 按不可用处理，
 * 让播放链路安静地退回原有错误/换线，而不是弹一个用户看不懂的异常。
 */
export async function browserSniffAvailable(): Promise<boolean> {
  if (!isDesktopShell()) return false
  try {
    return await tauriInvoke<boolean>('browser_sniff_available')
  } catch {
    return false
  }
}

/**
 * 用内置浏览器打开播放页，收集媒体请求。
 *
 * 失败一律返回 `ok:false`（不抛）：调用方在播放链路里，异常会把
 * 一次可降级的解析失败变成整条线路的异常。
 */
export async function sniffMedia(
  url: string,
  timeoutMs = DEFAULT_TIMEOUT_MS,
): Promise<BrowserSniffResult> {
  if (!isDesktopShell()) {
    return { ok: false, from: 'webkit', msg: '当前端没有内置浏览器' }
  }
  try {
    // 参数名走 Tauri 的 camelCase → snake_case 约定（Rust 侧 timeout_ms）
    return await tauriInvoke<BrowserSniffResult>('sniff_media', { url, timeoutMs })
  } catch (e) {
    const msg = e instanceof Error ? e.message : String(e)
    return { ok: false, from: 'webkit', msg: `内置浏览器解析失败：${msg}` }
  }
}
