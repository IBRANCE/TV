<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { useReducedMotion } from '@/composables/useReducedMotion'
import { useAiEntry } from '@/composables/useAiEntry'
import { useAppStore } from '@/stores/app'
import { listVisibleHistory, refreshHistoryPrivacyFilter } from '@/stores/history'
import { listFavorites } from '@/stores/favorites'
import { pendingUpdateCount } from '@/stores/favUpdates'
import { getWebdav } from '@/stores/prefs'
import { getSyncStatus, onSyncStatus, type SyncStatus } from '@/stores/sync'
import { beginWindowDrag, toggleMaximizeOnDblClick } from '@/composables/useWindowDrag'
import { isDesktopShell } from '@/compat/shell'
import SitePickerDialog from '@/components/common/SitePickerDialog.vue'
import WindowControls from './WindowControls.vue'

/** 红黄绿只在 Tauri 壳渲染 */
const desktopShell = isDesktopShell()

const store = useAppStore()
const router = useRouter()
const route = useRoute()
const showSites = ref(false)
/** 窄屏「更多」菜单；宽屏被 sm:hidden 藏起来，状态留着无害 */
const showMore = ref(false)
/** AI 一级入口：只在用户配好模型时显示（判据见 composables/useAiEntry） */
const aiEntryVisible = useAiEntry()

/**
 * 品牌 logo：默认用「扫光动图」，`prefers-reduced-motion: reduce` 退回静态图。
 *
 * 动图由 `client/brand/build-logo-anim.py` 从 `logo-64.png` 生成（先跑
 * `brand/build-icons.mjs`）。用 WebP 而不是 CSS 扫光，是为了让桌面壳与浏览器
 * 拿到同一份资产；代价是动图不受 CSS 的 reduced-motion 规则约束，所以这里显式换源
 * （见 `useReducedMotion`）。
 */
const baseUrl = import.meta.env.BASE_URL
const reduceMotion = useReducedMotion()
const logoSrc = computed(() => `${baseUrl}${reduceMotion.value ? 'icon-192.png' : 'logo-anim.webp'}`)

/**
 * 滚动边缘（iOS 行为，2026-12-02）：hairline 只在内容滚进顶栏后出现，
 * 回到顶部即隐 —— 不再用一条永久的 1px 线把顶栏和内容切开。
 * rAF 节流；路由切换后补评一次（各页滚动位置不同）。
 */
const scrolled = ref(false)
let edgeRaf = 0
function evalEdge() {
  if (edgeRaf) return
  edgeRaf = requestAnimationFrame(() => {
    edgeRaf = 0
    scrolled.value = window.scrollY > 4
  })
}
onMounted(() => window.addEventListener('scroll', evalEdge, { passive: true }))
onBeforeUnmount(() => {
  window.removeEventListener('scroll', evalEdge)
  if (edgeRaf) cancelAnimationFrame(edgeRaf)
})
watch(
  () => route.path,
  () => nextTick(evalEdge),
)

// 顶栏角标也只数可见历史；锁定态的隐藏名单由后端按本地 site key 筛一次
onMounted(() => {
  void store.refreshPrivacy().then(() => refreshHistoryPrivacyFilter(store.privacy))
})
watch(
  () => store.privacy,
  () => {
    void refreshHistoryPrivacyFilter(store.privacy)
  },
)

/**
 * 顶栏「…」里的「刷新首页」。
 *
 * 窄屏上首页只有下拉刷新，滚到半截时够不到 —— 这里补一个随时可达的入口。
 * 走事件而不是改 store：刷新是页面自己的事，顶栏不该知道 HomeView 的加载逻辑。
 */
function refreshHome() {
  showMore.value = false
  window.dispatchEvent(new Event('tv:refresh-home'))
}

