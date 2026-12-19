/**
 * 设备档案：开机算一次，写到 `<html>`，全应用只读。
 *
 * ## 输出
 *
 * | 属性 | 取值 | 谁用 |
 * |---|---|---|
 * | `data-shell` | `web` / `tauri` | 端专属入口（托盘/原生能力） |
 * | `data-form` | `narrow` / `compact` / `desktop` | **只影响布局密度**（列数/双栏/按钮显隐） |
 * | `data-orient` | `portrait` / `landscape` | 替代四套方向判据 |
 * | `data-input` | `touch` / `key` | 由 `inputModality` 维护（焦点环） |
 *
 * ## 红线
 *
 * 形态（form）**只允许影响布局**，永远不许影响功能可用性。
 * 768 边界存在歧义设备 —— 形态只能近似。
 *
 * ## 何时更新
 *
 * resize / 旋转只改属性（debounce 100ms），不重建组件。
 */

import { isTauriRuntime, type Shell } from './shell'

export type Form = 'narrow' | 'compact' | 'desktop'
export type Orient = 'portrait' | 'landscape'

/**
 * 壳 → 前端的缩放档位变化事件名。
 *
 * 与 Rust `install_scale_watcher` 派发的 CustomEvent 同源；两端字面量由
 * tests/ui-scale.test.ts 的源码契约同时锁住，改名必须一起改。
 */
export const SCALE_CHANGED_EVENT = 'meow-scale-changed'

/** 视口 → 形态（纯函数，方便单测与门禁） */
export function resolveForm(width: number, height: number, finePointer: boolean): Form {
  const landscape = width >= height
  const short = Math.min(width, height)
  if (!landscape) return short < 640 ? 'narrow' : 'compact'
  if (short < 480) return 'compact'
  return 'desktop'
}

/**
 * 是否存在**任意**精确指针（鼠标/触控板）。
 *
 * 与 `(pointer: fine)` 的区别：`any-pointer` 在「触摸屏 + 鼠标」设备上也为真。
 */
export function hasAnyFinePointer(): boolean {
  if (typeof window === 'undefined') return true
  try {
    return window.matchMedia?.('(any-pointer: fine)').matches ?? true
  } catch {
    /* 老内核不支持 matchMedia：按有鼠标处理（宁可多显示功能入口） */
    return true
  }
}

function dimensions(): { width: number; height: number } {
  if (typeof window === 'undefined') return { width: 0, height: 0 }
  return { width: window.innerWidth, height: window.innerHeight }
}

function write(): void {
  if (typeof document === 'undefined') return
  const root = document.documentElement
  const { width, height } = dimensions()
  const shell: Shell = isTauriRuntime() ? 'tauri' : 'web'
  root.dataset.shell = shell
  root.dataset.form = resolveForm(width, height, hasAnyFinePointer())
  root.dataset.orient = width >= height ? 'landscape' : 'portrait'
}

/** 业务侧只读的形态（未安装时现算，保证单测/首屏前一致） */
export function formOf(): Form {
  if (typeof document !== 'undefined') {
    const f = document.documentElement.dataset.form
    if (f === 'narrow' || f === 'compact' || f === 'desktop') return f
  }
  const { width, height } = dimensions()
  return resolveForm(width, height, hasAnyFinePointer())
}

/**
 * 矮视口（窄屏横屏）：与 CSS `@media (max-height: 520px)` 同源。
 * 用于「首屏只铺 2 行 / 行距收紧」的 JS 侧判据。
 */
export function isShortViewport(): boolean {
  if (typeof window === 'undefined') return false
  return window.innerHeight < 520
}

export function orientOf(): Orient {
  if (typeof document !== 'undefined') {
    const o = document.documentElement.dataset.orient
    if (o === 'portrait' || o === 'landscape') return o
  }
  const { width, height } = dimensions()
  return width >= height ? 'landscape' : 'portrait'
}

let installed = false
let timer: number | undefined

function schedule(): void {
  if (typeof window === 'undefined') return
  window.clearTimeout(timer)
  timer = window.setTimeout(write, 100)
}

