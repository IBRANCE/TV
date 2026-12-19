import { describe, it, expect, beforeEach } from 'vitest'
import {
  __resetAutoCache,
  COOLDOWN_MS,
  episodesToDownload,
  isSeriesAuto,
  longestLine,
  maybeAutoCache,
  runAutoCache,
  setSeriesAuto,
  todayCount,
} from '@/stores/autoCache'
import { __resetPrefsCache, savePrefs } from '@/stores/prefs'
import { rememberRemarks } from '@/stores/favUpdates'
import type { AutoCacheDeps } from '@/stores/autoCache'
import type { FavoriteItem } from '@/api'

/**
 * 追剧自动下载（2026-12-14）。
 *
 * 锁的是**判定与护栏**，不是 UI：
 *  · 只下"收藏之后新增"的集（用 remarks 基线算），没有基线不下；
 *  · 跳过已缓存 / 需要解析器（parse=1）的集；
 *  · 全局关、日限、配额不足时不乱下；
 *  · 6 小时冷却内不重复打源站。
 */

const SITE = '影视工厂'
const VID = '75071'

function fav(): FavoriteItem {
  return { site: SITE, vod_id: VID, vod_name: '某剧', vod_remarks: '更新至12集', at: 1 }
}

/** 造 detail：一条线路，episodes 从第 1 集到第 total 集 */
function detailOf(total: number): any {
  const eps = Array.from({ length: total }, (_, i) => `第${i + 1}集$ep${i + 1}`).join('#')
  return { list: [{ vod_id: VID, vod_name: '某剧', vod_play_from: 'line1', vod_play_url: eps }] }
}

interface Harness {
  deps: Partial<AutoCacheDeps>
  started: Array<{ ep: string; url: string }>
  playCalls: string[]
}

function harness(opts: {
  total: number
  cacheItems?: Array<{ id: string; state: string }>
  quotaBytes?: number
  totalBytes?: number
  parseIds?: string[]
  cap?: number
}): Harness {
  const started: Array<{ ep: string; url: string }> = []
  const playCalls: string[] = []
  const deps: Partial<AutoCacheDeps> = {
    favorites: () => [fav()],
    detail: async () => detailOf(opts.total),
    play: async (_site, _flag, epId) => {
      playCalls.push(epId)
      if (opts.parseIds?.includes(epId)) return { parse: 1, url: 'https://jx/parse-page' }
      return { parse: 0, url: `https://cdn/${epId}.m3u8` }
    },
    startBatch: async (input) => {
      for (const it of input.items) started.push({ ep: it.ep, url: it.url })
      return {
        ok: true,
        batch: 'b1',
        ids: input.items.map((x) => x.ep),
        count: input.items.length,
        skipped: [],
        items: [],
      }
    },
    listCache: async () => ({
      items: opts.cacheItems || [],
      totalBytes: opts.totalBytes || 0,
      quotaBytes: opts.quotaBytes,
    }),
    now: () => 1_700_000_000_000,
  }
  return { deps, started, playCalls }
}

beforeEach(() => {
  localStorage.clear()
  __resetPrefsCache()
  __resetAutoCache()
})

describe('episodesToDownload：只取收藏之后新增的集', () => {
  const eps = Array.from({ length: 24 }, (_, i) => ({ name: `第${i + 1}集`, url: `ep${i + 1}` }))

  it('基线 12 集、现 24 集 → 取第 13~24 集（12 集）', () => {
    const out = episodesToDownload('更新至12集', eps)
    expect(out).toHaveLength(12)
    expect(out[0].name).toBe('第13集')
    expect(out[out.length - 1].name).toBe('第24集')
  })

  it('没有集数基线（remarks 抠不出）→ 不下', () => {
    expect(episodesToDownload('', eps)).toEqual([])
    expect(episodesToDownload('蓝光', eps)).toEqual([])
  })

  it('已是最新（基线 >= 现有集数）→ 不下', () => {
    expect(episodesToDownload('全24集', eps)).toEqual([])
  })
})

describe('longestLine：选集数最多的线路', () => {
  it('多线路时取最长的一条', () => {
    const l = longestLine([
      { name: 'a', episodes: [{ name: '1', url: 'x' }] },
      { name: 'b', episodes: [{ name: '1', url: 'x' }, { name: '2', url: 'y' }] },
    ])
    expect(l?.name).toBe('b')
  })
})

