<script setup lang="ts">
import { onMounted, onBeforeUnmount, computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAppStore } from '@/stores/app'
import { getPrefs } from '@/stores/prefs'
import {
  installThemeWatcher,
  setForceDark,
  wallpaperSrc,
  type Wallpaper,
} from '@/stores/theme'
import AppHeader from '@/components/layout/AppHeader.vue'
import DesktopTopChrome from '@/components/layout/DesktopTopChrome.vue'
import ResizeHandles from '@/components/layout/ResizeHandles.vue'
import NarrowTabBar from '@/components/layout/NarrowTabBar.vue'
import AiPanel from '@/components/ai/AiPanel.vue'
import { isLightWallpaper } from '@/stores/wallpapers'
import TrayHintDialog from '@/components/common/TrayHintDialog.vue'
import ConfirmDialog from '@/components/common/ConfirmDialog.vue'
import { confirmDialog, settleDialog } from '@/composables/useConfirm'
import { holdNetFailures, isDesktop, probeBackend, tauriInvoke } from '@/api'
import BackendOfflineCard from '@/components/common/BackendOfflineCard.vue'
import PodcastPlayer from '@/components/player/PodcastPlayer.vue'
import { createBackendRecovery } from '@/composables/useBackendRecovery'
import { maybeAutoCache } from '@/stores/autoCache'

const store = useAppStore()
const route = useRoute()
const router = useRouter()
const desktop = isDesktop()

/**
 * 外观：主题风格 + 背景图。
 *
 * 主题走 `html[data-style]`（见 tokens.css / stores/theme.ts），这里只管背景。
 * 背景是 fixed 铺满的一层，位于内容之下；播放页会自己盖一层 bg-black，
 * 所以不用特殊处理。
 */
const prefs = ref(getPrefs())
let offTheme: (() => void) | undefined

/**
 * 首次关闭提示。
 *
 * Rust 在首次 CloseRequested 里 `window.eval('window.__meowTrayHint?.()')`，
 * 与现有 `window.__meowTool`（AI 工具桥）同一套路：壳只调全局函数，
 * 具体 UI 留在前端，避免 Rust 里拼 HTML。
 */
const trayHintOpen = ref(false)

function showTrayHint() {
  trayHintOpen.value = true
}

const bgSrc = computed(() => {
  const p = prefs.value
  return p.wallpaper ? wallpaperSrc(p.wallpaper) : ''
})

/**
 * 遮罩（scrim）。
 *
 * ★ 语义已从「压暗」改成「壁纸可见度」（prefs.wallpaperOpacity）：
 *   可见度越高，卡片越透，壁纸越清楚。
 *   旧字段 wallpaperDim 的换算在 prefs.getPrefs 里（1 - d）。
 *
 * ★ 遮罩不能跟着可见度一起变淡到 0。
 *   实测：wallpaper 是暗色照片时，卡片放到 0.64 alpha 后
 *   提示文字的对比度跌到 1.98:1（AA 要求 4.5）。
 *   原因不是卡片太透，而是**卡片背后是原图，明暗不均**——
 *   同一段文字落在亮区可读、落在暗区就糊。
 *   所以遮罩保留一个下限，把壁纸先压成"均匀的基调"，
 *   卡片透出来的是基调而不是细节。可见度只调卡片 alpha，两者分工。
 *
 * ★ 2026-10-31：按**壁纸自身明暗**分档，不能只看当前主题。
 *   原来浅色主题一律用 55%~82% 的白纱（理由是"暗壁纸会让黑字失去依靠"）。
 *   但新增的浅色壁纸（YAVG 224–247）本身就比底色还亮，再盖 68% 白纱
 *   等于把图糊成纯色 —— 实测把「淡彩山水」盖成了 #f4f6fa 一片。
 *   现在：壁纸是浅色的 → 蒙层只压 8%~26%（防高光刺眼即可）；
 *   壁纸是深色但主题是浅色的 → 仍用原来那档厚纱。
 */
