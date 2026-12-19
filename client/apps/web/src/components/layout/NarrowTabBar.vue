<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { haptic } from '@/utils/haptic'
import { useAiEntry } from '@/composables/useAiEntry'

/**
 * 窄屏底部标签栏（< 640px，透明玻璃 + 中间 AI 凸起）。
 *
 * <p><b>为什么要有</b>：窄屏顶栏只放得下 logo + 站点胶囊 + 搜索 + 「…」，
 * 内容页全被折进菜单里，点两次才到。底部五个一级入口常驻在拇指区，
 * 比"顶栏 … → 二级菜单"合理（2026-11-12 用户点名要 直播 / 我的）。
 *
 * <p><b>项顺序</b>：首页 / 直播 / 播客 / AI / 设置 / 我的。
 * 播客是 2026-12-19 维护者点名加的（紧跟直播之后），底栏 flex 等宽自动铺满；
 * <p>AI 一项按模型配置显隐：没启用模型时相应减少一项，底栏 flex 等宽自动铺满；
 * 悬浮球与 `Ctrl+K` 始终可用，路由 `/ai` 也保留（见 composables/useAiEntry）。
 *
 * <p><b>为什么第 4 项是「设置」而不是「片库」</b>：片库是内容、设置是工具。
 * 底栏放片库时，「我的」里那排页签（历史/收藏/片库）会跟它撞名——
 * 从底栏进片库、再从「我的」看到片库页签，层级看着别扭。现在片库收进
 * 「我的」页签（历史 / 收藏 / 片库，可左右滑动切换），设置回到一级入口。
 *
 * <p><b>为什么中间是凸起的圆形</b>：AI 是"发起动作"而不是"浏览分类"，
 * 视觉上要跳出来（用户口径「异型的向上顶出的那种」）。五段等宽 +
 * 中间 orb 绝对定位向上顶出，不改变其余四项的点击区。
 *
 * <p><b>为什么 AI 用标签而不是只留悬浮球</b>：悬浮球和小屏内容抢右下角
 * （历史/收藏的最后一行总被压住）。对话状态在 `stores/aiChat.ts` 是模块级
 * 单例，浮层 → 独立页不会丢上下文，所以窄屏上改成整页 AI 更合适。
 *
 * <p>PC / TV 不渲染任何东西：`display:none` 从 640px 起生效，
 * 隐藏元素也不会被遥控器聚焦（docs/27 R16 的断点约定）。
 */
const route = useRoute()
const router = useRouter()

/**
 * 双击当前 tab 回顶部（2026-11-30，大厂通用手势）。
 *
 * <p>只在已处于该 tab 时有用：如果从别的页双击首页，第一次点击已经导航，
 * 第二次落在新页面的顶部，本来就在顶部 —— 回顶是 no-op，不会打架。
 * 首页额外派发 `meow:home-refresh`，让首页顺便重拉一次（用户最常说的
 * "刷新一下"就是双击首页）。
 */
function onHomeDouble() {
  window.scrollTo({ top: 0, behavior: 'smooth' })
  window.dispatchEvent(new CustomEvent('meow:home-refresh'))
}

/**
 * 长按「我的」直接进观看历史（2026-11-30）。
 *
 * <p>「我的」默认落在第一段（历史），但用户上次可能停在收藏/片库页签，
 * 长按是"我就是要看历史"的快捷动作。500ms 阈值与 Android 长按一致。
 */
let meHoldTimer: number | undefined
function meHoldStart() {
  meHoldCancel()
  meHoldTimer = window.setTimeout(() => {
    meHoldTimer = undefined
    void router.push({ name: 'me', query: { tab: 'history' } })
  }, 500)
}
function meHoldCancel() {
  if (meHoldTimer !== undefined) {
    window.clearTimeout(meHoldTimer)
    meHoldTimer = undefined
  }
}

/**
 * 高亮只认「真的在这一页」。
 *
 * 原来写的是 `name !== 'ai' && name !== 'settings'` —— 于是在详情页、
 * 搜索页、历史页底部都是「首页」亮着（实测 2026-11-12 三张截图），
 * 既误导又显得页面丢了。二级页不点亮任何 tab 才是诚实的。
 */
