<script setup lang="ts">
/**
 * 播放页底部轻提示（纯文本 toast，可带一个动作）。
 *
 * 换线/解析成功、转码起播这类「不打断播放、但要让用户知道发生了什么」的反馈，
 * 由 PlayView 的 lineHint 与 composables/play/transcode.ts 的 transcodeHint 驱动。
 * 两者都有自己的定时消失（5–6s / 8s），所以默认**不渲染任何按钮**；只有传了
 * actionText 才同时给动作与关闭——纯文本提示不占按钮位，也不吞播放器手势。
 *
 * ★ 必须画在播放器子树里（真全屏只渲染全屏元素及其后代），所以是 PlayView
 *   `#overlay` 的插槽内容，不 Teleport。定位交给 PlayView 的提示条纵向栈；
 *   root 是 pointer-events-none，只有按钮自己可点。
 */
defineProps<{
  text: string
  /** 传了才渲染动作按钮（同时给关闭）；纯文本提示不需要按钮 */
  actionText?: string
}>()

const emit = defineEmits<{
  action: []
  close: []
}>()
</script>

<template>
  <div
    data-testid="play-toast"
    class="pointer-events-none flex max-w-[94%] items-center gap-3 rounded-full border border-white/10 bg-black/85 px-4 py-1.5 text-xs text-ink shadow-2xl backdrop-blur-xl meow-on-dark"
  >
    <span class="min-w-0 text-ink-2">{{ text }}</span>
    <button
      v-if="actionText"
      data-testid="play-toast-action"
      class="pointer-events-auto shrink-0 rounded-md bg-accent px-3 py-1 text-[11px] font-medium whitespace-nowrap text-on-accent transition hover:bg-accent-dim"
      @click="emit('action')"
    >
      {{ actionText }}
    </button>
    <button
      v-if="actionText"
      data-testid="play-toast-close"
      class="pointer-events-auto shrink-0 text-xs text-ink-3 transition hover:text-ink"
      @click="emit('close')"
    >
      ✕
    </button>
  </div>
</template>
