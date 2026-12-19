/**
 * 分区高亮环（2026-12-04 二次定稿）。
 *
 * 用户要求：环的形态保持最初的"双层"（边框变 accent + 外扩 outline），
 * 之前两次"把环画进卡片内"的尝试都被否了 —— 内缩环/内阴影会和外层边框
 * 糊成一条粗带，观感变了。
 * 首/尾分区被裁的问题不在环，在容器：滚动容器没有竖向留白，outline
 * 向外扩 4px 就超出内容盒被裁。修法 = 容器加 py-1（4px），环不动。
 */
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const css = readFileSync(join(__dirname, '..', 'src', 'styles', 'tokens.css'), 'utf8')
const view = readFileSync(join(__dirname, '..', 'src', 'views', 'SettingsView.vue'), 'utf8')

describe('设置页分区高亮环', () => {
  it('环保持原样：outline 外扩 2px + 边框 accent（双层）', () => {
    const at = css.indexOf('.set-card.is-flashing {')
    expect(at).toBeGreaterThan(-1)
    const body = css.slice(at, at + 500)
    expect(body).toContain('outline: 2px solid var(--color-accent)')
    expect(body).toContain('outline-offset: 2px')
    expect(body).toContain('border-color: var(--color-accent)')
    // 不许再出现"把环画进卡片内"的写法（内缩 outline / 内阴影 / ::after）
    expect(body).not.toContain('outline-offset: -')
    expect(body).not.toContain('inset 0 0 0 2px')
    expect(body).not.toContain('::after')
  })

  it('裁切问题由滚动容器竖向留白解决（py-1 = 4px，正好让位 outline）', () => {
    expect(view).toContain('gap-3 py-1 wide:-ml-1')
  })
})
