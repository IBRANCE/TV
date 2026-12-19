import { describe, it, expect, afterEach, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

// 重页面（SettingsView/HomeView）挂载要跑完一整条 onMounted 异步链，默认 5s 不够
vi.setConfig({ testTimeout: 20_000 })
import SettingsView from '../../src/views/SettingsView.vue'
import { mountView, cleanupMount, type StubRoute } from './mount-kit'
import type { SourceList } from '../../src/api'
import { DEFAULT_PLUGIN_SOURCE } from '../../src/api/pluginSource'
// 模块级单例状态：这些 ref 在 SettingsView 卸载后仍然存在（就是 P2-4 的成因）
import { privacyOpen, showSites, sourceDlgOpen, sourceProbeDepth } from '../../src/components/settings/sourceState'
import { webScan } from '../../src/components/settings/connState'

/**
 * 分区清单**从 SettingsView.vue 的 NAV_ITEMS 读**，不手抄（rv-tests P1-9）。
 *
 * 原来的冒烟只断言 5 个导航 label 出现在文本里：把 15 个分区的模板全清空，
 * 导航还在、文本还在，测试照样绿。现在两件事分开锁：
 *   1) 每个 NAV_ITEMS 的 id 必须有一个 `[data-testid="settings-<id>"]` 分区；
 *   2) 每个分区里至少要有一个**控件级** testid（见 CONTROL_TESTIDS）。
 */
// 同 tests/ios-round14-ux.test.ts 的读源码方式（vitest 下 import.meta.url 是 http，不能用 fileURLToPath）
const SETTINGS_SRC = readFileSync(join(__dirname, '..', '..', 'src', 'views', 'SettingsView.vue'), 'utf8')
function navItems(): Array<{ id: string; desktopOnly: boolean }> {
  const start = SETTINGS_SRC.indexOf('const NAV_ITEMS')
  const end = SETTINGS_SRC.indexOf('] as const', start)
  expect(start, 'SettingsView.vue 里找不到 NAV_ITEMS').toBeGreaterThan(-1)
  expect(end, 'NAV_ITEMS 的结束标记 "] as const" 变了').toBeGreaterThan(start)
  const block = SETTINGS_SRC.slice(start, end)
  return [...block.matchAll(/\{ id: '([a-z]+)'[^}]*\}/g)].map((m) => ({
    id: m[1],
    desktopOnly: /desktopOnly:\s*true/.test(m[0]),
  }))
}
const NAV = navItems()
const NAV_IDS = NAV.map((i) => i.id)
const DESKTOP_ONLY = NAV.filter((i) => i.desktopOnly).map((i) => i.id)

/**
 * 每个分区至少一个**控件级** testid（grep 自各 Section 组件）。
 *
 * 只锁分区壳子不够：分区壳子在 SettingsView.vue 里，清空 `<XxxSection>`
 * 的内容后壳子仍在。这些 testid 长在分区模板里，删掉任何一块都当场红。
 */
const CONTROL_TESTIDS: Record<string, string> = {
  conn: 'settings-conn-summary',
  plugin: 'settings-plugin-import-local',
  source: 'settings-source-cfg-url',
  netdisk: 'settings-netdisk-cookie-quark',
  live: 'settings-live-add',
  play: 'settings-play-fit',
  danmaku: 'settings-danmaku-block-input',
  appearance: 'settings-appearance-theme',
  desktop: 'settings-desktop-close-to-tray',
  storage: 'settings-storage-refresh',
  sync: 'settings-sync-url',
  ai: 'settings-ai-enable',
  net: 'settings-net-proxy-url',
  maint: 'settings-maint-export',
  about: 'settings-about-changelog',
}

/**
 * 设置页 onMounted 真的会打的端点（2026-12-17 用 mount-kit 的 fetchCalls 实录）。
 *
 * mount-kit 现在对未知端点回 404，不声明这些会走失败分支（policy 那条在
 * sourceState 模块作用域里发起，没人 catch，会变成 unhandled rejection）。
 */
