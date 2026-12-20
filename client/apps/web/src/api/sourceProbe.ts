import { request } from './index'

/**
 * 源探测：判断一个源是不是「正常源」的完整链路探针。
 *
 * 后端 /api/source-probe 的契约见 site/docs/dev/api-contract.md。
 * 三条缺一不可：①探活（home）②展示（tab→列表→剧集）③逐集播放。
 * 播放项的判据是**应用内链路**：视频走 /api/proxy/stream，图集走 /api/proxy/image，
 * 加密源 proxy:// 走 /proxy/<do>.mpd；网盘分享页不算应用内可播。
 * full/sample 链路 ok=true 才计入后端 normal 统计，但只有未截断、未抖动且播放项
 * 全过的 full 才是 verified=true；抽检/截断/多轮不稳标「抽检 / 未全验」。
 * alive/display 的 ok 只代表浅层通过，角标单独标「仅探活 / 仅展示」。
 * 锁源出口结果 identity 被抹掉（site/name 为空），用稳定的 maskedKey 定位和展示。
 */

/** 探测深度：alive=只探活 / display=到剧集 / full=逐集播放 / sample=随机抽一集 */
export type ProbeDepth = 'alive' | 'display' | 'full' | 'sample'

/** 单个检查项。id 是固定五个：alive / tab / list / episode / play */
export interface SourceProbeCheck {
  id: string
  ok: boolean
  detail: string
}

export interface SourceProbeFail {
  index: number
  name: string
  error: string
}

/** 一站一次探测结果（/api/source-probe 的 results[i]） */
export interface SourceProbeResult {
  site: string
  name: string
  /** 锁定的隐私源（探测默认覆盖，但产品其它出口仍隐藏） */
  privacy?: boolean
  /** 锁定态的出口结果只留状态与统计：site/name/sample 已由后端抹掉 */
  masked?: boolean
  /** 锁源结果的稳定匿名键（SHA-256 前 6 字节 hex，前缀 m-），用于合并/渲染 */
  maskedKey?: string
  depth?: ProbeDepth
  /** 本次结论覆盖范围：full 完整 / sample 随机抽检 / partial 截断抽验 / alive / display */
  scope?: 'full' | 'sample' | 'partial' | 'alive' | 'display'
  /** 完整验证通过：仅 full、未截断、多轮稳定且所有播放检查通过时为 true */
  verified?: boolean
  /** 多轮复跑结论不稳定（部分轮次通过或坏点漂移） */
  unstable?: boolean
  /** 多轮复跑实际跑了几轮（即使首轮通过也会按 rounds 复跑） */
  rounds?: number
  /** 多轮复跑里通过的轮数（全失败为 0） */
  okRounds?: number
  /** 后端生成的结论说明（抽检/截断/多轮不稳/取消原因），直接展示 */
  note?: string
  ok: boolean
  at: number
  ms: number
  checks: SourceProbeCheck[]
  problems: string[]
  play?: {
    total: number
    checked: number
    okCount: number
    failCount: number
    /** 脱敏结果不返回失败明细，故为可选 */
    failed?: SourceProbeFail[]
    /** 因 maxEpisodes/上限截断，只验了部分剧集 */
    limited?: boolean
    /** 失败集里有多少是网盘分享链接（有效但应用内不能播）；全为外部时前端标「外部」 */
    external?: number
    ms: number
  }
  sample?: {
    mode?: 'full' | 'sample'
    searchOnly?: boolean
    tabs?: Array<{ id: string; name: string }>
    tabId?: string
    tabName?: string
    listFrom?: string
    vodId?: string
    vodName?: string
    episodes?: number
    lines?: number
    episodeIndex?: number
    episodeName?: string
  }
}

/**
 * 源列表角标用的主状态。
 * aliveOnly / displayOnly 是「通过了浅层但没验完整链路」的独立状态，
 * 不能混进 normal —— 后端 normal 计数也只算 full/sample。
 * sample / unverified 是 ok 但未完整验证：抽检、截断、多轮不稳或 play.limited。
 * external 是链接有效但只能在网盘应用打开的分享页：应用内不可播，但不是源站故障。
 * incomplete 是预算/取消/异常导致没跑完（有原因可展示），不能退化成「未测」。
 * masked 是锁定隐私源的出口形态：只说明「测过但身份已隐藏」。
 * 已停用、隐私标记、降级是正交标记，不混进这里。
 */
