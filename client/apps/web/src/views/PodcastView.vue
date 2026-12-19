<script setup lang="ts">
/**
 * 播客资料库（P1 + P2，2026-12-19）。
 *
 * 位置：一级导航「直播」之后。资料库网格、添加 RSS、节目主页、单集列表，
 * 以及常驻播放器（挂在 App.vue，切页不中断）。订阅与进度只存本地 localStorage，
 * Feed 经宿主 /api/podcast/feed 抓取。
 */

import { computed, onMounted, onUnmounted, ref } from 'vue'
import { fetchPodcastFeed, type PodcastFeed, type PodcastEpisode } from '@/api/podcast'
import { confirmDialog } from '@/composables/useConfirm'
import { podcastPlainText, sanitizePodcastHtml } from '@/utils/podcastRichText'
import {
  episodeKey,
  findPodcast,
  getPlayback,
  listPodcasts,
  listProgress,
  playEpisode,
  progressStorageKey,
  removePodcast,
  subscribePodcast,
  type PodcastLibraryItem,
  type PodcastProgress,
} from '@/stores/podcast'

type LibrarySort = 'subscribed' | 'updated' | 'title'
type EpisodeFilter = 'all' | 'unplayed' | 'played'
type EpisodeOrder = 'latest' | 'earliest'

interface ProgressDetail {
  feedUrl: string
  index: number
  key?: string
  position: number
  duration: number
  played: boolean
}

const shows = ref<PodcastLibraryItem[]>([])
const query = ref('')
const sortBy = ref<LibrarySort>('subscribed')
const selectedUrl = ref('')

const epFilter = ref<EpisodeFilter>('all')
const epOrder = ref<EpisodeOrder>('latest')
const filterOptions: ReadonlyArray<readonly [EpisodeFilter, string]> = [
  ['all', '全部'],
  ['unplayed', '未播'],
  ['played', '已播'],
]
const orderOptions: ReadonlyArray<readonly [EpisodeOrder, string]> = [
  ['latest', '最新在前'],
  ['earliest', '最早在前'],
]

/**
 * 播放器上报的实时进度。localStorage 不是响应式来源；
 * 事件 detail 与刚落盘的值一致，直接存下来让继续收听和单集进度条即时刷新。
 */
const liveProgress = ref<ProgressDetail | null>(null)
/** 进度表快照：避免模板每行 JSON.parse 整张表，事件到来时统一刷新 */
const progressMap = ref<Record<string, PodcastProgress>>({})

const showAdd = ref(false)
const rssUrl = ref('')
const loading = ref(false)
const errorMessage = ref('')
const refreshing = ref(false)
const refreshingAll = ref(false)
const refreshDone = ref(0)

/** 本地数据可能被写坏，搜索时字段可能是数字/对象，不能直接调字符串方法 */
function searchText(value: unknown): string {
  if (typeof value === 'string') return value
  if (typeof value === 'number') return String(value)
  return ''
}

// 必须从 shows 里取而不是 findPodcast：localStorage 不是响应式来源，
// 刷新节目后 selectedUrl 没变，computed 不会重算，单集列表会停在旧数据。
const selected = computed(
  () => shows.value.find((item) => item.feedUrl === selectedUrl.value) || null,
)
/** 空描述时不渲染占位块 */
const selectedDescriptionHtml = computed(() =>
  sanitizePodcastHtml(selected.value?.description || ''),
)
const currentPlay = ref(getPlayback())
const filtered = computed(() => {
  const q = query.value.trim().toLowerCase()
  const rows = q
    ? shows.value.filter((x) =>
        [x.title, x.author, podcastPlainText(x.description).replace(/\s+/g, ' ')].some((v) =>
          searchText(v).toLowerCase().includes(q),
        ),
      )
    : shows.value.slice()
  if (sortBy.value === 'updated') {
    return rows.sort((a, b) => (b.refreshedAt || 0) - (a.refreshedAt || 0))
  }
  if (sortBy.value === 'title') {
    return rows.sort((a, b) => (a.title || '').localeCompare(b.title || '', undefined, { sensitivity: 'base' }))
  }
  return rows.sort((a, b) => (b.subscribedAt || 0) - (a.subscribedAt || 0))
})

