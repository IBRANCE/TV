/**
 * 播客资料库与播放状态（本地优先）。
 *
 * 订阅、已播、播放进度都是用户自己攒的数据，丢了很难补；本项目只做当前端，
 * 所以本地存储是唯一权威来源，不经过后端、不做跨端同步。
 * Feed 内容（节目信息 / 单集列表）按订阅 URL 缓存一份，刷新订阅时覆盖。
 *
 * 存储分两层：
 * - IndexedDB 是权威来源。WebKitGTK 的 localStorage 只有约 2.5M 字符，
 *   资料库大了以后 Feed 缓存必然写爆（实测 6 个节目就 1.76M）。
 * - 内存缓存让对外 API 保持同步。启动时 `hydratePodcastStore()` 必须在
 *   mount 之前完成，否则视图 setup 里读到的是空资料库。
 *
 * 没有 indexedDB 的环境（jsdom 测试、老内核）继续走 localStorage，
 * 行为与旧版完全一致。
 */

import type { PodcastFeed } from '@/api/podcast'

const LIBRARY_KEY = 'meow.podcast.library'
const PLAY_KEY = 'meow.podcast.play'
const PROGRESS_KEY = 'meow.podcast.progress'
const SPEED_KEY = 'meow.podcast.speed'
const PODCAST_KEYS: readonly string[] = [LIBRARY_KEY, PLAY_KEY, PROGRESS_KEY, SPEED_KEY]
const DB_NAME = 'meow-podcast'
const DB_STORE = 'kv'
const DB_VERSION = 1
/** IndexedDB 打不开时宁可回落 localStorage，也不能把首屏卡在这里 */
const DB_OPEN_TIMEOUT = 3000
/*
 * 单集描述是 Feed 体积的绝对大头（实测 6 个节目 1.76M 字符里 1.3M 是描述，
 * 平均 1.3–2.4k/集），而列表只显示两行（约 100–200 字）。localStorage 在
 * WebKitGTK 下约 2.5M 字符封顶，不裁剪时再加 2–3 个节目就会静默写失败。
 * 600 字足够覆盖两行摘要与开场 shownote，且给单集数/其它资料库留出空间。
 */
const MAX_EPISODE_DESC = 600
const MAX_SHOW_DESC = 2000
const CHANGE_EVENT = 'meow:podcast-changed'
const PLAY_EVENT = 'meow:podcast-play'

export interface PodcastLibraryItem {
  feedUrl: string
  title: string
  author: string
  description: string
  image: string
  siteUrl: string
  /** 前端加订阅的时间 */
  subscribedAt: number
  /** 上次成功刷新 Feed 的时间 */
  refreshedAt: number
  feed: PodcastFeed | null
}

/** 当前播放的一集（mini 播放器据此渲染）。 */
export interface PodcastPlayback {
  feedUrl: string
  /** 单集在 feed.episodes 里的下标；Feed 刷新后可能漂移，定位优先用 key */
  index: number
  /** 单集主键（guid 优先、audio 兜底）；旧数据没有 key 时仍按 index 工作 */
  key?: string
  title: string
  image: string
  audio: string
  /** 用户点播放的时间，用于「最近播放」排序 */
  at: number
}

/**
 * 单集主键：guid 比 audio 稳（音频地址可能带签名/时间戳），audio 兜底。
 * Feed 刷新后新集插到最前会让 index 漂移，进度/续播/下一集都靠这个主键。
 */
export function episodeKey(ep: { guid?: string; audio?: string }): string {
  return ep.guid || ep.audio || ''
}

/** 单集进度：position 秒、duration 秒、played 是否已听完。 */
export interface PodcastProgress {
  position: number
  duration: number
  played: boolean
  updatedAt: number
}

// ---------------------------------------------------------------- 存储层

type StorageMode = 'idb' | 'local'

let storageMode: StorageMode = 'local'
let db: IDBDatabase | null = null
let hydrating: Promise<void> | null = null
/** 水合后的原始字符串缓存，键与旧 localStorage 相同；同步读路径不再碰磁盘 */
const memory = new Map<string, string>()

function readLegacy(key: string): string | null {
  try {
    return localStorage.getItem(key)
  } catch {
    return null
  }
}

