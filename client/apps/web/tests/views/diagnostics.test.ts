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

function routes() {
  return [
    { match: /\/api\/trace/, json: { ok: true, items: [], stats: {} } },
    { match: /\/api\/metrics/, json: { stages: {} } },
    { match: /\/api\/source-probe\/state/, json: PROBE_STATE },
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
    expect(wrapper.text()).toContain('1/1 正常')
    expect(wrapper.text()).toContain('演示源')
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
