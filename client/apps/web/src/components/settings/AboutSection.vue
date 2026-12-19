<script setup lang="ts">
// 关于分区（二期拆分）：模板整体搬自 SettingsView.vue，不改行为。状态在
// aboutState.ts；版本历史弹框（AboutDialog）也收进本组件。
import AboutDialog from '@/components/common/AboutDialog.vue'
import { appVersion } from './pluginState'
import {
  initAboutState,
  aboutNotes,
  aboutNotesBusy,
  aboutNotesErr,
  aboutNotesOpen,
  aboutOpen,
  openChangelog,
  openGuide,
  openProjectPage,
  toggleAboutNotes,
} from './aboutState'
// 弹层开关是模块级单例（aboutState.ts），离开设置页不会销毁 —— 挂载时复位，
// 否则再进来时「版本历史」弹层会自己重开（基线是 per-mount）。
initAboutState()
</script>

<template>
          <div class="set-head">
            <slot name="title" />
            <span class="set-hint">版本 · 教程指南 · 版本历史 · 项目主页</span>
          </div>
          <div class="flex flex-wrap items-center gap-2.5 text-xs">
            <span class="text-ink-3">当前版本</span>
            <span class="font-medium text-ink">v{{ appVersion }}</span>
            <span class="flex-1" />
            <button
              class="rounded-md bg-card px-3 py-1.5 text-xs text-ink-2 transition hover:bg-card-hover"
              data-testid="settings-about-guide"
              @click="openGuide"
            >
              教程指南
            </button>
            <button
              class="rounded-md bg-accent px-3 py-1.5 text-xs font-medium text-on-accent transition hover:bg-accent-dim"
              data-testid="settings-about-changelog"
              @click="aboutOpen = true"
            >
              版本历史
            </button>
            <button
              class="rounded-md bg-card px-3 py-1.5 text-xs text-ink-2 transition hover:bg-card-hover"
              data-testid="settings-about-project"
              @click="openProjectPage"
            >
              项目主页
            </button>
          </div>
          <div v-if="aboutNotesOpen" class="mt-1.5 max-h-44 overflow-y-auto rounded-md bg-field/60 px-3 py-2">
            <p v-if="aboutNotesBusy" class="text-[11px] text-ink-3">正在拉取…</p>
            <p v-else-if="aboutNotesErr" class="text-[11px] text-ink-3">{{ aboutNotesErr }}</p>
            <ul v-else class="space-y-1">
              <li
                v-for="(line, i) in aboutNotes"
                :key="i"
                class="text-[11px] leading-relaxed text-ink-2"
              >
                {{ line }}
              </li>
            </ul>
          </div>
          <!--
            本版更新（2026-12-04）：短按钮放在「当前版本」同一行，默认折叠；
            数据取版本历史里与当前版本号一致的那条。TV 上按钮可聚焦、
          -->
          <button
            type="button"
            class="flex shrink-0 items-center gap-1 rounded-md border border-line bg-field px-2 py-1 text-[11px] text-ink-3 transition hover:bg-card-hover hover:text-ink"
            :aria-expanded="aboutNotesOpen"
            title="当前版本的升级内容"
            data-testid="settings-about-notes"
            @click="toggleAboutNotes"
          >
            <svg
              class="h-3 w-3 shrink-0 transition-transform"
              :class="aboutNotesOpen ? 'rotate-90' : ''"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              stroke-width="2.5"
              aria-hidden="true"
            >
              <path d="m9 18 6-6-6-6" />
            </svg>
            本版更新
          </button>
    <!-- 关于：版本历史弹框（2026-12-04 恢复；头部日志图标打文档站完整历史） -->
    <AboutDialog
      :open="aboutOpen"
      :version="appVersion"
      @close="aboutOpen = false"
      @open-changelog="openChangelog"
    />
</template>
