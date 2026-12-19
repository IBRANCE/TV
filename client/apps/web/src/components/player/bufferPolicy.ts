/**
 * 缓冲策略的纯判断（2026-12-05）。
 *
 * <p>抽出来的原因和 playbackPolicy 一样：这些阈值只能靠"慢源 + 真机"才验证得出，
 * 放在组件里既没法单测、也会被后续改动悄悄改坏。这里只做纯函数，
 * 副作用（改 hls.config、改 currentTime）全部留在 VideoPlayer。
 *
 * <p>设计口径（用户 2026-12-05）：
 *   · 慢源要"多缓冲、降门槛"，不能一卡就换线；
 *   · 缓冲上限由**内存预算**封顶，防低端机暴毙；
 *   · 判死看"还有没有字节在涨"，不看 currentTime 单点；
 *   · 换线是最后一级，不是第一反应。
 */

/** 用户可选的三档缓冲策略（设置页） */
export type BufferMode = 'auto' | 'low' | 'aggressive'

/** 一片的实测数据 */
export interface FragSample {
  /** 分片时长（秒） */
  durationSec: number
  /** 加载耗时（毫秒） */
  loadMs: number
}

/** 实时倍率：分片时长 / 加载耗时。>1 = 下载比播放快，缓冲在涨 */
export function fragRatio(s: FragSample): number {
  const loadSec = s.loadMs / 1000
  if (!(s.durationSec > 0) || !(loadSec > 0)) return 0
  return s.durationSec / loadSec
}

/**
 * 设备前向缓冲的字节预算（MB）。
 *
 * <p>为什么按 deviceMemory 而不是只看 tvShell：TV 盒子有 2GB 也有 8GB，
 * 一刀切 48MB 会让高配盒子白白浪费抗抖动能力，也会让 4K 源永远只有 60s。
 *
 * <p>未知内存（WKWebView 没有 deviceMemory）走保守值：TV 64MB、桌面 144MB。
 */
export function deviceBufferBudgetMB(
  deviceMemoryGB: number | undefined,
  tvShell: boolean,
  mode: BufferMode = 'auto',
): number {
  if (mode === 'low') return 48
  const mem = Number(deviceMemoryGB)
  const known = Number.isFinite(mem) && mem > 0
  let mb: number
  if (!known) mb = tvShell ? 64 : 144
  else if (mem <= 2) mb = 56
  else if (mem <= 4) mb = 88
  else if (mem <= 6) mb = 120
  else mb = 144
  // 激进档只在"桌面或 ≥6GB"上生效：低配盒子加缓冲只会换来 OOM/掉帧
  if (mode === 'aggressive' && (!tvShell || (known && mem >= 6))) mb = Math.round(mb * 1.5)
  return mb
}

export interface BufferTargetInput {
  /** 基础档：TV 60s / 桌面 90s */
  baseSec: number
  slowMode: boolean
  /** 当前档码率（bps）；未知传 0 */
  bitrateBps: number
  deviceMemoryGB?: number
  tvShell: boolean
  mode: BufferMode
}

export interface BufferTarget {
  /** hls.js 目标前向缓冲（秒） */
  targetSec: number
  /** hls.js 硬顶（秒）。等于 target，避免低码率时被 maxBufferSize 反推抬高 */
  maxSec: number
  /** 传给 hls.js 的 maxBufferSize（字节） */
  maxBufferSizeBytes: number
  /** 本次用的字节预算（MB，诊断用） */
  budgetMB: number
}

/** 慢源额外加的秒数（在基础档上加） */
export const SLOW_EXTRA_SEC = 60
/** 缓冲秒数的绝对上限：再高都是浪费内存 */
export const HARD_MAX_SEC = 300

/**
 * 动态缓冲目标。
 *
 * <p>核心是"秒数 ≤ 字节预算换出来的秒数"，所以高码率源不会因为
 * 提高 target 把内存撑爆；低码率源则能真正吃到 120s+。
 *
 * <p>base 本身超预算时（4K 60s ≈ 150MB > 88MB）仍然以 base 为准：
 * 低于 60s 的点播缓冲没有意义，这是软预算。
 */