const homeActive = computed(() => route.name === 'home')
const liveActive = computed(() => route.name === 'live')
const podcastActive = computed(() => route.name === 'podcast')
const aiActive = computed(() => route.name === 'ai')
/** AI tab 只在用户配好模型时出现，未配置时底栏自然是四项 */
const aiEntryVisible = useAiEntry()
/** 「我的」含历史 / 收藏 / 片库（三者在同一页签组里，片库是独立路由） */
const meActive = computed(() => ['me', 'history', 'favorites', 'library'].includes(String(route.name)))
/** 设置自己一项（2026-11-30 方案 B：从「我的」页签回到一级入口） */
const setActive = computed(() => String(route.name) === 'settings')

/**
 * 键盘弹起时把底栏收走（2026-11-12）。
 *
 * <p>为什么必须处理：底栏是 `position: fixed`，而 Android 键盘弹起时
 * **布局视口不变**（只有 visualViewport 变小），于是底栏要么被键盘整个盖住、
 * 要么浮在键盘上沿压住输入框。设置页/搜索页/片库路径输入都会踩到。
 *
 * <p>判据用「布局视口高度 − visualViewport 高度 > 120」：键盘大约占 35–45%，
 * 120px 能吃掉地址栏折叠等正常抖动；横屏高度本来就小，阈值再小会误判。
 */
const keyboardOpen = ref(false)
let vv: VisualViewport | null = null
function syncKeyboard() {
  const layout = document.documentElement.clientHeight || window.innerHeight
  keyboardOpen.value = !!vv && layout - vv.height > 120
}
onMounted(() => {
  vv = window.visualViewport
  if (!vv) return
  vv.addEventListener('resize', syncKeyboard)
  vv.addEventListener('scroll', syncKeyboard)
  syncKeyboard()
})
onBeforeUnmount(() => {
  vv?.removeEventListener('resize', syncKeyboard)
  vv?.removeEventListener('scroll', syncKeyboard)
  vv = null
})
</script>

<template>
  <nav class="narrow-tabbar" :class="{ 'is-hidden': keyboardOpen }" aria-label="主导航" @click="haptic(8)">
    <RouterLink
      to="/"
      class="mtb-item"
      :class="{ 'is-on': homeActive }"
      aria-label="首页（双击回顶并刷新）"
      @dblclick.prevent="onHomeDouble"
    >
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">
        <path d="M3 10.5 12 3l9 7.5" />
        <path d="M5.5 9.5V21h13V9.5" />
        <path d="M9.5 21v-6h5v6" />
      </svg>
      <span>首页</span>
    </RouterLink>

    <RouterLink to="/live" class="mtb-item" :class="{ 'is-on': liveActive }" aria-label="直播">
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">
        <rect x="2.5" y="7" width="19" height="13" rx="2.5" />
        <path d="m8 3 4 4 4-4" />
        <path d="M8 13.5v4M16 13.5v4" />
      </svg>
      <span>直播</span>
    </RouterLink>

    <RouterLink to="/podcast" class="mtb-item" :class="{ 'is-on': podcastActive }" aria-label="播客">
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">
        <path d="M12 3a3 3 0 0 0-3 3v6a3 3 0 0 0 6 0V6a3 3 0 0 0-3-3z" />
        <path d="M5 11a7 7 0 0 0 14 0" />
        <path d="M12 18v3" />
        <path d="M9 21h6" />
      </svg>
      <span>播客</span>
    </RouterLink>

    <RouterLink
      v-if="aiEntryVisible"
      to="/ai"
      class="mtb-item mtb-item--ai"
      :class="{ 'is-on': aiActive }"
      aria-label="AI 助手"
    >
      <!-- 凸起的玻璃球：主题色渐变 + 上沿高光 + 外阴影 -->
      <span class="mtb-orb">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">
          <path d="M12 3l1.9 4.6L18.5 9l-4.6 1.9L12 15.5l-1.9-4.6L5.5 9l4.6-1.4z" />
          <path d="M18 15l.9 2.1 2.1.9-2.1.9L18 21l-.9-2.1-2.1-.9 2.1-.9z" />
        </svg>
      </span>
      <span class="mtb-ai-label">AI</span>
    </RouterLink>

    <RouterLink to="/settings" class="mtb-item" :class="{ 'is-on': setActive }" aria-label="设置">
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">
        <circle cx="12" cy="12" r="3.2" />
        <path d="M19.4 15a1.7 1.7 0 0 0 .34 1.87l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.7 1.7 0 0 0-1.87-.34 1.7 1.7 0 0 0-1 1.55V21a2 2 0 1 1-4 0v-.09a1.7 1.7 0 0 0-1.11-1.55 1.7 1.7 0 0 0-1.87.34l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06A1.7 1.7 0 0 0 4.6 15a1.7 1.7 0 0 0-1.55-1H3a2 2 0 1 1 0-4h.09A1.7 1.7 0 0 0 4.6 8.94a1.7 1.7 0 0 0-.34-1.87l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.7 1.7 0 0 0 1.87.34H9a1.7 1.7 0 0 0 1-1.55V3a2 2 0 1 1 4 0v.09a1.7 1.7 0 0 0 1 1.55 1.7 1.7 0 0 0 1.87-.34l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.7 1.7 0 0 0-.34 1.87V9a1.7 1.7 0 0 0 1.55 1H21a2 2 0 1 1 0 4h-.09a1.7 1.7 0 0 0-1.55 1z" />
      </svg>
      <span>设置</span>
    </RouterLink>

    <RouterLink
      to="/me"
      class="mtb-item"
      :class="{ 'is-on': meActive }"
      aria-label="我的（长按直达观看历史）"
      @pointerdown="meHoldStart"
      @pointerup="meHoldCancel"
      @pointercancel="meHoldCancel"
      @pointerleave="meHoldCancel"
    >
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">
        <circle cx="12" cy="8" r="3.6" />
        <path d="M4.5 20.5c.6-3.7 3.7-6 7.5-6s6.9 2.3 7.5 6" />
      </svg>
      <span>我的</span>
    </RouterLink>
  </nav>
