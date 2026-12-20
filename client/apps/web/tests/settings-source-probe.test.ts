import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

/**
 * 设置页「状态生命周期」回归（2026-12-17）。
 *
 * 背景：二期拆分把源探测与弹层开关从 SettingsView 的 setup 搬进了模块单例
 * （sourceState.ts / aboutState.ts），于是它们不再随组件卸载销毁。两个用户可见 bug：
 *   P1 启动源探测后离开设置页再回来：一直显示「源探测中 N/M」、弹层按钮永久
 *      disabled、卸载期间跑完的结果永不落库，只能整页刷新；
 *   P2 站点明细 / 隐私源 / 源配置历史 / 版本历史是 Teleport to body 的弹层，
 *      离开再回来会自动重开（基线是 per-mount，卸载即销毁）。
 *
 * 这里锁住两条修法：
 *   1) initSourceState()（= SourceSection 重新挂载）接回没跑完的探测任务：
 *      立刻拉一次 + 重建 1s 轮询，已完成的结果当场落库；
 *   2) resetSourceUiState()（SettingsView 卸载时）与 initAboutState()（AboutSection
 *      挂载时）把模块级弹层状态复位。
 *
 * 红/绿：把 initSourceState 里的 resumeSourceProbePoll() 或 SettingsView 的
 * resetSourceUiState() 删掉，下面分别有断言当场变红（见报告里的红证据）。
 */

/**
 * 只打桩三个源探测端点：本文件测的是**轮询生命周期**，不是 HTTP 契约
 * （契约有 source-probe-contract.test.ts）。其余导出（PROBE_STATUS_META 等）
 * 保持真实实现，避免 mock 面太宽后测不到真代码。
 */
const probeMocks = vi.hoisted(() => ({
  startSourceProbe: vi.fn(),
  cancelSourceProbe: vi.fn(),
  fetchSourceProbeTask: vi.fn(),
  fetchSourceProbeState: vi.fn(),
}))
vi.mock('@/api/sourceProbe', async (importOriginal) => {
  const real = await importOriginal<typeof import('@/api/sourceProbe')>()
  return { ...real, ...probeMocks }
})

import type { SourceProbeResult, SourceProbeTask } from '@/api/sourceProbe'
import {
  healthMsg,
  initSourceState,
  privacyOpen,
  resetSourceUiState,
  showSites,
  siteFilter,
  siteKeyword,
  siteSel,
  sourceDlgOpen,
  sourceProbeDepth,
  sourceProbeTask,
  sourceProbing,
  sourceProbeMap,
  probeBadge,
  probeBadgeTip,
  startSourceProbeTask,
  cancelSourceProbeTask,
  stopSourceProbePoll,
} from '../src/components/settings/sourceState'
import { aboutNotesOpen, aboutOpen } from '../src/components/settings/aboutState'
import AboutSection from '../src/components/settings/AboutSection.vue'

function probeResult(site: string, ok: boolean): SourceProbeResult {
  return { site, name: site, ok, at: 1, ms: 12, checks: [], problems: [] }
}

function runningTask(taskId = 't1'): SourceProbeTask {
  return {
    ok: true, taskId, done: false, total: 3, finished: 1,
    normal: 1, abnormal: 0, startedAt: 1, endedAt: 0, results: [],
  }
}

function doneTask(taskId = 't1'): SourceProbeTask {
  return {
    ok: true, taskId, done: true, total: 2, finished: 2,
    normal: 1, abnormal: 1, startedAt: 1, endedAt: 9,
    results: [probeResult('demo1', true), probeResult('demo2', false)],
  }
}

/**
 * initSourceState() 会顺带跑首屏装载（多仓缓存 / 备份 / 包列表 / policy…），
 * 这里按真实形状回最小 JSON：空对象会让 `cfgBackup.value.at` 这类读取直接抛。
 */
const ROUTES: Record<string, unknown> = {
  '/api/sites': { sites: [], ext: [] },
  '/api/sites/pending': { sites: [] },
  '/api/privacy/status': { configured: false, locked: false, count: 0 },
  '/api/config/backup': { backup: { exists: false } },
  '/api/config/depot': { cached: false, entries: [] },
  '/api/config/packs': { ok: true, packs: [] },
  '/api/config/import': { ok: true },
  '/api/policy': {},
  '/api/health/state': { sites: {} },
}