export type ProbeStatus =
  | 'normal'
  | 'sample'
  | 'unverified'
  | 'aliveOnly'
  | 'displayOnly'
  | 'unreachable'
  | 'display'
  | 'play'
  | 'external'
  | 'masked'
  | 'incomplete'
  | 'untested'

export const PROBE_STATUS_META: Record<
  ProbeStatus,
  { label: string; full: string; dot: string }
> = {
  normal: { label: '正常', full: '正常源', dot: 'bg-ok' },
  sample: { label: '抽检', full: '抽检通过（未完整验证）', dot: 'bg-warn/70' },
  unverified: { label: '未全验', full: '未完整验证', dot: 'bg-warn/70' },
  aliveOnly: { label: '探活', full: '仅探活通过', dot: 'bg-warn/70' },
  displayOnly: { label: '展示', full: '仅展示通过', dot: 'bg-warn' },
  unreachable: { label: '失联', full: '探活失败', dot: 'bg-hot' },
  display: { label: '无展示', full: '展示异常', dot: 'bg-warn' },
  play: { label: '播不了', full: '播放失败', dot: 'bg-hot/70' },
  /** 网盘分享页有效，但应用内不能播：不是源坏了，别用红色「播不了」吓人。 */
  external: { label: '外部', full: '网盘分享链接（应用内不可播）', dot: 'bg-warn/70' },
  masked: { label: '隐藏', full: '隐私源结果已隐藏', dot: 'bg-ink-3' },
  /** 探测中途预算耗尽/取消/异常：不是“没测过”，必须让用户看见中断原因。 */
  incomplete: { label: '中断', full: '探测未完成', dot: 'bg-warn' },
  untested: { label: '未测', full: '未探测', dot: 'bg-ink-3' },
}

/**
 * 把一次探测结果压成角标状态。优先级：探活失败 > 展示异常 > 播放失败 > 正常。
 * 下游检查里的「未执行」会被上游失败覆盖，不能单独算一种失败。
 */
export function probeStatusOf(result?: SourceProbeResult | null): ProbeStatus {
  if (!result) return 'untested'
  if (result.masked) return 'masked'
  if (result.ok) {
    if (result.scope === 'alive' || result.depth === 'alive') return 'aliveOnly'
    if (result.scope === 'display' || result.depth === 'display') return 'displayOnly'
    if (result.scope === 'sample' || result.depth === 'sample') return 'sample'
    if (
      result.scope === 'partial'
      || result.verified === false
      || result.unstable
      || result.play?.limited
    ) return 'unverified'
    return 'normal'
  }
  const bad = (result.checks || []).filter((c) => !c.ok).map((c) => c.id)
  if (bad.includes('alive')) return 'unreachable'
  if (bad.some((id) => id === 'tab' || id === 'list' || id === 'episode')) return 'display'
  if (bad.includes('play')) {
    const p = result.play
    // 所有验到的剧集都是网盘分享页 → 外部链接，不是源站故障。
    if (p && p.external && p.external === p.failCount && p.failCount === p.checked) return 'external'
    return 'play'
  }
  // 旧版本只写 ok=false/probs、不写失败 check；有说明就说明“测过但没测完”，
  // 不能退化成「未测」。
  if ((result.note || '').trim() || (result.problems || []).length) return 'incomplete'
  return 'untested'
}

/** tooltip 用：状态 + 第一条坏点，别把整份 checks 塞进去。 */
export function probeStatusDetail(result?: SourceProbeResult | null): string {
  const status = probeStatusOf(result)
  const meta = PROBE_STATUS_META[status]
  if (!result) return meta.full
  if (status === 'masked') return meta.full
  const note = (result.note || '').trim()
  if (status === 'untested' || status === 'incomplete') {
    return (result.problems || [])[0] || note || meta.full
  }
  if (status === 'normal' || status === 'sample' || status === 'unverified') {
    if (note) return note
    if (status === 'unverified') {
      if ((result.rounds || 0) > 1) return `复跑 ${result.rounds} 轮仅 ${result.okRounds || 0} 轮通过`
      const p = result.play
      if (p?.limited) return `截断抽验：已验 ${p.checked} 集，共 ${p.total} 集`
      return meta.full
    }
    return meta.full
  }
  const problem = (result.problems || [])[0]
  const failed = (result.checks || []).find((c) => !c.ok && c.detail)
  return problem || failed?.detail || note || meta.full
}