const routes: StubRoute[] = [
  { match: /\/api\/policy(\?|$)/, method: 'GET', json: {} },
  { match: /\/api\/source-probe\/state(\?|$)/, method: 'GET', json: { ok: true, at: 0, durationMs: 0, total: 0, normal: 0, abnormal: 0, running: '', results: [] } },
  { match: /\/api\/config\/depot(\?|$)/, method: 'GET', json: { cached: false, repos: [] } },
  {
    match: /\/api\/config\/packs(\?|$)/,
    method: 'GET',
    json: {
      ok: true,
      base: { id: 'base', name: '基础包', url: '', order: 0, sites: 0 },
      packs: [],
    },
  },
  { match: /\/api\/config\/import(\?|$)/, method: 'GET', json: { ok: true } },
  { match: /\/api\/cache(\?|$)/, method: 'GET', json: {} },
  { match: /\/api\/config\/netdisk-cookie(\?|$)/, method: 'GET', json: { quark: false, uc: false } },
]

/**
 * 桌面身份下 PluginSection 会走 Tauri IPC（web 身份下整段 onMounted 直接 return）。
 * 给最小的真实形状：没有插件源 → 走空源引导，别让它读 undefined.length。
 */
function stubTauri(sources: SourceList = { current: '', items: [] }): string[] {
  const calls: string[] = []
  const invoke = async (cmd: string): Promise<unknown> => {
    calls.push(cmd)
    switch (cmd) {
      case 'boot_info':
        return {
          backend_base: 'http://127.0.0.1:9979',
          plugins: [],
          ok: true,
          platform: 'linux-x64',
          app_version: 'test',
      }
      case 'plugin_sources':
      case 'plugin_add_source':
        return sources
      case 'plugin_index':
        return { schema_version: 1, packages: {} }
      case 'plugin_installed':
        return {}
      default:
        return null
    }
  }
  ;(window as unknown as Record<string, unknown>).__TAURI_INTERNALS__ = { invoke }
  return calls
}

function clearTauri(): void {
  delete (window as unknown as Record<string, unknown>).__TAURI_INTERNALS__
  localStorage.clear()
}

afterEach(() => {
  cleanupMount()
  clearTauri()
})

