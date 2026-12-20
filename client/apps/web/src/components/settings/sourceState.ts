import { computed, reactive, ref, watch } from 'vue'
import {
  checkSourceUpdate,
  clearSearchCache,
  deleteConfigHistory,
  discardConfigBackup,
  exportConfig,
  fetchConfigPacks,
  fetchPendingSites,
  fetchPolicy,
  fetchSearchCacheStats,
  fetchEgressReport,
  getHealth,
  getConfigBackup,
  getConfigHistory,
  getCachedDepot,
  getImportJobState,
  getLastConfigImport,
  importConfig,
  probeConfigDepot,
  refreshSource,
  removeConfigPack,
  removeConfigSite,
  restoreConfigBackup,
  savePolicy,
  type ConfigBackupInfo,
  type ConfigHistoryEntry,
  type ConfigImportDiff,
  type ConfigImportResult,
  type ConfigPackInfo,
  type ConfigSkippedSite,
  type DepotEntry,
  type ImportConflict,
  type ImportMode,
  type PendingSite,
  type SearchCacheStats,
  type SourceUpdateResult,
} from '@/api'
import { cancelSourceProbe, fetchSourceProbeState, fetchSourceProbeTask, startSourceProbe, PROBE_STATUS_META, probeStatusOf, probeStatusDetail, probeResultKey, type ProbeDepth, type SourceProbeResult, type SourceProbeTask } from '@/api/sourceProbe'
import { setSitePrivacy } from '@/api/privacy'
import { fetchHealthState, probeSites, resetHealth, setSitesDisabled } from '@/api/health'
import type { Site } from '@/api/types'
import { bootMask } from '@/utils/bootMask'
import { useAppStore } from '@/stores/app'
import { getPrefs } from '@/stores/prefs'
import { confirmDialog } from '@/composables/useConfirm'
import { backupMsg, copyText } from './common'
import { cfgEgressHint, egressHint, egressLoaded, egressObserved, egressPools, egressTargets, runEgressAudit, scanResult } from './egressState'
import { sourceAutoCheck } from './policyState'

/**
 * 搜索与源域共享状态（二期拆分）：站点明细与源健康、源探测、隐私源、换源导入、
 * 多仓、源包、搜索行为（线程/噪音/结果缓存）、运行时地址。由 SourceSection.vue
 * 渲染；conn 分区的摘要（站点计数）与父级的 Escape 监听也从这里取。
 *
 * ★ store 延迟注入：模块 import 早于 pinia 安装，store 由 initSourceState() 在
 *   SourceSection 挂载时注入；首屏装载（多仓缓存/备份/包列表/上次导入/高级/噪音）
 *   也在那时跑一次 —— 与原父级 setup 顶部执行等价。
 */
let _store: ReturnType<typeof useAppStore> | undefined
/**
 * 惰性取 store：连接区（ConnSection）会先于本区渲染并读到站点计数摘要，
 * 不能等 SourceSection 挂载才注入 —— 首次访问时 pinia 必已装好
 * （所有调用都发生在组件渲染/事件期）。
 */
function storeOf(): ReturnType<typeof useAppStore> {
  if (!_store) _store = useAppStore()
  return _store
}
/**
 * SourceSection 挂载时调用（预热 store + 首屏数据装载）；以下代码整体搬自父级，不改行为。
 *
 * ★ 唯一新增的行为是「接回上次没跑完的源探测」。任务状态是模块级单例：离开设置页
 *   只会 stopSourceProbePoll() 清 interval（见 SettingsView 的 onBeforeUnmount），
 *   任务本身与「探测中」都留着 —— 不接回来，重进设置页就永久显示「源探测中 N/M」、
 *   弹层按钮永久 disabled、卸载期间跑完的结果也永不落库，只能整页刷新（2026-12-17 实测）。
 */
export function initSourceState() {
  storeOf()
  resumeSourceProbePoll()
  // 刷新/重启后模块级任务丢了，只有 /api/source-probe/state 的 running/runningTask 知道后端还在跑。
  void loadSourceProbeState()
  void loadDepotCache()
  void loadCfgBackup()
  void loadPackList()
  void loadLastImport()
  void loadAdvanced()
  void loadNoise()
}

// ======================================================================
// ---------------------------------------------------------------- 维护
/**
 * 搜索结果缓存的统计。
 *
 * 为什么要在设置页显示：用户看不到缓存就永远搞不懂"为什么第二次搜同一个词
 * 是毫秒级"、"为什么刚修好的源还是没结果"。把条数和 TTL 摆出来，
 * 这两类困惑都能自己回答。
 */
const searchCacheStats = ref<SearchCacheStats | null>(null)
async function loadSearchCacheStats() {
  try {
    searchCacheStats.value = await fetchSearchCacheStats()
  } catch {
    // 老版本后端没有这个端点：静默降级，按钮仍可用（DELETE 会 404 并报错）
    searchCacheStats.value = null
  }
}
/**
 * 缓存时长下拉项（三档）。
 *
 * 「失败」档故意不给大值：它是运行时故障的负缓存，调大等于让一次抖动
 * 锁死那批源很久（60 秒已经够挡同一轮的重复请求）。
 *
 * 结构与 TileSelect 的 Option 对齐（value/label），这样三档直接渲染成
 * 与「列数上限」「搜索线程」同款的磁贴，而不是原生 select。
 */
const cacheTtlFields = [
  {
    key: 'searchCacheHitSec' as const,
    label: '有结果缓存',
    options: [
      { value: 0, label: '不缓存' },
      { value: 600, label: '10 分钟' },
      { value: 1800, label: '30 分钟' },
      { value: 3600, label: '1 小时' },
      { value: 7200, label: '2 小时' },
    ],
  },
  {
    key: 'searchCacheMissSec' as const,
    label: '空结果缓存',
    options: [
      { value: 0, label: '不缓存' },
      { value: 60, label: '1 分钟' },
      { value: 180, label: '3 分钟' },
      { value: 600, label: '10 分钟' },
    ],
  },
  {
    key: 'searchCacheFailSec' as const,
    label: '失败缓存',
    options: [
      { value: 0, label: '不缓存' },
      { value: 30, label: '30 秒' },
      { value: 60, label: '1 分钟' },
      { value: 180, label: '3 分钟' },
    ],
  },
]
/** 当前生效的缓存秒数（优先用后端返回的真值，回落到统计里的 ttl*）。 */
function policyCacheSec(key: 'searchCacheHitSec' | 'searchCacheMissSec' | 'searchCacheFailSec'): number {
  const s = searchCacheStats.value
  if (!s) return key === 'searchCacheHitSec' ? 7200 : key === 'searchCacheMissSec' ? 180 : 60
  if (key === 'searchCacheHitSec') return s.ttlHitSec
  if (key === 'searchCacheMissSec') return s.ttlMissSec
  return s.ttlFailSec
}
function formatSec(sec: number): string {
  if (sec <= 0) return '不缓存'
  if (sec < 60) return `${sec} 秒`
  if (sec < 3600) return `${Math.round(sec / 60)} 分钟`
  return `${Math.round(sec / 3600)} 小时`
}
/**
 * 改缓存时长 → 写后端 policy.json。
 *
 * 后端 savePolicy 里会调 SearchCache.reloadTtl()，所以立刻生效。
 * 参数已从 Event 改成 TileSelect 直接给的秒数。
 */
async function onPolicyCacheChange(
  key: 'searchCacheHitSec' | 'searchCacheMissSec' | 'searchCacheFailSec',
  sec: number,
) {
  try {
    await savePolicy({ [key]: sec } as any)
    await loadSearchCacheStats()
    backupMsg.value = `缓存已更新（${formatSec(sec)}），立即生效`
  } catch (err: any) {
    backupMsg.value = `保存失败：${err?.message || err}`
  }
}
/**
 * 「站点明细与源健康」的修复动作。
 *
 * 只保留“源本身”的修复：重置健康记录。清空搜索缓存属于「结果缓存」，
 * 放在对应分组里，避免用户为了清缓存又滚回源管理区。
 */
const sourceHealthMsg = ref('')
async function resetSourceHealth() {
  if (
    !(await confirmDialog(
      '重置所有源的健康记录？\n\n会清掉"跳过/降档/降级"标记，下次搜索全部源重新参与（更慢但更全）。',
    ))
  )
    return
  try {
    await resetHealth()
    sourceHealthMsg.value = '已重置源健康，下次搜索全部源重新参与'
    await Promise.all([storeOf().refreshSites(), loadHealthDetail()])
  } catch (e: any) {
    sourceHealthMsg.value = `重置失败：${e?.message || e}`
  }
}
/** 「结果缓存」分组的清空动作（与 TTL 输入放在一起） */
const searchCacheMsg = ref('')
async function clearSearchCacheNow() {
  try {
    const r = await clearSearchCache()
    searchCacheMsg.value = `已清空搜索缓存 ${r.cleared} 条`
    await loadSearchCacheStats()
  } catch (e: any) {
    searchCacheMsg.value = `清空失败：${e?.message || e}`
  }
}
/* 源生命周期：检查上游更新 / 刷新实例缓存 */
const sourceBusy = ref(false)
const sourceUpdate = ref<SourceUpdateResult | null>(null)
const sourceMsg = ref('')
const refreshBusy = ref(false)
/** 运行时失败画像 + 最近一次体检结果（进维护区才拉）。 */
async function ensureEgress() {
  if (egressLoaded.value) return
  egressLoaded.value = true
  try {
    const r = await fetchEgressReport()
    egressObserved.value = r.observed || []
    egressPools.value = r.pools || []
    if (r.lastAudit?.targets?.length) {
      egressTargets.value = r.lastAudit.targets
    }
    if (r.lastAudit?.pools?.length) egressPools.value = r.lastAudit.pools
    if (r.lastSourceCheck) sourceUpdate.value = r.lastSourceCheck
  } catch {
    /* 旧后端没有这个端点：静默不显示 */
  }
}
/** 检查上游源配置是否有 ext/jar/站点变化（只检查，不覆盖本地）。 */
async function runSourceCheck() {
  if (sourceBusy.value || refreshBusy.value) return
  sourceBusy.value = true
  sourceMsg.value = '正在检查上游配置…'
  try {
    const r = await checkSourceUpdate()
    sourceUpdate.value = r
    if (r.msg) {
      sourceMsg.value = r.msg
    } else if (r.updateAvailable) {
      const ext = r.extChanges?.length || 0
      const jar = r.jarChanges?.length || 0
      sourceMsg.value = `发现更新：ext ${ext} 处、jar ${jar} 处、站点 +${r.added || 0}/-${r.removed || 0}`
    } else {
      sourceMsg.value = '上游配置与本地一致'
    }
  } catch (e: any) {
    sourceMsg.value = `检查失败：${e?.message || e}`
  } finally {
    sourceBusy.value = false
  }
}
/** 用检查到的源地址走一遍「读取」预览；确认后才会真正替换站点表。 */
function applySourceUpdate() {
  const u = sourceUpdate.value?.url
  if (!u) return
  cfgUrl.value = u
  onCfgUrlInput()
  void doPreviewImport()
}
/**
 * 刷新源地址：清实例缓存，下次请求重新 init。
 *
 * 只解决"池子地址轮换但实例钉住旧 base"，不重新导入、不改配置。
 */