export function adaptiveBufferTarget(i: BufferTargetInput): BufferTarget {
  const budgetMB = deviceBufferBudgetMB(i.deviceMemoryGB, i.tvShell, i.mode)
  const budgetBytes = budgetMB * 1024 * 1024
  const base = Math.max(10, Math.round(i.baseSec))
  const wanted = base + (i.slowMode ? SLOW_EXTRA_SEC : 0)
  // 码率未知时按 4Mbps 估：够保守，也不会把 1080p 源压到 30s
  const bps = i.bitrateBps > 0 ? i.bitrateBps : 4_000_000
  const secByMem = (budgetBytes * 8) / bps
  const targetSec = Math.min(HARD_MAX_SEC, Math.max(base, Math.min(wanted, Math.floor(secByMem))))
  return {
    targetSec,
    maxSec: targetSec,
    maxBufferSizeBytes: budgetBytes,
    budgetMB,
  }
}

/** 慢源检测的判定线：低于它算"生产跟不上" */
export const SLOW_RATIO = 1.15
/** 退出线：留出滞回，避免在 1.15 附近来回抖 */
export const FAST_RATIO = 1.35
/** 需要连续快多久才退出慢源模式 */
export const SLOW_EXIT_HOLD_MS = 60_000

export interface SlowEvalInput {
  active: boolean
  /** 最近 6 片，旧 → 新 */
  samples: FragSample[]
  /** 最近 180 秒内的欠载次数 */
  underruns180s: number
  /** 慢源模式下"连续快"的起点；未连续快时为 null */
  fastSinceMs: number | null
  nowMs: number
}

export interface SlowEvalResult {
  active: boolean
  fastSinceMs: number | null
  /** 触发原因，写调试面板 */
  reason: 'ratio' | 'underrun' | 'recovered' | 'hold' | 'none'
}

/**
 * 慢源模式的状态迁移（带迟滞）。
 *
 * <p>进入看最近 6 片里有多少片 < 1.15，且最近 3 片必须有慢片；
 * 一次欠载（不论比例）也直接进入 —— 一次卡顿就值得多缓冲，代价很低。
 *
 * <p>退出要连续 6 片都 > 1.35 且保持 60 秒：慢源往往是"一阵一阵"的，
 * 快两片就退出去，下一波又卡，反复进出反而更差。
 */
export function evaluateSlowMode(i: SlowEvalInput): SlowEvalResult {
  const ratios = i.samples.map(fragRatio)
  if (!i.active) {
    const last3 = ratios.slice(-3)
    const slowTotal = ratios.filter((r) => r > 0 && r < SLOW_RATIO).length
    const last3Slow = last3.some((r) => r > 0 && r < SLOW_RATIO)
    if (i.underruns180s >= 1) return { active: true, fastSinceMs: null, reason: 'underrun' }
    if (slowTotal >= 3 && last3Slow) return { active: true, fastSinceMs: null, reason: 'ratio' }
    return { active: false, fastSinceMs: null, reason: 'none' }
  }
  const allFast = ratios.length >= 6 && ratios.every((r) => r > FAST_RATIO)
  if (!allFast) return { active: true, fastSinceMs: null, reason: 'hold' }
  const since = i.fastSinceMs ?? i.nowMs
  if (i.nowMs - since >= SLOW_EXIT_HOLD_MS) {
    return { active: false, fastSinceMs: null, reason: 'recovered' }
  }
  return { active: true, fastSinceMs: since, reason: 'hold' }
}

/** 预取窗口下限：再少就顶不住按连接限速的慢源 */
export const PREFETCH_DEPTH_MIN = 3
/** 预取窗口上限：与后端 PREFETCH_POOL 的 max 对齐，再多只会和播放连接抢带宽 */
export const PREFETCH_DEPTH_MAX = 8
/** 初始窗口：未欠载、未 seek 时的常态值 */
export const PREFETCH_DEPTH_START = 5
/** 两次调整的最小间隔，避免一次抖动就把窗口拉满/收光 */
export const PREFETCH_ADJUST_MS = 10_000

export interface PrefetchDepthInput {
  current: number
  /** 距目标缓冲还差多少秒；<=0 表示不需要补 */
  deficitSec: number
  /** 最近 60 秒内的欠载次数 */
  underruns60s: number
  /** 最近 3 片平均加载毫秒；没有样本传 0 */
  recentLoadMs: number
  nowMs: number
  /** 上次真正调整窗口的时刻；初始传 0 */
  lastAdjustMs: number
}

