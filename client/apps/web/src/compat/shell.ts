/**
 * 壳身份（`data-shell`）的唯一判据。
 *
 * ## 两种壳
 *
 * | 值 | 是什么 | 判据 |
 * |---|---|---|
 * | `tauri` | Linux 桌面端 | `__TAURI_INTERNALS__` / `__TAURI__` |
 * | `web` | 普通浏览器（开发态 / 自建服务） | 其余 |
 *
 * 身份只回答「这是哪个壳」，形态/输入/方向分别由 `data-form` /
 * `data-input` / `data-orient` 回答（见 `deviceProfile.ts`）。
 */

export type Shell = 'web' | 'tauri'

/** Tauri 运行时（全局对象由壳注入，页面地址是 http://tauri.localhost） */
export function isTauriRuntime(): boolean {
  if (typeof window === 'undefined') return false
  const w = window as unknown as Record<string, unknown>
  return '__TAURI_INTERNALS__' in w || '__TAURI__' in w
}

/** 当前壳身份。优先读 `html[data-shell]`（deviceProfile 算好的）。 */
export function currentShell(): Shell {
  if (typeof document !== 'undefined') {
    const s = document.documentElement.dataset.shell
    if (s === 'web' || s === 'tauri') return s
  }
  return isTauriRuntime() ? 'tauri' : 'web'
}

export function isDesktopShell(): boolean {
  return currentShell() === 'tauri'
}

/**
 * 主指针是否精确指针（鼠标 / 触控板）。
 *
 * 给「全屏空闲隐藏光标」这类**输入能力**用：触摸屏笔记本的 `ontouchstart`
 * 为真，但用户可能插着鼠标 —— 必须看主指针，不看有没有触摸。
 */
export function hasFinePointer(): boolean {
  try {
    return window.matchMedia?.('(pointer: fine)').matches ?? false
  } catch {
    return false
  }
}

/**
 * 宽布局（内宽 ≥768）：搜索页源栏 / 投屏面板锚定用。
 *
 * ★ 不能用 `form !== 'narrow'` 推导：640–767 的竖屏平板 form=compact，
 *   但 CSS 侧栏（`md:` = 768）还没出现，JS 却先扣掉 172px 源栏宽度，
 *   卡片会被算窄（2026-11-18 复核发现的缝隙）。
 *   768 本身就是「导航密度」的单一阈值，这里直接用它。
 */
export function isWideLayout(): boolean {
  if (typeof window === 'undefined') return false
  return window.innerWidth >= 768
}
