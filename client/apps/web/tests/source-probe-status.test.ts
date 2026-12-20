import { describe, expect, it } from 'vitest'
import {
  PROBE_STATUS_META,
  probeResultKey,
  probeStatusDetail,
  probeStatusOf,
  type SourceProbeResult,
} from '../src/api/sourceProbe'

function result(checks: Array<{ id: string; ok: boolean; detail?: string }>, ok = false): SourceProbeResult {
  return {
    site: 's',
    name: 'S',
    ok,
    at: 1,
    ms: 1,
    checks: checks.map((c) => ({ id: c.id, ok: c.ok, detail: c.detail || '' })),
    problems: [],
  }
}

describe('源列表角标：主状态与浅层通过', () => {
  it('枚举覆盖完整/抽检/未全验/浅层/失败/隐藏/未测，短标不超 3 字', () => {
    expect(Object.keys(PROBE_STATUS_META)).toEqual([
      'normal', 'sample', 'unverified', 'aliveOnly', 'displayOnly',
      'unreachable', 'display', 'play', 'external', 'masked', 'incomplete', 'untested',
    ])
    for (const meta of Object.values(PROBE_STATUS_META)) {
      expect(meta.label.length).toBeLessThanOrEqual(3)
    }
  })

  it('三层全过是 normal（旧结果无新字段也兼容），没有结果是 untested', () => {
    expect(probeStatusOf(result([], true))).toBe('normal')
    expect(probeStatusOf(null)).toBe('untested')
    expect(probeStatusOf(undefined)).toBe('untested')
  })

  it('预算/取消/异常中断有说明时是 incomplete，不冒充「未测」', () => {
    const r = result([{ id: 'alive', ok: true }], false)
    r.note = '单站预算耗尽'
    expect(probeStatusOf(r)).toBe('incomplete')
    expect(probeStatusDetail(r)).toBe('单站预算耗尽')
    r.problems = ['探测被取消']
    expect(probeStatusDetail(r)).toBe('探测被取消')
    const empty = result([{ id: 'alive', ok: true }], false)
    expect(probeStatusOf(empty)).toBe('untested')
  })

  it('抽检通过不等于完整验证：sample 状态、文案与 note', () => {
    const sample = result([], true)
    sample.depth = 'sample'
    sample.scope = 'sample'
    sample.verified = false
    sample.rounds = 1
    sample.okRounds = 1
    sample.note = '抽检模式：只验证随机 1 集，不等同全量'
    expect(probeStatusOf(sample)).toBe('sample')
    expect(PROBE_STATUS_META.sample.full).toBe('抽检通过（未完整验证）')
    expect(probeStatusDetail(sample)).toBe('抽检模式：只验证随机 1 集，不等同全量')
  })

  it('full 截断/verified=false/play.limited/多轮不稳都标未全验，不冒充正常', () => {
    const partial = result([], true)
    partial.depth = 'full'
    partial.scope = 'partial'
    partial.verified = false
    partial.play = { total: 120, checked: 50, okCount: 50, failCount: 0, limited: true, ms: 1 }
    partial.note = '截断抽验：最多验 50 集，共 120 集'
    expect(probeStatusOf(partial)).toBe('unverified')
    expect(PROBE_STATUS_META.unverified.full).toBe('未完整验证')
    expect(probeStatusDetail(partial)).toBe('截断抽验：最多验 50 集，共 120 集')

    const fallbackLimited = result([], true)
    fallbackLimited.depth = 'full'
    fallbackLimited.verified = false
    fallbackLimited.play = { total: 120, checked: 50, okCount: 50, failCount: 0, limited: true, ms: 1 }
    expect(probeStatusDetail(fallbackLimited)).toBe('截断抽验：已验 50 集，共 120 集')

    const unstable = result([], true)
    unstable.depth = 'full'
    unstable.scope = 'full'
    unstable.verified = false
    unstable.unstable = true
    unstable.rounds = 3
    unstable.okRounds = 1
    expect(probeStatusOf(unstable)).toBe('unverified')
    expect(probeStatusDetail(unstable)).toBe('复跑 3 轮仅 1 轮通过')

    const verified = result([], true)
    verified.depth = 'full'
    verified.scope = 'full'
    verified.verified = true
    verified.rounds = 1
    verified.okRounds = 1
    expect(probeStatusOf(verified)).toBe('normal')
  })

  it('alive/display 成功不算正常源，各有独立状态与文案', () => {
    const alive = result([{ id: 'alive', ok: true }], true)
    alive.depth = 'alive'
    expect(probeStatusOf(alive)).toBe('aliveOnly')
    expect(PROBE_STATUS_META[probeStatusOf(alive)].full).toBe('仅探活通过')
    expect(probeStatusDetail(alive)).toBe('仅探活通过')

    const display = result([{ id: 'alive', ok: true }, { id: 'tab', ok: true }], true)
    display.depth = 'display'
    expect(probeStatusOf(display)).toBe('displayOnly')
    expect(PROBE_STATUS_META[probeStatusOf(display)].full).toBe('仅展示通过')

    const sample = result([], true)
    sample.depth = 'sample'
    sample.scope = 'sample'
    sample.verified = false
    expect(probeStatusOf(sample)).toBe('sample')
  })

  it('锁定隐私源的脱敏结果不冒充正常源，也不暴露身份字段', () => {
    const masked = result([], true)
    masked.masked = true
    masked.site = ''
    masked.name = ''
    masked.privacy = true
    masked.maskedKey = 'm-0123456789ab'
    masked.depth = 'full'
    masked.scope = 'full'
    masked.verified = true
    expect(probeStatusOf(masked)).toBe('masked')
    expect(probeStatusDetail(masked)).toBe('隐私源结果已隐藏')
    expect(probeResultKey(masked)).toBe('m-0123456789ab')
  })

  it('probeResultKey 区分脱敏结果：空 site 不互相覆盖，缺 maskedKey 退回下标', () => {
    const a = { ...result([], true), masked: true, site: '', name: '', maskedKey: 'm-aaa' }
    const b = { ...result([], true), masked: true, site: '', name: '', maskedKey: 'm-bbb' }
    const noKey = { ...result([], true), masked: true, site: '', name: '' }
    expect(probeResultKey(result([], true))).toBe('s')
    expect(probeResultKey(a)).toBe('m-aaa')
    expect(probeResultKey(b)).toBe('m-bbb')
    expect(new Set([probeResultKey(a), probeResultKey(b)]).size).toBe(2)
    expect(probeResultKey(noKey, 1)).toBe('masked-1')
    expect(probeResultKey({ ...noKey }, 2)).toBe('masked-2')
    expect(probeResultKey(null)).toBe('')
  })

  it('优先级：探活失败 > 展示异常 > 播放失败', () => {
    expect(probeStatusOf(result([
      { id: 'alive', ok: false },
      { id: 'tab', ok: false },
      { id: 'play', ok: false },
    ]))).toBe('unreachable')
    expect(probeStatusOf(result([
      { id: 'tab', ok: false },
      { id: 'play', ok: false },
    ]))).toBe('display')
    expect(probeStatusOf(result([{ id: 'play', ok: false }]))).toBe('play')
  })

  it('tooltip 取第一条坏点，不输出整份 checks', () => {
    const r = result([{ id: 'alive', ok: false, detail: 'home 返回错误：guard' }])
    r.problems = ['探活失败：home 返回错误：guard']
    expect(probeStatusDetail(r)).toBe('探活失败：home 返回错误：guard')
  })
})

