import { describe, it, expect, afterEach, vi } from 'vitest'

// 重页面（SettingsView/HomeView）挂载要跑完一整条 onMounted 异步链，默认 5s 不够
vi.setConfig({ testTimeout: 20_000 })
import OfflineView from '../../src/views/OfflineView.vue'
import { mountView, cleanupMount } from './mount-kit'

afterEach(() => cleanupMount())

describe('旧离线页挂载冒烟（OfflineView 重定向）', () => {
  it('挂载不抛错：提示文案出现，onMounted 重定向到片库缓存页签', async () => {
    const { wrapper, router, expectNoVueWarn, expectNoUnstubbedCalls } = await mountView(OfflineView, { path: '/offline' })
    expect(wrapper.text()).toContain('正在打开「我的缓存」')
    expect(router.currentRoute.value.name).toBe('library')
    expect(router.currentRoute.value.query.tab).toBe('cache')
    expectNoVueWarn()
    expectNoUnstubbedCalls()
  })
})