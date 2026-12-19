import { describe, it, expect } from 'vitest'
import { parse, compileTemplate } from 'vue/compiler-sfc'
import { readdirSync, readFileSync, statSync } from 'node:fs'
import { join } from 'node:path'

/**
 * SFC 模板编译门禁（2026-12-17，研究清单 #6）。
 *
 * ★ vue-tsc 不校验 SFC 标签配对：批量改模板后它可能 exit 0，但页面已经白屏。
 *   本测试对 src 下全部 .vue 文件全量 parse + compileTemplate，编译层零错误才算过 ——
 *   这是标签错配在 CI 级别的唯一机检。
 */

function collectVue(dir: string, out: string[] = []): string[] {
  for (const name of readdirSync(dir)) {
    const p = join(dir, name)
    if (statSync(p).isDirectory()) collectVue(p, out)
    else if (name.endsWith('.vue')) out.push(p)
  }
  return out
}

const srcDir = join(process.cwd(), 'src')
const files = collectVue(srcDir)

describe('SFC 模板编译门禁（vue-tsc 不校验标签配对）', () => {
  it('确实扫到了全量 SFC（数量合理性）', () => {
    expect(files.length).toBeGreaterThan(40)
  })

  it('src 下全部 .vue 全量 parse + compileTemplate 零编译错误', () => {
    const failures: string[] = []
    for (const file of files) {
      const source = readFileSync(file, 'utf8')
      const parsed = parse(source, { filename: file })
      for (const e of parsed.errors) failures.push(file + ": parse " + String(e))
      const tpl = parsed.descriptor.template
      if (tpl) {
        const compiled = compileTemplate({
          source: tpl.content,
          filename: file,
          id: file,
          compilerOptions: { mode: 'module' },
        })
        for (const e of compiled.errors) failures.push(file + ": compileTemplate " + String(e))
      }
    }
    const shown = failures.slice(0, 20)
    const detail = failures.length + " 个编译错误（" + files.length + " 个 SFC 全量扫描）:\n" + shown.join("\n")
    expect(failures, detail).toEqual([])
  })

  it('门禁自检：compileTemplate 真的能抓到标签错配（否则本门禁是摆设）', () => {
    const bad = compileTemplate({
      source: '<div><span>未闭合</div></span>',
      filename: 'negative-check.vue',
      id: 'negative-check.vue',
      compilerOptions: { mode: 'module' },
    })
    expect(bad.errors.length).toBeGreaterThan(0)
  })
})