describe('设置页挂载冒烟（SettingsView）', () => {
  it('15 个分区骨架 + 每区至少一个控件级 testid（Web 身份）', async () => {
    // __APP_VERSION__ 是 vite.config define 构建期注入的全局，vitest 没有；
    // setup() 运行时才读，stubGlobal 补上即可，不需要改业务代码
    vi.stubGlobal('__APP_VERSION__', '0.0.0-test')
    const { wrapper, fetchCalls, expectNoVueWarn, expectNoUnstubbedCalls } = await mountView(
      SettingsView,
      { path: '/settings', patchStore: { sites: [] }, fetchRoutes: routes },
    )

    expect(NAV_IDS.length, 'NAV_ITEMS 数量变了：同步本节断言的 15').toBe(15)
    // Web 身份下「本机插件」「桌面端行为」按 v-if 隐藏，其余 13 个必须都在
    for (const item of NAV) {
      const sel = `[data-testid="settings-${item.id}"]`
      const section = wrapper.find(sel)
      if (item.desktopOnly) {
        expect(section.exists(), `${item.id} 是 desktopOnly，Web 身份下不该渲染`).toBe(false)
        continue
      }
      expect(section.exists(), `缺少分区 ${item.id}（${sel}）`).toBe(true)
      const control = CONTROL_TESTIDS[item.id]
      expect(control, `分区 ${item.id} 没登记控件级 testid`).toBeTruthy()
      expect(
        section.find(`[data-testid="${control}"]`).exists(),
        `分区 ${item.id} 里找不到控件 ${control}（模板被清空？）`,
      ).toBe(true)
    }
    // 左栏导航与右侧分区同源：导航项数 = 渲染出的分区数 + 隐藏的桌面专属
    expect(fetchCalls.some((c) => c.url.includes('/api/_hb'))).toBe(true)
    expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('桌面身份：15 个分区全部渲染（含本机插件 / 桌面端行为）', async () => {
    vi.stubGlobal('__APP_VERSION__', '0.0.0-test')
    // 桌面身份下 request() 要一个确定的后端地址，否则一律抛「后端尚未就绪」（见 api/index.ts）
    localStorage.setItem('meow.api', 'http://127.0.0.1:9979')
    localStorage.setItem('meow.api.scope', 'desktop')
    stubTauri()

    const { wrapper, expectNoVueWarn, expectNoUnstubbedCalls } = await mountView(SettingsView, {
      path: '/settings',
      patchStore: { sites: [] },
      fetchRoutes: routes,
      shell: 'tauri',
    })

    expect(NAV_IDS.length).toBe(15)
    for (const item of NAV) {
      const sel = `[data-testid="settings-${item.id}"]`
      const section = wrapper.find(sel)
      expect(section.exists(), `缺少分区 ${item.id}（${sel}）`).toBe(true)
      const control = CONTROL_TESTIDS[item.id]
      expect(
        section.find(`[data-testid="${control}"]`).exists(),
        `分区 ${item.id} 里找不到控件 ${control}`,
      ).toBe(true)
    }
    expect(DESKTOP_ONLY.sort()).toEqual(['desktop', 'plugin'])
    expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('内置的官方源是有效地址：进页面即拉取索引，不再提示删除', async () => {
    vi.stubGlobal('__APP_VERSION__', '0.0.0-test')
    localStorage.setItem('meow.api', 'http://127.0.0.1:9979')
    localStorage.setItem('meow.api.scope', 'desktop')
    const calls = stubTauri({
      current: 'builtin',
      items: [{ id: 'builtin', name: '内置插件源', url: DEFAULT_PLUGIN_SOURCE }],
    })

    const { wrapper, expectNoVueWarn, expectNoUnstubbedCalls } = await mountView(SettingsView, {
      path: '/settings',
      patchStore: { sites: [] },
      fetchRoutes: routes,
      shell: 'tauri',
    })

    // 官方源已随 Release 发布，必须真的去拉索引；旧版「私有仓必然 404」提示已删除
    expect(calls, '官方内置源应当触发索引请求').toContain('plugin_index')
    expect(wrapper.text()).not.toContain('拉取只会得到 404')
    expect(wrapper.text()).not.toContain('删除这条源')
    expectNoVueWarn()
    expectNoUnstubbedCalls()
  })
})

describe('离开设置页：模块级弹层状态必须复位（P2-4）', () => {
  it('卸载时清掉站点明细 / 隐私源 / 源配置历史，重进不会自动重开', async () => {
    vi.stubGlobal('__APP_VERSION__', '0.0.0-test')
    // 「扫描局域网」弹框也是模块级单例（connState.webScan）：进设置页时
    // ConnSection 的 initConnState 复位它。先置真，挂载后必须已复位。
    webScan.open = true
    const { wrapper } = await mountView(SettingsView, {
      path: '/settings',
      patchStore: { sites: [] },
      fetchRoutes: routes,
    })
    expect(webScan.open, '重新进设置页时「扫描局域网」弹框不该自己重开').toBe(false)

    // 模拟用户打开过这三个弹层。不 await nextTick：本用例只验证"卸载清理"这条接线，
    // 弹层不必真的渲染出来（Teleport 到 body 的弹层渲染会顺带打一堆后端接口）。
    showSites.value = true
    privacyOpen.value = true
    sourceDlgOpen.value = true
    sourceProbeDepth.value = 'full'

    wrapper.unmount()

    expect(showSites.value, '站点明细弹层是模块级单例：卸载必须复位，否则重进自动重开').toBe(false)
    expect(privacyOpen.value, '隐私源弹层同上').toBe(false)
    expect(sourceDlgOpen.value, '源配置历史弹层同上').toBe(false)
    expect(sourceProbeDepth.value, '探测深度复位到默认抽检').toBe('sample')
  })
})
