/**
 * 全局启动 / 数据遮罩（2026-12-08）。
 *
 * 两种模式：
 * - `brand`：整屏品牌背景图 + 白猫 + 文案。用于 PC 等 sidecar、Web 首屏。
 * - `data`：顶部 2px 进度条，1.5s 后升级为居中卡片。
 *   用于后端重连、源包导入这类"整页在等"的操作，页面保持可见，不整屏黑。
 *
 * 时序（体验的核心，别随手改）：
 * - 延迟 150ms 才显示：快操作直接跳过，不闪；
 * - brand 最短 500ms、硬上限 1200ms（PC 传 hardCap:false 等 sidecar）；
 * - data 最短 300ms，避免闪一下就没。
 *
 * 兼容：老内核（Chrome 66）上样式一律用长属性（top/right/bottom/left），不用 inset；
 * 只动 opacity/transform，不做 blur / 大面积 filter 动画。
 */

type Mode = 'brand' | 'data'

const DELAY_MS = 150
const BRAND_MIN_MS = 500
const BRAND_CAP_MS = 1200
const DATA_MIN_MS = 300
const DATA_CARD_MS = 1500
const FADE_MS = 240

let host: HTMLDivElement | null = null
let mode: Mode | null = null
let textEl: HTMLElement | null = null
let cardEl: HTMLElement | null = null
let pending: { mode: Mode; text: string; hardCap: boolean } | null = null
let delayTimer: number | undefined
let capTimer: number | undefined
let minTimer: number | undefined
let cardTimer: number | undefined
let minUntil = 0
let hidePending = false
let styleReady = false

function baseUrl(): string {
  return import.meta.env.BASE_URL || '/'
}

function ensureStyle(): void {
  if (styleReady || typeof document === 'undefined') return
  styleReady = true
  const style = document.createElement('style')
  style.setAttribute('data-meow-bootmask-style', '')
  style.textContent =
    '@keyframes meow-boot-spin{to{transform:rotate(360deg)}}' +
    '@media (prefers-reduced-motion: reduce){' +
    '[data-meow-bootmask]{transition:none !important}' +
    '[data-meow-bootmask] *{animation:none !important;transition:none !important}}'
  document.head.appendChild(style)
}

function mountBrand(text: string): void {
  host = document.createElement('div')
  host.setAttribute('data-meow-bootmask', 'brand')
  host.style.cssText =
    'position:fixed;top:0;right:0;bottom:0;left:0;z-index:9999;' +
    'display:flex;flex-direction:column;align-items:center;justify-content:center;' +
    `background:#12141d url(${baseUrl()}splash-bg.jpg) center/cover no-repeat;` +
    'color:#9aa4b2;font:14px/1.6 system-ui,sans-serif;opacity:0;' +
    `transition:opacity ${FADE_MS}ms ease`
  const logo = document.createElement('img')
  logo.src = `${baseUrl()}splash-cat.png`
  logo.alt = ''
  logo.style.cssText = 'width:88px;height:auto;display:block'
  const name = document.createElement('div')
  name.textContent = 'TV'
  name.style.cssText =
    'margin-top:18px;font-size:20px;font-weight:600;letter-spacing:.08em;color:#fff'
  const status = document.createElement('div')
  status.textContent = text
  status.style.cssText = 'margin-top:6px;font-size:13px'
  textEl = status
  host.append(logo, name, status)
  document.body.appendChild(host)
  // 先挂载再下一帧改 opacity，过渡才会生效（同一帧设置会直接跳到终值）
  requestAnimationFrame(() => {
    if (host) host.style.opacity = '1'
  })
}

function mountData(text: string): void {
  host = document.createElement('div')
  host.setAttribute('data-meow-bootmask', 'data')
  // 容器不拦事件：页面保持可看，只有卡片本身在等
  host.style.cssText =
    'position:fixed;top:0;right:0;bottom:0;left:0;z-index:9999;pointer-events:none'

  // 顶部细进度条：300ms 内完成的操作只会看到它（或什么都看不到）
  const bar = document.createElement('div')
  bar.style.cssText =
    'position:absolute;top:0;left:0;right:0;height:2px;overflow:hidden;' +
    'background:rgba(15,169,160,.25)'
  const fill = document.createElement('div')
  fill.style.cssText =
    'height:100%;width:100%;background:#0fa9a0;transform:scaleX(0);' +
    'transform-origin:left;transition:transform 1.2s ease'
  bar.appendChild(fill)
  host.appendChild(bar)
  requestAnimationFrame(() => {
    fill.style.transform = 'scaleX(.85)'
  })

  const spinner = document.createElement('div')
  // 不用 flex gap：老内核（Chrome 66）不支持 flex gap，会被忽略
  spinner.style.cssText =
    'width:18px;height:18px;flex:none;border-radius:50%;margin-right:10px;' +
    'border:2px solid rgba(255,255,255,.22);border-top-color:#0fa9a0;' +
    'animation:meow-boot-spin .9s linear infinite'

  const label = document.createElement('div')
  label.textContent = text
  label.style.cssText = 'font-size:13px;line-height:1.5;color:#e6e8ee'
  textEl = label

  // 1.5s 后才升级为居中卡片
  const card = document.createElement('div')
  card.setAttribute('data-meow-bootmask-card', '')
  card.style.cssText =
    'position:absolute;top:50%;left:50%;transform:translate(-50%,-50%);' +
    'display:flex;align-items:center;padding:16px 22px;border-radius:14px;' +
    'background:rgba(12,16,22,.86);box-shadow:0 12px 40px rgba(0,0,0,.4);' +
    'opacity:0;transition:opacity 200ms ease'
  card.append(spinner, label)
  host.appendChild(card)
  cardEl = card
  document.body.appendChild(host)
}