async function runRefreshSource() {
  if (refreshBusy.value || sourceBusy.value) return
  refreshBusy.value = true
  sourceMsg.value = '正在刷新源地址…'
  try {
    const r = await refreshSource()
    sourceMsg.value = `已清空 ${r.cleared ?? 0} 个实例缓存，下次请求会重新拉取地址`
    egressLoaded.value = false
    scanResult.value = null
    cfgEgressHint.value = ''
    void runEgressAudit({ silent: true })
  } catch (e: any) {
    sourceMsg.value = `刷新失败：${e?.message || e}`
  } finally {
    refreshBusy.value = false
  }
}
/** 定时检查开关（默认关闭；只提示，不自动应用）。 */
async function setSourceAutoCheck(v: boolean) {
  if (v === sourceAutoCheck.value) return
  sourceAutoCheck.value = v
  try {
    await savePolicy({
      sourceAutoCheck: { enabled: v, intervalHours: 24 },
    })
    sourceMsg.value = v ? '已开启每天检查源更新' : '已关闭定时检查'
  } catch (e: any) {
    sourceAutoCheck.value = !v
    sourceMsg.value = `保存失败：${e?.message || e}`
  }
}
const showSites = ref(false)
const extCount = computed(() => storeOf().sites.filter((s) => s.ext).length)
/**
 * 统计"当前会被聚合跳过"的源。
 *
 * 只有两种：手动停用的、环境不支持的（待配置）。
 *
 * ★ **反复失败（degraded）不算在内**：它已经不再触发跳过了，
 *   搜索对所有源都会发请求，只是把它们排在后面。
 *   早先这里把 degraded 也算进"不可用"，配合后端把 229 个 drpy 源
 *   误判成降级，摘要显示成"229/270 不可用"——看起来像全线故障。
 */
const badCount = computed(
  () =>
    storeOf().sites.filter((s) => s.health?.disabled || s.health?.unsupported).length,
)
/** "待配置"的源数量：单独报，让用户知道是配置问题不是故障 */
const unsupportedCount = computed(
  () => storeOf().sites.filter((s) => s.health?.unsupported && !s.health?.disabled).length,
)
/**
 * 搜索时会被跳过的源数量（失效 + 连续超时）。
 *
 * ★ 判据必须与后端**同源**：后端 `/api/sites` 已经在 health 里下发
 * `skippedFailed` / `skippedTimeout`（直接来自 isFailedSkipped /
 * isTimeoutSkipped）。前端绝对不要自己按 fail 次数重新算一遍 ——
 * 两套判据一定会漂移，界面说的和后端做的就对不上了。
 *
 * 这两个是"临时跳过"（10 分钟后自动重试），与"永久不可用"（disabled /
 * unsupported）是不同概念，所以单独计数、不并入 badCount。
 */
const skippedCount = computed(
  () =>
    storeOf().sites.filter(
      (s) => !s.health?.disabled && !s.health?.unsupported
        && (s.health?.skippedFailed || s.health?.skippedTimeout),
    ).length,
)
/** 其中"已失效"（累计失败多且 30 分钟无成功）的数量 */
const failedSkipCount = computed(
  () => storeOf().sites.filter((s) => s.health?.skippedFailed && !s.health?.disabled).length,
)
/** 拉「未生效」列表（失败不打扰用户：这是诊断信息，不是主流程） */
async function refreshPendingSites() {
  try {
    pendingSites.value = await fetchPendingSites()
  } catch {
    pendingSites.value = []
  }
}
/**
 * 展开站点明细时重新拉一次：健康标记是"调用后才有"的，
 * 用启动时那份列表会显示成全部正常，看起来像功能没生效。
 */
async function toggleSites() {
  showSites.value = !showSites.value
  if (showSites.value) {
    await Promise.all([storeOf().refreshSites(), loadHealthDetail(), refreshPendingSites(), loadSourceProbeState()])
    await loadSearchCacheStats()
  } else {
    siteSel.clear()
  }
}
/**
 * 关闭站点明细弹层（点遮罩 / 返回按钮 / Escape）。
 *
 * 焦点交还两条路径：
 *      "打开者"（`enterOpener`），自动还回去；
 *   2. 传一个兜底选择器 —— **鼠标点开**时不经过 enter()，`scopeReturnEl`
 *      是空的，实测 `hasReturnEl:false`，关闭后焦点落到左导航「01 连接」。
 */
function closeSites() {
  showSites.value = false
}
/**
 * 设置区「源探测」按钮的入口：打开站点明细弹层去选源 / 全量。
 * 不另起一个弹层：选源、筛选、停用这些能力弹层里都有，两套入口只会漂移。
 */
function openSourceProbe() {
  if (!showSites.value) void toggleSites()
}
/**
 * Escape 关弹层：App.vue 的 onTvBack 就是靠派发 Escape 让组件自己关的。
 *
 * ★ 连接弹层也必须在这里处理。
 * 2026-11-03 实测：弹框内连按两次 BACK，`scopes` 仍为 1，只有「返回」按钮能关。
 * 原因不是壳没派发 Escape，而是 ConnectionDialog 自己没监听（站点明细监听了，
 * 所以它正常）。同一入口统一收口，避免两套 keydown 监听漂移。
 */
function onSitesKey(e: KeyboardEvent) {
  if (e.key !== 'Escape') return
  if (showSites.value) closeSites()
}
// ---------------------------------------------------------------- 站点弹框：筛选 / 批量
/**
 * 弹框内的筛选维度。
 *
 * 为什么这些维度而不是按字母/类型：用户打开这个弹框的目的只有两种 ——
 * 「把没用的源清理掉」和「看看某个源为什么没参与搜索」。两种都按**状态**找，
 * 不按名字找。实测 OECT 上 141 个失效源，靠滚动是找不到的。
 */
type SiteFilter =
  | 'all'
  | 'down'
  | 'parse'
  | 'skipped'
  | 'failed'
  | 'unsupported'
  | 'disabled'
  | 'ok'
  | 'pending'
const siteFilter = ref<SiteFilter>('all')
const siteKeyword = ref('')
/**
 * 「未生效」站点：配置里有、本构建加载不了（issue #9）。
 *
 * 它们不在 /api/sites 里（TV 端拿那张表导入执行层，塞进去会变成幽灵项），
 * 单独从 /api/sites/pending 取；原因由后端统一给（加密壳 / jar 未装载 / 缺类）。
 */
const pendingSites = ref<PendingSite[]>([])
const pendingFiltered = computed(() => {
  const kw = siteKeyword.value.trim().toLowerCase()
  if (!kw) return pendingSites.value
  return pendingSites.value.filter(
    (p) =>
      (p.name || '').toLowerCase().includes(kw) ||
      (p.key || '').toLowerCase().includes(kw) ||
      (p.api || '').toLowerCase().includes(kw) ||
      (p.reason || '').toLowerCase().includes(kw),
  )
})
/** 批量选择（key 集合）。用 Set 而不是数组：270 项下 includes 是 O(n²)。 */
const siteSel = reactive(new Set<string>())
const siteFilterTabs = computed(() => {
  const all = storeOf().sites
  const cnt = (f: SiteFilter) => all.filter((s) => matchFilter(s, f)).length
  return [
    { id: 'all' as const, label: '全部', n: all.length },
    // 「源失效 / 解析异常」按后端 diagnosis 分：前者用户只能换源，后者是我们能修的
    { id: 'down' as const, label: '源失效', n: cnt('down') },
    { id: 'parse' as const, label: '解析异常', n: cnt('parse') },
    { id: 'skipped' as const, label: '已跳过', n: cnt('skipped') },
    { id: 'failed' as const, label: '失效', n: cnt('failed') },
    { id: 'unsupported' as const, label: '待配置', n: cnt('unsupported') },
    { id: 'disabled' as const, label: '已停用', n: cnt('disabled') },
    { id: 'ok' as const, label: '正常', n: cnt('ok') },
    // 配置里有、但本构建加载不了（jar 未装 / 加密壳 / 缺类）
    { id: 'pending' as const, label: '未生效', n: pendingSites.value.length },
  ]
})
function matchFilter(s: Site, f: SiteFilter): boolean {
  const h = s.health
  switch (f) {
    case 'down':
      return h?.diagnosis === 'source-down'
    case 'parse':
      return h?.diagnosis === 'client-parse' || h?.diagnosis === 'need-config'
    case 'skipped':
      return !!(h && (h.skippedFailed || h.skippedTimeout))
    case 'failed':
      return !!h?.skippedFailed
    case 'unsupported':
      return !!h?.unsupported && !h?.disabled
    case 'disabled':
      return !!h?.disabled
    case 'ok':
      return !h?.disabled && !h?.unsupported && !h?.skippedFailed && !h?.skippedTimeout
    default:
      return true
  }
}
/** 当前筛选 + 关键词之后实际展示的源。 */
const visibleSites = computed(() => {
  // 「未生效」是另一张表（pendingSites），不要拿 storeOf().sites 冒充
  if (siteFilter.value === 'pending') return []
  const kw = siteKeyword.value.trim().toLowerCase()
  return storeOf().sortedSites.filter((s) => {
    if (!matchFilter(s, siteFilter.value)) return false
    if (!kw) return true
    return (
      (s.name || '').toLowerCase().includes(kw) ||
      (s.key || '').toLowerCase().includes(kw) ||
      (s.api || '').toLowerCase().includes(kw)
    )
  })
})
/** 当前可见的是否全选中（用于表头全选态）。 */
const allVisibleSelected = computed(
  () => visibleSites.value.length > 0 && visibleSites.value.every((s) => siteSel.has(s.key)),
)
const selCount = computed(() => siteSel.size)
function toggleSel(key: string) {
  if (siteSel.has(key)) siteSel.delete(key)
  else siteSel.add(key)
}
function toggleSelAll() {
  if (allVisibleSelected.value) {
    visibleSites.value.forEach((s) => siteSel.delete(s.key))
  } else {
    visibleSites.value.forEach((s) => siteSel.add(s.key))
  }
}
function clearSel() {
  siteSel.clear()
}
/**
 * 批量停用 / 恢复。
 *
 * 走**一次** `setSitesDisabled(sites[], disabled)` 而不是循环调用：
 * 后端一次事务里改完并只落盘一次；循环调用在 100+ 源时会触发 100 次
 * `/api/sites` 重拉，界面卡死。
 */
async function batchSetDisabled(disabled: boolean) {
  const keys = [...siteSel]
  if (!keys.length) return
  healthBusy.value = '__batch__'
  healthMsg.value = ''
  try {
    const r = await setSitesDisabled(keys, disabled)
    const okN = (r.updated || []).length
    const unkN = (r.unknown || []).length
    healthMsgOk.value = unkN === 0
    healthMsg.value = disabled
      ? `已停用 ${okN} 个源${unkN ? `，${unkN} 个后端不认识` : ''}`
      : `已恢复 ${okN} 个源${unkN ? `，${unkN} 个后端不认识` : ''}`
    siteSel.clear()
    await Promise.all([storeOf().refreshSites(), loadHealthDetail()])
  } catch (e: any) {
    healthMsgOk.value = false
    healthMsg.value = `批量操作失败：${e?.message || String(e)}`
  } finally {
    healthBusy.value = ''
  }
}
/**
 * 一键停用「当前筛选里全部失效源」。
 *
 * 这是这个弹框最有用的按钮：OECT 上 141 个失效源每次搜索各烧 3 秒，
 * 停用后立刻变成只跑能用的那些。比逐个点省几百次点击。
 */
async function disableAllVisible() {
  if (!visibleSites.value.length) return
  const label = siteFilterTabs.value.find((t) => t.id === siteFilter.value)?.label || '当前'
  if (
    !(await confirmDialog(
      `停用「${label}」里的全部 ${visibleSites.value.length} 个源？\n\n停用后搜索/直播/探活都会跳过它们，可在「已停用」里随时恢复。`,
    ))
  )
    return
  visibleSites.value.forEach((s) => siteSel.add(s.key))
  await batchSetDisabled(true)
}
/**
 * 探测选中源（不传 = 探测当前筛选里的全部）。
 *
 * 用途：批量停用之前先确认它们是不是真的坏了 —— 有些源只是上一轮
 * 网络抖动被误判成失效，探一次就能翻案。
 */
