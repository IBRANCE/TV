/**
 * Web / PC 端的局域网后端扫描（2026-11-15 修5）。
 *
 * TV 有原生 LanScan（Java 线程 + Socket 探测）；浏览器里没有 socket，
 * 只能用 fetch 探 `/api/health`。可行性靠两条事实：
 *   · /api/health 带全放行 CORS（apiserver 与 meowd 都是），跨域读得到 JSON；
 *   · LAN 里"没人监听"的地址会立刻回 ECONNREFUSED，fetch 秒失败，
 *     只有真的没主机的 IP 才会拖到超时——所以整体耗时可控。
 *
 * 网段从哪来：浏览器拿不到本机 IP，只能推断——
 *   ① 当前页面 origin 是局域网 IP → 用它的前三个八位组（最准）
 *   ② 已保存的后端地址是局域网 IP → 同上
 *   ③ 都不是 → 兜底扫最常见的两个家用网段（与 TV 的 LanScan 兜底一致）
 *
 * https 页面里 fetch http 地址会被混合内容策略直接拦掉，
 * 调用方应按 scanLanBackends 的 httpsBlocked 提示用户换 http 访问。
 */

export interface LanHit {
  /** 后端基地址，如 http://192.168.1.10:30010 */
  url: string
  version: string
  sites: number
}

export interface ScanResult {
  hits: LanHit[]
  /** 扫过的候选总数（用于"没找到"时说明覆盖面） */
  probed: number
  /** 本次实际扫过的网段（前三段），用来在"没找到"时告诉用户扫了哪里 */
  subnets: string[]
  /** true = 页面是 https，浏览器会拦掉所有 http 探测，结果必为空 */
  httpsBlocked: boolean
}

/**
 * 探测端口。
 *
 * `30011` 只在**常规端口零命中**时补扫：它是 apiserver，多数部署只绑回环，
 * 只有显式 `APISERVER_BIND=0.0.0.0` 启动的后端才会暴露；把它放进每轮会让
 * 目标数 +50%，是 2026-12-07「扫描慢」的一半原因。
 */
const PORTS = [30010, 9979]
/** 常规端口零命中时才补扫（见上） */
const FALLBACK_PORTS = [30011]
/** 无命中时的兜底网段（与 TV LanScan 的兜底口径一致，只取最常见两条控制耗时） */
const FALLBACK_SUBNETS = ['192.168.1', '192.168.0']
/**
 * 单个探测的超时。
 *
 * 700ms 在 Node 里 6/6 稳定，但 WebView2 里 80 并发时会把部分 20ms 的响应
 * 拖过 700ms → 偶发漏扫（2026-12-07 实测：同一次扫描 4 个后端只出 1~3 个）。
 * 1200ms + 60 并发是"不漏"与"不太慢"的折中；空 IP 仍然 1.2s 返回。
 */
const PROBE_TIMEOUT_MS = 1200
/** 复核已知后端/当前后端用的超时：它们必须被列出，多等一点值得 */
const CONFIRM_TIMEOUT_MS = 2500
/** 并发上限：60 个在飞（不同主机，不受同源 6 连接限制） */
const CONCURRENCY = 30
/** 上次扫到的后端缓存：先复核它们，避免"上次有、这次漏" */
const HITS_CACHE = 'meow.lan.hits.v1'
/**
 * 最多扫几个网段。
 *
 * 后端报上来的真实网段排最前（见 `mergeSubnets`），命中后不再扫备用段。
 */
const MAX_SUBNETS = 2

function isLanIp(host: string): boolean {
  return /^(192\.168|10(\.\d{1,3}){2}|172\.(1[6-9]|2\d|3[01])(\.\d{1,3}){2})\.\d{1,3}$/.test(host)
}

function subnetOf(host: string): string | null {
  if (!isLanIp(host)) return null
  const parts = host.split('.')
  return `${parts[0]}.${parts[1]}.${parts[2]}`
}

/**
 * 合并候选网段：页面 origin → 已保存后端 → 后端报上来的真实网段 → 兜底。
 *
 * <p>★ 顺序与"兜底只在没有真实线索时"这两点都是判据（2026-12-07 用户报障）：
 * 桌面端页面 origin 是 `tauri.localhost`、保存的地址常常是 127.0.0.1，
 * 两者都推不出网段。原实现这时只兜底扫 192.168.1/192.168.0，
 * 家里是 192.168.31.x / 10.x 的用户扫描永远零结果，只能手填地址。
 * 现在后端用它自己的网卡给出真实网段（PC 插件模式 = PC 本机，外部后端 = 那台 NAS），
 * 有真实线索时不再浪费一轮扫兜底网段。
 *
 * <p>纯函数（不读 DOM），便于单测。
 */
