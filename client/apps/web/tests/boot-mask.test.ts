/**
 * bootMask 体验门禁（2026-12-08）。
 *
 * 锁的是时序，不是像素：
 * - 150ms 内完成 → 整层不出现（快就是最好的体验）；
 * - brand 最短 500ms、Web 硬上限 1200ms（PC 传 hardCap:false 等 sidecar）；
 * - data 最短 300ms、1.5s 升级居中卡片；
 * - TV 不显示 brand，data 用左下角胶囊；
 * - 品牌层在场时 data 只更新文案、不抢层（首屏 boot 与品牌层并行）。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { bootMask } from '../src/utils/bootMask'

function mask(): HTMLElement | null {
  return document.querySelector('[data-meow-bootmask]')
}

beforeEach(() => {
  vi.useFakeTimers()
  bootMask.__reset()
  document.body.innerHTML = ''
  delete document.documentElement.dataset.shell
})

afterEach(() => {
  bootMask.__reset()
  document.body.innerHTML = ''
  vi.useRealTimers()
})

describe('brand 品牌层', () => {
  it('150ms 内就绪：整层不出现', () => {
    bootMask.showBrand('正在加载…')
    vi.advanceTimersByTime(100)
    expect(mask()).toBeNull()
    bootMask.readyBrand()
    vi.advanceTimersByTime(600)
    expect(mask()).toBeNull()
  })

  it('超过 150ms 才出现，最短显示 500ms', () => {
    bootMask.showBrand('正在加载…')
    vi.advanceTimersByTime(160)
    expect(mask()?.getAttribute('data-meow-bootmask')).toBe('brand')
    expect(mask()?.textContent).toContain('TV')

    // 200ms 时就绪：仍在最短显示期，不能撤
    vi.advanceTimersByTime(40)
    bootMask.readyBrand()
    vi.advanceTimersByTime(450)
    expect(mask()).not.toBeNull()
    // 最短期到点后开始淡出，再等淡出完成
    vi.advanceTimersByTime(300)
    expect(mask()).toBeNull()
  })

  it('Web 硬上限 1200ms：数据没就绪也撤', () => {
    bootMask.showBrand('正在加载…')
    vi.advanceTimersByTime(150 + 1200 + 300)
    expect(mask()).toBeNull()
  })

  it('PC 传 hardCap:false：一直等到显式 hide', () => {
    bootMask.showBrand('正在启动后端…', { hardCap: false })
    vi.advanceTimersByTime(150 + 5000)
    expect(mask()).not.toBeNull()
    bootMask.hide()
    vi.advanceTimersByTime(300)
    expect(mask()).toBeNull()
  })

  it('update 只改文案，不重建整层', () => {
    bootMask.showBrand('正在启动后端…')
    vi.advanceTimersByTime(160)
    const el = mask()
    bootMask.update('正在初始化运行时…')
    expect(mask()).toBe(el)
    expect(mask()?.textContent).toContain('正在初始化运行时…')
  })
})

describe('data 数据遮罩', () => {
  it('150ms 后才出现；1.5s 升级居中卡片', () => {
    bootMask.showData('正在连接后端…')
    vi.advanceTimersByTime(100)
    expect(mask()).toBeNull()

    vi.advanceTimersByTime(60)
    expect(mask()?.getAttribute('data-meow-bootmask')).toBe('data')
    const card = mask()?.querySelector('[data-meow-bootmask-card]') as HTMLElement | null
    expect(card).toBeTruthy()

    vi.advanceTimersByTime(1500)
    expect(card?.getAttribute('style')).toContain('opacity: 1')
  })

  it('快操作：显示后立刻隐藏，也会撑满最短 300ms', () => {
    bootMask.showData('正在连接后端…')
    vi.advanceTimersByTime(160)
    bootMask.hideData()
    vi.advanceTimersByTime(200)
    expect(mask()).not.toBeNull()
    vi.advanceTimersByTime(500)
    expect(mask()).toBeNull()
  })

  it('品牌层在场时只更新文案，不抢层也不误撤品牌层', () => {
    bootMask.showBrand('正在加载…')
    vi.advanceTimersByTime(160)
    bootMask.showData('正在连接后端…')
    expect(mask()?.getAttribute('data-meow-bootmask')).toBe('brand')
    expect(mask()?.textContent).toContain('正在连接后端…')
    bootMask.hideData()
    expect(mask()).not.toBeNull()
  })
})
