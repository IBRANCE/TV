<script setup lang="ts">
import { watch } from 'vue'
import TileSelect from '@/components/common/TileSelect.vue'
import ToggleSwitch from '@/components/common/ToggleSwitch.vue'
import { useCardCols } from '@/composables/useCardCols'
import WallpaperPicker from '@/components/common/WallpaperPicker.vue'
import { THEME_MODES, THEME_STYLES, resolveMode } from '@/stores/theme'
import { UI_SCALES, type Prefs } from '@/stores/prefs'
import { prefs, update } from './prefsState'



/**
 * 首页在本机实际会显示几列。
 * 设置项只是上限，窄屏会自动减少 —— 不把结果直接写出来，
 * 用户会以为设了 8 却只有 4 是坏了。
 */
const { cols: localCols, update: refreshCols } = useCardCols({
  max: () => prefs.value.homeCols,
})
watch(
  () => prefs.value.homeCols,
  () => refreshCols(),
)

const colsOptions = [3, 4, 5, 6, 7, 8, 10].map((v) => ({
  value: v,
  label: v === 10 ? '10 列（电视）' : `${v} 列`,
}))

// ---------------------------------------------------------------- 外观

/** 主题风格：九套，每套都有浅/深两档（见 stores/theme.ts） */
const themeOptions = THEME_STYLES.map((t) => ({
  value: t.value,
  label: t.label,
  hint: t.hint,
  swatch: t.swatch,
}))
/** 明暗：浅色 / 深色 / 跟随系统 */
const modeOptions = THEME_MODES.map((m) => ({ value: m.value, label: m.label }))
/** 背景模糊档位 */
const blurOptions = [
  { value: 0, label: '关' },
  { value: 2, label: '轻' },
  { value: 6, label: '中' },
  { value: 12, label: '强' },
]
/**
 * 界面缩放：根字号倍率（档位白名单在 prefs.ts 的 UI_SCALES，单点真源）。
 *
 * 只做手工补偿：不再按视口自动抬根字号（那样 1080p@100% 就是 18px，
 * 分数缩放下还会与 dpr 同向叠加，而模板里的 px 字号不跟随）。
 * 100% 必须保留：它是「调过想回默认」的唯一出口。
 */
function uiScaleHint(v: number): string {
  if (v === 1) return '默认 16px 基准，不自动缩放'
  if (v < 1) return '更小的字号，同屏塞下更多内容'
  return '手工放大的字号，按观看距离自选'
}

const uiScaleOptions = UI_SCALES.map((v) => ({
  value: v,
  label: `${Math.round(v * 100)}%`,
  hint: uiScaleHint(v),
}))
/**
 * 壁纸可见度：越高背景越清楚，卡片越透。
 *
 * ★ 卡片透明度只有 4 档（CSS 的 data-wp 0..3，见 App.vue 的 wpLevel），
 *   所以 85% 与 100% 的**卡片**是同一档；区别在蒙层（App.vue 的 scrim）：
 *   它按可见度连续取值，100% 时浅色壁纸的蒙层只剩 8%，图基本是原样。
 */
const wallpaperOpacityOptions = [
  { value: 0.2, label: '25%' },
  { value: 0.4, label: '45%' },
  { value: 0.6, label: '65%' },
  { value: 0.85, label: '85%' },
  // 100%：卡片不压暗壁纸，蒙层也最薄 —— 想要"图能看清"就选这档
  { value: 1, label: '100%' },
]
</script>

<template>
      <div class="set-head">
        <slot name="title" />
        <span class="set-hint">主题配色 · 界面缩放 · 列表密度 · 背景图</span>
      </div>

      <div class="set-grid">
        <TileSelect
          :model-value="prefs.themeStyle" data-testid="settings-appearance-theme"
          label="主题"
          :options="themeOptions"
          @update:model-value="(v) => update('themeStyle', v as Prefs['themeStyle'])"
        />
        <TileSelect
          :model-value="prefs.themeMode" data-testid="settings-appearance-mode"
          label="明暗"
          :options="modeOptions"
          @update:model-value="(v) => update('themeMode', v as Prefs['themeMode'])"
        />
        <TileSelect
          :model-value="prefs.wallpaperBlur" data-testid="settings-appearance-wallpaper-blur"
          label="背景模糊"
          :options="blurOptions"
          @update:model-value="(v) => update('wallpaperBlur', Number(v))"
        />
        <TileSelect
          :model-value="prefs.wallpaperOpacity" data-testid="settings-appearance-wallpaper-opacity"
          label="壁纸可见度"
          :options="wallpaperOpacityOptions"
          @update:model-value="(v) => update('wallpaperOpacity', Number(v))"
        />
        <TileSelect
          :model-value="prefs.uiScale" data-testid="settings-appearance-ui-scale"
          label="界面缩放"
          :options="uiScaleOptions"
          @update:model-value="(v) => update('uiScale', Number(v))"
        />
        <!-- 列数上限从原「浏览与搜索」区搬来：它是"首页长什么样"，属于外观 -->
        <TileSelect
          :model-value="prefs.homeCols" data-testid="settings-appearance-home-cols"
          label="列数上限"
          :options="colsOptions"
          @update:model-value="(v) => update('homeCols', Number(v))"
        />
      </div>
      <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
        「列数上限」是上限不是结果：实际列数由屏幕宽度决定，窄屏会自动减少。
        上限 {{ prefs.homeCols }} 列 · 本机当前 {{ localCols }} 列。
      </p>

      <!-- 首页首屏形态：有续播才有卡，关掉则直接进片墙 -->
      <div class="set-sub mt-3">
        <span class="font-medium text-ink-2">首页续播卡</span>
        <span>顶部显示「继续观看」+ 剧情简介；没有观看记录时本来就不显示</span>
        <label class="ml-auto flex items-center gap-2 text-[11px] text-ink-3">
          <span>显示</span>
          <ToggleSwitch
            :model-value="prefs.homeHero" data-testid="settings-appearance-home-hero"
            label="首页续播卡"
            @update:model-value="(v) => update('homeHero', v)"
          />
        </label>
      </div>

      <div class="set-sub mt-3">
        <span class="font-medium text-ink-2">背景图</span>
        <span>播放页不使用背景</span>
        <!-- 可见度调高时文字对比度确实会下降，明说比让用户自己发现好 -->
        <span v-if="prefs.wallpaperOpacity >= 0.6" class="text-warn">
          可见度较高，浅色主题下小字可能偏淡
        </span>
      </div>
      <WallpaperPicker
        :model-value="prefs.wallpaper"
        :blur="prefs.wallpaperBlur"
        :mode="resolveMode(prefs.themeMode)"
        @update:model-value="(v) => update('wallpaper', v)"
      />

</template>
