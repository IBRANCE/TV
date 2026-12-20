<script setup lang="ts">
import { computed } from 'vue'
import { isDesktopShell, currentShell } from '@/compat/shell'
import { useAppStore } from '@/stores/app'
import { backendErrorText, backendErrorTitle, backendProfileLine } from '@/utils/backendError'

/**
 * 后端离线主卡：**首页唯一**的错误出口。
 *
 * <p>三块错误面（网络横幅 / 本卡 / HomeView 自己的 EmptyState）互不感知，
 * 是 2026-11-30 截图里「一个页面三张贴纸」的根因。现在：
 *   · 首页离线只渲染本卡；
 *   · 横幅只在没有本卡的页面出现；
 *   · HomeView 在 `!store.online` 时不再渲染自己的错误。
 */
const props = defineProps<{
  /** PC 插件是否已安装（决定给"安装"还是"打开插件"） */
  pluginInstalled?: boolean
}>()

const emit = defineEmits<{
  (e: 'action', action: OfflineAction): void
}>()

type OfflineAction =
  | 'retry'
  | 'install'
  | 'plugin'
  | 'settings-conn'
  | 'reload'

const store = useAppStore()
const shell = currentShell()
const desktop = isDesktopShell()

const title = computed(() => backendErrorTitle({ provider: store.provider }))

const reason = computed(
  () =>
    store.error ||
    backendErrorText({
      provider: store.provider,
      shell,
      base: store.backendBase,
      detail: store.detail,
      pluginInstalled: props.pluginInstalled ?? store.pluginInstalled,
    }),
)

const profileLine = computed(() =>
  backendProfileLine({
    provider: store.provider,
    shell,
    base: store.backendBase,
    pluginInstalled: props.pluginInstalled ?? store.pluginInstalled,
  }),
)

const primary = computed<{ action: OfflineAction; label: string }>(() => {
  if (store.provider === 'desktop-plugin') {
    const installed = props.pluginInstalled ?? store.pluginInstalled
    return installed
      ? { action: 'plugin', label: '打开本机插件' }
      : { action: 'install', label: '去安装 TV 后端' }
  }
  return { action: 'retry', label: '重试' }
})

const secondary = computed<{ action: OfflineAction; label: string } | null>(() => {
  if (store.provider === 'same-origin') return { action: 'reload', label: '刷新页面' }
  if (store.provider === 'remote') {
    return { action: 'settings-conn', label: '连接设置' }
  }
  return null
})

const showInstallHint = computed(() => desktop && store.provider === 'desktop-plugin' && !(props.pluginInstalled ?? store.pluginInstalled))
</script>

<template>
  <div
    class="mx-auto mt-10 w-full max-w-xl rounded-panel border border-hot/30 bg-card-sunken px-6 py-6 text-center"
  >
    <div class="mx-auto grid h-10 w-10 place-items-center rounded-full bg-hot/15 text-hot">
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" class="h-5 w-5">
        <path d="M12 8v5" stroke-linecap="round" />
        <circle cx="12" cy="16.5" r="0.6" fill="currentColor" stroke="none" />
        <path d="M10.3 3.9 2.6 17.1A2 2 0 0 0 4.3 20h15.4a2 2 0 0 0 1.7-2.9L13.7 3.9a2 2 0 0 0-3.4 0Z" />
      </svg>
    </div>

    <div class="mt-3 text-[length:var(--fs-lg)] font-semibold text-hot">{{ title }}</div>
    <p class="mt-2 text-sm leading-relaxed text-ink-2">{{ reason }}</p>
    <p v-if="profileLine" class="mt-2 break-all font-mono text-[11px] text-ink-3">
      {{ profileLine }}
    </p>

    <p v-if="showInstallHint" class="mt-3 text-xs leading-relaxed text-ink-3">
      应用本身不含后端。步骤：设置页 → 配插件源 → 点「下载」；装完会自动启动，不用重启应用。
    </p>

    <div class="mt-5 flex flex-wrap items-center justify-center gap-2.5">
      <button
        type="button"
        class="rounded-md bg-accent px-4 py-2 text-sm font-medium text-on-accent transition hover:bg-accent-dim"
        @click="emit('action', primary.action)"
      >
        {{ primary.label }}
      </button>
      <button
        v-if="secondary"
        type="button"
        class="rounded-md bg-card px-4 py-2 text-sm transition hover:bg-card-hover"
        @click="emit('action', secondary.action)"
      >
        {{ secondary.label }}
      </button>
    </div>
  </div>
</template>
