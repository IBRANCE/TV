<script setup lang="ts">
/**
 * 「音频零解码」出路提示条。
 *
 * 音轨网页解不了（AC3/E-AC3/DTS）、H.264 Hi10P 超纲、后端没有 ffmpeg …
 * 这些场景的唯一出路是「转码播放」或「换线路」，状态由
 * `composables/play/audioRoute.ts` 的 silentHint 维护。
 *
 * <p>★ 它必须画在播放器子树里（真全屏只渲染全屏元素及其后代），所以是
 * PlayView `#overlay` 的插槽内容，**不 Teleport**；`pointer-events-auto`
 * 用来穿透 overlay 的 `pointer-events-none` 外框，否则按钮点不到。
 *
 * <p>★ 三期拆分时这个渲染点整块丢过（状态在、提示条从来不出现在页面上），
 * 由 `tests/play-silent-hint.test.ts` 同时锁组件行为与 PlayView 的接线。
 */
defineProps<{
  text: string
  /** 只有片库且能起转时才给「转码播放」按钮 */
  showTranscode?: boolean
}>()

const emit = defineEmits<{
  transcode: []
  close: []
}>()
</script>

<template>
  <div
    data-testid="play-silent-hint"
    class="pointer-events-auto flex max-w-[94%] items-center gap-3 rounded-xl border border-white/10 bg-black/88 px-4 py-2.5 text-sm text-ink shadow-2xl backdrop-blur-xl meow-on-dark"
  >
    <span class="min-w-0 text-ink-2">{{ text }}</span>
    <button
      v-if="showTranscode"
      data-testid="play-silent-hint-transcode"
      class="shrink-0 rounded-md bg-accent px-3 py-1.5 text-xs font-medium whitespace-nowrap text-on-accent transition hover:bg-accent-dim"
      @click="emit('transcode')"
    >
      转码播放
    </button>
    <button
      data-testid="play-silent-hint-close"
      class="shrink-0 text-xs text-ink-3 transition hover:text-ink"
      @click="emit('close')"
    >
      ✕
    </button>
  </div>
</template>