/**
 * 顶栏的「搜索框」（所有端）。
 *
 * <p>形态上是一个输入框样式的按钮，但**不是真 input**：点它就是直接去搜索页
 * （那里有输入框、范围切换、最近搜索和聚合进度）。2026-11-17 用户要求
 * 「顶栏不应该在这里输入」——原来 ≥640 是真 input（回车提交），窄屏横屏
 * 也落进那档变成在顶栏打字；现在统一成跳转。
 *
 * <p>用 `<button>` 而不是只读 input 的原因：input 会先聚焦、弹一次键盘，
 * 然后才跳页 —— 用户看到的是"键盘闪一下又换页面"。
 */
function goSearch() {
  if (route.name === 'search') return
  router.push({ name: 'search' })
}

/** 搜索页自带搜索框 + 范围切换，顶栏不再重复显示 */
const isSearchPage = computed(() => route.name === 'search')

/** 每次路由变化都重算，看完片返回时角标能立刻更新 */
const historyCount = computed(() => {
  // 依赖 route.fullPath 才会在导航后重新求值
  void route.fullPath
  return listVisibleHistory(store.privacy).length
})

/** 同 historyCount：收藏也可能在详情页改完后回到别的页面 */
const favoriteCount = computed(() => {
  void route.fullPath
  return listFavorites().length
})

/**
 * 收藏里有几部出了新集数（顶栏红点）。
 *
 * <p>★ 性能判据（用户明确要求"不影响性能再加"）：
 * `pendingUpdateCount()` 只读 `favUpdates` 的**模块级缓存**（见该文件的
 * `cache` 变量），不碰 localStorage、不发请求、不解析 JSON。
 * 它挂在 `route.fullPath` 上 → 每次导航算一次 → O(1)。
 *
 * <p>为什么不复用 `favoriteCount` 那套 `listFavorites()`：那个每次导航都
 * JSON.parse 一遍 localStorage 并且排序（收藏上限 500 条）。这里不碰它。
 */
const favoriteUpdates = ref(pendingUpdateCount())

/** 检查结果变了（收藏页检查完 / 标记已读）→ 角标跟着变 */
function onFavUpdatesChanged() {
  favoriteUpdates.value = pendingUpdateCount()
}

// ---------------------------------------------------------------- 同步状态

const syncStatus = ref<SyncStatus>(getSyncStatus())
/** 开关状态也要响应式，否则切换「启用」后顶栏不更新 */
const syncEnabled = ref(getWebdav().enabled)
let offSync: (() => void) | undefined

function onWebdavChange() {
  syncEnabled.value = getWebdav().enabled
}

/**
 * 顶栏的同步提示。
 *
 * 只在开启同步后出现：同步中 / 失败 时显示，
 * 成功时短暂提示，空闲时不占位置。
 */
const syncHint = computed(() => {
  if (!syncEnabled.value) return null
  const s = syncStatus.value
  if (s.state === 'syncing') return { text: '同步中', cls: 'bg-card text-ink-2', title: '正在上传到 WebDAV' }
  if (s.state === 'error')
    return { text: '同步失败', cls: 'bg-hot/15 text-hot', title: s.message || '同步失败' }
  if (s.state === 'ok')
    return { text: '已同步', cls: 'bg-ok/12 text-ok', title: s.message || '已同步' }
  return null
})

/**
 * 点同步徽标 → 设置页 WebDAV 区。
 *
 * 徽标只有 title 能看完整原因，而 TV 遥控器没有 hover；给一个可点的落点，
 * 窄屏上也能点（窄屏只剩图标，更需要这条路径）。
 */
function openSyncSettings() {
  router.push({ name: 'settings', query: { sec: 'sync' } })
}

/**
 * 顶栏「隐私源」入口。
 *
 * <p>锁着时站点下拉里没有任何私有源，用户必须有一个不依赖“先选中私有源”
 * 的入口才能解锁 —— 所以它固定在下拉底部，而不是跟在某个站点后面。
 */
function openPrivacySettings() {
  showSites.value = false
  router.push({ name: 'settings', query: { sec: 'source', privacy: '1' } })
}

