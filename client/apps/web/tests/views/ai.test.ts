import { describe, it, expect, afterEach, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'

// 重页面（SettingsView/HomeView）挂载要跑完一整条 onMounted 异步链，默认 5s 不够
vi.setConfig({ testTimeout: 20_000 })
import AiView from '../../src/views/AiView.vue'
import { mountView, cleanupMount } from './mount-kit'

afterEach(() => cleanupMount())

describe('AI 助手页挂载冒烟（AiView + AiPanel inline）', () => {
  it('挂载不抛错：标题与输入框渲染出来，无 Vue warn', async () => {
    const { wrapper, expectNoVueWarn, expectNoUnstubbedCalls } = await mountView(AiView, { path: '/ai' })
    const text = wrapper.text()
    expect(text).toContain('AI 助手')
    expect(wrapper.find('input[placeholder="说一句话，或打 / 用命令"]').exists()).toBe(true)
    expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('点击「/」按钮会打开命令候选（关键控件有真实行为）', async () => {
    const { wrapper, expectNoUnstubbedCalls } = await mountView(AiView, { path: '/ai' })
    await wrapper.get('button[aria-label="打开命令列表"]').trigger('click')
    await flushPromises()
    const list = wrapper.get('[role="listbox"][aria-label="可用命令"]')
    expect(list.text()).toContain('/指南')
    expect(list.text()).toContain('/帮助')
    expectNoUnstubbedCalls()
  })
})