/** 结果稳定键：正常源用 site，脱敏结果用 maskedKey 或下标，避免空 site 相互覆盖。 */
export function probeResultKey(result?: SourceProbeResult | null, index = 0): string {
  if (!result) return ''
  return result.site || result.maskedKey || `masked-${index}`
}

/** GET /api/source-probe/state 的最近一次盘点 */
export interface SourceProbeRunningTask {
  id?: string
  depth?: ProbeDepth
  parallelism?: number
  total?: number
  finished?: number
  startedAt?: number
  elapsedMs?: number
  cancelled?: boolean
}

export interface SourceProbeState {
  ok: boolean
  at: number
  durationMs: number
  total: number
  normal: number
  abnormal: number
  running: string
  /** 后端进行中任务的进度快照；没在跑时为空对象 {} */
  runningTask?: SourceProbeRunningTask
  results: SourceProbeResult[]
}

export interface SourceProbeOpts {
  /** alive=只探活 / display=到剧集 / full=逐集播放 / sample=随机 tab+剧+一集抽检 */
  depth?: ProbeDepth
  /** 每站最多验多少集（0/不传 = full 上限 50；传入值也会被后端截到 50） */
  maxEpisodes?: number
  /** 每站复跑轮数（1–5，默认 1）；多轮里部分通过/坏点漂移会标 unstable */
  rounds?: number
  /** 站级并行度（1–16，默认 8）；全量盘点靠它把串行两小时压到十几分钟 */
  parallelism?: number
}

export interface SourceProbeStartResult {
  ok: boolean
  taskId: string
  total: number
  depth?: ProbeDepth
  parallelism?: number
}

export interface SourceProbeTask {
  ok: boolean
  taskId: string
  done: boolean
  failed?: boolean
  cancelled?: boolean
  depth?: ProbeDepth
  parallelism?: number
  total: number
  finished: number
  normal: number
  abnormal: number
  startedAt: number
  endedAt: number
  results: SourceProbeResult[]
}

export interface SourceProbeSyncResult {
  ok: boolean
  total: number
  normal: number
  depth?: ProbeDepth
  results: SourceProbeResult[]
}

export function fetchSourceProbeState(): Promise<SourceProbeState> {
  return request<SourceProbeState>('/api/source-probe/state')
}

/** 同步探测少量源（单站完整探测可能几十秒，timeout 给足）。 */
export function probeSourceSites(sites: string[], opts: SourceProbeOpts = {}): Promise<SourceProbeSyncResult> {
  return request<SourceProbeSyncResult>('/api/source-probe', {
    method: 'POST',
    body: { sites, async: false, ...opts },
    timeout: 300_000,
  })
}

/** 起一个异步全量探测任务（站点多、耗时长）。 */
export function startSourceProbe(
  sites?: string[],
  opts: SourceProbeOpts = {},
): Promise<SourceProbeStartResult> {
  const body: Record<string, unknown> = { async: true, ...opts }
  // 空数组是显式「没有目标」语义；后端只有收到 sites 字段才不做默认全量兜底。
  if (sites) body.sites = sites
  return request<SourceProbeStartResult>('/api/source-probe', {
    method: 'POST',
    body,
    timeout: 30_000,
  })
}

export function fetchSourceProbeTask(taskId: string): Promise<SourceProbeTask> {
  return request<SourceProbeTask>(`/api/source-probe/task/${encodeURIComponent(taskId)}`)
}

/** 请求后端停止任务：置取消标记并中断站级线程池，排队中的源不再启动。 */
export function cancelSourceProbe(taskId: string): Promise<{ ok: boolean; taskId: string; cancelled: boolean }> {
  return request(`/api/source-probe/task/${encodeURIComponent(taskId)}/cancel`, { method: 'POST' })
}

export function clearSourceProbeState(): Promise<{ ok: boolean }> {
  return request('/api/source-probe/state', { method: 'DELETE' })
}