async function probeSelected() {
  const keys = siteSel.size ? [...siteSel] : visibleSites.value.map((s) => s.key)
  if (!keys.length) return
  probing.value = true
  healthMsg.value = ''
  try {
    const r = await probeSites(keys)
    const okN = (r.results || []).filter((x) => x.ok).length
    healthMsgOk.value = true
    healthMsg.value = `探测 ${r.probed} 个源：${okN} 个可用，${r.probed - okN} 个失败`
    await Promise.all([storeOf().refreshSites(), loadHealthDetail()])
  } catch (e: any) {
    healthMsgOk.value = false
    healthMsg.value = `探测失败：${e?.message || String(e)}`
  } finally {
    probing.value = false
  }
}
// ---------------------------------------------------------------- 源探测（手动触发）
//
// 与上面 probeSelected（秒级探活，POST /api/health/probe）不同：源探测走
// POST /api/source-probe，逐源验「探活 → tab/列表/剧集 → 抽一集播放」完整链路。
// 深度默认 sample（抽检）：每个源都覆盖，每个源只随机抽一个 tab 下的一部剧
// 的一集（2026-12-17 口径）。单站也可能几十秒，多站一律走异步任务轮询进度。
/** 探测深度：抽检（默认）/ 完整（逐集验播放）/ 仅探活 */
const sourceProbeDepth = ref<ProbeDepth>('sample')
/** 进行中的探测任务；null = 没在跑 */
const sourceProbeTask = ref<SourceProbeTask | null>(null)
let sourceProbeTimer: number | undefined
let sourceProbePolling = false
let sourceProbeStarting = false
let sourceProbePollFailures = 0
const SOURCE_PROBE_POLL_LIMIT = 5
const sourceProbing = computed(() => !!sourceProbeTask.value && !sourceProbeTask.value.done)
function depthLabel(d: ProbeDepth): string {
  return d === 'sample' ? '抽检' : d === 'full' ? '完整'
    : d === 'display' ? '仅展示' : '仅探活'
}
/** 最近一次探测盘点按稳定键建索引：弹层行内状态角标用（同 SitePickerDialog） */
const sourceProbeMap = ref<Record<string, SourceProbeResult>>({})
/** 任务进行中每拉到一个结果就并入角标表，别等 done 才整批刷新。 */
function mergeProbeResults(results: SourceProbeResult[]) {
  if (!results.length) return
  const next = { ...sourceProbeMap.value }
  results.forEach((r, i) => {
    const key = probeResultKey(r, i)
    if (key) next[key] = r
  })
  sourceProbeMap.value = next
}
async function loadSourceProbeState() {
  try {
    const st = await fetchSourceProbeState()
    const map: Record<string, SourceProbeResult> = {}
    ;(st.results || []).forEach((r, i) => {
      const key = probeResultKey(r, i)
      if (key) map[key] = r
    })
    sourceProbeMap.value = map
    // 刷新/重启后模块级任务没了，但后端 state.running/runningTask 还在：接回同一任务，
    // 否则进度停住、按钮虽然能再点却会起第二个任务。
    const rt = st.runningTask
    const running = rt?.id || st.running || ''
    if (
      running
      && (!sourceProbeTask.value || sourceProbeTask.value.done || sourceProbeTask.value.taskId !== running)
    ) {
      sourceProbeTask.value = {
        ok: true, taskId: running, done: false,
        depth: rt?.depth,
        total: rt?.total ?? st.total ?? 0,
        finished: rt?.finished || 0,
        normal: 0, abnormal: 0, startedAt: rt?.startedAt || Date.now(), endedAt: 0, results: [],
      }
      resumeSourceProbePoll()
    }
  } catch {
    /* 旧后端没有源探测端点：按无结果渲染（全部「未测」），不打扰用户 */
  }
}
function stopSourceProbePoll() {
  if (sourceProbeTimer !== undefined) {
    window.clearInterval(sourceProbeTimer)
    sourceProbeTimer = undefined
  }
}
/** 起 1s 轮询；先清旧的 —— 两个 interval 会一秒拉两次后端，任务多时是纯浪费 */
function startSourceProbePoll() {
  stopSourceProbePoll()
  sourceProbeTimer = window.setInterval(() => void pollSourceProbeTask(), 1000)
}
/**
 * 接回没跑完的探测任务（SourceSection 重新挂载时由 initSourceState 调用）。
 *
 * 为什么必须"立即拉一次"而不是只重建 interval：离开设置页的这段时间里任务
 * 可能已经跑完，只等下一拍要多等 1 秒才出结果；更重要的是**结果要落库**
 * （loadSourceProbeState + 站点表刷新都在 pollSourceProbeTask 的 done 分支里），
 * 不拉就永远不落库。重复调用安全：done 的旧任务直接忽略。
 */
function resumeSourceProbePoll() {
  const t = sourceProbeTask.value
  if (!t || t.done || !t.taskId) return
  sourceProbePollFailures = 0
  startSourceProbePoll()
  void pollSourceProbeTask()
}
/** 404 / 超时不是抖动：任务已经不在后端，继续轮询只会永久「探测中」。 */
function isProbePollFatal(e: any): boolean {
  const msg = e?.message || String(e)
  return /404|不存在或已过期/.test(msg) || /timeout|超时/i.test(msg)
}
/** 失败态：停表 + 解除「探测中」，但保留已收到的结果供定位。 */
function markSourceProbeFailed(msg: string) {
  const t = sourceProbeTask.value
  sourceProbeTask.value = {
    ok: false,
    taskId: t?.taskId || '',
    done: true,
    failed: true,
    depth: t?.depth,
    total: t?.total || 0,
    finished: t?.finished || 0,
    normal: t?.normal || 0,
    abnormal: t?.abnormal || 0,
    startedAt: t?.startedAt || Date.now(),
    endedAt: Date.now(),
    results: t?.results || [],
  }
  stopSourceProbePoll()
  healthMsgOk.value = false
  healthMsg.value = `${msg}（任务已停止）`
}
async function pollSourceProbeTask() {
  if (sourceProbePolling) return
  const id = sourceProbeTask.value?.taskId || ''
  if (!id) {
    markSourceProbeFailed('源探测任务没有 id')
    return
  }
  sourceProbePolling = true
  try {
    const t = await fetchSourceProbeTask(id)
    if (!t || !t.taskId) {
      markSourceProbeFailed('任务接口没有返回有效任务')
      return
    }
    sourceProbeTask.value = t
    sourceProbePollFailures = 0
    mergeProbeResults(t.results || [])
    if (t.done) {
      stopSourceProbePoll()
      const n = t.normal || 0
      const unverified = (t.results || []).filter((r) => {
        const s = probeStatusOf(r)
        return s === 'sample' || s === 'unverified'
      }).length
      const incomplete = (t.results || []).filter((r) => probeStatusOf(r) === 'incomplete').length
      const external = (t.results || []).filter((r) => probeStatusOf(r) === 'external').length
      // backend 的 abnormal = total - normal，已包含中断/外部链接；这里减掉，避免同一源报两次。
      const hardFail = Math.max(0, (t.abnormal || 0) - incomplete - external)
      healthMsgOk.value = !t.abnormal
      // 文案跟任务自己的深度走：运行中切 UI 深度不能改写已经启动任务的结论。
      healthMsg.value = `源探测完成（${depthLabel(t.depth || sourceProbeDepth.value)}）：${n}/${t.total} 可用${unverified ? `（${unverified} 个未完整验证）` : ''}${external ? `，${external} 个外部链接` : ''}${incomplete ? `，${incomplete} 个中断` : ''}${hardFail ? `，${hardFail} 个异常` : ''}`
      await Promise.all([loadSourceProbeState(), storeOf().refreshSites()])
    }
  } catch (e: any) {
    sourceProbePollFailures++
    const msg = `源探测轮询失败 ${sourceProbePollFailures}/${SOURCE_PROBE_POLL_LIMIT}`
    if (isProbePollFatal(e) || sourceProbePollFailures >= SOURCE_PROBE_POLL_LIMIT) {
      markSourceProbeFailed(msg)
    }
  } finally {
    sourceProbePolling = false
  }
}
/**
 * 手动触发源探测。keys = 勾选的源；没勾时看筛选：筛选是「全部」就不传站点
 * （后端 all 语义，连锁定的隐私源也覆盖）；其它筛选 = 探测当前筛选里的源。
 * 一律异步任务：抽检单站也要几秒，同步请求在站点多时必超时。
 */
/** 用户主动取消：先请求后端停任务，再停本地轮询并保留已有结果。 */
async function cancelSourceProbeTask() {
  const t = sourceProbeTask.value
  const id = t?.taskId || ''
  if (!id || t?.done) return
  try {
    await cancelSourceProbe(id)
  } catch (e: any) {
    markSourceProbeFailed(`取消探测失败：${e?.message || String(e)}`)
    return
  }
  markSourceProbeFailed('源探测已取消')
}

async function startSourceProbeTask(keys?: string[]) {
  if (sourceProbing.value || sourceProbeStarting) return
  const useAll = (!keys || !keys.length) && siteFilter.value === 'all'
  const targets = keys && keys.length ? [...keys] : useAll ? undefined : visibleSites.value.map((s) => s.key)
  if (!useAll && (!targets || !targets.length)) {
    healthMsgOk.value = false
    healthMsg.value = '当前筛选没有源，未启动探测（没有自动切换到全部）'
    sourceProbeTask.value = null
    return
  }
  healthMsg.value = ''
  sourceProbePollFailures = 0
  sourceProbeStarting = true
  try {
    const r = await startSourceProbe(targets, { depth: sourceProbeDepth.value })
    if (!r || !r.taskId) throw new Error('后端没有返回任务 id')
    sourceProbeTask.value = {
      ok: true, taskId: r.taskId, done: false, total: r.total, finished: 0,
      normal: 0, abnormal: 0, startedAt: Date.now(), endedAt: 0, results: [],
      depth: r.depth || sourceProbeDepth.value,
    }
    startSourceProbePoll()
  } catch (e: any) {
    markSourceProbeFailed(`源探测启动失败：${e?.message || String(e)}`)
  } finally {
    sourceProbeStarting = false
  }
}
/** 行内状态角标（第二行行首）：浅层通过 / 失败 / 隐藏 / 未测都各自可辨 */
function probeBadge(s: Site) {
  return PROBE_STATUS_META[probeStatusOf(sourceProbeMap.value[s.key])]
}
function probeBadgeTip(s: Site): string {
  return '源探测：' + probeStatusDetail(sourceProbeMap.value[s.key])
}
// ---------------------------------------------------------------- 源健康（探活 / 停用）
//
// 判定只有后端 `isSiteSkipped()` 一处（搜索 / 直播 / 探活共用），前端不做二次判定：
// 在这里再算一次"失败几次算坏"就会变成两套规则，改一处另一处静默失效。
/** 正在切换停用状态的站点 key */
const healthBusy = ref('')
/** 正在从配置里移除的站点 key（与停用分开，避免按钮互相串状态） */
const removeSiteBusy = ref('')
const healthMsg = ref('')
/** 消息语义：true=成功（绿），false=失败/需注意（黄） */
const healthMsgOk = ref(true)
const probing = ref(false)
/**
 * `/api/health/state` 的逐站明细。
 *
 * `/api/sites` 的 health 块只给 ok/fail/degraded/disabled/lastError；
 * streak（连续失败几次）与最近成功/失败时间只有 state 端点有。
 * 用它补 tooltip 里的细节，列表本身仍以 /api/sites 为准——
 * 站点表才是"有哪些源"的真源，state 只记"调过的源"。
 */
