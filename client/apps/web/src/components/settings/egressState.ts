import { computed, ref } from 'vue'
import {
  auditEgress,
  scanEgress,
  type EgressObserved,
  type EgressPool,
  type EgressScanResult,
  type EgressTarget,
} from '@/api'
import { copyText } from './common'

/**
 * 出站体检域共享状态（二期拆分）：配置派生目标探活 + 逐站深度扫描 + 运行时失败画像。
 * 维护区（MaintSection.vue）与源导入（sourceState）共用 —— 取代原先
 * 17 个 props + defineModel 的串线，MaintSection 直接 import 本模块。
 */

// ======================================================================
// ---------------------------------------------------------------- 出站体检
//
// 飞牛论坛 2026-12-03 反馈：源"返回空 / 直播黑屏"的一个常见根因是部署机
// （fnOS）防火墙拦了**出站**端口——用户放行几个端口后同一批源立刻可用。
// 应用侧能做的两件事：
//   ① 主动探活：从当前配置提取站点 api / 直播源 URL 的 host:port，
//      由后端做 TCP 探活，超时=疑似被拦；
//   ② 被动画像：展示运行时真实失败的 host:port（后端 EgressStats 聚合）。
// 两条信息都给出"该放行哪些端口"的可行动结论，而不是让用户对着
// 「返回空数据」猜。
const egressBusy = ref(false)
const egressMsg = ref('')
const egressTargets = ref<EgressTarget[]>([])
const egressObserved = ref<EgressObserved[]>([])
const egressPools = ref<EgressPool[]>([])
const egressLoaded = ref(false)
/* 逐站深度扫描（home/detail + /proc 观测）：慢、手动触发，只承诺端口并集 */
const scanBusy = ref(false)
const scanDeep = ref(false)
const scanResult = ref<EgressScanResult | null>(null)
/** 只列不可达的：可达目标对用户没有信息量，列出来反而淹掉要放行的端口。 */
const egressBad = computed(() =>
  egressTargets.value.filter((t) => t.kind && t.kind !== 'ok'),
)
/**
 * 按端口统计 timeout vs 可达。
 *
 * ★ 不能把所有 timeout 都当成"防火墙拦了"：一个死域名也会 timeout，
 *   而 80/443 是标准端口，很少被整体拦。判据是**同端口有没有可达目标**：
 *   只有"这个端口所有目标都超时"才值得提示去放行；同端口有可达的，
 *   说明端口通、是那几个域名/源站失效。
 */
