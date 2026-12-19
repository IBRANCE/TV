<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import VideoPlayer from '@/components/player/VideoPlayer.vue'
import { apiBase } from '@/api'

/**
 * 投屏接收页（B 类）：别人把会话投到本机后，由这个页面播放。
 *
 * <p>为什么单独一页而不是复用 PlayView：投过来的只有"一个地址 + 标题 + 弹幕地址"，
 * 没有站点/剧集表/线路表；塞进 PlayView 会让那些 null 分支扩散到全文件。
 *
 * <p>状态权威在 {@code core.CastReceiver}（接收端），本页只做两件事：
 * 轮询它的 state/position 并跟随，以及每 2s 回报本地进度。
 */
const route = useRoute()
const router = useRouter()
const player = ref<InstanceType<typeof VideoPlayer> | null>(null)

const sessionId = String(route.query.sessionId || '')
const url = String(route.query.url || '')
const title = String(route.query.title || '投屏播放')
const danmakuUrl = String(route.query.danmakuUrl || '')
const startAt = Math.max(0, Number(route.query.position || 0))
/** 首次起播续播位置；切集后归零，避免新一集还按旧位置起播。 */
const resumeAt = ref(startAt)
/** TV 接收时由原生层传入：接收端自己的 loopback 地址 + 令牌（不依赖已配置的后端地址）。 */
const castApi = String(route.query.castApi || '')
const ct = String(route.query.ct || '')

interface CastEpisode {
  name: string
  url: string
  title?: string
  danmakuUrl?: string
  originUrl?: string
}

function parseEpisodes(raw: unknown): CastEpisode[] {
  try {
    const list = JSON.parse(String(raw || '[]'))
    return Array.isArray(list) ? list : []
  } catch {
    return []
  }
}

const episodes = ref<CastEpisode[]>(parseEpisodes(route.query.episodes))
const episodeIndex = ref(
  Math.max(0, Number(route.query.episodeIndex || 0)),
)
const episodeOpen = ref(false)
/** 会话里的原始直链；代理链打不开时做一次兜底尝试。 */
const originUrl = ref('')
/** 兜底后实际使用的地址（可能就是原始直链）。 */
const fallbackUrl = ref('')
/** 原始直链是否已经试过，避免失败后反复横跳。 */
const originTried = ref(false)
/** 接收端后端多次连不上：保留页面给用户重试/退出，不直接踢回首页。 */
const disconnected = ref(false)
originUrl.value = String(route.query.originUrl || '')

function apiRoot() {
  return castApi || apiBase()
}

function apiUrl(path: string, extra = '') {
  const q = [ct ? `ct=${encodeURIComponent(ct)}` : '', extra].filter(Boolean).join('&')
  return `${apiRoot()}${path}${q ? '?' + q : ''}`
}

const err = ref('')
/** 会话来源（名称 · 端类型 · IP），接收页顶部展示 */
const senderLabel = ref('')
/** 浏览器拦了有声自动播放后，改静音起播，提示用户点一下开声音 */
const mutedFallback = ref(false)
let pollTimer: number | undefined
let reportTimer: number | undefined
let seeking = false
let pollFail = 0
/** 本页是否真正起播过（避免第一条 paused 回报把静音兜底刚起的播放按停） */
let everPlayed = false

interface SessionState {
  ok?: boolean
  sessionId?: string
  state?: string
  position?: number
  duration?: number
  msg?: string
  /** 来源：名称 + 端类型 + 远端 IP（接收端按会话记录） */
  sender?: string
  senderKind?: string
  senderHost?: string
  media?: {
    url?: string
    title?: string
    danmakuUrl?: string
    episodes?: CastEpisode[]
    episodeIndex?: number
    originUrl?: string
  }
}

async function fetchSession(): Promise<SessionState | null> {
  try {
    const r = await fetch(apiUrl('/api/cast/session', `id=${encodeURIComponent(sessionId)}`))
    if (!r.ok) return null
    return (await r.json()) as SessionState
  } catch {
    return null
  }
}