/**
 * 自适应预取窗口（2026-12-19）。
 *
 * <p>窗口 = 一次最多并发拉几片。固定值在快源上是浪费，在按连接限速的慢源上
 * 又可能不够：4 路实测聚合 ~3.6 Mbps，仍顶不住 8.3–9.6 Mbps 的码率线。
 *
 * <p>按缓冲亏空调：
 *   · 最近 1 分钟欠载过，或亏空 ≥ 90s（seek 到未缓冲位置）→ 直接拉满；
 *   · 亏空 ≥ 30s → +1；
 *   · 亏空 < 10s 且最近 3 片都很快（预取命中 < 120ms）→ -1。
 *
 * <p>10 秒才调一次：一次 waiting 或一片抖动不该让窗口在 3↔8 之间来回跳。
 */
export function nextPrefetchDepth(i: PrefetchDepthInput): number {
  const cur = clampPrefetchDepth(i.current)
  if (i.nowMs - i.lastAdjustMs < PREFETCH_ADJUST_MS) return cur
  if (i.underruns60s > 0 || i.deficitSec >= 90) return PREFETCH_DEPTH_MAX
  if (i.deficitSec >= 30) return Math.min(PREFETCH_DEPTH_MAX, cur + 1)
  if (i.deficitSec < 10 && i.recentLoadMs > 0 && i.recentLoadMs < 120) {
    return Math.max(PREFETCH_DEPTH_MIN, cur - 1)
  }
  return cur
}

function clampPrefetchDepth(n: number): number {
  const v = Math.round(Number(n))
  if (!Number.isFinite(v)) return PREFETCH_DEPTH_START
  return Math.min(PREFETCH_DEPTH_MAX, Math.max(PREFETCH_DEPTH_MIN, v))
}

export type StallKind = 'network' | 'decode' | 'gap' | 'hard'

export interface StallInput {
  /** 当前前向缓冲（秒） */
  aheadSec: number
  /** 距离最后一次收到字节（毫秒） */
  lastByteAgeMs: number
  /** 最近一次采样窗口内的丢帧数 */
  droppedRecent: number
  /** buffered 区间数 */
  bufferedRanges: number
  /** 播放器/HLS 记到的 HTTP 状态码，0 = 无 */
  httpCode: number
  /** 本次换源成功加载过几个分片 */
  fragsLoaded: number
}

/**
 * 卡住的四种性质，决定后续走哪条链。
 *
 * <p>顺序有讲究：
 *   1. 4xx（除 403）是硬错，换线；
 *   2. 一个分片都没成功 + 20s 没字节 = 死源，别等了；
 *   3. 缓冲见底：还有字节在涨 → 网络慢（耐等），否则死源；
 *   4. 缓冲很厚却不动 + 在丢帧 → 解码扛不住（降档/转码），换线没用；
 *   5. 多段缓冲但不连续 → 空洞，nudge。
 */
export function classifyStall(i: StallInput): StallKind {
  const code = i.httpCode || 0
  if (code >= 400 && code < 500 && code !== 403) return 'hard'
  if (i.fragsLoaded === 0 && i.lastByteAgeMs >= 20_000) return 'hard'
  if (i.aheadSec < 2) return i.lastByteAgeMs < 20_000 ? 'network' : 'hard'
  if (i.aheadSec > 8 && i.droppedRecent > 0) return 'decode'
  if (i.bufferedRanges > 1) return 'gap'
  return 'decode'
}

export type LadderAction = 'nudge' | 'downshift' | 'reload' | 'flush' | 'wait' | 'fail'

/**
 * 恢复阶梯的动作表。
 *
 * <p>0 跳洞（不破坏缓冲）、1 降档（多码率才做）、2 重拉当前片（不清缓冲）、
 * 3 清前向脏缓冲、4 继续等（有字节就等到 45s）、5 换线。
 *
 * <p>为什么把"重拉"排在"清缓冲"前：stopLoad/startLoad 不会丢已缓冲内容，
 * 代价只是一次请求；flush 会真的丢数据，能用前者就不动后者。
 */
export function ladderActionFor(step: number, hasLevels: boolean): LadderAction {
  switch (step) {
    case 0:
      return 'nudge'
    case 1:
      return hasLevels ? 'downshift' : 'reload'
    case 2:
      return 'reload'
    case 3:
      return 'flush'
    case 4:
      return 'wait'
    default:
      return 'fail'
  }
}

/** 每一级的等待预算（毫秒），到点没恢复就进下一级 */
export const LADDER_WAIT_MS = [0, 6_000, 8_000, 10_000, 20_000] as const