function isLiveEpisode(live: ProgressDetail, feedUrl: string, index: number, key?: string): boolean {
  if (live.feedUrl !== feedUrl) return false
  if (key && live.key) return live.key === key
  return live.index === index
}

/** 实时进度优先，其次查进度快照；两者形状统一，模板只认一种 */
function progressFor(
  feedUrl: string,
  index: number,
  key?: string,
): ProgressDetail | null {
  const live = liveProgress.value
  if (live && isLiveEpisode(live, feedUrl, index, key)) return live
  const p =
    progressMap.value[progressStorageKey(feedUrl, index, key)] ||
    progressMap.value[progressStorageKey(feedUrl, index)]
  return p ? { feedUrl, index, position: p.position, duration: p.duration, played: p.played } : null
}

/** 单集细进度条宽度；未播完且有时长才返回，null 表示不显示 */
function episodePercent(feedUrl: string, index: number, key?: string): number | null {
  const p = progressFor(feedUrl, index, key)
  if (!p || p.played || p.duration <= 0) return null
  return Math.max(0, Math.min(100, (p.position / p.duration) * 100))
}

/**
 * 单集列表的展示顺序（筛选 + 排序只影响视图）。
 * 每项保留原始 index：播放与进度都以 Feed 原始下标为准，不能跟着筛选错位。
 */
const episodeRows = computed(() => {
  const show = selected.value
  const feedUrl = show?.feedUrl || ''
  const eps = show?.feed?.episodes || []
  let rows = eps.map((ep, index) => ({
    ep,
    index,
    key: episodeKey(ep),
    percent: episodePercent(feedUrl, index, episodeKey(ep)),
    // sanitize 有缓存，但放进 computed 避免模板每帧重复字符串拼接
    descHtml: sanitizePodcastHtml(ep.description),
  }))
  if (epFilter.value !== 'all') {
    const wantPlayed = epFilter.value === 'played'
    rows = rows.filter(
      ({ index, key }) => Boolean(progressFor(feedUrl, index, key)?.played) === wantPlayed,
    )
  }
  // Feed 原顺序就是「最新在前」（RSS 惯例）；「最早」直接反转，不按 pubDate 重排（日期常缺）
  if (epOrder.value === 'earliest') rows.reverse()
  return rows
})

/** 资料库顶部的「继续收听」：当前播放 + 本地进度 */
const continueItem = computed(() => {
  const p = currentPlay.value
  if (!p) return null
  // 同上：依赖 shows 才能在订阅刷新后拿到新元数据
  const show = shows.value.find((item) => item.feedUrl === p.feedUrl)
  if (!show) return null
  const prog = progressFor(p.feedUrl, p.index, p.key)
  const pct = prog && prog.duration > 0 ? Math.min(100, (prog.position / prog.duration) * 100) : 0
  return {
    show,
    playback: p,
    percent: pct,
    image: p.image || show.image,
  }
})

function toast(text: string) {
  window.dispatchEvent(new CustomEvent('meow:toast', { detail: text }))
}

function refreshProgress() {
  progressMap.value = listProgress()
}

function refreshLibrary() {
  shows.value = listPodcasts()
  refreshProgress()
}

function onLibraryChange() {
  refreshLibrary()
}

function onPlayChange() {
  currentPlay.value = getPlayback()
  refreshProgress()
}

function onProgressChange(e: Event) {
  const detail = (e as CustomEvent<ProgressDetail>).detail
  if (!detail) return
  liveProgress.value = detail
  refreshProgress()
}

onMounted(() => {
  refreshLibrary()
  window.addEventListener('meow:podcast-changed', onLibraryChange)
  window.addEventListener('meow:podcast-play', onPlayChange)
  window.addEventListener('meow:podcast-progress', onProgressChange)
})

onUnmounted(() => {
  window.removeEventListener('meow:podcast-changed', onLibraryChange)
  window.removeEventListener('meow:podcast-play', onPlayChange)
  window.removeEventListener('meow:podcast-progress', onProgressChange)
})

