<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useCardCols } from '@/composables/useCardCols'
import { isDesktop } from '@/api'
import { parseCssLengthPx } from '@/utils/cssLength'
import { useAppStore } from '@/stores/app'
import type { Prefs } from '@/stores/prefs'
import HelpGuideDialog from '@/components/common/HelpGuideDialog.vue'
import NetdiskSection from '@/components/settings/NetdiskSection.vue'
import PluginSection from '@/components/settings/PluginSection.vue'
import LiveSection from '@/components/settings/LiveSection.vue'
import PlaySection from '@/components/settings/PlaySection.vue'
import DanmakuSection from '@/components/settings/DanmakuSection.vue'
import AppearanceSection from '@/components/settings/AppearanceSection.vue'
import DesktopSection from '@/components/settings/DesktopSection.vue'
import StorageSection from '@/components/settings/StorageSection.vue'
import SyncSection from '@/components/settings/SyncSection.vue'
import AiSection from '@/components/settings/AiSection.vue'
import NetSection from '@/components/settings/NetSection.vue'
import MaintSection from '@/components/settings/MaintSection.vue'
import ConnSection from '@/components/settings/ConnSection.vue'
import SourceSection from '@/components/settings/SourceSection.vue'
import AboutSection from '@/components/settings/AboutSection.vue'
import { prefs } from '@/components/settings/prefsState'
import { openExternal } from '@/components/settings/common'
import { refreshPlugins } from '@/components/settings/pluginState'
import { loadPolicy } from '@/components/settings/policyState'
import { syncApiUrlFromRuntime } from '@/components/settings/connState'
import { ensureEgress, loadSearchCacheStats, onSitesKey, privacyOpen, resetSourceUiState, stopDepotTimer, stopSourceProbePoll } from '@/components/settings/sourceState'
const store = useAppStore()
const router = useRouter()
const route = useRoute()
/**
 * 跟随全局偏好变更。
 *
 * 首次关闭弹层会写 `closeToTray`（隐藏/退出两种选择），此时设置页通常
 * 藏在托盘后面。不监听 `meow:prefs` 的话，重新显示后开关还停在旧值，
 * 看起来像"弹层的选择没生效"。
 */
function onPrefsChanged(e: Event) {
  const next = (e as CustomEvent<Prefs>).detail
  if (next) prefs.value = next
}
/**
 * 首页在本机实际会显示几列。
 * 设置项只是上限，窄屏会自动减少 —— 不把结果直接写出来，
 * 用户会以为设了 8 却只有 4 是坏了。
 */
const { cols: localCols, update: refreshCols } = useCardCols({
  max: () => prefs.value.homeCols,
})
watch(
  () => prefs.value.homeCols,
  () => refreshCols(),
)
const helpOpen = ref(false)
const helpTopic = ref('')
function openHelp(topic = '') {
  helpTopic.value = topic
  helpOpen.value = true
}
function openGuideDoc(url: string) {
  void openExternal(url, '教程地址')
}
watch(
  () => [route.query.help, route.query.topic] as const,
  ([help, topic]) => {
    if (help !== '1') return
    openHelp(typeof topic === 'string' ? topic : '')
    // 弹出后清掉参数：刷新/后退不会反复弹
    const q = { ...route.query }
    delete q.help
    delete q.topic
    void router.replace({ query: q })
  },
  { immediate: true },
)
const desktop = isDesktop()
watch(
  () => route.query.privacy,
  (v) => {
    if (v !== '1') return
    privacyOpen.value = true
    const q = { ...route.query }
    delete q.privacy
    void router.replace({ query: q })
  },
  { immediate: true },
)
let pluginTimer: number | undefined
onMounted(async () => {
  // 设置搜索索引：等首屏 DOM 落地后采一次（分区全部渲染，见 visitedSec）
  window.setTimeout(buildSetIndex, 300)
  await loadPolicy()
  if (!store.sites.length && !store.loading) store.boot()
  // 插件状态：首刷 + 每 3s 轮询（用户可能在别处手动启停）
  await refreshPlugins()
  if (desktop) {
    // 插件可能晚于页面就绪：把输入框对齐到真实在用的地址
    syncApiUrlFromRuntime()
    // 页面不可见时不打（PC 壳本地 IPC 也有成本，且没人看）
    pluginTimer = window.setInterval(() => {
      if (document.visibilityState === 'visible') void refreshPlugins()
    }, 3000)
  }
})
// ---------------------------------------------------------------- 左侧分区导航
//
// 布局参考「左栏固定 + 右侧区块滚动」：
//   - 左栏 position:sticky，页面滚动时它不动，只有内容区在走
//   - 点导航项 = 滚到对应 <section data-sec="...">
//   - 滚动时反查「哪个区块顶部越过视口 1/3 处」来高亮，比 IntersectionObserver
//     更稳：后者在快速滚动/长区块下会同时命中多个。
//
// 分区是静态的（不随插件安装变化），所以直接用常量表，不用从 DOM 里扫。
// PC 端多一个「本机插件」，用 desktop 过滤。
//
// ★ 这张表的顺序必须与模板里 <section> 的先后顺序完全一致：
//   onScrollSpy() 是按本表顺序逐项判断"顶部越过探针"的，顺序错了高亮会
//   停在错误的分区（表现为"滚到 WebDAV 那块，左边亮的却是离线缓存"）。
//   label 也必须与 <h2 class="set-title"> 一字不差 —— 同一个分区有两个名字时
//   用户会在左栏找不到它。tests/settings-nav-sync.test.ts 锁住这两条。
//
// ★ 9 个分区的划分依据是「用户想做什么」，不是「技术上属于哪个模块」。
//
// 2026-10-30 重构（用户原话「过于分散，让人摸不到头脑」）：原来 10 个区
// 混用了三种划分维度 —— 弹幕/播放/外观按界面区域、网络/离线缓存/WebDAV
// 按技术模块、数据与维护按动作性质，导致同一个任务横跨三个区。
// 最典型的是「某部剧搜不到」要找三处：网络(配置源) → 浏览与搜索(线程/缓存)
// → 数据与维护(重置源健康)。
//
// 现在每个区对应一个用户问题：
//   ① 连接    —— 连不上后端怎么办
//   ② 搜索与源 —— 搜不到/源不对怎么办
//   ③ 播放    —— 画面、连播、片头片尾
//   ④ 弹幕    —— 弹幕长什么样、从哪来
//   ⑤ 外观    —— 换皮肤 / 换列表密度
//   ⑥ 存储    —— 空间不够（离线缓存 + 观看记录）
//   ⑦ WebDAV  —— 多端同步
//   ⑧ AI      —— AI 配置
//   ⑨ 维护    —— 备份 / 日志 / 重置 / 远程调试
//   ⑩ 关于    —— 版本 / 版本历史 / 项目主页（不是维护动作，2026-12-02 单独成区）
const NAV_ITEMS = [
  { id: 'conn', label: '连接' },
  { id: 'plugin', label: '本机插件', desktopOnly: true },
  { id: 'source', label: '搜索与源' },
  { id: 'netdisk', label: '网盘账号' },
  { id: 'live', label: '直播源' },
  { id: 'play', label: '播放' },
  { id: 'danmaku', label: '弹幕' },
  { id: 'appearance', label: '外观' },
  // 托盘/关闭行为是"这个壳长什么样、怎么退出"，与外观同族；
  // 原来夹在「运行时」和「搜索与源」之间，把"换源"这条主路径打断了
  { id: 'desktop', label: '桌面端行为', desktopOnly: true },
  { id: 'storage', label: '存储' },
  { id: 'sync', label: 'WebDAV' },
  { id: 'ai', label: 'AI' },
  { id: 'net', label: '网络与加速' },
  { id: 'maint', label: '维护' },
  { id: 'about', label: '关于' },
] as const
const navItems = computed(() =>
  NAV_ITEMS.filter((i) => {
    if ('desktopOnly' in i && i.desktopOnly) return desktop
    // 原生壳才有（Tauri）；纯 Web 隐藏
    if ('nativeOnly' in i && i.nativeOnly) return desktop
    return true
  }),
)
const activeSec = ref<string>('conn')
/**
 * 分区呈现：**全部立即渲染**（2026-11-13 用户口径「完全放开即可，TV 也不要」）。
 *
 * 曾经做过"到过才挂内容"的懒挂载（3e0c185）：14 个分区只挂当前一块，其余用
 * `min-h-[20rem]` 空占位，滚到才长出来。理由是 TV 的 tv-nav 用几何最近邻选焦、
 * 「搜索与源」几百行列表会建几千节点，方向键变钝。
 *
 * 实测体验代价更大：一屏只暴露当前分区，下面全是空卡片（用户「远没有改之前
 * 有体验」，PC/窄屏/TV 一致），所以彻底放开、不再有任何占位。
 *
 * 将来若 TV 上方向键真被节点数拖慢，**应改 tv-nav 的候选集裁剪**（例如方向键
 * 只在当前分区内选焦），而不是再把内容藏起来——藏内容是对用户可见的退化。
 *
 * `visitedSec` 恒 true，模板里的 `<template v-if="visitedSec('x')">` 包裹层
 * 因此等价于直通；保留它只是为了让那次改动可以原地回滚，不持有任何状态。
 */
