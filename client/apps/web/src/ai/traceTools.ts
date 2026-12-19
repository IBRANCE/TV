/**
 * 观测类工具：链路 / 体检 / 动作。
 *
 * 单独成文件的原因：这三块依赖 `@/trace` 与 `@/actions`，而 tools.ts 是
 * "纯 API 包装"层；混在一起会让 tools.ts 的依赖图变成一团，单测也更难写。
 * 对外仍从 tools.ts 统一导出（注册表只有一处）。
 */

import { apiBase, fetchSearchAllWait } from '@/api'
import { fetchHealthState } from '@/api/health'
import { fetchServerLogs, readClientLogs, readEvents } from '@/api/logs'
import { getTrace, listTraces, recentFails, summarizeTrace, type TraceRecord } from '@/trace'
import { listActions, runAction } from '@/actions/registry'
import type { ToolResult } from './tools'

function ok<T>(data: T, summary: string): ToolResult<T> {
  return { ok: true, data, summary }
}

function fail<T>(error: string): ToolResult<T> {
  return { ok: false, error }
}

async function getJson<T>(path: string): Promise<T | null> {
  try {
    const r = await fetch(`${apiBase()}${path}`)
    if (!r.ok) return null
    return (await r.json()) as T
  } catch {
    return null
  }
}

// ---------------------------------------------------------------- 链路

export interface TraceQuery {
  /** 指定 traceId 取单条（本地优先，其次后端） */
  traceId?: string
  scene?: string
  /** 只看包含该阶段的链路，如 stream.frag / play.resolve */
  stage?: string
  /** 只看失败 */
  failedOnly?: boolean
  limit?: number
  /** 单条时传 full 拿完整 span；默认摘要 */
  detail?: 'summary' | 'full'
}

function localTraceSummary(t: TraceRecord) {
  const fails = t.spans.filter((s) => !s.ok)
  return {
    traceId: t.traceId,
    scene: t.scene,
    goal: t.goal,
    startedAt: t.startedAt,
    endedAt: t.endedAt,
    ok: t.ok,
    code: t.code,
    subject: t.subject,
    spanCount: t.spans.length,
    fails: fails.slice(0, 8).map((s) => ({
      stage: s.stage,
      code: s.code,
      startMs: s.startMs,
      durMs: s.durMs,
    })),
  }
}

/**
 * 查链路：一次用户动作的完整树（"断在哪一段"的直接答案）。
 *
 * 数据来源是**本地（本端当前会话）+ 后端（服务端 span + 其他端上报）**：
 * 只读一边会缺另一半——本地有客户端意图，后端有代理/转码/源站的真实状态。
 */
export async function meowTrace(input: TraceQuery = {}): Promise<ToolResult<unknown>> {
  const id = String(input.traceId || '').trim()
  const limit = Math.max(1, Math.min(Number(input.limit || 10), 50))
  if (id) {
    const local = getTrace(id)
    if (local) {
      return ok(
        { trace: input.detail === 'full' ? local : localTraceSummary(local), source: 'client' },
        summarizeTrace(local),
      )
    }
    const r = await getJson<any>(
      `/api/trace?id=${encodeURIComponent(id)}&detail=${input.detail === 'full' ? 'full' : 'summary'}`,
    )
    if (!r || !r.trace) return fail(`没有找到链路 ${id}（可能已被轮转或被重启清空）`)
    return ok(
      { trace: r.trace, source: 'server', stats: r.stats },
      `链路 ${id}：${r.trace.ok ? '正常' : '失败'}，${r.trace.spanCount || r.trace.spans?.length || 0} 个阶段`,
    )
  }
  const q = new URLSearchParams({ limit: String(limit) })
  if (input.scene) q.set('scene', String(input.scene))
  if (input.stage) q.set('stage', String(input.stage))
  if (input.failedOnly) q.set('ok', '0')
  const r = await getJson<any>(`/api/trace?${q.toString()}`)
  const items: any[] = []
  const seen = new Set<string>()
  for (const t of listTraces(limit)) {
    const one = localTraceSummary(t)
    if (seen.has(one.traceId)) continue
    seen.add(one.traceId)
    items.push(one)
  }
  for (const one of (r?.items || []) as any[]) {
    const tid = String(one.traceId || '')
    if (!tid || seen.has(tid)) continue
    seen.add(tid)
    items.push(one)
  }
  // 两端都是"新→旧"，合并后按时间再排一次，避免本地/服务端交错
  items.sort((a, b) => Number(b.startedAt || 0) - Number(a.startedAt || 0))
  const cut = items.slice(0, limit)
  const failed = cut.filter((t) => !t.ok).length
  return ok(
    { items: cut, stats: r?.stats },
    cut.length
      ? `最近 ${cut.length} 条链路（失败 ${failed} 条）`
      : '还没有链路记录；先复现一次问题，或用户尚未在播放页操作',
  )
}