function play(ep: PodcastEpisode, index: number) {
  if (!selected.value) return
  playEpisode({
    feedUrl: selected.value.feedUrl,
    index,
    key: episodeKey(ep),
    title: ep.title || `第 ${index + 1} 期`,
    image: ep.image || selected.value.image,
    audio: ep.audio,
  })
  currentPlay.value = getPlayback()
}

/** feedUrl + 主键（旧数据缺失 key 时用音频地址），index 刷新后会漂移 */
function isPlaying(feedUrl: string, ep: PodcastEpisode): boolean {
  const p = currentPlay.value
  if (!p || p.feedUrl !== feedUrl) return false
  if (p.key) return p.key === episodeKey(ep)
  return !!p.audio && p.audio === ep.audio
}

function progressOf(ep: PodcastEpisode, index: number): string {
  if (!selected.value) return ''
  const p = progressFor(selected.value.feedUrl, index, episodeKey(ep))
  if (!p || p.played) return p?.played ? '已播' : ''
  if (p.duration > 0 && p.position > 5) {
    return `已听 ${Math.round((p.position / p.duration) * 100)}%`
  }
  return ''
}

function resume() {
  const p = currentPlay.value
  if (!p) return
  // 同一集重复 playEpisode 不改写 at；播放器会按本地进度续播
  playEpisode({
    feedUrl: p.feedUrl,
    index: p.index,
    key: p.key,
    title: p.title,
    image: p.image,
    audio: p.audio,
  })
}

function openShow(item: PodcastLibraryItem) {
  selectedUrl.value = item.feedUrl
}

function backToLibrary() {
  selectedUrl.value = ''
}

async function addFeed() {
  const url = rssUrl.value.trim()
  if (!url) {
    errorMessage.value = '请输入 RSS 地址'
    return
  }
  loading.value = true
  errorMessage.value = ''
  try {
    const feed = await fetchPodcastFeed(url)
    const normalized = preserveEpisodes(normalizeFeed(feed, url))
    // feedUrl 才是订阅主键，可能和用户输入的地址不同；重复订阅按更新处理
    const existed = !!findPodcast(normalized.feedUrl)
    const item = subscribePodcast(normalized)
    refreshLibrary()
    showAdd.value = false
    rssUrl.value = ''
    selectedUrl.value = item.feedUrl
    toast(existed ? `已更新《${item.title}》` : `已添加《${item.title}》`)
  } catch (e) {
    errorMessage.value = e instanceof Error ? e.message : '添加失败，请检查地址'
  } finally {
    loading.value = false
  }
}

function normalizeFeed(feed: PodcastFeed, fallbackUrl: string): PodcastFeed {
  return {
    ...feed,
    feedUrl: feed.feedUrl || fallbackUrl,
    image: feed.image || { url: '' },
    episodes: Array.isArray(feed.episodes) ? feed.episodes : [],
  }
}

/** 一次残缺响应（episodes 为空）不该把已缓存的单集清掉，元数据照常更新 */
function preserveEpisodes(feed: PodcastFeed): PodcastFeed {
  if (feed.episodes.length) return feed
  const cached = findPodcast(feed.feedUrl)?.feed?.episodes
  if (cached && cached.length) return { ...feed, episodes: cached }
  return feed
}

/** 顺序刷新全部订阅：并发打外部站点容易被限流，订阅数也通常是个位数 */
async function refreshAll() {
  if (refreshingAll.value) return
  const items = listPodcasts()
  if (!items.length) return
  refreshingAll.value = true
  refreshDone.value = 0
  let failed = 0
  for (const item of items) {
    try {
      const feed = await fetchPodcastFeed(item.feedUrl)
      // 刷新期间用户可能已移除这个订阅，不能拿旧快照把它复活
      if (findPodcast(item.feedUrl)) {
        subscribePodcast(preserveEpisodes(normalizeFeed(feed, item.feedUrl)))
      }
    } catch {
      failed++
    }
    refreshDone.value++
  }
  refreshLibrary()
  refreshingAll.value = false
  if (failed) toast(`刷新完成，${failed} 个节目更新失败`)
  else toast('全部节目已更新')
}

