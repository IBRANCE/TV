/**
 * type 0 真浏览器解析的播放链路入口。
 *
 * `/api/parse` 对 type 0 只能抓 HTML 做正则近似；解析失败后由这里用**原始播放页**
 * 调桌面端的 WebKit 嗅探。只在 Tauri 桌面端可用，其余端/旧版本/超时都返回
 * `ok:false`，调用方保持原来的错误与换线逻辑。
 */
import { isDesktopShell } from '@/compat/shell'
import { browserSniffAvailable, sniffMedia } from '@/api/browserSniff'

export interface BrowserParseResult {
  ok: boolean
  url?: string
  header?: string
  /** 给 UI 展示的来源名（不是 Rust 的 `from` 标记） */
  from: string
  msg?: string
  /**
   * 是否真的开了浏览器。
   *
   * 非桌面端 / 地址不是 http(s) / 命令不存在时是 false —— 调用方不该把这些
   * 前置条件当成"浏览器也失败了"写进错误文案（会盖掉原始解析错误）。
   */
  attempted: boolean
}

/** 8 秒：type 0 播放页大多 1 秒内就发出媒体请求，超时再长只会拖慢换线。 */
const SNIFF_TIMEOUT_MS = 8_000
const SOURCE = '内置浏览器'

/**
 * 用桌面端内置浏览器解析播放页。
 *
 * @param pageUrl 播放页地址（不是媒体地址）
 * @param opts.onStart 真正开始开浏览器时回调一次，供页面更新加载文案
 */
export async function browserParsePage(
  pageUrl: string,
  opts?: { timeoutMs?: number; onStart?: () => void },
): Promise<BrowserParseResult> {
  const page = (pageUrl || '').trim()
  if (!/^https?:\/\//i.test(page)) {
    return {
      ok: false,
      from: SOURCE,
      msg: '播放页不是 http(s) 地址，内置浏览器无法打开',
      attempted: false,
    }
  }
  if (!isDesktopShell()) {
    return { ok: false, from: SOURCE, msg: '当前端没有内置浏览器', attempted: false }
  }
  if (!(await browserSniffAvailable())) {
    return {
      ok: false,
      from: SOURCE,
      msg: '内置浏览器不可用（桌面端版本过旧或缺少 WebKitGTK）',
      attempted: false,
    }
  }
  opts?.onStart?.()
  const r = await sniffMedia(page, opts?.timeoutMs ?? SNIFF_TIMEOUT_MS)
  if (!r.ok || !r.url || !/^https?:/i.test(r.url)) {
    return {
      ok: false,
      from: SOURCE,
      msg: r.msg || '内置浏览器没有捕获到媒体地址',
      attempted: true,
    }
  }
  return {
    ok: true,
    url: r.url,
    header: r.header,
    from: SOURCE,
    msg: r.msg,
    attempted: true,
  }
}