/*
 * ── 系统缩放档位变化自愈（Tauri 壳 / Hyprland 分数缩放）─────────────
 *
 * 用户在系统里改缩放档位（如 1.0 → 1.25）时，WebView 拿到的 CSS 视口与
 * devicePixelRatio 会同时变，但**不一定**伴随一次 resize 事件——WebKitGTK 在
 * 部分场景只换 raster 缓存不重排，表现为字号/布局停留在旧档。这里提供两条
 * 触发路径，汇入同一个 100ms 防抖（幂等：重复触发只是把同一批值再写一遍）：
 *
 * ① matchMedia('(resolution: Ndppx)') 变化 —— 通用浏览器路径。本仓库没有
 *    把 devicePixelRatio 当布局判据（device-adaptive.md §8.2），这里它只是
 *    "档位变了"的**变化信号**，且只监听不读取做判断，判据仍全部来自视口。
 * ② Rust 壳派发的 CustomEvent(SCALE_CHANGED_EVENT, {detail:{scale}}) ——
 *    壳侧在 monitor scale 变更时主动通知；它可能先于或晚于 ①，防抖合并。
 *
 * web 壳的浏览器里 dpr 不会中途变化，①只在 Tauri 壳注册；②的事件本来
 * 就只可能来自壳，web 侧注册监听是无害的空转（也方便单测直接派发）。
 *
 * ★ 这里不做任何物理像素取整假设：Tauri 窗口尺寸是逻辑像素，write() 用的
 *   innerWidth/innerHeight 已经是缩放后的 CSS 视口。
 */
let scaleTimer: number | undefined
let dprMq: MediaQueryList | undefined

function forceReflow(): void {
  if (typeof document === 'undefined') return
  // 读取一个布局值强制同步 flush：WebKitGTK 换缩放档后可能持有旧的
  // raster/布局缓存，读 offsetWidth 会把队列里的失效立即落成一次真实重排。
  void document.documentElement.offsetWidth
}

function handleScaleChange(): void {
  if (typeof window === 'undefined') return
  window.clearTimeout(scaleTimer)
  scaleTimer = window.setTimeout(() => {
    write()
    forceReflow()
    // 档位变了，旧分辨率查询已失配，按新 dpr 重新武装监听
    watchDpr()
    // 弹幕画布/卡片列/播放器等模块只听 window resize（各自缓存 dpr 或列数），
    // 缩放档变化不一定伴随 resize 事件，这里补派一次让它们统一刷新。
    // deviceProfile 自己的 resize 监听也会被触发，但 write() 幂等且防抖，无害。
    window.dispatchEvent(new Event('resize'))
  }, 100)
}

function onDprChange(): void {
  handleScaleChange()
}

function watchDpr(): void {
  if (typeof window === 'undefined' || !window.matchMedia) return
  const dpr = window.devicePixelRatio || 1
  try {
    dprMq?.removeEventListener?.('change', onDprChange)
  } catch {
    /* 老内核没有 removeEventListener：留着旧监听也无害，防抖兜底 */
  }
  try {
    dprMq = window.matchMedia(`(resolution: ${dpr}dppx)`)
    dprMq.addEventListener?.('change', onDprChange)
  } catch {
    /* 不支持 resolution 查询：完全依赖壳的 SCALE_CHANGED_EVENT 事件 */
    dprMq = undefined
  }
}

export function installDeviceProfile(): void {
  if (installed) return
  installed = true
  write()
  if (typeof window === 'undefined') return
  window.addEventListener('resize', schedule, { passive: true })
  window.addEventListener('orientationchange', schedule)
  window.addEventListener(SCALE_CHANGED_EVENT, handleScaleChange)
  if (isTauriRuntime()) watchDpr()
}

/** 业务/壳侧主动触发一次重算（同步，不走防抖）：缩放档位变化后的补偿入口 */
export function refreshDeviceProfile(): void {
  write()
  forceReflow()
  // dpr 监听与安装时同口径：只在 Tauri 壳武装（web 壳 dpr 不变）
  if (isTauriRuntime()) watchDpr()
}

// 模块评估即安装（main.ts 第一行 import），保证首屏渲染前 data-* 已就位。
installDeviceProfile()
