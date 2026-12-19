import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * pc_key 键名契约（2026-12-18 验收实测）。
 *
 * 症状：合成键盘事件全部无效——空格暂停、右方向键 seek 都试过没反应。
 * 根因在 Rust 侧 `parse_combo()`：主键一刀切 `trim().to_lowercase()`，
 * `ArrowRight` 变成 `arrowright`（播放器 `case 'ArrowRight'` 永不命中），
 * 空格 `" "` 被 trim 成空串。
 *
 * 为什么不跑真实按键：这需要 GUI 主线程 + 一个正在播放的页面，CI 里既慢又不稳；
 * 键名归一本身是纯函数，Rust 侧有单测（mcp.rs `key_combo_tests`），
 * 这里再锁一层源码结构，防止有人把旧实现抄回来。与 pc-command-nonblocking.test.ts 同一套路。
 */
const ROOT = join(__dirname, '..', '..', '..', '..')
const MCP = readFileSync(
  join(ROOT, 'client', 'apps', 'desktop', 'src-tauri', 'src', 'mcp.rs'),
  'utf8',
)

/** 取一个顶层函数的函数体（到下一个顶层 fn 为止）。 */
function fnBody(src: string, name: string): string {
  const i = src.indexOf(`fn ${name}(`)
  if (i < 0) throw new Error(`函数 ${name} 没找到（改名了？测试要同步更新）`)
  const next = src.indexOf('\nfn ', i + 1)
  return src.slice(i, next > 0 ? next : src.length)
}

describe('pc_key 键名契约', () => {
  it('标准键名保留大小写，不再统一小写', () => {
    for (const alias of [
      '("arrowright", "ArrowRight")',
      '("arrowleft", "ArrowLeft")',
      '("arrowup", "ArrowUp")',
      '("arrowdown", "ArrowDown")',
      '("escape", "Escape")',
      '("enter", "Enter")',
      '("pageup", "PageUp")',
      '("pagedown", "PageDown")',
    ]) {
      expect(MCP, `缺标准键名别名 ${alias}`).toContain(alias)
    }
    expect(fnBody(MCP, 'normalize_key')).toContain('(*canonical).to_string()')
  })

  it('空格发送 " "，不 trim', () => {
    // 两种入口都要能出空格：直接传 " "，或传别名 Space。
    expect(MCP).toContain('("space", " ")')
    expect(MCP).toContain('("spacebar", " ")')
    expect(fnBody(MCP, 'normalize_key')).toContain('if part == " "')
    // 解析组合键时，纯空白段必须保留成 " "（原实现被 trim 成空串后丢弃）。
    expect(fnBody(MCP, 'parse_combo')).toContain('s.chars().all(char::is_whitespace)')
  })

  it('旧实现（trim + to_lowercase 一刀切）不得回退', () => {
    expect(fnBody(MCP, 'parse_combo')).not.toContain('.trim().to_lowercase()')
  })

  it('Rust 侧有可跑的键名/空格断言', () => {
    expect(MCP).toContain('mod key_combo_tests')
    expect(MCP).toContain('fn arrow_keys_keep_canonical_case()')
    expect(MCP).toContain('fn space_is_a_single_space_not_trimmed()')
    expect(MCP).toContain('fn named_keys_are_not_lowercased()')
  })
})
