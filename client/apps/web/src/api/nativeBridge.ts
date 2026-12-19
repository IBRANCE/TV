/**
 * 桌面端原生能力桥。
 *
 * 只保留 Linux 桌面（Tauri）用得到的能力：系统睡眠、退出应用、窗口底色。
 * 浏览器端这些函数全部返回 false / no-op，调用方按普通 Web 路径继续。
 */

import { isDesktop, tauriInvoke } from './index'

/**
 * 把当前主题的底色推给 Tauri 窗口。
 *
 * 窗口在 WebView 首帧之前/缩放时会露出这层底色，写死在 tauri.conf.json 里
 * 会在浅色主题下闪一块深 navy。读的是 `getComputedStyle(document.documentElement)`
 * —— 拿到的是**当前生效值**（主题切换靠 html 上的 data-style/data-mode 选择器，
 * 变量值会随之变化），不是 tokens.css 里那份默认值。
 */
function pushThemeToShell(): void {
  if (!isDesktop()) return
  try {
    const base = (getComputedStyle(document.documentElement)
      .getPropertyValue('--color-base') || '').trim()
    if (/^#[0-9a-f]{6}$/i.test(base)) {
      // Tauri 命令可能不存在（旧版本壳），失败就算了
      void Promise.resolve(tauriInvoke('desktop_set_window_bg', { color: base })).catch(() => {})
    }
  } catch {
    /* 忽略 */
  }
}

if (typeof window !== 'undefined') {
  window.addEventListener('meow:theme', pushThemeToShell)
  // 首帧补推一次：applyTheme 可能在模块加载前已经跑过（installThemeWatcher
  // 在 main.ts 很早的位置），那时的事件本模块收不到。
  pushThemeToShell()
}

// ---------------------------------------------------------------- 系统睡眠

/**
 * 当前环境是否可能支持"让系统睡眠"。
 *
 * 只有 Tauri 桌面端有这条命令；Web 一律返回 false。
 *
 * 这里只能判断环境，**判断不了命令是否真的存在**——比桌面端更老的安装包
 * 没有 system_sleep，invoke 会 reject，由 systemSleep() 吞掉返回 false。
 */
export function hasSystemSleep(): boolean {
  if (!isDesktop()) return false
  try {
    const w = window as unknown as {
      __TAURI_INTERNALS__?: { invoke?: unknown }
      __TAURI__?: { core?: { invoke?: unknown } }
    }
    return typeof w.__TAURI_INTERNALS__?.invoke === 'function'
      || typeof w.__TAURI__?.core?.invoke === 'function'
  } catch {
    return false
  }
}

/**
 * 请求系统进入睡眠（桌面端）。返回 false 表示当前端不支持或调用失败。
 *
 * 失败是正常形态：Windows 开了休眠的系统会改成休眠而不是睡眠
 * （powrprof 的固有行为，见 docs/38）。调用方不应把它当致命错误。
 */
export async function systemSleep(): Promise<boolean> {
  if (!hasSystemSleep()) return false
  try {
    await tauriInvoke<void>('system_sleep')
    return true
  } catch {
    return false
  }
}

// ---------------------------------------------------------------- 电源动作（休眠 / 退出应用）
//
// 见 site/docs/dev/power-actions.md。

/** PC：桌面端退出应用命令是否存在（只判运行时；老包调用时 reject）。 */
export function hasDesktopQuit(): boolean {
  // 与 hasSystemSleep 同一套运行时判据，分开命名是为了调用点语义清楚
  return hasSystemSleep()
}

/** PC：退出应用。命令会 `app.exit(0)`，进程随即退出，promise 可能不 resolve。 */
export async function desktopQuit(): Promise<boolean> {
  if (!hasDesktopQuit()) return false
  try {
    await tauriInvoke<void>('desktop_quit')
    return true
  } catch {
    return false
  }
}