async function refreshFeed() {
  const item = selected.value
  if (!item || refreshing.value) return
  refreshing.value = true
  try {
    const feed = await fetchPodcastFeed(item.feedUrl)
    // 刷新期间订阅被移除：直接放弃，别把旧快照写回去
    if (!findPodcast(item.feedUrl)) return
    subscribePodcast(preserveEpisodes(normalizeFeed(feed, item.feedUrl)))
    refreshLibrary()
    toast('节目已更新')
  } catch (e) {
    toast(e instanceof Error ? e.message : '更新失败')
  } finally {
    refreshing.value = false
  }
}

async function unsubscribe() {
  const item = selected.value
  if (!item) return
  const ok = await confirmDialog(`确定从资料库移除《${item.title}》吗？`, {
    title: '移除订阅',
    okText: '移除',
    danger: true,
  })
  if (!ok) return
  removePodcast(item.feedUrl)
  selectedUrl.value = ''
  refreshLibrary()
  toast('已移除节目')
}

function formatDate(value: string): string {
  if (!value) return ''
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return value
  return d.toLocaleDateString()
}

function formatDuration(value: string): string {
  if (!value) return ''
  const parts = value.split(':').map((x) => Number(x))
  if (parts.some((n) => Number.isNaN(n))) return value
  const seconds = parts.reduce((acc, n) => acc * 60 + n, 0)
  const m = Math.floor(seconds / 60)
  const s = seconds % 60
  return `${m}:${String(s).padStart(2, '0')}`
}
</script>

