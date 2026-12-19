import { settingsSource } from './settings-source'
/**
 * 「源配置历史」统一面板（2026-12-04）。
 *
 * 用户口径：三种"回到旧配置"入口分散（导入历史 / 撤回上一次配置 / 多仓切回），
 * 改坏配置时不知道该点哪个。现在必须只有一个入口、内部三个页签；
 * 旧的独立历史弹框与内联备份按钮不允许复活。
 */
import { describe, expect, it } from 'vitest'
import { existsSync, readFileSync } from 'node:fs'
import { join } from 'node:path'

const SRC = join(__dirname, '..', 'src')
const view = settingsSource()
const dlg = readFileSync(join(SRC, 'components', 'common', 'SourceConfigDialog.vue'), 'utf8')
const old = join(SRC, 'components', 'common', 'SourceHistoryDialog.vue')

describe('源配置历史面板', () => {
  it('只留一个组件：旧的历史弹框已删除', () => {
    expect(existsSync(old)).toBe(false)
    expect(view).not.toContain('SourceHistoryDialog')
  })

  it('三个页签覆盖三种回退', () => {
    expect(dlg).toContain("'history' | 'depot' | 'backup'")
    expect(dlg).toContain('导入历史')
    expect(dlg).toContain('多仓')
    expect(dlg).toContain('上一次配置')
    expect(dlg).toContain('恢复上一次配置')
    expect(dlg).toContain('切到这个仓')
  })


  it('设置页只有一个入口，事件接回原有动作', () => {
    expect(view).toContain(`:aria-label="cfgBackup.exists ? '源配置历史（有可撤回的上一次配置）' : '源配置历史'"`)
    expect(view).toContain('openSourcePanel(\'history\')')
    expect(view).toContain('@pick="pickImportHistory"')
    expect(view).toContain('@switch-repo="importDepotEntry"')
    expect(view).toContain('@restore-backup="restoreLastConfig"')
    expect(view).toContain('@discard-backup="discardCfgBackup"')
    // 内联的独立恢复按钮已撤（备份提示只负责打开面板）
    expect(view).not.toContain('@click="restoreLastConfig"')
    expect(view).not.toContain('@click="discardCfgBackup"')
  })

  it('多仓页签的「当前」标记用归一化比较（IDN / 尾斜杠 / /tv）', () => {
    expect(view).toContain('depotDlgEntries')
    expect(view).toContain('sameRepoUrl(depotActive.value, e.url)')
    expect(view).toContain(':depot="')
  })
})
