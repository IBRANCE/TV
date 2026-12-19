import { describe, expect, it } from 'vitest'
import { parseCssLengthPx } from '../src/utils/cssLength'

describe('parseCssLengthPx：CSS 长度字符串解析为 px', () => {
  it('4rem 按根字号换算（桌面阶梯 16/17/18px 各档）', () => {
    expect(parseCssLengthPx('4rem', 16, 56)).toBe(64)
    expect(parseCssLengthPx('4rem', 17, 56)).toBe(68)
    expect(parseCssLengthPx('4rem', 18, 56)).toBe(72)
  })

  it('3.5rem 对应窄屏顶栏档位', () => {
    expect(parseCssLengthPx('3.5rem', 16, 56)).toBe(56)
  })

  it('px 原样返回，大小写与空白容错', () => {
    expect(parseCssLengthPx('72px', 16, 56)).toBe(72)
    expect(parseCssLengthPx(' 4REM ', 16, 56)).toBe(64)
  })

  it('calc/env/var 等不可静态求解的值回 fallback', () => {
    expect(parseCssLengthPx('calc(3.5rem + env(safe-area-inset-top))', 16, 56)).toBe(56)
    expect(parseCssLengthPx('var(--x)', 16, 56)).toBe(56)
    expect(parseCssLengthPx('', 16, 56)).toBe(56)
    expect(parseCssLengthPx('garbage', 16, 56)).toBe(56)
  })

  it('负值与 NaN 回 fallback，不外泄畸形偏移', () => {
    expect(parseCssLengthPx('-4rem', 16, 56)).toBe(56)
    expect(parseCssLengthPx('NaNrem', 16, 56)).toBe(56)
  })

  it('畸形单位与空白分隔不算合法长度（旧 parseFloat 会把 4 px 当 4px）', () => {
    expect(parseCssLengthPx('4 px', 16, 56)).toBe(56)
    expect(parseCssLengthPx('4rems', 16, 56)).toBe(56)
    expect(parseCssLengthPx('4px1', 16, 56)).toBe(56)
    expect(parseCssLengthPx('+4px', 16, 56)).toBe(56)
  })

  it('根字号不可信时 rem 一律回 fallback，px 不受影响', () => {
    expect(parseCssLengthPx('4rem', 0, 56)).toBe(56)
    expect(parseCssLengthPx('4rem', Number.NaN, 56)).toBe(56)
    expect(parseCssLengthPx('4rem', Number.POSITIVE_INFINITY, 56)).toBe(56)
    expect(parseCssLengthPx('72px', 0, 56)).toBe(72)
  })
})