const healthDetailMap = ref<Record<string, { streak: number; lastOkAt: number; lastFailAt: number }>>({})
/** 时间戳转"几分钟前"，0 显示成"—" */
function ago(at: number): string {
  if (!at) return '—'
  const d = Math.max(0, Date.now() - at)
  const m = Math.floor(d / 60000)
  if (m < 1) return '刚刚'
  if (m < 60) return `${m} 分钟前`
  const h = Math.floor(m / 60)
  if (h < 24) return `${h} 小时前`
  return `${Math.floor(h / 24)} 天前`
}
async function loadHealthDetail() {
  try {
    const s = await fetchHealthState()
    const map: Record<string, { streak: number; lastOkAt: number; lastFailAt: number }> = {}
    for (const key of Object.keys(s.sites || {})) {
      const v = s.sites[key]
      map[key] = { streak: v.streak, lastOkAt: v.lastOkAt, lastFailAt: v.lastFailAt }
    }
    healthDetailMap.value = map
  } catch {
    /* state 拿不到不影响列表：/api/sites 那份已经够渲染 */
  }
}
/**
 * 状态文案。三种"不可用"必须分开显示，因为**该做的事完全不同**：
 *   · 已停用     —— 用户自己关的，点恢复
 *   · 待配置     —— 环境不支持（drpy 缺运行时、ext 为空），去修配置
 *   · 反复失败   —— 源站真挂了，等它自己恢复（不影响其他源）
 *
 * 混成一个"不可用"的后果：实测有 229 个 drpy 源被当成"降级"，
 * 用户看到 "229/270 降级" 会以为全线崩溃，实际一个都没坏。
 */
function healthLabel(s: Site): string {
  const h = s.health
  if (!h) return '未探测'
  if (h.disabled) return '已停用'
  if (h.unsupported) return '待配置'
  /*
   * ★ 跳过状态优先于"反复失败"显示，因为它才是**搜索时的真实行为**。
   *
   * 两者判据不同：degraded 是"连续失败 3 次"，而 skippedFailed 要求
   * "累计失败 ≥5 次且 30 分钟内无成功"。实测大量源显示 degraded=true
   * 但其实没被跳过（轮次间隔里成功过），用户会问"为什么它降级了还在搜"。
   * 反过来更糟：源已经被跳过，界面却只说"反复失败"，用户看不出它不参与。
   */
  if (h.skippedFailed) return '已跳过·失效'
  if (h.skippedTimeout) return '已跳过·超时'
  if (h.degraded) return '反复失败'
  if (h.fail > 0 && h.ok === 0) return '未成功'
  if (h.fail > 0) return '偶发失败'
  return '正常'
}
/** 失败归因徽标（后端 diagnosis）：源站坏了用户只能换源；解析异常是我们能修的。 */
function diagBadge(s: Site): string {
  const d = s.health?.diagnosis
  if (d === 'source-down') return '源失效'
  if (d === 'client-parse') return '解析异常'
  if (d === 'need-config') return '需配置'
  if (d === 'unsupported') return '不支持'
  return ''
}
function diagClass(s: Site): string {
  const d = s.health?.diagnosis
  if (d === 'source-down') return 'bg-hot/10 text-hot'
  if (d === 'client-parse') return 'bg-warn/15 text-warn'
  return 'bg-card text-ink-3'
}
function healthClass(s: Site): string {
  const h = s.health
  if (!h || (h.ok === 0 && h.fail === 0 && !h.disabled)) return 'bg-card text-ink-3'
  if (h.disabled) return 'bg-hot/15 text-hot'
  // 待配置用中性色而不是警示色：它不是故障，是还没配好
  if (h.unsupported) return 'bg-card text-ink-3'
  // 被跳过 = 不参与搜索，与"偶发失败"必须视觉可分
  if (h.skippedFailed || h.skippedTimeout) return 'bg-hot/10 text-hot'
  if (h.degraded) return 'bg-warn/15 text-warn'
  if (h.fail > 0 && h.ok === 0) return 'bg-hot/10 text-hot'
  if (h.fail > 0) return 'bg-warn/10 text-warn'
  return 'bg-ok/15 text-ok'
}
/** 每站一行的补充信息：优先显示最近错误，没有错误就显示成败次数 */
function healthDetail(s: Site): string {
  const h = s.health
  if (!h) return '还没有调用过'
  const counts = `成功 ${h.ok} / 失败 ${h.fail}`
  if (h.lastError) return `${counts} · ${h.lastError}`
  return counts
}
/**
 * 连续失败次数与最近成功时间只有 `/api/health/state` 有（`/api/sites` 的
 * health 块不带这两个字段）。放进 tooltip 而不是主行：
 * 主行要留给"最近错误"——那才是用户判断"这个源是不是挂了"的直接证据。
 */
function detailTip(s: Site): string {
  const d = healthDetailMap.value[s.key]
  if (!d) return ''
  return `；连续失败 ${d.streak} 次，最近成功 ${ago(d.lastOkAt)}，最近失败 ${ago(d.lastFailAt)}`
}
/**
 * 停用 / 恢复。
 *
 * 恢复时后端会同时清零 streak 与 degraded，语义是"立刻再试一次"，
 * 而不是"解除锁定后再等 30 分钟窗口"——所以按钮文案写「恢复」而不是「启用」。
 */
async function toggleSiteDisabled(s: Site) {
  const next = !s.health?.disabled
  healthBusy.value = s.key
  healthMsg.value = ''
  try {
    const r = await setSitesDisabled([s.key], next)
    if (r.unknown && r.unknown.length) {
      healthMsgOk.value = false
      healthMsg.value = `后端不认识站点 ${r.unknown.join('、')}（站点表可能刚变过）`
    } else {
      healthMsgOk.value = true
      healthMsg.value = next
        ? `已停用 ${s.name}：搜索 / 直播 / 探活都会跳过它`
        : `已恢复 ${s.name}：自动降级状态一并清除，下次调用会立刻再试`
    }
    // 健康标记来自 /api/sites，改完必须重拉，否则徽标还是旧的
    await Promise.all([storeOf().refreshSites(), loadHealthDetail()])
  } catch (e: any) {
    healthMsgOk.value = false
    healthMsg.value = `操作失败：${e?.message || String(e)}`
  } finally {
    healthBusy.value = ''
  }
}
/**
 * 从当前配置里移除一个站点（issue #22）。
 *
 * 内置站不在 config.sites.json 里，后端会回 404；这里把错误原文显示出来，
 * 不假装成功。移除前后端会先备份，可用「恢复上一次配置」撤回。
 */
async function removeSite(s: Site) {
  const name = s.name || s.key
  if (
    !(await confirmDialog(
      `从当前配置移除「${name}」？\n\n会先备份当前配置，可用「恢复上一次配置」撤回；内置站（如豆瓣）不能删。`,
      { danger: true },
    ))
  )
    return
  removeSiteBusy.value = s.key
  healthMsg.value = ''
  try {
    const r = await removeConfigSite(s.key)
    healthMsgOk.value = true
    healthMsg.value = `已移除「${name}」${r.removed && r.removed > 1 ? `（${r.removed} 条配置）` : ''}`
    await Promise.all([storeOf().refreshSites(), loadHealthDetail(), refreshPendingSites()])
  } catch (e: any) {
    healthMsgOk.value = false
    healthMsg.value = `移除失败：${e?.message || String(e)}`
  } finally {
    removeSiteBusy.value = ''
  }
}
// ---------------------------------------------------------------- 隐私源
//
// 默认隐藏、输密码解锁（后端 core.Privacy）。前端不做二次判定：
// 锁着时 /api/sites 根本不下发这些源，这里只负责“解锁入口 + 勾选标记”。
const privacyOpen = ref(false)
/** 正在切换隐私标记的站点 key */
const privacyBusy = ref('')
function openPrivacyDialog() {
  privacyOpen.value = true
}
/**
 * 站点明细里的「设为隐私 / 取消隐私」。
 *
 * 未配置密码或已锁定时不直接失败，而是打开隐私对话框 —— 用户点这个按钮
 * 的意图就是“我要用隐私源”，把他丢到一句错误提示里没有意义。
 */
async function toggleSitePrivacy(s: Site) {
  if (!storeOf().privacy.configured || storeOf().privacy.locked) {
    privacyOpen.value = true
    healthMsgOk.value = false
    healthMsg.value = storeOf().privacy.configured
      ? '隐私源已锁定：先在上面的对话框里解锁，再勾选'
      : '先在「隐私源」里设置密码，再回来勾选'
    return
  }
  const next = !s.privacy
  privacyBusy.value = s.key
  healthMsg.value = ''
  try {
    await setSitePrivacy(s.key, next)
    healthMsgOk.value = true
    healthMsg.value = next
      ? `「${s.name}」已设为隐私源：锁定后从站点列表、搜索与站点明细里消失`
      : `已取消「${s.name}」的隐私标记`
    await storeOf().refreshSites()
  } catch (e: any) {
    healthMsgOk.value = false
    healthMsg.value = `隐私标记保存失败：${e?.message || String(e)}`
  } finally {
    privacyBusy.value = ''
  }
}
/** 对话框里解锁/锁定/勾选后：站点表与健康明细都以后端为准重拉。 */
async function onPrivacyChanged() {
  await Promise.all([storeOf().refreshSites(), loadHealthDetail()])
}
/** 顶栏「隐私源」入口：/settings?sec=source&privacy=1 直接打开对话框。 */
const cfgUrl = ref('')
const cfgUrlDirty = ref(false)
/**
 * 正在预览的是多仓里的哪个子仓（空 = 直接导入输入框地址）。
 *
 * <p>为什么单独记：切仓时**不能**把输入框改写成子仓地址——那样用户看到的是
 * 「配置地址 = 肥猫」，多仓索引从界面上消失，之后也没法再切回来
 * （2026-12-04 用户报障）。输入框始终是索引地址，切仓只是"从索引里挑一个"。
 */
const pendingRepoName = ref('')
/**
 * 地址一改，之前的预览就不再对应当前地址。
 *
 * 原来只置 cfgUrlDirty（那是给连接弹框预填用的），预览面板会留着；而
 * 「确认导入」优先用 `cfgPreview.url`，于是用户改了地址、看着旧面板点确认，
 * 实际导入的还是旧地址。这里直接作废——宁可多点一次「读取」，也不能导错源。
 */
function onCfgUrlInput() {
  cfgUrlDirty.value = true
  // 换了地址就不再是"从某个仓切过来"：来源标记与旧预览一起作废
  pendingRepoName.value = ''
  const p = cfgPreview.value
  if (p && cfgUrl.value.trim() !== p.url) cfgPreview.value = null
}
const cfgBusy = ref(false)
/**
 * 读取预览的后台进度（"读取配置（已 12 秒）"）。
 *
 * <p>读取改成后台任务 + 轮询后，慢源（防火墙拦出站 / 多仓双抓）可能要几十秒；
 * 只把按钮变成"读取中…"用户不知道是在干活还是卡死。确认导入那边用的是全局
 * 遮罩，读取不该盖整页，所以只在按钮旁边挂一行阶段文字。
 */
const cfgReadPhase = ref('')
const cfgMsg = ref('')
const cfgMsgOk = ref(false)
const cfgSkipped = ref<ConfigSkippedSite[]>([])
const cfgSummary = ref<{
  sites: number
  total: number
  url: string
  /** A4：这次导入来自多仓里的哪个仓（单仓导入为空） */
  repoName?: string
} | null>(null)
/** 导入后的可行动结论（「已写入 N 站，当前只有 M 站可用」） */
const cfgHint = ref('')
/** 配置里有、本构建加载不了的站点（加密壳 / jar 未装载 / 缺类） */
const cfgPending = ref<PendingSite[]>([])
/** 每条外部 jar 的装载结果（md5 不匹配 / 加密壳 / 下载失败） */
const cfgJars = ref<NonNullable<ConfigImportResult['jars']>>([])
/**
 * 导入分两步：先预览（后端 dryRun，只算不写），看清会加什么/丢什么，再确认。
 *
 * 默认**切换（替换）**：与 CatVod / Fongmi / 影视仓 一致——导入一份配置就是
 * 换到这个源。旧配置自动备份一层，可从「恢复」撤回。
 * 「并入（追加）」是高级用法：保留当前站点与顶层 jar，只把新站点并进来。
 */
