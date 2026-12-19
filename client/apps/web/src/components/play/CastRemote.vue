<script setup lang="ts">
/**
 * 投屏中：左上角遥控条（进度 / 暂停 / 停止）。
 *
 * 从 `views/PlayView.vue` 的 `#overlay` 原样搬出（行为未改），只把状态改成
 * props、动作改成 emit —— 遥控条必须画在播放器子树里（真全屏只渲染全屏元素
 * 及其后代），所以它是 overlay 的插槽内容，不 Teleport。
 */
import { computed } from 'vue'
import { fmtSec } from '@/composables/play/common'

const props = defineProps<{
  deviceName: string
  position: number
  duration: number
  state: string
  seekMax: number
  lost: boolean
  stall: boolean
  error: string
}>()

const emit = defineEmits<{
  toggle: []
  seek: [value: number]
  stop: []
  /** 只断开本地控制，不让本机续播 */
  close: []
}>()

const seekValue = computed(() => Math.round(props.position))

function onSeek(e: Event) {
  const v = Number((e.target as HTMLInputElement).value)
  if (!Number.isFinite(v)) return
  emit('seek', v)
}
</script>

<template>
  <div
    data-testid="play-cast-remote"
    class="pointer-events-auto absolute left-3 top-3 z-40 w-[min(22rem,calc(100%-1.5rem))] rounded-xl border border-white/10 bg-black/80 px-3 py-2 text-white shadow-2xl backdrop-blur-xl"
  >
    <div class="flex items-center gap-2 text-xs">
      <span class="min-w-0 flex-1 truncate">正在「{{ deviceName }}」上播放</span>
      <span class="shrink-0 text-white/60">{{ fmtSec(position) }} / {{ fmtSec(duration) }}</span>
    </div>
    <div class="mt-2 flex items-center gap-2">
      <button
        data-testid="play-cast-toggle"
        class="rounded-md bg-white/10 px-2 py-1 text-[11px] transition hover:bg-white/20"
        @click="emit('toggle')"
      >
        {{ state === 'playing' ? '暂停' : '继续' }}
      </button>
      <input
        data-testid="play-cast-seek"
        class="h-1 min-w-0 flex-1 cursor-pointer"
        style="accent-color: var(--color-accent)"
        type="range"
        min="0"
        :max="seekMax"
        :value="seekValue"
        @change="onSeek"
      >
      <button
        data-testid="play-cast-stop"
        class="rounded-md bg-white/10 px-2 py-1 text-[11px] transition hover:bg-white/20"
        @click="emit('stop')"
      >
        停止
      </button>
    </div>
    <p v-if="lost" data-testid="play-cast-lost" class="mt-1 text-[11px] text-hot">
      电视已断开
      <button class="ml-1 underline" @click="emit('close')">关闭</button>
    </p>
    <p v-else-if="stall" data-testid="play-cast-stall" class="mt-1 text-[11px] text-hot">
      这台设备没有开始播放（可能只接受它自家 App 投屏）。换一台电视试试。
    </p>
    <p v-else-if="error" data-testid="play-cast-error" class="mt-1 text-[11px] text-hot">
      {{ error }}
      <button class="ml-1 underline" @click="emit('stop')">关闭</button>
    </p>
  </div>
</template>