/** 来源标签：名称（端类型 · IP）。名称里已含 PC/TV/Web 时不再重复。 */
function describeSender(st: SessionState): string {
  const name = (st.sender || '').trim()
  const kind =
    st.senderKind === 'pc' ? 'PC' : st.senderKind === 'tv' ? 'TV' : st.senderKind === 'web' ? 'Web' : ''
  const host = (st.senderHost || '').trim()
  const extra: string[] = []
  if (kind && !name.toUpperCase().includes(kind.toUpperCase())) extra.push(kind)
  if (host) extra.push(host)
  return `${name || kind || '局域网设备'}${extra.length ? '（' + extra.join(' · ') + '）' : ''}`
}

async function sendCommand(action: string, value?: number) {
  try {
    await fetch(apiUrl('/api/cast/command'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ sessionId, action, value }),
    })
  } catch {
    /* 忽略 */
  }
}

/**
 * 把接收端真实播放状态回报给会话。
 *
 * <p>除了 playing/paused，失败也要报：页面解码失败、URL 过期、ExoPlayer
 * 报错时，发送端不能继续显示"正在播放"并把本机暂停着。
 */
async function sendProgress(
  state: 'playing' | 'paused' | 'failed',
  position: number,
  duration: number,
  msg = '',
) {
  try {
    await fetch(apiUrl('/api/cast/progress'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        sessionId,
        state,
        position: Math.max(0, Math.round(position)),
        duration: Math.max(0, Math.round(duration)),
        msg,
      }),
    })
  } catch {
    /* 忽略 */
  }
}

function onLoaded() {
  if (resumeAt.value > 1) player.value?.seekTo(resumeAt.value)
  resumeAt.value = 0
}

function enableSound() {
  player.value?.unmute?.()
  mutedFallback.value = false
}

/** 当前集；没有剧集清单时退回首投 URL，兜底地址优先。 */
const current = computed<CastEpisode>(() => {
  if (fallbackUrl.value) return { name: title, url: fallbackUrl.value, danmakuUrl }
  const ep = episodes.value[episodeIndex.value]
  if (ep?.url) return ep
  return { name: title, url, danmakuUrl }
})

function playEpisode(i: number) {
  const ep = episodes.value[i]
  if (i < 0 || i >= episodes.value.length || i === episodeIndex.value || !ep?.url) return
  episodeIndex.value = i
  resumeAt.value = 0
  fallbackUrl.value = ''
  originTried.value = false
  err.value = ''
  episodeOpen.value = false
  void sendCommand('select', i)
}

async function poll() {
  const st = await fetchSession()
  if (!st) {
    // 网络抖动/接收端重启：不要立刻退页，连续失败后给重试/退出入口。
    pollFail += 1
    if (pollFail >= 5) disconnected.value = true
    return
  }
  pollFail = 0
  disconnected.value = false
  senderLabel.value = describeSender(st)
  if (st.media?.originUrl) originUrl.value = st.media.originUrl
  if (st.sessionId && st.sessionId !== sessionId) {
    fallbackUrl.value = ''
    originTried.value = false
  }
  if (st.state === 'failed') {
    err.value = st.msg || '播放失败'
  } else if (st.state === 'playing' && err.value) {
    // 播放器后来恢复（换线路/重新缓冲成功）时，把失败遮罩撤掉
    err.value = ''
  }
  if (st.ok === false || st.state === 'idle') {
    /*
     * 被新会话接管（连投/换设备）时，本页手里的 sessionId 已过期，但接收端
     * 会返回**当前**会话。直接退出首页会和新 hash 抢路由——实测：新会话的
     * location.hash 刚写进来，旧页的 replace('/') 随后把它盖掉，接收端停在
     * 首页但会话显示 playing。这里直接跟到新会话。
     */
    if (st.sessionId && st.media?.url) {
      cleanup()
      void router.replace({
        name: 'extPlay',
        query: {
          sessionId: st.sessionId,
          url: st.media.url,
          title: st.media.title || '投屏播放',
          danmakuUrl: st.media.danmakuUrl || '',
          episodes: st.media.episodes ? JSON.stringify(st.media.episodes) : '',
          episodeIndex: String(st.media.episodeIndex ?? 0),
          originUrl: st.media.originUrl || '',
          position: String(st.position || 0),
          castApi,
          ct,
        },
      })
      return
    }
    cleanup()
    void router.replace('/')
    return
  }
  if (Array.isArray(st.media?.episodes) && st.media.episodes.length) {
    episodes.value = st.media.episodes
  }
  if (typeof st.media?.episodeIndex === 'number' && st.media.episodeIndex >= 0) {
    episodeIndex.value = st.media.episodeIndex
  }
  const local = player.value?.getTime?.() ?? 0
  const paused = player.value?.isPaused?.() ?? true
  if (st.state === 'paused' && !paused && everPlayed) player.value?.pause()
  if (st.state === 'playing' && paused) player.value?.play()
  // 遥控 seek：差 3s 以上才跟，避免和我们自己的回报互相拉扯
  if (
    !seeking &&
    typeof st.position === 'number' &&
    Math.abs(st.position - local) > 3
  ) {
    seeking = true
    player.value?.seekTo(st.position)
    window.setTimeout(() => (seeking = false), 1500)
  }
}

