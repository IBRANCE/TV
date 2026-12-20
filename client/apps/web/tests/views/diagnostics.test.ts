import { describe, it, expect, afterEach, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { nextTick } from 'vue'

vi.setConfig({ testTimeout: 20_000 })
import DiagnosticsView from '../../src/views/DiagnosticsView.vue'
import { mountView, cleanupMount } from './mount-kit'

afterEach(() => cleanupMount())

const PROBE_STATE = {
  ok: true,
  at: Date.now(),
  durationMs: 1200,
  total: 1,
  normal: 1,
  abnormal: 0,
  running: '',
  results: [
    {
      site: 'demo1',
      name: '演示源',
      ok: true,
      depth: 'full',
      scope: 'full',
      verified: true,
      at: Date.now() - 1000,
      ms: 900,
      checks: [
        { id: 'alive', ok: true, detail: 'home 正常' },
        { id: 'tab', ok: true, detail: '分类 3 个' },
        { id: 'list', ok: true, detail: '列表 12 条' },
        { id: 'episode', ok: true, detail: '《演示片》12 集' },
        { id: 'play', ok: true, detail: '12/12 集可播' },
      ],
      problems: [],
    },
  ],
}

function routes(state: unknown = PROBE_STATE, extra: Array<{ match: RegExp; json: unknown }> = []) {
  return [
    { match: /\/api\/trace/, json: { ok: true, items: [], stats: {} } },
    { match: /\/api\/metrics/, json: { stages: {} } },
    ...extra,
    { match: /\/api\/source-probe\/state/, json: state },
  ]
}

function stateCalls(calls: Array<{ method: string; url: string }>) {
  return calls.filter((c) => c.method === 'GET' && c.url.includes('/api/source-probe/state'))
}

/**
 * 诊断页书签直链：`#/diagnostics?tab=probe` 原来只切页签不拉数据，显示「未探测」。
 * 站点明细的「完整源探测」正是这个直链（2026-12-18 验收附带观察）。
 */
describe('诊断页：?tab=probe 直链自动拉 state', () => {
  it('挂载时就请求 /api/source-probe/state 并渲染盘点', async () => {
    const { wrapper, fetchCalls, expectNoUnstubbedCalls } = await mountView(DiagnosticsView, {
      path: '/diagnostics?tab=probe',
      fetchRoutes: routes(),
    })
    expect(stateCalls(fetchCalls).length).toBeGreaterThan(0)
    // 不是「未探测」；结果行与统计都要出来。
    expect(wrapper.text()).not.toContain('未探测')
    expect(wrapper.text()).toContain('1/1 可用')
    expect(wrapper.text()).toContain('演示源')
    expectNoUnstubbedCalls()
  })

  it('脱敏/抽检/截断结果分别标明隐藏与未完整验证，不显示成完整正常', async () => {
    const now = Date.now()
    const state = {
      ok: true, at: now, durationMs: 1200, total: 3, normal: 3, abnormal: 0, running: '',
      results: [
        {
          site: '', name: '', privacy: true, masked: true, maskedKey: 'm-hist01',
          ok: true, depth: 'full', scope: 'full', verified: true, at: now, ms: 800,
          checks: [], problems: [],
        },
        {
          site: 'demo2', name: '抽检源', ok: true, depth: 'sample', scope: 'sample',
          verified: false, note: '抽检模式：只验证随机 1 集，不等同全量',
          at: now, ms: 700, checks: [], problems: [],
        },
        {
          site: 'demo3', name: '截断源', ok: true, depth: 'full', scope: 'partial',
          verified: false,
          play: { total: 80, checked: 50, okCount: 50, failCount: 0, limited: true, ms: 600 },
          note: '截断抽验：最多验 50 集，共 80 集',
          at: now, ms: 600, checks: [], problems: [],
        },
      ],
    }
    const { wrapper, expectNoUnstubbedCalls } = await mountView(DiagnosticsView, {
      path: '/diagnostics?tab=probe',
      fetchRoutes: routes(state),
    })
    const text = wrapper.text()
    expect(text).toContain('3/3 可用')
    expect(text).toContain('隐藏 1 个')
    expect(text).toContain('未完整验证 2 个')
    expect(text).toContain('隐私源结果已隐藏')
    expect(text).not.toContain('隐私源（已隐藏）')
    expect(text).toContain('抽检模式：只验证随机 1 集，不等同全量')
    expect(text).toContain('截断抽验：最多验 50 集，共 80 集')
    expect(text).not.toContain('正常')
    expectNoUnstubbedCalls()
  })

  it('刷新后按 state.runningTask 接回进行中的探测进度', async () => {
    const now = Date.now()
    const state = {
      ok: true, at: now, durationMs: 0, total: 3, normal: 0, abnormal: 0, running: '',
      runningTask: { id: 'rt1', depth: 'full', total: 3, finished: 1, startedAt: now, elapsedMs: 200 },
      results: [],
    }
    const task = {
      ok: true, taskId: 'rt1', done: false, depth: 'full', total: 3, finished: 1,
      normal: 0, abnormal: 0, startedAt: now, endedAt: 0, results: [],
    }
    const { wrapper, fetchCalls, expectNoUnstubbedCalls } = await mountView(DiagnosticsView, {
      path: '/diagnostics?tab=probe',
      fetchRoutes: routes(state, [{ match: /\/api\/source-probe\/task\/rt1/, json: task }]),
    })
    await flushPromises()
    expect(fetchCalls.some((c) => c.method === 'GET' && c.url.includes('/api/source-probe/task/rt1'))).toBe(true)
    expect(wrapper.text()).toContain('探测中（完整）1/3')
    expectNoUnstubbedCalls()
  })

  it('同页切到 ?tab=probe（书签/外部 push）也补拉 state', async () => {
    const { router, fetchCalls } = await mountView(DiagnosticsView, {
      path: '/diagnostics',
      fetchRoutes: routes(),
    })
    expect(stateCalls(fetchCalls).length).toBe(0)
    await router.push('/diagnostics?tab=probe')
    await nextTick()
    await flushPromises()
    expect(stateCalls(fetchCalls).length).toBeGreaterThan(0)
  })
})
