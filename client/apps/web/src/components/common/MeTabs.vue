<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { haptic } from '@/utils/haptic'

/**
 * 「我的」三页签：观看历史 / 我的收藏 / 片库。
 *
 * <p>★ 2026-11-30 二次调整（用户口径）：底栏第 4 项从「片库」改回「设置」
 * —— 片库是内容、放在「我的」里更顺；设置是工具，回到一级入口。
 * 于是页签第三段从「设置」换成「片库」。
 *
 * <p><b>为什么是共用组件</b>：/me（MeView）和 /library（LibraryView）都要
 * 显示同一条 —— 三个分区在哪都可见，点击/横滑切换后的状态跟着 URL 走。
 *
 * <p><b>导航语义</b>：历史 ↔ 收藏是同路由 query 切换，用 `router.replace`（不压栈）；
 * 片库是**独立路由**（目录层级要写进 URL，内嵌会把 `?tab=` 抹掉），进片库用
 * `router.push` 压一条历史 —— 否则窄屏竖屏的系统手势返回会跳过「我的」直接
 * 退到进入前的页面（2026-12-02 反馈）。片库内部的目录层同样 push（见 LibraryView
 * 的 open()），手势返回因此逐级回退。
 *
 * <p>组件不持有状态：active 由调用方给（MeView 传自己的分区，
 * LibraryView 恒传 'library'）。
 */
const props = defineProps<{ active: 'history' | 'favorites' | 'library' }>()
const router = useRouter()

/*
 * iOS segmented 的滑动选中块（2026-12-02）：accent 底不再跟着按钮「跳」，
 * 而是一条弹簧位移的滑块。只动 transform/width（低端 GPU 也安全）。
 *
 * 位置用 offsetLeft/offsetWidth 实测，不推 CSS 公式 —— gap-1 和 p-1
 * 参与 calc 会把表达式写脆，实测一次永远准。转屏（landscape:hidden
 * 来回切）由 ResizeObserver 兜底重算。
 */
const trackEl = ref<HTMLElement | null>(null)
const thumb = ref({ x: 0, w: 0 })
const thumbReady = ref(false)

function syncThumb() {
  const track = trackEl.value
  if (!track) return
  const order = ['history', 'favorites', 'library'] as const
  const btn = track.querySelectorAll('button')[order.indexOf(props.active)] as HTMLElement | undefined
  if (!btn) return
  thumb.value = { x: btn.offsetLeft, w: btn.offsetWidth }
  thumbReady.value = true
}

watch(
  () => props.active,
  () => nextTick(syncThumb),
)

let ro: ResizeObserver | null = null
onMounted(() => {
  nextTick(syncThumb)
  /*
   * 老 WebView（Chromium < 64 / 部分安卓系统内核）没有 ResizeObserver：
   * 跳过兜底重算（首次 nextTick 同步仍然生效）。
   * ★ 不能让这里抛 TypeError 把整个「我的 / 片库」页拖白屏 ——
   *   legacy-css 判定是按能力（color-mix 等），不是按版本号，
   *   portrait 老内核不会走任何排除分支，必须自己兜。
   */
  if (typeof ResizeObserver === 'function') {
    ro = new ResizeObserver(syncThumb)
    if (trackEl.value) ro.observe(trackEl.value)
  }
})
onBeforeUnmount(() => ro?.disconnect())
</script>

<template>
  <!--
    竖屏专用（2026-12-01 用户口径）：横屏时片库/历史/收藏从顶栏进入，
    顶部不再出现这条 历史/收藏/片库 页签；`landscape:hidden` 在 CSS 层收口，
    MeView / LibraryView 的左右滑手势也同步按方向禁用（见 useSwipeTabs enabled）。
  -->
  <div
    ref="trackEl"
    class="relative mb-4 flex gap-1 rounded-full border border-line bg-card p-1 landscape:hidden"
    role="tablist"
  >
    <!-- 滑动选中块：画在按钮层下面，按钮文字 z-10 浮在上面 -->
    <span
      v-show="thumbReady"
      aria-hidden="true"
      class="mtabs-thumb absolute top-1 bottom-1 rounded-full bg-accent"
      :style="{ width: thumb.w + 'px', transform: `translateX(${thumb.x}px)` }"
    />
    <button
      type="button"
      role="tab"
      :aria-selected="props.active === 'history'"
      class="relative z-10 flex-1 rounded-full py-1.5 text-sm transition"
      :class="
        props.active === 'history'
          ? 'font-medium text-on-accent'
          : 'text-ink-2 hover:text-ink'
      "
      @click="haptic(8); router.replace({ name: 'me' })"
    >
      观看历史
    </button>
    <button
      type="button"
      role="tab"
      :aria-selected="props.active === 'favorites'"
      class="relative z-10 flex-1 rounded-full py-1.5 text-sm transition"
      :class="
        props.active === 'favorites'
          ? 'font-medium text-on-accent'
          : 'text-ink-2 hover:text-ink'
      "
      @click="haptic(8); router.replace({ name: 'me', query: { tab: 'favorites' } })"
    >
      我的收藏
    </button>
    <button
      type="button"
      role="tab"
      :aria-selected="props.active === 'library'"
      class="relative z-10 flex-1 rounded-full py-1.5 text-sm transition"
      :class="
        props.active === 'library'
          ? 'font-medium text-on-accent'
          : 'text-ink-2 hover:text-ink'
      "
      @click="haptic(8); router.push({ name: 'library' })"
    >
      片库
    </button>
  </div>
</template>

<style scoped>
/*
 * 选中块弹簧位移。reduced-motion / legacy 的全局守卫会把时长压到 0.01ms，
 * 自动退化成瞬切，不需要另写分支。
 */
.mtabs-thumb {
  transition:
    transform 260ms var(--ease-spring),
    width 260ms var(--ease-spring);
}
</style>