const lightWallpaper = computed(() => isLightWallpaper(prefs.value.wallpaper))
/**
 * 当前主题底色的 RGB 三元组（如 `244, 246, 250`）。
 *
 * 为什么用 ref + 事件而不是在 computed 里直接读：`getComputedStyle` 不是
 * 响应式的，主题切换时 computed 不会重算，会拿着旧主题的底色去蒙新主题。
 * 由 `meow:theme` 事件驱动刷新（与 lightMode 同一时机）。
 */
const veilRgb = ref('0, 0, 0')
function syncVeil() {
  const hex = getComputedStyle(document.documentElement)
    .getPropertyValue('--color-base')
    .trim()
  let h = hex.replace('#', '')
  if (h.length === 3) h = h[0] + h[0] + h[1] + h[1] + h[2] + h[2]
  if (h.length !== 6) {
    veilRgb.value = '0, 0, 0'
    return
  }
  const r = parseInt(h.slice(0, 2), 16)
  const g = parseInt(h.slice(2, 4), 16)
  const b = parseInt(h.slice(4, 6), 16)
  veilRgb.value = `${r}, ${g}, ${b}`
}

const scrim = computed(() => {
  if (!lightMode.value) {
    // 深色主题：可见度 0~1 → 遮罩 0.78~0.46（收窄区间，保证下限）
    const k = 0.78 - prefs.value.wallpaperOpacity * 0.32
    return `rgba(0, 0, 0, ${k.toFixed(3)})`
  }
  /*
   * ★ 2026-10-31：这里原来写 `color-mix(in oklab, var(--color-base) N%, transparent)`，
   *   实测算出的 background-color 是 rgba(0,0,0,0) —— **完全透明**，
   *   于是"浅色主题 + 深色壁纸"下壁纸一点没被压，整页卡片标题看不清。
   *   与 .app-header 是同一个根因：color-mix 内联 var() 在这条链路上拿不到
   *   正确值。改用主题实测底色 + rgba() 直接拼 alpha。
   */
  const veil = veilRgb.value
  if (lightWallpaper.value) {
    // 浅色壁纸 + 浅色主题：26%~8%，几乎不盖，让图完整透出来
    const a = (26 - prefs.value.wallpaperOpacity * 18) / 100
    return `rgba(${veil}, ${a.toFixed(3)})`
  }
  // 浅色主题 + 深色壁纸：保持原来的厚纱（55%~82%），否则黑字没依靠
  const a = (82 - prefs.value.wallpaperOpacity * 27) / 100
  return `rgba(${veil}, ${a.toFixed(3)})`
})

const blurPx = computed(() => `${prefs.value.wallpaperBlur}px`)

/**
 * 当前是否浅色（响应式）。
 *
 * 浅色主题下，同一个压暗值会让页面显得"灰蒙蒙压在彩图上"——
 * 因为浅色 UI 的卡片是黑玻璃，本来就靠底色反差。所以浅色时
 * 压暗减半，让背景更像"壁纸"而不是"蒙了一层灰"。
 */
const lightMode = ref(false)
function syncLightMode() {
  lightMode.value = document.documentElement.getAttribute('data-mode') === 'light'
  // 主题底色跟着变，scrim 必须重算（getComputedStyle 不是响应式的）
  syncVeil()
}
/** applyTheme 切完会派发，浅色/深色的 scrim 取向靠它纠正 */
window.addEventListener('meow:theme', syncLightMode)

/**
 * 后端恢复调度器（2026-11-30）。
 *
 * 旧实现把「每 5 秒 store.boot()」写死在这里，且只在有地址时启用——结果是
 * 无地址的 TV 零配置失败后无人再试、有地址时每轮重试又把 error 清空导致卡片
 * 闪烁。现在所有判定（形态、退避、原生拉活、静默探活）都收敛在 composable
 * 里，App 只负责接线与渲染。
 */
const recovery = createBackendRecovery(store)

/**
 * 把「是否有壁纸」+「可见度档位」同步到 <html>。
 *
 * 这不是给这个组件用的 —— 是给 tokens.css 里的覆盖规则用的：
 * 有壁纸时半透明玻璃要按下限转成不透明面板，可见度再决定透多少。
 *
 * 可见度是连续值（0~1），但 CSS 侧只认 4 档（data-wp 0..3）——
 * 改根元素自定义属性不会让已渲染元素的 background-color 重算
 * （见 stores/theme.ts 顶部那段实测），只有属性/选择器变化才会。
 */
