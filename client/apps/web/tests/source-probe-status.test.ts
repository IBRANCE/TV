import { describe, expect, it } from 'vitest'
import {
  PROBE_STATUS_META,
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
  it('枚举覆盖完整/浅层通过/失败/隐藏/未测，短标不超 3 字', () => {
    expect(Object.keys(PROBE_STATUS_META)).toEqual([
      'normal', 'aliveOnly', 'displayOnly', 'unreachable', 'display', 'play', 'masked', 'untested',
    ])
    for (const meta of Object.values(PROBE_STATUS_META)) {
      expect(meta.label.length).toBeLessThanOrEqual(3)
    }
  })

  it('三层全过是 normal，没有结果是 untested', () => {
    expect(probeStatusOf(result([], true))).toBe('normal')
    expect(probeStatusOf(null)).toBe('untested')
    expect(probeStatusOf(undefined)).toBe('untested')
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
    expect(probeStatusOf(sample)).toBe('normal')
  })

  it('锁定隐私源的脱敏结果不冒充正常源，也不暴露身份字段', () => {
    const masked = result([], true)
    masked.masked = true
    masked.site = ''
    masked.name = ''
    masked.privacy = true
    expect(probeStatusOf(masked)).toBe('masked')
    expect(probeStatusDetail(masked)).toBe('隐私源结果已隐藏')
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

  it('搜索验证通过的搜索型源是 normal（2026-12-17 报告误报「不展示 tab」）', () => {
    const r = searchOnlyResult(true)
    r.sample = { searchOnly: true } as SourceProbeResult['sample']
    expect(probeStatusOf(r)).toBe('normal')
  })

  it('站点真挂了（class 空且搜索也空）维持展示异常，不能被误判成搜索型', () => {
    const r = searchOnlyResult(false)
    r.problems = ['不展示 tab：home.class 为空']
    expect(probeStatusOf(r)).toBe('display')
    expect(probeStatusDetail(r)).toBe('不展示 tab：home.class 为空')
  })
})

describe('网盘分享链接与连接级直连重验（宿主探测层 2026-12-17 新行为）', () => {
  /** 宿主 judgePlay 对网盘分享页（parse=0）降级预检后的 play 明细形状。 */
  function netdiskResult(pass: boolean): SourceProbeResult {
    const r = result([
      { id: 'alive', ok: true, detail: 'home 正常（800ms）' },
      { id: 'tab', ok: true, detail: '2 类' },
      { id: 'list', ok: true, detail: '2 条' },
      { id: 'episode', ok: true, detail: '2 集' },
      {
        id: 'play',
        ok: pass,
        detail: pass
          ? '2/2 集可播（含网盘分享链接 2 条，降级预检）'
          : '2/2 集可播，2 集失败',
      },
    ], pass)
    if (!pass) {
      r.problems = ['不能播放：2/2 集失败（第01集 网盘分享链接不可达：HTTP 404）']
      r.checks = r.checks.map((c) => (c.id === 'play' ? { ...c, ok: false, detail: '网盘分享链接不可达：HTTP 404' } : c))
    }
    return r
  }

  it('网盘源 play 降级预检通过（不再报「返回的是网页而非媒体」）是 normal', () => {
    expect(probeStatusOf(netdiskResult(true))).toBe('normal')
  })

  it('分享链接真失效（网盘分享链接不可达）仍是 play 档，tooltip 给出降级原因', () => {
    const r = netdiskResult(false)
    expect(probeStatusOf(r)).toBe('play')
    expect(probeStatusDetail(r)).toBe('不能播放：2/2 集失败（第01集 网盘分享链接不可达：HTTP 404）')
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