<template>
  <div class="mx-auto max-w-6xl px-4 py-6 sm:px-6">
    <!-- 节目主页 -->
    <template v-if="selected">
      <button
        type="button"
        class="mb-4 inline-flex items-center gap-1.5 rounded-md px-2 py-1 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink"
        @click="backToLibrary"
      >
        <svg class="h-4 w-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
          <path d="M15 18l-6-6 6-6" />
        </svg>
        返回资料库
      </button>

      <header class="mb-6 flex flex-col gap-4 sm:flex-row sm:items-start">
        <img
          v-if="selected.image"
          :src="selected.image"
          :alt="selected.title"
          class="h-28 w-28 shrink-0 rounded-lg object-cover"
        />
        <div v-else class="flex h-28 w-28 shrink-0 items-center justify-center rounded-lg bg-card-hover text-ink-3">
          <svg class="h-10 w-10" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6">
            <path d="M12 3a3 3 0 0 0-3 3v6a3 3 0 0 0 6 0V6a3 3 0 0 0-3-3z" />
            <path d="M5 11a7 7 0 0 0 14 0" />
            <path d="M12 18v3" />
            <path d="M9 21h6" />
          </svg>
        </div>
        <div class="min-w-0 flex-1">
          <h1 class="text-xl font-semibold text-ink sm:text-2xl">{{ selected.title }}</h1>
          <p v-if="selected.author" class="mt-1 text-sm text-ink-3">{{ selected.author }}</p>
          <div
            v-if="selectedDescriptionHtml"
            class="podcast-rich podcast-rich--clamp-3 mt-2 text-sm text-ink-2"
            data-role="show-description"
            v-html="selectedDescriptionHtml"
          />
          <div class="mt-3 flex flex-wrap gap-2">
            <button
              type="button"
              class="rounded-md border border-line px-3 py-1.5 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink disabled:opacity-50"
              :disabled="refreshing"
              @click="refreshFeed"
            >
              {{ refreshing ? '更新中…' : '更新节目' }}
            </button>
            <button
              type="button"
              class="rounded-md border border-line px-3 py-1.5 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink"
              @click="unsubscribe"
            >
              移除订阅
            </button>
            <a
              v-if="selected.siteUrl"
              :href="selected.siteUrl"
              target="_blank"
              rel="noopener noreferrer"
              class="rounded-md border border-line px-3 py-1.5 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink"
            >
              节目网站
            </a>
          </div>
        </div>
      </header>

      <section>
        <h2 class="mb-3 text-lg font-semibold text-ink">
          单集 <span class="text-sm font-normal text-ink-3">{{ selected.feed?.episodes?.length || 0 }} 期</span>
        </h2>
        <div v-if="!selected.feed?.episodes?.length" class="rounded-xl border border-line bg-card p-8 text-center text-sm text-ink-3">
          这个节目还没有可播放的单集。
        </div>
        <template v-else>
          <div class="mb-3 flex flex-wrap items-center gap-2">
            <div class="flex flex-wrap gap-1" role="group" aria-label="单集筛选">
              <button
                v-for="opt in filterOptions"
                :key="opt[0]"
                type="button"
                class="rounded-md border px-3 py-1 text-sm transition"
                :class="epFilter === opt[0]
                  ? 'border-accent bg-accent text-inverse'
                  : 'border-line text-ink-2 hover:bg-card-hover hover:text-ink'"
                :aria-pressed="epFilter === opt[0]"
                @click="epFilter = opt[0]"
              >
                {{ opt[1] }}
              </button>
            </div>
            <div class="flex flex-wrap gap-1" role="group" aria-label="单集排序">
              <button
                v-for="opt in orderOptions"
                :key="opt[0]"
                type="button"
                class="rounded-md border px-3 py-1 text-sm transition"
                :class="epOrder === opt[0]
                  ? 'border-accent bg-accent text-inverse'
                  : 'border-line text-ink-2 hover:bg-card-hover hover:text-ink'"
                :aria-pressed="epOrder === opt[0]"
                @click="epOrder = opt[0]"
              >
                {{ opt[1] }}
              </button>
            </div>
          </div>
          <div v-if="!episodeRows.length" class="rounded-xl border border-line bg-card p-8 text-center text-sm text-ink-3">
            没有符合条件的单集。
          </div>
          <ul v-else class="divide-y divide-line rounded-xl border border-line bg-card">
            <li v-for="row in episodeRows" :key="row.ep.guid || row.ep.audio || row.index" class="flex gap-3 p-4">
              <img
                v-if="row.ep.image"
                :src="row.ep.image"
                :alt="row.ep.title"
                class="h-16 w-16 shrink-0 rounded-md object-cover"
              />
              <div class="min-w-0 flex-1">
                <h3 class="truncate text-sm font-medium text-ink">{{ row.ep.title || '未命名单集' }}</h3>
                <div
                  v-if="row.descHtml"
                  class="podcast-rich podcast-rich--clamp-2 mt-1 text-xs text-ink-3"
                  data-role="episode-description"
                  v-html="row.descHtml"
                />
                <p class="mt-1 text-xs text-ink-3">
                  {{ formatDate(row.ep.pubDate) }}
                  <span v-if="row.ep.duration"> · {{ formatDuration(row.ep.duration) }}</span>
                  <span v-if="progressOf(row.ep, row.index)" class="ml-1 text-accent"> · {{ progressOf(row.ep, row.index) }}</span>
                </p>
                <div
                  v-if="row.percent !== null"
                  class="mt-1.5 h-1 w-full overflow-hidden rounded-full bg-card-hover"
                  data-role="episode-progress"
                >
                  <div class="h-full bg-accent" :style="{ width: `${row.percent}%` }" />
                </div>
              </div>
              <button
                v-if="row.ep.audio"
                type="button"
                class="inline-flex shrink-0 items-center gap-1.5 self-center rounded-full border px-3 py-1.5 text-sm transition"
                :class="isPlaying(selected.feedUrl, row.ep)
                  ? 'border-accent bg-accent text-inverse'
                  : 'border-line text-ink-2 hover:bg-card-hover hover:text-ink'"
                :aria-label="isPlaying(selected.feedUrl, row.ep) ? '正在播放' : '播放单集'"
                @click="play(row.ep, row.index)"
              >
                <svg v-if="isPlaying(selected.feedUrl, row.ep)" class="h-4 w-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true">
                  <path d="M4 10v4M8 6v12M12 9v6M16 5v14M20 10v4" />
                </svg>
                <svg v-else class="ml-0.5 h-4 w-4" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
                  <path d="M8 5v14l11-7z" />
                </svg>
                <span>{{ isPlaying(selected.feedUrl, row.ep) ? '播放中' : '播放' }}</span>
              </button>
            </li>
          </ul>
        </template>
      </section>
    </template>

    <!-- 资料库 -->
    <template v-else>
      <header class="mb-6 flex flex-wrap items-center justify-between gap-3">
        <div>
          <h1 class="text-xl font-semibold text-ink sm:text-2xl">播客</h1>
          <p class="mt-1 text-sm text-ink-3">订阅节目，随时收听。</p>
        </div>
        <div class="flex flex-wrap gap-2">
          <button
            v-if="shows.length"
            type="button"
            class="rounded-md border border-line bg-card px-3 py-1.5 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink disabled:opacity-50"
            :disabled="refreshingAll"
            @click="refreshAll"
          >
            {{ refreshingAll ? `刷新中 ${refreshDone}/${shows.length}` : '刷新全部' }}
          </button>
          <button
            type="button"
            class="rounded-md border border-line bg-card px-3 py-1.5 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink"
            @click="showAdd = true; errorMessage = ''"
          >
            + 添加 RSS
          </button>
        </div>
      </header>

      <!-- 继续收听：有当前播放且仍在资料库里时出现 -->
      <section v-if="continueItem" class="mb-5">
        <h2 class="mb-2 text-sm font-semibold text-ink">继续收听</h2>
        <div class="flex items-center gap-3 rounded-xl border border-line bg-card p-3">
          <button
            type="button"
            class="flex min-w-0 flex-1 items-center gap-3 text-left"
            :aria-label="`打开《${continueItem.show.title}》`"
            @click="openShow(continueItem.show)"
          >
            <img
              v-if="continueItem.image"
              :src="continueItem.image"
              :alt="continueItem.playback.title"
              class="h-14 w-14 shrink-0 rounded-lg object-cover"
            />
            <div v-else class="flex h-14 w-14 shrink-0 items-center justify-center rounded-lg bg-card-hover text-ink-3">
              <svg class="h-7 w-7" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                <path d="M12 3a3 3 0 0 0-3 3v6a3 3 0 0 0 6 0V6a3 3 0 0 0-3-3z" />
                <path d="M5 11a7 7 0 0 0 14 0" />
                <path d="M12 18v3" />
                <path d="M9 21h6" />
              </svg>
            </div>
            <div class="min-w-0 flex-1">
              <div class="truncate text-sm font-medium text-ink">{{ continueItem.playback.title }}</div>
              <div class="truncate text-xs text-ink-3">{{ continueItem.show.title }}</div>
              <div class="mt-1.5 h-1 w-full overflow-hidden rounded-full bg-card-hover">
                <div class="h-full bg-accent" :style="{ width: `${continueItem.percent}%` }" data-role="continue-progress" />
              </div>
            </div>
          </button>
          <button
            type="button"
            class="inline-flex shrink-0 items-center gap-1.5 rounded-full border border-accent bg-accent px-3 py-1.5 text-sm text-inverse transition hover:opacity-90"
            @click="resume"
          >
            <svg class="ml-0.5 h-4 w-4" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
              <path d="M8 5v14l11-7z" />
            </svg>
            <span>继续播放</span>
          </button>
        </div>
      </section>

      <div v-if="shows.length" class="mb-5 flex flex-wrap items-center gap-2">
        <input
          v-model="query"
          type="search"
          placeholder="搜索资料库"
          class="w-full max-w-sm rounded-md border border-line bg-card px-3 py-2 text-sm text-ink outline-none placeholder:text-ink-3 focus:border-accent"
        />
        <select
          v-model="sortBy"
          aria-label="资料库排序"
          class="rounded-md border border-line bg-card px-3 py-2 text-sm text-ink outline-none focus:border-accent"
        >
          <option value="subscribed">最近订阅</option>
          <option value="updated">最近更新</option>
          <option value="title">名称</option>
        </select>
      </div>

      <div v-if="!shows.length" class="rounded-xl border border-line bg-card px-6 py-14 text-center">
        <svg class="mx-auto h-10 w-10 text-ink-3" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
          <path d="M12 3a3 3 0 0 0-3 3v6a3 3 0 0 0 6 0V6a3 3 0 0 0-3-3z" />
          <path d="M5 11a7 7 0 0 0 14 0" />
          <path d="M12 18v3" />
          <path d="M9 21h6" />
        </svg>
        <p class="mt-3 text-sm text-ink-3">资料库还是空的，添加一个 RSS 地址开始收听吧。</p>
        <button
          type="button"
          class="mt-4 rounded-md border border-line bg-card px-4 py-2 text-sm text-ink transition hover:bg-card-hover"
          @click="showAdd = true; errorMessage = ''"
        >
          添加 RSS
        </button>
      </div>

      <div v-else-if="!filtered.length" class="rounded-xl border border-line bg-card p-8 text-center text-sm text-ink-3">
        没有匹配的节目。
      </div>

      <div v-else class="grid grid-cols-2 gap-4 sm:grid-cols-3 lg:grid-cols-4">
        <button
          v-for="item in filtered"
          :key="item.feedUrl"
          type="button"
          class="rounded-xl border border-line bg-card p-3 text-left transition hover:border-accent hover:bg-card-hover"
          @click="openShow(item)"
        >
          <div class="aspect-square w-full overflow-hidden rounded-lg bg-card-hover">
            <img
              v-if="item.image"
              :src="item.image"
              :alt="item.title"
              class="h-full w-full object-cover"
            />
            <div v-else class="flex h-full w-full items-center justify-center text-ink-3">
              <svg class="h-10 w-10" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6">
                <path d="M12 3a3 3 0 0 0-3 3v6a3 3 0 0 0 6 0V6a3 3 0 0 0-3-3z" />
                <path d="M5 11a7 7 0 0 0 14 0" />
                <path d="M12 18v3" />
                <path d="M9 21h6" />
              </svg>
            </div>
          </div>
          <h3 class="mt-2 truncate text-sm font-medium text-ink">{{ item.title }}</h3>
          <p class="mt-0.5 truncate text-xs text-ink-3">{{ item.author || '未知作者' }}</p>
        </button>
      </div>
    </template>

    <!-- 添加 RSS 浮层：Teleport 到 body，避免被 sticky 顶栏压住 -->
    <Teleport to="body">
      <div v-if="showAdd" class="fixed inset-0 z-[140] flex items-center justify-center bg-black/55 p-4" @click.self="showAdd = false">
        <div class="glass-dialog w-full max-w-md rounded-panel border border-line-hover p-5 shadow-2xl" role="dialog" aria-modal="true" aria-label="添加播客 RSS">
          <div class="flex items-center justify-between">
            <h2 class="text-lg font-semibold text-ink">添加 RSS</h2>
            <button
              type="button"
              class="grid h-8 w-8 place-items-center rounded-full text-ink-3 transition hover:bg-card-hover hover:text-ink"
              aria-label="关闭"
              @click="showAdd = false"
            >
              <svg class="h-4 w-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true">
                <path d="M18 6 6 18M6 6l12 12" />
              </svg>
            </button>
          </div>
          <p class="mt-2 text-sm text-ink-3">粘贴播客的 RSS 地址，宿主会抓取并解析节目信息。</p>
          <form class="mt-4" @submit.prevent="addFeed">
            <input
              v-model="rssUrl"
              type="url"
              placeholder="https://example.com/feed.xml"
              class="w-full rounded-md border border-line bg-card px-3 py-2 text-sm text-ink outline-none placeholder:text-ink-3 focus:border-accent"
              :disabled="loading"
            />
            <p v-if="errorMessage" class="mt-2 text-sm text-red-500">{{ errorMessage }}</p>
            <div class="mt-4 flex justify-end gap-2">
              <button
                type="button"
                class="rounded-md border border-line px-3 py-1.5 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink"
                @click="showAdd = false"
              >
                取消
              </button>
              <button
                type="submit"
                class="rounded-md border border-accent bg-accent px-3 py-1.5 text-sm text-inverse transition hover:opacity-90 disabled:opacity-50"
                :disabled="loading"
              >
                {{ loading ? '添加中…' : '添加' }}
              </button>
            </div>
          </form>
        </div>
      </div>
    </Teleport>
  </div>