async function report() {
  const p = player.value
  if (!p || !sessionId) return
  const paused = p.isPaused?.() ?? true
  const t = p.getTime?.() ?? 0
  /*
   * 起播前不要回报 paused：PC 端自动播放会被策略拦住，静音兜底可能比第一条
   * 回报晚（实测 2s 回报 paused → 接收端把下一轮 poll 当成"遥控暂停"，
   * 静音刚起播就被按停）。只要时间走过 0，就说明真的起播过。
   */
  if (!paused || t > 0) everPlayed = true
  if (paused && !everPlayed) return
  await sendProgress(
    paused ? 'paused' : 'playing',
    t,
    p.getDuration?.() ?? 0,
  )
}

async function exitCast() {
  await sendCommand('stop')
  cleanup()
  void router.replace('/')
}

function cleanup() {
  if (pollTimer) window.clearInterval(pollTimer)
  if (reportTimer) window.clearInterval(reportTimer)
  pollTimer = undefined
  reportTimer = undefined
}

function onError(e: { message?: string }) {
  const currentUrl = fallbackUrl.value || current.value.url
  const origin = current.value.originUrl || originUrl.value
  // 发送端旁路代理临时不可用时，先试一次原始直链；不行再把失败上报。
  if (origin && origin !== currentUrl && !originTried.value) {
    originTried.value = true
    fallbackUrl.value = origin
    err.value = ''
    return
  }
  err.value = e?.message || '播放失败'
  const p = player.value
  void sendProgress(
    'failed',
    p?.getTime?.() ?? 0,
    p?.getDuration?.() ?? 0,
    err.value,
  )
}

function retryPoll() {
  pollFail = 0
  disconnected.value = false
  void poll()
}

/** TV 壳的返回键：接收页上没有"上一层"语义，直接停止投屏并回首页。 */
function handlePageBack(): boolean {
  void exitCast()
  return true
}

/*
 * 语义（回到详情页继续看）。接收页没有上一层，一次 BACK 就该结束投屏。
 * 所以在最外层再包一层：有弹层先让原链关弹层，否则直接 exitCast。
 */
const consumeWin = window as unknown as {
}
let prevConsumeBack: (() => boolean) | null = null
let backDisposed = false

function hasVisibleOverlay(): boolean {
  return false
}

function handleConsumeBack(): boolean {
  if (backDisposed) return false
  if (hasVisibleOverlay()) return prevConsumeBack ? prevConsumeBack() : false
  void exitCast()
  return true
}

onMounted(() => {
  if (!url || !sessionId) {
    void router.replace('/')
    return
  }
  backDisposed = false
  window.dispatchEvent(new Event('meow:tv-pageback'))
  everPlayed = false
  pollTimer = window.setInterval(() => void poll(), 1200)
  reportTimer = window.setInterval(() => void report(), 2000)
  void poll()
})

