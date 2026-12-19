<script setup lang="ts">
/**
 * 「需要专用解析器」页：线路返回加密串、还没有可播地址时显示。
 *
 * 从 `views/PlayView.vue` 原样搬出（行为未改）。多画质入口**只在这里出现**：
 * 绝大多数源只有单地址，常驻选择器是噪音（见播放页 qualityList 注释）。
 */
defineProps<{
  qualities: Array<{ name?: string; url?: string }>
  /** 当前正在播的那一档下标（-1 = 匹配不到） */
  currentQuality: number
  /** 有第二条线路才给「换个线路」 */
  canSwitchLine: boolean
}>()

const emit = defineEmits<{
  pickQuality: [url: string]
  nextLine: []
  back: []
}>()

function pick(url?: string) {
  if (url) emit('pickQuality', url)
}
</script>

<template>
  <div data-testid="play-parse-required" class="grid h-full place-items-center px-6">
    <div class="max-w-md text-center">
      <div class="text-4xl opacity-40">🔐</div>
      <p class="mt-4 text-sm text-ink-2">该线路返回的是加密串，需要专用解析器</p>
      <p class="mt-2 text-xs text-ink-3">
        源站返回的不是直链（形如 <code>Ksvideo-…</code>），Web 端无法直接播放。
      </p>
      <div v-if="qualities.length > 1" data-testid="play-parse-qualities" class="mt-4">
        <div class="text-[11px] text-ink-3">换个画质试试</div>
        <div class="mt-2 flex flex-wrap items-center justify-center gap-2">
          <button
            v-for="(q, i) in qualities"
            :key="q.url"
            class="rounded-md px-3 py-1.5 text-xs transition"
            :class="
              i === currentQuality
                ? 'bg-white/8 text-ink-3'
                : 'bg-white/12 text-ink hover:bg-white/20'
            "
            :disabled="i === currentQuality"
            @click="pick(q.url)"
          >
            {{ q.name || `画质 ${i + 1}` }}{{ i === currentQuality ? '（当前）' : '' }}
          </button>
        </div>
      </div>
      <div class="mt-5 flex flex-wrap items-center justify-center gap-2">
        <button
          v-if="canSwitchLine"
          data-testid="play-parse-next-line"
          class="rounded-md bg-accent px-4 py-2 text-sm font-medium text-on-accent hover:bg-accent-dim"
          @click="emit('nextLine')"
        >
          换个线路
        </button>
        <button
          data-testid="play-parse-back"
          class="inline-block rounded-md bg-white/10 px-4 py-2 text-sm transition hover:bg-white/16"
          @click="emit('back')"
        >
          返回
        </button>
      </div>
    </div>
  </div>
</template>
