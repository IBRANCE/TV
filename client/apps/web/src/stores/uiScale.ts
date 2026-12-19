/**
 * 界面缩放偏好 → `html[data-ui-scale]`。
 *
 * prefs.uiScale 存倍率档位（UI_SCALES，白名单在 prefs.ts），本模块只负责
 * 把值落到 `<html>` 的 data 属性；真正的根字号计算全部在 tokens.css 的
 * `html[data-ui-scale=…]` 选择器里（基准 16px × 倍率，无按视口自动阶梯）。
 *
 * ★ 为什么不在这里用 JS 写 font-size / 行内 CSS 变量：换肤三坑第一条
 *   （Chromium 只改根元素自定义属性时，已渲染元素的依赖样式不重算），
 *   data 属性 + 选择器匹配变化才正规触发样式失效，与 stores/theme.ts
 *   切 data-style/data-mode 是同一套可靠路径。
 */

import { UI_SCALES, getPrefs } from './prefs'

/** 合法档位判断（非白名单值一律按 1 处理：不写属性 = 无缩放） */
export function isUiScale(v: unknown): boolean {
  return typeof v === 'number' && (UI_SCALES as readonly number[]).includes(v)
}

/**
 * 应用一档缩放。scale=1 时**删除**属性而不是写 '1'：tokens.css 没有
 * data-ui-scale='1' 的规则，缺省就是基准字号，少一条要维护的等值规则。
 */
export function applyUiScale(scale: unknown): void {
  if (typeof document === 'undefined') return
  const root = document.documentElement
  if (isUiScale(scale) && scale !== 1) {
    root.dataset.uiScale = String(scale)
  } else {
    delete root.dataset.uiScale
  }
}

/** 从 prefs 读一次并应用（启动 / 恢复备份 / 远端设置合并后都会走到） */
export function syncUiScaleFromPrefs(): void {
  applyUiScale(getPrefs().uiScale)
}

/**
 * 启动时挂一次：应用当前偏好 + 监听 `meow:prefs` 变化。返回注销函数。
 *
 * 与 deviceProfile 一样模块评估即安装（main.ts 早于业务 import），
 * 保证首帧脚本（index.html）之后、Vue 挂载前属性已就位。
 */
export function installUiScaleWatcher(): () => void {
  syncUiScaleFromPrefs()
  const onPrefs = () => syncUiScaleFromPrefs()
  window.addEventListener('meow:prefs', onPrefs)
  return () => {
    window.removeEventListener('meow:prefs', onPrefs)
  }
}

installUiScaleWatcher()