function wpLevel(v: number): string {
  if (v < 0.25) return '0'
  if (v < 0.5) return '1'
  if (v < 0.75) return '2'
  return '3'
}

function syncWallpaperAttr(on: boolean) {
  const root = document.documentElement
  root.setAttribute('data-wallpaper', on ? '1' : '0')
  root.setAttribute('data-wp', wpLevel(prefs.value.wallpaperOpacity))
}

onMounted(async () => {
  // 内核网络进程被回收时（图片全碎 + 按钮无反应）弹恢复横幅
  window.addEventListener('meow:net-unhealthy', onNetUnhealthy)
  // 切后台回前台：给挂起恢复的请求失败一个宽限期，别误报「后端连接中断」
  document.addEventListener('visibilitychange', onAppVisibility)
  // 首次关闭提示：壳只负责 eval 这个全局函数，弹层在本组件里
  if (desktop) {
    ;(window as unknown as { __meowTrayHint?: () => void }).__meowTrayHint = showTrayHint
  }
  // 主题：先应用一次（防闪烁脚本已在 head 里做过，这里兜住 SPA 内跳转
  // 与「恢复默认设置」这类批量写入），再挂监听
  offTheme = installThemeWatcher()
  syncLightMode()
  syncWallpaperAttr(!!bgSrc.value)
  /*
   * 首屏启动由调度器接管：TV 零配置 gateway 必须先起（旧实现写在本文件里，
   * 且失败后不再重试）。它会按形态决定「先 bootstrap 再 boot」还是直接 boot。
   */
  try {
    await recovery.start()
  } finally {
    /*
     * 通知页面层品牌开屏（bootMask）可以撤了。
     * 放在 finally：boot 失败也要撤层，把错误交给页面自己展示，不能一直盖着。
     * 150ms 内就绪时 bootMask 会直接取消，不显示（快就是最好的体验）。
     */
    window.dispatchEvent(new CustomEvent('meow:boot-ready'))
  }
  // 全屏状态：真全屏有标准事件，伪全屏靠 LiveView 广播（见 syncFullscreen）
  syncFullscreen()
  document.addEventListener('fullscreenchange', syncFullscreen)
  window.addEventListener('meow:pseudofs', onPseudoFs)
  window.addEventListener('meow:toast', onToast)
  // 追剧自动下载：启动就绪后延迟跑一次（不抢首屏；冷却内不会重复，默认关时直接返回）
  scheduleAutoCache()
})

/**
 * 追剧自动下载的启动触发。
 *
 * <p>放到 requestIdleCallback / 定时器里，避免刚起后台就发一串源站请求抢首屏带宽。
 * `maybeAutoCache` 内部还会判全局开关与 6 小时冷却，所以这里不用再判。
 */
function scheduleAutoCache() {
  const run = () => {
    void maybeAutoCache()
  }
  const ric = (window as unknown as { requestIdleCallback?: (cb: () => void, o?: { timeout: number }) => void })
    .requestIdleCallback
  if (typeof ric === 'function') ric(run, { timeout: 8000 })
  else window.setTimeout(run, 5000)
}

/** 全局轻提示：自动下载完成等后台结果在这里冒一下，几秒后自隐。 */
const toastText = ref('')
let toastTimer: number | undefined
function onToast(e: Event) {
  const text = (e as CustomEvent<{ text?: string }>).detail?.text || ''
  if (!text) return
  toastText.value = text
  if (toastTimer !== undefined) window.clearTimeout(toastTimer)
  toastTimer = window.setTimeout(() => (toastText.value = ''), 6000)
}

// 设置页改完外观会派发 meow:prefs，这里同步到本地 ref 触发重渲染
function onPrefsChanged() {
  prefs.value = getPrefs()
  syncLightMode()
  syncWallpaperAttr(!!bgSrc.value)
}
window.addEventListener('meow:prefs', onPrefsChanged)

