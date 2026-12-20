import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const ROOT = join(__dirname, '..')

function read(rel: string): string {
  return readFileSync(join(ROOT, rel), 'utf8')
}

/**
 * 源探测（/api/source-probe + tv_source_probe）的四处注册门禁。
 *
 * 漏一处外部 MCP / 应用内 AI 就看不见这个工具——与其它 tv_* 同一套教训
 * （见 ai-orchestrate.test.ts 的工具清单完整性）。
 */
describe('源探测：tv_source_probe 四处注册', () => {
  const TOOLS = read('src/ai/tools.ts')
  const ORCH = read('src/ai/orchestrate.ts')
  const BRIDGE = read('src/ai/bridge.ts')
  const COMMANDS = read('src/ai/commands.ts')

  it('tools.ts：实现 + TOOL_DEFS + TOOL_IMPL', () => {
    expect(TOOLS).toContain('export async function tvSourceProbe')
    expect(TOOLS).toContain("name: 'tv_source_probe'")
    expect(TOOLS).toContain('tv_source_probe: tvSourceProbe')
  })

  it('orchestrate.ts：给模型的 TOOLS 已注册', () => {
    expect(ORCH).toContain('tv_source_probe: {')
  })

  it('bridge.ts：外部 MCP 的 TOOL_IMPL 已注册且不丢 rounds', () => {
    expect(BRIDGE).toContain('tv_source_probe:')
    expect(BRIDGE).toContain('rounds: typeof a.rounds === \'number\' ? a.rounds : undefined')
  })

  it('orchestrate.ts：把 rounds 暴露给模型（不能只在 tools.ts 里收参）', () => {
    expect(ORCH).toContain('tv_source_probe: {')
    expect(ORCH).toContain("rounds: { type: 'number'")
    expect(ORCH).toContain('rounds: typeof a.rounds === \'number\' ? a.rounds : undefined')
  })

  it('commands.ts：中文标签已登记', () => {
    expect(COMMANDS).toContain("tv_source_probe: '源探测'")
  })

  it('api 代理封装与后端契约文档已同步', () => {
    const api = read('src/api/sourceProbe.ts')
    expect(api).toContain('/api/source-probe/state')
    expect(api).toContain('/api/source-probe/task/')
    // 空数组是显式「没有目标」；缺省才是默认全量（含锁定隐私源）。
    expect(api).toContain('if (sites) body.sites = sites')
    const contract = readFileSync(join(ROOT, '..', '..', '..', 'site', 'docs', 'dev', 'api-contract.md'), 'utf8')
    expect(contract).toContain('/api/source-probe')
    for (const field of ['scope', 'verified', 'note', 'runningTask', 'maskedKey', 'play.limited', 'play.external', 'parsePlayLines']) {
      expect(contract, `契约缺 ${field}`).toContain(field)
    }
    expect(contract).toContain('只包含当前已实现站点')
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
    expect(diag).toContain("r.masked ? '隐私源结果已隐藏' : r.name || r.site")
    expect(diag).toContain('probeStatusMeta(r)')
    expect(diag).toContain('probeStatusDetail(r)')
    expect(diag).toContain('probeResultKey(r, i)')
    expect(TOOLS).toContain('first.masked')
    expect(TOOLS).toContain('PROBE_STATUS_META[status].full')
    expect(TOOLS).toContain('describeProbeHints')
  })

  it('后端五档检查齐全，full/sample 计入 normal 兼容统计，抽检/截断/不稳不算完整验证', () => {
    const java = read('../../../server/host/src/shared/routes/SourceProbeRoutes.java')
    for (const id of ['alive', 'tab', 'list', 'episode', 'play']) {
      expect(java, `缺 ${id} 检查`).toContain(`check("${id}"`)
    }
    expect(java).toContain('isNormalResult')
    expect(java).toContain('DEPTH_FULL')
    expect(java).toContain('DEPTH_SAMPLE')
    expect(java).toContain('DEPTH_ALIVE')
    expect(java).toContain('DEPTH_DISPLAY')
    expect(java).toContain('res.put("scope", scope)')
    expect(java).toContain('res.put("scope", "partial")')
    expect(java).toContain('res.put("verified", false)')
    expect(java).toContain('res.put("verified", !sampling && !truncated && playOkAll)')
    expect(java).toContain('play.put("limited", truncated)')
    expect(java).toContain('addNote(res, "抽检模式')
    expect(java).toContain('addNote(res, "截断抽验')
    expect(java).toContain('passing.put("unstable", true)')
    expect(java).toContain('passing.put("verified", false)')
    expect(java).toContain('base.put("okRounds", 0)')
    expect(java).toContain('allSiteKeys')
    expect(java).toContain('privacy')
  })

  it('后端出口统一脱敏、任务带 depth，full 有 50 集上限', () => {
    const java = read('../../../server/host/src/shared/routes/SourceProbeRoutes.java')
    expect(java).toContain('private static JSONObject publicResult(JSONObject r)')
    expect(java).toContain('out.put("masked", true)')
    expect(java).toContain('out.put("maskedKey", maskedKey(site))')
    expect(java).toContain('out.put("note", note)')
    expect(java).toContain('publicResults(results)')
    expect(java).toContain('arr.put(publicResult(r))')
    expect(java).toContain('boolean sitesSpecified = arr != null || !one.isEmpty()')
    expect(java).toContain('o.put("depth", t.depth)')
    expect(java).toContain('MAX_FULL_EPISODES = 50')
    expect(java).toContain('o.put("runningTask", rt)')
    expect(java).toContain('rt.put("depth", active.depth)')
    expect(java).toContain('rt.put("elapsedMs"')
    expect(java).toContain('p.put("limited", play.optBoolean("limited", false))')
    expect(java).toContain('o.put("cancelled", t.cancelled)')
    expect(java).toContain('o.put("endedAt", t.endedAt)')
  })

  it('前端按 maskedKey/下标定位脱敏结果，不用空 site 互相覆盖或冒充真实站点', () => {
    const api = read('src/api/sourceProbe.ts')
    expect(api).toContain('export function probeResultKey')
    expect(api).toContain('result.site || result.maskedKey || `masked-${index}`')
    expect(api).toContain("sample: { label: '抽检'")
    expect(api).toContain("unverified: { label: '未全验'")
    expect(api).toContain('runningTask?: SourceProbeRunningTask')
    const state = read('src/components/settings/sourceState.ts')
    expect(state).toContain('const key = probeResultKey(r, i)')
    expect(state).toContain('const rt = st.runningTask')
    expect(state).toContain('个未完整验证')
    const picker = read('src/components/common/SitePickerDialog.vue')
    expect(picker).toContain('const key = probeResultKey(item, i)')
    expect(picker).toContain('probeResults.value[s.key]')
    const diag = read('src/views/DiagnosticsView.vue')
    expect(diag).toContain('隐藏 ${masked} 个')
    expect(diag).toContain('未完整验证 ${unverified} 个')
    expect(diag).toContain("r.masked ? '隐私源结果已隐藏' : r.name || r.site")
    expect(diag).toContain('r.note')
  })

  it('探测调用与生产健康/熔断/运行时日志隔离', () => {
    const java = read('../../../server/host/src/shared/routes/SourceProbeRoutes.java')
    expect(java).toContain('host.callProbe(site, action, body)')
    const server = read('../../../server/host/src/shared/ApiServer.java')
    expect(server).toContain('private static final ThreadLocal<Boolean> PROBE_CALL')
    expect(server).toContain('private static String callProbe(String site, String action, String body)')
    expect(server).toContain('PROBE_CALL.set(Boolean.TRUE)')
    expect(server).toContain('boolean probeCall = isProbeCall()')
    expect(server).toContain('boolean trackHealth = !"live".equals(action) && !probeCall')
    expect(server).toContain('if (!isProbeCall())')
    const contract = readFileSync(join(ROOT, '..', '..', '..', 'site', 'docs', 'dev', 'api-contract.md'), 'utf8')
    expect(contract).toContain('探测与生产链路**隔离**')
    expect(contract).toContain('未验证')
    expect(contract).toContain('应用内可播')
    expect(contract).toContain('/api/proxy/stream')
    expect(contract).toContain('/api/proxy/image')
    expect(contract).toContain('/proxy/<do>.mpd')
  })

  it('parsePlayLines 前后端同规则', () => {
    const fe = read('src/api/index.ts')
    const be = read('../../../server/host/src/shared/routes/SourceProbeRoutes.java')
    const feStart = fe.indexOf('export function parsePlayLines(')
    const feFn = fe.slice(feStart, fe.indexOf('\n}', feStart) + 2)
    expect(feFn).toContain('if (!from || !url) return []')
    expect(feFn).toContain("from.split('$$$')")
    expect(feFn).toContain("url.split('$$$')")
    expect(feFn).toContain(".split('#')")
    expect(feFn).toContain('.filter(Boolean)')
    expect(feFn).toContain("item.indexOf('$')")
    expect(feFn).toContain('if (idx < 0) return { name: item, url: item }')
    expect(feFn).toContain('{ name: item.slice(0, idx), url: item.slice(idx + 1) }')
    const beStart = be.indexOf('private static List<Line> parsePlayLines(')
    const beFn = be.slice(beStart, be.indexOf('\n    }', beStart) + 6)
    expect(beFn).toContain('if (from == null || from.isEmpty() || url == null || url.isEmpty()) return out;')
    expect(beFn).toContain('from.split("\\\\$\\\\$\\\\$", -1)')
    expect(beFn).toContain('url.split("\\\\$\\\\$\\\\$", -1)')
    expect(beFn).toContain('g.split("#")')
    expect(beFn).toContain('if (part.isEmpty()) continue;')
    expect(beFn).toContain("int idx = part.indexOf('$');")
    expect(beFn).toContain('new Ep(part, part)')
    expect(beFn).toContain('new Ep(part.substring(0, idx), part.substring(idx + 1))')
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
    const save = java.slice(java.indexOf('private static void saveQuietly()'))
    expect(save).toContain('currentStateSiteKeys()')
    // 文档同步（契约是消费者唯一能查的口径）。
    const contract = readFileSync(join(ROOT, '..', '..', '..', 'site', 'docs', 'dev', 'api-contract.md'), 'utf8')
    expect(contract).toContain('只包含当前已实现站点')
  })
})
