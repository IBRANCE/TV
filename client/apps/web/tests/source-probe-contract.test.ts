import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const ROOT = join(__dirname, '..')

function read(rel: string): string {
  return readFileSync(join(ROOT, rel), 'utf8')
}

/**
 * 源探测（/api/source-probe + meow_source_probe）的四处注册门禁。
 *
 * 漏一处外部 MCP / 应用内 AI 就看不见这个工具——与其它 meow_* 同一套教训
 * （见 ai-orchestrate.test.ts 的工具清单完整性）。
 */
describe('源探测：meow_source_probe 四处注册', () => {
  const TOOLS = read('src/ai/tools.ts')
  const ORCH = read('src/ai/orchestrate.ts')
  const BRIDGE = read('src/ai/bridge.ts')
  const COMMANDS = read('src/ai/commands.ts')

  it('tools.ts：实现 + TOOL_DEFS + TOOL_IMPL', () => {
    expect(TOOLS).toContain('export async function meowSourceProbe')
    expect(TOOLS).toContain("name: 'meow_source_probe'")
    expect(TOOLS).toContain('meow_source_probe: meowSourceProbe')
  })

  it('orchestrate.ts：给模型的 TOOLS 已注册', () => {
    expect(ORCH).toContain('meow_source_probe: {')
  })

  it('bridge.ts：外部 MCP 的 TOOL_IMPL 已注册', () => {
    expect(BRIDGE).toContain('meow_source_probe:')
  })

  it('commands.ts：中文标签已登记', () => {
    expect(COMMANDS).toContain("meow_source_probe: '源探测'")
  })

  it('api 代理封装与后端契约文档已同步', () => {
    const api = read('src/api/sourceProbe.ts')
    expect(api).toContain('/api/source-probe/state')
    expect(api).toContain('/api/source-probe/task/')
    // 空数组是显式「没有目标」；缺省才是默认全量（含锁定隐私源）。
    expect(api).toContain('if (sites) body.sites = sites')
    const contract = readFileSync(join(ROOT, '..', '..', '..', 'site', 'docs', 'dev', 'api-contract.md'), 'utf8')
    expect(contract).toContain('/api/source-probe')
  })

  it('设置页按钮把勾选源原样传入，空筛选不冒充全量', () => {
    const section = read('src/components/settings/SourceSection.vue')
    expect(section).toContain('startSourceProbeTask(siteSel.size ? [...siteSel] : undefined)')
    expect(section).toContain('loadSourceProbeState()')
    const state = read('src/components/settings/sourceState.ts')
    expect(state).toContain('当前筛选没有源，未启动探测（没有自动切换到全部）')
  })

  it('诊断页与 AI 工具消费后端脱敏后的结果，不自己猜正常源', () => {
    const diag = read('src/views/DiagnosticsView.vue')
    expect(diag).toContain("r.masked ? '隐私源（已隐藏）' : r.name || r.site")
    expect(diag).toContain('probeStatusMeta(r)')
    expect(TOOLS).toContain('first.masked')
    expect(TOOLS).toContain('PROBE_STATUS_META[status].full')
  })

  it('后端五档检查齐全，且只有 full 计入正常源', () => {
    const java = read('../../../server/host/src/shared/routes/SourceProbeRoutes.java')
    for (const id of ['alive', 'tab', 'list', 'episode', 'play']) {
      expect(java, `缺 ${id} 检查`).toContain(`check("${id}"`)
    }
    expect(java).toContain('isNormalResult')
    expect(java).toContain('DEPTH_FULL')
    expect(java).toContain('DEPTH_SAMPLE')
    expect(java).toContain('allSiteKeys')
    expect(java).toContain('privacy')
  })

  it('后端出口统一脱敏、任务带 depth，full 有集数上限', () => {
    const java = read('../../../server/host/src/shared/routes/SourceProbeRoutes.java')
    expect(java).toContain('private static JSONObject publicResult(JSONObject r)')
    expect(java).toContain('out.put("masked", true)')
    expect(java).toContain('publicResults(results)')
    expect(java).toContain('arr.put(publicResult(r))')
    expect(java).toContain('boolean sitesSpecified = arr != null || !one.isEmpty()')
    expect(java).toContain('o.put("depth", t.depth)')
    expect(java).toContain('MAX_FULL_EPISODES = 50')
  })

  it('state 只出口当前站点集合：历史结果不污染统计，落盘同样收敛', () => {
    const java = read('../../../server/host/src/shared/routes/SourceProbeRoutes.java')
    // 当前集合来自 allSiteKeys（含锁定隐私源），出口再交给 publicResult 脱敏。
    expect(java).toContain('private static Set<String> currentStateSiteKeys()')
    expect(java).toContain('List<String> keys = h.allSiteKeys()')
    // stateJson：按 key 过滤，total/normal/abnormal 与 results 同口径。
    expect(java).toContain('if (current != null && !current.contains(e.getKey())) continue;')
    expect(java).toContain('o.put("total", total)')
    expect(java).toContain('o.put("abnormal", total - normal)')
    // 落盘也过滤，否则重启又读回几千条历史。
    const save = java.slice(java.indexOf('private static synchronized void saveQuietly()'))
    expect(save).toContain('currentStateSiteKeys()')
    // 文档同步（契约是消费者唯一能查的口径）。
    const contract = readFileSync(join(ROOT, '..', '..', '..', 'site', 'docs', 'dev', 'api-contract.md'), 'utf8')
    expect(contract).toContain('只包含当前已实现站点')
  })
})
