<script setup lang="ts">
/**
 * 投屏面板：搜索局域网设备 + 选中推送 + 状态提示。
 *
 * 从 `views/PlayView.vue` 的 `#overlay` 原样搬出（行为未改）。宽屏锚到右上角
 * 触发按钮（`anchored` + `panelStyle` 由投屏域算好），窄屏/TV 居中。
 */
import type { CSSProperties } from 'vue'
import type { CastDev } from '@/composables/play/castState'

defineProps<{
  searching: boolean
  busy: boolean
  groups: Array<{ kind: string; title: string; items: CastDev[] }>
  msg: string
  anchored: boolean
  panelStyle: CSSProperties
  /** 上次投屏设备的 key（标「上次」用） */
  lastKey: string
}>()

const emit = defineEmits<{
  close: []
  pick: [device: CastDev]
}>()

/** 设备身份：与投屏域的 castDeviceKey 同口径（面板只做展示匹配） */
function deviceKey(d: CastDev): string {
  return d.udn || d.controlUrl || d.base || d.host || d.name
}
</script>

<template>
  <div
    data-testid="play-cast-panel"
    class="pointer-events-auto absolute z-[135] flex max-h-[calc(100dvh-2rem)] w-[22rem] max-w-[calc(100%-2rem)] flex-col rounded-xl border border-white/10 bg-black/92 p-4 text-ink shadow-2xl backdrop-blur-xl"
    :class="anchored ? '' : 'left-1/2 top-1/2 -translate-x-1/2 -translate-y-1/2'"
    :style="panelStyle"
  >
    <div class="mb-2 flex shrink-0 items-center gap-2">
      <span class="flex-1 text-sm font-medium">投屏到电视</span>
      <button
        data-testid="play-cast-close"
        class="rounded px-2 py-0.5 text-xs text-ink-3 hover:bg-white/10"
        @click="emit('close')"
      >
        关闭
      </button>
    </div>
    <div class="min-h-0 flex-1 overflow-y-auto pr-1">
      <p v-if="searching" data-testid="play-cast-searching" class="py-4 text-center text-xs text-ink-3">
        正在搜索局域网设备…
      </p>
      <div v-else-if="groups.length" class="space-y-2">
        <div v-for="g in groups" :key="g.kind" data-testid="play-cast-group">
          <p class="px-2 pb-1 text-[10px] text-ink-3">{{ g.title }}</p>
          <div class="space-y-1">
            <button
              v-for="d in g.items"
              :key="d.controlUrl"
              data-testid="play-cast-device"
              class="flex w-full items-center gap-2 rounded-lg px-3 py-2 text-left text-sm transition hover:bg-white/10 disabled:opacity-50"
              :disabled="busy"
              @click="emit('pick', d)"
            >
              <svg class="h-4 w-4 shrink-0 text-accent" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <rect x="2" y="6" width="20" height="12" rx="2" />
                <path d="M8 20h8" />
              </svg>
              <span class="min-w-0 flex-1 truncate">{{ d.name }}</span>
              <span
                v-if="lastKey && deviceKey(d) === lastKey"
                class="shrink-0 rounded bg-white/10 px-1 py-0.5 text-[10px] text-white/70"
              >
                上次
              </span>
              <span
                v-if="d.kind === 'meow'"
                class="shrink-0 rounded bg-accent/20 px-1 py-0.5 text-[10px] text-accent"
              >
                TV
              </span>
              <span class="text-[11px] text-ink-3">{{ d.host }}</span>
            </button>
          </div>
        </div>
      </div>
      <p
        v-if="msg"
        data-testid="play-cast-msg"
        class="mt-2 text-xs"
        :class="msg.startsWith('已投') ? 'text-ok' : 'text-hot'"
      >
        {{ msg }}
      </p>
    </div>
    <p v-if="!searching" class="mt-2 shrink-0 text-[11px] leading-relaxed text-ink-3">
      电视需支持 DLNA 投屏。片源会经后端代理转发，避免电视直连源站被 Referer 校验拦掉。
      打开这个面板后本机也会开启接收（可被别的设备投到）；Windows 首次可能弹防火墙，请允许。
    </p>
  </div>
</template>
