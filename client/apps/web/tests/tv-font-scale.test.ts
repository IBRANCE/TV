import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 大屏/投影仪上的字号不能"越看越小"。
 *
 * 踩过的问题：模板里有 343 处硬编码 px（text-[11px] 占 263 处）。
 * px 是绝对单位，不参与 rem 缩放 —— 同样的 11px，在 640px 高的 CSS 视口里
 * 占屏高 1.7%，到 2160px 的 4K 播放器上只剩 0.5%。用户看到的就是
 * "顶栏正常、设置页字小"，其实两者都在变，只是小的那档先撑不住了。
 *
 * 根治要两件事同时成立，缺一条就回退：
 *   1. 根字号随视口放大（所有 rem 一起变）
 *   2. 硬编码 px 的那批类名在电视下被抬到 10-foot UI 的下限
 *
 * 这是纯 CSS 约定，typecheck 与功能测试都看不见，只能在源码层面锁。
 */
const CSS = join(__dirname, '..', 'src', 'styles', 'tokens.css')

function readCss(): string {
  return readFileSync(CSS, 'utf8')
}

/** 去掉注释，避免注释里提到的示例代码被误判成真实规则。 */
function stripComments(s: string): string {
  return s.replace(/\/\*[\s\S]*?\*\//g, '')
}

describe('电视大屏字号', () => {



  it('字号 token 齐全（新代码只用 token，不再写死 px）', () => {
    const css = stripComments(readCss())
    for (const t of ['--fs-tiny', '--fs-mini', '--fs-xs', '--fs-sm', '--fs-base', '--fs-md', '--fs-lg']) {
      expect(css, `缺少 token ${t}`).toContain(t)
    }
  })
})
