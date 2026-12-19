/**
 * 离线缓存域：本集/整季下载到后端缓存目录、状态轮询、提示条。
 *
 * 从 `views/PlayView.vue` 原样搬出（行为未改）：状态随域走，外部只注入
 * 播放页已有的站点/剧集上下文与取封面回调（重构 playbook §1）。
 */
import { computed, onBeforeUnmount, ref } from 'vue'
import type { Ref } from 'vue'
import { apiBase, fetchPlay } from '@/api'
import { cacheIdFor } from '@/api/library'
import type { PlayResult } from '@/api/types'

export interface OfflineCacheDeps {
  site: string
  vodId: string
  title: string
  epName: Ref<string>
  flag: Ref<string>
  play: Ref<PlayResult | null>
  playlist: Ref<Array<{ name: string; url: string }>>
  isLibraryPlay: Ref<boolean>
  /** 写历史用的封面（详情补回来的优先，否则读本地历史那条） */
  posterPic: () => string
}

export function useOfflineCache(deps: OfflineCacheDeps) {
  const { site, vodId, title, epName, flag, play, playlist, isLibraryPlay } = deps
  const { posterPic } = deps

// ---------------------------------------------------------------- 离线缓存

/** 本集缓存状态：'' 未开始 / 'running' 下载中 / 'done' 已可离线 / 'failed' */
const cacheState = ref<'' | 'running' | 'done' | 'failed'>('')
const cachePercent = ref(0)
const cacheHint = ref('')
let cachePullTimer: number | undefined
let cacheHintTimer: number | undefined

function flashCacheHint(text: string, ms = 6000) {
  cacheHint.value = text
  clearTimeout(cacheHintTimer)
  cacheHintTimer = window.setTimeout(() => (cacheHint.value = ''), ms)
}

/** 进页面时同步一次本集缓存状态，已下好的显示「已缓存」而不是「下载」 */
async function syncCacheState() {
  if (!site || !vodId || !epName.value) return
  const id = cacheIdFor(site, vodId, epName.value)
  try {
    const r = await fetch(`${apiBase()}/api/cache?id=${encodeURIComponent(id)}`)
    if (!r.ok) return
    const j = (await r.json()) as { state?: string; percent?: number }
    if (j.state === 'done') cacheState.value = 'done'
    else if (j.state === 'running') {
      cacheState.value = 'running'
      cachePercent.value = j.percent || 0
      pollCache(id)
    }
  } catch {
    /* 后端不可达就不显示状态，不影响播放 */
  }
}

/** 这一集能不能下载到本机（片库直链、需解析器的源都不能） */
const canDownloadCurrent = computed(() => {
  if (isLibraryPlay.value) return false
  if (!site || !vodId || !epName.value) return false
  const raw = play.value?.url
  const u = typeof raw === 'string' ? raw : ''
  return !!u && /^https?:/i.test(u)
})

/** 能不能批量下载整季：要有多集，且当前线路的地址是可直接抓的 http */
const canDownloadAll = computed(() => {
  if (isLibraryPlay.value) return false
  if (!site || !vodId) return false
  if (playlist.value.length < 2) return false
  const raw = play.value?.url
  const u = typeof raw === 'string' ? raw : ''
  return !!u && /^https?:/i.test(u)
})

/**
 * 下载整季。
 *
 * <p><b>为什么不用当前集的 url 套到每一集</b>：每集的地址都不同（源站给的
 * 是带签名的独立地址），拿当前集的地址批量请求只会下出同一个文件。
 * 所以必须逐集走一次播放接口取地址——这也是为什么这个操作要先确认：
 * 12 集就是 12 次 play 请求。
 */
async function downloadAll() {
  if (!site || !vodId) return
  const eps = playlist.value
  if (!eps.length) return
  cacheHint.value = `正在获取 ${eps.length} 集的地址…`
  const items: Array<{ site: string; vodId: string; ep: string; name: string; url: string }> = []
  for (const ep of eps) {
    try {
      const r = await fetchPlay(site, flag.value, ep.url)
      const u = typeof r.url === 'string' ? r.url : ''
      // 需要解析器的集跳过：解析出的地址通常带时效，存下来很快就失效
      if (!u || !/^https?:/i.test(u)) continue
      items.push({ site: site, vodId, ep: ep.name, name: title || '', url: u })
    } catch {
      /* 单集取不到就跳过，不要把整季拖死 */
    }
  }
  if (!items.length) {
    flashCacheHint('没有可下载的集（可能需要解析器）')
    return
  }
  try {
    const { cacheBatch } = await import('@/api/library')
    const r = await cacheBatch(items)
    flashCacheHint(`已加入 ${r.startedCount} 集到下载队列` + (r.skipped.length ? `，跳过 ${r.skipped.length} 集` : ''), 8000)
    cacheState.value = 'running'
    syncCacheState()
  } catch (e) {
    flashCacheHint(e instanceof Error ? e.message : '批量下载失败')
  }
}

/** 下载本集到后端缓存目录，供断网观看。
 *
 * <p>要的是**当前线路当前的播放地址**：缓存是按 URL 抓分片的，
 * 拿不到 url 就没法下（比如走了解析器、地址是加密串的情况）。
 */
async function downloadCurrent() {
  if (cacheState.value === 'running') return
  const raw = play.value?.url
  const url = typeof raw === 'string' ? raw : ''
  if (!url || !/^https?:/i.test(url)) {
    flashCacheHint('这一集没有可直接下载的地址（需要解析器的源不支持缓存）')
    return
  }
  if (!site || !vodId || !epName.value) return
  cacheState.value = 'running'
  cachePercent.value = 0
  try {
    const { cacheEpisode } = await import('@/api/library')
    const t = await cacheEpisode({
      site: site,
      vodId,
      ep: epName.value,
      name: title || '',
      url,
      /*
       * 展示元数据一并存下：离线时「我的缓存」靠它出海报和片名。
       * 播放页只能拿到历史里记过的封面（详情页会补），拿不到就给空 ——
       * 后端对空值不覆盖已有值，之后从详情页发起缓存时会补上。
       */
      poster: posterPic(),
      // title 可能带"第N集"后缀，聚合时后端会再 stripEpSuffix 一次
      vodName: title || '',
    })
    cachePercent.value = t.percent || 0
    if (t.state === 'done') cacheState.value = 'done'
    else pollCache(t.id)
  } catch (e) {
    cacheState.value = 'failed'
    flashCacheHint(e instanceof Error ? e.message : '下载失败')
  }
}

/** 轮询下载进度。3 秒一次——分片是 4 路并发拉的，更密没意义 */
function pollCache(id: string) {
  clearTimeout(cachePullTimer)
  cachePullTimer = window.setTimeout(async () => {
    try {
      const r = await fetch(`${apiBase()}/api/cache?id=${encodeURIComponent(id)}`)
      if (!r.ok) return
      const j = (await r.json()) as { state?: string; percent?: number; error?: string }
      cachePercent.value = j.percent || 0
      if (j.state === 'done') {
        cacheState.value = 'done'
        cacheHint.value = '已缓存，断网也能看这一集'
      } else if (j.state === 'failed') {
        cacheState.value = 'failed'
        flashCacheHint(j.error || '下载失败')
      } else {
        pollCache(id)
      }
    } catch {
      /* 单次失败继续等 */
      pollCache(id)
    }
  }, 3000)
}


  /* 两个计时器随域收尾；离开播放页后不该再有人改本页的缓存状态 */
  onBeforeUnmount(() => {
    clearTimeout(cachePullTimer)
    clearTimeout(cacheHintTimer)
  })

  return {
    cacheState,
    cachePercent,
    cacheHint,
    canDownloadCurrent,
    canDownloadAll,
    syncCacheState,
    downloadAll,
    downloadCurrent,
  }
}
