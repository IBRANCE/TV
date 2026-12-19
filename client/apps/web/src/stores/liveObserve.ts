/**
 * 直播实测观测层（探活覆盖层）。
 *
 * 把用户的真实使用行为沉淀成探活信号，供本机 tv-sources 探活管线消费：
 *   · play_ok   强正：这个台的这条线路真的出了画面（消费方 7 天内免 ffprobe 复测）
 *   · play_fail 弱负：起播失败（单次可能是网络抖动，消费方按连续 ≥2 次才降级）
 *   · src_fetch 弱正：播放列表拉取成功/失败（只证明上游可达，不代表流可播）
 *
 * 为什么 url 和归一化台名双写：tv-sources 探活的唯一 key 是线路 URL 原文
 * （probe-live.py 的 parse_playlist 按 entry.url 去重），免测必须 URL 精确匹配；
 * 但上游 m3u 里的 URL 每天漂移（liveHealth.ts 头注释实测结论），归一化台名
 * （normChannelName，与 tv-sources lib/normalize.mjs 同规则）负责跨轮/跨源兜底。
 * 展示名（cleanChannelName）与分组名两端已分叉，不能做 key。
 *
 * 落盘两条腿：localStorage 防抖快照（断网/旧后端时数据留在本地等重试）+
 * POST /api/live/observe 由后端追加到 data/observe/live-YYYYMM.ndjson。
 * 上报失败静默——观测丢一条没关系，不能变成新的故障源（同 uploadTrace 口径）。
 */
import { normChannelName } from '@/api/liveMerge'
import { postLiveObserve, type LiveObserveRecord } from '@/api/index'

const KEY = 'meow.live.observe.v1'
/** 条数上限：localStorage 5MB 配额是直播页一堆 key 共享的，打爆会连累别人 */
const MAX_ENTRIES = 2000
/** 30 天前的观测没有消费价值（探活免测窗口才 7 天） */
const RETAIN_MS = 30 * 24 * 3600 * 1000
/** play_ok 30s 去重：反复切台/换线回同台不刷屏 */
const PLAY_OK_DEDUP_MS = 30_000
const SAVE_DEBOUNCE_MS = 800
const FLUSH_DEBOUNCE_MS = 3000
/** 单次上报条数上限：观测是稀疏事件，正常远够 */
const FLUSH_BATCH = 50

let pending: LiveObserveRecord[] | null = null
let saveTimer: number | undefined
let flushTimer: number | undefined
let lastPlayOk: Record<string, number> = {}

function hostOf(url: string): string {
  try {
    return new URL(url).host || ''
  } catch {
    return ''
  }
}

/** 过期清理 + 条数上限（淘汰最老的） */
function trim(list: LiveObserveRecord[]): LiveObserveRecord[] {
  const now = Date.now()
  const kept = list.filter((r) => now - (r.ts || 0) < RETAIN_MS)
  while (kept.length > MAX_ENTRIES) kept.shift()
  return kept
}

function loadPending(): LiveObserveRecord[] {
  if (pending) return pending
  pending = []
  try {
    const raw = localStorage.getItem(KEY)
    if (raw) {
      const arr = JSON.parse(raw)
      if (Array.isArray(arr)) {
        pending = arr.filter(
          (x): x is LiveObserveRecord =>
            !!x && typeof x === 'object' && typeof (x as LiveObserveRecord).ts === 'number',
        )
      }
    }
  } catch {
    pending = []
  }
  return trim(pending)
}

function persist(): void {
  try {
    localStorage.setItem(KEY, JSON.stringify(pending || []))
  } catch {
    /* 配额满 / 隐私模式：内存里还有，快照丢了就丢了 */
  }
}

function scheduleSave(): void {
  if (saveTimer) window.clearTimeout(saveTimer)
  saveTimer = window.setTimeout(() => {
    saveTimer = undefined
    persist()
  }, SAVE_DEBOUNCE_MS)
}

function scheduleFlush(): void {
  if (flushTimer) return
  flushTimer = window.setTimeout(() => {
    flushTimer = undefined
    void flushLiveObserve()
  }, FLUSH_DEBOUNCE_MS)
}