function visitedSec(_id: string): boolean {
  return true
}
/**
 * 遥控器最近一次停留的左侧导航项（分区 id）。
 *
 * <p>用途只有一个：让右侧内容按左键时**精确回到进入时的那一项**。
 * 纯几何选焦只能找"同一行最近的"，而导航项与右侧控件高度不对齐，
 * 实测会落到相邻项上；这里把落点固定成用户来时的导航项。
 *
 * <p>为什么与 activeSec 分开：用户可能只在导航里上下移动、还没按 OK
 * （activeSec 仍是旧分区），但右键已经能直接进入当前聚焦项的分区。
 * 此时左键该回的是"当前聚焦的那一项"，不是旧高亮项。
 */
const lastNavSec = ref<string>('conn')
/** 窄屏横向胶囊条：滚动页面时把激活项带进可视区 */
const chipsEl = ref<HTMLElement | null>(null)
/**
 * 页面滚动改变激活分区时，让胶囊条跟着横向滚。
 *
 * <p>用户反馈（2026-11-05）：「滚动时选中的胶囊在右侧出界」——
 * 胶囊条自己不会滚，页面往下滚到第 7、8 区时，选中项早就跑到屏幕外，
 * 用户不知道当前在哪一段，也没法点回去。
 *
 * <p>目标位置是**把激活项居中**（不是只让它露出来）：两侧都留出上下文，
 * 才能看出"前后还有别的分区"。用 scrollLeft 而不是 scrollIntoView ——
 * 后者在部分内核里会连带滚动竖向容器（把页面拽回去）。
 */
watch(activeSec, (id) => {
  const box = chipsEl.value
  if (!box || !box.clientWidth) return
  const el = box.querySelector<HTMLElement>(`[data-chip="${id}"]`)
  if (!el) return
  const target = el.offsetLeft - (box.clientWidth - el.offsetWidth) / 2
  box.scrollTo({ left: Math.max(0, target), behavior: 'smooth' })
})
/** 手动点击后短暂锁住滚动监听，避免平滑滚动过程中高亮来回跳 */
let navLock = 0
/**
 * 遥控器移焦点引起的滚动，在此刻之前不算"用户在浏览"。
 *
 * 与 {@link navLock} 分开：navLock 是"点击左导航后等滚动落定"，
 * 这个是"焦点移动时不要改高亮"。两者来源不同，合成一个会互相提前释放。
 */
let focusScrollIgnoreUntil = 0
/**
 * 滚动容器：
 *   宽屏 → 右侧内容 div（页面本身锁定高度，不滚）
 *   窄屏 → window（整页滚动）
 * 两个模式下 scroll 事件的目标不同，所以统一用 ref 判定。
 */
const contentRef = ref<HTMLElement | null>(null)
/**
 * 滚到指定分区。
 *
 * ★ behavior:'smooth' 在滚动容器上不可靠 —— 实测某些 Chromium/WebView2 环境里
 *   对非 window 的容器调用 scrollTo({behavior:'smooth'}) 会**静默忽略**，
 *   表现为「点了导航高亮变了、但内容区纹丝不动」。
 *   所以这里先发 smooth，再用 rAF 检查是否真的开始移动；没动就直接赋值兜底。
 */
function scrollContainerTo(c: HTMLElement, top: number) {
  const target = Math.max(0, top)
  const before = c.scrollTop
  try {
    c.scrollTo({ top: target, behavior: 'smooth' })
  } catch {
    c.scrollTop = target
    return
  }
  // 两帧后仍未移动 = smooth 被忽略，立即降级（不要等动画"结束"）
  requestAnimationFrame(() =>
    requestAnimationFrame(() => {
      if (Math.abs(c.scrollTop - before) < 1 && Math.abs(target - before) > 2) {
        c.scrollTop = target
      }
    }),
  )
}
/**
 * window 版的同一层兜底。
 *
 * ★ 别把 `scrollTo(smooth)` 和 `scrollIntoView(smooth)` 混为一谈：Android
 *   WebView 上前者正常（2026-11-13 设备实测 400ms 走了 285/300px），
 *   **后者带 smooth 会被整次丢弃**（调用命中目标元素、scrollY 位移 0；
 *   同元素去掉 smooth 立刻跳到 -6388px）。如果哪天 smooth 也被吞，这里补跳。
 */
