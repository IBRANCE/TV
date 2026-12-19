import { readFileSync, readdirSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 设置页源码全景（二期拆分后，2026-12-17）：父级 SettingsView.vue +
 * components/settings/ 下全部子组件与共享模块。
 *
 * ★ 2026-12-17 P0 假绿修复（rv-tests）：原来只 join('\n') 拼成一整段，
 *   测试里的 slice(at, at + N) 会跨过文件边界，命中另一份文件里的同名文案 ——
 *   把渲染点从前端删掉、内容留在子组件里，断言照样绿。现在每份文件前都插一行
 *   分段哨兵：`// ==== FILE: <相对路径> ====`，并配套两件工具：
 *     · readSettingFile(rel)   —— 按文件取（推荐，断言不可能跨文件误命中）；
 *     · sliceSameFile(...)     —— 从拼接全景里取片段，跨过哨兵直接失败。
 *
 * readFileSync 型测试统一从这里取数据源：分区再搬一层组件也不用逐个改断言
 * （研究 §4 纪律 4：只改数据源，断言内容一字不动）。
 */
const SRC = join(__dirname, '..', 'src')
const SETTINGS_DIR = join(SRC, 'components', 'settings')

/** 分段哨兵前缀；任何断言切片里出现它 = 已经跨到下一个文件了。 */
export const FILE_MARKER_PREFIX = '// ==== FILE: '

export interface SettingSourceFile {
  /** 相对 src/ 的路径，如 views/SettingsView.vue */
  rel: string
  source: string
}

/** 拼接清单（父文件在前，components/settings/* 按文件名排序）。 */
export function settingSourceFiles(): SettingSourceFile[] {
  const files = readdirSync(SETTINGS_DIR)
    .filter((f) => f.endsWith('.vue') || f.endsWith('.ts'))
    .sort()
  return [
    {
      rel: 'views/SettingsView.vue',
      source: readFileSync(join(SRC, 'views', 'SettingsView.vue'), 'utf8'),
    },
    ...files.map((f) => ({
      rel: `components/settings/${f}`,
      source: readFileSync(join(SETTINGS_DIR, f), 'utf8'),
    })),
  ]
}

/**
 * 按文件取源码（推荐）：断言只针对一份文件，物理上不可能跨文件误命中。
 *
 * ★ 用 readFileSync 的测试优先用它，而不是 settingsSource().slice(...)。
 */
export function readSettingFile(rel: string): string {
  const hit = settingSourceFiles().find((f) => f.rel === rel)
  if (!hit) throw new Error(`settings 源文件不在拼接清单里：${rel}`)
  return hit.source
}

/** 拼接全景（带分段哨兵）。只有「全设置页扫一遍」的断言才该用它。 */
export function settingsSource(): string {
  return settingSourceFiles()
    .map((f) => `${FILE_MARKER_PREFIX}${f.rel} ====\n${f.source}`)
    .join('\n')
}

/**
 * 从拼接全景里取 [at, at + length)，**跨过下一个文件哨兵直接抛错**。
 *
 * 这条防线专治 P0 假绿：slice 跨边界时断言可能命中另一份文件的同名文案
 * （AboutSection 的三条断言就是这么被拼接源骗绿的）。确实需要跨文件说明的，
 * 用 readSettingFile 分别取、在断言里显式写清两份文件的关系，别偷偷跨。
 */
export function sliceSameFile(source: string, at: number, length: number): string {
  if (at < 0) throw new Error(`切片起点无效：${at}`)
  const end = at + length
  const next = source.indexOf(FILE_MARKER_PREFIX, at)
  if (next !== -1 && next < end) {
    const marker = source.slice(next, source.indexOf('\n', next))
    throw new Error(
      `切片 ${at}..${end} 跨过了下一个文件哨兵（${marker}）：` +
        '断言可能命中另一份文件的内容，改用 readSettingFile(rel) 或缩窄长度',
    )
  }
  return source.slice(at, end)
}