onBeforeUnmount(() => {
  window.removeEventListener('meow:net-unhealthy', onNetUnhealthy)
  document.removeEventListener('visibilitychange', onAppVisibility)
  window.removeEventListener('meow:toast', onToast)
  if (toastTimer !== undefined) window.clearTimeout(toastTimer)
  if (netShowTimer !== undefined) window.clearTimeout(netShowTimer)
  stopNetProbe()
  // 只清自己挂的钩子，避免覆盖别的会话/组件设置的函数
  const w = window as unknown as { __meowTrayHint?: () => void }
  if (desktop && w.__meowTrayHint === showTrayHint) w.__meowTrayHint = undefined
  recovery.stop()
  offTheme?.()
  window.removeEventListener('meow:prefs', onPrefsChanged)
  window.removeEventListener('meow:theme', syncLightMode)
  document.removeEventListener('fullscreenchange', syncFullscreen)
  window.removeEventListener('meow:pseudofs', onPseudoFs)
})

const isPlay = computed(() => route.name === 'play' || route.name === 'extPlay')
/** 直播页：与播放页同构的路由级满屏页面（顶栏不渲染、底栏不显示） */
const isLive = computed(() => route.name === 'live')

/*
 * 全屏播放 / 直播页强制暗色：底色是视频画面，浅色主题的浅面板压上去就是白斑。
 * watch 默认 pre-flush，在渲染前改 data-mode，不会闪一下浅色。
 */
watch(
  [isPlay, isLive],
  ([p, l]) => setForceDark(p || l),
  { immediate: true },
)

/**
 * 窄屏底部标签栏（首页 / 直播 / AI / 设置 / 我的）。
 *
 * <p>只有播放页不显示：那是整屏点播画面，底栏会盖住进度条与控制栏。
 * 直播页保留底栏 —— 它是一级入口，藏掉的话"直播"这格永远不亮，
 * 用户也回不到其它入口；直播自己的控制栏与频道面板用 --tabbar-clear 让位。
 * <p>只在 <640px 出现（组件内部 CSS 控制），桌面/电视不受影响。
 */
const showTabBar = computed(() => !isPlay.value)

/**
 * 是否有元素处于全屏（真全屏或伪全屏）。
 *
 * AI 悬浮按钮在伪全屏时必须一并隐藏：直播页的伪全屏是 z-50，低于 FAB 的
 * z-[60]，不藏就会被压在上面（docs/47 §3.1）。真全屏时浏览器只渲染全屏
 * 元素及其后代，FAB 自然不可见，所以两种都统一按"别显示"处理。
 */
const pseudoFsActive = ref(false)
const inFullscreen = ref(false)

function syncFullscreen() {
  inFullscreen.value = !!document.fullscreenElement || pseudoFsActive.value
}

function onPseudoFs(e: Event) {
  pseudoFsActive.value = !!(e as CustomEvent).detail
  syncFullscreen()
}

/**
 * 启动中（替代大红卡片）的轻提示。
 *
 * <p>由 store.phase 驱动：TV 原生 bootstrap / PC 插件等待 / 各端启动宽限
 * 都落成 `starting`，只有它结束仍不通才显示离线卡。
 */
const showStartupTip = computed(() => {
  if (isPlay.value) return false
  if (store.phase !== 'starting' && store.phase !== 'boot') return false
  return route.name === 'home' || !route.name
})

/**
 * 内核网络进程被系统回收 / 端内网关短暂断连。
 *
 * <p>症状成对出现：**所有图片突然全碎**（连本地静态图都裂）+ **按钮点了没反应**
 * （fetch 全失败，但页面还在、SPA 路由照走）。两种情况都会命中：
 * ① WKWebView 的网络进程被系统杀掉；② iOS 端内网关（JVM）在后台恢复、看门狗重绑。
 * 二者都表现为「没有 HTTP 响应」，前端分不出来，所以文案不写具体成因。
 *
 * <p>★ 2026-11-25 用户反馈：横幅压在顶栏上、背景只有 5.5% 白，文字和底下的
 * 搜索栏/胶囊叠在一起看不清。这里改成**不透明面板 + 顶栏下方独立占位**：
 * 横幅出现在 AppHeader 之后（不是盖在它上面），滚动时 sticky 在顶栏下沿。
 *
 * <p>★ 只有「重载」不是恢复路径：网关自愈（看门狗 2 秒内重绑）后横幅必须自己消失，
 * 否则用户看到的就是「设置页明明已连接，顶部还在报后端挂了」。
 */