</template>

<style scoped>
/*
 * 透明玻璃 + 悬浮胶囊（用户口径：不要贴底、要透明玻璃）。
 *
 * ★ 底色用 `--color-card`（深色下 5.5% 白、浅色下 6% 黑），**不写死颜色**：
 *   换肤/明暗都跟着走。真正把内容"糊掉"的是 backdrop-filter，不是底色 ——
 *   底色只负责压一层很薄的纱。
 * ★ 不用 color-mix：切主题时会保留上一次算出的值（docs/27 §5.1）。
 */
.narrow-tabbar {
  display: none;
  position: fixed;
  left: 0.75rem;
  right: 0.75rem;
  /* 离底 12px + 安全区：全面屏不压手势条 */
  bottom: calc(0.75rem + env(safe-area-inset-bottom));
  z-index: 40;
  /* 2026-11-25 用户：竖屏底栏偏矮，抬高 4px（56→60）。 */
  height: 3.75rem;
  border-radius: 1.5rem;
  background: var(--color-card);
  border: 1px solid var(--color-line);
  box-shadow:
    0 14px 34px -18px rgba(0, 0, 0, 0.75),
    inset 0 1px 0 rgba(255, 255, 255, 0.1);
  backdrop-filter: var(--mat-regular);
  -webkit-backdrop-filter: var(--mat-regular);
  transition:
    opacity 0.18s ease,
    transform 0.18s ease;
}

/*
 * 系统「降低透明度」：底栏退回实底，去掉 blur 与那层 78% 薄纱。
 *
 * <p>写在 scoped 块里而不是 tokens.css：scoped 选择器带 [data-v-*]，
 * 全局的 .narrow-tabbar 覆盖不过它（实测特异性 0,2,0 vs 0,1,0）。
 * 放在本规则之后即可同特异性覆盖，不需要 !important。
 */
@media (prefers-reduced-transparency: reduce) {
  .narrow-tabbar {
    background: var(--color-surface);
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
  }
  .narrow-tabbar::before {
    display: none;
  }
}

@media (prefers-contrast: more) {
  .narrow-tabbar {
    background: var(--color-base);
    border-color: var(--color-ink-3);
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
  }
  .narrow-tabbar::before {
    display: none;
  }
}

/*
 * 键盘弹起：整条收走（见 script 的 syncKeyboard）。
 * 用位移而不是 display:none —— display 切换会让 ::before 的层叠与
 * backdrop-filter 重算一次，收起/弹出的那一瞬会有灰闪。
 */