function removeLegacy(key: string): void {
  try {
    localStorage.removeItem(key)
  } catch {
    /* 删不掉就留着，下次启动再试；不能因此让启动失败 */
  }
}

function readRaw(key: string): string | null {
  if (storageMode === 'idb') return memory.get(key) ?? null
  return readLegacy(key)
}

function readJSON<T>(key: string, fallback: T): T {
  try {
    const raw = readRaw(key)
    if (!raw) return fallback
    const v = JSON.parse(raw)
    return v ?? fallback
  } catch {
    return fallback
  }
}

/** 写 IndexedDB 不阻塞调用方：内存已经是最新值，落盘失败只提示一次 */
function persist(key: string, raw: string): void {
  const d = db
  if (!d) return
  try {
    const tx = d.transaction(DB_STORE, 'readwrite')
    tx.onabort = () => notifyQuotaFailure()
    tx.onerror = () => notifyQuotaFailure()
    tx.objectStore(DB_STORE).put(raw, key)
  } catch {
    notifyQuotaFailure()
  }
}

function writeRaw(key: string, raw: string): boolean {
  if (storageMode === 'idb') {
    memory.set(key, raw)
    persist(key, raw)
    return true
  }
  try {
    localStorage.setItem(key, raw)
    return true
  } catch {
    return false
  }
}

function writeJSON(key: string, value: unknown): boolean {
  let raw: string
  try {
    raw = JSON.stringify(value)
  } catch {
    return false
  }
  return writeRaw(key, raw)
}

function openDb(): Promise<IDBDatabase | null> {
  return new Promise((resolve) => {
    let settled = false
    const done = (value: IDBDatabase | null) => {
      if (settled) {
        // 超时后才打开成功：立刻释放连接，避免占着版本升级
        value?.close()
        return
      }
      settled = true
      resolve(value)
    }
    let req: IDBOpenDBRequest
    try {
      req = indexedDB.open(DB_NAME, DB_VERSION)
    } catch {
      resolve(null)
      return
    }
    const timer = setTimeout(() => done(null), DB_OPEN_TIMEOUT)
    req.onupgradeneeded = () => {
      const d = req.result
      if (!d.objectStoreNames.contains(DB_STORE)) d.createObjectStore(DB_STORE)
    }
    req.onsuccess = () => {
      clearTimeout(timer)
      done(req.result)
    }
    req.onerror = () => {
      clearTimeout(timer)
      done(null)
    }
    // onblocked：旧连接还没关，等它释放；超时由 timer 兜底
  })
}

function readAll(d: IDBDatabase): Promise<Map<string, string>> {
  return new Promise((resolve, reject) => {
    const out = new Map<string, string>()
    let tx: IDBTransaction
    try {
      tx = d.transaction(DB_STORE, 'readonly')
    } catch (e) {
      reject(e)
      return
    }
    const req = tx.objectStore(DB_STORE).openCursor()
    req.onsuccess = () => {
      const cur = req.result
      if (!cur) return
      if (typeof cur.value === 'string' && PODCAST_KEYS.includes(String(cur.key))) {
        out.set(String(cur.key), cur.value)
      }
      cur.continue()
    }
    tx.oncomplete = () => resolve(out)
    tx.onerror = () => reject(tx.error)
    tx.onabort = () => reject(tx.error)
  })
}

function writeAll(d: IDBDatabase, entries: Array<[string, string]>): Promise<void> {
  return new Promise((resolve, reject) => {
    let tx: IDBTransaction
    try {
      tx = d.transaction(DB_STORE, 'readwrite')
    } catch (e) {
      reject(e)
      return
    }
    try {
      const store = tx.objectStore(DB_STORE)
      for (const [key, raw] of entries) store.put(raw, key)
    } catch (e) {
      reject(e)
      return
    }
    tx.oncomplete = () => resolve()
    tx.onerror = () => reject(tx.error)
    tx.onabort = () => reject(tx.error)
  })
}

/**
 * 启动时调用一次（mount 之前）：把 IndexedDB 数据装进内存，之后读写仍是同步 API。
 *
 * 首次从 localStorage 版本升级时逐键迁移；写成功后才删旧键，
 * 中途失败就整体回落 localStorage，不会两头都丢。
 */