describe('搜索型源：无分类走搜索，不算展示层失败', () => {
  /** 珈珈搜索/GG盘 这类聚合源的后端真实形状：home.class 空，搜索命中后 tab/list 记 ok */
  function searchOnlyResult(ok: boolean): SourceProbeResult {
    return result([
      { id: 'alive', ok: true, detail: 'home 正常（1200ms）' },
      {
        id: 'tab',
        ok,
        detail: ok ? '纯搜索源：home 无分类，以搜索验证代替（搜索『海』20 条）' : 'home.class 为空（没有可展示的 tab）',
      },
      {
        id: 'list',
        ok,
        detail: ok ? '以搜索验证代替：搜索『海』20 条命中' : '列表为空（category 与 home.list 都没有条目）',
      },
      { id: 'episode', ok: false, detail: '未执行（没有可用的列表项）' },
      { id: 'play', ok: false, detail: '未执行（没有可用的列表项）' },
    ], ok)
  }

  it('搜索验证通过的搜索型源：旧结果 normal；抽检结果仍标 sample', () => {
    const r = searchOnlyResult(true)
    r.sample = { searchOnly: true } as SourceProbeResult['sample']
    expect(probeStatusOf(r)).toBe('normal')
    r.depth = 'sample'
    r.scope = 'sample'
    r.verified = false
    r.note = '抽检模式：只验证随机 1 集，不等同全量'
    expect(probeStatusOf(r)).toBe('sample')
  })

  it('站点真挂了（class 空且搜索也空）维持展示异常，不能被误判成搜索型', () => {
    const r = searchOnlyResult(false)
    r.problems = ['不展示 tab：home.class 为空']
    expect(probeStatusOf(r)).toBe('display')
    expect(probeStatusDetail(r)).toBe('不展示 tab：home.class 为空')
  })
})