describe('runAutoCache：护栏', () => {
  it('全局关 → 什么都不做', async () => {
    const h = harness({ total: 24 })
    const r = await runAutoCache(h.deps)
    expect(r.queued).toBe(0)
    expect(h.started).toEqual([])
  })

  it('全局开、但该剧没勾自动 → 不处理', async () => {
    savePrefs({ autoCacheNewEps: true, autoCacheDailyCap: 10 })
    const h = harness({ total: 24 })
    const r = await runAutoCache(h.deps)
    expect(r.considered).toBe(0)
    expect(h.started).toEqual([])
  })

  it('只下新增：基线 22 集、现 24 集 → 只入队第 23、24 集', async () => {
    savePrefs({ autoCacheNewEps: true, autoCacheDailyCap: 10 })
    setSeriesAuto(SITE, VID, true)
    rememberRemarks(SITE, VID, '更新至22集')
    const h = harness({ total: 24 })
    const r = await runAutoCache(h.deps)
    expect(r.queued).toBe(2)
    expect(h.started.map((x) => x.ep)).toEqual(['第23集', '第24集'])
    expect(h.started.every((x) => /^https:\/\//.test(x.url))).toBe(true)
  })

  it('跳过已缓存（done）的集', async () => {
    savePrefs({ autoCacheNewEps: true, autoCacheDailyCap: 10 })
    setSeriesAuto(SITE, VID, true)
    rememberRemarks(SITE, VID, '更新至22集')
    // 第 23 集已下好：算出它的缓存 id 塞进 done 集合
    const { cacheIdFor } = await import('@/api/library')
    const doneId = cacheIdFor(SITE, VID, '第23集')
    const h = harness({ total: 24, cacheItems: [{ id: doneId, state: 'done' }] })
    const r = await runAutoCache(h.deps)
    expect(r.skippedCached).toBe(1)
    expect(h.started.map((x) => x.ep)).toEqual(['第24集'])
  })

  it('跳过需要解析器（parse=1）的集', async () => {
    savePrefs({ autoCacheNewEps: true, autoCacheDailyCap: 10 })
    setSeriesAuto(SITE, VID, true)
    rememberRemarks(SITE, VID, '更新至22集')
    // 第 23 集对应 ep23 需要解析
    const h = harness({ total: 24, parseIds: ['ep23'] })
    const r = await runAutoCache(h.deps)
    expect(r.skippedParse).toBe(1)
    expect(h.started.map((x) => x.ep)).toEqual(['第24集'])
  })

  it('日限：最多只入队 N 集', async () => {
    savePrefs({ autoCacheNewEps: true, autoCacheDailyCap: 5 })
    setSeriesAuto(SITE, VID, true)
    rememberRemarks(SITE, VID, '更新至12集') // 12 集新增
    const h = harness({ total: 24 })
    const r = await runAutoCache(h.deps)
    expect(r.queued).toBe(5)
    expect(h.started).toHaveLength(5)
    expect(todayCount(1_700_000_000_000)).toBe(5)
  })

  it('配额剩余不足 → 整轮跳过，不入队', async () => {
    savePrefs({ autoCacheNewEps: true, autoCacheDailyCap: 10 })
    setSeriesAuto(SITE, VID, true)
    rememberRemarks(SITE, VID, '更新至22集')
    // 配额 2GB、已用 1.5GB → 剩余 0.5GB < 1GB 阈值
    const h = harness({
      total: 24,
      quotaBytes: 2 * 1024 ** 3,
      totalBytes: 1.5 * 1024 ** 3,
    })
    const r = await runAutoCache(h.deps)
    expect(r.skippedBudget).toBe(1)
    expect(h.started).toEqual([])
  })
})

describe('maybeAutoCache：冷却', () => {
  it('冷却内第二次不跑', async () => {
    savePrefs({ autoCacheNewEps: true, autoCacheDailyCap: 10 })
    setSeriesAuto(SITE, VID, true)
    rememberRemarks(SITE, VID, '更新至22集')
    const h = harness({ total: 24 })
    const first = await maybeAutoCache(h.deps)
    expect(first).toBe(true)
    const second = await maybeAutoCache(h.deps)
    expect(second).toBe(false)
    expect(COOLDOWN_MS).toBeGreaterThan(0)
  })
})