export function hydratePodcastStore(): Promise<void> {
  if (!hydrating) hydrating = hydrate()
  return hydrating
}

async function hydrate(): Promise<void> {
  if (typeof window === 'undefined' || typeof indexedDB === 'undefined') return
  const opened = await openDb()
  if (!opened) return // 隐私模式 / 老内核 / 打开超时：继续 localStorage
  db = opened
  try {
    const stored = await readAll(opened)
    memory.clear()
    for (const [key, raw] of stored) memory.set(key, raw)

    const migration: Array<[string, string]> = []
    for (const key of PODCAST_KEYS) {
      if (memory.has(key)) continue
      const legacy = readLegacy(key)
      if (legacy === null) continue
      memory.set(key, legacy)
      migration.push([key, legacy])
    }
    if (migration.length) await writeAll(opened, migration)

    storageMode = 'idb'
    // 此时每个键在 IDB 里已有权威值（含刚迁移的），旧 localStorage 键可以清掉。
    // IDB 已有同键时以 IDB 为准——旧键多半是迁移途中崩溃留下的残留。
    for (const key of PODCAST_KEYS) {
      if (memory.has(key)) removeLegacy(key)
    }
  } catch {
    // 读失败不能把资料库变成空：退回 localStorage 现读现写
    db?.close()
    db = null
    memory.clear()
  }
}

/** 配额失败可能连续触发（批量写订阅/进度），同一批操作只提示一次 */
const QUOTA_TOAST_INTERVAL = 5000
let lastQuotaToastAt = 0

function notifyQuotaFailure(): void {
  if (typeof window === 'undefined') return
  const now = Date.now()
  if (now - lastQuotaToastAt < QUOTA_TOAST_INTERVAL) return
  lastQuotaToastAt = now
  window.dispatchEvent(
    new CustomEvent('meow:toast', { detail: '本地资料库保存失败，可能是存储空间不足' }),
  )
}

function safeString(value: unknown): string {
  return typeof value === 'string' ? value : ''
}

/** 本地数据可能被旧版本或被外部写坏：字段缺失/类型不对时归一，不让整页崩 */
function normalizeLibraryItem(x: Partial<PodcastLibraryItem>): PodcastLibraryItem {
  const feed = x.feed && typeof x.feed === 'object' ? (x.feed as PodcastFeed) : null
  return {
    feedUrl: x.feedUrl as string,
    title: safeString(x.title),
    author: safeString(x.author),
    description: safeString(x.description),
    image: safeString(x.image),
    siteUrl: safeString(x.siteUrl),
    subscribedAt: Number(x.subscribedAt) || 0,
    refreshedAt: Number(x.refreshedAt) || 0,
    feed: feed
      ? {
          ...feed,
          image: feed.image && typeof feed.image === 'object' ? feed.image : { url: '' },
          episodes: Array.isArray(feed.episodes) ? feed.episodes : [],
        }
      : null,
  }
}

/**
 * 写入前裁剪可再抓取的长文本。
 *
 * <p>只裁描述：标题/音频/guid/时长是播放与续播的主键，一个字都不能动；
 * 描述在下一次刷新订阅时会重新从 Feed 拉回全文的截断版，属于可再生日志。
 */
function compactItem(item: PodcastLibraryItem): PodcastLibraryItem {
  const feed = item.feed
  if (!feed) return item
  return {
    ...item,
    feed: {
      ...feed,
      description: (feed.description || '').slice(0, MAX_SHOW_DESC),
      episodes: (feed.episodes || []).map((ep) => ({
        ...ep,
        description: (ep.description || '').slice(0, MAX_EPISODE_DESC),
      })),
    },
  }
}

export function listPodcasts(): PodcastLibraryItem[] {
  const arr = readJSON<unknown>(LIBRARY_KEY, [])
  if (!Array.isArray(arr)) return []
  return (arr as unknown[])
    .filter(
      (x): x is Partial<PodcastLibraryItem> =>
        !!x && typeof x === 'object' && typeof (x as Partial<PodcastLibraryItem>).feedUrl === 'string' &&
        !!(x as Partial<PodcastLibraryItem>).feedUrl,
    )
    .map(normalizeLibraryItem)
    .sort((a, b) => (b.subscribedAt || 0) - (a.subscribedAt || 0))
}

