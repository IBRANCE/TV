import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import PrivacyDialog from '../src/components/common/PrivacyDialog.vue'
import type { Site } from '../src/api/types'

/**
 * 隐私源（2026-12-14）双保险：
 *  1. 后端接线：默认隐藏必须发生在**出口层**（站点表 / 分派 / 搜索 / 直播 / 探活 /
 *     CatVod 导出），只在界面上藏等于没藏；
 *  2. 前端对话框：锁定 / 解锁 / 勾选三种状态的真实交互。
 */
const mocks = vi.hoisted(() => ({
  getPrivacyStatus: vi.fn(),
  unlockPrivacy: vi.fn(),
  lockPrivacy: vi.fn(),
  setupPrivacy: vi.fn(),
  changePrivacyPassword: vi.fn(),
  setSitePrivacy: vi.fn(),
}))

vi.mock('@/api/privacy', () => mocks)

const REPO = join(__dirname, '..', '..', '..', '..')
const readRepo = (rel: string) => readFileSync(join(REPO, rel), 'utf8')

describe('隐私源：后端出口必须真的藏住', () => {
  const server = readRepo('server/host/src/shared/ApiServer.java')
  // 2026-12-17 CatVod 出口已搬到 routes/ConfigRoutes.java（站点表/搜索仍读主类）。
  const cr = readRepo('server/host/src/shared/routes/ConfigRoutes.java')
  const health = readRepo('server/host/src/shared/routes/HealthRoutes.java')
  const probe = readRepo('server/host/src/shared/routes/SourceProbeRoutes.java')
  const privacy = readRepo('server/host/src/shared/core/Privacy.java')

  it('路由排在站点分派之前（否则 /api/privacy 会被当成 site=privacy）', () => {
    const route = server.indexOf('path.startsWith("/api/privacy/")')
    const sites = server.indexOf('"/api/sites".equals(path)')
    expect(route).toBeGreaterThan(0)
    expect(sites).toBeGreaterThan(0)
    expect(route).toBeLessThan(sites)
  })

  it('站点表 / 单站分派 / 搜索 / 直播 / 探活 / 导出都过滤锁定中的隐私源', () => {
    // 站点表：sitesJson 里跳过
    const sitesJson = server.slice(
      server.indexOf('private static String sitesJson'),
      server.indexOf('private static String probeKeyOf'),
    )
    expect(sitesJson).toContain('siteHidden(e.getKey())')
    expect(sitesJson).toContain('core.Privacy.isPrivate')
    // 单站分派：与“站点不存在”同口径，不暴露存在性
    expect(server).toContain('if (siteHidden(site) || siteHidden(baseKey))')
    // 搜索 / 直播 / 探活共用 removeHiddenSites
    expect(server.match(/removeHiddenSites\(targets\)/g)?.length || 0).toBeGreaterThanOrEqual(3)
    // CatVod 导出（别的壳会整份导走）
    // 2026-12-17 CatVod 出口搬到 routes/ConfigRoutes.java；切片边界用 public 的
    // 路由处理入口（同契约/不同文本：仅可见性因跨包调用放宽）。
    const catvod = cr.slice(
      cr.indexOf('private static JSONArray sitesForCatVod'),
      cr.indexOf('public static void handleSpiderJar'),
    )
    expect(catvod).toContain('siteHidden(')
    // /api/health 的 disabled 名单与健康明细
    expect(server).toContain('if (siteHidden(e.getKey())) continue;')
    expect(health).toContain('core.Privacy.hidden(e.getKey())')
  })

  it('源探测结果出口也脱敏：锁定隐私源只留状态，不回 site/name/样本', () => {
    expect(probe).toContain('private static JSONObject publicResult(JSONObject r)')
    expect(probe).toContain('out.put("site", "")')
    expect(probe).toContain('out.put("name", "")')
    expect(probe).toContain('out.put("masked", true)')
    // state / task / 同步响应三处都走同一个出口，不允许某条路径漏回去。
    expect(probe).toContain('arr.put(publicResult(r))')
    expect(probe).toContain('publicResults(results)')
    expect(probe).not.toContain('out.put("sample", r.opt(')
  })

  it('密码只存 PBKDF2 摘要、常量时间比较、12 小时自动回锁', () => {
    expect(privacy).toContain('PBKDF2WithHmacSHA256')
    expect(privacy).toContain('SecureRandom')
    expect(privacy).toContain('MessageDigest.isEqual')
    expect(privacy).toContain('UNLOCK_TTL_MS = 12 * 60 * 60 * 1000L')
    expect(privacy).toContain('MAX_FAILS = 5')
    // 没设密码时不能算“锁着”（否则健康检查和站点表会平白少东西）
    expect(privacy).toContain('return configured() && System.currentTimeMillis() >= unlockedUntil;')
  })
})

