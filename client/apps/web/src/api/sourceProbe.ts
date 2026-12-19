import { request } from './index'

/**
 * 源探测：判断一个源是不是「正常源」的完整链路探针。
 *
 * 后端 /api/source-probe 的契约见 site/docs/dev/api-contract.md。
 * 三条缺一不可：①探活（home）②展示（tab→列表→剧集）③逐集播放。
 * 只有 full/sample 链路 ok=true 才算正常源；alive/display 的 ok 只代表浅层通过，
 * 角标会单独标「仅探活 / 仅展示」，与后端 normal 计数同口径。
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
  depth?: ProbeDepth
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
    failed: SourceProbeFail[]
    ms: number
  }
  sample?: {
    tabs?: Array<{ id: string; name: string }>
    vodId?: string
    vodName?: string
    episodes?: number
    lines?: number
  }
}

/**
 * 源列表角标用的主状态。
 * aliveOnly / displayOnly 是「通过了浅层但没验完整链路」的独立状态，
 * 不能混进 normal —— 后端 normal 计数也只算 full/sample。
 * masked 是锁定隐私源的出口形态：只说明「测过但身份已隐藏」。
 * 已停用、隐私标记、降级是正交标记，不混进这里。
 */
export type ProbeStatus =
  | 'normal'
  | 'aliveOnly'
  | 'displayOnly'
  | 'unreachable'
  | 'display'
  | 'play'
  | 'masked'
  | 'untested'

export const PROBE_STATUS_META: Record<
  ProbeStatus,
  { label: string; full: string; dot: string }
> = {
  normal: { label: '正常', full: '正常源', dot: 'bg-ok' },
  aliveOnly: { label: '探活', full: '仅探活通过', dot: 'bg-warn/70' },
  displayOnly: { label: '展示', full: '仅展示通过', dot: 'bg-warn' },
  unreachable: { label: '失联', full: '探活失败', dot: 'bg-hot' },
  display: { label: '无展示', full: '展示异常', dot: 'bg-warn' },
  play: { label: '播不了', full: '播放失败', dot: 'bg-hot/70' },
  masked: { label: '隐藏', full: '隐私源结果已隐藏', dot: 'bg-ink-3' },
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
    if (result.depth === 'alive') return 'aliveOnly'
    if (result.depth === 'display') return 'displayOnly'
    return 'normal'
  }
  const bad = (result.checks || []).filter((c) => !c.ok).map((c) => c.id)
  if (bad.includes('alive')) return 'unreachable'
  if (bad.some((id) => id === 'tab' || id === 'list' || id === 'episode')) return 'display'
  if (bad.includes('play')) return 'play'
  return 'untested'
}

/** tooltip 用：状态 + 第一条坏点，别把整份 checks 塞进去。 */
export function probeStatusDetail(result?: SourceProbeResult | null): string {
  const status = probeStatusOf(result)
  const meta = PROBE_STATUS_META[status]
  if (!result || status === 'untested') return meta.full
  const problem = (result.problems || [])[0]
  const failed = (result.checks || []).find((c) => !c.ok && c.detail)
  return problem || failed?.detail || meta.full
}

/** GET /api/source-probe/state 的最近一次盘点 */
export interface SourceProbeState {
  ok: boolean
  at: number
  durationMs: number
  total: number
  normal: number
  abnormal: number
  running: string
  results: SourceProbeResult[]
}

export interface SourceProbeOpts {
  /** alive=只探活 / display=到剧集 / full=逐集播放 / sample=随机 tab+剧+一集抽检 */
  depth?: ProbeDepth
  /** 每站最多验多少集（0/不传 = full 上限 50；传入值也会被后端截到 50） */
  maxEpisodes?: number
}

export interface SourceProbeStartResult {
  ok: boolean
  taskId: string
  total: number
  depth?: ProbeDepth
}

export interface SourceProbeTask {
  ok: boolean
  taskId: string
  done: boolean
  failed?: boolean
  depth?: ProbeDepth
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

/** 请求后端在当前站点结束后停止任务；不会中断正在进行的单站探测。 */
export function cancelSourceProbe(taskId: string): Promise<{ ok: boolean; taskId: string; cancelled: boolean }> {
  return request(`/api/source-probe/task/${encodeURIComponent(taskId)}/cancel`, { method: 'POST' })
}

export function clearSourceProbeState(): Promise<{ ok: boolean }> {
  return request('/api/source-probe/state', { method: 'DELETE' })
}