function persistLibrary(items: PodcastLibraryItem[]): void {
  // 不设条数上限：条目再多也只按 IndexedDB 实际写入失败（配额等）提示，
  // 不能静默丢掉用户订阅和进度。
  if (!writeJSON(LIBRARY_KEY, items.map(compactItem))) notifyQuotaFailure()
  if (typeof window !== 'undefined') {
    window.dispatchEvent(new CustomEvent(CHANGE_EVENT))
  }
}

/** 已从 Feed 拿回元信息时调用；重复订阅只刷新内容，不重复建条目。 */
export function subscribePodcast(feed: PodcastFeed): PodcastLibraryItem {
  const items = listPodcasts()
  const url = feed.feedUrl || ''
  const idx = items.findIndex((x) => x.feedUrl === url)
  const now = Date.now()
  const item: PodcastLibraryItem = {
    feedUrl: url,
    title: feed.title || '未命名播客',
    author: feed.author || '',
    description: feed.description || '',
    image: feed.image?.url || '',
    siteUrl: feed.siteUrl || '',
    subscribedAt: idx >= 0 ? items[idx].subscribedAt : now,
    refreshedAt: now,
    feed,
  }
  if (idx >= 0) items[idx] = item
  else items.unshift(item)
  persistLibrary(items)
  return item
}

export function removePodcast(feedUrl: string): void {
  persistLibrary(listPodcasts().filter((x) => x.feedUrl !== feedUrl))
  clearProgress(feedUrl)
  const cur = getPlayback()
  if (cur?.feedUrl === feedUrl) clearPlayback()
}

export function findPodcast(feedUrl: string): PodcastLibraryItem | undefined {
  return listPodcasts().find((x) => x.feedUrl === feedUrl)
}

// ---------------------------------------------------------------- 播放状态

export function getPlayback(): PodcastPlayback | null {
  const v = readJSON<unknown>(PLAY_KEY, null)
  if (!v || typeof v !== 'object') return null
  const p = v as Partial<PodcastPlayback>
  if (typeof p.feedUrl !== 'string' || typeof p.audio !== 'string' || typeof p.index !== 'number') {
    return null
  }
  return {
    feedUrl: p.feedUrl,
    index: p.index,
    key: typeof p.key === 'string' && p.key ? p.key : undefined,
    title: p.title || '未命名单集',
    image: p.image || '',
    audio: p.audio,
    at: p.at || 0,
  }
}

/** 同一集判定：有主键比主键，否则比音频地址，最后才退回 index */
function sameEpisode(a: PodcastPlayback, b: Omit<PodcastPlayback, 'at'>): boolean {
  if (a.feedUrl !== b.feedUrl) return false
  if (a.key && b.key) return a.key === b.key
  if (a.audio && b.audio) return a.audio === b.audio
  return a.index === b.index
}

/** 开始播放一集；同一集重复点不改写 at（最近播放顺序不乱跳）。 */
export function playEpisode(ep: Omit<PodcastPlayback, 'at'>): void {
  const cur = getPlayback()
  const same = !!cur && cur.feedUrl === ep.feedUrl && sameEpisode(cur, ep)
  const next: PodcastPlayback = { ...ep, at: same ? cur.at : Date.now() }
  writeJSON(PLAY_KEY, next)
  if (typeof window !== 'undefined') {
    window.dispatchEvent(new CustomEvent<PodcastPlayback>(PLAY_EVENT, { detail: next }))
  }
}

/**
 * 播放地址兜底：荔枝 FM 的 CDN 目前对 HTTPS 整站 403，同一路径 HTTP 实测 200。
 * 只在真正喂给 <audio> 时降级，不改库里的原始订阅数据/主键。
 * Tauri 的 tauri://localhost 源下实测 HTTP 音频可正常加载播放，不会被混合内容拦截。
 */
export function playableAudioUrl(audio: string): string {
  return audio.replace(/^https:\/\/(cdn\.lizhi\.fm\/)/i, 'http://$1')
}

