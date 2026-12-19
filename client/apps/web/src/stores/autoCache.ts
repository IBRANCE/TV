/**
 * 追剧自动下载（新集）。
 *
 * <p><b>它做什么</b>：对「打开了自动下载」的收藏剧，在应用开着时（启动 / 回到前台），
 * 比对收藏时的 remarks 基线与当前详情页的集数，把**新增的那几集**取直链后丢进
 * 离线缓存队列（`/api/cache/batch`，全局 2 线程，天然限速）。
 *
 * <p><b>三条硬边界</b>（改之前先读，否则会踩）：
 * <ol>
 *   <li>**只下"收藏之后新增"的集**：基线是 `favUpdates` 的 `seen`（收藏那一刻的 remarks）。
 *       没有集数基线的收藏不参与 —— 宁可少下，也不把整部旧剧一次拉一遍。</li>
 *   <li>**只在应用开着时跑**（含托盘常驻）。仓库没有独立后台服务/计划任务，彻底退出后
 *       不会下载 —— 这是架构决定的，界面上必须写清楚，别让用户以为关了也会下。</li>
 *   <li>**默认关，全局开关 + 每部剧单独开关**。下载要花流量和磁盘，绝不能默认开。</li>
 * </ol>
 *
 * <p><b>为什么触发用前端的定时器而不是后端</b>：执行端（取直链、入队）本来就在前端
 * （`/api/cache/batch` 由前端调），收藏也只存在 localStorage。放前端可以整块复用现有
 * 逻辑，不动后端。代价是 WebView 隐藏时定时器会被节流 —— 所以只保证"打开/回到前台时"
 * 补下，不保证托盘里准点跑。
 */

import { getPrefs } from './prefs'
import { listFavorites, type FavoriteItem } from './favorites'
import { getSeenRemarks, parseEpisodeCount } from './favUpdates'
import { fetchDetail, fetchPlay, parsePlayLines } from '@/api'
import type { DetailResult, PlayResult } from '@/api/types'
import { cacheIdFor, listCache, startBatchCache } from '@/api/library'
import type { BatchStartResult } from '@/api/library'

const KEY = 'meow.autocache.series'
const RUN_KEY = 'meow.autocache.lastRun'
const DAY_KEY = 'meow.autocache.day'

/** 两次自动检查的最小间隔。太频繁会被源站限流（更新检查本身也是请求）。 */
export const COOLDOWN_MS = 6 * 3600_000
/** 配额剩余低于这个值就整轮跳过，不把磁盘撑爆（一集几百 MB）。 */
export const HEADROOM_MIN_BYTES = 1 * 1024 ** 3

type Episode = { name: string; url: string }
type PlayLine = { name: string; episodes: Episode[] }

interface DayBucket {
  /** 本地日期 YYYY-M-D */
  day: string
  /** 当天已自动入队的集数 */
  count: number
}

function readJSON<T>(key: string, fallback: T): T {
  try {
    const raw = localStorage.getItem(key)
    if (!raw) return fallback
    const v = JSON.parse(raw)
    return v == null ? fallback : (v as T)
  } catch {
    return fallback
  }
}

function writeJSON(key: string, value: unknown): void {
  try {
    localStorage.setItem(key, JSON.stringify(value))
  } catch {
    /* 配额满：自动下载的元数据丢了不影响主流程 */
  }
}

function seriesKey(site: string, vodId: string): string {
  return `${site}|${vodId}`
}

function dayKey(t: number): string {
  const d = new Date(t)
  return `${d.getFullYear()}-${d.getMonth() + 1}-${d.getDate()}`
}

// ---------------------------------------------------------------- 开关与计数

/** 全局开关（prefs 的 autoCacheNewEps，默认关）。 */
export function isAutoCacheEnabled(): boolean {
  return getPrefs().autoCacheNewEps === true
}

/** 某一部剧是否单独开了自动下载。 */
export function isSeriesAuto(site: string, vodId: string): boolean {
  const map = readJSON<Record<string, boolean>>(KEY, {})
  return map[seriesKey(site, vodId)] === true
}

/** 开/关某一部剧的自动下载。 */
export function setSeriesAuto(site: string, vodId: string, on: boolean): void {
  const map = readJSON<Record<string, boolean>>(KEY, {})
  if (on) map[seriesKey(site, vodId)] = true
  else delete map[seriesKey(site, vodId)]
  writeJSON(KEY, map)
  if (typeof window !== 'undefined') {
    window.dispatchEvent(new CustomEvent('meow:autocache-changed'))
  }
}

/** 清掉某部剧的自动标记（取消收藏时调用，避免残留）。 */
export function clearSeriesAuto(site: string, vodId: string): void {
  setSeriesAuto(site, vodId, false)
}

/** 上次自动检查的时间（0 = 没跑过）。 */
export function lastRunAt(): number {
  const v = readJSON<number>(RUN_KEY, 0)
  return typeof v === 'number' && v > 0 ? v : 0
}