function scrollWindowTo(top: number) {
  const target = Math.max(0, top)
  const before = window.scrollY
  try {
    window.scrollTo({ top: target, behavior: 'smooth' })
  } catch {
    window.scrollTo(0, target)
    return
  }
  requestAnimationFrame(() =>
    requestAnimationFrame(() => {
      if (Math.abs(window.scrollY - before) < 1 && Math.abs(target - before) > 2) {
        window.scrollTo(0, target)
      }
    }),
  )
}
/**
 * 点了导航之后，让目标分区「闪几下」。
 *
 * 为什么需要：滚动是平滑的，落到目标后 8 个分区的视觉重量几乎一样，
 * 眼睛要在密集的磁贴格里重新找一遍刚才点的是哪块。
 * 闪烁给一次明确的落点确认。
 *
 * ★ 为什么用 JS 逐个切 class 而不是 CSS animation：
 *   实测动画对象能注册（playState=running、duration 420ms），
 *   但 currentTime 恒为 0、计算样式不推进 —— 系统的
 *   `prefers-reduced-motion: reduce`（Windows 常见默认）会让时间轴停住。
 *   于是出现"animationName 读得到、画面却完全不动"的假象。
 *   改成定时切 class 后，动效偏好怎么设都有确定的反馈；
 *   同时也天然支持"重复点同一项能重新闪"。
 */
const FLASH_TIMES = 3
const FLASH_ON = 200
const FLASH_OFF = 160
let flashTimer: number | undefined
/** 当前正在闪的分区。切换目标时必须把它身上的类摘掉，见 flashSection。 */
let flashingEl: HTMLElement | null = null
/**
 * 停掉闪烁并清掉所有残留的 `is-flashing`。
 *
 * <p>★ 只清定时器是不够的。`tick` 是"亮→灭→亮→灭"交替，被
 * `clearTimeout` 打断时**停在哪一帧就永久停在哪一帧**——若停在 ON 帧，
 * 那个分区会一直亮着；用户紧接着点了另一个分区，就出现两个高亮框
 * （截图实测过：先点「网络」再点「远程调试」，两个框同时存在）。
 *
 * <p>兜底的 `querySelectorAll` 是防"记录丢失"：组件重渲染、
 * HMR、tick 内部抛异常都会让 `flashingEl` 指向已脱离文档的节点，
 * 那时只有按类名扫一遍才清得干净。
 */
function clearFlash() {
  if (flashTimer) {
    window.clearTimeout(flashTimer)
    flashTimer = undefined
  }
  if (flashingEl) {
    flashingEl.classList.remove('is-flashing')
    flashingEl = null
  }
  document
    .querySelectorAll<HTMLElement>('.is-flashing')
    .forEach((e) => e.classList.remove('is-flashing'))
}
function flashSection(el: HTMLElement) {
  clearFlash()
  flashingEl = el
  let n = 0
  const tick = () => {
    if (n >= FLASH_TIMES * 2) {
      el.classList.remove('is-flashing')
      flashTimer = undefined
      if (flashingEl === el) flashingEl = null
      return
    }
    // 偶数次亮、奇数次灭；最后一次灭完即停
    const on = n % 2 === 0
    el.classList.toggle('is-flashing', on)
    n++
    flashTimer = window.setTimeout(tick, on ? FLASH_ON : FLASH_OFF)
  }
  el.classList.remove('is-flashing')
  // 强制 reflow，保证从"灭"开始（连续点同一项时能重新闪）
  void el.offsetWidth
  tick()
}
/** 当前实际滚动位置：宽屏是右侧容器，窄屏是 window。 */
function currentScrollTop(): number {
  const c = contentRef.value
  if (c && c.scrollHeight > c.clientHeight + 1) return c.scrollTop
  return window.scrollY
}
// 从顶栏同步徽标点进来时带 ?sec=sync：等首屏渲染后再滚过去。
// 已在设置页时再点徽标不会重挂载组件（onMounted 不触发），所以再 watch 一次。
onMounted(() => {
  const sec = String(route.query.sec || '')
  if (sec) setTimeout(() => scrollToSec(sec), 350)
})
watch(
  () => route.query.sec,
  (sec) => {
    if (sec) setTimeout(() => scrollToSec(String(sec)), 350)
  },
)
/*
 * 设置搜索（2026-11-30，竖屏优化 #23）。
 *
 * 为什么要做：设置页 12 个分区、几十个开关，窄屏上"找某一项"只能滚 + 扫。
 * 大厂（iOS / B站 / 爱奇艺）设置页都有搜索，这是低频页面里唯一真实的效率问题。
 *
 * 为什么索引从 DOM 采集而不是手写清单：分区内容本来就全部渲染（visitedSec 恒 true），
 * 手写清单会和模板漂（改一个 label 忘同步就搜不到）；DOM 采集天然跟着实际渲染走。
 * 采集一次就缓存（页面存活期内结构不变）。
 */
interface SetHit {
  text: string
  secTitle: string
  secId: string
  el: HTMLElement
}
const setQuery = ref('')
const setIndex = ref<SetHit[]>([])
function buildSetIndex() {
  if (typeof document === 'undefined') return
  const out: SetHit[] = []
  const seen = new Set<string>()
  for (const card of Array.from(document.querySelectorAll<HTMLElement>('section.set-card'))) {
    const secId = card.dataset.sec || ''
    if (!secId) continue
    const secTitle = (card.querySelector('.set-title')?.textContent || '').trim()
    const nodes = card.querySelectorAll<HTMLElement>('.tile, label, button')
    for (const n of nodes) {
      /*
       * .tile 的内部是「名称 span + 值/单位 span + 动作按钮」，直接取 textContent
       * 会拼成「有结果缓存2 小时」「缓存配额GB」—— 实测用户看不出这一项叫什么。
       * 名称永远是第一个子元素（见模板里每个 .tile 的第一个 span）。
       */
      const first = n.classList.contains('tile') ? (n.firstElementChild as HTMLElement | null) : null
      const t = ((first ? first.textContent : n.textContent) || '').replace(/\s+/g, ' ').trim()
      // 太长的是整段说明，太短的是图标按钮，都不是"设置项名"
      if (t.length < 2 || t.length > 40) continue
      // .tile 里的动作按钮（清过期 / 全清）已包含在 tile 条目里，不单独成项。
      // 注意判父级而不是自身：TileSelect 的下拉按钮自己就带 .tile（closest 会命中自身），
      // 用它自己的 closet 判断会把整组下拉设置从索引里删掉（实测「有结果缓存」消失）。
      if (n.tagName === 'BUTTON' && n.parentElement && n.parentElement.closest('.tile')) continue
      const key = secId + '|' + t
      if (seen.has(key)) continue
      seen.add(key)
      out.push({ text: t, secTitle, secId, el: n })
    }
  }
  setIndex.value = out
}
/*
 * 查询时才重扫 DOM（每次输入都建一次）。
 *
 * 原来只在首次 focus / onMounted+300ms 建一次并缓存：设置页的 tile 是分批
 * 渲染的（策略/插件/直播源都要等接口回来），早建会漏掉晚渲染的项 ——
 * 实测搜「缓存」时「有结果缓存 / 空结果缓存 / 失败缓存」整组消失，
 * 正是它们由 TileSelect 在策略加载后才渲染。
 *
 * 用 watch 而不是 computed：computed 里写 setIndex 会造成递归依赖。
 */
