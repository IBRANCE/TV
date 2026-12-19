import { describe, it, expect, afterEach, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'

// 重页面（SettingsView/HomeView）挂载要跑完一整条 onMounted 异步链，默认 5s 不够
vi.setConfig({ testTimeout: 20_000 })
import MeView from '../../src/views/MeView.vue'
import { mountView, cleanupMount } from './mount-kit'

afterEach(() => cleanupMount())

describe('「我的」挂载冒烟（MeView + 内嵌 HistoryView/FavoritesView）', () => {
  it('默认历史页签：页签栏与历史空态渲染出来，无 Vue warn', async () => {
    const { wrapper, expectNoVueWarn, expectNoUnstubbedCalls } = await mountView(MeView, { path: '/me' })
    const text = wrapper.text()
    expect(text).toContain('观看历史')
    expect(text).toContain('我的收藏')
    expect(text).toContain('片库')
    expect(text).toContain('还没有观看记录')
    expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('?tab=favorites：收藏空态渲染出来', async () => {
    const { wrapper } = await mountView(MeView, { path: '/me?tab=favorites' })
    expect(wrapper.text()).toContain('还没有收藏')
  })

  it('点击「我的收藏」页签会真实切换分区，并把 tab 写回 URL', async () => {
    const { wrapper, router } = await mountView(MeView, { path: '/me' })
    const tab = wrapper.findAll('button[role="tab"]').find((b) => b.text() === '我的收藏')
    expect(tab, '找不到「我的收藏」页签').toBeTruthy()
    await tab!.trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.query.tab).toBe('favorites')
    expect(wrapper.text()).toContain('还没有收藏')
  })
})