.narrow-tabbar.is-hidden {
  opacity: 0;
  transform: translateY(140%);
  pointer-events: none;
}

/*
 * 玻璃底下再铺一层「主题底色」薄纱（2026-11-12 用户报"首页/设置看不清"）。
 *
 * 只靠 --color-card（5.5% 白/黑）时，背后是亮海报或白墙就几乎没底，
 * 加上部分 WebView 的 backdrop-filter 失效，灰字直接糊在画面里。
 * 用主题的 --color-base 做 78% 蒙层，深浅两套自动跟着走，仍是玻璃质感
 * （背后内容还能隐约透出来），但文字对比度不再取决于背后是什么画面。
 *
 * 负 z-index：画在背景之上、三个入口之下（导航自身 z-index:40 已建层叠上下文）。
 */
.narrow-tabbar::before {
  content: '';
  position: absolute;
  inset: 0;
  z-index: -1;
  border-radius: inherit;
  background: var(--color-base);
  opacity: 0.78;
  pointer-events: none;
}

@media (max-width: 639px) {
  .narrow-tabbar {
    display: flex;
    align-items: stretch;
  }
}
.mtb-item {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 3px;
  font-size: 0.6875rem; /* 11px：小屏上 10px 偏小（实机看着"矮小"） */
  line-height: 1;
  /* 不用 ink-2：浅色主题下它是中灰，压在透出来的海报上就"看不清" */
  color: var(--color-ink);
  -webkit-tap-highlight-color: transparent;
  transition: color 0.15s ease;
}
.mtb-item svg {
  width: 1.5rem;
  height: 1.5rem;
  /* 选中态微弹跳 + 按压缩回（2026-12-02，iOS tab bar 手感）；transform-only */
  transition: transform 220ms var(--ease-spring);
}
.mtb-item.is-on svg {
  transform: scale(1.06);
}
.mtb-item:active svg {
  transform: scale(0.9);
}
.mtb-item.is-on span {
  font-weight: 500;
}
.mtb-item.is-on {
  color: var(--color-accent);
}
.mtb-item:active {
  opacity: 0.65;
}

/* ── 中间：向上顶出的 AI 球 ──────────────────────────────────
 * orb 直径 3.5rem（56px），top=-1.375rem 让它顶出栏顶 22px。
 * 它绝对定位、不占布局：左右两项仍是等宽 1/3，点首页/设置不会误触 AI。
 * 标签固定在栏底（orb 覆盖不到的位置）。
 */
.mtb-item--ai {
  position: relative;
  justify-content: flex-end;
  padding-bottom: 0.375rem;
}
.mtb-orb {
  position: absolute;
  left: 50%;
  top: -1.5rem;
  transform: translateX(-50%);
  width: 3.75rem;
  height: 3.75rem;
  border-radius: 999px;
  display: grid;
  place-items: center;
  color: var(--color-on-accent);
  background: linear-gradient(150deg, var(--color-accent), var(--color-accent-dim));
  /* 头部高光：玻璃球上沿一圈亮边 + 底部轻微内阴影做体积 */
  box-shadow:
    0 10px 22px -8px rgba(0, 0, 0, 0.55),
    inset 0 1px 1px rgba(255, 255, 255, 0.55),
    inset 0 -6px 14px rgba(0, 0, 0, 0.12);
  transition: transform 0.16s ease, box-shadow 0.16s ease;
}
.mtb-orb svg {
  width: 1.625rem;
  height: 1.625rem;
}
/* 选中：球微微抬起 + 外圈高光 */
.mtb-item--ai.is-on .mtb-orb {
  transform: translateX(-50%) translateY(-2px);
  box-shadow:
    0 14px 26px -8px rgba(0, 0, 0, 0.6),
    0 0 0 4px rgba(255, 255, 255, 0.08),
    inset 0 1px 1px rgba(255, 255, 255, 0.6);
}
.mtb-item--ai:active .mtb-orb {
  transform: translateX(-50%) scale(0.96);
}
.mtb-ai-label {
  font-size: 0.6875rem;
  line-height: 1;
}
.mtb-item--ai.is-on .mtb-ai-label {
  color: var(--color-accent);
}
</style>
