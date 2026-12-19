/**
 * 分片预取的 URL 归一（2026-12-18）。
 *
 * <p>后端 `/api/proxy/prefetch` 的目标地址要过 `core.UrlSafety.isSafeMediaUrl()`，
 * 回环地址一律 403（SSRF 防线）。而 hls.js 手里的分片地址**本身就是我方代理**：
 * 后端把清单里的分片行重写成根相对路径 `/api/proxy/stream?url=<源站>`，
 * hls.js 按清单 URL 解析成 `http://127.0.0.1:9979/api/proxy/stream?url=...`。
 * 直接把它塞进 `url=` 实测每条预取都 403 `url not allowed`，缓存一次都命中不了。
 *
 * <p>所以先把我方代理剥回**源站地址**再递过去：后端 PREFETCH 的键也是源站地址，
 * 只有剥对了才可能命中（`handleStreamInner` 里 `prefetchTake(url)` 用的就是源站 URL）。
 * 剥完仍是本机地址（pyrt / 网盘本地代理）就放弃——后端按 SSRF 直接 403，发了也是白条。
 */

/** 我方分片代理的路径（与后端 `handleInner()` 的显式路由一致） */
const OWN_PROXY_PATH = '/api/proxy/stream'

export interface FragPrefetchTarget {
  /** 真正递后端的源站分片地址 */
  url: string
  /** 源站需要的头：Referer/UA 单独走参数（兼容老地址），其余走 headers JSON */
  referer: string
  ua: string
  headers: string
  /** 投屏一次性令牌等透传参数 */
  ct: string
}

function isLoopbackHost(host: string): boolean {
  const h = (host || '').toLowerCase()
  return h === 'localhost' || h === '::1' || h === '[::1]' || h.startsWith('127.')
}

/**
 * 把 hls.js 给的分片地址归一成预取端点要的参数。
 *
 * @param raw hls.js 的 `fragment.url`：可能是相对路径，也可能是已代理的绝对地址
 * @param base 解析相对路径用的基址（清单 URL 或页面 URL）
 * @returns null = 这条地址不该预取（非 http / 剥完仍是本机 / 解析不了）
 */
export function fragPrefetchTarget(raw: string, base: string): FragPrefetchTarget | null {
  if (!raw) return null
  let u: URL
  try {
    u = new URL(raw, base || undefined)
  } catch {
    return null
  }
  let referer = ''
  let ua = ''
  let headers = ''
  let ct = ''
  // 逐层剥：网关前缀 + 多包站点的地址可能被代理套了两层
  for (let i = 0; i < 4; i++) {
    if (u.pathname !== OWN_PROXY_PATH) break
    const inner = u.searchParams.get('url') || ''
    if (!inner) return null
    referer = referer || u.searchParams.get('referer') || ''
    ua = ua || u.searchParams.get('ua') || ''
    headers = headers || u.searchParams.get('headers') || ''
    ct = ct || u.searchParams.get('ct') || ''
    try {
      u = new URL(inner)
    } catch {
      return null
    }
  }
  if (u.protocol !== 'http:' && u.protocol !== 'https:') return null
  if (isLoopbackHost(u.hostname)) return null
  return { url: u.toString(), referer, ua, headers, ct }
}

/**
 * 拼 `/api/proxy/prefetch` 的查询串（主分片 + 后续若干条）。
 *
 * <p>2026-12-19 慢源实测（DoubaoGuard 回放，2 s/片、2.0–2.4 MB/片）：
 * 源站按连接限速，单连接 1.0–1.6 Mbps，实际码率却有 8.3–9.6 Mbps；
 * 4 路聚合约 3.6 Mbps 仍顶不住码率线。窗口由调用方按缓冲亏空在 3–8 片间
 * 自适应（见 bufferPolicy.nextPrefetchDepth），末尾不够就有几条发几条。
 *
 * <p>所有分片共用主分片的 referer/ua：后端 `handleFragPrefetch()` 也是用
 * 同一组头去拉整组——同一条线路的头本来就一致。
 */
export function fragPrefetchQuery(
  primary: FragPrefetchTarget,
  follow: Array<FragPrefetchTarget | null | undefined> = [],
): string {
  const parts = [`url=${encodeURIComponent(primary.url)}`]
  follow.forEach((t, i) => {
    if (t?.url) parts.push(`url${i + 2}=${encodeURIComponent(t.url)}`)
  })
  if (primary.referer) parts.push(`referer=${encodeURIComponent(primary.referer)}`)
  if (primary.ua) parts.push(`ua=${encodeURIComponent(primary.ua)}`)
  if (primary.headers) parts.push(`headers=${encodeURIComponent(primary.headers)}`)
  if (primary.ct) parts.push(`ct=${encodeURIComponent(primary.ct)}`)
  return parts.join('&')
}
