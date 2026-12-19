/**
 * 链路追踪（客户端侧）：把一次"用户想干成的事"记成一棵树。
 *
 * 设计边界（与日志模块的分工）：
 *   · 日志（api/logs.ts）= 行、面向人读、5 秒重复合并、2000 条环形；
 *   · 链路（本模块）  = 树、面向机器与诊断、每次尝试都留、失败优先。
 * 两者并存，**不要把 span 写进 logEvent** —— 合并会把"同一分片失败 7 次"
 * 压成一行 ×7，时序就没了。
 *
 * 三条硬约束：
 *   1. 失败 100% 保留，成功按 10% 采样（本地环形都保，只有上报才采样）；
 *   2. meta 只收白名单字段，URL 只留 host，片名只留 hash —— 链路会被
 *      导出成诊断包，不能把用户在看什么带出去；
 *   3. 开销必须接近零：所有函数同步、无 await，emit 只 push 数组。
 */

export type TraceScene =
  | 'home'
  | 'search'
  | 'detail'
  | 'play'
  | 'live'
  | 'library'
  | 'settings'
  | 'logs'
  | 'unknown'

export type MetaValue = string | number | boolean
export type TraceMeta = Record<string, MetaValue>

export interface TraceSubject {
  site?: string
  vodId?: string
  /** 片名 hash（绝不存原文） */
  vodHash?: string
  ep?: string
  line?: string
}

export interface TraceSpan {
  spanId: string
  stage: string
  site?: string
  ok: boolean
  code?: string
  /** 相对 trace 起点的偏移（ms） */
  startMs: number
  durMs: number
  meta?: TraceMeta
}

export interface TraceRecord {
  traceId: string
  sessionId: string
  scene: TraceScene
  goal: string
  subject?: TraceSubject
  device?: TraceMeta
  startedAt: number
  endedAt: number
  ok: boolean
  code?: string
  spans: TraceSpan[]
  source: 'client'
}

/** meta 白名单：与后端 `Trace.META_KEYS` 同一份，改一处要同步另一处。 */
const META_KEYS = [
  'host', 'method', 'path', 'status', 'bytes', 'count', 'engine', 'format',
  'level', 'retries', 'hits', 'lines', 'eps', 'parse', 'site', 'line', 'ep',
  'frags', 'failed', 'ttfbP95', 'poolBusy', 'ssrfBlocked', 'cached',
  'segments', 'code', 'scene', 'goal', 'attempt', 'deviceId',
]

/** 本地保留条数。失败优先，满了先挤成功。 */
const LOCAL_CAP = 50
/** 单条链路 span 上限（与后端一致）。 */
const MAX_SPANS = 64
/** 成功链路上报采样率。 */
const SUCCESS_SAMPLE = 0.1

let active: TraceRecord | null = null
let seq = 0
const local: TraceRecord[] = []
const actions: Array<{ at: number; kind: string; detail?: string }> = []

/** 上报通道由 api 层注入（本模块不 import api，避免循环依赖）。 */
let sink: ((t: TraceRecord) => void) | null = null

export function setTraceSink(fn: (t: TraceRecord) => void): void {
  sink = fn
}

/** 当前会话 id：跨路由/刷新保持同一串，用于把多条链路归到一次"使用现场"。 */
function sessionId(): string {
  try {
    const k = 'meow.trace.sid'
    let v = sessionStorage.getItem(k)
    if (!v || !/^[0-9a-z]{6,24}$/.test(v)) {
      v = Math.random().toString(36).slice(2, 10)
      sessionStorage.setItem(k, v)
    }
    return v
  } catch {
    return 'nosess'
  }
}

const SID = sessionId()

/** 8 位十六进制 trace id（后端按 [0-9a-f]{8,32} 校验）。 */
function newId(): string {
  const t = Date.now().toString(16).slice(-8)
  const r = Math.floor(Math.random() * 0xffff).toString(16).padStart(4, '0')
  return (t + r).slice(-12)
}

/** 片名等敏感字符串只落 8 位 hash（FNV-1a），用于同一部片前后对照。 */
export function hash8(s: string): string {
  let h = 0x811c9dc5
  const str = String(s || '')
  for (let i = 0; i < str.length; i++) {
    h ^= str.charCodeAt(i)
    h = (h + ((h << 1) + (h << 4) + (h << 7) + (h << 8) + (h << 24))) >>> 0
  }
  return h.toString(16).padStart(8, '0')
}

/** 设备画像：直接读四层判据落在 html 上的 data-*，不重复造判断。 */
/**
 * 稳定设备 id（持久化在 localStorage）。
 *
 * 这个 id 不含任何硬件信息，只用于把链路归到同一台设备。
 */
export function deviceId(): string {
  try {
    const k = 'meow.device.id'
    let v = localStorage.getItem(k)
    if (!v || !/^[0-9a-z]{8,24}$/.test(v)) {
      v = Math.random().toString(36).slice(2, 10) + Math.random().toString(36).slice(2, 6)
      localStorage.setItem(k, v)
    }
    return v
  } catch {
    return ''
  }
}