const importMode = ref<ImportMode>('replace')
/** 追加模式下同 key 冲突：两个都要（默认，保证并集）/ 用导入的 / 留现有的 */
const importConflict = ref<ImportConflict>('both')
/**
 * 导入策略：站点 / jar / 全局表 永远成套，不再作为用户选项（2026-12-04 收敛）。
 *
 * <p>切换 = 整份换：站点、顶层 spider（jar）、八张全局表全部跟随新配置；
 * 并入 = 只追加站点，jar 与全局表一律不动（两边 jar 不同时并入直接禁用）。
 *
 * <p>为什么不再暴露开关：配置是配套出厂的，站点靠它的 jar 实现、靠它的
 * parses/rules 解析；让用户勾"只换一半"等于让他把系统弄成作者没测过的组合。
 * 也不存在"手改保护"的需求 —— 界面没有编辑 jar/表的入口，手改磁盘 JSON
 * 是不支持的操作。误覆盖用「撤回上一次配置」兜底（导入前整份备份）。
 */
/** 给 TileSelect 用（设置页禁止原生 select，深色主题下它会弹白底系统菜单） */
const conflictOptions = [
  { value: 'keep', label: '保留现有的', hint: '保留现在的站；导入里与它冲突的站不加入。' },
  {
    value: 'replace',
    label: '用导入的覆盖',
    hint: '用导入的站替换现在的冲突站；旧站不再保留。',
  },
  {
    value: 'both',
    label: '两个都要',
    hint: '两个都保留；冲突站并存，各自用自己的程序和表。',
  },
]
/** 预览结果；非 null 时页面上出现确认卡片 */
const cfgPreview = ref<{
  url: string
  sites: number
  /** 本地站点表原始条数（含未实现的），与 diff.total 同口径 */
  existing: number
  /** 内置基线条数（替换删不掉的那批） */
  builtin: number
  /** 这份配置里 py / js 站点数（提示 pyrt / drpy 运行时） */
  pySites: number
  jsSites: number
  /** 配置自带的顶层 spider 与本地是否相同（空串 = 没有） */
  importedSpider: string
  localSpider: string
  spiderSame: boolean
  /** 多包：本包 id/地址/表；追加后只作用于它的站点 */
  packId?: string
  packUrl?: string
  packTables?: string[]
  packJvmOnly?: boolean
  packLives?: number
  stampCount?: number
  ownJarCount?: number
  skipped: ConfigSkippedSite[]
  /** 读取时的策略那份（老后端可能只有它） */
  diff: ConfigImportDiff
  /**
   * 四套 diff（merge×3 冲突策略 + replace）。有它才能「切策略不重新联网」，
   * 没有时（老后端）退化成 cfgPreview.diff。
   */
  plans?: ConfigImportResult['plans']
  /** 读取时用的策略；老后端没有 plans 时用来判断"切过之后数字就不对了" */
  readMode: ImportMode
  readConflict: ImportConflict
} | null>(null)
/**
 * 「并入」是否被顶层 jar 冲突挡住。
 *
 * 两边都有顶层 spider 且不同时，并入只会保留本地 jar，新配置里依赖自己 jar
 * 的站会加载失败。并入没有"换一半"的选项，所以这种情况直接禁用并入，
 * 要导入这份配置只能用「切换」（整份成套换）。
 */
const mergeBlocked = computed(() => {
  /*
   * 2026-12-08 多包追加：并入不再因顶层 jar 不同而禁用。
   * 新包的顶层 jar 会下放到它自己的站点（没有自带 jar 的），
   * 并写入 _packs 快照；它的站点按自己的 jar/表路由，不影响现有站。
   * 保留这个 computed 只为兼容旧模板/测试的绑定，恒 false。
   */
  return false
})
/*
 * 并入被 jar 冲突挡住时直接禁用：没有"换一半"的选项了，提示只指向「切换」。
 * 2026-12-04 第三轮收敛：折叠选择区整块删除，用户不再需要理解 jar/表。
 */
// ---------------------------------------------------------------- 多包：清单 / 卸载 / 导出
const packBase = ref<ConfigPackInfo | null>(null)
const packList = ref<ConfigPackInfo[]>([])
const packBusy = ref('')
const packMsg = ref('')
const exportPack = ref('')
const exportBusy = ref(false)
const exportMsg = ref('')
const exportOptions = computed(() => [
  { value: '', label: '完整多包配置', hint: '只有 TV 自家端能按包取表' },
  { value: 'base', label: '仅基础包', hint: `${packBase.value?.sites || 0} 站` },
  ...packList.value.map((p) => ({
    value: p.id,
    label: `仅 ${p.name}`,
    hint: `${p.sites} 站`,
  })),
])
async function loadPackList() {
  try {
    const r = await fetchConfigPacks()
    packBase.value = r.base
    packList.value = r.packs || []
    if (
      exportPack.value &&
      exportPack.value !== 'base' &&
      !packList.value.some((p) => p.id === exportPack.value)
    ) {
      exportPack.value = ''
    }
  } catch {
    /* 老后端没有这个端点：保持空列表 */
  }
}
async function removePack(p: ConfigPackInfo) {
  const ok = await confirmDialog(
    `卸载源包「${p.name}」？\n\n会删除它并入的 ${p.sites} 个站点；现有其他站点不受影响。`,
    { danger: true },
  )
  if (!ok) return
  packBusy.value = p.id
  packMsg.value = ''
  try {
    const r = await removeConfigPack(p.id)
    if (r.ok) {
      packMsg.value = `已卸载 ${p.name}（${r.removed ?? p.sites} 站）`
      await loadPackList()
      await storeOf().refreshSites()
    } else {
      packMsg.value = r.msg || '卸载失败'
    }
  } catch (e: any) {
    packMsg.value = '卸载失败：' + (e?.message || e)
  } finally {
    packBusy.value = ''
  }
}
async function doExport() {
  exportBusy.value = true
  exportMsg.value = ''
  try {
    const obj = await exportConfig(exportPack.value)
    const text = JSON.stringify(obj, null, 2)
    const name = exportPack.value ? `config.${exportPack.value}.json` : 'config.all.json'
    const copied = await copyText(text)
    const blob = new Blob([text], { type: 'application/json' })
    const a = document.createElement('a')
    a.href = URL.createObjectURL(blob)
    a.download = name
    a.click()
    setTimeout(() => URL.revokeObjectURL(a.href), 3000)
    exportMsg.value = copied
      ? `已复制并下载 ${name}`
      : `已下载 ${name}（复制失败，请从下载文件取用）`
  } catch (e: any) {
    exportMsg.value = '导出失败：' + (e?.message || e)
  } finally {
    exportBusy.value = false
  }
}
const EMPTY_IMPORT_DIFF: ConfigImportDiff = {
  toAdd: [],
  toUpdate: [],
  conflicts: [],
  unchanged: 0,
  removed: [],
  total: 0,
  healthLost: [],
}
/**
 * 当前策略对应的那份 diff。
 *
 * 后端一次算齐四套，切换 追加/替换/冲突策略 只是换索引——不重新请求、不清空面板。
 * 老后端没有 plans 时回退到读取时那一份。
 */
const cfgDiff = computed<ConfigImportDiff>(() => {
  const p = cfgPreview.value
  if (!p) return EMPTY_IMPORT_DIFF
  const fromPlans =
    importMode.value === 'merge'
      ? p.plans?.merge?.[importConflict.value]
      : p.plans?.replace
  return fromPlans || p.diff
})
/**
 * 后端没给 plans，且用户已经切过策略 → 面板上的数字不再对应所选策略。
 *
 * 只有这时才要求重新读取；新后端切多少次都是实时准确的，不该打扰用户。
 */
const cfgPlanStale = computed(() => {
  const p = cfgPreview.value
  if (!p || p.plans) return false
  if (p.readMode !== importMode.value) return true
  return importMode.value === 'merge' && p.readConflict !== importConflict.value
})
/** 当前冲突策略的白话说明：按钮行下方只显示选中项，避免三行小字撑高卡片。 */
const conflictHint = computed(
  () => conflictOptions.find((o) => o.value === importConflict.value)?.hint || '',
)
/**
 * 确认按钮上写清楚"这一下会按哪个策略执行"。
 *
 * 原来只有「确认导入」四个字：用户在面板里切过策略后，按钮不跟着变，
 * 得自己记住刚才选的是什么——写进按钮就不用了。
 */
const cfgApplyLabel = computed(() => {
  if (importMode.value === 'replace') return '切换到此配置'
  const c = conflictOptions.find((o) => o.value === importConflict.value)
  return `并入 · ${c?.label ?? '两个都要'}`
})
/** 多仓探测结果（null = 还没探过 / 该地址不是多仓） */
const depotEntries = ref<DepotEntry[]>([])
const depotBusy = ref(false)
const depotMsg = ref('')
/**
 * 探测已等秒数。
 *
 * 统一入口后「读取多仓索引」会立刻开始探测，而一次探测 10–60 秒；
 * 光一个「探测中…」用户会以为卡死，所以按钮上带计时（先列表、后补数字）。
 */
const depotElapsed = ref(0)
let depotTimer: number | undefined
function startDepotTimer(): void {
  depotElapsed.value = 0
  if (depotTimer) window.clearInterval(depotTimer)
  depotTimer = window.setInterval(() => {
    depotElapsed.value++
  }, 1000)
}
function stopDepotTimer(): void {
  if (depotTimer) {
    window.clearInterval(depotTimer)
    depotTimer = undefined
  }
}
/** 多仓索引地址 / 当前生效的仓 / 上次探测时间（来自后端缓存，重启后仍在） */
const depotIndex = ref('')
const depotActive = ref('')
const depotProbedAt = ref(0)
const depotStale = ref(false)
/**
 * 缓存里的仓列表还代表不代表当前配置。
 *
 * <p>true = 用户后来导入了**别的**单仓地址（多仓切仓或换源），那份列表已经
 * 过期：再摆出「当前仓：脚本源」会让人以为那个仓还在生效（2026-11-28 用户口径：
 * 覆盖导入新源之后不该继续显示之前的多仓内容）。列表数据仍留在后端缓存里，
 * 重新点「多仓探测」会清掉这个标记。
 */
const depotDetached = ref(false)
/**
 * 两个仓地址是不是同一个仓（与后端 sameRepoUrl 同规则）。
 *
 * <p>导入时后端会把根地址补成 `/tv`，索引里存的是原地址；直接字符串比较会让
 * 「当前仓」标记消失、也会让用户以为切仓后索引丢了（2026-12-04 报障）。
 */
function sameRepoUrl(a: string, b: string): boolean {
  const key = (u: string) => {
    let s = (u || '').trim()
    if (!s) return ''
    const q = s.indexOf('?')
    if (q > 0) s = s.slice(0, q)
    s = s.replace(/\/+$/, '')
    try {
      const x = new URL(s)
      s = `${x.protocol}//${x.host.toLowerCase()}${x.pathname.replace(/\/+$/, '')}`
    } catch {
      /* 非标准 URL 用原串 */
    }
    return s
  }
  const x = key(a)
  const y = key(b)
  if (!x || !y) return false
  return x === y || x === y + '/tv' || y === x + '/tv'
}
/** 「源配置历史」面板：导入历史 / 多仓 / 上一次配置 三种回退入口合成一个 */
const sourceDlgOpen = ref(false)
const sourceDlgTab = ref<SourcePanelTab>('history')
const historyEntries = ref<ConfigHistoryEntry[]>([])
const historyBusy = ref(false)
/** 导入前留下的旧配置快照 */
const cfgBackup = ref<ConfigBackupInfo>({ exists: false })
const restoreBusy = ref(false)
/**
 * 读多仓缓存（不探测）：重启后设置页直接列出已知仓，不用重新粘贴索引地址。
 *
 * <p>Fongmi 把每个仓存成一条 Config 记录，切仓时直接选；我们等价地把
 * 「索引 + 仓列表 + 当前仓」落在 config.depot.json，语义对齐。
 */