/**
 * Escape 关闭站点下拉。
 *
 * 它**不派发 keydown**。App.vue 的 onTvBack 现在会先找可见弹层并派发一次
 * Escape（让组件自己关），所以每个"弹层型"组件都必须有这个接收端。
 *
 * 只是焦点框消失 —— 用户被困在"菜单还在但选不了"的状态。
 */
function onDocKey(e: KeyboardEvent) {
  if (e.key !== 'Escape') return
  if (showSites.value) showSites.value = false
  if (showMore.value) showMore.value = false
}

/**
 * 点空白处关菜单（鼠标/触屏）。
 *
 * <p>因为窄屏上「更多」没有遮罩层：点页面别处应该直接关掉，
 * 不然用户会以为菜单粘住了（原来只能再点一次「…」或选中某一项）。
 *
 * <p>触发按钮自己的 click 先执行、再冒泡到这里，所以这里用 closest 排掉
 * 触发器和菜单本身，不会出现"点开又立刻关掉"。
 */
function onDocClick(e: MouseEvent) {
  const t = e.target as HTMLElement | null
  if (!t) return
  if (showMore.value && !t.closest('[data-more-menu]')) showMore.value = false
}

/** 换页后菜单一律收起：窄屏上不收起会浮在下一个页面上 */
watch(
  () => route.fullPath,
  () => {
    showSites.value = false
    showMore.value = false
  },
)

/** 弹窗关闭后把焦点还给「选择站点」按钮（桌面用原生 DOM focus）。 */
watch(showSites, (v, old) => {
  if (!v && old) void nextTick(() => document.getElementById('site-trigger')?.focus())
})

/**
 * 滑动页面时收起顶栏浮层（2026-11-12 用户要求）。
 *
 * <p>「更多」菜单是绝对定位浮层、没有遮罩：窄屏上它盖住半屏，用户往下一滑
 * 菜单还浮在原处（截图反馈「滑动页面也应该隐藏关闭」）。
 *
 * <p>`scroll` 不冒泡，所以在 document 上按 **capture** 收 —— 页面滚动容器
 * 有的是 window、有的是一层 `overflow-y-auto`，capture 才能全收到。
 */
function onDocScroll() {
  if (showMore.value) showMore.value = false
}
onMounted(() => {
  offSync = onSyncStatus((s) => (syncStatus.value = s))
  window.addEventListener('tv:webdav', onWebdavChange)
  window.addEventListener('tv:fav-updates-changed', onFavUpdatesChanged)
  // 页面错误态里的「换个站点」：下拉状态在顶栏，页面只能发事件
  window.addEventListener('tv:open-sites', onOpenSites)
  document.addEventListener('keydown', onDocKey)
  document.addEventListener('click', onDocClick)
  document.addEventListener('scroll', onDocScroll, { capture: true, passive: true })
})
onBeforeUnmount(() => {
  offSync?.()
  window.removeEventListener('tv:webdav', onWebdavChange)
  window.removeEventListener('tv:fav-updates-changed', onFavUpdatesChanged)
  window.removeEventListener('tv:open-sites', onOpenSites)
  document.removeEventListener('keydown', onDocKey)
  document.removeEventListener('click', onDocClick)
  document.removeEventListener('scroll', onDocScroll, { capture: true } as EventListenerOptions)
})

function onOpenSites() {
  showMore.value = false
  showSites.value = true
}

function pickSite(key: string) {
  store.setCurrent(key)
  showSites.value = false
  if (route.name !== 'home') router.push({ name: 'home' })
}
</script>