export function mergeSubnets(
  base: string[],
  extra: string[] = [],
  fallbacks: string[] = FALLBACK_SUBNETS,
  max = MAX_SUBNETS,
): string[] {
  const out: string[] = []
  const push = (s: string | null | undefined) => {
    if (!s || out.length >= max) return
    if (!/^\d{1,3}(\.\d{1,3}){2}$/.test(s)) return
    if (!out.includes(s)) out.push(s)
  }
  for (const s of base) push(s)
  for (const s of extra) push(s)
  // 一个真实线索都没有才用兜底：有线索还扫兜底只会多等一轮
  if (!out.length) for (const s of fallbacks) push(s)
  return out
}

/** 推断候选网段：origin → 已保存后端（真实网段由调用方额外传） */
export function lanSubnets(extra: string[] = []): string[] {
  const base: string[] = []
  try {
    base.push(subnetOf(location.hostname) || '')
  } catch {
    /* file:// 等特殊 origin 忽略 */
  }
  try {
    const saved = localStorage.getItem('meow.api') || ''
    if (saved) base.push(subnetOf(new URL(saved).hostname) || '')
  } catch {
    /* localStorage 不可用忽略 */
  }
  return mergeSubnets(base, extra)
}

async function probe(base: string, timeout = PROBE_TIMEOUT_MS): Promise<LanHit | null> {
  const ctrl = new AbortController()
  const timer = window.setTimeout(() => ctrl.abort(), timeout)
  try {
    const r = await fetch(`${base}/api/health`, { signal: ctrl.signal, cache: 'no-store' })
    if (!r.ok) return null
    const j = (await r.json()) as { ok?: boolean; version?: string; sites?: number }
    if (!j || j.ok !== true) return null
    return { url: base, version: j.version || '', sites: Number(j.sites) || 0 }
  } catch {
    return null
  } finally {
    clearTimeout(timer)
  }
}

/** 有界并发的 map：始终保持 concurrency 个在飞 */
async function pooled<T, R>(items: T[], fn: (item: T) => Promise<R>): Promise<R[]> {
  const out: R[] = new Array(items.length)
  let next = 0
  const workers = Array.from({ length: Math.min(CONCURRENCY, items.length) }, async () => {
    for (;;) {
      const i = next++
      if (i >= items.length) return
      out[i] = await fn(items[i])
    }
  })
  await Promise.all(workers)
  return out
}

