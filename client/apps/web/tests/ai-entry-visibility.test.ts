import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { aiEntryEnabled } from '../src/composables/useAiEntry'
import { DEFAULTS } from '../src/stores/prefs'

const SRC = join(__dirname, '..', 'src')
const read = (rel: string) => readFileSync(join(SRC, rel), 'utf8')

describe('AI 入口：按模型配置显隐（含悬浮球）', () => {
  it('默认偏好不显示', () => {
    expect(aiEntryEnabled(DEFAULTS)).toBe(false)
  })

  it('只打开开关、没填密钥也不显示（与 llmReady 同口径）', () => {
    expect(aiEntryEnabled({ ...DEFAULTS, llmEnabled: true })).toBe(false)
  })

  it('开关 + 密钥才显示', () => {
    expect(aiEntryEnabled({ ...DEFAULTS, llmEnabled: true, llmApiKey: 'sk-test' })).toBe(true)
  })

  it('顶栏与窄屏底栏都绑定显隐，但 /ai 路由保留', () => {
    for (const f of ['components/layout/AppHeader.vue', 'components/layout/NarrowTabBar.vue']) {
      const s = read(f)
      expect(s, f).toContain('v-if="aiEntryVisible"')
      expect(s, f).toContain('to="/ai"')
      expect(s, f).toContain('useAiEntry')
    }
    expect(read('router/index.ts')).toContain("path: '/ai'")
  })

  it('悬浮球、Ctrl+K 与菜单键入口同判据，未配模型时一起收起', () => {
    const panel = read('components/ai/AiPanel.vue')
    expect(panel).toContain('useAiEntry')
    expect(panel).toContain('aiEntryVisible.value && !props.hidden')
    // Ctrl+K 不能变成按了没反应的死快捷键
    expect(panel).toContain('if (!aiEntryVisible.value) return')
    // 菜单键的 __meowAiOpen 仍走 visible，自动继承同一判据
    expect(panel).toContain('if (!visible.value) return false')
  })

  it('悬浮球随 meow:prefs 实时显隐（真挂载）', async () => {
    const [{ default: AiPanel }, { mount }, vue, vueRouter, pinia, prefs] = await Promise.all([
      import('../src/components/ai/AiPanel.vue'),
      import('@vue/test-utils'),
      import('vue'),
      import('vue-router'),
      import('pinia'),
      import('../src/stores/prefs'),
    ])
    prefs.savePrefs({ llmEnabled: false, llmApiKey: '' })
    pinia.setActivePinia(pinia.createPinia())
    const router = vueRouter.createRouter({
      history: vueRouter.createMemoryHistory(),
      routes: [{ path: '/', component: { template: '<div/>' } }],
    })
    await router.push('/')
    const wrapper = mount(AiPanel, { global: { plugins: [router] } })
    expect(wrapper.find('.ai-fab').exists()).toBe(false)

    prefs.savePrefs({ llmEnabled: true, llmApiKey: 'sk-test' })
    await vue.nextTick()
    expect(wrapper.find('.ai-fab').exists()).toBe(true)

    prefs.savePrefs({ llmEnabled: false, llmApiKey: '' })
    await vue.nextTick()
    expect(wrapper.find('.ai-fab').exists()).toBe(false)
    wrapper.unmount()
  })

  it('判据不 import ai/llm，避免把 AI 编排拉进首屏 chunk', () => {
    expect(read('composables/useAiEntry.ts')).not.toContain('@/ai/llm')
  })
})
