import { readSettingFile, settingsSource, sliceSameFile } from './settings-source'
import { stripHtmlComments } from './source-text'
/**
 * 关于分区（2026-12-04 用户口径）：
 *  · 「版本历史」恢复为**应用内弹框**（之前被改成打开网页）；
 *  · 弹框头部原来的 GitHub 图标换成日志图标，点击打开文档站完整历史；
 *  · 底部那行说明文字删掉，换成默认折叠的「当前版本升级内容」；
 *  · 桌面端外链仍走系统浏览器（Tauri WebView2 不支持 window.open(_blank)）。
 *
 * ★ 2026-12-17 P0 假绿修复（rv-tests）：原来用 settingsSource() 整段拼接 +
 *   slice(at, at + 3200) 取「关于分区」，切片直接跨进 AboutSection.vue —— ...
 *   把 SettingsView 里的 <AboutSection> 渲染点删掉，三条断言仍然全绿。
 *   现在拆成两件事分别锁：
 *     1. SettingsView.vue 的 data-sec="about" 里必须有真实渲染点；
 *     2. 按钮/弹框行为在 AboutSection.vue（按文件直接读，不跨边界）。
 */
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const SRC = join(__dirname, '..', 'src')
/** 整页拼接只用于「全设置页扫一遍」的断言（如旧名字彻底消失） */
const view = settingsSource()
/** 分区外壳（渲染点所在文件） */
const settings = readSettingFile('views/SettingsView.vue')
/** 关于分区本体（按钮 / 弹框都搬到这里） */
const about = readSettingFile('components/settings/AboutSection.vue')
/** 跨域小件：openExternal 在拆分后的 common.ts */
const common = readSettingFile('components/settings/common.ts')
const dialog = readFileSync(join(SRC, 'components', 'common', 'AboutDialog.vue'), 'utf8')
// ★ 剥注释后再断言：构造验证时发现「把渲染点换成同名 HTML 注释」仍会被 slice 命中，
//   与 PlayView 的 P0 是同一类假绿（rv-tests 实测）。
const settingsCode = stripHtmlComments(settings)
const aboutCode = stripHtmlComments(about)
const commonCode = stripHtmlComments(common)
const sec = (() => {
  const at = settingsCode.indexOf('data-sec="about"')
  expect(at, '找不到关于分区').toBeGreaterThan(-1)
  // 单文件内的尾段（settings 不含哨兵）；跨文件由下面的防线单独立规矩
  return settingsCode.slice(at, at + 400)
})()

describe('关于分区', () => {
  it('SettingsView 的关于分区里确实渲染 <AboutSection>（删了渲染点就红）', () => {
    expect(sec).toContain('<AboutSection>')
    expect(sec).toContain('</AboutSection>')
    // 渲染点必须在 data-sec="about" 这一段里，不能只是文件别处出现过
    expect(sec).toContain('<template #title><h2 class="set-title">关于</h2></template>')
  })

  it('版本历史按钮打开应用内弹框，而不是跳网页', () => {
    expect(aboutCode).toContain('@click="aboutOpen = true"')
    expect(aboutCode).toContain('<AboutDialog')
    expect(aboutCode).toContain(':open="aboutOpen"')
    expect(aboutCode).toContain('@open-changelog="openChangelog"')
  })

  it('桌面端走壳命令，不用 window.open 当唯一路径', () => {
    const at = commonCode.indexOf('async function openExternal')
    expect(at).toBeGreaterThan(-1)
    const body = commonCode.slice(at, at + 1200)
    expect(body).toContain("tauriInvoke('desktop_open_url'")
    expect(body).toContain('if (desktop)')
  })

  it('旧的常驻 AboutDialog 已改成按 open 挂载', () => {
    expect(dialog).toContain('open: boolean')
    expect(dialog).toContain('v-if="open"')
    expect(view).not.toContain('showAbout')
  })

  /**
   * 拼接源防线自检（rv-tests P0 构造 #4）：原来 about 分区就是这么 slice 的，
   * 切片跨进 AboutSection.vue 后，「渲染点还在不在」根本测不出来。
   */
  it('从拼接全景 slice 跨文件会直接失败（旧写法必须被拦住）', () => {
    const at = view.indexOf('data-sec="about"')
    expect(at).toBeGreaterThan(-1)
    expect(() => sliceSameFile(view, at, 3200)).toThrow(/跨过/)
  })
})