const setHits = ref<SetHit[]>([])
/**
 * TV 就地输入的回车处理：只失焦，不做"提交"。
 *
 * <p>设置搜索是即时筛选（watch(setQuery) 实时出候选），没有提交动作；
 * 而 TV 上 input 聚焦 = 输入态（壳把方向键交给 WebView 走光标），不失焦
 * 就永远按不进候选列表。失焦后方向键恢复导航，↓ 直接进候选。
 *
 * <p>为什么不再用原生弹框（2026-12-02 用户点单）：这个框在页面顶部
 * （y≈96），输入法从底部推起根本遮不住它；弹框白多一次「确定」，
 * 还看不到页内实时候选。判据与全站输入框一致：上半屏就地、下半屏二弹。
 */
function onSetSearchEnter() {
  const el = document.activeElement as HTMLElement | null
  if (el && typeof el.blur === 'function') el.blur()
}
watch(setQuery, (q) => {
  const k = q.trim().toLowerCase()
  if (!k) {
    setHits.value = []
    return
  }
  buildSetIndex()
  setHits.value = setIndex.value
    .filter((h) => h.text.toLowerCase().includes(k) || h.secTitle.toLowerCase().includes(k))
    .slice(0, 10)
})
/** 点结果：滚到分区 → 滚到该项 → 闪一下高亮（不然滚过去了也不知道是哪一项） */
async function gotoSet(h: SetHit) {
  setQuery.value = ''
  await scrollToSec(h.secId)
  await nextTick()
  h.el.scrollIntoView({ block: 'center', behavior: 'smooth' })
  // 用 Tailwind 类闪一下（本文件没有 <style> 块，不为这一处专门加全局样式）
  h.el.classList.add('ring-2', 'ring-accent', 'rounded-lg')
  window.setTimeout(() => h.el.classList.remove('ring-2', 'ring-accent', 'rounded-lg'), 1800)
}
async function scrollToSec(id: string) {
  const el = document.querySelector<HTMLElement>(`section[data-sec="${id}"]`)
  if (!el) return
  activeSec.value = id
  lastNavSec.value = id
  // 所有分区都已挂载（不再懒挂载），只需等一帧让 DOM 稳定再算落点
  await nextTick()
  // 进"数据与维护"时刷新一次缓存统计：数字是文案的一部分，
  // 不刷新会一直显示上次打开时的旧值
  if (id === 'maint') void loadSearchCacheStats()
  // 出站体检：进「维护」才拉运行时画像（探活是用户手动点的）
  if (id === 'maint') void ensureEgress()
  // 直播源同理：点到这一栏才拉（见 ensureLives 的注释）
  /*
   * ★ 锁到落点稳定（2026-11-26 真机：点「9 AI」先到 9，随后高亮自己跳到 7）。
   *   跳转已改成瞬时滚动，但仍要覆盖 260ms 的二次校正；spy 在锁内不写高亮。
   */
  navLock = Date.now() + 1200
  // 立刻闪：目标是"确认落点"，早一点开始用户才不会觉得"点了没反应"
  flashSection(el)
  jumpToEl(el)
  // 校正结束后把高亮/选中钉回目标（防止 spy 抢写）
  for (const at of [350, 800]) {
    window.setTimeout(() => {
      if (Date.now() < navLock) {
        activeSec.value = id
        lastNavSec.value = id
      }
    }, at)
  }
}
/**
 * 跳到任意元素（分区内的子块也算）。
 *
 * ★ 容器分支必须用 getBoundingClientRect 求相对距离，不能用 offsetTop。
 *
 * 踩过的坑：容器的 offsetParent 是 body，容器内的 section 也把 body 当
 * offsetParent，所以 `el.offsetTop - c.offsetTop` 恒等于 0，公式退化成
 * `scrollTop - 8` —— 表现为「滚到底后点"连接"只回退几个像素」。
 *
 * 正确关系：目标在容器内容坐标里的位置
 *   = 当前容器滚动量 + (目标视口位置 - 容器视口位置)
 */
function jumpToEl(el: HTMLElement) {
  const offset = stickyTopOffset()
  /*
   * ★ 用**瞬时滚动**，不用 smooth（2026-11-26 真机：点胶囊滚动到一半又被
   *   改到别的分区）。原因有两个，都只在竖屏出现：
   *   1) 平滑滚动耗时会超过原来的滚动锁，spy 中途解锁改写高亮；
   *   2) 480ms 的二次校正会打断尚未结束的 smooth 动画，动画重新计时/被
   *      后面的布局变化顶掉，最后停在半路。
   *   瞬时滚动没有"进行中"状态，落点一次到位；随后的两帧/260ms 校正只做
   *   微量修正（顶栏/胶囊条高度、异步内容把目标推移）。
   */
  const apply = () => {
    const c = contentRef.value
    const useContainer = !!c && c.scrollHeight > c.clientHeight + 1
    if (useContainer) {
      const target =
        c.scrollTop + (el.getBoundingClientRect().top - c.getBoundingClientRect().top) - 8
      c.scrollTop = Math.max(0, target)
    } else {
      const want = el.getBoundingClientRect().top + window.scrollY - offset
      try {
        window.scrollTo({ top: Math.max(0, want), behavior: 'auto' as ScrollBehavior })
      } catch {
        window.scrollTo(0, Math.max(0, want))
      }
    }
  }
  apply()
  requestAnimationFrame(apply)
  window.setTimeout(apply, 260)
  /*
   * 再补两次：分区内容第一次挂载（visitedSec）会把上方分区撑高，
   * 目标被顶到胶囊下面。只到 260ms 时部分异步内容（统计/列表）还没渲染完，
   * 落点会偏；这两次只做位置校正，不重新闪框。
   */
  window.setTimeout(apply, 700)
  window.setTimeout(apply, 1200)
}
/**
 * 竖屏/窄屏跳转要让出的高度 = 顶栏 + 吸顶分区胶囊。
 *
 * <p>原来写死 72（只算了顶栏），竖屏下胶囊条吸在顶栏下沿还有 ~44px，
 * 目标分区标题就被压在胶囊下面，看起来"跳不准"；iPad 横屏走容器分支
 * 不受影响（用户实测横屏正确）。
 *
 * <p>★ 2026-11-26 再修：不要再拿「--header-h + 胶囊高度」相加。
 * 胶囊条自己有上下 padding，安全区也叠在顶栏里，两项相加量出来的下沿
 * 仍比实际低 —— 真机上标题还是被压住。直接取**实际遮挡元素的下沿**
 * （元素在视口里的 rect.bottom），滚到哪算哪，多一层都不漏。
 */