const netBroken = ref(false)
let netShowTimer: number | undefined
let netProbeTimer: number | undefined

/** 轻量探活：与恢复调度器共用同一判据（响应体必须是 ok，防 302/SPA 兜底假阳性） */
async function netHealthOk(): Promise<boolean> {
  return (await probeBackend()).ok
}

function stopNetProbe() {
  if (netProbeTimer !== undefined) {
    window.clearTimeout(netProbeTimer)
    netProbeTimer = undefined
  }
}

/** 横幅出现后每 2 秒探一次；通了立刻收起（不再要求用户点重载）。 */
async function probeNetRecovered() {
  netProbeTimer = undefined
  if (!netBroken.value) return
  if (await netHealthOk()) {
    netBroken.value = false
    return
  }
  if (netBroken.value) netProbeTimer = window.setTimeout(probeNetRecovered, 2000)
}

function onNetUnhealthy() {
  if (netBroken.value || netShowTimer !== undefined) return
  // 先压 1.5 秒再确认：看门狗重绑通常 1~2 秒完成，别让一次瞬时抖动弹「后端挂了」。
  netShowTimer = window.setTimeout(async () => {
    netShowTimer = undefined
    if (await netHealthOk()) return
    netBroken.value = true
    netProbeTimer = window.setTimeout(probeNetRecovered, 2000)
  }, 1500)
}

function dismissNetBroken() {
  netBroken.value = false
  stopNetProbe()
}

/**
 * 回前台（2026-11-25 用户报「切后台几分钟回来弹后端连接中断」）。
 *
 * iOS/窄屏切后台会被挂起：Java 网关线程停、WebView 请求全断。回前台最初的
 * 几笔请求必然失败，但那不是后端挂了 —— 先给 4 秒宽限不计数；横幅如果已经
 * 弹出来，立刻探活一次，通了直接收起（不等 2 秒轮询）。
 */
function onAppVisibility() {
  if (document.visibilityState !== 'visible') return
  holdNetFailures(4000)
  // 回到前台补一次追剧自动下载（冷却内不会重复；默认关时直接返回）
  void maybeAutoCache()
  if (!netBroken.value) return
  void netHealthOk().then((ok) => {
    if (ok) netBroken.value = false
  })
}

function reloadPage() {
  location.reload()
}

/** 横幅位置：有顶栏时贴着顶栏下沿；播放/直播页没有顶栏，让开刘海。 */
const netBannerStyle = computed(() => {
  const fullscreen = isPlay.value || isLive.value
  return {
    top: fullscreen
      ? 'calc(env(safe-area-inset-top) + 0.5rem)'
      : 'calc(var(--header-h) + 0.5rem)',
    marginTop: fullscreen
      ? 'calc(env(safe-area-inset-top) + 0.5rem)'
      : '0.5rem',
    // bg-card 只有 5.5% 白，压在内容上等于没有底（用户 2026-11-25 截图）。
    background: 'var(--color-elevated)',
  }
})

/**
 * 是否显示「后端未连接」主卡。
 *
 * 只在**首页**且已经确认离线（`phase === 'offline'`）时显示。其他页面
 * （设置/历史/搜索）必须能正常进入——用户去设置页就是为了修，如果卡片把路由
 * 顶掉，按钮看起来就是坏的。设置页自己有状态区，不需要这层提示。
 */
const showOfflineCard = computed(() => {
  if (isPlay.value) return false
  // 只有首页（以及没有 name 的兜底路由）才让卡片占位
  if (route.name !== 'home' && route.name) return false
  return store.phase === 'offline'
})

/**
 * 网络恢复横幅与首页大卡**互斥**：首页已经有本卡时再叠一条横幅，就是
 * 2026-11-30 截图里"一个页面三张贴纸"的观感。设置页有自己的连接状态，也不叠。
 */
const showNetBanner = computed(
  () =>
    netBroken.value &&
    !showOfflineCard.value &&
    !showStartupTip.value &&
    route.name !== 'settings',
)

/** 跳设置页指定分区（`SettingsView` 已支持 `?sec=`）；用 push 让用户能返回 */
function goSettings(sec?: string) {
  void router.push({ name: 'settings', query: sec ? { sec } : undefined })
}

