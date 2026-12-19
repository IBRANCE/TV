import { describe, it, expect } from 'vitest'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 设置分区「接线方向」门禁（2026-12-17，四期收尾）。
 *
 * 背景：SettingsView 从 9,634 行拆到 1,075 行，components/settings/ 下是
 * 15 个分区组件 + 8 个共享模块。四期把 PluginSection 的 4 个 props 去掉，
 * 改吃 pluginState / connState；MaintSection 的出站体检也不再经父组件传参。
 *
 * 风险：后来者图省事又把状态塞回 props —— 父组件立刻重新长胖，拆分白做，
 * 而且类型检查、挂载冒烟都发现不了（props 是可选的，传了也能跑）。
 * 所以这里用源码静态断言把接线方向锁死：
 *   子组件 → 共享模块（允许）；子组件 → 视图（禁止）；视图 → 子组件 props（禁止倒灌）。
 *
 * 纯 readFileSync，不挂载组件：仓库已有 settings-nav-sync 等同类先例。
 */
const SRC = join(__dirname, '..', 'src')
const SETTINGS_DIR = join(SRC, 'components', 'settings')
const SETTINGS_VIEW = join(SRC, 'views', 'SettingsView.vue')

function read(file: string): string {
  return readFileSync(file, 'utf8')
}

const settingsSrc = read(SETTINGS_VIEW)

/** 分区组件清单：扫目录而不是写死，新增分区自动纳入门禁。 */
const sectionFiles = readdirSync(SETTINGS_DIR)
  .filter((name) => name.endsWith('Section.vue'))
  .sort()

/** 取某个标签的全部「开标签」，属性区跨行也能拿到。 */
function openingTags(src: string, tag: string): string[] {
  const re = new RegExp('<' + tag + '\\b([^>]*)>', 'g')
  const out: string[] = []
  let m: RegExpExecArray | null
  while ((m = re.exec(src))) out.push(m[1])
  return out
}

/** 属性区里是否绑定了某个 prop（:foo= / v-bind:foo=，kebab-case）。 */
function hasBoundProp(attrs: string, prop: string): boolean {
  return new RegExp('(?:^|\\s)(?::|v-bind:)' + prop + '\\s*=').test(attrs)
}

function boundProps(src: string, tag: string, props: string[]): string[] {
  const tags = openingTags(src, tag)
  expect(tags.length, 'SettingsView 里找不到 <' + tag + '>，测试需要跟着模板更新').toBeGreaterThan(0)
  const found = new Set<string>()
  for (const attrs of tags) {
    for (const prop of props) if (hasBoundProp(attrs, prop)) found.add(':' + prop)
  }
  return [...found]
}

/** 解出 import 的模块说明符（含副作用 import，跨行命名导入也能取到）。 */
function importSpecs(src: string): string[] {
  const out: string[] = []
  for (const re of [/\bfrom\s+['"]([^'"]+)['"]/g, /\bimport\s+['"]([^'"]+)['"]/g]) {
    let m: RegExpExecArray | null
    while ((m = re.exec(src))) out.push(m[1])
  }
  return out
}

/** 解出 `import { a, b as c } from './x'` 里的原始导出名（不要本地别名）。 */
function importedNames(src: string, spec: string): string[] {
  const re = /\bimport\s*\{([^}]*)\}\s*from\s*['"]([^'"]+)['"]/g
  const out: string[] = []
  let m: RegExpExecArray | null
  while ((m = re.exec(src))) {
    if (m[2] !== spec && m[2] !== spec + '.ts') continue
    for (const raw of m[1].split(',')) {
      const name = raw.trim().replace(/^type\s+/, '').split(/\s+as\s+/)[0].trim()
      if (name) out.push(name)
    }
  }
  return out
}

describe('设置分区组件依赖方向（子组件不得反向依赖视图）', () => {
  it('确实扫到了全部分区组件（防目录改名后门禁空转）', () => {
    expect(sectionFiles.length, 'components/settings 下没扫到 *Section.vue').toBeGreaterThan(10)
    expect(sectionFiles).toContain('PluginSection.vue')
    expect(sectionFiles).toContain('MaintSection.vue')
  })

  it('全部 *Section.vue 不得 import ../.. 或 views/SettingsView', () => {
    const violations: string[] = []
    for (const name of sectionFiles) {
      const source = read(join(SETTINGS_DIR, name))
      for (const spec of importSpecs(source)) {
        const isSrcRoot = spec === '../..'
        const isSettingsView = /views\/SettingsView(\.vue)?$/.test(spec)
        if (isSrcRoot || isSettingsView) {
          violations.push(name + " 引了 '" + spec + "'")
        }
      }
    }
    expect(
      violations,
      '分区组件反向依赖视图：' + violations.join('；') +
        '。依赖方向只能是 子组件 → components/settings 共享模块 或 @/api，' +
        '不得从 views/SettingsView 取状态（那会把状态倒灌回父组件）。' +
        '改法：需要的状态/函数搬进 components/settings/*State.ts，子组件直接 import。',
    ).toEqual([])
  })
})