function stickyTopOffset(): number {
  const headerEl = document.querySelector<HTMLElement>('.app-header')
  const hr = headerEl?.getBoundingClientRect()
  const headerBottom =
    hr && hr.height > 0
      ? Math.max(0, hr.bottom)
      // rect 拿不到时的兜底：--header-h 是 "4rem" 这类长度，必须换算成 px，
      // 直接 parseFloat 会把 4rem 当 4px（calc 含 env() 时是 NaN），
      // 根字号越大偏得越多（桌面阶梯 16→18px）。换算失败回保守常量。
      : parseCssLengthPx(
          getComputedStyle(document.documentElement).getPropertyValue('--header-h'),
          parseFloat(getComputedStyle(document.documentElement).fontSize),
          56,
        )
  const nav = chipsEl.value
  let navBottom = 0
  if (nav && getComputedStyle(nav).display !== 'none') {
    const nr = nav.getBoundingClientRect()
    // 只在胶囊条已经吸到顶栏下方（或与顶栏重叠）时才算遮挡：
    // 页面在顶部时它在文档流里，bottom 同样是"它占到的位置"，不会多扣。
    if (nr.height > 0) navBottom = nr.bottom
  }
  return Math.max(headerBottom, navBottom) + 24
}
/**
 * 「去配置 / 去设置」这类跨区跳转 —— 跳到某个子块。
 *
 * ★ 不要用 `el.scrollIntoView({behavior:'smooth'})`：在 Android WebView 上
 *   **整次调用被丢弃**（2026-11-13 竖屏设备实测：调用命中了目标 section，
 *   scrollY 位移 0px；同元素去掉 smooth 立刻跳到目标位置）。竖屏走 window
 *   滚动 → 表现为「点了，页面纹丝不动」；横屏走右侧容器分支，看起来正常。
 *   跨区跳转一律走这套导航逻辑（容器/窗口判定 + 让出顶栏 + smooth 兜底 + 闪框）。
 */
