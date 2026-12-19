import { formOf } from './deviceProfile'

/**
 * 窄屏窗口形态（按视口宽度分档），不是设备型号。
 *
 * <p>用途：判断「这个窗口该按窄屏档位排布，而不是按桌面宽窗排布」。
 * 形态由 `resolveForm` 统一算好（竖屏窄窗 narrow、横屏窄窗 compact、
 * 桌面/大屏 desktop），业务侧不要自己写 `innerWidth` 判断。
 */
export function isNarrowForm(): boolean {
  const f = formOf()
  return f === 'narrow' || f === 'compact'
}

/**
 * 视口是否横屏（宽 > 高）。
 *
 * <p>播放页「自动转横屏 = 铺满全屏」的判据要用它，避免业务组件里散写
 * `innerWidth > innerHeight`（`tests/device-profile.test.ts` 门禁）。
 */
export function isLandscapeViewport(): boolean {
  if (typeof window === 'undefined') return false
  return window.innerWidth > window.innerHeight
}