export function deviceInfo(): TraceMeta {
  try {
    const d = document.documentElement.dataset
    const out: TraceMeta = {}
    const id = deviceId()
    if (id) out.deviceId = id
    if (d.shell) out.shell = d.shell
    if (d.form) out.form = d.form
    if (d.input) out.input = d.input
    if (d.orient) out.orient = d.orient
    return out
  } catch {
    return {}
  }
}

/** meta 裁剪：只留白名单，字符串截断。非法值直接丢。 */
function cleanMeta(meta?: TraceMeta): TraceMeta | undefined {
  if (!meta) return undefined
  const out: TraceMeta = {}
  for (const k of META_KEYS) {
    const v = meta[k]
    if (v === undefined || v === null) continue
    if (typeof v === 'string') out[k] = v.slice(0, 120)
    else if (typeof v === 'number' && Number.isFinite(v)) out[k] = v
    else if (typeof v === 'boolean') out[k] = v
  }
  return Object.keys(out).length ? out : undefined
}

/** 开一条链路。已存在活动链路时先收尾（标记 ok，避免"切集"被算成失败）。 */
export function beginTrace(
  scene: TraceScene,
  goal: string,
  subject?: TraceSubject,
): string {
  if (active) endTrace(true)
  const t: TraceRecord = {
    traceId: newId(),
    sessionId: SID,
    scene,
    goal: String(goal || scene).slice(0, 24),
    subject: subject ? { ...subject } : undefined,
    device: deviceInfo(),
    startedAt: Date.now(),
    endedAt: 0,
    ok: true,
    spans: [],
    source: 'client',
  }
  active = t
  noteAction(scene, goal)
  return t.traceId
}

/** 当前链路的 traceId；没有返回空串（HTTP 层据此决定是否带请求头）。 */
export function currentTraceId(): string {
  return active ? active.traceId : ''
}

/** 当前链路快照（调试/测试用）。 */
export function activeTrace(): TraceRecord | null {
  return active
}

/** 记一条阶段 span。 */
export function addSpan(
  stage: string,
  ok: boolean,
  durMs: number,
  code?: string,
  meta?: TraceMeta,
  startMs?: number,
): void {
  const t = active
  if (!t) return
  if (t.spans.length >= MAX_SPANS) {
    // 满了先丢最老的成功 span；全是失败才放弃
    const idx = t.spans.findIndex((s) => s.ok)
    if (idx < 0) return
    t.spans.splice(idx, 1)
  }
  const rel =
    typeof startMs === 'number'
      ? Math.max(0, Math.min(startMs, 3_600_000))
      : Math.max(0, Date.now() - t.startedAt - Math.max(0, durMs))
  t.spans.push({
    spanId: `${t.traceId}-${++seq}`,
    stage: String(stage).slice(0, 40),
    ok,
    code: code ? String(code).slice(0, 48) : undefined,
    startMs: Math.round(rel),
    durMs: Math.max(0, Math.min(Math.round(durMs), 3_600_000)),
    meta: cleanMeta(meta),
  })
}

/**
 * 阶段开始计时，返回收尾函数。
 *
 *   const done = spanStart('play.resolve', { site })
 *   … await fetchPlay(…)
 *   done(true)
 */
export function spanStart(
  stage: string,
  meta?: TraceMeta,
): (ok: boolean, code?: string, extra?: TraceMeta) => void {
  const t0 = Date.now()
  return (ok, code, extra) => {
    addSpan(stage, ok, Date.now() - t0, code, { ...(meta || {}), ...(extra || {}) })
  }
}

/** 包一个异步调用（失败自动记 code=EXCEPTION）。 */
export async function withSpan<T>(
  stage: string,
  fn: () => Promise<T>,
  meta?: TraceMeta,
): Promise<T> {
  const done = spanStart(stage, meta)
  try {
    const r = await fn()
    done(true)
    return r
  } catch (e) {
    done(false, 'EXCEPTION', { code: (e as Error)?.name || 'Error' })
    throw e
  }
}

/** 结束链路：落本地环、按失败/采样上报。 */
export function endTrace(ok: boolean, code?: string): void {
  const t = active
  active = null
  if (!t) return
  t.endedAt = Date.now()
  t.ok = ok
  if (code) t.code = String(code).slice(0, 48)
  pushLocal(t)
  /*
   * 失败必报；成功按场景采样：
   *   · play / search / detail 是"用户真的做了一件事"，100% 上报 ——
   *     只有把客户端意图与服务端 span 合并，树才完整（否则只剩 http+sites）；
   *   · 其余（轮询、后台刷新）10%，避免把存储当免费的。
   */
  const sample =
    t.scene === 'play' || t.scene === 'search' || t.scene === 'detail'
      ? 1
      : SUCCESS_SAMPLE
  if (!ok || Math.random() < sample) {
    try {
      sink?.(t)
    } catch {
      /* 上报失败绝不影响业务 */
    }
  }
}