function markRun(now: number): void {
  writeJSON(RUN_KEY, now)
}

/** 今天已自动下载的集数。 */
export function todayCount(now = Date.now()): number {
  const b = readJSON<DayBucket>(DAY_KEY, { day: '', count: 0 })
  return b.day === dayKey(now) ? b.count || 0 : 0
}

function bumpToday(n: number, now: number): void {
  if (n <= 0) return
  const b = readJSON<DayBucket>(DAY_KEY, { day: '', count: 0 })
  const d = dayKey(now)
  const count = (b.day === d ? b.count || 0 : 0) + n
  writeJSON(DAY_KEY, { day: d, count })
}

/** 仅供测试：清掉本模块的持久化状态。 */
export function __resetAutoCache(): void {
  try {
    localStorage.removeItem(KEY)
    localStorage.removeItem(RUN_KEY)
    localStorage.removeItem(DAY_KEY)
  } catch {
    /* ignore */
  }
}

// ---------------------------------------------------------------- 纯逻辑（可单测）

/**
 * 从详情集的列表里，取出「收藏之后新增」的那些集。
 *
 * <p>新增区间 = 下标 `prevEp` 之后的所有集（`prevEp` 是收藏时 remarks 里的集数，
 * 第 1..prevEp 集视为收藏前就有的）。基线抠不出集数时返回空 —— 算不出新增就别下。
 */
export function episodesToDownload(prevRemarks: string, episodes: Episode[]): Episode[] {
  const prevEp = parseEpisodeCount(prevRemarks)
  if (prevEp === null || prevEp < 0) return []
  if (prevEp >= episodes.length) return []
  return episodes.slice(prevEp)
}

/** 选集数最多的那条线路（不同线路集数可能不同，取最全的）。 */
export function longestLine(lines: PlayLine[]): PlayLine | null {
  let best: PlayLine | null = null
  for (const l of lines) {
    if (!l || !l.episodes?.length) continue
    if (!best || l.episodes.length > best.episodes.length) best = l
  }
  return best
}

// ---------------------------------------------------------------- 运行

/** 依赖注入：默认接真实实现，测试时替换成假的（不碰网络）。 */
export interface AutoCacheDeps {
  favorites: () => FavoriteItem[]
  detail: (site: string, id: string) => Promise<DetailResult>
  play: (site: string, flag: string, epId: string) => Promise<PlayResult>
  startBatch: (input: {
    site: string
    vodId: string
    items: Array<{ ep: string; name?: string; url: string }>
  }) => Promise<BatchStartResult>
  listCache: () => Promise<{
    items: Array<{ id: string; state: string }>
    totalBytes: number
    quotaBytes?: number
  }>
  now: () => number
}

const defaultDeps: AutoCacheDeps = {
  favorites: () => listFavorites(),
  detail: (site, id) => fetchDetail(site, id),
  play: (site, flag, epId) => fetchPlay(site, flag, epId),
  startBatch: (input) => startBatchCache(input),
  listCache: async () => {
    const r = await listCache()
    return {
      items: (r.items || []).map((x) => ({ id: x.id, state: x.state })),
      totalBytes: r.totalBytes || 0,
      quotaBytes: r.quotaBytes,
    }
  },
  now: () => Date.now(),
}

export interface AutoCacheSeriesResult {
  site: string
  vodId: string
  name: string
  count: number
}

export interface AutoCacheResult {
  /** 命中自动开关的收藏数 */
  considered: number
  /** 真正有新增并入队的部数 */
  series: number
  /** 入队的集数 */
  queued: number
  /** 因已缓存跳过 */
  skippedCached: number
  /** 因需要解析器（parse=1）跳过 */
  skippedParse: number
  /** 因配额/日限不足跳过的部数 */
  skippedBudget: number
  /** 单集/单部处理失败次数（不影响其它） */
  failed: number
  perSeries: AutoCacheSeriesResult[]
}

function emptyResult(considered = 0): AutoCacheResult {
  return {
    considered,
    series: 0,
    queued: 0,
    skippedCached: 0,
    skippedParse: 0,
    skippedBudget: 0,
    failed: 0,
    perSeries: [],
  }
}

/** 同一时刻只允许一轮在跑（回前台 + 定时器可能撞一起）。 */
let running = false

/**
 * 跑一轮自动下载。所有网络调用都走 deps，便于单测。
 *
 * <p>返回统计；任何单部/单集的失败都吞掉继续，不打断其它剧。
 */