async function gotoSelector(sel: string) {
  const el = document.querySelector<HTMLElement>(sel)
  if (!el) return
  const sec = el.closest<HTMLElement>('section[data-sec]')
  const id = sec?.dataset.sec
  if (id) {
    activeSec.value = id
    lastNavSec.value = id
  }
  await nextTick()
  navLock = Date.now() + 1200
  flashSection(el)
  jumpToEl(el)
}
// 滚到「直播源」时补拉：点导航由 scrollToSec 触发，纯滚动由这里补
watch(activeSec, (id) => {
  if (id === 'maint') void ensureEgress()
})
function onScrollSpy() {
  if (Date.now() < navLock) return
  const c = contentRef.value
  // 宽屏下容器被显式赋了 lg:h-full，clientHeight 一定 > 0 且自身可滚；
  // 窄屏（单列）容器高度由内容撑开，clientHeight 也 > 0 但不可滚 —— 靠
  // scrollHeight 判定更准。两者都不成立时退回 window。
  const useContainer = !!c && c.scrollHeight > c.clientHeight + 1
  const scrolled = useContainer ? c!.scrollTop : window.scrollY
  // 滚到最顶部时必须强制选中第一项 —— 否则第一个区块顶部在探针之下，
  // 而第二个区块可能恰好落在探针之上，出现"在顶部、高亮却是第二个"（实测踩过）。
  if (scrolled <= 8) {
    activeSec.value = navItems.value[0]?.id ?? 'conn'
    return
  }
  // 探针位置。
  //
  // ★ 两点都踩过，改动前先读完：
  // 1) 必须是**视口坐标**才能和 getBoundingClientRect().top 比。宽屏下滚动容器
  //    自身顶部不在 y=0（上面还有顶栏和内边距，实测偏下 80px），直接拿
  //    clientHeight/3 当坐标会让探针整体上移。
  // 2) 取 1/2 而不是 1/3。页面末尾两个分区（WebDAV 同步、数据与维护）加起来
  //    才占一屏，在探针 1/3 处它们的顶部永远推不到线上 —— 实测滚到底时
  //    WebDAV 顶部还差 3px，表现为「左边点了 WebDAV、滚动后高亮又跳回离线缓存」。
  const probe = useContainer
    ? c!.getBoundingClientRect().top + c!.clientHeight / 2
    : window.innerHeight / 2
  // 触底时强制选中最后一项 —— 与上面"顶部强制第一项"对称。
  // 末尾分区可能整体不足一屏高，探针法永远追不上它们（探针法只能判断
  // "顶部越过探针"，而最后一块的顶部还没到探针就已经滚不动了）。
  const maxScroll = useContainer
    ? c!.scrollHeight - c!.clientHeight
    : document.documentElement.scrollHeight - window.innerHeight
  if (maxScroll > 0 && scrolled >= maxScroll - 8) {
    activeSec.value = navItems.value[navItems.value.length - 1]?.id ?? 'maint'
    return
  }
  let current = navItems.value[0]?.id ?? 'conn'
  for (const item of navItems.value) {
    const el = document.querySelector<HTMLElement>(`section[data-sec="${item.id}"]`)
    if (!el) continue
    if (el.getBoundingClientRect().top <= probe) current = item.id
  }
  activeSec.value = current
}
onMounted(() => {
  // 容器滚动与整页滚动都直接挂在各自元素上：
  // 只挂 window 时，容器内滚动不会冒泡到 window（scroll 不冒泡），
  // 用 capture 虽然能收到，但事件 target 判断容易出错，直接挂更稳。
  const c = contentRef.value
  if (c) c.addEventListener('scroll', onScrollSpy, { passive: true })
  window.addEventListener('scroll', onScrollSpy, { passive: true })
  window.addEventListener('meow:prefs', onPrefsChanged)
  document.addEventListener('keydown', onSitesKey)
  nextTick(() => onScrollSpy())
})
onBeforeUnmount(() => {
  // 多仓探测计时同理：离页后别再空转
  stopDepotTimer()
  stopSourceProbePoll()
  // 弹层是 Teleport to body + 模块级单例：不复位的话再进设置页会自己重开
  // （站点明细 / 隐私源 / 源配置历史）。源探测任务本身**不**清：initSourceState()
  // 在重新挂载时把它接回来继续轮询并落库（见 sourceState.ts 的 resumeSourceProbePoll）。
  resetSourceUiState()
  window.removeEventListener('meow:prefs', onPrefsChanged)
  document.removeEventListener('keydown', onSitesKey)
  if (pluginTimer) window.clearInterval(pluginTimer)
  // 用 clearFlash 而不是只清定时器：离开页面时若正停在 ON 帧，
  // 残留的 is-flashing 会让下次进来那个分区莫名带一圈高亮
  clearFlash()
  window.removeEventListener('scroll', onScrollSpy)
  contentRef.value?.removeEventListener('scroll', onScrollSpy)
})
</script>
<template>
  <!--
    两栏布局（宽屏）：
      整个页面高度锁死为视口高度，**只有右侧内容区滚动**，左栏物理上不可能移动。
      之前的 sticky 方案在理论上不跟随滚动，但有两个实际观感问题：
        1. 首次滚动的瞬间它从 static 位置"吸附"到 top，有一次位移
        2. 左栏内容比视口高时会自己内部滚动，看起来像"栏在动"
      改成父级定高 + 子级 overflow 后，左栏彻底静止。
    窄屏（< lg）：不锁高度，整页滚动，导航变成顶部横向 chips。
    ★ 高度扣法必须把 py-4 算进去，否则左栏被裁。
    踩过（2026-10-30 投影仪 0.9.39 实测）：
      原来写 `lg:h-[calc(100vh-6rem)]` + `py-4` → 实测 wrap=612、aside=576，
      而 aside 内容需要 **597px**，「13 数据与维护」被裁掉半截。
      `6rem` 名义上是"顶栏 4rem + 上下留白 2rem"，但 `py-4` 的 2rem 是
      内边距，它已经吃掉了内容高度 —— 再在 calc 里扣一次等于扣两遍。
    现在：`100vh - 顶栏 - 上下 padding`，padding 用 2rem 与 py-4 对齐。
    `--header-h` 会随 TV 根字号放大（4rem → 72px），那是真实占位，必须扣。
  -->
    <!--
      高度 = **视口 - 顶栏**，不能再减 `2rem`：py-4 的上下 padding 已经算在
      border-box 高度里，多减一次会让容器比 main 矮 32px，横屏窄屏 393 高的
      视口底部固定空 48px（2026-11-17 用户报「设置页底部 padding 太大」）。
      ★ 不能用 h-full：main 的高度是 flex-1 拉伸出来的 auto，百分比高度
        不解析 → 容器塌成内容总高（实测 6335px，双栏变成长页）。
      ★ dvh 覆盖 vh：窄屏浏览器地址栏收起/展开时 vh 与可视高度不一致；
        老内核（TV WebView）不认识 dvh 时整条声明失效，自动落回上面那条 vh。
    -->
    <div
      class="mx-auto max-w-[1500px] px-4 py-4 max-sm:px-3 max-sm:py-3 wide:flex wide:h-[calc(100vh-var(--header-h))] wide:h-[calc(100dvh-var(--header-h))] wide:flex-col wide:overflow-hidden wide:px-6"
  >
    <!--
      窄屏：横向分区胶囊（2026-11-05 用户要求「滚动到上方时固定到顶部」）。
      ★ 必须放在**页面容器**的直接子级：sticky 的可粘范围被最近的块级祖先
        （这里是页面容器，高度=整页）限制。原来它嵌在 <aside> 里，而 aside
        在窄屏只有胶囊这一行高 —— sticky 的可粘范围等于自身高度，滚一下就没了。
      ★ 底色用 --color-header-veil + 背景模糊（并补 180% 饱和），与顶栏**同一层
        纱、同一档模糊**：吸顶后紧贴顶栏下沿，视觉上是一块连续面板（2026-12-02
        用户截图：原来 0.82 vs 0.76 的差在内容上显出一道分界线）。顶栏自己的
        border-b 在窄屏上也已摘掉（见 AppHeader）。
      ★ z-20 < 顶栏 z-30，滚动时不会盖住顶栏。
    -->
    <nav
      ref="chipsEl"
      data-sticky-top
      class="no-scrollbar sticky top-[var(--header-h)] z-20 -mx-4 flex gap-1.5 overflow-x-auto scroll-smooth border-b border-line/60 bg-[var(--color-header-veil)] px-4 pb-2 pt-1 backdrop-blur-xl backdrop-saturate-[180%] max-sm:-mx-3 max-sm:gap-2 max-sm:px-3 wide:hidden"
      aria-label="设置分区"
    >
      <button
        v-for="(i, idx) in navItems"
        :key="i.id"
        :data-chip="i.id"
        type="button"
        class="shrink-0 rounded-full border px-3 py-1.5 text-xs transition max-sm:px-3.5 max-sm:py-2"
        :class="
          activeSec === i.id
            ? 'border-accent bg-accent font-medium text-on-accent'
            : 'border-line bg-card text-ink'
        "
        @click="scrollToSec(i.id)"
      >
        <span class="mr-1 tabular-nums opacity-50">{{ idx + 1 }}</span>{{ i.label }}
      </button>
    </nav>
    <!--
      ★ -m-2 p-2 是给「跳转闪框」留的出血位（2026-11-26 真机：聚焦分区时
      圆环左右被裁）。overflow-x-hidden 会按 padding box 裁剪，卡片正好铺满
      内容宽度时，outline（offset 2 + 2px）整条落在裁剪区外。负 margin +
      等量 padding 让盒子的裁剪边界外扩 8px，内容宽度与位置都不变。
    -->
    <div
      class="-m-2 flex min-w-0 flex-col gap-4 overflow-x-hidden p-2 max-sm:mt-3 wide:grid wide:min-h-0 wide:flex-1 wide:grid-cols-[200px_minmax(0,1fr)] wide:grid-rows-[auto_minmax(0,1fr)] wide:gap-6"
    >
      <!--
        设置搜索（2026-11-30，竖屏 #23）：跨两栏放在最上面。
        索引从实际渲染的 DOM 采（分区全部挂载，见 visitedSec），点结果 →
      -->
      <div class="relative wide:col-span-2">
        <div class="flex items-center gap-2 rounded-xl border border-line bg-card-sunken px-3 py-2">
          <!--
            「? 指南」：设置搜索行左侧的常驻帮助入口（2026-12-10 用户点单）。
            button 会被 tv-nav 收录；搜索输入框仍在它右侧，方向键左右可达。
          -->
          <button
            type="button"
            class="flex shrink-0 items-center gap-1 rounded-full bg-field px-2.5 py-1.5 text-xs text-ink-2 transition hover:bg-card-hover hover:text-ink"
            title="帮助与指南"
            aria-label="帮助与指南"
            @click="openHelp()"
          >
            <svg
              class="h-4 w-4 shrink-0"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              stroke-width="2"
              aria-hidden="true"
            >
              <circle cx="12" cy="12" r="9" />
              <path d="M9.5 9a2.5 2.5 0 0 1 4.86.83c0 1.67-2.36 2.17-2.36 3.67" />
              <path d="M12 17h.01" />
            </svg>
            <span>指南</span>
          </button>
          <span class="h-5 w-px shrink-0 bg-line" aria-hidden="true" />
          <svg class="h-4 w-4 shrink-0 text-ink-3" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
            <circle cx="11" cy="11" r="7" />
            <path d="m20 20-3.5-3.5" />
          </svg>
          <!--
            TV 也渲染真 input（2026-12-02 用户点单）。
            这个框在页面顶部（y≈96），输入法从底部推起遮不到它，按全站判据
            应该就地输入；之前 TV 上渲染成按钮 + 原生弹框，多一步「确定」，
            还看不到页内实时候选。
            落到这一行（loose 兜底）。：tv-nav 只 click 不抢；click 走 tvInlineInput
            （就地聚焦 + 原生补一次 showIme）。
          -->
          <input
            v-model="setQuery"
            type="text"
            class="w-full rounded-full bg-transparent text-sm text-ink outline-none placeholder:text-ink-3"
            placeholder="搜索设置项（如 缓存 / 主题 / 弹幕）"
            aria-label="搜索设置项"
            @focus="buildSetIndex"
            @keyup.enter="onSetSearchEnter"
            @keydown.esc="setQuery = ''"
          />
          <button
            v-if="setQuery"
            type="button"
            class="shrink-0 rounded px-1 text-ink-3 transition hover:text-ink"
            aria-label="清空搜索"
            @click="setQuery = ''"
          >
            ✕
          </button>
        </div>
        <div
          v-if="setQuery && setHits.length"
          class="absolute inset-x-0 top-full z-40 mt-1 max-h-72 overflow-y-auto rounded-xl border border-line bg-elevated p-1.5 shadow-2xl"
        >
          <button
            v-for="h in setHits"
            :key="h.secId + h.text"
            type="button"
            class="flex w-full items-center gap-2 rounded-lg px-3 py-2 text-left text-sm transition hover:bg-card-hover"
            @click="gotoSet(h)"
          >
            <span class="min-w-0 flex-1 truncate text-ink">{{ h.text }}</span>
            <span class="shrink-0 text-[11px] text-ink-3">{{ h.secTitle }}</span>
          </button>
        </div>
        <p v-else-if="setQuery" class="mt-1 px-1 text-[11px] text-ink-3">没有匹配的设置项</p>
      </div>
      <!-- ── 左侧导航（宽屏时定高不滚） ── -->
      <!--
        没有它时，右栏滚到底再按 ↓ 会走"跨滚动区兜底"落进左栏，
        左栏滚到底也会掉进右栏 —— 用户要的是「两栏各自上下，跨栏只能按左右键」。
        右栏同理标 settings-content。
      -->
      <aside
        class="wide:h-full wide:min-h-0 wide:overflow-y-auto"
        aria-label="设置分区导航"
      >
        <!-- 宽屏：竖向列表。
             底色用 card-sunken（与右侧分区卡同一套）：浅色下是实心白，
             深色下比磁贴更淡，视觉上"侧栏是一块面板"而不是一层灰雾 -->
        <!--：返回键/菜单键要"把焦点送回这里"的锚点。
          见 handleTvBackHere / handleTvMenuHere。
        -->
        <nav
          class="hidden flex-col rounded-xl border border-line bg-card-sunken p-2 wide:flex"
          aria-label="设置分区"
        >
          <div class="mb-1.5 flex items-center justify-between px-2">
            <span class="text-[11px] font-medium tracking-wide text-ink-2">本页导航</span>
            <button
              type="button"
              class="rounded px-1 py-0.5 text-[11px] text-ink-3 transition hover:text-accent focus-visible:outline focus-visible:outline-2 focus-visible:outline-accent/60"
              @click="scrollToSec(navItems[0].id)"
            >
              置顶
            </button>
          </div>
          <div class="flex flex-col gap-px">
            <!--
              ★ 项高要压住，否则 TV 上最后一项被裁。
              实测（2026-10-30 投影仪 720px 视口 / 根字号 18px）：
              14 项 × 41px = 597px，而 aside 只有 576px →
              「13 数据与维护」被裁掉半截（虽然能滚，但 TV 没有滚动条提示，
              用户以为内容丢了）。
              减到 py-1(8px 总) 后每项约 35px × 14 = 490px，装得下。
              TV 用方向键 + 焦点框定位，不需要鼠标级热区。
            -->
            <button
              v-for="(i, idx) in navItems"
              :key="i.id"
              :id="'set-nav-' + i.id"
              type="button"
              class="group relative flex items-center gap-2.5 rounded-lg px-2.5 py-1 text-left transition-colors focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-accent/60"
              :class="
                activeSec === i.id
                  ? 'bg-white/[0.08] text-ink'
                  : 'text-ink-2 hover:bg-white/[0.04] hover:text-ink'
              "
              :aria-current="activeSec === i.id ? 'true' : undefined"
              @click="scrollToSec(i.id)"
            >
              <!-- 序号：给 8 个分区块一个可数的锚点，扫读时不必逐字读标题 -->
              <span
                class="w-4 shrink-0 text-[10px] tabular-nums transition-colors"
                :class="activeSec === i.id ? 'text-accent' : 'text-ink-3 group-hover:text-ink-2'"
              >
                {{ String(idx + 1).padStart(2, '0') }}
              </span>
              <span class="truncate text-[13px]" :class="activeSec === i.id ? 'font-medium' : ''">
                {{ i.label }}
              </span>
              <!-- 激活指示条 -->
              <span
                v-if="activeSec === i.id"
                class="absolute -left-2 top-1/2 h-4 w-[2px] -translate-y-1/2 rounded-r-full bg-accent"
              />
            </button>
          </div>
        </nav>
      </aside>
      <!-- ── 右侧内容：宽屏下这里才是唯一的滚动容器 ── -->
      <!--
        ★ 左右内边距必须对称（pl-1 + pr-1）。闪烁框是 outline + 2px offset，
        画在卡片盒子**外面**（约 4px）。滚动容器 overflow-y:auto 会把超出
        内容盒的部分裁掉：原来只有 pr-1，右边放得下、左边 padding 是 0，
        于是「左边那一竖被切掉，另外三边正常」。
        实测：card.left=248 与 scroller.left=248 完全重合，间隙 0px。
        2026-12-04：竖向同理 —— 分区高亮 outline 向外扩 4px，首/尾分区
        滚到头时上下被裁；容器加 py-1（4px）让位，环的形态保持原样。
      -->
      <div
        ref="contentRef"
        class="flex min-w-0 flex-col gap-3 py-1 wide:-ml-1 wide:h-full wide:min-h-0 wide:overflow-y-auto wide:px-1"
      >
    <!-- ══════════ 连接 ══════════ -->

    <!-- ══════════ 连接 ══════════ -->
    <section data-sec="conn" data-testid="settings-conn" class="set-card shrink-0">
      <template v-if="visitedSec('conn')">
      <ConnSection>
        <template #title><h2 class="set-title">连接</h2></template>
      </ConnSection>
      </template>
      </section>
    <!-- ══════════ 本机插件（仅桌面端）══════════ -->
    <section
      v-if="desktop"
      data-sec="plugin" data-testid="settings-plugin"
      class="set-card shrink-0"
    >
      <template v-if="visitedSec('plugin')">
      <PluginSection>
        <template #title><h2 class="set-title">本机插件</h2></template>
      </PluginSection>
      </template>
      </section>
    <!-- ══════════ 搜索与源 ══════════
      ★ 这一区在 2026-10-30 重构时合并了三处：
        · 「网络」区的配置源 + JS 运行时（它们与 DNS 无关，决定"有哪些源、怎么执行"）
        · 「浏览与搜索」区的列数/搜索线程/缓存三档
        · 「数据与维护」区的重置源健康 + 清空搜索缓存
      合并依据是用户问题：「某部剧搜不到」原来要找三个区，现在都在这里。
    -->
    <section data-sec="source" data-testid="settings-source" class="set-card shrink-0">
      <template v-if="visitedSec('source')">
      <SourceSection
        :goto-selector="gotoSelector"
        :open-help="openHelp"
      >
        <template #title><h2 class="set-title">搜索与源</h2></template>
      </SourceSection>
      </template>
      </section>
    <!-- ══════════ 网盘账号 ══════════ -->
    <section data-sec="netdisk" data-testid="settings-netdisk" class="set-card shrink-0">
      <template v-if="visitedSec('netdisk')">
      <NetdiskSection>
        <template #title><h2 class="set-title">网盘账号</h2></template>
      </NetdiskSection>
      </template>
      </section>
    <!-- ══════════ 直播源 ══════════ -->
    <section data-sec="live" data-testid="settings-live" class="set-card shrink-0">
      <template v-if="visitedSec('live')">
      <LiveSection :active-sec="activeSec">
        <template #title><h2 class="set-title">直播源</h2></template>
      </LiveSection>
      </template>
      </section>
    <!-- ══════════ 播放 ══════════ -->
    <section data-sec="play" data-testid="settings-play" class="set-card shrink-0">
      <template v-if="visitedSec('play')">
      <PlaySection>
        <template #title><h2 class="set-title">播放</h2></template>
      </PlaySection>
      </template>
      </section>
    <!-- ══════════ 弹幕 ══════════ -->
    <section data-sec="danmaku" data-testid="settings-danmaku" class="set-card shrink-0">
      <template v-if="visitedSec('danmaku')">
      <DanmakuSection>
        <template #title><h2 class="set-title">弹幕</h2></template>
      </DanmakuSection>
      </template>
      </section>
    <!-- ══════════ 外观 ══════════ -->
    <section data-sec="appearance" data-testid="settings-appearance" class="set-card shrink-0">
      <template v-if="visitedSec('appearance')">
      <AppearanceSection>
        <template #title><h2 class="set-title">外观</h2></template>
      </AppearanceSection>
      </template>
      </section>
    <!-- ══════════ 桌面端行为（仅 PC）══════════ -->
    <section v-if="desktop" data-sec="desktop" data-testid="settings-desktop" class="set-card shrink-0">
      <template v-if="visitedSec('desktop')">
      <DesktopSection>
        <template #title><h2 class="set-title">桌面端行为</h2></template>
      </DesktopSection>
      </template>
      </section>
    <!-- 旧版「播放与显示」已拆成 播放 / 弹幕 / 搜索与源 三块，此注释保留以免误合回 -->
    <!-- ══════════ 存储 ══════════
      ★ 2026-10-30 重构：原「离线缓存」区改名「存储」，WebDAV 与 DNS 各自独立出去
      （用户要求拆开：存储、WebDAV、维护各管一件事）。
      历史记录条数从原「浏览与搜索」搬来 —— 它是"留多久"，属于存储不属搜索。
    -->
    <section data-sec="storage" data-testid="settings-storage" class="set-card shrink-0">
      <template v-if="visitedSec('storage')">
      <StorageSection>
        <template #title><h2 class="set-title">存储</h2></template>
      </StorageSection>
      </template>
      </section>
    <!-- ══════════ WebDAV ══════════ -->
    <section data-sec="sync" data-testid="settings-sync" class="set-card shrink-0">
      <template v-if="visitedSec('sync')">
      <SyncSection>
        <template #title><h2 class="set-title">WebDAV</h2></template>
      </SyncSection>
      </template>
      </section>
    <!-- ══════════ AI ══════════ -->
    <section data-sec="ai" data-testid="settings-ai" class="set-card flex shrink-0 flex-col">
      <template v-if="visitedSec('ai')">
      <AiSection>
        <template #title><h2 class="set-title">AI</h2></template>
      </AiSection>
      </template>
      </section>
    <!-- ══════════ 网络与加速 ══════════ -->
    <section data-sec="net" data-testid="settings-net" class="set-card shrink-0">
      <template v-if="visitedSec('net')">
      <NetSection>
        <template #title><h2 class="set-title">网络与加速</h2></template>
      </NetSection>
      </template>
      </section>
    <!-- ══════════ 维护 ══════════ -->
    <section data-sec="maint" data-testid="settings-maint" class="set-card flex shrink-0 flex-col">
      <template v-if="visitedSec('maint')">
      <MaintSection>
        <template #title><h2 class="set-title">维护</h2></template>
      </MaintSection>
      </template>
      </section>
      <!-- ══════════ 关于 ══════════
        2026-12-02 用户口径：从「维护」里拆出来单独成区。
        关于不改任何数据，不属于维护动作；找版本/项目主页不该翻到维护区。 -->
      <section data-sec="about" data-testid="settings-about" class="set-card shrink-0">
        <template v-if="visitedSec('about')">
        <AboutSection>
          <template #title><h2 class="set-title">关于</h2></template>
        </AboutSection>
        </template>
      </section>
      </div><!-- /右侧内容 -->
    </div><!-- /两栏网格 -->
    <!-- 帮助与指南：搜索行左侧 / ?help=1 深链（首页空态、转码错误）共用 -->
    <HelpGuideDialog
      :open="helpOpen"
      :initial-topic="helpTopic"
      @close="helpOpen = false"
      @open-doc="openGuideDoc"
    />
  </div>
</template>
