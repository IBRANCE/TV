import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 直播页返回键与桌面窗口控件重叠（issue #22 第 1 条，2026-12-02）。
 *
 * 现象：Windows PC 进直播页，左上角「返回」点不动，实际点到的是关闭/最小化。
 *
 * 根因：Tauri 壳在播放页与直播页挂 `DesktopTopChrome`，左上角
 * `left-2 top-2 w-24 h-9` 是红黄绿的常驻热区（悬停才显形，opacity-0 时
 * 依然吃 pointerdown）；直播页返回键原本也在 `left-4`，正好落在热区里。
 * 点播页顶栏用 `isDesktopShell() ? 'pl-24'` 让开了，直播页两个悬浮按钮漏了。
 *
 * 本测试锁住：桌面壳下返回键与点播页顶栏按钮同位置（6rem = pl-24，
 * 窗口控件热区右缘 104px 之外），其余端 1rem / sm:1.25rem。
 */
const REPO = join(__dirname, '..', '..', '..', '..')

function read(...parts: string[]): string {
  return readFileSync(join(REPO, ...parts), 'utf8')
}

const live = read('client', 'apps', 'web', 'src', 'views', 'LiveView.vue')
const chrome = read(
  'client',
  'apps',
  'web',
  'src',
  'components',
  'layout',
  'DesktopTopChrome.vue',
)

describe('直播页返回键：桌面壳避开窗口控件热区', () => {
  it('桌面窗口控件热区仍在左上角（前提没变）', () => {
    // 热区从 left-2 起、宽 w-24 → 右缘 8+96=104px；返回键 7rem=112px 才清得开
    expect(chrome).toContain('fixed left-2 top-2 z-[210] h-9 w-24')
  })

  it('按桌面壳身份切换返回键水平位置，而不是写死 left-4', () => {
    expect(live).toContain("import { isDesktopShell } from '@/compat/shell'")
    expect(live).toContain('const backBtnLeft = computed(')
    expect(live).toContain('isDesktopShell()')
    // 与点播页顶栏同款 pl-24（6rem），不是随手给的 7rem/8rem
    expect(live).toContain("'left-24'")
  })

  it('空态与播放中两个悬浮返回键都绑定 backBtnLeft + backBtnTop', () => {
    // 两个按钮（!current 空态 + showLiveBackBtn 播放中）都必须用动态 class
    expect(live.split('[backBtnLeft, backBtnTop]').length - 1).toBe(2)
  })

  it('其余端的 1rem / 1.25rem 只出现在 backBtnLeft 计算式里', () => {
    // 写死会绕过桌面壳让位；只允许出现在 backBtnLeft 计算式里
    expect(live.split("'left-4 sm:left-5'").length - 1).toBe(1)
  })

  it('两个悬浮返回键的样式与点播页一致（背景/悬停/白图标/按压缩放，不挂 blur）', () => {
    // 点播页按钮：bg-white/10 + hover:bg-white/20，白色靠 .meow-ctrl-bar 继承，
    // 按压缩放 0.9 来自 .meow-ctrl-bar button:active。直播页不在那条 bar 里，
    // 所以显式写 text-white + active:scale-90，渲染结果与点播页一致。
    // 不挂 backdrop-blur（老内核会刷成实色）、没有 title（点播页也没有）。
    for (const anchor of ['v-if="!current && !showGuide"', 'v-if="showLiveBackBtn"']) {
      const i = live.indexOf(anchor)
      expect(i, `找不到 ${anchor}`).toBeGreaterThan(0)
      const seg = live.slice(i, i + 400)
      const m = seg.match(/class="([^"]+)"/)
      expect(m, `${anchor} 后面没有 class`).not.toBeNull()
      const cls = m![1]
      expect(cls).toContain('bg-white/10')
      expect(cls).toContain('hover:bg-white/20')
      expect(cls).toContain('text-white')
      expect(cls).toContain('active:scale-90')
      expect(cls).not.toContain('backdrop-blur')
      expect(seg).not.toContain('title="返回"')
    }
  })
})