function record(r: Omit<LiveObserveRecord, 'v' | 'ts'>): void {
  const list = loadPending()
  if (r.sig === 'play_ok') {
    const k = r.url || r.nkey
    const at = lastPlayOk[k] || 0
    if (Date.now() - at < PLAY_OK_DEDUP_MS) return
    lastPlayOk[k] = Date.now()
    // 去重表也要收敛：正常一台 30s 内一条，超 200 条说明有异常流量
    if (Object.keys(lastPlayOk).length > 200) {
      const cutoff = Date.now() - PLAY_OK_DEDUP_MS
      lastPlayOk = Object.fromEntries(Object.entries(lastPlayOk).filter(([, t]) => t >= cutoff))
    }
  }
  pending = trim([...list, { v: 1, ts: Date.now(), ...r }])
  scheduleSave()
  scheduleFlush()
}

/** 把积压的观测冲给后端；失败留在 localStorage 等下次。 */
export async function flushLiveObserve(): Promise<void> {
  const list = loadPending()
  if (!list.length) return
  const batch = list.slice(0, FLUSH_BATCH)
  const ok = await postLiveObserve(batch)
  if (!ok) return
  pending = list.slice(batch.length)
  persist()
}

/** 起播成功（强正）。url 是这条线路的原文，nkey 是归一化台名。 */
export function observePlayOk(input: {
  name: string
  url: string
  src?: string
  line?: number
  lineTotal?: number
  firstFrameMs?: number
}): void {
  const name = (input.name || '').trim()
  const url = (input.url || '').trim()
  const nkey = normChannelName(name)
  if (!url && !nkey) return
  record({
    sig: 'play_ok',
    url,
    nkey,
    chName: name || undefined,
    src: input.src || undefined,
    host: hostOf(url) || undefined,
    line: input.line,
    lineTotal: input.lineTotal,
    firstFrameMs: input.firstFrameMs,
  })
}

/** 起播失败（弱负）。failCode 形如 hls:networkError/... 、video:4 、watchdog。 */
export function observePlayFail(input: {
  name: string
  url: string
  src?: string
  line?: number
  lineTotal?: number
  failCode?: string
}): void {
  const name = (input.name || '').trim()
  const url = (input.url || '').trim()
  const nkey = normChannelName(name)
  if (!url && !nkey) return
  record({
    sig: 'play_fail',
    url,
    nkey,
    chName: name || undefined,
    src: input.src || undefined,
    host: hostOf(url) || undefined,
    line: input.line,
    lineTotal: input.lineTotal,
    failCode: input.failCode || undefined,
  })
}

/** 播放列表拉取成功/失败（源级）。只记真实网络拉取，缓存命中不记。 */
export function observeSrcFetch(input: {
  name: string
  url: string
  ok: boolean
  chCount?: number
  failCode?: string
}): void {
  const url = (input.url || '').trim()
  if (!url) return
  record({
    sig: 'src_fetch',
    url,
    nkey: '',
    chName: (input.name || '').trim() || undefined,
    host: hostOf(url) || undefined,
    ok: input.ok,
    chCount: input.chCount,
    failCode: input.failCode || undefined,
  })
}

/** 只用于测试/清空。 */
export function clearLiveObserve(): void {
  pending = []
  lastPlayOk = {}
  if (saveTimer) {
    window.clearTimeout(saveTimer)
    saveTimer = undefined
  }
  if (flushTimer) {
    window.clearTimeout(flushTimer)
    flushTimer = undefined
  }
  try {
    localStorage.removeItem(KEY)
  } catch {
    /* 忽略 */
  }
}

/** 只用于测试：复位模块级缓存（pending / 去重表 / 定时器）。 */
export function __resetLiveObserveForTest(): void {
  pending = null
  lastPlayOk = {}
  if (saveTimer) {
    window.clearTimeout(saveTimer)
    saveTimer = undefined
  }
  if (flushTimer) {
    window.clearTimeout(flushTimer)
    flushTimer = undefined
  }
}

/** 只用于测试/调试：读当前积压（未上报）的观测。 */
export function readLiveObservePending(): LiveObserveRecord[] {
  return loadPending().slice()
}