describe('网盘分享链接与连接级直连重验（宿主探测层 2026-12-17 新行为）', () => {
  /** 宿主 judgePlay 对网盘分享页（parse=0）的 play 明细形状。 */
  function netdiskResult(reason: string, external: number): SourceProbeResult {
    const r = result([
      { id: 'alive', ok: true, detail: 'home 正常（800ms）' },
      { id: 'tab', ok: true, detail: '2 类' },
      { id: 'list', ok: true, detail: '2 条' },
      { id: 'episode', ok: true, detail: '2 集' },
      { id: 'play', ok: false, detail: reason },
    ])
    r.play = {
      total: 2, checked: 2, okCount: 0, failCount: 2,
      external, limited: false, ms: 1,
    }
    r.problems = [external === 2
      ? '应用内不能播放：2 集为网盘分享链接，需在网盘应用里打开'
      : `不能播放：2/2 集失败（第01集 ${reason}）`]
    return r
  }

  it('链接有效的网盘分享页是「外部」，不冒充应用内可播也不当成源坏了', () => {
    const r = netdiskResult('网盘分享链接有效，但只能在网盘应用里打开，应用内不能播放', 2)
    expect(probeStatusOf(r)).toBe('external')
    expect(PROBE_STATUS_META.external.full).toContain('应用内不可播')
    expect(probeStatusDetail(r)).toContain('网盘分享链接')
  })

  it('分享链接真失效是真坏点，仍标「播不了」并给可达性原因', () => {
    const r = netdiskResult('网盘分享链接不可达：HTTP 404', 0)
    expect(probeStatusOf(r)).toBe('play')
    expect(probeStatusDetail(r)).toContain('网盘分享链接不可达')
  })

  it('代理出口 SSL/连接抖动经直连重验通过后不算坏点', () => {
    // 宿主 retryDirectOnCdnReject 纳入连接级异常后的留痕明细（HTTP code=0 的失败）
    const r = result([
      { id: 'alive', ok: true, detail: 'home 正常（1200ms）' },
      { id: 'tab', ok: true, detail: '1 类' },
      { id: 'list', ok: true, detail: '28 条' },
      { id: 'episode', ok: true, detail: '28 集' },
      {
        id: 'play',
        ok: true,
        detail: '28/28 集可播',
      },
    ], true)
    expect(probeStatusOf(r)).toBe('normal')
    // 同一源若直连重验也失败，坏点照常落 play 档
    const bad = result([
      { id: 'alive', ok: true, detail: 'home 正常（1200ms）' },
      { id: 'tab', ok: true, detail: '1 类' },
      { id: 'list', ok: true, detail: '28 条' },
      { id: 'episode', ok: true, detail: '28 集' },
      { id: 'play', ok: false, detail: 'SSLHandshakeException' },
    ])
    bad.problems = ['不能播放：1/1 集失败（HD中字 SSLHandshakeException）']
    expect(probeStatusOf(bad)).toBe('play')
    expect(probeStatusDetail(bad)).toBe('不能播放：1/1 集失败（HD中字 SSLHandshakeException）')
  })
})