function stubFetch(): void {
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
    const raw = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url
    const path = new URL(raw, 'http://stub.local').pathname
    const payload = ROUTES[path] ?? {}
    return new Response(JSON.stringify(payload), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    })
  }))
}

beforeEach(() => {
  vi.useFakeTimers()
  setActivePinia(createPinia())
  stubFetch()
  probeMocks.startSourceProbe.mockReset()
  probeMocks.cancelSourceProbe.mockReset()
  probeMocks.fetchSourceProbeTask.mockReset()
  probeMocks.fetchSourceProbeState.mockReset()
  sourceProbeDepth.value = 'sample'
  siteFilter.value = 'all'
  // 模块级单例在本文件内共享：每条用例前把上一条留下的任务清掉
  sourceProbeTask.value = null
  healthMsg.value = ''
})

afterEach(() => {
  stopSourceProbePoll()
  sourceProbeTask.value = null
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('P1 源探测：离开设置页再回来必须接回轮询', () => {
  it('任务未完成时重新挂载：立刻拉一次 + 重建 1s 轮询，不再卡在「源探测中」', async () => {
    probeMocks.startSourceProbe.mockResolvedValue({ ok: true, taskId: 't1', total: 3 })
    probeMocks.fetchSourceProbeTask.mockResolvedValue(runningTask('t1'))
    await startSourceProbeTask(['demo1'])
    expect(sourceProbing.value).toBe(true)

    // 离开设置页：SettingsView 只清 interval，任务与「探测中」都留着（bug 的起点）
    stopSourceProbePoll()
    const beforeLeave = probeMocks.fetchSourceProbeTask.mock.calls.length
    await vi.advanceTimersByTimeAsync(5000)
    expect(probeMocks.fetchSourceProbeTask.mock.calls.length, '卸载后不该再轮询').toBe(beforeLeave)
    expect(sourceProbing.value, '卸载后任务仍是进行中，这正是重进必须接收的状态').toBe(true)

    // 重新挂载：SourceSection setup → initSourceState()
    initSourceState()
    await vi.advanceTimersByTimeAsync(0)
    expect(
      probeMocks.fetchSourceProbeTask.mock.calls.length,
      '重进必须立刻拉一次，不能只等下一拍（等下一拍就白等 1 秒）',
    ).toBeGreaterThan(beforeLeave)
    expect(probeMocks.fetchSourceProbeTask).toHaveBeenCalledWith('t1')

    const afterResume = probeMocks.fetchSourceProbeTask.mock.calls.length
    await vi.advanceTimersByTimeAsync(1000)
    expect(
      probeMocks.fetchSourceProbeTask.mock.calls.length,
      '1s interval 必须重建：否则进度条再也不动',
    ).toBe(afterResume + 1)
  })

  it('卸载期间后端已跑完：重进收编结果并落库，不残留「探测中」', async () => {
    probeMocks.startSourceProbe.mockResolvedValue({ ok: true, taskId: 't2', total: 2 })
    probeMocks.fetchSourceProbeTask.mockResolvedValue(runningTask('t2'))
    await startSourceProbeTask(['demo1'])
    stopSourceProbePoll()

    // 离开后的这段时间任务跑完了：结果没落库是因为没人轮询
    probeMocks.fetchSourceProbeTask.mockResolvedValue(doneTask('t2'))
    probeMocks.fetchSourceProbeState.mockResolvedValue({
      ok: true, at: 9, durationMs: 1000, total: 2, normal: 1, abnormal: 1,
      running: '', results: [probeResult('demo1', true), probeResult('demo2', false)],
    })

    initSourceState()
    await vi.advanceTimersByTimeAsync(0)
    expect(sourceProbeTask.value?.done, '已完成的任务要收编，而不是继续显示探测中').toBe(true)
    expect(sourceProbing.value, '按钮必须解除 disabled').toBe(false)
    expect(probeMocks.fetchSourceProbeState, '结果要落库（探测状态表）').toHaveBeenCalled()
    expect(healthMsg.value, '要给出完成结论，而不是停在上一句「启动中」').toContain('源探测完成')

    // done 之后必须停表：继续每秒拉一次是纯浪费
    const settled = probeMocks.fetchSourceProbeTask.mock.calls.length
    await vi.advanceTimersByTimeAsync(3000)
    expect(probeMocks.fetchSourceProbeTask.mock.calls.length, '完成后不再轮询').toBe(settled)
  })

  it('已完成的任务重进不再起轮询（防重复请求）', async () => {
    sourceProbeTask.value = doneTask('t3')
    initSourceState()
    await vi.advanceTimersByTimeAsync(3000)
    expect(probeMocks.fetchSourceProbeTask, '已完成的任务不该被接回').not.toHaveBeenCalled()
  })
})

describe('P1 源探测：目标语义、失败态与任务深度', () => {
  it('勾选的源原样传给 startSourceProbe，不会升级为全量', async () => {
    probeMocks.startSourceProbe.mockResolvedValue({ ok: true, taskId: 'sel', total: 2, depth: 'sample' })
    probeMocks.fetchSourceProbeTask.mockResolvedValue(runningTask('sel'))
    await startSourceProbeTask(['demo1', 'demo2'])
    expect(probeMocks.startSourceProbe).toHaveBeenCalledWith(['demo1', 'demo2'], { depth: 'sample' })
  })

  it('非 all 且当前筛选没有源：直接提示并停止，绝不转 all', async () => {
    siteFilter.value = 'failed'
    await startSourceProbeTask([])
    expect(probeMocks.startSourceProbe, '空目标不该发请求').not.toHaveBeenCalled()
    expect(healthMsg.value).toContain('当前筛选没有源')
    expect(sourceProbing.value).toBe(false)
  })

  it('start 没返回 taskId：进入失败态且不开轮询', async () => {
    probeMocks.startSourceProbe.mockResolvedValue({ ok: true, total: 0 })
    await startSourceProbeTask(['demo1'])
    expect(sourceProbeTask.value?.failed).toBe(true)
    expect(sourceProbing.value).toBe(false)
    await vi.advanceTimersByTimeAsync(3000)
    expect(probeMocks.fetchSourceProbeTask, '没有 taskId 时绝不能轮询').not.toHaveBeenCalled()
  })

  it('轮询遇到 404：立即停表并进入失败态（不永久探测中）', async () => {
    probeMocks.startSourceProbe.mockResolvedValue({ ok: true, taskId: 'gone', total: 1 })
    probeMocks.fetchSourceProbeTask.mockRejectedValue(new Error('[GET] /api/source-probe/task/gone → 404 探测任务不存在或已过期'))
    await startSourceProbeTask(['demo1'])
    await vi.advanceTimersByTimeAsync(1000)
    expect(sourceProbeTask.value?.failed).toBe(true)
    expect(healthMsg.value).toContain('任务已停止')
    const settled = probeMocks.fetchSourceProbeTask.mock.calls.length
    await vi.advanceTimersByTimeAsync(3000)
    expect(probeMocks.fetchSourceProbeTask.mock.calls.length, '失败后不再轮询').toBe(settled)
  })

  it('取消探测：请求后端取消、停表并结束本地任务', async () => {
    probeMocks.startSourceProbe.mockResolvedValue({ ok: true, taskId: 'cancel', total: 2, depth: 'sample' })
    probeMocks.fetchSourceProbeTask.mockResolvedValue(runningTask('cancel'))
    probeMocks.cancelSourceProbe.mockResolvedValue({ ok: true, taskId: 'cancel', cancelled: true })
    await startSourceProbeTask(['demo1'])
    expect(sourceProbing.value).toBe(true)

    await cancelSourceProbeTask()
    expect(probeMocks.cancelSourceProbe).toHaveBeenCalledWith('cancel')
    expect(sourceProbeTask.value?.done).toBe(true)
    expect(sourceProbing.value).toBe(false)
    expect(healthMsg.value).toContain('已取消')

    const settled = probeMocks.fetchSourceProbeTask.mock.calls.length
    await vi.advanceTimersByTimeAsync(3000)
    expect(probeMocks.fetchSourceProbeTask.mock.calls.length, '取消后不再轮询').toBe(settled)
  })

  it('启动请求在途时重复点击不会起第二个任务', async () => {
    let resolveStart: (v: unknown) => void = () => {}
    probeMocks.startSourceProbe.mockReturnValue(new Promise((resolve) => { resolveStart = resolve }))
    const first = startSourceProbeTask(['demo1'])
    const second = startSourceProbeTask(['demo1'])
    expect(probeMocks.startSourceProbe).toHaveBeenCalledTimes(1)
    resolveStart({ ok: true, taskId: 'once', total: 1, depth: 'sample' })
    await Promise.all([first, second])
  })

  it('state.running 能接回后端仍在跑的任务', async () => {
    probeMocks.fetchSourceProbeState.mockResolvedValue({
      ok: true, at: 1, durationMs: 0, total: 3, normal: 0, abnormal: 0,
      running: 'remote', results: [],
    })
    probeMocks.fetchSourceProbeTask.mockResolvedValue(runningTask('remote'))
    initSourceState()
    await vi.advanceTimersByTimeAsync(0)
    expect(probeMocks.fetchSourceProbeTask).toHaveBeenCalledWith('remote')
    expect(sourceProbing.value).toBe(true)
  })

  it('state.runningTask 的 id/depth/total/finished 能接回轮询进度（running 为空也生效）', async () => {
    probeMocks.fetchSourceProbeState.mockResolvedValue({
      ok: true, at: 1, durationMs: 0, total: 2, normal: 0, abnormal: 0, running: '',
      runningTask: {
        id: 'rt1', depth: 'sample', total: 2, finished: 1,
        startedAt: 100, elapsedMs: 500, cancelled: false,
      },
      results: [
        { ...probeResult('demo1', true), depth: 'sample', scope: 'sample', verified: false },
      ],
    })
    probeMocks.fetchSourceProbeTask.mockResolvedValue({
      ...runningTask('rt1'), depth: 'sample', total: 2, finished: 1, startedAt: 100,
    })
    initSourceState()
    await vi.advanceTimersByTimeAsync(0)
    expect(probeMocks.fetchSourceProbeTask).toHaveBeenCalledWith('rt1')
    expect(sourceProbing.value).toBe(true)
    expect(sourceProbeTask.value?.depth).toBe('sample')
    expect(sourceProbeTask.value?.total).toBe(2)
    expect(sourceProbeTask.value?.finished).toBe(1)
    expect(sourceProbeTask.value?.startedAt).toBe(100)
  })

  it('脱敏隐私源结果按 maskedKey 保留，不因空 site 互相覆盖也不冒充真实站点', async () => {
    probeMocks.fetchSourceProbeState.mockResolvedValue({
      ok: true, at: 1, durationMs: 1, total: 2, normal: 2, abnormal: 0, running: '',
      results: [
        {
          site: '', name: '', privacy: true, masked: true, maskedKey: 'm-aaa',
          ok: true, at: 1, ms: 1, depth: 'full', scope: 'full', verified: true,
          checks: [], problems: [],
        },
        {
          site: '', name: '', privacy: true, masked: true, maskedKey: 'm-bbb',
          ok: true, at: 1, ms: 1, depth: 'sample', scope: 'sample', verified: false,
          note: '抽检模式：只验证随机 1 集，不等同全量', checks: [], problems: [],
        },
      ],
    })
    initSourceState()
    await vi.advanceTimersByTimeAsync(0)
    expect(Object.keys(sourceProbeMap.value).sort()).toEqual(['m-aaa', 'm-bbb'])
    expect(sourceProbeMap.value['m-bbb'].masked).toBe(true)
    expect((probeBadge as any)({ key: 'demo1', name: 'demo1', api: 'csp_demo1' }).label).toBe('未测')
  })

  it('抽检/未完整验证结果角标不显示「正常」，提示可直接看到 note', async () => {
    probeMocks.fetchSourceProbeState.mockResolvedValue({
      ok: true, at: 1, durationMs: 1, total: 1, normal: 1, abnormal: 0, running: '',
      results: [{
        ...probeResult('demo1', true),
        depth: 'sample',
        scope: 'sample',
        verified: false,
        note: '抽检模式：只验证随机 1 集，不等同全量',
      }],
    })
    initSourceState()
    await vi.advanceTimersByTimeAsync(0)
    const site = { key: 'demo1', name: 'demo1', api: 'csp_demo1' } as any
    expect(probeBadge(site).label).toBe('抽检')
    expect(probeBadge(site).label).not.toBe('正常')
    expect(probeBadgeTip(site)).toContain('抽检模式')
  })

  it('完成文案用「可用」并提示未完整验证数', async () => {
    probeMocks.startSourceProbe.mockResolvedValue({ ok: true, taskId: 'mixed', total: 2, depth: 'full' })
    probeMocks.fetchSourceProbeTask.mockResolvedValue({
      ...doneTask('mixed'),
      total: 2,
      normal: 2,
      abnormal: 0,
      results: [
        {
          ...probeResult('demo1', true),
          depth: 'full', scope: 'full', verified: true,
        },
        {
          ...probeResult('demo2', true),
          depth: 'sample', scope: 'sample', verified: false,
          note: '抽检模式：只验证随机 1 集，不等同全量',
        },
      ],
    })
    probeMocks.fetchSourceProbeState.mockResolvedValue({
      ok: true, at: 9, durationMs: 1, total: 0, normal: 0, abnormal: 0, running: '', results: [],
    })
    await startSourceProbeTask(['demo1'])
    await vi.advanceTimersByTimeAsync(1000)
    expect(healthMsg.value).toContain('2/2 可用')
    expect(healthMsg.value).toContain('1 个未完整验证')
    expect(healthMsg.value).not.toContain('正常')
  })

  it('运行期就把新结果并入角标表，不必等任务 done', async () => {
    probeMocks.startSourceProbe.mockResolvedValue({ ok: true, taskId: 'live', total: 2, depth: 'sample' })
    probeMocks.fetchSourceProbeTask.mockResolvedValue({
      ...runningTask('live'), results: [probeResult('demo1', true)],
    })
    await startSourceProbeTask(['demo1'])
    await vi.advanceTimersByTimeAsync(1000)
    expect((probeBadge as any)({ key: 'demo1', name: 'demo1', api: 'csp_demo1' }).label).toBe('正常')
  })

  it('完成文案用任务自己的 depth，不被运行中切换的 UI 深度改写', async () => {
    probeMocks.startSourceProbe.mockResolvedValue({ ok: true, taskId: 'depth', total: 1, depth: 'display' })
    probeMocks.fetchSourceProbeTask.mockResolvedValue({
      ...doneTask('depth'), depth: 'display', results: [],
    })
    probeMocks.fetchSourceProbeState.mockResolvedValue({
      ok: true, at: 9, durationMs: 1, total: 1, normal: 0, abnormal: 0, running: '', results: [],
    })
    await startSourceProbeTask(['demo1'])
    sourceProbeDepth.value = 'full'
    await vi.advanceTimersByTimeAsync(1000)
    expect(healthMsg.value, '任务启动时是仅展示，不能按切换后的完整来播报').toContain('仅展示')
  })
})

describe('P2-4 模块级弹层状态：复位而不是跨页面常驻', () => {
  it('resetSourceUiState 复位三个弹层开关 + 筛选 / 勾选 / 即时消息', () => {
    showSites.value = true
    sourceDlgOpen.value = true
    privacyOpen.value = true
    siteFilter.value = 'failed'
    siteKeyword.value = 'bili'
    siteSel.add('demo1')
    sourceProbeDepth.value = 'full'
    healthMsg.value = '上一次操作的提示'

    resetSourceUiState()

    expect(showSites.value, '站点明细弹层必须关').toBe(false)
    expect(sourceDlgOpen.value, '源配置历史弹层必须关').toBe(false)
    expect(privacyOpen.value, '隐私源弹层必须关').toBe(false)
    expect(siteFilter.value, '筛选复位，否则重进只看到「失效」一栏').toBe('all')
    expect(siteKeyword.value, '关键词复位').toBe('')
    expect(siteSel.size, '勾选清空：跨页面保留会误停用上一次选中的源').toBe(0)
    expect(sourceProbeDepth.value, '深度复位到默认抽检').toBe('sample')
    expect(healthMsg.value, '上一次的提示不该跟到下一次进入').toBe('')
  })

  it('AboutSection 挂载时复位「版本历史」弹层（initAboutState）', () => {
    aboutOpen.value = true
    aboutNotesOpen.value = true
    const w = mount(AboutSection, { global: { stubs: { AboutDialog: true } } })
    expect(aboutOpen.value, '版本历史弹层是模块级单例，挂载即复位').toBe(false)
    expect(aboutNotesOpen.value, '「本版更新」折叠区同样复位').toBe(false)
    w.unmount()
  })
})