const egressPortStats = computed(() => {
  const m = new Map<number, { ok: number; bad: number }>()
  for (const t of egressTargets.value) {
    if (!t.kind) continue
    const s = m.get(t.port) || { ok: 0, bad: 0 }
    if (t.kind === 'ok') s.ok++
    else if (t.kind === 'timeout') s.bad++
    m.set(t.port, s)
  }
  return m
})
/** 需要放行的候选端口：有超时且同端口没有任何可达目标。 */
const egressBlockedPorts = computed(() =>
  [...egressPortStats.value.entries()]
    .filter(([, s]) => s.bad > 0 && s.ok === 0)
    .map(([p]) => p)
    .sort((a, b) => a - b),
)
/** 同端口有可达目标的超时数：多半是死域名，不是防火墙。 */
const egressDeadCount = computed(() => {
  let n = 0
  for (const t of egressBad.value) {
    if (t.kind !== 'timeout') continue
    const s = egressPortStats.value.get(t.port)
    if (s && s.ok > 0) n++
  }
  return n
})
const egressHint = computed(() => {
  if (egressBlockedPorts.value.length) {
    return `端口 ${egressBlockedPorts.value.join('、')} 连接超时且同端口没有可达目标：` +
      `若部署机（如飞牛）限制了出站，请在「防火墙 → 出站规则」放行这些 TCP 端口后重试`
  }
  if (egressDeadCount.value) {
    return `有 ${egressDeadCount.value} 个目标超时，但同端口还有可达目标：多为域名/源站失效，不是防火墙`
  }
  return ''
})
/** 导入完成后的提示（在导入结果下面单独一行，不改写成功文案）。 */
const cfgEgressHint = ref('')
const EGRESS_KIND_LABEL: Record<string, string> = {
  ok: '可达',
  timeout: '超时（疑似被拦）',
  refused: '拒绝连接（源站未监听）',
  dns: '域名解析失败',
  unreachable: '无路由',
  tls: 'TLS 失败',
  socket: '连接失败',
  other: '未知',
}
function egressKindLabel(k?: string, port?: number): string {
  if (k === 'timeout' && port) {
    const s = egressPortStats.value.get(port)
    if (s && s.ok > 0) return '超时（同端口可达，疑似源站失效）'
  }
  return EGRESS_KIND_LABEL[k || 'other'] || k || '未知'
}
/** 展示上限：TV 上列表太长没法看，完整结果去后端日志/复制。 */
async function runEgressAudit(opts: { silent?: boolean } = {}) {
  if (egressBusy.value) return
  egressBusy.value = true
  if (!opts.silent) egressMsg.value = '正在检测…'
  try {
    const r = await auditEgress()
    egressTargets.value = r.targets || []
    egressPools.value = r.pools || []
    const blocked = egressBlockedPorts.value
    egressMsg.value = blocked.length
      ? `检测 ${r.total ?? 0} 个目标：${blocked.length} 个端口疑似被出站拦截，其余 ${r.okCount ?? 0} 个可达`
      : egressDeadCount.value
        ? `检测 ${r.total ?? 0} 个目标：${egressDeadCount.value} 个超时（同端口可达，疑似源站失效），其余 ${r.okCount ?? 0} 个可达`
        : `检测 ${r.total ?? 0} 个目标：全部可达`
    cfgEgressHint.value = blocked.length ? egressHint.value : ''
  } catch (e: any) {
    if (!opts.silent) egressMsg.value = `检测失败：${e?.message || e}`
  } finally {
    egressBusy.value = false
  }
}
/* 逐站深度扫描结果里的端口并集（去重排序） */
const scanPorts = computed(() => {
  const set = new Set<number>()
  for (const e of scanResult.value?.observed || []) {
    if (e.port) set.add(e.port)
  }
  return [...set].sort((a, b) => a - b)
})
const scanMsg = ref('')
/**
 * 深度扫描：逐站触发 home（可选 detail），同时由后端观测本进程真实出站连接。
 *
 * 与"开始检测"的分工：检测是配置派生目标的秒级探活；扫描是实际跑站点，
 * 慢、且缓存命中时会抓不到连接，所以只承诺"本次观察到的端口并集"。
 */
async function runEgressScan() {
  if (scanBusy.value) return
  scanBusy.value = true
  scanMsg.value = '正在逐站扫描…（慢源可能耗时数分钟）'
  try {
    const r = await scanEgress({
      actions: scanDeep.value ? ['home', 'detail'] : ['home'],
      timeoutMs: 8_000,
    })
    scanResult.value = r
    scanMsg.value = r.ok === false
      ? r.msg || '扫描失败'
      : `扫描 ${r.total ?? 0} 站：${r.okCount ?? 0} 站有数据；观察到 ${scanPorts.value.length} 个端口`
  } catch (e: any) {
    scanMsg.value = `扫描失败：${e?.message || e}`
  } finally {
    scanBusy.value = false
  }
}
/** 把"要放行的端口"拼成一行，方便贴到防火墙。 */
async function copyEgressPorts() {
  const set = new Set<number>()
  for (const p of egressBlockedPorts.value) set.add(p)
  for (const p of scanPorts.value) set.add(p)
  const text = [...set].sort((a, b) => a - b).join(',')
  if (!text) {
    egressMsg.value = '当前没有需要放行的端口'
    return
  }
  const ok = await copyText(text)
  egressMsg.value = ok ? `已复制端口：${text}` : '复制失败，请手动选择'
}

export {
  egressBusy,
  egressMsg,
  egressTargets,
  egressObserved,
  egressPools,
  egressLoaded,
  scanBusy,
  scanDeep,
  scanResult,
  egressBad,
  egressPortStats,
  egressBlockedPorts,
  egressDeadCount,
  egressHint,
  cfgEgressHint,
  EGRESS_KIND_LABEL,
  egressKindLabel,
  runEgressAudit,
  scanPorts,
  scanMsg,
  runEgressScan,
  copyEgressPorts,
}
