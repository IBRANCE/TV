<script setup lang="ts">
import TileSelect from '@/components/common/TileSelect.vue'
import { type Prefs } from '@/stores/prefs'
import { prefs, update } from './prefsState'
import { onOff } from './common'



/*
 * 画面模式（2026-11-30 用户要求对齐大厂 App 的画面控制）：
 * 自适应 / 填充 / 拉伸 / 拉高 / 拉宽。
 * 「拉高 / 拉宽」= 以高 / 宽为基准等比缩放（电视盒子的叫法），
 * 与播放页「更多 → 画面」是同一份偏好。
 * ★ 原「100%（原始像素）」已删除：1080p 片源只显示中心一块，用户实测没场景。
 */
const fitOptions = [
  { value: 'contain', label: '自适应', hint: '等比缩放完整显示，多出的边留黑（默认）' },
  { value: 'cover', label: '填充', hint: '等比放大到铺满，超出部分裁掉' },
  { value: 'fill', label: '拉伸', hint: '非等比铺满，画面会变形' },
  { value: 'stretchHigh', label: '拉高', hint: '按高度撑满，宽度按比例（左右可能留黑或被裁）' },
  { value: 'stretchWide', label: '拉宽', hint: '按宽度撑满，高度按比例（上下可能留黑或被裁）' },
]
/**
 * 缓冲策略（2026-12-05）。
 *
 * 默认 auto：按设备内存动态给上限，慢源自动加 60s 并降低判死门槛；
 * low 保留旧档给低配盒子；aggressive 只在桌面/≥6GB 设备生效。
 */
const bufferOptions = [
  { value: 'auto', label: '自动', hint: '按设备内存分配；慢源自动多缓冲（推荐）' },
  { value: 'low', label: '省内存', hint: '固定 48MB 上限，适合 1~2GB 老盒子' },
  { value: 'aggressive', label: '激进', hint: '更多缓冲，仅桌面或 ≥6GB 设备生效' },
]

/** 片头片尾跳过秒数，0 = 关闭 */
const skipOptions = [
  { value: 0, label: '不跳' },
  ...[15, 30, 45, 60, 90, 120].map((v) => ({ value: v, label: `${v} 秒` })),
]
/** 跳过提示的倒计时：0 = 点了立刻跳，其余是等待秒数 */
const skipCdOptions = [
  { value: 0, label: '立即跳' },
  ...[3, 5, 10, 15].map((v) => ({ value: v, label: `${v} 秒` })),
]
/**
 * 无声时的记忆选择（2026-11-24）。
 *
 * 播放页的提示条点过一次会记住（native/transcode），但以前**没有出口**，
 * 用户想改回"每次询问"只能清数据。这里补上设置项。
 */
const silentActionOptions = [
  { value: 'ask', label: '每次询问' },
  { value: 'native', label: '原生播放' },
  { value: 'transcode', label: '转码' },
]

/** 自动播放效果：三态（立即 / 倒计时 / 不自动） */
const autoPlayOptions = [
  { value: 'immediate', label: '立即播放' },
  { value: 'countdown', label: '倒计时' },
  { value: 'off', label: '不自动' },
]
/** 倒计时秒数可选项 */
const autoDelayOptions = [3, 5, 8, 10, 15].map((v) => ({ value: v, label: `${v} 秒` }))
</script>

