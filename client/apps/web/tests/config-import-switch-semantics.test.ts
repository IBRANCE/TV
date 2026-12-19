import { settingsSource, sliceSameFile } from './settings-source'
/**
 * 源导入：切换为主、并入为辅（issue #22，2026-12-02）。
 *
 * 背景：CatVod / Fongmi / 影视仓 的模型里，一份配置 = 一个整体包
 * （顶层 spider jar + sites）。导入 = 换整份配置；没有「两份配置真正合并」。
 *
 * 我们原来默认「追加」，且多仓切仓 / 历史回填也走追加，造成两个问题：
 *  1. 切仓实际是合并：同 key 冲突默认留旧的，看起来像没切；
 *  2. 两份各带顶层 jar 时只能留一个，第二份依赖自己 jar 的站静默失效。
 *
 * 现在的契约：
 *  · 默认 importMode = replace（切换）；
 *  · 多仓「切到这个仓」与历史点击都强制 replace；
 *  · 两边顶层 jar 不同时不再禁用「并入」，点它自动改用配置里的 jar
 *    （2026-12-04 用户口径：按钮灰掉 + 提示去勾「平时不要勾」的开关，自相矛盾）。
 */
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const SRC = join(__dirname, '..', 'src')
const view = settingsSource()

function fnBody(name: string, size = 400): string {
  const at = view.indexOf(name)
  expect(at, `找不到 ${name}`).toBeGreaterThan(-1)
  // ★ 拼接源里 slice 跨过文件哨兵会命中别的文件（P0 假绿）；sliceSameFile 直接拦。
  return sliceSameFile(view, at, size)
}

describe('源导入：切换为主、并入为辅', () => {
  it('默认是切换（替换），不再是追加', () => {
    expect(view).toContain("const importMode = ref<ImportMode>('replace')")
  })

  it('多仓切仓强制 replace（否则同 key 冲突留旧，看起来没切）', () => {
    expect(fnBody('async function importDepotEntry')).toContain("importMode.value = 'replace'")
  })

  it('历史点击强制 replace（历史是切回整份配置，不是并入）', () => {
    expect(fnBody('async function pickImportHistory')).toContain("importMode.value = 'replace'")
  })

  it('并入 + 两边 jar 不同：允许并入，新站用自己的程序包/表', () => {
    expect(view).toContain(':disabled="mergeBlocked"')
    expect(view).toContain('并入（追加）')
    expect(view).toContain('切换（替换）')
    expect(view).toContain('新站会使用它自己的程序包和表')
    // "点并入偷偷换成配置的 jar" 那版交互已撤（用户看不出自己按的是另一件事）
    expect(view).not.toContain('function chooseMerge()')
    expect(view).not.toContain('并入（会换 jar）')
    // 「换一半」的开关也撤了：不允许用户单独决定 jar/表
    expect(view).not.toContain('cfgReplaceSpider')
    expect(view).not.toContain('cfgReplaceTables')
  })

  /*
   * 2026-12-04 用户报障：切到肥猫之后，"源配置区域没有多仓识别了，
   * 源连接直接变成肥猫源连接"。根因是切仓把输入框改写成了子仓地址。
   * 输入框必须始终是索引地址，子仓只作为本次预览的来源。
   */
  it('切仓不改写配置地址，也不清掉多仓列表', () => {
    const body = fnBody('async function importDepotEntry', 1200)
    expect(body).not.toContain('cfgUrl.value = e.url')
    expect(body).toContain('doPreviewImport(e.url)')
    expect(body).toContain('pendingRepoName.value = e.name')
    // 切仓 = 换整份配置：jar/全局表的跟随由 doImportConfig 按 mode 固定传，
    // 这里不再单独置开关（2026-12-04 收敛）
    expect(view).toContain("replaceSpider: importMode.value === 'replace'")
  })

  /*
   * 同一个报障的第二条路径：**重开设置页** 时 loadLastImport 把"上次导入"
   * 的地址回填进输入框。上次导入的是子仓 → 输入框又变回子仓地址。
   * 必须识别"这是多仓里的子仓"，改回填索引地址。
   */
  it('重开设置页：上次导入的是子仓时，输入框回填索引地址', () => {
    const body = fnBody('async function loadLastImport', 1500)
    expect(body).toContain('const dep = await getCachedDepot()')
    expect(body).toContain('sameRepoUrl(e.url, r.url')
    expect(body).toContain('cfgUrl.value = dep.index')
  })
})