function pushLocal(t: TraceRecord): void {
  local.push(t)
  if (local.length <= LOCAL_CAP) return
  const idx = local.findIndex((x) => x.ok)
  local.splice(idx >= 0 ? idx : 0, 1)
}

/** 最近的链路（新→旧）。 */
export function listTraces(limit = 20): TraceRecord[] {
  const n = Math.max(1, Math.min(limit, LOCAL_CAP))
  return local.slice(-n).reverse()
}

export function getTrace(id: string): TraceRecord | null {
  for (let i = local.length - 1; i >= 0; i--) {
    if (local[i].traceId === id) return local[i]
  }
  return null
}

/** 最近失败的链路（AI 上下文用）。 */
export function recentFails(limit = 3): TraceRecord[] {
  return local.filter((t) => !t.ok).slice(-Math.max(1, limit)).reverse()
}

/** 记一个用户动作（会话记忆；不含正文，只留语义）。 */
export function noteAction(kind: string, detail?: string): void {
  actions.push({ at: Date.now(), kind: String(kind).slice(0, 24), detail: detail ? String(detail).slice(0, 40) : undefined })
  if (actions.length > 20) actions.splice(0, actions.length - 20)
}

/** 会话记忆快照（AI 上下文与 meow_state 用）。 */
export function sessionState(): {
  sessionId: string
  actions: Array<{ at: number; kind: string; detail?: string }>
  lastFails: Array<{ traceId: string; scene: string; code?: string; at: number; topStage?: string }>
} {
  return {
    sessionId: SID,
    actions: actions.slice(-10),
    lastFails: recentFails(5).map((t) => ({
      traceId: t.traceId,
      scene: t.scene,
      code: t.code,
      at: t.endedAt || t.startedAt,
      topStage: topFailStage(t)?.stage,
    })),
  }
}

/** 链路里第一个失败的阶段（"断在哪"的直接答案）。 */
export function topFailStage(t: TraceRecord): TraceSpan | undefined {
  return t.spans.find((s) => !s.ok)
}

/** 链路一句话摘要（错误页/UI 用，≤120 字）。 */
export function summarizeTrace(t: TraceRecord): string {
  const fails = t.spans.filter((s) => !s.ok)
  const first = fails[0]
  const dur = Math.max(0, (t.endedAt || Date.now()) - t.startedAt)
  const head = `${t.scene}/${t.goal} · ${t.spans.length} spans · ${dur}ms`
  if (!t.ok || fails.length) {
    return `${head} · 失败 ${fails.length} 处${first ? `：${first.stage}${first.code ? ' ' + first.code : ''}` : ''}`
  }
  return `${head} · 正常`
}

/** 当前/最近一条失败链路的摘要（错误页挂载时调用）。 */
export function lastFailHint(): string {
  const t = active || local[local.length - 1]
  if (!t) return ''
  return summarizeTrace(t)
}

/**
 * HTTP 层调用：有活动链路才记 span，没有就什么也不做。
 *
 * 为什么不在没有链路时自动新建：健康检查 8 秒一次、状态同步 5 秒一次，
 * 全建成链路会瞬间把 200 条环形打满，真正的播放现场反而被挤掉。
 */
export function noteHttp(
  method: string,
  path: string,
  status: number,
  durMs: number,
  ok?: boolean,
  code?: string,
): void {
  if (!active) return
  addSpan(
    'http',
    ok === undefined ? status < 400 : ok,
    durMs,
    code || (status >= 400 ? `HTTP_${status}` : undefined),
    { method, path: pathClass(path), status },
  )
}

/** 路径归类（与后端 `Trace.classify` 同一判据，便于两端对齐）。 */
export function pathClass(path: string): string {
  const p = String(path || '').split('?')[0]
  // image 必须先映射：它和后端 classify 的 /api/poster 同名，便于两端聚合
  if (p === '/api/proxy/image' || p.startsWith('/api/proxy/image/')) return '/api/poster'
  const fixed = [
    '/api/proxy/stream', '/api/proxy/danmaku', '/api/search/task',
    '/api/search', '/api/library/stream', '/api/transcode', '/api/cache', '/api/state',
    '/api/logs', '/api/trace', '/api/metrics', '/api/diagnostics',
  ]
  for (const f of fixed) {
    if (p === f || p.startsWith(f + '/')) return f
  }
  const parts = p.split('?')[0].split('/')
  if (parts.length >= 4 && parts[1] === 'api') return `/api/*/${parts[parts.length - 1]}`
  return p.slice(0, 60)
}

/** URL → 仅 host（meta 里绝不出现完整媒体地址）。 */
export function hostOf(url: string): string {
  try {
    return new URL(String(url)).host.slice(0, 80)
  } catch {
    return ''
  }
}

/** 测试用：清空所有状态，避免用例相互污染。 */
export function __resetTraceForTest(): void {
  active = null
  local.length = 0
  actions.length = 0
  seq = 0
}
