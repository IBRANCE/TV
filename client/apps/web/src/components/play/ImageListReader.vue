<script setup lang="ts">
/**
 * 图集阅读器：漫画/写真源的 play 返回的是图片列表，不是媒体流。
 *
 * 从 `views/PlayView.vue` 原样搬出（行为未改）：`imageIndex` 归零的规则跟着
 * 图片列表走（换片/换集必须回到第一张）。封面统一走后端代理（源站防盗链）。
 */
import { computed, ref, watch } from 'vue'
import { proxyImage } from '@/api'
import type { PlayResult } from '@/api/types'

const props = defineProps<{
  images: string[]
  title: string
  header?: PlayResult['header']
}>()

const index = ref(0)
watch(
  () => props.images,
  () => {
    index.value = 0
  },
)

const current = computed(() => proxyImage(props.images[index.value], props.header))
</script>

<template>
  <div data-testid="play-image-reader" class="absolute inset-0 flex flex-col bg-black">
    <div class="min-h-0 flex-1 overflow-auto">
      <img
        :key="index"
        data-testid="play-image-current"
        :src="current"
        :alt="`${title || '图集'} ${index + 1}/${images.length}`"
        class="mx-auto max-h-full w-auto object-contain"
      >
    </div>
    <div class="flex items-center justify-center gap-4 p-4">
      <button
        data-testid="play-image-prev"
        class="rounded-md bg-white/10 px-4 py-2 text-sm text-ink transition hover:bg-white/16 disabled:opacity-40"
        :disabled="index === 0"
        @click="index--"
      >
        上一张
      </button>
      <span class="text-sm text-ink-2">{{ index + 1 }} / {{ images.length }}</span>
      <button
        data-testid="play-image-next"
        class="rounded-md bg-white/10 px-4 py-2 text-sm text-ink transition hover:bg-white/16 disabled:opacity-40"
        :disabled="index === images.length - 1"
        @click="index++"
      >
        下一张
      </button>
    </div>
  </div>
</template>
