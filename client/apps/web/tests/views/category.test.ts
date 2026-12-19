import { describe, it, expect, afterEach, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'

// 重页面（SettingsView/HomeView）挂载要跑完一整条 onMounted 异步链，默认 5s 不够
vi.setConfig({ testTimeout: 20_000 })
import CategoryView from '../../src/views/CategoryView.vue'
import { mountView, cleanupMount, demoVod, DEMO_CLASSES, type StubRoute } from './mount-kit'

const routes: StubRoute[] = [
  {
    match: /\/api\/demo1\/home/,
    method: 'POST',
    json: {
      class: DEMO_CLASSES,
      list: [],
      filters: {
        '1': [{ key: 'area', name: '地区', value: [{ n: '全部', v: '' }, { n: '大陆', v: '大陆' }] }],
      },
    },
  },
  {
    match: /\/api\/demo1\/category/,
    method: 'POST',
    json: { list: Array.from({ length: 3 }, (_, i) => demoVod(i)), page: 1, pagecount: 1, total: 3 },
  },
]

afterEach(() => cleanupMount())

describe('分类页挂载冒烟（CategoryView）', () => {
  it('挂载不抛错：站点名、分类胶囊、片单渲染出来，无 Vue warn', async () => {
    const { wrapper, expectNoVueWarn, expectNoUnstubbedCalls } = await mountView(CategoryView, { path: '/category/demo1', fetchRoutes: routes })
    const text = wrapper.text()
    expect(text).toContain('demo1')
    expect(text).toContain('电影')
    expect(text).toContain('演示片 2')
    expect(text).toContain('已经到底了（共 3 部）')
    expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('选择筛选项后重新请求 category，且 filters 真正进入请求体', async () => {
    const { wrapper, fetchCalls } = await mountView(CategoryView, { path: '/category/demo1', fetchRoutes: routes })
    const opt = wrapper.findAll('button').find((b) => b.text() === '大陆')
    expect(opt, '找不到筛选胶囊「大陆」').toBeTruthy()
    await opt!.trigger('click')
    await flushPromises()
    const calls = fetchCalls.filter((c) => c.url.includes('/api/demo1/category'))
    expect(
      calls.some((c) => c.method === 'POST' && JSON.stringify(c.body).includes('"filters":{"area":"大陆"}')),
      '选筛选后没有把 filters.area 带进 category 请求体',
    ).toBe(true)
  })
})
