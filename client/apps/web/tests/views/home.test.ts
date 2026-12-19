import { describe, it, expect, afterEach, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'

// 重页面（SettingsView/HomeView）挂载要跑完一整条 onMounted 异步链，默认 5s 不够
vi.setConfig({ testTimeout: 20_000 })
import HomeView from '../../src/views/HomeView.vue'
import {
  mountView,
  cleanupMount,
  demoVod,
  DEMO_CLASSES,
  type StubRoute,
} from './mount-kit'

/**
 * 桩里写死 method，是这批冒烟的核心判据之一（rv-tests P1-8）：
 * 只按 URL 匹配时，把 `fetchHome` 的 POST 改成 GET 也照样命中同一条桩，
 * 页面拿到数据、测试全绿，而真机后端会因为路由方法不符直接 405。
 */
const routes: StubRoute[] = [
  {
    match: /\/api\/demo1\/home/,
    method: 'POST',
    json: { class: DEMO_CLASSES, list: Array.from({ length: 12 }, (_, i) => demoVod(i)), filters: {} },
  },
  {
    match: /\/api\/demo1\/category/,
    method: 'POST',
    json: { list: [demoVod(100)], page: 1, pagecount: 1, total: 1 },
  },
  { match: /\/api\/demo1\/detail/, method: 'GET', json: { list: [demoVod(0)] } },
]

afterEach(() => cleanupMount())

describe('首页挂载冒烟（HomeView）', () => {
  it('挂载不抛错：分类胶囊 + 海报墙渲染出来，无 Vue warn', async () => {
    const { wrapper, expectNoVueWarn, expectNoUnstubbedCalls } = await mountView(HomeView, {
      path: '/',
      fetchRoutes: routes,
    })
    expect(wrapper.exists()).toBe(true)
    const text = wrapper.text()
    for (const c of DEMO_CLASSES) expect(text).toContain(c.type_name)
    // 首页片墙走的是默认分类（fetchCategory → demoVod(100)），home 响应喂分类胶囊
    expect(text).toContain('演示片 100')
    expect(text).toContain('已经到底了')
    expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  /**
   * ★ 契约级断言：`去/api/{site}/home` 必须是 POST（api/index.ts 的 fetchHome）。
   *
   * 之前只能断言「某条 URL 被打过」，方法错了看不出来；fetchCalls 现在逐条
   * 记 method/body，这里直接把方法钉死。
   */
  it('fetchHome 必须是 POST（且 body 为 JSON 对象）', async () => {
    const { fetchCalls } = await mountView(HomeView, { path: '/', fetchRoutes: routes })
    const home = fetchCalls.filter((c) => c.url.includes('/api/demo1/home'))
    expect(home.length).toBeGreaterThan(0)
    for (const call of home) {
      expect(call.method, `fetchHome 用了 ${call.method}：${call.url}`).toBe('POST')
    }
    // body 由 request() JSON.stringify 后发出，桩里已解析回对象
    expect(home[0].body).toEqual({})
  })

  it('点击分类胶囊会带 tid 重新拉取 category（真实控件触发，不是只看渲染）', async () => {
    const { wrapper, fetchCalls } = await mountView(HomeView, { path: '/', fetchRoutes: routes })
    const tv = wrapper.findAll('button').find((b) => b.text() === '电视剧')
    expect(tv, '找不到分类胶囊「电视剧」').toBeTruthy()
    await tv!.trigger('click')
    await flushPromises()
    const calls = fetchCalls.filter((c) => c.url.includes('/api/demo1/category'))
    expect(
      calls.some((c) => c.method === 'POST' && JSON.stringify(c.body).includes('"id":"2"')),
      '切分类没有带 tid=2 重新请求 category',
    ).toBe(true)
  })
})