async function loadDepotCache() {
  try {
    const r = await getCachedDepot()
    if (!r.cached) return
    depotIndex.value = r.index || ''
    depotActive.value = r.active || ''
    depotProbedAt.value = r.probedAt || 0
    depotStale.value = r.stale === true
    depotDetached.value = r.detached === true
    if (depotDetached.value) {
      // 已经换成别的源：列表不摆出来，消息也清掉（否则上面还挂着一句"共 N 个仓"）
      depotEntries.value = []
      depotMsg.value = ''
      return
    }
    /*
     * 输入框空且用户没改过 → 回填**持久化的索引地址**。
     * 重启后内存里的 lastImport 已经没了，靠这份缓存才能让用户看到"我的源是哪个"，
     * 而不是一个空白框（或以前那个会被误认成当前源的示例地址）。
     */
    if (!cfgUrlDirty.value && !cfgUrl.value.trim() && depotIndex.value) {
      cfgUrl.value = depotIndex.value
    }
    if (r.entries?.length) {
      depotEntries.value = r.entries
      // jarKnown === false = 本机没有内置 jar，inJar 是未知而不是 0：不计入"能用"
      const usable = r.entries.filter(
        (e) => e.ok && e.jarKnown !== false && (e.inJar || 0) + (e.direct || 0) > 0,
      )
      depotMsg.value = depotProbedAt.value
        ? `共 ${r.entries.length} 个仓，其中 ${usable.length} 个我们有站点能加载${depotStale.value ? '（超过 24 小时，建议刷新）' : ''}`
        : `共 ${r.entries.length} 个仓（还没探测过，点「刷新探测」看每个仓能用几站）`
    }
  } catch {
    /* 缓存读不到不影响导入，静默 */
  }
}
/**
 * 打开「源配置历史」。
 *
 * <p>三种"回到旧配置"以前分散在：历史图标 / 内联备份条 / 内联仓列表。
 * 用户改坏配置时不知道该点哪个（2026-12-04 口径）。现在一个入口、三个页签：
 * `tab` 决定落在哪一页，数据每次打开都重拉（别处可能刚导入过）。
 */
async function openSourcePanel(tab: SourcePanelTab = 'history') {
  sourceDlgTab.value = tab
  sourceDlgOpen.value = true
  historyBusy.value = true
  try {
    historyEntries.value = (await getConfigHistory()).entries
  } catch {
    /* 读不到就空列表，页面自己会写"还没有导入记录" */
  } finally {
    historyBusy.value = false
  }
  void loadCfgBackup()
  void loadDepotCache()
}
/** 面板里的仓列表：把"当前仓"预先算好，组件不重复做 URL 归一化 */
const depotDlgEntries = computed(() =>
  depotEntries.value.map((e) => ({ ...e, current: sameRepoUrl(depotActive.value, e.url) })),
)
/**
 * 删除一条导入历史（2026-12-07 用户反馈：面板里没有删除入口）。
 *
 * <p>语义边界要说清：删的只是「地址备忘录」的一条记录，当前配置、
 * config.sites.json.bak 都不动——用户不会因为点错而丢源。
 * 删完就地更新列表；正在删的那条按钮转成「删除中…」防连点。
 */
const historyRemoving = ref('')
async function removeHistoryEntry(url: string) {
  if (
    !(await confirmDialog('从导入历史里删除这条地址？\n只删记录，不影响当前配置。', {
      danger: true,
    }))
  )
    return
  historyRemoving.value = url
  try {
    const r = await deleteConfigHistory(url)
    if ((r.removed ?? 0) > 0) {
      historyEntries.value = r.entries || []
    } else {
      // 没删成（老后端 404 / 已被并发删掉）：重读一次，让面板和后端对齐
      historyEntries.value = (await getConfigHistory()).entries
    }
  } catch (e) {
    cfgMsgOk.value = false
    cfgMsg.value = '删除历史失败：' + (e instanceof Error ? e.message : String(e))
    return
  } finally {
    historyRemoving.value = ''
  }
}
/**
 * 从历史里点一条：回填地址并直接「读取」一次。
 *
 * <p>只回填不读的话用户还要再点一下；直接读取是**只读**动作（不写配置），
 * 读到的预览面板里还能看到站数与导入方式，等于省一步。
 */
async function pickImportHistory(url: string) {
  sourceDlgOpen.value = false
  // 历史 = 切回之前用过的整份配置；并入会把两份揉在一起，不是「回滚到那条」
  importMode.value = 'replace'
  cfgUrl.value = url
  onCfgUrlInput()
  await doPreviewImport()
}
/**
 * 探测多仓。
 *
 * <p>为什么不直接导入：多仓索引里十几个仓质量差很多（实测同一份索引里，
 * 有的仓 96 站全部能用，有的仓 298 站里只有 8 站能加载）。而导入是**覆盖式**的，
 * 用户随便挑一个就等于把现有配置冲掉。所以先探测、再让用户看着数据挑。
 *
 * <p>输入框为空时用缓存里的索引地址（「刷新探测」直接可用）。
 */
async function probeDepot() {
  if (depotBusy.value) return
  const url = (cfgUrl.value.trim() || depotIndex.value).trim()
  if (!/^https?:\/\//i.test(url)) {
    depotMsg.value = '请先填 http(s) 开头的配置地址'
    return
  }
  depotBusy.value = true
  startDepotTimer()
  // 统一入口：读取多仓索引后自动走到这里。先列表、后补数字，
  // 进度文案必须说明"正在跑"，否则十几秒的空白会被当成卡死。
  depotMsg.value = depotEntries.value.length
    ? `正在探测 ${depotEntries.value.length} 个仓，数字会逐个更新…`
    : '正在探测各仓…'
  try {
    const r = await probeConfigDepot(url, getPrefs().gitAccel)
    if (!r.ok) {
      depotMsg.value = r.msg || '探测失败'
      return
    }
    if (r.single) {
      // 单仓配置不是多仓索引：别把它显示成"1 个仓的列表"覆盖掉真索引，
      // 也别写进缓存（后端对单仓本就不落盘）；导入走上面的「读取」
      depotMsg.value = '这是单仓配置，不是多仓索引：直接点「读取」导入即可，多仓列表没有变化'
      return
    }
    depotEntries.value = r.entries || []
    depotIndex.value = r.index || url
    depotActive.value = r.active || ''
    depotProbedAt.value = r.probedAt || Date.now()
    depotStale.value = false
    // 重新探测 = 用户主动要这份列表：之前的"已切走"标记作废（后端探测时也会清）
    depotDetached.value = false
    const usable = depotEntries.value.filter(
      (e) => e.ok && e.jarKnown !== false && (e.inJar || 0) + (e.direct || 0) > 0,
    )
    depotMsg.value = depotEntries.value.length
      ? `共 ${depotEntries.value.length} 个仓，其中 ${usable.length} 个我们有站点能加载`
      : '这个地址里没有仓'
  } catch (e) {
    depotMsg.value = e instanceof Error ? e.message : String(e)
  } finally {
    stopDepotTimer()
    depotBusy.value = false
  }
}
/**
 * 切到某个仓：走同一个预览→确认导入流程。
 *
 * <p>★ 不改写输入框（2026-12-04 用户报障）：输入框里是**索引地址**，
 * 子仓只是索引里的一项。原来把它换成子仓 URL，界面上就变成
 * 「配置地址 = 肥猫」、多仓块也跟着消失，用户再也找不到回索引的路。
 * 现在只把子仓地址作为本次预览的来源，输入框与多仓列表都保持原样。
 *
 * <p>切仓必然换运行包：子仓的站点靠它自己的顶层 jar。所以自动勾上
 * 「覆盖顶层 spider」——否则导入后站点在、类加载不到，一搜就空。
 */
async function importDepotEntry(e: DepotEntry) {
  // 缓存里"直接导入索引"生成的条目没有探测数据（ok=undefined），一样允许切
  if (e.ok === false) return
  // 切仓 = 换整份配置，必须走 replace；并入会把旧仓站点留下，看起来像没切
  importMode.value = 'replace'
  pendingRepoName.value = e.name
  await doPreviewImport(e.url)
}
/** 探测时间的展示文案（分钟/小时前）。 */
const depotAgo = computed(() => {
  const t = depotProbedAt.value
  if (!t) return ''
  const m = Math.max(0, Math.round((Date.now() - t) / 60000))
  if (m < 1) return '刚刚'
  if (m < 60) return `${m} 分钟前`
  return `${Math.round(m / 60)} 小时前`
})
async function loadCfgBackup() {
  const r = await getConfigBackup()
  cfgBackup.value = r.backup
}
/**
 * 「可撤回」胶囊只在备份**刚产生**时播一次入场动画（undo-pop），
 * 之后是静止胶囊 —— 不能当成常亮的告警徽标（2026-12-07 用户反馈：
 * 裸黄点被读成"有更新"，还问"没发现有什么好更新的"）。
 * 已看过的时间记在 localStorage：同一份备份跨重启/跨面板不再重播。
 */
const backupFresh = ref(false)
watch(
  () => cfgBackup.value.at,
  (at) => {
    if (!at) {
      backupFresh.value = false
      return
    }
    let seen = 0
    try {
      seen = Number(localStorage.getItem('tv.cfgBackup.seenAt')) || 0
    } catch {
      /* 隐私模式读不了就不播动画 */
    }
    backupFresh.value = at > seen
    if (backupFresh.value) {
      try {
        localStorage.setItem('tv.cfgBackup.seenAt', String(at))
      } catch {
        /* 写不了也无所谓：本次会话内只播这一次 */
      }
    }
  },
  { immediate: true },
)
/** 撤销上一次导入：用备份覆盖回来。 */
async function restoreLastConfig() {
  if (!cfgBackup.value.exists) return
  if (
    !(await confirmDialog(
      `恢复导入前的配置（${cfgBackup.value.sites ?? '?'} 站）？\n当前的站点配置会被替换掉。`,
      { danger: true },
    ))
  )
    return
  restoreBusy.value = true
  try {
    const r = await restoreConfigBackup()
    if (!r.ok) {
      cfgMsgOk.value = false
      cfgMsg.value = r.msg || '恢复失败'
      return
    }
    cfgMsgOk.value = true
    cfgMsg.value = `已恢复，当前 ${r.sites ?? 0} 站`
    cfgSummary.value = null
    cfgSkipped.value = []
    await loadCfgBackup()
    // 站点表换了：不刷新的话界面上还是新导入那批
    await storeOf().refreshSites()
    await storeOf().boot()
  } finally {
    restoreBusy.value = false
  }
}
/** 确认新配置没问题，丢掉备份。 */
async function discardCfgBackup() {
  await discardConfigBackup()
  await loadCfgBackup()
}
/** 打开设置页时回显上次导入的摘要，避免"不知道当前配置哪来的" */
async function loadLastImport() {
  const r = await getLastConfigImport()
  if (r?.imported && r.sites != null) {
    cfgSummary.value = { sites: r.sites, total: r.totalSites || r.sites, url: r.url || '' }
    /*
     * ★ 上次导入的是多仓里的子仓时，输入框要回填**索引地址**，不是子仓地址。
     *
     * 踩过（2026-12-04 用户报障）：切到肥猫后重开设置页，输入框显示
     * 「配置地址 = 肥猫」，用户以为"源连接变成了肥猫源、多仓识别没了"。
     * 子仓只是索引里的一项，索引才是这条源的身份。
     */
    let filled = false
    try {
      const dep = await getCachedDepot()
      const hit = (dep.entries || []).find((e) => sameRepoUrl(e.url, r.url || ''))
      if (dep.cached && dep.index && hit) {
        depotIndex.value = dep.index
        depotActive.value = dep.active || r.url || ''
        cfgUrl.value = dep.index
        // A4：摘要说"来自哪个仓"比显示子仓 punycode 地址直观
        cfgSummary.value.repoName = hit.name || ''
        filled = true
      }
    } catch {
      /* 读缓存失败就走下面回填上次地址 */
    }
    if (!filled) cfgUrl.value = r.url || cfgUrl.value
  }
}
// ---------------------------------------------------------------- 运行时与过滤
//
// 这两项只影响后端行为，改完立即生效（policy.json 每次请求都读）。
// 放设置页是为了不再要求用户去编辑 JSON —— 之前它们只有文件入口。
const jsRuntime = ref('')
const filterAds = ref(false)
const advBusy = ref(false)
const advMsg = ref('')
let advTimer: number | undefined
async function loadAdvanced() {
  const p = await fetchPolicy()
  jsRuntime.value = String(p.jsRuntime || '')
  filterAds.value = p.filterAds === true
}
async function saveAdvanced() {
  advBusy.value = true
  try {
    await savePolicy({ jsRuntime: jsRuntime.value.trim(), filterAds: filterAds.value })
    advMsg.value = '已保存'
  } catch (e: any) {
    advMsg.value = '保存失败：' + (e?.message || String(e))
  } finally {
    advBusy.value = false
    clearTimeout(advTimer)
    advTimer = window.setTimeout(() => (advMsg.value = ''), 3000)
  }
}
// ---------------------------------------------------------------- 噪音过滤
//
// 词表存后端 policy.json 的 searchNoise（字符串，与弹幕屏蔽词同一套分隔符约定）。
// 为什么不存前端 prefs：过滤发生在**后端聚合**里，存前端只有当前设备生效，
// TV 上扫码改的词表到了 PC 就没了。
const noiseInput = ref('')
const noiseMsg = ref('')
/**
 * 词表的作用方式。
 *   filter —— 命中即隐藏（默认）
 *   rank   —— 保留但沉到最后
 * 两者的差别对用户是"要不要看到"，不是技术细节，所以放在编辑器上方而不是
 * 藏进折叠区。
 */