onBeforeUnmount(() => {
  cleanup()
  backDisposed = true
})
</script>

<template>
  <div class="relative h-screen w-screen overflow-hidden bg-black text-white">
    <VideoPlayer
      v-if="current.url"
      ref="player"
      :src="current.url"
      :danmaku-url="current.danmakuUrl || danmakuUrl"
      :title="current.title || title"
      :auto-play="true"
      :can-cast="false"
      :muted-fallback="true"
      @loaded="onLoaded"
      @autoplay-muted="mutedFallback = true"
      @error="onError"
    />
    <div
      class="absolute left-3 top-3 z-50 flex items-center gap-2 rounded-lg bg-black/70 px-3 py-1.5 text-xs text-white backdrop-blur"
    >
      <span class="max-w-[42vw] truncate">投屏播放 · {{ current.title || title }}</span>
      <span v-if="senderLabel" class="max-w-[22vw] truncate text-white/60">
        来自 {{ senderLabel }}
      </span>
      <template v-if="episodes.length > 1">
        <button
          class="rounded bg-white/10 px-2 py-0.5 hover:bg-white/20 disabled:opacity-30"
          :disabled="episodeIndex <= 0 || !episodes[episodeIndex - 1]?.url"
          @click="playEpisode(episodeIndex - 1)"
        >
          上一集
        </button>
        <button
          class="rounded bg-white/10 px-2 py-0.5 hover:bg-white/20"
          @click="episodeOpen = !episodeOpen"
        >
          选集
        </button>
        <button
          class="rounded bg-white/10 px-2 py-0.5 hover:bg-white/20 disabled:opacity-30"
          :disabled="episodeIndex >= episodes.length - 1 || !episodes[episodeIndex + 1]?.url"
          @click="playEpisode(episodeIndex + 1)"
        >
          下一集
        </button>
      </template>
      <button class="rounded bg-white/10 px-2 py-0.5 hover:bg-white/20" @click="exitCast">
        退出
      </button>
    </div>
    <div
      v-if="disconnected"
      class="absolute left-1/2 top-16 z-50 flex -translate-x-1/2 items-center gap-3 rounded-xl bg-black/85 px-4 py-3 text-xs text-white shadow-2xl backdrop-blur"
    >
      <span>与发送端/会话连接断开</span>
      <button class="rounded bg-white/10 px-2 py-1 hover:bg-white/20" @click="retryPoll">重试</button>
      <button class="rounded bg-white/10 px-2 py-1 hover:bg-white/20" @click="exitCast">退出投屏</button>
    </div>
    <div
      v-if="episodeOpen && episodes.length > 1"
      class="absolute right-3 top-12 z-50 max-h-[60vh] w-64 overflow-y-auto rounded-xl bg-black/85 p-2 backdrop-blur"
      role="dialog"
    >
      <button
        v-for="(ep, i) in episodes"
        :key="ep.url || ep.name"
        :disabled="!ep.url"
        class="mb-1 flex w-full items-center gap-2 rounded-lg px-3 py-2 text-left text-xs hover:bg-white/10 disabled:opacity-30"
        :class="i === episodeIndex ? 'bg-white/15 text-white' : 'text-white/75'"
        @click="playEpisode(i)"
      >
        <span class="flex-1 truncate">{{ ep.name || ep.title || `第 ${i + 1} 集` }}</span>
      </button>
    </div>
    <div
      v-if="mutedFallback"
      class="absolute bottom-24 left-1/2 z-50 flex -translate-x-1/2 items-center gap-3 rounded-xl bg-black/80 px-4 py-2.5 text-xs text-white shadow-2xl backdrop-blur"
    >
      <span>浏览器要求先静音播放</span>
      <button class="rounded bg-white/10 px-2 py-1 hover:bg-white/20" @click="enableSound">
        开启声音
      </button>
    </div>
    <p v-if="err" class="absolute inset-x-0 bottom-6 z-50 text-center text-sm text-hot">
      {{ err }}
    </p>
  </div>
</template>
