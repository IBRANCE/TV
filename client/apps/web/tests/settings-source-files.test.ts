import { describe, expect, it } from 'vitest'
import {
  FILE_MARKER_PREFIX,
  readSettingFile,
  settingSourceFiles,
  settingsSource,
  sliceSameFile,
} from './settings-source'

/**
 * 设置页拼接源的分段哨兵门禁（2026-12-17，rv-tests P0 假绿修复）。
 *
 * 原来的 settingsSource() 是父文件 + components/settings/* 直接 join：
 * slice(at, at + N) 会跨过文件边界，断言命中另一份文件的同名文案。
 * 实测两处被它骗绿：AboutSection 的三条断言、p.plans?.merge 的消费点。
 * 这里锁住新机制本身，防止以后又有人把哨兵删掉换回裸 join。
 */
describe('设置页拼接源：分段哨兵与按文件取', () => {
  it('每份文件前都有且只有一枚哨兵（拼接数量一一对应）', () => {
    const files = settingSourceFiles()
    expect(files.length).toBeGreaterThan(15)
    expect(files[0].rel).toBe('views/SettingsView.vue')
    const rels = files.map((f) => f.rel)
    expect(rels).toContain('components/settings/AboutSection.vue')
    expect(rels).toContain('components/settings/SourceSection.vue')
    const markers = settingsSource().split(FILE_MARKER_PREFIX).length - 1
    expect(markers).toBe(files.length)
  })

  it('按相对路径取到的是单文件内容（不含哨兵，也不会串到下一份）', () => {
    const settings = readSettingFile('views/SettingsView.vue')
    expect(settings).toContain('data-sec="about"')
    // AboutSection 的模板内容绝不该出现在父级文件里
    expect(settings).not.toContain('data-testid="settings-about-changelog"')
    expect(readSettingFile('components/settings/AboutSection.vue')).toContain(
      'data-testid="settings-about-changelog"'
    )
    expect(() => readSettingFile('views/PlayView.vue')).toThrow(/不在拼接清单/)
  })

  it('slice 跨过文件哨兵直接失败，同文件内正常返回', () => {
    const view = settingsSource()
    const at = view.indexOf('data-sec="about"')
    expect(at).toBeGreaterThan(-1)
    // 旧写法（拼接到 AboutSection.vue 里）必须失败
    expect(() => sliceSameFile(view, at, 3200)).toThrow(/跨过/)
    // 同文件内的短切片正常
    expect(sliceSameFile(view, at, 200)).toContain('<AboutSection>')
  })
})