function site(key: string, name: string, privacy?: boolean): Site {
  return { key, name, api: 'csp_' + key, privacy }
}

function mountDialog(open = true, sites: Site[] = []) {
  return mount(PrivacyDialog, {
    props: { open, sites },
    global: { stubs: { teleport: true } },
  })
}

describe('隐私源对话框', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    mocks.getPrivacyStatus.mockResolvedValue({ configured: true, locked: true, count: 2 })
    mocks.unlockPrivacy.mockResolvedValue({
      ok: true,
      status: { configured: true, locked: false, count: 2, sites: ['A', 'B'], ttlMs: 25_200_000, remainingMs: 900000 },
    })
    mocks.lockPrivacy.mockResolvedValue({
      ok: true,
      status: { configured: true, locked: true, count: 2 },
    })
    mocks.setSitePrivacy.mockResolvedValue({
      ok: true,
      status: { configured: true, locked: false, count: 1, sites: ['B'], remainingMs: 900000 },
    })
    mocks.setupPrivacy.mockResolvedValue({
      ok: true,
      status: { configured: true, locked: false, count: 0, remainingMs: 900000 },
    })
  })

  it('锁定态：输密码 → 调用 unlock → 变成已解锁并通知父级刷新', async () => {
    const w = mountDialog()
    await flushPromises()
    expect(mocks.getPrivacyStatus).toHaveBeenCalledTimes(1)
    expect(w.text()).toContain('2 个源已隐藏')
    const input = w.find('input[type="password"]')
    await input.setValue('test1234')
    await w.find('button.bg-accent').trigger('click')
    await flushPromises()
    expect(mocks.unlockPrivacy).toHaveBeenCalledWith('test1234')
    expect(w.emitted('changed')).toBeTruthy()
    expect(w.text()).toContain('已解锁')
    // 解锁有效期文案取后端 ttlMs（此夹具给 7h，与任何硬编码值都不同）
    expect(w.text()).toContain('解锁 7 小时后自动回到锁定')
  })

  it('解锁态：列出隐私源，取消隐私走 setSitePrivacy(false)', async () => {
    mocks.getPrivacyStatus.mockResolvedValue({
      configured: true,
      locked: false,
      count: 2,
      remainingMs: 600000,
      sites: ['A', 'B'],
    })
    const w = mountDialog(true, [site('A', '甲源', true), site('B', '乙源', true), site('C', '公开源')])
    await flushPromises()
    const txt = w.text()
    expect(txt).toContain('2 个隐私源当前可见')
    expect(txt).toContain('甲源')
    expect(txt).not.toContain('公开源')
    const remove = w.findAll('button').find((b) => b.text() === '取消隐私')
    expect(remove).toBeTruthy()
    await remove!.trigger('click')
    await flushPromises()
    expect(mocks.setSitePrivacy).toHaveBeenCalledWith('A', false)
  })

  it('未启用：两次密码不一致时不发请求，直接提示', async () => {
    mocks.getPrivacyStatus.mockResolvedValue({ configured: false, locked: false, count: 0 })
    const w = mountDialog()
    await flushPromises()
    const inputs = w.findAll('input[type="password"]')
    await inputs[0].setValue('test1234')
    await inputs[1].setValue('test9999')
    const setup = w.findAll('button').find((b) => b.text().includes('设置密码并启用'))
    await setup!.trigger('click')
    await flushPromises()
    expect(mocks.setupPrivacy).not.toHaveBeenCalled()
    expect(w.text()).toContain('两次输入的密码不一致')
  })
})
