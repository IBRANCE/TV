import { readSettingFile } from './settings-source'
/**
 * 源导入的「先看结果，再选怎么并」（2026-11-13）。
 *
 * 原来的顺序是：地址 → 导入方式/同名站点/jar → 读取 → 预览 → 确认。
 * 等于让用户在看结果之前先承诺怎么并；而切策略会清空预览、只能重新联网读取，
 * 于是「比较追加 vs 替换」这一步在界面上根本做不到。
 *
 * 现在的契约：
 *  1. 后端 dryRun 一次返回四套 diff（plans），前端切策略**只换索引**：
 *     不清预览、不重新请求。
 *  2. 模板顺序 = 读到什么 → 这次怎么并 → 这样并会 → 确认导入。
 *  3. 老后端没有 plans 时，切过策略就把「确认导入」挡掉（数字已过期）。
 *
 * 这些都是纯字符串/顺序约定，typecheck 与运行时都发现不了，只能锁在源码层面。
 *
 * ★ 2026-12-17 P0 假绿修复（rv-tests）：原来用整段拼接的 settingsSource() 断言，
 *   p.plans?.merge 命中的其实是 sourceState.ts —— 状态在、组件没消费也全绿。
 *   现在状态读 sourceState.ts，消费读 SourceSection.vue，两边分别锁死。
 */
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { stripHtmlComments } from './source-text'

const SRC = join(__dirname, '..', 'src')
const api = readFileSync(join(SRC, 'api', 'index.ts'), 'utf8')

/** 只取「搜索与源」这一段，避免命中直播源/维护区里的同名文案 */
// 二期拆分后：source 分区模板整体在 SourceSection.vue（协议：分区级断言指向对应子组件）
const section = readSettingFile('components/settings/SourceSection.vue')
/** p.plans / cfgDiff 的状态实现在这里（不在父级） */
const sourceState = readSettingFile('components/settings/sourceState.ts')
/** 消费判据看剥注释后的模板：注释里写 cfgDiff 不算接线 */
const sectionCode = stripHtmlComments(section)

/** 断言子组件从某个模块 import 了哪些名字（跨文件拼接会骗过 indexOf，这里按文件取） */
function assertImported(source: string, spec: string, names: string[]): void {
  const at = source.indexOf(`} from '${spec}'`)
  expect(at, `没有 from '${spec}' 的 import`).toBeGreaterThan(-1)
  const block = source.slice(source.lastIndexOf('import {', at), at)
  for (const name of names) {
    // 用词边界匹配：改成 cfgDiffDisconnected 这种「名字里有它」不算 import 了
    expect(block, `子组件没有 import ${name}（状态在文件里没人消费）`).toMatch(
      new RegExp(`\\b${name}\\b`),
    )
  }
}

describe('源导入：读完再选策略', () => {
  it('API 类型里有 plans，merge 按冲突策略分三份', () => {
    expect(api).toContain('plans?: {')
    expect(api).toContain('Partial<Record<ImportConflict, ConfigImportDiff>>')
    expect(api).toContain('replace?: ConfigImportDiff')
  })

  it('diff 从 plans 取（sourceState），且 SourceSection 真的 import 并渲染它', () => {
    expect(sourceState).toContain('p.plans?.merge?.[importConflict.value]')
    expect(sourceState).toContain('p.plans?.replace')
    expect(sourceState).toContain('return fromPlans || p.diff')
    // ★ 光「状态里有 plans」不算接通：组件必须 import 这份状态并在模板里引用
    assertImported(section, './sourceState', ['cfgDiff', 'cfgPreview', 'cfgPlanStale'])
    expect(sectionCode).toContain('{{ cfgDiff.total }}')
  })

  it('切换导入方式不再清空预览（只是换索引）', () => {
    // 并入与替换都只是"换策略"：不得清预览、不得重新请求
    expect(section).toContain('@click="importMode = \'merge\'"')
    expect(section).toContain('@click="importMode = \'replace\'"')
    expect(section).toContain('@click="importConflict = o.value as ImportConflict"')
    // 三处都不许再带 cfgPreview = null —— 带了就等于"切一次重读一次"
    expect(section).not.toContain('importMode = \'merge\'; cfgPreview = null')
    expect(section).not.toContain('importMode = \'replace\'; cfgPreview = null')
    expect(section).not.toContain('o.value as ImportConflict; cfgPreview = null')
  })

  it('jar 复选框也不再清预览（它不影响 diff，只影响写入的 spider 字段）', () => {
    expect(section).not.toContain('@change="cfgPreview = null"')
  })

  it('模板顺序：读到什么 → 怎么并 → 这样并会 → 确认导入', () => {
    // 用带标签的完整片段定位：裸词会命中注释里的说明文字
    const readAt = section.indexOf('{{ cfgPreview.sites }} 个可用站')
    const strategyAt = section.indexOf('<span class="w-16 shrink-0 text-ink-3">怎么导入</span>')
    const resultAt = section.indexOf("importMode === 'replace' ? '这样替换会' : '这样并会'")
    const confirmAt = section.indexOf("{{ cfgBusy ? '写入中…' : '确认导入' }}")
    expect(readAt).toBeGreaterThan(-1)
    expect(strategyAt).toBeGreaterThan(readAt)
    expect(resultAt).toBeGreaterThan(strategyAt)
    expect(confirmAt).toBeGreaterThan(resultAt)
  })

  it('策略控件只在读完之后出现（在 cfgPreview 卡片内部）', () => {
    const cardAt = section.indexOf('data-cfg-preview')
    const strategyAt = section.indexOf('<span class="w-16 shrink-0 text-ink-3">怎么导入</span>')
    const confirmAt = section.indexOf("{{ cfgBusy ? '写入中…' : '确认导入' }}")
    expect(cardAt).toBeGreaterThan(-1)
    expect(strategyAt).toBeGreaterThan(cardAt)
    expect(confirmAt).toBeGreaterThan(strategyAt)
  })

  it('确认按钮写清按哪个策略执行，且旧后端切换后禁用', () => {
    expect(sectionCode).toContain('{{ cfgApplyLabel }}')
    expect(sectionCode).toContain(':disabled="cfgBusy || cfgPlanStale"')
  })
})