const noiseMode = ref<'filter' | 'rank'>('filter')
const noiseModeOptions = [
  { value: 'filter', label: '过滤隐藏' },
  { value: 'rank', label: '仅排序降级' },
]
/** 生效词数（单字被后端忽略，所以用它而不是直接数逗号） */
const noiseCount = computed(() => {
  return noiseInput.value
    .split(/[,，;；\r\n]+/)
    .map((s) => s.trim())
    .filter((s) => s.length >= 2).length
})
let noiseTimer: number | undefined
/**
 * 推荐词表。取自前端 searchRank.ts 的 UGC_RE，但只保留**明确是 UGC 搬运**的词：
 * 去掉「直播/回放/录播」—— 那可能是用户真想看的直播回放；也去掉「电视剧/电影」
 * 这种类型词 —— 那是正常分类而不是噪音。
 */
const NOISE_PRESET = [
  '解说',
  '讲解',
  '解读',
  '混剪',
  '剪辑',
  '合集',
  '一口气',
  '影评',
  '拆解',
  'reaction',
]
async function loadNoise() {
  try {
    const p = await fetchPolicy()
    noiseInput.value = String(p.searchNoise || '')
    noiseMode.value = p.searchNoiseMode === 'rank' ? 'rank' : 'filter'
  } catch {
    /* 读不到就留空，用户仍可填 */
  }
}
async function saveNoise() {
  try {
    await savePolicy({
      searchNoise: noiseInput.value.trim(),
      searchNoiseMode: noiseMode.value,
    })
    noiseMsg.value = noiseInput.value.trim() ? '已保存，下次搜索生效' : '已关闭噪音过滤'
  } catch (e: any) {
    noiseMsg.value = '保存失败：' + (e?.message || String(e))
  } finally {
    clearTimeout(noiseTimer)
    noiseTimer = window.setTimeout(() => (noiseMsg.value = ''), 3000)
  }
}
function fillNoisePreset() {
  noiseInput.value = NOISE_PRESET.join(', ')
  void saveNoise()
}
function clearNoise() {
  noiseInput.value = ''
  void saveNoise()
}
/**
 * 第一步：预览。后端 dryRun，只算不写。
 *
 * 为什么不让"导入"一键完成：导入是破坏性的，用户看不到自己会丢什么
 * 就点按钮，等于闭着眼换配置；而回滚只有一层 .bak，撤销机会只有一次。
 */
async function doPreviewImport(urlOverride?: string) {
  const url = (urlOverride ?? cfgUrl.value).trim()
  // 直接从输入框读 = 不是切仓：来源标记作废（切仓走 urlOverride 且先设好名字）
  if (!urlOverride) pendingRepoName.value = ''
  if (!/^https?:\/\//i.test(url)) {
    cfgMsgOk.value = false
    cfgMsg.value = '请填 http(s) 开头的配置地址'
    return
  }
  cfgBusy.value = true
  cfgReadPhase.value = ''
  cfgMsg.value = ''
  cfgSkipped.value = []
  cfgPreview.value = null
  cfgHint.value = ''
  cfgPending.value = []
  cfgJars.value = []
  try {
    /*
     * 读取也走后台任务 + 轮询（2026-12-09 真机报障「点读取完全没反应」）。
     *
     * 同步 POST 下，慢源（防火墙拦出站 / 多仓双抓 / GitHub 走加速候选）
     * 一抓就是 30~120 秒，客户端（WKWebView / 飞牛网关）先断开，服务端
     * 写响应抛 Broken pipe，界面只能干等或毫无反馈。确认导入早就改成了
     * 后台线程（ApiServer.startImportJob），读取这条路一直没跟上。
     */
    const started = await importConfig(url, {
      mode: importMode.value,
      onConflict: importConflict.value,
      dryRun: true,
      background: true,
      gitAccel: getPrefs().gitAccel,
    })
    if (!started.ok) {
      cfgMsgOk.value = false
      cfgMsg.value = started.msg || '读取配置失败'
      return
    }
    if (started.already) {
      cfgMsgOk.value = false
      cfgMsg.value = '已有读取/导入任务在跑，请稍等再试'
      return
    }
    // 新后端回 pending:true；老后端不支持 background，直接给完整预览
    const r = started.pending ? await waitPreviewJob() : started
    if (!r.ok) {
      cfgMsgOk.value = false
      cfgMsg.value = r.msg || '读取配置失败'
      return
    }
    /*
     * 读的是多仓索引（不是某个子仓）：后端为了兼容只取了第一个仓来算 diff。
     * 直接把那份预览摆出来会误导——用户以为自己要导的是整个索引，
     * 实际只导了第 1 个仓（2026-12-04 用户口径：「不知道这一步在干什么」）。
     * 这里改成先摆仓列表，让用户明确挑一个仓再预览。
     *
     * ★ 2026-12-07 统一入口：读取即探测。列表先用缓存数字铺上（不闪「未探测」），
     *   随后自动跑一次全仓探测、数字就地更新。不再要求用户先理解
     *   「读取 / 多仓探测」该点哪个。
     */
    if (!urlOverride && (r.depot?.length || 0) > 1) {
      /*
       * 后端这次只回了 name/url（索引原文），没有探测数据。
       * 不能直接覆盖：缓存里可能已经有一份探测结果，覆盖后每一行都会退回
       * 「未探测」，用户会以为刚才的探测白做了。按归一化 URL 合并保留。
       */
      const prev = depotEntries.value
      depotEntries.value = (r.depot || []).map((x) => {
        const hit = prev.find((o) => sameRepoUrl(o.url, x.url || ''))
        return hit
          ? { ...hit, name: x.name || hit.name, url: x.url || hit.url }
          : { name: x.name || x.url || '', url: x.url || '' }
      })
      depotIndex.value = r.url || url
      depotDetached.value = false
      cfgMsgOk.value = true
      // 多仓的提示走 depotMsg（列表那一行），不再用导入结果区的 cfgMsg；
      // 同时把上一次单仓预览的残留清掉，避免「预览卡 + 多仓列表」同屏打架。
      cfgMsg.value = ''
      cfgPreview.value = null
      cfgJars.value = []
      cfgHint.value = ''
      cfgPending.value = []
      cfgSkipped.value = []
      depotMsg.value = `多仓索引：共 ${depotEntries.value.length} 个仓，正在探测各仓能用几站…`
      void probeDepot()
      return
    }
    cfgMsgOk.value = true
    cfgSkipped.value = r.skipped || []
    cfgJars.value = r.jars || []
    cfgHint.value = ''
    cfgPending.value = []
    // 单仓预览成了：多仓区那条「共 N 个仓 / 单仓配置…」的旧消息该让位，
    // 否则预览卡旁边还挂着一句上一轮探测的结论（2026-12-07 统一入口实测）。
    depotMsg.value = ''
    cfgPreview.value = {
      url: r.url || url,
      sites: r.sites || 0,
      existing: r.existingSites ?? r.totalSites ?? 0,
      builtin: r.builtinSites || 0,
      pySites: r.pySites || 0,
      jsSites: r.jsSites || 0,
      importedSpider: r.importedSpider || '',
      localSpider: r.localSpider || '',
      spiderSame: !!r.spiderSame,
      packId: r.packId || '',
      packUrl: r.packUrl || '',
      packTables: r.packTables || [],
      packJvmOnly: !!r.packJvmOnly,
      packLives: r.packLives || 0,
      stampCount: r.stampCount || 0,
      ownJarCount: r.ownJarCount || 0,
      skipped: r.skipped || [],
      diff: r.diff || {
        toAdd: [],
        toUpdate: [],
        conflicts: [],
        unchanged: 0,
        removed: [],
        total: 0,
        healthLost: [],
      },
      plans: r.plans,
      readMode: importMode.value,
      readConflict: importConflict.value,
    }
    // 消息只说"读到了什么"，不再提某种策略——策略改成读完再选（见 cfgDiff）
    cfgMsg.value = `读到了 ${r.sites || 0} 个可用站点，选好导入方式再确认`
  } catch (e: any) {
    cfgMsgOk.value = false
    cfgMsg.value = e?.message || String(e)
  } finally {
    cfgBusy.value = false
    cfgReadPhase.value = ''
  }
}
/**
 * 轮询后台"读取预览"，直到有结果（或超时）。
 *
 * <p>与 {@link waitImportJob} 分开：读取不写盘、不该挂全局遮罩，也不需要
 * "站点已导入；源 jar 转换中"那套文案。进度只写 cfgReadPhase，显示在读取
 * 按钮旁边；失败信息照旧走 cfgMsg（卡片外那份兜底会把它显示出来）。
 */
async function waitPreviewJob(): Promise<ConfigImportResult> {
  const started = Date.now()
  let lastErr = ''
  for (;;) {
    const elapsed = Date.now() - started
    // 后端抓取有硬上限（15s × 候选数 × UA 次数），正常远小于 5 分钟；
    // 超时只说明后端线程异常，提示用户稍后重试，不假装成功。
    if (elapsed > 300_000) {
      throw new Error(
        `读取超时（后台仍在跑，稍后重试）${lastErr ? '：' + lastErr : ''}`,
      )
    }
    try {
      const s = await getImportJobState()
      lastErr = ''
      if (s.pending || s.state === 'running' || s.state === 'converting') {
        cfgReadPhase.value = s.phase
          ? `${s.phase}（已 ${Math.round(elapsed / 1000)} 秒）`
          : `已 ${Math.round(elapsed / 1000)} 秒`
      } else {
        return s
      }
    } catch (e: any) {
      // 单次轮询失败不判死：后端正忙时 GET 也可能超时，下一轮继续
      lastErr = e?.message || String(e)
    }
    await new Promise((r) => setTimeout(r, 900))
  }
}
/**
 * 轮询后台导入，直到有结果（或超时）。
 *
 * 为什么要轮询而不是等那个 POST 响应：确认导入要下载源 jar + dex2jar 转换，
 * iOS 上（OpenJDK Zero 解释执行）一次 1~2 分钟很正常。同步等响应的话
 * WKWebView 的 fetch 会先断开，服务端写响应抛 Broken pipe，界面只能报
 * "导入失败"——而配置其实正在写（2026-11-24 真机实测）。
 *
 * 单次轮询失败不判死：后端正忙时 GET 也可能超时，下一轮继续。
 */