<template>
  <header
    class="app-header sticky top-0 z-30 flex h-16 items-center gap-2 border-b px-3 transition-colors max-sm:border-b-0 max-sm:gap-1.5 sm:gap-3 sm:px-6"
    :class="scrolled ? 'border-line' : 'border-transparent'"
    @pointerdown="beginWindowDrag"
    @dblclick="toggleMaximizeOnDblClick"
  >
    <WindowControls v-if="desktopShell" class="mr-1 shrink-0" />

    <!-- Logo -->
    <!-- 圆角必须在 <a> 上：tv-nav 的焦点框是 box-shadow，半径跟元素自身走。
         只给 img 加圆角的话，框会画成直角（2026-11-18 用户报「logo 聚焦是方形的」）。 -->
    <RouterLink to="/" class="group flex shrink-0 items-center gap-2.5 rounded-[9px] max-sm:rounded-lg">
      <img
        :src="logoSrc"
        alt="TV"
        width="32"
        height="32"
        class="h-8 w-8 rounded-[9px] object-cover transition group-hover:brightness-110 max-sm:h-7 max-sm:w-7 max-sm:rounded-lg"
      />
      <!-- 窄屏只留图标：文字块占 44px，390px 视口上这点宽度要留给搜索框和站点名；
           横屏触屏（<900）由 .nav-label 再收掉文字，把宽度还给源下拉 -->
      <span class="nav-label hidden flex-col leading-none sm:flex">
        <span class="text-[15px] font-semibold tracking-[0.02em] text-ink">TV</span>
        <span class="mt-[3px] text-[9px] font-medium uppercase tracking-[0.2em] text-ink-3">
          PLAYER
        </span>
      </span>
    </RouterLink>

    <!-- 站点选择 -->
    <div class="relative min-w-0" data-site-menu>
      <button
        id="site-trigger"
        class="flex max-w-full items-center gap-1.5 rounded-md px-2 py-1.5 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink max-sm:rounded-full max-sm:border max-sm:border-line max-sm:bg-card max-sm:px-2.5 max-sm:py-1 max-sm:text-[13px] sm:px-2.5"
        @click="showSites = !showSites"
      >
        <span class="max-w-[5.5rem] truncate max-sm:max-w-[6.5rem] sm:max-w-[9rem]">
          {{ store.currentSite?.name || '选择站点' }}
        </span>
        <svg class="h-3.5 w-3.5 shrink-0 opacity-60" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5">
          <path d="m6 9 6 6 6-6" />
        </svg>
      </button>

      <SitePickerDialog
        :open="showSites"
        :sites="store.sortedSites"
        :current="store.current"
        :privacy="store.privacy"
        @pick="pickSite"
        @close="showSites = false"
        @privacy="openPrivacySettings"
      />
    </div>

    <!-- 直播：与点播并列，不做成"某个源里的一个分组" -->
    <RouterLink
      to="/live"
      class="hidden shrink-0 items-center gap-1.5 rounded-md px-2.5 py-1.5 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink md:flex"
      title="直播频道"
    >
      <svg class="h-4 w-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
        <rect x="2" y="7" width="20" height="13" rx="2" />
        <path d="M8 3l4 4 4-4" />
      </svg>
      <span class="nav-label">直播</span>
    </RouterLink>

    <!-- 播客：紧跟直播之后（维护者 2026-12-19 拍板） -->
    <RouterLink
      to="/podcast"
      class="hidden shrink-0 items-center gap-1.5 rounded-md px-2.5 py-1.5 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink md:flex"
      title="播客"
    >
      <svg class="h-4 w-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
        <path d="M12 3a3 3 0 0 0-3 3v6a3 3 0 0 0 6 0V6a3 3 0 0 0-3-3z" />
        <path d="M5 11a7 7 0 0 0 14 0" />
        <path d="M12 18v3" />
        <path d="M9 21h6" />
      </svg>
      <span class="nav-label">播客</span>
    </RouterLink>

    <!-- 本地片库：与点播并列。片库不是"一个在线源"，放源下拉里会被埋掉 -->
    <RouterLink
      to="/library"
      class="hidden shrink-0 items-center gap-1.5 rounded-md px-2.5 py-1.5 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink md:flex"
      title="本地 / NAS 片库"
    >
      <svg class="h-4 w-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
        <path d="M3 7l9-4 9 4v10l-9 4-9-4z" />
        <path d="M3 7l9 4 9-4" />
        <path d="M12 11v10" />
      </svg>
      <span class="nav-label">片库</span>
    </RouterLink>

    <!-- 收藏 -->
    <RouterLink
      to="/favorites"
      class="relative hidden shrink-0 items-center gap-1.5 rounded-md px-2.5 py-1.5 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink sm:flex"
      title="我的收藏"
    >
      <svg class="h-4 w-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
        <path d="M12 3.5l2.6 5.3 5.9.9-4.3 4.1 1 5.8-5.2-2.7-5.2 2.7 1-5.8L3.5 9.7l5.9-.9z" />
      </svg>
      <span class="nav-label">收藏</span>
      <!-- 有新集数：红点。不占位（absolute）→ 不推动其它导航项的排版 -->
      <span
        v-if="favoriteUpdates"
        class="absolute right-1 top-1 h-1.5 w-1.5 rounded-full bg-hot"
        :title="`${favoriteUpdates} 部收藏有新集数`"
      />
      <span
        v-if="favoriteCount"
        class="rounded-full bg-card-hover px-1.5 text-[10px] leading-4 text-ink-2"
      >
        {{ favoriteCount }}
      </span>
    </RouterLink>

    <!-- 历史 -->
    <RouterLink
      to="/history"
      class="hidden shrink-0 items-center gap-1.5 rounded-md px-2.5 py-1.5 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink sm:flex"
      title="观看历史"
    >
      <svg class="h-4 w-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
        <path d="M3 12a9 9 0 1 0 3-6.7" />
        <path d="M3 4v4h4" />
        <path d="M12 7v5l3 2" />
      </svg>
      <span class="nav-label">历史</span>
      <span
        v-if="historyCount"
        class="rounded-full bg-card-hover px-1.5 text-[10px] leading-4 text-ink-2"
      >
        {{ historyCount }}
      </span>
    </RouterLink>

    <!--
      AI 助手：独立页入口。
      TV 上浮层的对话区只有约 400px，长回答要一屏屏挪，所以把"能全屏看"
      做成顶栏可达的一级入口，而不是只在浮层里藏一个「全屏」小按钮。
      只在用户配好模型时显示（见 useAiEntry）；没配模型时浮层 / Ctrl+K 仍在。
    -->
    <RouterLink
      v-if="aiEntryVisible"
      to="/ai"
      class="hidden shrink-0 items-center gap-1.5 rounded-md px-2.5 py-1.5 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink sm:flex"
      title="AI 助手"
    >
      <svg class="h-4 w-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
        <path d="M12 3l1.9 4.6L18.5 9l-4.6 1.9L12 15.5l-1.9-4.6L5.5 9l4.6-1.4z" />
        <path d="M18 15l.9 2.1 2.1.9-2.1.9L18 21l-.9-2.1-2.1-.9 2.1-.9z" />
      </svg>
      <span class="nav-label">AI</span>
    </RouterLink>

    <!-- 同步状态：只在启用 WebDAV 且非空闲时出现；点它去看详情（TV 没有 hover） -->
    <span
      v-if="syncHint"
      class="flex shrink-0 cursor-pointer items-center gap-1.5 rounded-md px-2 py-1 text-[11px]"
      :class="syncHint.cls"
      :title="syncHint.title"
      role="button"
      tabindex="0"
      @click="openSyncSettings"
      @keydown.enter="openSyncSettings"
    >
      <span
        v-if="syncStatus.state === 'syncing'"
        class="h-3 w-3 animate-spin rounded-full border-2 border-current/30 border-t-current"
      />
      <svg v-else-if="syncStatus.state === 'ok'" class="h-3.5 w-3.5" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5">
        <path d="M20 6 9 17l-5-5" />
      </svg>
      <svg v-else class="h-3.5 w-3.5" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5">
        <path d="M12 9v4M12 17h.01" />
        <circle cx="12" cy="12" r="9" />
      </svg>
      <!--
        文字只在 ≥1280 显示：徽标 69–80px 且 shrink-0，在 640–1279 会把
        搜索输入框压到只剩放大镜（实测 768：112→38px；1024 会吃掉站点名）。窄屏只留图标，
        宽度降到 ~30px；完整文案仍在 title 里。
      -->
      <span class="hidden xl:inline">{{ syncHint.text }}</span>
    </span>

    <!--
      搜索入口：**所有端都是跳搜索页的假输入框**（2026-11-17 用户要求「顶栏
      不应该在这里输入搜索」）。

      顶栏只是入口，输入、范围切换、最近搜索都在搜索页。外形只留一个圆角搜索框
      + 放大镜：2026-12-18 用户要求「只保留搜索框，汉字『搜索影片』和快捷键不要了」，
      所以框里不再放占位文案和 Ctrl F 提示，宽度随之收到内容宽（约 40px）。
      留框不留字是为了电视/遥控器上仍有足够大的焦点目标。

      TV：tv-nav 对按钮的 OK 会触发 click → goSearch()。

      用户要求「搜索框、设置按钮在右侧浮动」：左侧导航保持左对齐，这颗按钮 + 设置
      成组贴在右边缘（ml-auto）。
    -->
    <div class="contents md:absolute md:inset-y-0 md:right-3 md:z-10 md:flex md:items-center md:gap-2">
    <button
      v-if="!isSearchPage"
      type="button"
      class="flex h-9 shrink-0 items-center justify-center rounded-full border border-line bg-card px-3 text-ink-3 transition hover:border-accent/40 hover:text-ink"
      title="搜索"
      aria-label="搜索"
      @click="goSearch()"
    >
      <svg class="h-4 w-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
        <circle cx="11" cy="11" r="7" />
        <path d="m20 20-3.5-3.5" />
      </svg>
    </button>

    <!-- 右侧 -->
    <!--
      搜索页时顶栏没有搜索框（页面自己有完整搜索控件），
      这时右侧这组要自己 ml-auto 顶到右边，否则会紧贴着导航项。
    -->
    <nav
      class="flex shrink-0 items-center gap-1 max-sm:ml-auto"
      :class="isSearchPage ? 'ml-auto' : ''"
    >
      <!-- 设置：md+ 显示（<768 由底部标签栏和「更多」菜单承担）。
           横屏触屏（<900）由 .nav-label 只留齿轮图标，给源下拉让宽度。 -->
      <RouterLink
        to="/settings"
        class="hidden shrink-0 items-center gap-1.5 rounded-md px-2.5 py-1.5 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink md:flex"
        title="设置"
      >
        <svg class="h-4 w-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
          <circle cx="12" cy="12" r="3" />
          <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z" />
        </svg>
        <span class="nav-label">设置</span>
      </RouterLink>

      <!--
        窄屏：顶栏不再放输入框（390px 上它会把站点名挤成 0 宽，只剩一个箭头），
        换成一个搜索图标 → 进搜索页。搜索页有完整输入框、范围切换和最近搜索，
        顶栏本来就不是窄屏上的输入位（与 TV 的 onSearchClick 同一套理由）。
        桌面（sm+）沿用原来的内联搜索框。
      -->

      <!--
        「更多」菜单：只给 640–767 这一段。

        <640（2026-11-12 用户要求）整条撤掉：底栏五项（首页/直播/AI/设置/我的）
        + 我的页里的片库页签已覆盖原来菜单里的全部入口（历史/收藏/直播/片库/
        刷新首页），再留一个「…」就是重复入口；刷新走首页下拉。
        640–767 没有底部标签栏，直播/收藏/历史/设置仍只能从这里进。
      -->
      <div class="relative md:hidden max-sm:hidden" data-more-menu>
        <button
          class="rounded-md px-2 py-1.5 text-ink-2 transition hover:bg-card-hover hover:text-ink max-sm:grid max-sm:h-10 max-sm:w-10 max-sm:place-items-center max-sm:rounded-full"
          title="更多"
          @click="showMore = !showMore"
        >
          <svg class="h-5 w-5" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
            <circle cx="5" cy="12" r="1.4" />
            <circle cx="12" cy="12" r="1.4" />
            <circle cx="19" cy="12" r="1.4" />
          </svg>
        </button>
        <div
          v-if="showMore"
          class="absolute right-0 top-full mt-2 w-40 overflow-hidden rounded-lg border border-line bg-elevated p-1.5 shadow-2xl max-sm:w-56 max-sm:p-2"
        >
          <!-- 刷新首页：窄屏上滚到半截够不到下拉刷新，这里补一个入口。
               只在本就有刷新能力的页面出现，避免留一个点了没反应的按钮 -->
          <button
            v-if="route.name === 'home'"
            type="button"
            class="block w-full rounded-md px-3 py-2 text-left text-sm text-ink-2 transition max-sm:py-3 max-sm:text-[15px] hover:bg-card-hover hover:text-ink"
            @click="refreshHome"
          >
            刷新首页
          </button>
          <RouterLink
            to="/library"
            class="block rounded-md px-3 py-2 text-sm text-ink-2 transition max-sm:py-3 max-sm:text-[15px] hover:bg-card-hover hover:text-ink"
            @click="showMore = false"
          >
            片库
          </RouterLink>
          <!-- 直播/收藏/历史：<640 已由底部标签栏（直播 / 我的）承担，
               640–767 没有标签栏，仍要靠这个菜单 -->
          <RouterLink
            to="/live"
            class="block rounded-md px-3 py-2 text-sm text-ink-2 transition max-sm:hidden max-sm:py-3 max-sm:text-[15px] hover:bg-card-hover hover:text-ink"
            @click="showMore = false"
          >
            直播
          </RouterLink>
          <!-- 播客：640–767 没有底栏，跟着直播进这个菜单 -->
          <RouterLink
            to="/podcast"
            class="block rounded-md px-3 py-2 text-sm text-ink-2 transition max-sm:hidden max-sm:py-3 max-sm:text-[15px] hover:bg-card-hover hover:text-ink"
            @click="showMore = false"
          >
            播客
          </RouterLink>
          <RouterLink
            to="/favorites"
            class="block rounded-md px-3 py-2 text-sm text-ink-2 transition max-sm:hidden max-sm:py-3 max-sm:text-[15px] hover:bg-card-hover hover:text-ink"
            @click="showMore = false"
          >
            收藏<span v-if="favoriteCount" class="ml-1 text-[11px] text-ink-3">{{ favoriteCount }}</span>
            <!-- 窄屏上的更新提醒（桌面顶栏用红点，这里用文字计数） -->
            <span v-if="favoriteUpdates" class="ml-1.5 text-[11px] text-hot">
              {{ favoriteUpdates }} 部有新集数
            </span>
          </RouterLink>
          <RouterLink
            to="/history"
            class="block rounded-md px-3 py-2 text-sm text-ink-2 transition max-sm:hidden max-sm:py-3 max-sm:text-[15px] hover:bg-card-hover hover:text-ink"
            @click="showMore = false"
          >
            历史<span v-if="historyCount" class="ml-1 text-[11px] text-ink-3">{{ historyCount }}</span>
          </RouterLink>
          <!--
            设置：只在 640–767 出现在这里。
            这个区间用的是桌面顶栏（有搜索框），但宽度又放不下 设置 + 全部导航；
            实测 640–767 加上同步徽标后搜索框只剩 34–38px。所以 <768 把「设置」
            从顶栏撤掉（顶栏 md:block），由这个菜单兜住入口；<640 有底部标签栏，
            不重复放（hidden sm:block）。
          -->
          <RouterLink
            to="/settings"
            class="hidden rounded-md px-3 py-2 text-sm text-ink-2 transition max-sm:py-3 max-sm:text-[15px] hover:bg-card-hover hover:text-ink sm:block"
            @click="showMore = false"
          >
            设置
          </RouterLink>
          <!-- AI 不进这个菜单：窄屏上它是底部标签栏的一级入口 -->

        </div>
      </div>
    </nav>
    </div>

  </header>
</template>