// ---------------------------------------------------------------- 体检

export interface DoctorCheck {
  id: string
  title: string
  ok: boolean
  detail: string
}

/**
 * 体检：一次跑完"能不能用"的探针。
 *
 * 为什么不让模型自己串工具：每项都要不同的参数/字段，串 5 次既慢又不稳定；
 * 固定一套探针保证"同样的问题永远得到同样的结论"，也便于以后做回归。
 */
export async function meowDoctor(): Promise<ToolResult<{ checks: DoctorCheck[] }>> {
  const checks: DoctorCheck[] = []
  const push = (id: string, title: string, ok: boolean, detail: string) =>
    checks.push({ id, title, ok, detail })

  const health = await getJson<any>('/api/health')
  push(
    'backend',
    '后端可达',
    !!health,
    health ? `v${health.version || '?'} · ${health.sites || 0} 源` : '连不上 /api/health',
  )
  if (health) {
    const max = Number(health.poolMax || 0)
    const active = Number(health.poolActive || 0)
    const queue = Number(health.poolQueue || 0)
    push(
      'pool',
      '请求池',
      !max || (active < max && queue === 0),
      max ? `${active}/${max}${queue ? `，排队 ${queue}` : ''}` : '旧后端没有池指标',
    )
    /*
     * 搜索池真实水位（2026-12-01）：active/queue 看不出"卡在闸门"。
     * gateWait > 0 且长时间不降、或慢闸门许可为 0，都是搜索被堵死的直接证据。
     */
    if (health.searchInflight != null || health.searchGateWait != null) {
      const inflight = Number(health.searchInflight || 0)
      const running = Number(health.searchRunning || 0)
      const gateWait = Number(health.searchGateWait || 0)
      const permits = Number(health.searchSlowGatePermits ?? -1)
      const timeouts = Number(health.searchTimeouts || 0)
      const okPool = gateWait <= 0 && (permits < 0 || permits > 0)
      push(
        'searchPool',
        '搜索池',
        okPool,
        `运行 ${running} / 在途 ${inflight} / 闸门等待 ${gateWait}`
          + (permits >= 0 ? ` / 慢闸门许可 ${permits}` : '')
          + ` / 累计超时 ${timeouts}`,
      )
    }
    const avail = Number(health.memAvailMB ?? -1)
    push(
      'memory',
      '内存',
      !(avail >= 0) || avail >= 200,
      avail >= 0 ? `剩余 ${avail}MB / 进程 ${health.rssMB || 0}MB` : '未上报（非 iOS 壳）',
    )
  }
  const hs = await fetchHealthState().catch(() => null)
  push(
    'sources',
    '源健康',
    !hs || ((hs.degraded || []).length === 0 && (hs.disabled || []).length === 0),
    hs
      ? `降级 ${(hs.degraded || []).length} / 停用 ${(hs.disabled || []).length}`
      : '健康状态不可读（旧后端或无记录）',
  )
  const rt = await getJson<any>('/api/runtime/status?probe=1')
  push(
    'runtime',
    '脚本运行时',
    !!rt?.ok,
    rt
      ? `${rt.url || '未配置'} · ${rt.ok ? '可用' : '不可用'} · py=${rt.py || '?'} · 熔断 ${rt.breaker || '?'}`
      : '没有 /api/runtime/status（旧后端）',
  )
  const tr = await getJson<any>('/api/transcode?action=list')
  push(
    'transcode',
    '转码',
    !!tr?.available,
    tr ? `ffmpeg ${tr.available ? '可用' : '缺失'} · ${(tr.jobs || []).length} 个任务` : '转码状态不可读',
  )
  const caps: string[] = Array.isArray(health?.capabilities) ? health.capabilities : []
  push(
    'danmaku',
    '弹幕能力',
    caps.length === 0 || caps.includes('danmaku'),
    caps.length
      ? caps.includes('danmaku')
        ? '后端声明支持弹幕'
        : '后端未声明弹幕能力'
      : '旧后端没有 capabilities',
  )
  const logs = await fetchServerLogs({ limit: 200 }).catch(() => null)
  push(
    'logs',
    '日志可用',
    !!logs && logs.state === 'ok',
    logs && logs.state === 'ok'
      ? `${logs.data?.stats?.total || 0} 条（error ${logs.data?.stats?.errors || 0} / warn ${logs.data?.stats?.warns || 0}）`
      : logs?.detail || '读不到 /api/logs',
  )
  const trace = await getJson<any>('/api/trace?limit=1')
  push(
    'trace',
    '链路可用',
    !!trace?.ok,
    trace?.ok
      ? `已存 ${trace.stats?.count || 0} 条${trace.stats?.dropped ? `（丢弃 ${trace.stats.dropped}）` : ''}`
      : '没有 /api/trace（旧后端）',
  )

  const bad = checks.filter((c) => !c.ok)
  return ok(
    { checks },
    bad.length
      ? `体检 ${checks.length} 项，${bad.length} 项异常：${bad.map((b) => b.title).join('、')}`
      : `体检 ${checks.length} 项全部通过`,
  )
}

