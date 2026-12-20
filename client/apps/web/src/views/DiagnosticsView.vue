<script setup lang="ts">
/**
 * 诊断中心：链路 / 指标 / 体检 / 诊断包。
 *
 * 为什么独立成页而不是塞进日志页：
 *   · 日志是"行"，链路是"树"，两种浏览方式（轮询/展开）互斥；
 *   · TV 上多一层页签比多一个页面更难返回，独立路由更容易加返回键兜底。
 *
 * 数据全部只读：/api/trace、/api/metrics、tvDoctor、/api/diagnostics/bundle。
 * 不在这里做任何写操作（重置健康/清缓存仍在设置页，需用户确认）。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { apiBase } from '@/api'
import { listTraces, type TraceRecord } from '@/trace'
import { tvDoctor, type DoctorCheck } from '@/ai/traceTools'
import { readClientLogs, readEvents } from '@/api/logs'
import {
  fetchSourceProbeState,
  fetchSourceProbeTask,
  startSourceProbe,
  probeSourceSites,
  PROBE_STATUS_META,
  probeStatusOf,
  probeStatusDetail,
  probeResultKey,
  type SourceProbeState,
  type SourceProbeTask,
  type SourceProbeResult,
} from '@/api/sourceProbe'

const router = useRouter()
const route = useRoute()

type Tab = 'trace' | 'metrics' | 'doctor' | 'probe' | 'bundle'
const tab = ref<Tab>(route.query.tab === 'probe' ? 'probe' : 'trace')

const loading = ref(true)
const error = ref('')

interface SpanView {
  stage: string
  ok: boolean
  code?: string
  startMs: number
  durMs: number
  site?: string
}
interface TraceView {
  traceId: string
  scene: string
  goal: string
  startedAt: number
  endedAt: number
  ok: boolean
  code?: string
  spanCount?: number
  spans?: SpanView[]
  fails?: SpanView[]
  subject?: Record<string, string>
}

const traces = ref<TraceView[]>([])
const activeId = ref('')
const metricStages = ref<Array<{ stage: string; calls: number; fails: number; failRate: number; p95: number; avgMs: number }>>([])
const traceStats = ref<{ count?: number; dropped?: number; file?: string }>({})
const checks = ref<DoctorCheck[]>([])
const doctorBusy = ref(false)

// ---------------------------------------------------------------- 源探测
const probeState = ref<SourceProbeState | null>(null)
const probeTask = ref<SourceProbeTask | null>(null)
const probeBusy = ref(false)
const probeError = ref('')
const probeKeyword = ref('')
const probeOnlyBad = ref(false)
let probeTimer: number | undefined
let probePolling = false
let probePollFailures = 0
const PROBE_POLL_LIMIT = 5

const PROBE_CHECK_LABEL: Record<string, string> = {
  alive: '探活',
  tab: 'Tab',
  list: '列表',
  episode: '剧集',
  play: '播放',
}
function probeCheckLabel(id: string): string {
  return PROBE_CHECK_LABEL[id] || id
}
function probeMark(ok: boolean): string {
  return ok ? '✓' : '✗'
}

const probeVisible = computed(() => {
  const kw = probeKeyword.value.trim().toLowerCase()
  return (probeState.value?.results || [])
    .filter((r) => (!probeOnlyBad.value || !r.ok))
    .filter((r) => {
      if (!kw) return true
      if (r.masked) {
        return (r.maskedKey || '').toLowerCase().includes(kw)
          || PROBE_STATUS_META.masked.full.toLowerCase().includes(kw)
      }
      return (r.site || '').toLowerCase().includes(kw) || (r.name || '').toLowerCase().includes(kw)
    })
    .slice()
    .sort((a, b) => Number(a.ok) - Number(b.ok) || probeResultKey(a).localeCompare(probeResultKey(b)))
})

const probeSummary = computed(() => {
  const st = probeState.value
  if (!st) return '未探测'
  const rs = st.results || []
  const masked = rs.filter((r) => r.masked).length
  const external = rs.filter((r) => probeStatusOf(r) === 'external').length
  const incomplete = rs.filter((r) => probeStatusOf(r) === 'incomplete').length
  const unverified = rs.filter((r) => {
    const s = probeStatusOf(r)
    return s === 'sample' || s === 'unverified'
  }).length
  const hints = [
    masked ? `隐藏 ${masked} 个` : '',
    external ? `外部链接 ${external} 个` : '',
    incomplete ? `中断 ${incomplete} 个` : '',
    unverified ? `未完整验证 ${unverified} 个` : '',
  ].filter(Boolean)
  return `${st.normal}/${st.total} 可用${hints.length ? `（${hints.join('，')}）` : ''} · ${clock(st.at)}`
})

async function loadProbeState(): Promise<void> {
  try {
    const st = await fetchSourceProbeState()
    probeState.value = st
    probeError.value = ''
    // 刷新/重启后前端任务实例没了，后端 state.running/runningTask 仍在：接回同一任务。
    const rt = st.runningTask
    const running = rt?.id || st.running || ''
    if (running && (!probeTask.value || probeTask.value.done || probeTask.value.taskId !== running)) {
      probeTask.value = {
        ok: true, taskId: running, done: false,
        depth: rt?.depth,
        total: rt?.total ?? st.total ?? 0,
        finished: rt?.finished || 0,
        normal: 0, abnormal: 0, startedAt: rt?.startedAt || Date.now(), endedAt: 0, results: [],
      }
      probeBusy.value = true
      startProbePoll()
      void pollProbeTask()
    }
  } catch (e) {
    probeError.value = e instanceof Error ? e.message : String(e)
  }
}

function stopProbePoll(): void {
  if (probeTimer !== undefined) {
    window.clearInterval(probeTimer)
    probeTimer = undefined
  }
}

function probeStatusMeta(r: SourceProbeResult) {
  return PROBE_STATUS_META[probeStatusOf(r)]
}
function probeStatusTextClass(r: SourceProbeResult): string {
  const s = probeStatusOf(r)
  if (s === 'normal') return 'text-ok'
  if (s === 'sample' || s === 'unverified' || s === 'aliveOnly'
    || s === 'displayOnly' || s === 'incomplete' || s === 'external') return 'text-warn'
  if (s === 'masked' || s === 'untested') return 'text-ink-3'
  return 'text-hot'
}
function probeDepthText(d?: string): string {
  return d === 'full' ? '完整' : d === 'alive' ? '仅探活' : d === 'display' ? '仅展示' : '抽检'
}

function startProbePoll(): void {
  stopProbePoll()
  probeTimer = window.setInterval(() => void pollProbeTask(), 1000)
}

/** 404 / 超时不是抖动，立刻停表，别把「探测中」挂成永久态。 */
function isPollFatal(e: unknown): boolean {
  const msg = e instanceof Error ? e.message : String(e)
  return /404|不存在或已过期/.test(msg) || /timeout|超时/i.test(msg)
}