/**
 * 离线卡按钮 → 恢复动作。
 *
 * 为什么由这里分派而不是卡片自己调：动作需要组件外的东西（router / 恢复
 * 调度器 / iOS 桥），卡片只负责"长什么样、该点哪个"。
 */
function onOfflineAction(action: string) {
  switch (action) {
    case 'retry':
      void recovery.retryNow()
      break
    case 'install':
    case 'plugin':
      goSettings('plugin')
      break
    case 'settings-conn':
      goSettings('conn')
      break
    case 'reload':
      reloadPage()
      break
  }
}

/*
 * 投屏接收：别的设备投到本机时自动打开接收页。
 *
 * 只在用户开过投屏面板后启用（`meow.cast.receiver=1`），不默认监听；
 * 会话/令牌都在接收端后端，这里只负责"看到 pending 会话就进页面"。
 */
/*
 * 投屏接收页：轮询是否有待接的会话，有就自动打开接收页。
 */
let castPollTimer: number | undefined
onMounted(() => {
  castPollTimer = window.setInterval(async () => {
    if (localStorage.getItem('meow.cast.receiver') !== '1') return
    if (route.name === 'extPlay') return
    const { receiverPending } = await import('@/api/library')
    const p = await receiverPending()
    if (!p?.sessionId || !p.media?.url || p.state === 'idle') return
    void router.push({
      name: 'extPlay',
      query: {
        sessionId: p.sessionId,
        url: p.media.url,
        title: p.media.title || '投屏播放',
        danmakuUrl: p.media.danmakuUrl || '',
        episodes: p.media.episodes ? JSON.stringify(p.media.episodes) : '',
        episodeIndex: String(p.media.episodeIndex ?? 0),
        originUrl: p.media.originUrl || '',
        position: String(p.position || 0),
      },
    })
  }, 4000)
})
onBeforeUnmount(() => {
  if (castPollTimer) window.clearInterval(castPollTimer)
})

/**
 * PC 快捷键（B5，2026-11-18）。
 *
 * - Ctrl/Cmd+F：去搜索页。**只在 Tauri 壳生效** —— 浏览器页面上这是
 *   浏览器的「页内查找」，拦截会破坏原生功能。
 * - F11：窗口全屏（自绘标题栏后没有系统菜单入口）。
 * - Ctrl/Cmd+0：WebView2 缩放复位。
 * - Esc：返回上一页。输入框内、有 dialog、播放/直播页、首页都不处理。
 */
let stopDesktopShortcuts: (() => void) | undefined
onMounted(() => {
  if (!desktop) return
  const onKey = (e: KeyboardEvent) => {
    const t = e.target as HTMLElement | null
    const inField =
      !!t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.isContentEditable)
    const mod = e.ctrlKey || e.metaKey

    if (mod && !e.shiftKey && !e.altKey && (e.key === 'f' || e.key === 'F')) {
      if (inField) return
      e.preventDefault()
      if (route.name !== 'search') void router.push({ name: 'search' })
      return
    }
    if (mod && !e.shiftKey && !e.altKey && e.key === '0') {
      e.preventDefault()
      tauriInvoke('desktop_window_reset_zoom').catch(() => {})
      return
    }
    if (e.key === 'F11') {
      e.preventDefault()
      tauriInvoke('desktop_window_toggle_fullscreen').catch(() => {})
      return
    }
    if (e.key === 'Escape' && !mod && !e.altKey) {
      if (inField) return
      // 弹框自己处理 Esc；这里再关一次会连页面一起退掉
      if (document.querySelector('[role="dialog"]')) return
      if (isPlay.value || isLive.value) return
      if (route.name === 'home') return
      e.preventDefault()
      router.back()
    }
  }
  window.addEventListener('keydown', onKey)
  stopDesktopShortcuts = () => window.removeEventListener('keydown', onKey)
})
onBeforeUnmount(() => stopDesktopShortcuts?.())
</script>

