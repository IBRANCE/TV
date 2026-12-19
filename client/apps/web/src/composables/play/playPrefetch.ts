/**
 * 下集地址预取域：播过 30 秒后，用同一接口先解析下一集的播放地址。
 *
 * 从 `views/PlayView.vue` 原样搬出（行为未改）。域内状态（已预取集集合、
 * 本集是否已触发）随域走；`maybePrefetchNextDanmaku` 仍留在主文件
 * （tests/danmaku-360-tencent.test.ts 锁着它的 token）。
 */
import type { ComputedRef, Ref } from 'vue'
import { fetchPlay } from '@/api'
import type { PlayResult } from '@/api/types'
import { notePrefetch, prefetchKey, putPlayPrefetch } from '@/utils/playPrefetch'
import { safeDecode } from './common'

export interface PlayPrefetchDeps {
  site: string
  flag: Ref<string>
  playlist: Ref<Array<{ name: string; url: string }>>
  currentIndex: ComputedRef<number>
  isLibraryPlay: ComputedRef<boolean>
  needsParse: (r: PlayResult) => boolean
}

export function usePlayPrefetch(deps: PlayPrefetchDeps) {
  const { site, flag, playlist, currentIndex, isLibraryPlay, needsParse } = deps
/**
 * 已经预取过的集（key = 集名）。
 *
 * <p>去重而不是"每次都拉"：一次 `timeupdate` 有 4 次/秒，不去重会打爆源站。
 */
const prefetchedPlayEp = new Set<string>()
/**
 * 本集是否已经触发过预取。
 *
 * <p>进度心跳 5 秒一次，播过 30 秒后会一直命中 `maybePrefetchNextPlay`。
 * 靠 `prefetchedPlayEp` 去重也能挡住重复请求，但每 5 秒仍会白白走一遍
 * 下标查找和 JSON 键拼接；更重要的是诊断记录会被刷满。
 * 换集时（route 变化）重置。
 */
let prefetchArmed = false
/**
 * 预取提前量（秒）：播过这么久之后才开始预取下一集地址。
 *
 * <p>为什么等一会儿而不是一进页面就取：
 *   · 起播那 10 秒要抢带宽拉首屏分片，再并发一个 play 请求会拖慢起播；
 *   · 用户可能只看一眼就退，太早取等于白打一次源站（有的源有频率限制）。
 * 30 秒足够覆盖"片头广告/片头曲"，也远早于片尾。
 */
const PLAY_PREFETCH_AFTER_SEC = 30

/**
 * 预取下一集的播放地址（**方案 B**：只解析地址，不预拉分片）。
 *
 * <p>为什么不预拉分片：Web 端两个 `<video>` 的 MediaSource 不共享数据，
 * 预拉的分片用不上；而在投影仪（armeabi-v7a）上开第二个解码器正是
 * 踩过的 ART 崩溃路径。真正耗时的是**地址解析**（detail 0.4s + play 1.9s），
 * 分片本身在源站正常时只要 0.2s —— 预取这一步就够把"转圈"变成"直接播"。
 *
 * <p>预取失败静默：真正的加载路径还会照常请求一次，不会因为预取挂了播不了。
 */
async function prefetchNextPlay() {
  const i = currentIndex.value
  if (i < 0) {
    notePrefetch('skip:no-index')
    return
  }
  if (i + 1 >= playlist.value.length) {
    notePrefetch(`skip:last-ep(${i}/${playlist.value.length})`)
    return
  }
  const next = playlist.value[i + 1]
  if (!next?.url) {
    notePrefetch('skip:no-url')
    return
  }
  /*
   * ★ 键里的地址必须与 `load()` 查表时用的形态**完全一致**（2026-11-03 实测踩过）。
   *
   * `load()` 用 `rawId.value`，它是 `safeDecode(route.query.id)` —— 路由会把
   * 地址里的 `%` 解一次，`safeDecode` 再解一次。而 playlist 里的 `next.url`
   * 是**未解码**的原始串。两边直接拼键就永远不相等，预取白做
   * （实测：`hasPlayPrefetch(key)` 恒 false，一次都没命中）。
   * 所以这里也用 safeDecode 归一，与 load() 同源。
   */
  const epUrl = safeDecode(next.url)
  const key = prefetchKey(site, flag.value, epUrl)
  if (prefetchedPlayEp.has(key)) {
    notePrefetch('skip:dup')
    return
  }
  prefetchedPlayEp.add(key)
  notePrefetch(`start:idx=${i + 1}`)
  try {
    // 预取和真实播放走同一个接口，保证拿到的地址形态完全一致
    const r = await fetchPlay(site, flag.value, epUrl)
    if (!r?.url) {
      notePrefetch('fail:empty')
      return
    }
    /*
     * 需要解析的线路不预取解析结果。
     *
     * `parse=1` 的地址要点第三方解析器，那一步可能要 3–10 秒、且很多解析器
     * 有频率限制；预取期间把配额用掉，用户真点下一集时反而可能失败。
     * 这类线路保持"点到时才解析"。
     */
    if (needsParse(r)) {
      notePrefetch('skip:needs-parse')
      return
    }
    putPlayPrefetch(key, { url: r.url, header: r.header, parse: r.parse })
    notePrefetch(`ok:${Array.isArray(r.url) ? 'arr' : 'str'}`)
  } catch (e) {
    notePrefetch(`fail:${(e as Error)?.message?.slice(0, 40) || 'unknown'}`)
  }
}

/** 播到一定进度后触发下集地址预取（每集只触发一次） */
function maybePrefetchNextPlay(pos: number) {
  // 片库没有 /api/{site}/play 可取，下一集地址就是本地文件，不需要预取
  if (isLibraryPlay.value) return
  if (!Number.isFinite(pos) || pos < PLAY_PREFETCH_AFTER_SEC) return
  // 已触发过就不再进（进度心跳 5 秒一次，否则会把诊断记录刷满）
  if (prefetchArmed) return
  prefetchArmed = true
  notePrefetch(`armed@${pos.toFixed(0)}s`)
  void prefetchNextPlay()
}
  /** 换集/换线要重新计"播过 30 秒"（route.fullPath 变化时由主文件调用） */
  function resetPrefetchGuard() {
    prefetchArmed = false
  }

  return { maybePrefetchNextPlay, resetPrefetchGuard }
}