// ---------------------------------------------------------------- 动作

export interface ActInput {
  /** 动作 id，如 play.switch_line；不填则列出当前可用动作 */
  action?: string
  args?: Record<string, unknown>
}

/**
 * 执行一个界面动作（唯一写工具）。
 *
 * 只放 danger=none 的动作（换线/重试/切集）：它们可逆、无数据损失。
 * confirm 级（重置健康/清缓存）返回 needsConfirm，由用户在界面点确认；
 * admin 级根本不进注册表。模型不能自己声明"这是安全的"。
 */
export async function meowAct(input: ActInput = {}): Promise<ToolResult<unknown>> {
  const id = String(input.action || '').trim()
  if (!id) {
    const list = listActions().map((a) => ({
      id: a.id,
      title: a.title,
      desc: a.desc,
      danger: a.danger,
      scope: a.scope,
      params: a.params || [],
    }))
    return ok(
      { actions: list },
      list.length
        ? `当前可用动作：${list.map((a) => a.id).join('、')}（必须先有动作再执行）`
        : '当前页面没有可执行动作（播放页才有换线/重试/切集）',
    )
  }
  const out = await runAction(id, (input.args || {}) as Record<string, unknown>)
  if (out.needsConfirm) {
    return { ok: false, data: out, summary: out.detail, error: out.detail }
  }
  const verified =
    out.verified === true
      ? '（已验证生效）'
      : out.verified === false
        ? `（执行了但未验证：${out.evidence || '无证据'}）`
        : ''
  return {
    ok: out.ok,
    data: out,
    summary: out.ok ? `${out.detail}${verified}` : `执行失败：${out.detail}`,
    error: out.ok ? undefined : out.detail,
  }
}