/** 整条阶梯的判死总时长：慢源最多耐等这么久 */
export const STALL_TOTAL_BUDGET_MS = 45_000

/* ------------------------------------------------------------------
 * 已缓冲区间（进度条灰段的唯一真源）
 *
 * 旧实现只取 `v.buffered.end(v.buffered.length - 1)` 当百分比、一根条从 0 铺过去：
 * TimeRanges 可能有多段（换台/拖进度后常见，中间有洞），洞也被涂成已缓冲；
 * 它的末端 == end，hls.js 的 BufferHelper.bufferedInfo 判 in-buffer 是 `pos < end`
 * （严格小于），点到灰条最末端其实仍会重新拉分片。
 * ------------------------------------------------------------------ */

/** 一条已缓冲区间（秒） */
export interface BufferedSpan {
  start: number
  end: number
}

/** 边界余量（秒）：贴着区间末端要让出这么多，hls 才认为在缓冲内 */
export const BUFFERED_EDGE_SEC = 0.05

/**
 * `video.buffered`（TimeRanges）→ 数组。
 *
 * <p>TimeRanges 只能 start(i)/end(i)；jsdom 的测试 mock 往往只有 `length:0, end`
 * （连 start 都没有），读不到就返回空，不能抛。
 */
export function bufferedSpans(
  b: { length: number; start?: (i: number) => number; end?: (i: number) => number } | null | undefined,
): BufferedSpan[] {
  const out: BufferedSpan[] = []
  if (!b || !b.length || typeof b.start !== 'function' || typeof b.end !== 'function') return out
  for (let i = 0; i < b.length; i++) {
    let s = NaN
    let e = NaN
    try {
      s = b.start(i)
      e = b.end(i)
    } catch {
      continue
    }
    if (Number.isFinite(s) && Number.isFinite(e) && e > s) out.push({ start: s, end: e })
  }
  return out
}

/**
 * 把已缓冲区间换算成进度条上的 0–100 百分比段。
 *
 * <p>逐段算：中间有洞就空出来，不再把 0→末段 end 整条当已缓冲。
 * 用 shownDur（转码时是真实总时长）归一，和已播放条的 shownPct 同一把尺。
 */
export function bufferedSegmentsPct(
  spans: BufferedSpan[],
  duration: number,
): Array<{ left: number; width: number }> {
  if (!(duration > 0)) return []
  const segs: Array<{ left: number; width: number }> = []
  for (const r of spans) {
    const left = Math.max(0, Math.min(100, (r.start / duration) * 100))
    const right = Math.max(0, Math.min(100, (r.end / duration) * 100))
    if (right - left >= 0.02) segs.push({ left, width: right - left })
  }
  return segs
}

/**
 * 该点是否落在缓冲里（与 hls.js BufferHelper.bufferedInfo 的判据一致：pos < end）。
 * 注意 sec === end 不算（这正是「灰条到 2:00 却还要缓冲」的边界）。
 * 需要「能立刻播」时先用 snapSeekIntoBuffered() 把贴边的目标退回来。
 */
export function isBufferedAt(sec: number, spans: BufferedSpan[]): boolean {
  if (!Number.isFinite(sec)) return false
  for (const r of spans) {
    if (sec >= r.start && sec < r.end) return true
  }
  return false
}

/**
 * 把 seek 目标吸附进「真的能无缝起播」的缓冲里：
 *   · 已在区间内且离末端还有余量 → 原样返回；
 *   · 贴在灰条最末端（== end）→ 退到 end - edge（hls 的 in-buffer 判据是 pos < end）；
 *   · 落在小洞（≤0.5s）→ 挪到下一段起点（hls maxBufferHole 0.5 视作连续）。
 * 其余原样返回（未缓冲，按正常流程加载）。
 */
export function snapSeekIntoBuffered(
  target: number,
  spans: BufferedSpan[],
  edge = BUFFERED_EDGE_SEC,
): number {
  if (!Number.isFinite(target)) return target
  for (const r of spans) {
    // 含 end：灰条末端 == end 也要吸附回来（hls 的 in-buffer 判据是 pos < end）
    if (target >= r.start && target <= r.end) {
      return target >= r.end - edge ? Math.max(r.start, r.end - edge) : target
    }
  }
  for (const r of spans) {
    if (target < r.start && r.start - target <= 0.5) return r.start
  }
  return target
}
