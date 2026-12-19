<script setup lang="ts">
import { ref } from 'vue'
import TileSelect from '@/components/common/TileSelect.vue'
import { tauriInvoke } from '@/api'
import { prefs, update } from './prefsState'
import { onOff } from './common'



/** 「再次显示关闭提示」的操作反馈（与分区说明同一档字） */
const trayHintMsg = ref('')

/**
 * 「桌面端行为」区的重置动作。
 *
 * 只清 `tray-hint-seen`：`closeToTray` 是另一个开关，重置提示不该顺手改它——
 * 用户可能只是想再看一次提示，并不想改当前关闭行为。
 */

async function resetTrayHint() {
  try {
    await tauriInvoke('desktop_reset_tray_hint')
    trayHintMsg.value = '已重置：下次点 X 会重新弹出提示'
  } catch (e: unknown) {
    trayHintMsg.value = `重置失败：${e instanceof Error ? e.message : String(e)}`
  }
}
</script>

<template>
      <div class="set-head">
        <slot name="title" />
        <span class="set-hint">Windows 桌面版 · 托盘与退出</span>
      </div>
      <div class="set-grid set-grid-narrow">
        <TileSelect data-testid="settings-desktop-close-to-tray"
          :model-value="prefs.closeToTray ? 'on' : 'off'"
          label="关闭窗口时最小化到托盘"
          :options="onOff"
          @update:model-value="(v) => update('closeToTray', v === 'on')"
        />
      </div>
      <div class="mt-2 flex flex-wrap items-center gap-2">
        <button
          class="rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover"
          @click="resetTrayHint" data-testid="settings-desktop-reset-tray-hint"
        >
          再次显示关闭提示
        </button>
        <span class="text-[11px] text-ink-3">只清除「已提示」标记，不改关闭行为</span>
      </div>
      <p v-if="trayHintMsg" class="mt-1.5 set-hint">{{ trayHintMsg }}</p>
      <p class="mt-1.5 set-hint">
        默认开：点窗口 X 只是收进系统托盘，后端与播放不会中断；想彻底退出请用托盘右键菜单。
        关掉后点 X 会直接退出应用。
      </p>

</template>