<template>
      <div class="set-head">
        <slot name="title" />
        <span class="set-hint">画面适配 · 连播 · 片头片尾</span>
      </div>

      <div class="set-grid">
        <TileSelect
          :model-value="prefs.videoFit" data-testid="settings-play-fit"
          label="画面缩放"
          :options="fitOptions"
          @update:model-value="(v) => update('videoFit', v as Prefs['videoFit'])"
        />
        <TileSelect
          :model-value="prefs.autoNextMode" data-testid="settings-play-autonext"
          label="自动连播"
          :options="autoPlayOptions"
          @update:model-value="(v) => update('autoNextMode', v as Prefs['autoNextMode'])"
        />
        <TileSelect
          v-if="prefs.autoNextMode === 'countdown'"
          :model-value="prefs.autoNextDelay"
          label="连播倒计时"
          :options="autoDelayOptions"
          @update:model-value="(v) => update('autoNextDelay', Number(v))"
        />
        <TileSelect
          :model-value="prefs.skipIntro" data-testid="settings-play-skip-intro"
          label="跳过片头"
          :options="skipOptions"
          @update:model-value="(v) => update('skipIntro', Number(v))"
        />
        <TileSelect
          :model-value="prefs.skipOutro" data-testid="settings-play-skip-outro"
          label="跳过片尾"
          :options="skipOptions"
          @update:model-value="(v) => update('skipOutro', Number(v))"
        />
        <TileSelect
          :model-value="prefs.skipCountdown" data-testid="settings-play-skip-countdown"
          label="跳过前倒计时"
          :options="skipCdOptions"
          @update:model-value="(v) => update('skipCountdown', Number(v))"
        />
        <TileSelect
          :model-value="prefs.skipMiddle ? 'on' : 'off'"
          label="跳过中插广告"
          :options="onOff"
          @update:model-value="(v) => update('skipMiddle', v === 'on')"
        />
        <!--
          无声时的记忆选择（2026-11-24）：提示条点过一次会记住，
          必须给一个改回「每次询问」的出口，否则一次误点永久生效。
        -->
        <TileSelect
          :model-value="prefs.silentAction" data-testid="settings-play-silent-action"
          label="音轨解不了时"
          :options="silentActionOptions"
          @update:model-value="(v) => update('silentAction', v as 'ask' | 'native' | 'transcode')"
        />
        <!--
          TV 上控制栏会自动隐藏，想知道播到哪只能按键唤出。
          右上角信息 = 播放中显示进度、暂停时显示本机时间；底部迷你条给
          想一直看到位置的人（默认都关，不挡画面）。
        -->
        <TileSelect
          :model-value="prefs.showTimeBadge ? 'on' : 'off'"
          label="右上角信息"
          :options="onOff"
          @update:model-value="(v) => update('showTimeBadge', v === 'on')"
        />
        <TileSelect
          :model-value="prefs.showMiniProgress ? 'on' : 'off'"
          label="底部迷你进度条"
          :options="onOff"
          @update:model-value="(v) => update('showMiniProgress', v === 'on')"
        />
        <!--
          缓冲策略（2026-12-05）：慢源不换线的关键开关。
          auto 会按设备内存给上限，并在检测到"下载跟不上播放"时自动加缓冲、
          降码率、放宽判死；low 是旧档，给低配盒子兜底。
        -->
        <TileSelect
          :model-value="prefs.bufferMode" data-testid="settings-play-buffer"
          label="缓冲策略"
          :options="bufferOptions"
          @update:model-value="(v) => update('bufferMode', v as 'auto' | 'low' | 'aggressive')"
        />
        <!--
          慢时自动临时降清晰度：只在源提供多码率时生效，hls.js 在网络恢复后
          会自动升回原档。关掉它 = 宁可卡也不接受画质波动（部分用户口径）。
        -->
        <TileSelect
          :model-value="prefs.autoDownshift ? 'on' : 'off'"
          label="慢时自动降清晰度"
          :options="onOff"
          @update:model-value="(v) => update('autoDownshift', v === 'on')"
        />
      </div>
      <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
        「跳过片头/片尾」是没手动标记时的默认秒数；播放器里点「片头/片尾」按钮可按剧精确标记。
        倒计时选「立即跳」则不留反应时间。
      </p>
      <p class="mt-1 text-[11px] leading-relaxed text-ink-3">
        「跳过中插广告」只对源站给了 <code class="rounded bg-field px-1">skips</code>
        中插区间的片生效，默认关闭——中插在正片中间，区间标错会吞掉剧情。
      </p>
      <p class="mt-1 text-[11px] leading-relaxed text-ink-3">
        「右上角信息」播放中显示进度、暂停时显示本机时间；「底部迷你进度条」
        是常驻显示，控制栏隐藏时也能看到位置。迷你条只在控制栏隐藏时出现，
        避免与底栏自带的进度条重复。
      </p>


</template>
