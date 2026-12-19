import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 设置页的 `.set-sub` 是「小标题 + 说明 + 右侧动作」的单行标题栏
 * （宽屏 flex row，窄屏 column）。它只能当标题行，不能拿来当整块内容容器。
 *
 * 2026-11-11 排查「该换行没生效」时发现两处同类问题：
 *   - UpdateCenter 根容器误用 `.set-sub`，首行和“最近检查”被拉到标题行；
 *   - GitAccelPanel 根容器误用 `.set-sub`，令牌说明被排到输入框右边。
 * 两处都改成普通块级容器 + 显式字号/颜色。
 */
const ROOT = join(__dirname, '..', '..', '..', '..')
const GIT = join(ROOT, 'client', 'apps', 'web', 'src', 'components', 'common', 'GitAccelPanel.vue')
const CENTER = join(ROOT, 'client', 'apps', 'web', 'src', 'components', 'common', 'UpdateCenter.vue')
const FPK = join(ROOT, 'client', 'apps', 'web', 'src', 'components', 'common', 'FpkUpgradePanel.vue')
const SETTINGS = join(ROOT, 'client', 'apps', 'web', 'src', 'views', 'SettingsView.vue')

describe('设置页面板根容器不许复用 .set-sub', () => {
  it('GitHub 加速面板：内容块用普通块级容器', () => {
    const src = readFileSync(GIT, 'utf8')
    expect(src, '根容器又变成 flex 标题栏，说明会被排到输入框右边').not.toContain(
      'class="set-sub mt-3 border-t border-line pt-3" data-git-accel',
    )
    expect(src).toContain('text-[11px] text-ink-2" data-git-accel')
  })


  })