async function pollProbeTask(): Promise<void> {
  if (probePolling) return
  const id = probeTask.value?.taskId || ''
  if (!id) {
    stopProbePoll()
    probeBusy.value = false
    probeError.value = '探测任务没有 id，已停止轮询'
    return
  }
  probePolling = true
  try {
    const t = await fetchSourceProbeTask(id)
    if (!t || !t.taskId) throw new Error('任务接口没有返回有效任务')
    probeTask.value = t
    probePollFailures = 0
    if (t.done) {
      stopProbePoll()
      probeBusy.value = false
    }
    await loadProbeState()
  } catch (e) {
    probePollFailures++
    probeError.value = e instanceof Error ? e.message : String(e)
    if (isPollFatal(e) || probePollFailures >= PROBE_POLL_LIMIT) {
      stopProbePoll()
      probeBusy.value = false
      probeError.value += '（探测任务已停止）'
    }
  } finally {
    probePolling = false
  }
}

async function startProbeAll(depth: 'full' | 'alive' | 'sample'): Promise<void> {
  if (probeBusy.value) return
  probeError.value = ''
  probeBusy.value = true
  try {
    const r = await startSourceProbe(undefined, { depth })
    if (!r || !r.taskId) throw new Error('后端没有返回任务 id')
    probeTask.value = {
      ok: true, taskId: r.taskId, done: false, total: r.total, finished: 0,
      normal: 0, abnormal: 0, startedAt: Date.now(), endedAt: 0, results: [],
      depth: r.depth || depth,
    }
    probePollFailures = 0
    startProbePoll()
  } catch (e) {
    probeBusy.value = false
    probeError.value = e instanceof Error ? e.message : String(e)
  }
}