export function clearPlayback(): void {
  writeJSON(PLAY_KEY, null)
  if (typeof window !== 'undefined') {
    window.dispatchEvent(new CustomEvent(PLAY_EVENT, { detail: null }))
  }
}

/**
 * 进度表的一次性读取：模板里逐行 getProgress 会反复 JSON.parse 整张表。
 * 返回归一后的副本，调用方不要写回。
 */
export function listProgress(): Record<string, PodcastProgress> {
  const raw = readJSON<Record<string, unknown>>(PROGRESS_KEY, {})
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return {}
  const out: Record<string, PodcastProgress> = {}
  for (const [k, v] of Object.entries(raw)) {
    if (!v || typeof v !== 'object') continue
    const p = v as Partial<PodcastProgress>
    out[k] = {
      position: Number(p.position) || 0,
      duration: Number(p.duration) || 0,
      played: Boolean(p.played),
      updatedAt: Number(p.updatedAt) || 0,
    }
  }
  return out
}

/** 进度键：新格式带主键，旧数据是 `feedUrl#index`。视图查表也共用这一处格式。 */
export function progressStorageKey(feedUrl: string, index: number, key?: string): string {
  return key ? `${feedUrl}#k:${key}` : `${feedUrl}#${index}`
}

export function getProgress(
  feedUrl: string,
  index: number,
  key?: string,
): PodcastProgress | null {
  const all = listProgress()
  if (key) {
    const byKey = all[progressStorageKey(feedUrl, index, key)]
    if (byKey) return byKey
  }
  return all[progressStorageKey(feedUrl, index)] || null
}

/** 有主键时写新键，并清掉同集的旧 index 键（旧数据迁移）。 */
export function saveProgress(
  feedUrl: string,
  index: number,
  p: PodcastProgress,
  key?: string,
): void {
  const raw = readJSON<Record<string, unknown>>(PROGRESS_KEY, {})
  const all = raw && typeof raw === 'object' && !Array.isArray(raw) ? { ...raw } : {}
  all[progressStorageKey(feedUrl, index, key)] = p
  if (key) delete all[progressStorageKey(feedUrl, index)]
  writeJSON(PROGRESS_KEY, all)
}

/** 删除某订阅的全部进度（旧 index 键与新主键键都带 `feedUrl#` 前缀）。 */
function clearProgress(feedUrl: string): void {
  const raw = readJSON<Record<string, unknown>>(PROGRESS_KEY, {})
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return
  const prefix = `${feedUrl}#`
  let changed = false
  for (const k of Object.keys(raw)) {
    if (k.startsWith(prefix)) {
      delete raw[k]
      changed = true
    }
  }
  if (changed) writeJSON(PROGRESS_KEY, raw)
}

// ---------------------------------------------------------------- 播放偏好

/** 倍速是跨单集、跨会话的用户偏好，刷新后仍保留；非法值回落到 1。 */
export function getSpeed(): number {
  const raw = readRaw(SPEED_KEY)
  if (raw === null) return 1
  const v = Number(raw)
  return Number.isFinite(v) && v >= 0.5 && v <= 3 ? v : 1
}

export function saveSpeed(speed: number): void {
  // 配额/落盘失败时忽略：倍速丢了不影响播放
  writeRaw(SPEED_KEY, String(speed))
}

/**
 * 取订阅里的下一集（Up Next）：先按主键在最新 episodes 中定位当前集，
 * 找不到再退回 index（新集插到最前时 index 已漂移）。
 */
export function nextEpisode(
  feedUrl: string,
  index: number,
  key?: string,
): PodcastPlayback | null {
  const show = findPodcast(feedUrl)
  const episodes = show?.feed?.episodes
  if (!show || !Array.isArray(episodes)) return null
  const found = key ? episodes.findIndex((ep) => episodeKey(ep) === key) : -1
  const nextIndex = (found >= 0 ? found : index) + 1
  const ep = episodes[nextIndex]
  if (!ep?.audio) return null
  return {
    feedUrl,
    index: nextIndex,
    key: episodeKey(ep),
    title: ep.title || `第 ${nextIndex + 1} 期`,
    image: ep.image || show.image,
    audio: ep.audio,
    at: Date.now(),
  }
}
