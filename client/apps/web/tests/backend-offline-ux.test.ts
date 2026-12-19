import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 离线错误面的互斥与分环境文案（2026-11-30 截图）。
 *
 * 现场：首页同时出现「后端连接中断」横幅 + 「后端未连接 / Failed to fetch」
 * 大卡 + 续播 hero 三块；current 非空时还会叠出 HomeView 自己的 EmptyState。
 */
const ROOT = join(__dirname, '..')
const read = (rel: string) => readFileSync(join(ROOT, rel), 'utf8')

describe('首页错误面互斥', () => {
  const app = read('src/App.vue')
  const home = read('src/views/HomeView.vue')
  const card = read('src/components/common/BackendOfflineCard.vue')

  it('横幅与大卡互斥（首页有卡时不再叠横幅）', () => {
    expect(app).toContain('const showNetBanner = computed')
    expect(app).toContain('!showOfflineCard.value')
    expect(app).toMatch(/v-if="showNetBanner"/)
    // 旧写法：横幅只认 netBroken，会和大卡同时出现
    expect(app).not.toMatch(/v-if="netBroken"/)
  })

  it('大卡只在 phase=offline 且首页出现', () => {
    expect(app).toContain("return store.phase === 'offline'")
    expect(app).toContain("if (route.name !== 'home' && route.name) return false")
  })

  it('HomeView 离线时不渲染内容，也不再自渲染错误', () => {
    expect(home).toContain('<template v-if="!online">')
    expect(home).toContain('v-if="noSites"')
    // 离线时 hero 不出现（2A）
    expect(home).toContain('v-if="online && heroEnabled && resume"')
    // 离线时不发 /home，避免把横幅顶出来
    expect(home).toContain('if (!site.value || !online.value) return')
  })

  it('后端恢复后首页自动重拉', () => {
    expect(home).toContain("window.addEventListener('meow:backend-online', onBackendOnline)")
    expect(home).toContain('meow:backend-online')
    expect(home).toContain('if (online.value && !list.value.length) void loadHome()')
  })


  })
