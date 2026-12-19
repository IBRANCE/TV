<script setup lang="ts">
/**
 * 连播倒计时浮层：播完到点自动下一集，可取消/立即播。
 *
 * 必须画在播放器子树里（真全屏只渲染全屏元素及其后代），所以它是
 * `#overlay` 的插槽内容，不 Teleport。
 */
defineProps<{
  left: number
  nextName: string
}>()

const emit = defineEmits<{
  playNow: []
  cancel: []
}>()
</script>

<template>
  <div
    data-testid="play-countdown"
    class="pointer-events-auto flex items-center gap-3 rounded-xl border border-white/10 bg-black/88 px-4 py-3 text-ink shadow-2xl backdrop-blur-xl"
  >
    <div class="text-sm">
      <span class="text-ink-3">{{ left }} 秒后播放</span>
      <span class="ml-1 font-medium">{{ nextName }}</span>
    </div>
    <button
      data-testid="play-countdown-play"
      class="rounded-md bg-accent px-3 py-1.5 text-xs font-medium text-on-accent transition hover:bg-accent-dim"
      @click="emit('playNow')"
    >
      立即播放
    </button>
    <button
      data-testid="play-countdown-cancel"
      class="rounded-md bg-white/12 px-3 py-1.5 text-xs text-ink-2 transition hover:bg-white/20 hover:text-ink"
      @click="emit('cancel')"
    >
      取消
    </button>
  </div>
</template>
