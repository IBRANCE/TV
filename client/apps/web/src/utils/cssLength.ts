/**
 * 解析 CSS 长度值为 px。
 *
 * 为什么需要：parseFloat(getPropertyValue('--header-h')) 会把 "4rem"
 * 解析成 4 当 4px 用（calc 含 env()/var() 时干脆 NaN）—— 拿不到实测 rect
 * 的 fallback 分支必须自己做单位换算，否则根字号一大偏得更多。
 *
 * 只认 rem / px 两种可信形态；calc()/env()/空串/垃圾值一律回 fallback，
 * 因为这些值依赖元素上下文，在没有布局信息的地方算不准，宁可用保守常量。
 */
export function parseCssLengthPx(value: string, rootFontSize: number, fallback: number): number {
  if (!Number.isFinite(fallback)) return fallback
  const m = /^(\d+(?:\.\d+)?)(rem|px)$/.exec(value.trim().toLowerCase())
  // 整串匹配才认：parseFloat('4 px') 会把带空格的畸形值当 4px。
  if (!m) return fallback
  const n = Number(m[1])
  if (!Number.isFinite(n) || n < 0) return fallback
  if (m[2] !== 'rem') return n
  // 根字号本身不可信时（首帧脚本还没跑 / 浏览器隐私模式拿不到 computedStyle），
  // rem 换算出的偏移会畸大，回调用方给的保守常量；px 不依赖根字号。
  if (!Number.isFinite(rootFontSize) || rootFontSize <= 0) return fallback
  return n * rootFontSize
}
