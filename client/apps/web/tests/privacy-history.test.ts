import { describe, it, expect, beforeEach } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import {
  cachedPrivacySites,
  privacyHidesSite,
  rememberPrivacySites,
  setHiddenPrivacySites,
  type PrivacyStatus,
} from '../src/api/privacy'
import { listHistory, listVisibleHistory, type HistoryItem } from '../src/stores/history'
import { __resetPrefsCache } from '../src/stores/prefs'

const status = (over: Partial<PrivacyStatus> = {}): PrivacyStatus => ({
  configured: true,
  locked: true,
  count: 2,
  ...over,
})

const mk = (site: string, id: string, at: number): HistoryItem => ({
  site,
  siteName: site,
  vod_id: id,
  vod_name: `${site}-${id}`,
  vod_pic: '',
  at,
})

describe('隐私源：锁定时观看历史也不显示（2026-12-16）', () => {
  beforeEach(() => {
    localStorage.clear()
    localStorage.setItem('meow.prefs', JSON.stringify({ historyLimit: 30 }))
    __resetPrefsCache()
    setHiddenPrivacySites(null)
  })

  it('解锁时记下隐私源名单；锁定时用它判断（含多实例跟随基名）', () => {
    rememberPrivacySites({ configured: true, locked: false, count: 2, sites: ['Secret', 'Bili'] })
    expect(cachedPrivacySites()).toEqual(['Secret', 'Bili'])
    expect(privacyHidesSite('Secret', status())).toBe(true)
    expect(privacyHidesSite('Bili#2', status())).toBe(true)
    expect(privacyHidesSite('Public', status())).toBe(false)
    // 解锁后恢复展示
    expect(privacyHidesSite('Secret', status({ locked: false }))).toBe(false)
    // 未配置不过滤
    expect(privacyHidesSite('Secret', { configured: false, locked: false, count: 0 })).toBe(false)
  })

  it('listVisibleHistory 锁定时去掉隐私源条目，解锁后全部回来；listHistory 仍是完整真源', () => {
    localStorage.setItem(
      'meow.history.list',
      JSON.stringify([mk('Secret', '1', 3000), mk('Public', '2', 2000), mk('Bili#2', '3', 1000)]),
    )
    rememberPrivacySites({ configured: true, locked: false, count: 2, sites: ['Secret', 'Bili'] })
    expect(listVisibleHistory(status()).map((x) => x.vod_id)).toEqual(['2'])
    expect(listVisibleHistory(status({ locked: false })).map((x) => x.vod_id)).toEqual(['1', '2', '3'])
    // 展示过滤不能改存储：否则一次锁定后的 persist 会把隐私源历史真删掉
    expect(listHistory()).toHaveLength(3)
  })

  it('锁定时没缓存过名单就不误伤（不能把所有历史都藏掉）', () => {
    localStorage.setItem('meow.history.list', JSON.stringify([mk('Public', '1', 1000)]))
    expect(listVisibleHistory(status()).map((x) => x.vod_id)).toEqual(['1'])
  })

  it('首次启动没有解锁名单时，用后端筛出的隐藏 key 也能挡住隐私源历史', () => {
    localStorage.setItem(
      'meow.history.list',
      JSON.stringify([mk('Secret', '1', 3000), mk('Public', '2', 2000)]),
    )
    expect(listVisibleHistory(status()).map((x) => x.vod_id)).toEqual(['1', '2'])
    // 模拟 POST /api/privacy/visible 的结果：Secret 是调用方给的 key 里被筛掉的
    setHiddenPrivacySites(['Secret'])
    expect(listVisibleHistory(status()).map((x) => x.vod_id)).toEqual(['2'])
    // 解锁后即使隐藏名单还在，也恢复展示
    expect(listVisibleHistory(status({ locked: false })).map((x) => x.vod_id)).toEqual(['1', '2'])
  })
})

describe('隐私源：后端 state 读取同样过滤', () => {
  const repo = join(__dirname, '..', '..', '..', '..')
  const stateRoutes = readFileSync(join(repo, 'server/host/src/shared/routes/StateRoutes.java'), 'utf8')

  it('GET /api/state/progress 全量与单条读取都跳过锁定隐私源', () => {
    expect(stateRoutes).toContain('core.Privacy.hidden(stateStr(it, "site"))')
    expect(stateRoutes).toContain('core.Privacy.hidden(stateStr(hit, "site"))')
  })

  it('提供 visible 端点，按调用方送来的 site key 回可见集合', () => {
    const api = readFileSync(join(repo, 'server/host/src/shared/ApiServer.java'), 'utf8')
    expect(api).toContain('"/api/privacy/visible".equals(path)')
    expect(api).toContain('if (k.isEmpty() || siteHidden(k)) continue;')
    expect(readFileSync(join(repo, 'client/apps/web/src/api/privacy.ts'), 'utf8')).toContain(
      "'/api/privacy/visible'",
    )
  })
})

describe('隐私源：历史展示层接线', () => {
  const repo = join(__dirname, '..', '..', '..', '..')
  const read = (p: string) => readFileSync(join(repo, p), 'utf8')

  it('历史页 / 首页续播 / 顶栏角标都用 listVisibleHistory', () => {
    expect(read('client/apps/web/src/views/HistoryView.vue')).toContain('listVisibleHistory(appStore.privacy)')
    expect(read('client/apps/web/src/views/HomeView.vue')).toContain('listVisibleHistory(store.privacy)')
    expect(read('client/apps/web/src/components/layout/AppHeader.vue')).toContain('listVisibleHistory(store.privacy).length')
  })
})