</template>

<style scoped>
/* v-html 生成的节点拿不到 scoped 属性，必须走 :deep；颜色全部走主题 token 保证明暗可读 */
.podcast-rich {
  --rich-lh: 1.55;
  line-height: var(--rich-lh);
  overflow-wrap: anywhere;
}

/* line-clamp 遇到 v-html 里的块级子节点会失效，用固定行高 + 最大高度截断 */
.podcast-rich--clamp-2 {
  max-height: calc(var(--rich-lh) * 1em * 2);
  overflow: hidden;
}

.podcast-rich--clamp-3 {
  max-height: calc(var(--rich-lh) * 1em * 3);
  overflow: hidden;
}

.podcast-rich :deep(p),
.podcast-rich :deep(div) {
  margin: 0.4em 0;
}

.podcast-rich :deep(p:first-child),
.podcast-rich :deep(div:first-child) {
  margin-top: 0;
}

.podcast-rich :deep(p:last-child),
.podcast-rich :deep(div:last-child) {
  margin-bottom: 0;
}

.podcast-rich :deep(strong),
.podcast-rich :deep(b) {
  font-weight: 600;
}

.podcast-rich :deep(em),
.podcast-rich :deep(i) {
  font-style: italic;
}

.podcast-rich :deep(u) {
  text-decoration: underline;
}