/** 上次扫描到的后端地址（最多 8 个） */
function cachedHits(): string[] {
  try {
    const arr = JSON.parse(localStorage.getItem(HITS_CACHE) || '[]') as unknown
    if (!Array.isArray(arr)) return []
    return arr
      .filter((u): u is string => typeof u === 'string' && /^http:\/\//.test(u))
      .slice(0, 8)
  } catch {
    return []
  }
}

function rememberHits(urls: string[]): void {
  try {
    localStorage.setItem(HITS_CACHE, JSON.stringify(urls.slice(0, 8)))
  } catch {
    /* 隐私模式等写不了，忽略 */
  }
}

/** 当前手填的后端地址（插件托管时为空） */
function manualBase(): string {
  try {
    return (localStorage.getItem('meow.api') || '').replace(/\/$/, '')
  } catch {
    return ''
  }
}

function isLanUrl(u: string): boolean {
  try {
    return isLanIp(new URL(u).hostname)
  } catch {
    return false
  }
}


/**
 * 服务端代扫（`GET /api/net/scan`，2026-12-07 加）。
 *
 * <p>浏览器 fetch storm 在 WebView2 里会随机漏扫（同轮 4 个后端只出 1~3 个），
 * 后端 socket 扫没有这个毛病。老后端没有这个端点 → 404 → 返回 null，
 * 调用方退回浏览器扫描。
 */
function sameHost(a: string, b: string): boolean {
  try {
    return new URL(a).host === new URL(b).host
  } catch {
    return false
  }
}

/**
 * 扫描局域网里的 meow 后端。
 *
 * @param extra 后端用它自己的网卡报上来的真实网段（`GET /api/net/lan`）。
 *   传了它就不再盲扫兜底网段 —— 这是「家里不是 192.168.1.x 就永远扫不到」
 *   那个缺陷的修复点。
 *
 * <p>★ 2026-12-07 第二轮（用户报"偶尔漏扫"）：单靠一轮并发 sweep 不可靠 ——
 * WebView2 里 80 并发/700ms 时，同一批后端 4 个会随机只出 1~3 个。
 * 所以现在先单独复核**上次扫到的**和**当前正在连的**后端（2.5s，串行），
 * 再做常规 sweep；sweep 用 60 并发/1200ms。已知后端不再"偶尔消失"。
 */
export async function scanLanBackends(
  extra: string[] = [],
  serverHits: Array<{ url: string; version?: string; sites?: number }> | null = null,
): Promise<ScanResult> {
  const httpsBlocked = location.protocol === 'https:'
  if (httpsBlocked) return { hits: [], probed: 0, subnets: [], httpsBlocked }
  // 0) 服务端代扫优先：可靠、快，且不受 WebView 连接池影响。
  //    hits 由调用方从「当前后端」的 /api/net/scan 拿（request 已带 base）。
  const srvHits = (serverHits || []).filter((h) => !!h.url)
  if (srvHits.length) {
    const hits: LanHit[] = srvHits.map((h) => ({
      url: h.url,
      version: h.version || '',
      sites: Number(h.sites) || 0,
    }))
    // 手填的当前后端必须出现在列表里（服务端可能扫到它，但保险起见补一发）
    const manual = manualBase()
    if (manual && isLanUrl(manual) && !hits.some((h) => sameHost(h.url, manual))) {
      const h = await probe(manual, CONFIRM_TIMEOUT_MS)
      if (h) hits.push(h)
    }
    const seenS = new Set<string>()
    const uniqS = hits.filter((h) => {
      const host = new URL(h.url).host
      if (seenS.has(host)) return false
      seenS.add(host)
      return true
    })
    if (uniqS.length) rememberHits(uniqS.map((h) => h.url))
    return { hits: uniqS, probed: -1, subnets: [], httpsBlocked }
  }

  const subnets = lanSubnets(extra)
  const probed = { n: 0 }
  const hits: LanHit[] = []

  // 0) 先复核已知后端：缓存里的 + 当前手填的。它们必须出现在列表里。
  const known = new Set<string>()
  for (const u of cachedHits()) if (isLanUrl(u)) known.add(u)
  const manual = manualBase()
  if (manual && isLanUrl(manual)) known.add(manual)
  for (const u of known) {
    const h = await probe(u, CONFIRM_TIMEOUT_MS)
    if (h) hits.push(h)
  }

  // 1) 常规端口逐段 sweep，上一段有命中就不再扫下一段
  for (const subnet of subnets) {
    const targets: string[] = []
    for (let i = 1; i <= 254; i++) {
      const ip = `${subnet}.${i}`
      // 本机自身跳过：127.0.0.1 场景由"同源"承担，扫自己没有意义
      if (ip === location.hostname) continue
      for (const port of PORTS) targets.push(`http://${ip}:${port}`)
    }
    probed.n += targets.length
    const results = await pooled(targets, (u) => probe(u))
    const local = results.filter((h): h is LanHit => !!h)
    hits.push(...local)
    if (local.length) break
  }

  // 2) 常规端口一个都没有：补扫 30011（只有 APISERVER_BIND=0.0.0.0 启动的后端会暴露）
  if (!hits.length && subnets.length) {
    const targets: string[] = []
    for (let i = 1; i <= 254; i++) {
      const ip = `${subnets[0]}.${i}`
      if (ip === location.hostname) continue
      for (const port of FALLBACK_PORTS) targets.push(`http://${ip}:${port}`)
    }
    probed.n += targets.length
    const results = await pooled(targets, (u) => probe(u))
    hits.push(...(results.filter((h): h is LanHit => !!h)))
  }

  // 同一后端可能同时开 30010 与 9979：只留每台主机的第一个命中
  const seen = new Set<string>()
  const uniq = hits.filter((h) => {
    const host = new URL(h.url).host
    if (seen.has(host)) return false
    seen.add(host)
    return true
  })
  if (uniq.length) rememberHits(uniq.map((h) => h.url))
  return { hits: uniq, probed: probed.n, subnets, httpsBlocked }
}