<template>
  <!--
    背景层：fixed 铺满，z-0，在内容之下。

    ★ 根容器**不能有不透明底色**。之前这里写死 bg-base，把 z-0 的背景层
      整块盖住了（实测：背景层尺寸/层级都对，就是看不见）。
      没有背景图时改由 body 的 --color-base 托底（tokens.css 里已有），
      所以不需要在这个容器上再铺一次。

    ★ 不能改成 -z-10：负 z 子层会画到父级背景之后，同样看不见。

    ★ 有壁纸时整站的「面」会换一套值（tokens.css 的
      `html[data-wallpaper='1']` 覆盖块）：玻璃层转不透明，
      正文不再直接压在图片上。这里只需要挂上 data 属性 + 这层 scrim。
  -->
  <div class="relative flex min-h-full flex-col">
    <div
      v-if="bgSrc"
      class="pointer-events-none fixed inset-0 z-0 bg-cover bg-center bg-no-repeat"
      :style="{ backgroundImage: `url(${bgSrc})`, filter: `blur(${blurPx})` }"
      aria-hidden="true"
    >
      <div class="absolute inset-0" :style="{ background: scrim }" />
    </div>

    <!--
      直播页与播放页同构：路由级满屏页面，顶栏不渲染。
      ★ 原来直播靠 pseudoFsActive 动态藏顶栏 —— 那是在给"页面里嵌预览播放器
        再切全屏"的错误结构打补丁，而且投影仪 Chrome 66 上这条链路死过
        （toggleAttribute 是 Chrome 69+ API）。现在直播页本身就像 /play 一样
        生下来就是满屏播放器，不存在"切全屏后顶栏还在"这个问题。
    -->
    <!-- B4：无边框窗口的缩放热区（仅 Tauri 壳） -->
    <ResizeHandles v-if="desktop" />
    <!-- 播放/直播页没有 AppHeader：给一个隐形拖拽条 + 悬停红黄绿 -->
    <DesktopTopChrome v-if="desktop && (isPlay || isLive)" />

    <AppHeader v-if="!isPlay && !isLive" class="relative z-20" />

    <!--
      内核网络进程被回收 / 端内网关短暂断连的恢复横幅。

      ★ 2026-11-25 从 Teleport 改成「顶栏后的流内元素」：
        原来 fixed 盖在顶栏上，bg-card 只有 5.5% 白，文字和搜索栏/胶囊叠在一起。
        现在它自己占一行（不压任何内容），滚动时 sticky 在顶栏下沿。
      ★ 「重载」不是唯一恢复路径：探活通了会自动收起（见 netBannerStyle 上方注释）。
    -->
    <div
      v-if="showNetBanner"
      class="sticky z-[200] mx-2 flex items-center gap-2.5 rounded-xl border border-hot/40 px-3 py-2.5 text-ink shadow-2"
      :style="netBannerStyle"
      role="status"
      aria-live="polite"
    >
      <span class="grid h-7 w-7 shrink-0 place-items-center rounded-full bg-hot/15 text-hot">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" class="h-4 w-4">
          <path d="M12 8v5" stroke-linecap="round" />
          <circle cx="12" cy="16.5" r="0.6" fill="currentColor" stroke="none" />
          <path d="M10.3 3.9 2.6 17.1A2 2 0 0 0 4.3 20h15.4a2 2 0 0 0 1.7-2.9L13.7 3.9a2 2 0 0 0-3.4 0Z" />
        </svg>
      </span>
      <div class="min-w-0 flex-1 leading-tight">
        <div class="text-[13px] font-semibold">后端连接中断</div>
        <div class="mt-0.5 text-[11px] text-ink-3">正在自动重连，恢复后本条自动消失</div>
      </div>
      <button
        class="shrink-0 rounded-md bg-accent px-3 py-1.5 text-[12px] font-medium text-on-accent"
        @click="reloadPage()"
      >
        重载
      </button>
      <button
        class="shrink-0 rounded-md px-2 py-1.5 text-[12px] text-ink-3"
        @click="dismissNetBroken()"
      >
        忽略
      </button>
    </div>

    <!--
      AI 悬浮入口（docs/47 §三）。放在 App 级别而不是各页面：
      三端同一份，页面不用各自挂。播放页内部会自己隐藏（那里有四块浮层
      在抢位，再放一个只会互相遮挡），伪全屏时也隐藏。

      /ai 独立页同样要隐藏：那一页自己渲染了 inline 模式的同一组件，
      不藏就会同时出现"浮层 + 页面主体"两份对话。
    -->
    <AiPanel :hidden="inFullscreen || route.name === 'ai'" />

    <!-- 首次点 X 的一次性提示：Rust 的 window.__meowTrayHint 打开它 -->
    <TrayHintDialog v-if="trayHintOpen" @close="trayHintOpen = false" />

    <main
      class="relative z-10 flex-1"
      :class="showTabBar ? 'has-tabbar' : ''"
    >
      <!--
        后端离线提示只在「首页 + 确实没数据」这个组合下占据主区域。
        
        之前的写法是 <div v-if="store.error"> … <main v-else>，导致 error 为真时
        RouterView 整个不渲染 —— 点「设置」URL 变了但页面还是这块红框，
        用户会以为按钮坏了。路由是应用的骨架，不能被状态提示替换掉。
      -->
      <!--
        桌面端启动宽限期：后端还在 bind，只给一条轻提示。
        实测冷启动 ~0.7 秒，但插件 autostart 与首轮 ping 有竞态；
        这段时间弹「后端未连接」大红卡片会让人以为坏了（2026-11-09）。
      -->
      <div v-if="showStartupTip" class="mx-auto mt-16 max-w-md text-center">
        <div class="mx-auto h-6 w-6 animate-spin rounded-full border-2 border-white/20 border-t-accent" />
        <p class="mt-3 text-sm text-ink-3">正在启动后端…</p>
      </div>

      <!-- 唯一的首页离线出口：标题/诊断/按钮都由 provider 决定（见组件注释） -->
      <BackendOfflineCard
        v-if="showOfflineCard"
        :plugin-installed="store.pluginInstalled"
        @action="onOfflineAction"
      />

      <!-- 路由始终渲染：设置/历史/搜索等页面在无后端时也要能进 -->
      <!--
        key 的选择直接决定"切集会不会重建页面"。

        原来用 `route.fullPath`：任何 query 变化（换集、换线路、搜索改词）
        都会把整个页面组件销毁重建。播放页的后果最严重 ——
        `<video>` 元素被销毁 → **全屏状态丢失**，于是"看完一集自动下一集
        时退出全屏"（PC 端实测）。页面重建还会让封面闪一下、进度条归零重来。

        改用 `route.path`：同一路由下只变 query 时组件复用，
        PlayView 内部已经有 `watch(route.fullPath)` 重新解析 id/ep 并 load()，
        所以换集逻辑照常走，只是不再重建 DOM。

        跨路由（首页↔详情↔播放）仍然重建，这是对的 —— 那些是不同页面。
      -->
      <RouterView v-slot="{ Component }">
        <!--
          ext-play 是个"无状态接收页"：换会话时 query 会整组换掉，key 必须带
          fullPath 才会重建。只按 path 的话组件被复用，sessionId/url/title
          还是上一场的，连投会一直播旧片（实测）。
        -->
        <component
          :is="Component"
          :key="route.name === 'extPlay' ? route.fullPath : route.path"
          class="page-fade"
        />
      </RouterView>
    </main>

    <!-- 窄屏底部一级入口（首页 / AI / 设置）。桌面与电视不显示，见组件内 CSS。 -->
    <NarrowTabBar v-if="showTabBar" />

    <!-- 播客常驻播放器：切页不中断，mini 条只在播客 Tab 显示（见 stores/podcast.ts） -->
    <PodcastPlayer :mini-visible="route.name === 'podcast'" />

    <!-- 全局确认 / 提示弹框：替代原生 confirm/alert（见 composables/useConfirm.ts） -->
    <ConfirmDialog />

    <!-- 全局轻提示：自动下载完成等后台结果冒一下，几秒自隐（事件 meow:toast） -->
    <div
      v-if="toastText"
      class="pointer-events-none fixed inset-x-0 bottom-24 z-[300] flex justify-center px-4"
    >
      <div
        class="pointer-events-auto max-w-[80vw] rounded-full border border-line px-4 py-2 text-[13px] text-ink shadow-2"
        :style="{ background: 'var(--color-elevated)' }"
        role="status"
        aria-live="polite"
      >
        {{ toastText }}
      </div>
    </div>
  </div>
</template>