describe('PluginSection 状态收敛：吃共享模块，不吃 props', () => {
  const source = read(join(SETTINGS_DIR, 'PluginSection.vue'))

  it('不得声明 defineProps', () => {
    const hasDefineProps = /\bdefineProps\b/.test(source)
    expect(
      hasDefineProps,
      'PluginSection.vue 又出现了 defineProps：四期已把它改成直接 import pluginState / connState，' +
        '恢复 props 等于让父组件重新持有插件与连接状态（倒灌）。' +
        '改法：删掉 defineProps，插件状态用 ./pluginState 的 plugins/refreshPlugins，' +
        '连接动作用 ./connState 的 clearManualApiForPlugin/syncApiUrlFromRuntime。',
    ).toBe(false)
  })

  it('必须 import ./pluginState 的 plugins 或 refreshPlugins', () => {
    const names = importedNames(source, './pluginState')
    expect(
      names.includes('plugins') || names.includes('refreshPlugins'),
      'PluginSection.vue 没有从 ./pluginState 取插件状态（当前导入：[' + names.join(', ') + ']）。' +
        '插件列表与刷新必须走 components/settings/pluginState.ts；' +
        '若改成由父组件传 :plugins，请改回直接 import。',
    ).toBe(true)
  })

  it('必须 import ./connState 的 clearManualApiForPlugin 或 syncApiUrlFromRuntime', () => {
    const names = importedNames(source, './connState')
    expect(
      names.includes('clearManualApiForPlugin') || names.includes('syncApiUrlFromRuntime'),
      'PluginSection.vue 没有从 ./connState 取连接动作（当前导入：[' + names.join(', ') + ']）。' +
        '手动 API 清理与运行时地址同步必须走 components/settings/connState.ts，不要改回 props。',
    ).toBe(true)
  })
})

describe('父组件不再给已收敛分区传 props（状态只能从共享模块流入）', () => {
  it('SettingsView 的 <PluginSection> 不得出现 4 个旧插件 props', () => {
    const oldProps = [
      'plugins',
      'refresh-plugins',
      'clear-manual-api-for-plugin',
      'sync-api-url-from-runtime',
    ]
    const found = boundProps(settingsSrc, 'PluginSection', oldProps)
    expect(
      found,
      'SettingsView.vue 又给 <PluginSection> 传了 ' + found.join('、') +
        '：父组件正在倒灌插件的状态/动作。' +
        '四期已把这些收口到 components/settings/{pluginState,connState}.ts，' +
        '改法：删掉标签上的这些绑定，子组件保持直接 import。',
    ).toEqual([])
  })

  it('SettingsView 的 <MaintSection> 不得出现 16 个旧出站体检 props 之一', () => {
    // 旧接线是 16 个 props（egressState.ts 的导出逐个绑回父组件）。
    // 这里按名称全量抽查三个代表：:egress-busy / :run-egress-audit / :scan-deep。
    const oldProps = [
      'egress-busy',
      'run-egress-audit',
      'scan-deep',
      'egress-msg',
      'egress-targets',
      'egress-observed',
      'egress-pools',
      'egress-loaded',
      'egress-bad',
      'egress-hint',
      'egress-kind-label',
      'scan-busy',
      'scan-result',
      'scan-ports',
      'scan-msg',
      'run-egress-scan',
    ]
    const found = boundProps(settingsSrc, 'MaintSection', oldProps)
    expect(
      found,
      'SettingsView.vue 又给 <MaintSection> 传了 ' + found.join('、') +
        '：出站体检状态/动作被倒灌回父组件。' +
        '四期已收口到 components/settings/egressState.ts，MaintSection 直接 import。' +
        '改法：删掉标签上的这些绑定，不要在父组件里再持有 egressBusy / scanDeep 等状态。',
    ).toEqual([])
  })

  it('门禁自检：标签解析与 prop 识别真的能抓到倒灌（否则本条是摆设）', () => {
    const fake = [
      '<PluginSection :plugins="[]" :refresh-plugins="fn">',
      '  <template #title>标题</template>',
      '</PluginSection>',
    ].join('\n')
    expect(boundProps(fake, 'PluginSection', ['plugins', 'refresh-plugins'])).toEqual([
      ':plugins',
      ':refresh-plugins',
    ])
    expect(boundProps('<PluginSection>', 'PluginSection', ['plugins'])).toEqual([])
    // 裸属性（不是绑定）不算倒灌
    expect(boundProps('<PluginSection plugins="x">', 'PluginSection', ['plugins'])).toEqual([])
  })
})
