import { describe, it, expect, afterEach, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import NetdiskSection from '../src/components/settings/NetdiskSection.vue'
import { installFetchStub, type StubRoute } from './views/mount-kit'

/**
 * 网盘账号分区（2026-12-18 加 115）。
 *
 * 只锁用户真正会踩的两条：115 的控件确实渲染出来，保存时 provider/cookie 没串到
 * 夸克/UC 上。Tauri 侧的 URL 与登录态判据在 Rust 单测里锁（lib.rs 的
 * netdisk_login_tests），这里不重复造 Cookie 假数据。
 */
const STATUS_ROUTE: StubRoute = {
  match: /\/api\/config\/netdisk-cookie(\?|$)/,
  method: 'GET',
  json: { quark: true, uc: false, '115': false },
}

function postRoute(provider: string): StubRoute {
  return {
    match: /\/api\/config\/netdisk-cookie(\?|$)/,
    method: 'POST',
    json: { ok: true, provider, configured: true },
  }
}

function cleanup(): void {
  delete (window as unknown as Record<string, unknown>).__TAURI_INTERNALS__
  delete document.documentElement.dataset.shell
  vi.unstubAllGlobals()
  localStorage.clear()
}

afterEach(cleanup)

describe('网盘账号分区', () => {
  it('三家网盘都有输入/保存入口，状态来自 GET 端点', async () => {
    installFetchStub([STATUS_ROUTE])
    const wrapper = mount(NetdiskSection)
    await flushPromises()

    for (const id of ['quark', 'uc', '115']) {
      expect(wrapper.find(`[data-testid="settings-netdisk-cookie-${id}"]`).exists()).toBe(true)
      expect(wrapper.find(`[data-testid="settings-netdisk-save-${id}"]`).exists()).toBe(true)
    }
    const quarkRow = wrapper.find('[data-testid="settings-netdisk-save-quark"]').element.closest('div')
    const ucRow = wrapper.find('[data-testid="settings-netdisk-save-uc"]').element.closest('div')
    const row115 = wrapper.find('[data-testid="settings-netdisk-save-115"]').element.closest('div')
    expect(quarkRow?.textContent).toContain('已配置')
    expect(ucRow?.textContent).toContain('未配置')
    expect(row115?.textContent).toContain('未配置')
    // Web 身份没有扫码按钮：登录窗只有桌面壳能开。
    expect(wrapper.find('[data-testid="settings-netdisk-scan-115"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('保存 115 Cookie 按 provider=115 提交，不串到夸克/UC', async () => {
    const calls = installFetchStub([STATUS_ROUTE, postRoute('115')])
    const wrapper = mount(NetdiskSection)
    await flushPromises()

    const cookie = 'UID=1; CID=2; SEID=3; KID=4'
    await wrapper.find('[data-testid="settings-netdisk-cookie-115"]').setValue(cookie)
    await wrapper.find('[data-testid="settings-netdisk-save-115"]').trigger('click')
    await flushPromises()

    const post = calls.find((c) => c.method === 'POST')
    expect(post?.body).toEqual({ provider: '115', cookie })
    expect(wrapper.text()).toContain('115 Cookie 已保存')
    const row115 = wrapper.find('[data-testid="settings-netdisk-save-115"]').element.closest('div')
    expect(row115?.textContent).toContain('已配置')
    wrapper.unmount()
  })

  it('桌面身份多出扫码按钮，点击时把 provider=115 交给 Tauri', async () => {
    installFetchStub([STATUS_ROUTE])
    const invoke = vi.fn(async (cmd: string) => {
      if (cmd === 'netdisk_login_open') return null
      throw new Error('登录窗口已关闭')
    })
    ;(window as unknown as Record<string, unknown>).__TAURI_INTERNALS__ = { invoke }
    document.documentElement.dataset.shell = 'tauri'
    const wrapper = mount(NetdiskSection)
    await flushPromises()

    const scan = wrapper.find('[data-testid="settings-netdisk-scan-115"]')
    expect(scan.exists()).toBe(true)
    await scan.trigger('click')
    await flushPromises()
    expect(invoke).toHaveBeenCalledWith('netdisk_login_open', { provider: '115' })
    wrapper.unmount()
  })
})