async function probeOneSite(site: string): Promise<void> {
  probeError.value = ''
  try {
    await probeSourceSites([site], { depth: 'full' })
    await loadProbeState()
  } catch (e) {
    probeError.value = e instanceof Error ? e.message : String(e)
  }
}

const active = computed(() => traces.value.find((t) => t.traceId === activeId.value) || null)

/** 瀑布图时间轴：以这条链路的最大结束时间为宽度基准。 */
const timelineMax = computed(() => {
  const t = active.value
  if (!t || !t.spans?.length) return 1
  return Math.max(1, ...t.spans.map((s) => s.startMs + s.durMs))
})

function clock(at: number): string {
  if (!at) return '—'
  try {
    return new Date(at).toLocaleTimeString('zh-CN', { hour12: false })
  } catch {
    return '—'
  }
}

function durText(ms: number): string {
  if (ms >= 60_000) return `${(ms / 60_000).toFixed(1)}m`
  if (ms >= 1000) return `${(ms / 1000).toFixed(1)}s`
  return `${Math.round(ms)}ms`
}

function stageLabel(s: string): string {
  const m: Record<string, string> = {
    'ui.action': '界面动作',
    http: 'HTTP',
    detail: '详情',
    'play.resolve': '取播放地址',
    'play.attempt': '线路尝试',
    parse: '解析',
    'line.probe': '线路预检',
    'stream.frag': '分片',
    'player.start': '起播',
    'player.error': '播放器错误',
    'search.group': '聚合搜索',
    'danmaku.search': '弹幕搜索',
    'poster.fetch': '海报',
    'transcode.job': '转码',
  }
  return m[s] || s
}

function localToView(t: TraceRecord): TraceView {
  return {
    traceId: t.traceId,
    scene: t.scene,
    goal: t.goal,
    startedAt: t.startedAt,
    endedAt: t.endedAt,
    ok: t.ok,
    code: t.code,
    spanCount: t.spans.length,
    spans: t.spans.map((s) => ({
      stage: s.stage,
      ok: s.ok,
      code: s.code,
      startMs: s.startMs,
      durMs: s.durMs,
      site: s.site,
    })),
    fails: t.spans
      .filter((s) => !s.ok)
      .slice(0, 8)
      .map((s) => ({
        stage: s.stage,
        ok: s.ok,
        code: s.code,
        startMs: s.startMs,
        durMs: s.durMs,
      })),
    subject: t.subject as Record<string, string> | undefined,
  }
}

async function loadTraces(): Promise<void> {
  loading.value = true
  error.value = ''
  const local = listTraces(30).map(localToView)
  try {
    const r = await fetch(`${apiBase()}/api/trace?limit=50`)
    if (!r.ok) throw new Error(`HTTP ${r.status}`)
    const j = (await r.json()) as {
      ok: boolean
      items?: TraceView[]
      stats?: { count?: number; dropped?: number; file?: string }
    }
    traceStats.value = j.stats || {}
    // 本地优先（有 subject/完整 span），服务端同 id 的跳过
    const seen = new Set(local.map((t) => t.traceId))
    const merged = [...local]
    for (const t of j.items || []) {
      if (!t?.traceId || seen.has(t.traceId)) continue
      seen.add(t.traceId)
      merged.push(t)
    }
    merged.sort((a, b) => (b.startedAt || 0) - (a.startedAt || 0))
    traces.value = merged.slice(0, 50)
    if (!activeId.value && traces.value.length) activeId.value = traces.value[0].traceId
  } catch (e) {
    // 后端旧/不可达时仍展示本地链路，不整页报错
    traces.value = local
    error.value = e instanceof Error ? e.message : String(e)
  } finally {
    loading.value = false
  }
}

async function loadMetrics(): Promise<void> {
  try {
    const r = await fetch(`${apiBase()}/api/metrics`)
    if (!r.ok) throw new Error(`HTTP ${r.status}`)
    const j = (await r.json()) as { stages?: Record<string, any> }
    metricStages.value = Object.keys(j.stages || {})
      .map((k) => ({
        stage: k,
        calls: Number(j.stages?.[k]?.calls || 0),
        fails: Number(j.stages?.[k]?.fails || 0),
        failRate: Number(j.stages?.[k]?.failRate || 0),
        p95: Number(j.stages?.[k]?.p95 || 0),
        avgMs: Number(j.stages?.[k]?.avgMs || 0),
      }))
      .sort((a, b) => b.calls - a.calls)
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  }
}