export async function runAutoCache(
  partial: Partial<AutoCacheDeps> = {},
): Promise<AutoCacheResult> {
  const deps: AutoCacheDeps = { ...defaultDeps, ...partial }
  const prefs = getPrefs()
  if (prefs.autoCacheNewEps !== true) return emptyResult()
  if (running) return emptyResult()
  running = true
  try {
    const now = deps.now()
    const cap = Math.max(0, Math.floor(prefs.autoCacheDailyCap || 0))
    let budget = cap > 0 ? Math.max(0, cap - todayCount(now)) : Number.POSITIVE_INFINITY

    const favs = deps.favorites().filter((f) => f && isSeriesAuto(f.site, f.vod_id))
    const result = emptyResult(favs.length)
    // 日限已满：不再取任何直链
    if (favs.length === 0 || budget <= 0) {
      markRun(now)
      return result
    }

    // 配额余量检查：一次 listCache 拿全部任务，顺带建"已下好"的 id 集合
    let doneIds = new Set<string>()
    let quota = 0
    let totalBytes = 0
    try {
      const info = await deps.listCache()
      doneIds = new Set((info.items || []).filter((x) => x.state === 'done').map((x) => x.id))
      quota = info.quotaBytes || 0
      totalBytes = info.totalBytes || 0
    } catch {
      /* 拿不到缓存清单就照常跑（只是失去"跳过已缓存"与配额保护，宁可保守：见下） */
    }
    if (quota > 0 && quota - totalBytes < HEADROOM_MIN_BYTES) {
      result.skippedBudget = favs.length
      markRun(now)
      return result
    }

    for (const f of favs) {
      if (budget <= 0) break
      try {
        const d = await deps.detail(f.site, f.vod_id)
        const v = d?.list?.[0]
        if (!v) continue
        const lines = parsePlayLines(v.vod_play_from || '', v.vod_play_url || '')
          .filter((l) => l.episodes?.length)
          .sort((a, b) => b.episodes.length - a.episodes.length)
        if (!lines.length) continue
        const prev = getSeenRemarks(f.site, f.vod_id)
        if (prev === undefined) continue

        // 多线路时**依次尝试**，只有真正取到可直连地址的那条线路才用。
        // 实测（2026-12-14）：某片 line0 是"分享页/需解析器"，line1 才是 m3u8 ——
        // 只看集数最多的那条会撞上 parse=1 然后一场空，必须能回退到能下的线路。
        let toDown: Array<{ ep: string; name?: string; url: string }> = []
        let fallback: { parse: number; cached: number; failed: number } | null = null
        for (const line of lines) {
          const candidates = episodesToDownload(prev, line.episodes)
          if (!candidates.length) continue
          const attempt: Array<{ ep: string; name?: string; url: string }> = []
          let localBudget = budget
          let localParse = 0
          let localCached = 0
          let localFailed = 0
          for (const ep of candidates) {
            if (localBudget <= 0) break
            const id = cacheIdFor(f.site, f.vod_id, ep.name)
            if (doneIds.has(id)) {
              localCached++
              continue
            }
            let u = ''
            try {
              const pr = await deps.play(f.site, line.name, ep.url)
              // 需要解析器的集跳过：解析出的地址带时效，下了也放不了
              if (pr?.parse === 1) {
                localParse++
                continue
              }
              const raw = pr?.url
              u = typeof raw === 'string' ? raw : ''
            } catch {
              localFailed++
              continue
            }
            if (!u || !/^https?:/i.test(u)) {
              localFailed++
              continue
            }
            attempt.push({ ep: ep.name, name: f.vod_name || '', url: u })
            localBudget--
          }
          if (!fallback) fallback = { parse: localParse, cached: localCached, failed: localFailed }
          if (attempt.length) {
            // 这条线路能下：提交预算与统计，停止尝试后续线路
            result.skippedParse += localParse
            result.skippedCached += localCached
            result.failed += localFailed
            budget = localBudget
            toDown = attempt
            break
          }
        }
        if (!toDown.length && fallback) {
          // 所有线路都没取到地址：记第一条线路的统计，便于排查"为何没下"
          result.skippedParse += fallback.parse
          result.skippedCached += fallback.cached
          result.failed += fallback.failed
        }

        if (toDown.length) {
          const r = await deps.startBatch({
            site: f.site,
            vodId: f.vod_id,
            items: toDown,
          })
          const n = typeof r?.count === 'number' ? r.count : toDown.length
          if (n > 0) {
            result.series++
            result.queued += n
            result.perSeries.push({
              site: f.site,
              vodId: f.vod_id,
              name: f.vod_name || '',
              count: n,
            })
            bumpToday(n, now)
          }
        }
      } catch {
        result.failed++
      }
    }

    markRun(now)
    if (result.queued > 0 && typeof window !== 'undefined') {
      window.dispatchEvent(
        new CustomEvent('meow:toast', {
          detail: { text: `已自动下载 ${result.series} 部 / ${result.queued} 集` },
        }),
      )
    }
    return result
  } finally {
    running = false
  }
}

/** 冷却内不重复跑。返回是否真的跑了一轮。 */
export async function maybeAutoCache(partial: Partial<AutoCacheDeps> = {}): Promise<boolean> {
  if (typeof window === 'undefined') return false
  if (!isAutoCacheEnabled()) return false
  const now = partial.now ? partial.now() : Date.now()
  if (now - lastRunAt() < COOLDOWN_MS) return false
  await runAutoCache(partial)
  return true
}