async function waitImportJob(): Promise<ConfigImportResult> {
  const started = Date.now()
  let lastErr = ''
  for (;;) {
    const elapsed = Date.now() - started
    // 真机上首次导入（dex2jar）实测能到 2~3 分钟，给足 10 分钟再判超时；
    // 超时也只提示"后台仍在跑"，绝不把还在干活的导入说成失败
    if (elapsed > 600_000) {
      throw new Error(
        `等了 ${Math.round(elapsed / 1000)} 秒还没结束（后台仍在跑，稍后看站点明细）${
          lastErr ? '：' + lastErr : ''
        }`,
      )
    }
    // 先查再等：Android/TV 上 dex2jvm 是空操作，导入毫秒级完成，
    // 先 sleep 一秒会让用户白等一下
    try {
      const s = await getImportJobState()
      lastErr = ''
      if (s.state === 'converting') {
        /*
         * 站点表已经写进去了（导入本身成功），只是源 jar 还在后台转。
         * 这一档要单独说清楚：用户能立刻用直连站/原生站，jar 站转完自动可用。
         */
        cfgMsg.value = `站点已导入；源 jar 后台转换中…已 ${Math.round(elapsed / 1000)} 秒（完成后自动可用）`
        bootMask.update(cfgMsg.value)
      } else if (s.pending || s.state === 'running') {
        // 后端报了阶段就用它（下载/转换/写入），比只报秒数更能说明"卡在哪"
        cfgMsg.value = s.phase
          ? `正在导入… ${s.phase}（已 ${Math.round(elapsed / 1000)} 秒）`
          : `正在导入…已 ${Math.round(elapsed / 1000)} 秒`
        bootMask.update(cfgMsg.value)
      } else {
        return s
      }
    } catch (e: any) {
      lastErr = e?.message || String(e)
    }
    await new Promise((r) => setTimeout(r, 900))
  }
}
/**
 * 后台导入期间挂全局数据遮罩。
 * 面板里仍有自己的进度文案；这里多一层"整页在等"的可见反馈，
 * 切到别的页面也能看到导入还在跑（文案随 waitImportJob 更新）。
 */
async function waitImportJobWithMask(): Promise<ConfigImportResult> {
  bootMask.showData('正在导入源包…')
  try {
    return await waitImportJob()
  } finally {
    bootMask.hideData()
  }
}
/** 第二步：确认写入。按面板当前所选策略执行（不是读取时那份）。 */
async function doImportConfig() {
  const url = cfgPreview.value?.url || cfgUrl.value.trim()
  if (!/^https?:\/\//i.test(url)) {
    cfgMsgOk.value = false
    cfgMsg.value = '请填 http(s) 开头的配置地址'
    return
  }
  // 按钮已经 disabled，这里再挡一次：回车/脚本路径不能绕过"数字已过期"
  if (cfgPlanStale.value) {
    cfgMsgOk.value = false
    cfgMsg.value = '切换策略后数字没重算，请重新点「读取」'
    return
  }
  cfgBusy.value = true
  cfgMsg.value = '正在导入…'
  try {
    const started = await importConfig(url, {
      mode: importMode.value,
      onConflict: importConflict.value,
      // 整份换 = 站点 / jar / 全局表 成套跟随；并入只追加站点，基础设施一律不动
      replaceSpider: importMode.value === 'replace',
      replaceTables: importMode.value === 'replace',
      background: true,
      gitAccel: getPrefs().gitAccel,
    })
    if (!started.ok) {
      cfgMsgOk.value = false
      cfgMsg.value = started.msg || '导入失败'
      return
    }
    // 新后端回 pending:true（后台线程在跑）；老后端直接给最终结果
    const r = started.pending ? await waitImportJobWithMask() : started
    if (!r.ok) {
      cfgMsgOk.value = false
      cfgMsg.value = r.msg || '导入失败'
      return
    }
    if (!r.imported) {
      cfgMsgOk.value = false
      cfgMsg.value = r.msg || '导入没有生效，请重试'
      return
    }
    cfgMsgOk.value = true
    // A4：切仓导入时记下仓名，摘要显示"来自「肥猫」"，不再甩一串 punycode
    cfgSummary.value = {
      sites: r.sites || 0,
      total: r.totalSites || 0,
      url,
      repoName: pendingRepoName.value || undefined,
    }
    cfgSkipped.value = r.skipped || []
    cfgHint.value = r.hint || ''
    cfgPending.value = r.pendingSites || []
    cfgJars.value = r.jars || []
    cfgPreview.value = null
    // 多仓：后端已把"当前仓/索引/仓列表"落盘，这里同步本地状态（「当前」标记）。
    // ★ 输入框保持索引地址：切仓只是从索引里挑一个，不是把源换成那个子仓
    //   （2026-12-04 用户报障：切完肥猫后"源连接变成肥猫、多仓识别消失"）。
    if (r.active) depotActive.value = r.active
    // 切仓换了源包，列表里其它仓的可用数是按旧源包算的，提醒一句
    if (depotEntries.value.length) {
      cfgMsg.value += '；列表里各仓的可用数按切换前的源包算的，点「重新探测」刷新'
    }
    pendingRepoName.value = ''
    // 导入的是别的单仓地址 → 后端把仓列表标成"已切走"，本地立刻收起来
    depotDetached.value = r.detached === true
    void loadDepotCache()
    void loadPackList()
    // 系统通知：导入几十秒，用户可能已经切走（2026-11-25 用户要求）
    cfgMsg.value = `已按「${cfgApplyLabel.value}」导入 ${r.sites}/${r.totalSites} 站${
      r.depot?.length ? `，另有 ${r.depot.length} 个多仓地址` : ''
    }`
    // 源 jar 下载失败时后端会保留旧 jar（导入本身不报错），这里把原因带出来，
    // 否则用户拿到「导入成功」却全站搜不到东西（2026-12-02 macOS 实测）。
    try {
      const h = await getHealth()
      if (h?.spiderError) {
        cfgMsgOk.value = false
        cfgMsg.value += `；源 jar 未更新（仍用旧 jar）：${h.spiderError}`
      } else if (h?.jarEncrypted) {
        /*
         * 加密 Guard 壳：**加密 ≠ 不可用**。
         * JVM 端有 unidbg 适配器（jvm/GuardShell），在 amd64 上模拟 ARM 壳；
         * 实测饭太硬/王二小的 .guard 都能解出明文 jar 并挂载。所以按 jars[].ok 分两档：
         *   · 解密失败 → 红字 + 真实错误（旧文案会误导成"设备架构不支持"）
         *   · 解密成功 → 正常色补一句"个别站点可能缺 Android 组件"
         */
        const jars = Array.isArray(h.jars) ? h.jars : []
        const bad = jars.find((j) => j?.encrypted && j?.ok === false)
        if (bad) {
          cfgMsgOk.value = false
          cfgMsg.value += `；加密 Guard 壳未装载：${bad.error || '解密失败'}`
        } else {
          cfgMsg.value += `；${h.jarEncrypted}`
        }
      }
    } catch {
      /* 健康检查失败不影响导入结果 */
    }
    // 出站体检后台跑（不阻塞导入结果展示）：结果出来在导入结果下面给出
    // "放行哪些端口"的提示。为什么不阻塞：jar 转换本身已经很慢，
    // 体检最坏 2~4 秒，挤在一起体验更差。
    cfgEgressHint.value = ''
    void runEgressAudit({ silent: true })
    // 导入后旧配置已进备份，「恢复上一次」按钮要立刻可用
    cfgBackup.value = r.backup || { exists: false }
    // 站点表变了：立刻刷新，否则用户看到的还是旧列表
    await storeOf().refreshSites()
    await storeOf().boot()
  } catch (e: any) {
    cfgMsgOk.value = false
    cfgMsg.value = e?.message || String(e)
  } finally {
    cfgBusy.value = false
  }
}

/**
 * 复位本域的模块级**弹层态**（SettingsView 卸载时调用）。
 *
 * 为什么需要：这些状态从父级 setup 搬进模块单例后就没再销毁过，而弹层是
 * Teleport to body —— 离开设置页再回来，站点明细 / 隐私源 / 源配置历史会
 * 自动重开，筛选与勾选也停在上一轮（基线是 per-mount，卸载即销毁）。
 *
 * 为什么复位点放在**卸载**而不是 initSourceState：SettingsView 的 setup 会按
 * `?privacy=1` 直接打开隐私源对话框（顶栏入口），父级 setup 早于子组件 setup，
 * 在 init 里复位会把刚被深链打开的弹层立刻关掉。
 *
 * 只复位"界面进度"类状态：cfgUrl / cfgPreview / depotEntries 是数据（重新进页会
 * 从后端回填），清掉反而让用户看不到自己的源配置。
 */
function resetSourceUiState() {
  showSites.value = false
  siteSel.clear()
  siteFilter.value = 'all'
  siteKeyword.value = ''
  sourceProbeDepth.value = 'sample'
  sourceDlgOpen.value = false
  sourceDlgTab.value = 'history'
  privacyOpen.value = false
  // 弹层/分区里的即时消息说的是"上一次操作"，重进还挂着会误导
  healthMsg.value = ''
  healthMsgOk.value = true
  cfgMsg.value = ''
  cfgMsgOk.value = true
}

/** 与 SourceConfigDialog 组件内部页签一致（不在 SFC 里导出，避免 script setup 限制） */
export type SourcePanelTab = 'history' | 'depot' | 'backup'

export {
  searchCacheStats, cacheTtlFields, policyCacheSec, onPolicyCacheChange, loadSearchCacheStats,
  sourceHealthMsg, resetSourceHealth, searchCacheMsg, clearSearchCacheNow,
  sourceBusy, sourceUpdate, sourceMsg, refreshBusy, runSourceCheck, applySourceUpdate, runRefreshSource, setSourceAutoCheck, ensureEgress,
  showSites, extCount, badCount, unsupportedCount, skippedCount, failedSkipCount, refreshPendingSites, toggleSites, closeSites, openSourceProbe, onSitesKey,
  siteFilter, siteKeyword, pendingSites, pendingFiltered, siteSel, siteFilterTabs, visibleSites, allVisibleSelected, selCount,
  toggleSel, toggleSelAll, clearSel, batchSetDisabled, disableAllVisible, probeSelected,
  sourceProbeDepth, sourceProbeTask, sourceProbing, sourceProbeMap, depthLabel, startSourceProbeTask, cancelSourceProbeTask, probeBadge, probeBadgeTip, stopSourceProbePoll, resumeSourceProbePoll, loadSourceProbeState,
  resetSourceUiState,
  healthBusy, removeSiteBusy, healthMsg, healthMsgOk, probing, loadHealthDetail, toggleSiteDisabled, removeSite, healthLabel, diagBadge, diagClass, healthClass, healthDetail, detailTip,
  privacyOpen, privacyBusy, openPrivacyDialog, toggleSitePrivacy, onPrivacyChanged,
  cfgUrl, onCfgUrlInput, cfgBusy, cfgReadPhase, cfgMsg, cfgMsgOk, cfgSkipped, cfgSummary, cfgHint, cfgPending, cfgJars,
  importMode, importConflict, conflictOptions, cfgPreview, mergeBlocked, cfgDiff, cfgPlanStale, conflictHint, cfgApplyLabel,
  packList, packBusy, packMsg, exportPack, exportBusy, exportMsg, exportOptions, loadPackList, removePack, doExport,
  depotEntries, depotBusy, depotMsg, depotElapsed, depotIndex, depotActive, depotStale, depotDetached, sameRepoUrl, probeDepot, importDepotEntry, depotAgo, depotDlgEntries,
  sourceDlgOpen, sourceDlgTab, historyEntries, historyBusy, cfgBackup, restoreBusy, openSourcePanel, removeHistoryEntry, pickImportHistory, backupFresh, restoreLastConfig, discardCfgBackup, loadCfgBackup, loadDepotCache,
  jsRuntime, filterAds, advBusy, advMsg, loadAdvanced, saveAdvanced,
  noiseInput, noiseMsg, noiseMode, noiseModeOptions, noiseCount, saveNoise, fillNoisePreset, clearNoise, loadNoise,
  pendingRepoName, depotProbedAt, historyRemoving, doPreviewImport, doImportConfig, stopDepotTimer,
}