async function runDoctor(): Promise<void> {
  doctorBusy.value = true
  try {
    const r = await tvDoctor()
    checks.value = (r.data?.checks || []) as DoctorCheck[]
  } finally {
    doctorBusy.value = false
  }
}

/** 诊断包下载：带写令牌（自部署设了 authToken 时 GET 也要带）。 */
/** 诊断包里的 URL 去掉 query（可能有 token），只留 origin+path。 */
function redactText(s: string): string {
  return String(s || '').replace(/https?:\/\/[^\s"'<>]+/g, (u) => {
    try {
      const x = new URL(u)
      return x.origin + x.pathname
    } catch {
      return u.split('?')[0]
    }
  })
}

/** 前端现场：客户端事件、网络失败、原生网关状态/崩溃记录。 */
function clientSnapshot(): Record<string, unknown> {
  const events = [...readClientLogs(), ...readEvents()]
    .sort((a, b) => a.at - b.at)
    .slice(-300)
    .map((e) => ({
      at: e.at,
      level: e.level,
      tag: e.tag,
      text: redactText(String(e.text || '')).slice(0, 800),
    }))

  return { generatedAt: Date.now(), route: location.hash, events, native: null }
}

/** 诊断包下载：先把客户端现场 POST 给后端，再取 zip（包内含 client.json）。 */
async function downloadBundle(): Promise<void> {
  try {
    const token = localStorage.getItem('tv.authToken') || ''
    const headers: Record<string, string> = {}
    if (token) headers['X-TV-Token'] = token
    try {
      await fetch(`${apiBase()}/api/diagnostics/client`, {
        method: 'POST',
        headers: { ...headers, 'Content-Type': 'application/json' },
        body: JSON.stringify(clientSnapshot()),
      })
    } catch {
      /* 旧后端没有这个端点：仍然下载服务端部分 */
    }
    const r = await fetch(`${apiBase()}/api/diagnostics/bundle`, {
      headers: token ? { 'X-TV-Token': token } : undefined,
    })
    if (!r.ok) throw new Error(`HTTP ${r.status}`)
    const blob = await r.blob()
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = 'tv-diagnostics.zip'
    a.click()
    setTimeout(() => URL.revokeObjectURL(url), 5000)
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  }
}

function refresh(): void {
  if (tab.value === 'trace') void loadTraces()
  else if (tab.value === 'metrics') void loadMetrics()
  else if (tab.value === 'doctor') void runDoctor()
  else if (tab.value === 'probe') void loadProbeState()
}

onMounted(() => {
  void loadTraces()
  void loadMetrics()
  // 直开 #/diagnostics?tab=probe：tab 在 setup 里就定了，但原来只有"点页签/点刷新"
  // 才拉 state，于是书签进去永远显示「未探测」——站点明细的「完整源探测」正是这个直链。
  if (tab.value === 'probe') void loadProbeState()
})

// 同页改查询串（书签/外部 push）时也要切页签并补拉数据，watch 不能省。
watch(
  () => route.query.tab,
  (v) => {
    if (v !== 'probe') return
    tab.value = 'probe'
    void loadProbeState()
  },
)
</script>

