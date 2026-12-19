<script setup lang="ts">
/**
 * 播客进度条：拖动只改预览，松手才 seek。
 * 音频缓冲/解码对连续 currentTime 写入很敏感，拖动期间只在气泡里显示目标时间。
 */
import { computed, ref } from 'vue'

const props = defineProps<{
  current: number
  duration: number
  compact?: boolean
}>()

const emit = defineEmits<{
  seek: [position: number]
}>()

const root = ref<HTMLElement | null>(null)
const dragging = ref(false)
const preview = ref<number | null>(null)
const hover = ref<number | null>(null)

const max = computed(() =>
  Number.isFinite(props.duration) && props.duration > 0 ? props.duration : 0,
)
const disabled = computed(() => max.value <= 0)
const shownTime = computed(() => {
  const value = preview.value ?? props.current
  if (!Number.isFinite(value)) return 0
  return Math.max(0, Math.min(max.value, value))
})
const pct = computed(() => (max.value > 0 ? (shownTime.value / max.value) * 100 : 0))
const tipTime = computed(() => (dragging.value ? preview.value : hover.value))
const tipPct = computed(() => {
  if (tipTime.value === null || max.value <= 0) return 0
  // 气泡贴边时留一点余量，避免半个气泡被可视区域裁掉
  return Math.max(3, Math.min(97, (tipTime.value / max.value) * 100))
})

function formatTime(sec: number): string {
  if (!Number.isFinite(sec) || sec < 0) return '0:00'
  const m = Math.floor(sec / 60)
  const s = Math.floor(sec % 60)
  return `${m}:${String(s).padStart(2, '0')}`
}

function timeAt(clientX: number): number | null {
  if (max.value <= 0) return null
  const rect = root.value?.getBoundingClientRect()
  if (!rect?.width) return null
  const ratio = Math.max(0, Math.min(1, (clientX - rect.left) / rect.width))
  return ratio * max.value
}

function onPointerDown(e: PointerEvent) {
  if (disabled.value || (e.pointerType === 'mouse' && e.button !== 0)) return
  const t = timeAt(e.clientX)
  if (t === null) return
  e.preventDefault()
  root.value?.focus({ preventScroll: true })
  dragging.value = true
  preview.value = t
  hover.value = null
  const el = e.currentTarget as HTMLElement | null
  el?.setPointerCapture?.(e.pointerId)
}

function onPointerMove(e: PointerEvent) {
  const t = timeAt(e.clientX)
  if (t === null) return
  if (dragging.value) {
    preview.value = t
    return
  }
  hover.value = t
}

function finishDrag(e: PointerEvent, commit: boolean) {
  if (!dragging.value) return
  const t = commit ? timeAt(e.clientX) ?? preview.value : null
  dragging.value = false
  preview.value = null
  const el = e.currentTarget as HTMLElement | null
  if (el?.hasPointerCapture?.(e.pointerId)) el.releasePointerCapture(e.pointerId)
  if (commit && t !== null) emit('seek', t)
}

function onPointerUp(e: PointerEvent) {
  finishDrag(e, true)
}

function onPointerCancel(e: PointerEvent) {
  finishDrag(e, false)
}

function onPointerLeave() {
  if (!dragging.value) hover.value = null
}

function onKeydown(e: KeyboardEvent) {
  if (disabled.value) return
  let target: number | null = null
  if (e.key === 'ArrowLeft' || e.key === 'ArrowDown') target = props.current - 5
  else if (e.key === 'ArrowRight' || e.key === 'ArrowUp') target = props.current + 5
  else if (e.key === 'PageDown') target = props.current - 30
  else if (e.key === 'PageUp') target = props.current + 30
  else if (e.key === 'Home') target = 0
  else if (e.key === 'End') target = max.value
  if (target === null) return
  e.preventDefault()
  // 不让全局左右键再按 15/30 秒跳一次
  e.stopPropagation()
  emit('seek', Math.max(0, Math.min(max.value, target)))
}
</script>

<template>
  <div
    ref="root"
    role="slider"
    :tabindex="disabled ? -1 : 0"
    aria-label="播放进度"
    :aria-valuemin="0"
    :aria-valuemax="Math.round(max)"
    :aria-valuenow="Math.round(shownTime)"
    :aria-valuetext="`${formatTime(shownTime)} / ${formatTime(max)}`"
    :aria-disabled="disabled ? 'true' : undefined"
    class="group touch-none select-none"
    :class="
      compact
        ? 'absolute inset-x-0 top-0 z-10 h-3 -translate-y-1/2 cursor-pointer'
        : 'relative flex h-6 w-full cursor-pointer items-center'
    "
    @pointerdown="onPointerDown"
    @pointermove="onPointerMove"
    @pointerup="onPointerUp"
    @pointercancel="onPointerCancel"
    @pointerleave="onPointerLeave"
    @keydown="onKeydown"
  >
    <div
      class="relative w-full rounded-full bg-card-hover transition-[height]"
      :class="compact ? 'h-0.5 group-hover:h-1' : 'h-1.5'"
    >
      <div class="absolute inset-y-0 left-0 rounded-full bg-accent" :style="{ width: `${pct}%` }" />
      <div
        class="absolute top-1/2 -translate-x-1/2 -translate-y-1/2 rounded-full bg-accent shadow"
        :class="
          compact
            ? [
                'h-2 w-2',
                dragging || hover !== null
                  ? 'opacity-100'
                  : 'opacity-0 group-hover:opacity-100 group-focus-visible:opacity-100',
              ]
            : 'h-3 w-3'
        "
        :style="{ left: `${pct}%` }"
      />
    </div>
    <div
      v-if="tipTime !== null && max > 0"
      class="pointer-events-none absolute bottom-full mb-1 -translate-x-1/2 whitespace-nowrap rounded bg-black/80 px-1.5 py-0.5 font-mono text-[11px] leading-none text-white"
      :style="{ left: `${tipPct}%` }"
    >
      {{ formatTime(tipTime) }}
    </div>
  </div>
</template>