function setText(text: string): void {
  if (pending) pending.text = text
  if (textEl) textEl.textContent = text
}

function showNow(): void {
  delayTimer = undefined
  const p = pending
  pending = null
  if (!p || !document.body) return
  ensureStyle()
  if (p.mode === 'brand') mountBrand(p.text)
  else mountData(p.text)
  mode = p.mode
  minUntil = Date.now() + (p.mode === 'brand' ? BRAND_MIN_MS : DATA_MIN_MS)
  if (p.mode === 'brand') {
    if (p.hardCap) capTimer = window.setTimeout(hide, BRAND_CAP_MS)
  } else {
    cardTimer = window.setTimeout(() => {
      if (cardEl) cardEl.style.opacity = '1'
    }, DATA_CARD_MS)
  }
}

function clearTimers(): void {
  for (const t of [capTimer, minTimer, cardTimer] as Array<number | undefined>) {
    if (t) window.clearTimeout(t)
  }
  capTimer = undefined
  minTimer = undefined
  cardTimer = undefined
}

function doHide(): void {
  clearTimers()
  hidePending = false
  const el = host
  host = null
  mode = null
  textEl = null
  cardEl = null
  if (!el) return
  el.style.opacity = '0'
  window.setTimeout(() => el.remove(), FADE_MS + 20)
}

function hide(): void {
  if (pending) {
    if (delayTimer) window.clearTimeout(delayTimer)
    delayTimer = undefined
    pending = null
    return
  }
  if (!mode) return
  const wait = minUntil - Date.now()
  if (wait > 0) {
    if (hidePending) return
    hidePending = true
    minTimer = window.setTimeout(doHide, wait)
    return
  }
  doHide()
}

function show(m: Mode, text: string, hardCap: boolean): void {
  if (mode) {
    // 品牌层在场时，数据遮罩只更新文案，不抢层
    if (mode === 'brand' && m === 'data') {
      setText(text)
      return
    }
    if (mode === m) {
      setText(text)
      return
    }
    return
  }
  if (pending) {
    pending.text = text
    return
  }
  pending = { mode: m, text, hardCap }
  delayTimer = window.setTimeout(showNow, DELAY_MS)
}

/** 品牌层：数据就绪。150ms 内就绪则整层不出现（快就是最好的体验） */
function readyBrand(): void {
  if (pending && pending.mode === 'brand') {
    if (delayTimer) window.clearTimeout(delayTimer)
    delayTimer = undefined
    pending = null
    return
  }
  if (mode === 'brand') hide()
}

/** 数据遮罩专用：品牌层在场时不动它（首屏 boot 会和品牌层并行） */
function hideData(): void {
  if (mode === 'brand') return
  if (pending && pending.mode === 'brand') return
  hide()
}

export const bootMask = {
  /**
   * @param opts.hardCap 超过 1200ms 是否强制撤层。Web 用 true（页面已渲染，
   *   撤层后是骨架屏）；PC 用 false —— 遮罩下面是空白，必须等 sidecar 就绪再撤。
   */
  showBrand(text = '正在启动…', opts: { hardCap?: boolean } = {}): void {
    show('brand', text, opts.hardCap !== false)
  },
  readyBrand,
  showData(text = '正在加载…'): void {
    show('data', text, false)
  },
  hideData,
  update: setText,
  hide,
  /** 测试用：清空 DOM 与全部状态 */
  __reset(): void {
    if (delayTimer) window.clearTimeout(delayTimer)
    clearTimers()
    delayTimer = undefined
    pending = null
    hidePending = false
    host?.remove()
    host = null
    mode = null
    textEl = null
    cardEl = null
  },
}