<template>
  <div class="mx-auto w-full max-w-[80rem] px-4 py-5">
    <div class="mb-3 flex flex-wrap items-center gap-2">
      <button class="rounded-md px-2 py-1 text-[11px] text-ink-3 hover:text-ink" @click="router.back()">
        ← 返回
      </button>
      <h1 class="text-lg font-medium">诊断中心</h1>
      <span class="text-[11px] text-ink-3">
        链路 {{ traces.length }} 条
        <template v-if="traceStats.dropped"> · 已丢弃 {{ traceStats.dropped }}</template>
      </span>
      <div class="ml-auto flex items-center gap-1.5">
        <button
          class="rounded-md bg-card px-2.5 py-1 text-[11px] text-ink-3 transition hover:bg-card-hover"
          @click="refresh"
        >
          刷新
        </button>
        <button
          class="rounded-md bg-card px-2.5 py-1 text-[11px] text-ink-3 transition hover:bg-card-hover"
          @click="router.push('/logs')"
        >
          运行日志
        </button>
      </div>
    </div>

    <div class="mb-3 flex flex-wrap items-center gap-1.5">
      <button
        v-for="t in (['trace', 'metrics', 'doctor', 'probe', 'bundle'] as const)"
        :key="t"
        class="rounded-md px-2.5 py-1 text-[11px] transition"
        :class="tab === t ? 'bg-accent text-on-accent' : 'bg-card text-ink-3 hover:bg-card-hover'"
        @click="tab = t; refresh()"
      >
        {{ t === 'trace' ? '链路' : t === 'metrics' ? '指标' : t === 'doctor' ? '体检' : t === 'probe' ? '源探测' : '诊断包' }}
      </button>
    </div>

    <p v-if="error" class="mb-3 rounded-md bg-warn/15 px-3 py-2 text-[11px] text-warn">
      {{ error }}（本端链路仍可查看）
    </p>

    <!-- 链路 -->
    <!--
      TV 上下键按"同一滚动区"隔离后，列表走到头会走跨区兜底落进右栏详情
      （设置页同款问题）；左右键才是换栏。宽屏电视 1138px ≥ lg，这里会命中。
    -->
    <div v-if="tab === 'trace'" class="grid gap-3 lg:grid-cols-[22rem_1fr]">
      <div class="max-h-[70vh] overflow-auto rounded-lg border border-line bg-card">
        <p v-if="loading" class="px-3 py-4 text-[11px] text-ink-3">读取中…</p>
        <p v-else-if="!traces.length" class="px-3 py-4 text-[11px] text-ink-3">
          还没有链路。去播放一集（或复现一次问题），这里会出现完整过程。
        </p>
        <button
          v-for="t in traces"
          :key="t.traceId"
          class="block w-full border-b border-line/60 px-3 py-2 text-left transition hover:bg-card-hover"
          :class="activeId === t.traceId ? 'bg-accent/10' : ''"
          @click="activeId = t.traceId"
        >
          <div class="flex items-center gap-2 text-[11px]">
            <span
              class="inline-block h-1.5 w-1.5 shrink-0 rounded-full"
              :class="t.ok ? 'bg-ok' : 'bg-hot'"
            />
            <span class="truncate text-ink">{{ t.scene }}/{{ t.goal || '—' }}</span>
            <span class="ml-auto shrink-0 text-ink-3">{{ clock(t.startedAt) }}</span>
          </div>
          <div class="mt-0.5 truncate text-[10px] text-ink-3">
            {{ t.traceId }} · {{ t.spanCount || (t.spans || []).length }} 段
            <template v-if="!t.ok && t.code"> · {{ t.code }}</template>
          </div>
        </button>
      </div>

      <div class="min-w-0 rounded-lg border border-line bg-card p-3">
        <p v-if="!active" class="text-[11px] text-ink-3">左侧选一条链路。</p>
        <template v-else>
          <div class="mb-2 flex flex-wrap items-center gap-2 text-[11px]">
            <span class="font-medium text-ink">{{ active.scene }}/{{ active.goal }}</span>
            <span
              class="rounded px-1.5 py-0.5"
              :class="active.ok ? 'bg-ok/15 text-ok' : 'bg-hot/15 text-hot'"
            >
              {{ active.ok ? '正常' : '失败' }}{{ active.code ? ' · ' + active.code : '' }}
            </span>
            <span class="text-ink-3">{{ active.traceId }}</span>
            <span v-if="active.subject?.ep" class="text-ink-3">第 {{ active.subject.ep }} 集</span>
            <span v-if="active.subject?.line" class="text-ink-3">线路 {{ active.subject.line }}</span>
          </div>

          <!-- 失败优先：先给结论，再看瀑布 -->
          <div v-if="active.fails?.length" class="mb-3 rounded-md bg-hot/8 px-2.5 py-2">
            <p class="text-[11px] text-hot">断在：</p>
            <p v-for="(f, i) in active.fails" :key="i" class="mt-0.5 text-[11px] text-ink-2">
              {{ stageLabel(f.stage) }}（{{ f.stage }}）{{ f.code ? ' · ' + f.code : '' }}
              · {{ durText(f.durMs) }}
            </p>
          </div>

          <div class="space-y-1">
            <div v-for="(s, i) in active.spans || []" :key="i">
              <div class="flex items-center gap-2 text-[11px]">
                <span class="w-24 shrink-0 truncate" :class="s.ok ? 'text-ink-2' : 'text-hot'">
                  {{ stageLabel(s.stage) }}
                </span>
                <span class="w-14 shrink-0 text-right text-ink-3">{{ durText(s.durMs) }}</span>
                <div class="relative h-2 min-w-0 flex-1 overflow-hidden rounded bg-white/5">
                  <div
                    class="absolute top-0 h-full rounded"
                    :class="s.ok ? 'bg-accent/60' : 'bg-hot/70'"
                    :style="{
                      left: Math.min(100, (s.startMs / timelineMax) * 100) + '%',
                      width: Math.max(1.5, (s.durMs / timelineMax) * 100) + '%',
                    }"
                  />
                </div>
              </div>
              <p v-if="s.code" class="ml-24 pl-2 text-[10px] text-ink-3">{{ s.code }}</p>
            </div>
          </div>
        </template>
      </div>
    </div>

    <!-- 指标 -->
    <div v-else-if="tab === 'metrics'" class="overflow-auto rounded-lg border border-line bg-card">
      <table class="w-full text-left text-[11px]">
        <thead class="text-ink-3">
          <tr class="border-b border-line">
            <th class="px-3 py-2 font-normal">阶段</th>
            <th class="px-3 py-2 text-right font-normal">调用</th>
            <th class="px-3 py-2 text-right font-normal">失败</th>
            <th class="px-3 py-2 text-right font-normal">失败率</th>
            <th class="px-3 py-2 text-right font-normal">p95</th>
            <th class="px-3 py-2 text-right font-normal">均值</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="s in metricStages" :key="s.stage" class="border-b border-line/50">
            <td class="px-3 py-1.5 text-ink-2">{{ s.stage }}</td>
            <td class="px-3 py-1.5 text-right text-ink-3">{{ s.calls }}</td>
            <td class="px-3 py-1.5 text-right" :class="s.fails ? 'text-hot' : 'text-ink-3'">
              {{ s.fails }}
            </td>
            <td class="px-3 py-1.5 text-right" :class="s.failRate > 0.1 ? 'text-warn' : 'text-ink-3'">
              {{ (s.failRate * 100).toFixed(1) }}%
            </td>
            <td class="px-3 py-1.5 text-right text-ink-3">{{ durText(s.p95) }}</td>
            <td class="px-3 py-1.5 text-right text-ink-3">{{ durText(s.avgMs) }}</td>
          </tr>
          <tr v-if="!metricStages.length">
            <td colspan="6" class="px-3 py-4 text-ink-3">还没有指标（重启后清零，后端每次请求都会累计）。</td>
          </tr>
        </tbody>
      </table>
    </div>

    <!-- 体检 -->
    <div v-else-if="tab === 'doctor'" class="space-y-1.5">
      <div class="mb-2 flex items-center gap-2">
        <button
          class="rounded-md bg-accent px-3 py-1 text-[11px] text-on-accent disabled:opacity-50"
          :disabled="doctorBusy"
          @click="runDoctor"
        >
          {{ doctorBusy ? '检查中…' : '重新体检' }}
        </button>
        <span class="text-[11px] text-ink-3">
          {{ checks.length ? `${checks.filter((c) => !c.ok).length} 项异常 / 共 ${checks.length} 项` : '未运行' }}
        </span>
      </div>
      <div
        v-for="c in checks"
        :key="c.id"
        class="flex flex-wrap items-center gap-2 rounded-md border border-line bg-card px-3 py-2 text-[11px]"
      >
        <span class="inline-block h-1.5 w-1.5 rounded-full" :class="c.ok ? 'bg-ok' : 'bg-hot'" />
        <span class="w-28 shrink-0 text-ink">{{ c.title }}</span>
        <span class="min-w-0 flex-1 truncate text-ink-3">{{ c.detail }}</span>
        <span :class="c.ok ? 'text-ok' : 'text-hot'">{{ c.ok ? '通过' : '异常' }}</span>
      </div>
    </div>

    <!-- 源探测 -->
    <div v-else-if="tab === 'probe'" class="space-y-2">
      <div class="flex flex-wrap items-center gap-2 text-[11px]">
        <button
          class="rounded-md bg-accent px-3 py-1 text-on-accent disabled:opacity-50"
          :disabled="probeBusy"
          title="逐集验播放，每站最多 50 集"
          @click="startProbeAll('full')"
        >
          完整探测全部
        </button>
        <button
          class="rounded-md bg-card px-3 py-1 text-ink-3 hover:bg-card-hover disabled:opacity-50"
          :disabled="probeBusy"
          @click="startProbeAll('sample')"
        >
          抽检全部（推荐）
        </button>
        <button
          class="rounded-md bg-card px-3 py-1 text-ink-3 hover:bg-card-hover disabled:opacity-50"
          :disabled="probeBusy"
          @click="startProbeAll('alive')"
        >
          仅探活全部
        </button>
        <button
          class="rounded-md bg-card px-2.5 py-1 text-ink-3 hover:bg-card-hover"
          @click="loadProbeState()"
        >
          刷新
        </button>
        <span class="text-ink-3">{{ probeSummary }}</span>
        <input
          v-model="probeKeyword"
          class="rounded-md border border-line bg-card px-2 py-1 text-[11px] text-ink"
          placeholder="按站点筛选"
        />
        <label class="flex items-center gap-1 text-ink-3">
          <input v-model="probeOnlyBad" type="checkbox" /> 只看异常
        </label>
      </div>
      <p v-if="probeError" class="rounded-md bg-warn/15 px-3 py-2 text-[11px] text-warn">{{ probeError }}</p>
      <p v-if="probeBusy" class="text-[11px] text-ink-3">
        探测中（{{ probeDepthText(probeTask?.depth) }}）{{ probeTask?.finished || 0 }}/{{ probeTask?.total || 0 }} …
      </p>
      <div
        v-if="!probeVisible.length"
        class="rounded-lg border border-line bg-card px-3 py-4 text-[11px] text-ink-3"
      >
        还没有源探测结果。点「完整探测全部」或对某个源做一次探测。
      </div>
      <div
        v-for="(r, i) in probeVisible"
        :key="probeResultKey(r, i)"
        class="rounded-lg border border-line bg-card px-3 py-2 text-[11px]"
      >
        <div class="flex flex-wrap items-center gap-2">
          <span class="inline-block h-1.5 w-1.5 rounded-full" :class="probeStatusMeta(r).dot" />
          <span class="font-medium text-ink">{{ r.masked ? '隐私源结果已隐藏' : r.name || r.site }}</span>
          <span v-if="r.privacy && !r.masked" class="rounded bg-hot/10 px-1 text-hot">隐私</span>
          <span v-if="!r.masked" class="text-ink-3">{{ r.site }}</span>
          <span :class="probeStatusTextClass(r)" :title="probeStatusDetail(r)">
            {{ probeStatusMeta(r).label }}
          </span>
          <span class="ml-auto text-ink-3">{{ durText(r.ms) }}</span>
          <button
            v-if="!r.masked"
            class="rounded bg-card px-1.5 py-0.5 text-ink-3 hover:bg-card-hover"
            @click="probeOneSite(r.site)"
          >
            重探
          </button>
        </div>
        <div class="mt-1 flex flex-wrap items-center gap-2">
          <span
            v-for="c in r.checks"
            :key="c.id"
            :class="c.ok ? 'text-ok' : 'text-hot'"
            :title="c.detail"
          >
            {{ probeCheckLabel(c.id) }} {{ probeMark(c.ok) }}
          </span>
          <span v-if="r.problems?.length" class="text-hot">{{ r.problems.join('；') }}</span>
        </div>
        <div v-if="r.note && !(r.problems || []).includes(r.note)" class="mt-1 text-ink-3">{{ r.note }}</div>
        <div v-if="!r.ok && !r.masked" class="mt-1 text-ink-3">
          <span v-for="c in (r.checks || []).filter((c) => !c.ok && c.detail)" :key="'d' + c.id">
            {{ probeCheckLabel(c.id) }}：{{ c.detail }}&nbsp;
          </span>
        </div>
      </div>
    </div>

    <!-- 诊断包 -->
    <div v-else class="rounded-lg border border-line bg-card p-4">
      <p class="text-[12px] text-ink-2">
        导出一个 zip：后端日志、最近链路、阶段指标、健康/站点快照。
      </p>
      <p class="mt-1 text-[11px] text-ink-3">
        链路只保留 stage/耗时/失败码/源 key，URL 只留 host，片名只留 hash；token 与完整媒体地址不会进包。
      </p>
      <button
        class="mt-3 rounded-md bg-accent px-3 py-1.5 text-[12px] text-on-accent"
        @click="downloadBundle"
      >
        下载诊断包
      </button>
    </div>
  </div>
</template>