.podcast-rich :deep(s),
.podcast-rich :deep(del) {
  text-decoration: line-through;
}

.podcast-rich :deep(a) {
  color: var(--color-accent);
  text-decoration: underline;
  text-underline-offset: 2px;
}

.podcast-rich :deep(ul),
.podcast-rich :deep(ol) {
  margin: 0.4em 0;
  padding-left: 1.25em;
}

.podcast-rich :deep(ul) {
  list-style: disc;
}

.podcast-rich :deep(ol) {
  list-style: decimal;
}

.podcast-rich :deep(li) {
  margin: 0.15em 0;
}

.podcast-rich :deep(blockquote) {
  margin: 0.5em 0;
  padding-left: 0.7em;
  border-left: 2px solid var(--color-line-hover);
  color: var(--color-ink-2);
}

.podcast-rich :deep(h1),
.podcast-rich :deep(h2),
.podcast-rich :deep(h3),
.podcast-rich :deep(h4),
.podcast-rich :deep(h5),
.podcast-rich :deep(h6) {
  margin: 0.5em 0 0.25em;
  font-weight: 600;
  line-height: 1.35;
  color: var(--color-ink);
}

.podcast-rich :deep(h1) {
  font-size: 1.2em;
}

.podcast-rich :deep(h2) {
  font-size: 1.12em;
}

.podcast-rich :deep(h3) {
  font-size: 1.05em;
}

.podcast-rich :deep(code) {
  padding: 0 0.25em;
  border-radius: 4px;
  background: var(--color-field);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 0.9em;
}

.podcast-rich :deep(pre) {
  margin: 0.5em 0;
  padding: 0.5em 0.6em;
  border-radius: 6px;
  background: var(--color-field);
  overflow-x: auto;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 0.9em;
  line-height: 1.45;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.podcast-rich :deep(pre code) {
  padding: 0;
  background: transparent;
}

.podcast-rich :deep(hr) {
  margin: 0.6em 0;
  border: 0;
  border-top: 1px solid var(--color-line-hover);
}

.podcast-rich :deep(img) {
  display: block;
  max-width: 100%;
  height: auto;
  margin: 0.4em 0;
  border-radius: 6px;
}
</style>
