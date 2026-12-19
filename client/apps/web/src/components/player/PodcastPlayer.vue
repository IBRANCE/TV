<script setup lang="ts">
/**
 * 播客常驻播放器（P2，2026-12-19）。
 *
 * 全局挂在 App.vue，切页不中断音频；mini 条只在播客 Tab 显示（由 App 传 miniVisible），点开进全屏。
 * 用原生 <audio>（不复用 VideoPlayer 的 MSE 栈）——播客是单文件音频，
 * 走视频那套会平白引入线路/弹幕/倍速并发等无关状态。
 *
 * 进度按 (feedUrl, 单集主键) 存本地，index 只作旧数据兜底；睡眠定时是「到点暂停」，不清队列。
 */

import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import PodcastSeekBar from '@/components/player/PodcastSeekBar.vue'
import {
  clearPlayback,
  episodeKey,
  findPodcast,
  getPlayback,
  getProgress,
  getSpeed,
  nextEpisode,
  playableAudioUrl,
  playEpisode,
  saveProgress,
  saveSpeed,
  type PodcastPlayback,
} from '@/stores/podcast'

/** mini 条是否显示；音频元素始终挂载，切走 Tab 只隐藏控件不中断播放 */
const props = withDefaults(defineProps<{ miniVisible?: boolean }>(), { miniVisible: true })

const playback = ref<PodcastPlayback | null>(null)
const audio = ref<HTMLAudioElement | null>(null)
const expanded = ref(false)
const playing = ref(false)
const current = ref(0)
const duration = ref(0)
const speed = ref(getSpeed())
/** 当前睡眠档位（分钟），0 表示关闭；不由剩余时间反推，避免倒计时抖动时档位漂移 */
const sleepMinutes = ref(0)
const sleepUntil = ref(0)
const remaining = ref(0)
const errorText = ref('')
let sleepTimer: number | undefined
/** 上次落盘的播放位置（秒），避免 timeupdate 每 250ms 写一次 localStorage */
let lastSavedAt = 0
/**
 * 睡眠定时刚暂停时，紧随其后的 ended 不能再触发自动续播。
 * 用户重新点播放/换集会清除，避免标记一直悬着误伤后面的正常结束。
 */
let suppressAutoNext = false
/**
 * 启动恢复态：只恢复「上次在听哪一集」与进度，不设 src、不调用 play()。
 * 桌面壳（WebKitGTK）不拦自动播放，应用一启动就出声很突兀；是否播放交还用户，
 * 点播放（或再点同一集）时才走 start() 真正加载。
 */
let restoredPaused = false
/** 恢复态下用户拖动了进度条：先记目标位置，首次播放时应用，避免把 0 写回进度 */
let pendingSeek: number | null = null

/** 订阅库版本号：localStorage 不参与响应式，刷新节目后靠它让 next/prev/show 重算 */
const libraryVersion = ref(0)

const show = computed(() => {
  libraryVersion.value
  return findPodcast(playback.value?.feedUrl || '') || null
})
const next = computed(() => {
  libraryVersion.value
  return playback.value
    ? nextEpisode(playback.value.feedUrl, playback.value.index, playback.value.key)
    : null
})
const prev = computed<PodcastPlayback | null>(() => {
  libraryVersion.value
  const p = playback.value
  if (!p) return null
  const show = findPodcast(p.feedUrl)
  const episodes = show?.feed?.episodes
  if (!Array.isArray(episodes)) return null
  // 刷新后 index 会漂移，先按主键定位当前集
  const found = p.key ? episodes.findIndex((ep) => episodeKey(ep) === p.key) : -1
  const cur = found >= 0 ? found : p.index
  if (cur <= 0) return null
  const index = cur - 1
  const ep = episodes[index]
  if (!ep?.audio) return null
  return {
    feedUrl: p.feedUrl,
    index,
    key: episodeKey(ep),
    title: ep.title || `第 ${index + 1} 期`,
    image: ep.image || show?.image || '',
    audio: ep.audio,
    at: Date.now(),
  }
})
const sleepLabel = computed(() => {
  if (!sleepMinutes.value) return '睡眠定时'
  const sec = Math.max(0, Math.ceil(remaining.value / 1000))
  return `睡眠 ${Math.floor(sec / 60)}:${String(sec % 60).padStart(2, '0')}`
})

function toast(text: string) {
  window.dispatchEvent(new CustomEvent('tv:toast', { detail: text }))
}

/** 当前集主键：优先 playback.key；旧数据先按音频地址匹配，取不到才退回 index */
function keyOf(p: PodcastPlayback): string | undefined {
  if (p.key) return p.key
  const episodes = findPodcast(p.feedUrl)?.feed?.episodes
  if (!Array.isArray(episodes)) return undefined
  const ep =
    (p.audio ? episodes.find((item) => item.audio === p.audio) : undefined) || episodes[p.index]
  return ep ? episodeKey(ep) : undefined
}

function onPlaybackChanged(e: Event) {
  const incoming = (e as CustomEvent<PodcastPlayback | null>).detail
  const previous = playback.value
  playback.value = incoming
  if (incoming) {
    errorText.value = ''
    // 启动恢复态还没加载 src，重复点同一集也必须走 start()，不能再对空音频调 play()
    if (previous && incoming.audio && previous.audio === incoming.audio && !restoredPaused) {
      // 重复点当前集：重设 src 会重载音频、丢播放位置；暂停态才继续播
      const el = audio.value
      if (el?.paused) {
        playAudio(el, () => {
          playing.value = false
          errorText.value = '播放失败，请检查音频地址'
        })
      }
      return
    }
    pendingSeek = null
    void start(incoming)
  } else {
    audio.value?.pause()
    playing.value = false
  }
}

/** jsdom 的 HTMLMediaElement.play() 不返回 Promise，测试里直接解引用会崩 */
function playAudio(el: HTMLAudioElement, onError: () => void) {
  try {
    const result = el.play()
    if (result && typeof result.then === 'function') {
      void result.then(
        () => {
          playing.value = true
        },
        onError,
      )
    } else {
      playing.value = true
    }
  } catch {
    onError()
  }
}

function start(p: PodcastPlayback) {
  const el = audio.value
  if (!el) return
  suppressAutoNext = false
  restoredPaused = false
  el.src = playableAudioUrl(p.audio)
  el.playbackRate = speed.value
  lastSavedAt = 0
  const saved = getProgress(p.feedUrl, p.index, keyOf(p))
  // 恢复态下拖动过进度条时，用户的目标优先于落盘位置
  const resumeAt = pendingSeek ?? saved?.position ?? 0
  pendingSeek = null
  if (resumeAt && resumeAt < (saved?.duration || Infinity) - 5) {
    el.currentTime = resumeAt
  }
  current.value = resumeAt
  duration.value = saved?.duration || 0
  playAudio(el, () => {
    playing.value = false
    errorText.value = '浏览器阻止自动播放，请点播放按钮'
  })
}

/**
 * 启动恢复：只摆好「上次在听哪一集」和本地进度，不加载音频、不播放。
 * 用户点播放后由 togglePlay() → start() 真正设 src 并起播。
 */
function restore(p: PodcastPlayback) {
  const saved = getProgress(p.feedUrl, p.index, keyOf(p))
  const resumeAt = saved?.position && saved.position < (saved.duration || Infinity) - 5
    ? saved.position
    : 0
  restoredPaused = true
  pendingSeek = null
  playing.value = false
  current.value = resumeAt
  duration.value = saved?.duration || 0
}

function togglePlay() {
  const el = audio.value
  if (!el || !playback.value) return
  if (el.paused) {
    // 用户主动恢复播放，睡眠确实已经结束，清掉「抑制自动续播」
    suppressAutoNext = false
    if (restoredPaused) {
      // 启动恢复态还没有 src，先加载再播
      start(playback.value)
      return
    }
    playAudio(el, () => {
      errorText.value = '播放失败，请检查音频地址'
    })
  } else {
    el.pause()
    playing.value = false
  }
}

function seekTo(seconds: number) {
  const el = audio.value
  if (!el) return
  const dur =
    Number.isFinite(el.duration) && el.duration > 0 ? el.duration : duration.value
  if (!dur) return
  const target = Math.max(0, Math.min(dur, seconds))
  if (restoredPaused) {
    // 音频还没加载：记下目标，首次播放时应用。不能走 el.currentTime 后落盘——
    // 元数据未就绪时读回来是 0，会把已存进度覆盖掉。
    pendingSeek = target
    el.currentTime = target
    current.value = target
    const p = playback.value
    if (p) {
      saveProgress(
        p.feedUrl,
        p.index,
        { position: target, duration: dur, played: false, updatedAt: Date.now() },
        keyOf(p),
      )
    }
    return
  }
  el.currentTime = target
  current.value = target
  // 松手即落盘：继续收听/单集进度不用等 5 秒 timeupdate 节流
  lastSavedAt = target
  persistProgress()
}

function seekBy(seconds: number) {
  const el = audio.value
  if (!el || !Number.isFinite(el.duration) || el.duration <= 0) return
  seekTo(el.currentTime + seconds)
}

/** 元数据就绪后时长才可用于拖动进度条；timeupdate 来之前暂停态也能拖 */
function onDurationChange() {
  const el = audio.value
  if (!el) return
  if (Number.isFinite(el.duration) && el.duration > 0) duration.value = el.duration
}

/** 真正开始出声后清掉睡眠抑制标记（用户恢复播放/系统续播都算） */
function onAudioPlay() {
  suppressAutoNext = false
  playing.value = true
}

function onAudioPause() {
  playing.value = false
  const el = audio.value
  // 换源时浏览器也会派发 pause（旧音频/元数据未就绪），此时 duration 是 NaN；
  // 这时落盘会把新集进度写成 0，必须等元数据就绪。
  if (!el || el.readyState === 0 || !Number.isFinite(el.duration) || el.duration <= 0) return
  // timeupdate 每 5 秒才落盘一次；暂停后用户可能直接关应用，这里补一次
  persistProgress()
}

function onTimeUpdate() {
  const el = audio.value
  if (!el) return
  current.value = el.currentTime
  if (el.duration && Number.isFinite(el.duration)) duration.value = el.duration
  // 每 5 秒落盘一次：暂停/关闭虽然也存，但直接关应用时没有这几个钩子。
  // 后退跳转后 currentTime 会小于 lastSavedAt，也要立刻存，否则等它追上来才落盘。
  if (el.currentTime - lastSavedAt >= 5 || el.currentTime < lastSavedAt) {
    lastSavedAt = el.currentTime
    persistProgress()
  }
}

function persistProgress() {
  const p = playback.value
  const el = audio.value
  if (!p || !el) return
  const key = keyOf(p)
  const position = el.currentTime
  // duration 在元数据未就绪时是 NaN / Infinity，直接落盘会污染「继续收听」
  const dur = Number.isFinite(el.duration) ? el.duration : 0
  const played = dur > 0 && position >= dur - 3
  saveProgress(
    p.feedUrl,
    p.index,
    { position, duration: dur, played, updatedAt: Date.now() },
    key,
  )
  // 页面据此刷新「继续收听」；timeupdate 节流期间重复派发无副作用
  window.dispatchEvent(
    new CustomEvent('tv:podcast-progress', {
      detail: { feedUrl: p.feedUrl, index: p.index, key, position, duration: dur, played },
    }),
  )
}

function onEnded() {
  playing.value = false
  persistProgress()
  if (suppressAutoNext) {
    // 睡眠定时暂停与自然结束撞在一起：这次结束不自动续播
    suppressAutoNext = false
    return
  }
  if (next.value) {
    playEpisode(next.value)
    toast('自动播放下一集')
  }
}

function changeSpeed() {
  const steps = [0.75, 1, 1.25, 1.5, 2]
  const idx = steps.indexOf(speed.value)
  speed.value = steps[(idx + 1) % steps.length]
  if (audio.value) audio.value.playbackRate = speed.value
  saveSpeed(speed.value)
}

function clearSleepTimer() {
  if (sleepTimer !== undefined) {
    window.clearInterval(sleepTimer)
    sleepTimer = undefined
  }
}

/** 只有档位 > 0 才建 interval：关闭后不留空转定时器 */
function startSleepTimer() {
  clearSleepTimer()
  if (!sleepMinutes.value) return
  sleepUntil.value = Date.now() + sleepMinutes.value * 60_000
  remaining.value = sleepMinutes.value * 60_000
  sleepTimer = window.setInterval(() => {
    remaining.value = sleepUntil.value - Date.now()
    if (remaining.value > 0) return
    // 到点时音频可能刚好播完，ended 紧随其后；显式标记才能可靠拦一次
    suppressAutoNext = true
    audio.value?.pause()
    playing.value = false
    sleepMinutes.value = 0
    sleepUntil.value = 0
    remaining.value = 0
    clearSleepTimer()
    toast('睡眠定时已暂停播放')
  }, 1000)
}

function cycleSleep() {
  const options = [5, 15, 30, 60, 0]
  const idx = options.indexOf(sleepMinutes.value)
  const minutes = options[(idx + 1) % options.length]
  sleepMinutes.value = minutes
  if (!minutes) {
    clearSleepTimer()
    sleepUntil.value = 0
    remaining.value = 0
    toast('已关闭睡眠定时')
    return
  }
  startSleepTimer()
  toast(`睡眠定时：${minutes} 分钟后暂停`)
}

function playNext() {
  if (next.value) playEpisode(next.value)
}

function playPrev() {
  if (prev.value) playEpisode(prev.value)
}

/** 加载失败后重试：走 start() 重新设 src，顺带按本地进度恢复位置 */
function retryPlayback() {
  if (!playback.value) return
  errorText.value = ''
  start(playback.value)
}

function close() {
  clearPlayback()
  expanded.value = false
}

// -------------------------------------------------------------- 系统媒体控制

/** 有 Media Session 时才接：不支持的环境（老 WebKit / jsdom）静默跳过 */
function updateMediaSession() {
  if (typeof navigator === 'undefined' || !('mediaSession' in navigator)) return
  const ms = navigator.mediaSession
  const p = playback.value
  if (!p) {
    ms.metadata = null
    ms.playbackState = 'none'
    return
  }
  if (typeof MediaMetadata !== 'undefined') {
    ms.metadata = new MediaMetadata({
      title: p.title,
      artist: show.value?.title || '',
      album: show.value?.author || '',
      artwork: p.image ? [{ src: p.image }] : [],
    })
  }
  ms.playbackState = playing.value ? 'playing' : 'paused'
}

function setupMediaSession() {
  if (typeof navigator === 'undefined' || !('mediaSession' in navigator)) return
  const ms = navigator.mediaSession
  // 单个 action 不被支持时 setActionHandler 会抛 NotSupportedError，逐个兜住
  const bind = (action: MediaSessionAction, fn: () => void) => {
    try {
      ms.setActionHandler(action, fn)
    } catch {
      /* 该动作在当前内核不可用 */
    }
  }
  bind('play', () => togglePlay())
  bind('pause', () => togglePlay())
  bind('seekbackward', () => seekBy(-15))
  bind('seekforward', () => seekBy(30))
  bind('nexttrack', () => playNext())
  bind('previoustrack', () => playPrev())
}

/** 卸载时解绑，避免系统媒体键还指向已销毁组件的闭包 */
function teardownMediaSession() {
  if (typeof navigator === 'undefined' || !('mediaSession' in navigator)) return
  const actions: MediaSessionAction[] = [
    'play',
    'pause',
    'seekbackward',
    'seekforward',
    'nexttrack',
    'previoustrack',
  ]
  for (const action of actions) {
    try {
      navigator.mediaSession.setActionHandler(action, null)
    } catch {
      /* 该动作在当前内核不可用 */
    }
  }
}

watch([playback, playing], updateMediaSession)

/** 全局空格 / 左右方向键；焦点在可交互元素上时不抢键（否则会双触发按钮） */
function onKeydown(e: KeyboardEvent) {
  // ESC 是关闭弹层语义，焦点在输入框里也要生效
  if (e.key === 'Escape' && expanded.value) {
    expanded.value = false
    return
  }
  if (!playback.value) return
  if (e.metaKey || e.ctrlKey || e.altKey) return
  // 事件目标是 window / document 时没有 closest，不能用 `t?.closest()` 一略了之
  const t = e.target as HTMLElement | null
  if (t && typeof t.closest === 'function' && t.closest('input, textarea, select, button, a, [contenteditable="true"], [role="slider"]')) {
    return
  }
  if (e.code === 'Space') {
    e.preventDefault()
    togglePlay()
  } else if (e.code === 'ArrowLeft') {
    e.preventDefault()
    seekBy(-15)
  } else if (e.code === 'ArrowRight') {
    e.preventDefault()
    seekBy(30)
  }
}

function formatTime(sec: number): string {
  if (!Number.isFinite(sec) || sec < 0) return '0:00'
  const m = Math.floor(sec / 60)
  const s = Math.floor(sec % 60)
  return `${m}:${String(s).padStart(2, '0')}`
}

function onLibraryChanged() {
  libraryVersion.value++
}

onMounted(() => {
  window.addEventListener('tv:podcast-play', onPlaybackChanged)
  window.addEventListener('tv:podcast-changed', onLibraryChanged)
  window.addEventListener('keydown', onKeydown)
  setupMediaSession()
  playback.value = getPlayback()
  // 启动恢复只摆在「上次在听」，不自动播放（桌面端没有被浏览器拦自动播放）
  if (playback.value) restore(playback.value)
})

onBeforeUnmount(() => {
  window.removeEventListener('tv:podcast-play', onPlaybackChanged)
  window.removeEventListener('tv:podcast-changed', onLibraryChanged)
  window.removeEventListener('keydown', onKeydown)
  teardownMediaSession()
  clearSleepTimer()
  // 恢复态没有加载音频，currentTime 读到的 0 会把已存进度覆盖掉
  if (!restoredPaused) persistProgress()
})
</script>

<template>
  <Teleport to="body">
    <!-- mini 条：有当前播放且位于播客 Tab 时才出现；全屏展开时让位 -->
    <div
      v-if="playback && !expanded && props.miniVisible"
      class="fixed inset-x-0 bottom-0 z-[280] border-t border-line backdrop-blur-md"
      :style="{ background: 'var(--color-elevated)' }"
      role="region"
      aria-label="播客播放器"
    >
      <!-- 细进度条贴顶：同时是拖动/点击 seek 的滑块，命中区比可见线高 -->
      <PodcastSeekBar compact :current="current" :duration="duration" @seek="seekTo" />
      <div class="mx-auto flex max-w-6xl items-center gap-2 px-3 py-2 sm:gap-3 sm:px-4">
        <img
          v-if="playback.image"
          :src="playback.image"
          :alt="playback.title"
          class="h-10 w-10 shrink-0 rounded object-cover"
        />
        <div class="min-w-0 flex-1">
          <div class="truncate text-sm text-ink">{{ playback.title }}</div>
          <div class="truncate text-xs text-ink-3">{{ show?.title || '播客' }}</div>
        </div>
        <button
          type="button"
          class="grid h-9 w-9 shrink-0 place-items-center rounded-full text-ink-2 transition hover:bg-card-hover hover:text-ink disabled:opacity-40"
          aria-label="后退 15 秒"
          :disabled="!playback"
          @click="seekBy(-15)"
        >
          <svg class="h-7 w-7" viewBox="0 0 32 32" fill="currentColor" aria-hidden="true">
            <path d="M16 6.67V1.33l-6.67 6.67L16 14.67V9.33c4.41 0 8 3.59 8 8s-3.59 8-8 8-8-3.59-8-8H5.33c0 5.89 4.77 10.67 10.67 10.67s10.67-4.77 10.67-10.67S21.33 6.67 16 6.67z" />
            <text x="16" y="20.6" text-anchor="middle" font-size="9" font-weight="700" fill="currentColor">15</text>
          </svg>
        </button>
        <button
          type="button"
          class="grid h-9 w-9 shrink-0 place-items-center rounded-full text-ink transition hover:bg-card-hover"
          :aria-label="playing ? '暂停' : '播放'"
          @click="togglePlay"
        >
          <svg v-if="playing" class="h-5 w-5" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
            <path d="M6 4h4v16H6zM14 4h4v16h-4z" />
          </svg>
          <svg v-else class="ml-0.5 h-5 w-5" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
            <path d="M8 5v14l11-7z" />
          </svg>
        </button>
        <button
          type="button"
          class="grid h-9 w-9 shrink-0 place-items-center rounded-full text-ink-2 transition hover:bg-card-hover hover:text-ink disabled:opacity-40"
          aria-label="前进 30 秒"
          :disabled="!playback"
          @click="seekBy(30)"
        >
          <svg class="h-7 w-7" viewBox="0 0 32 32" fill="currentColor" aria-hidden="true">
            <path d="M16 6.67V1.33l6.67 6.67L16 14.67V9.33c-4.41 0-8 3.59-8 8s3.59 8 8 8 8-3.59 8-8h2.67c0 5.89-4.77 10.67-10.67 10.67s-10.67-4.77-10.67-10.67S10.1 6.67 16 6.67z" />
            <text x="16" y="20.6" text-anchor="middle" font-size="9" font-weight="700" fill="currentColor">30</text>
          </svg>
        </button>
        <button
          type="button"
          class="grid h-9 w-9 shrink-0 place-items-center rounded-full text-ink-2 transition hover:bg-card-hover hover:text-ink"
          aria-label="展开播放器"
          @click="expanded = true"
        >
          <svg class="h-5 w-5" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
            <path d="M15 3h6v6M9 21H3v-6M21 3l-7 7M3 21l7-7" />
          </svg>
        </button>
        <button
          type="button"
          class="grid h-9 w-9 shrink-0 place-items-center rounded-full text-ink-3 transition hover:bg-card-hover hover:text-ink"
          aria-label="关闭播放器"
          @click="close"
        >
          <svg class="h-5 w-5" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true">
            <path d="M18 6 6 18M6 6l12 12" />
          </svg>
        </button>
      </div>
    </div>

    <!-- 全屏播放器 -->
    <div
      v-if="playback && expanded"
      class="fixed inset-0 z-[290] flex flex-col overflow-y-auto"
      :style="{ background: 'var(--color-base)' }"
      role="dialog"
      aria-modal="true"
      aria-label="播客全屏播放器"
    >
      <div class="mx-auto flex w-full max-w-2xl flex-1 flex-col px-5 py-4">
        <div class="flex items-center justify-between">
          <button
            type="button"
            class="inline-flex items-center gap-1 rounded-md px-2 py-1 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink"
            aria-label="收起播放器"
            @click="expanded = false"
          >
            <svg class="h-4 w-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <path d="m6 9 6 6 6-6" />
            </svg>
            收起
          </button>
          <span class="text-sm text-ink-3">{{ show?.title || '正在播放' }}</span>
          <button
            type="button"
            class="grid h-9 w-9 place-items-center rounded-full text-ink-3 transition hover:bg-card-hover hover:text-ink"
            aria-label="关闭播放器"
            @click="close"
          >
            <svg class="h-4 w-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true">
              <path d="M18 6 6 18M6 6l12 12" />
            </svg>
          </button>
        </div>

        <img
          v-if="playback.image"
          :src="playback.image"
          :alt="playback.title"
          class="mx-auto mt-4 h-56 w-56 rounded-xl object-cover shadow-2xl sm:h-72 sm:w-72"
        />
        <div v-else class="mx-auto mt-4 flex h-56 w-56 items-center justify-center rounded-xl bg-card text-ink-3 sm:h-72 sm:w-72">
          <svg class="h-16 w-16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
            <path d="M12 3a3 3 0 0 0-3 3v6a3 3 0 0 0 6 0V6a3 3 0 0 0-3-3z" />
            <path d="M5 11a7 7 0 0 0 14 0" />
            <path d="M12 18v3" />
            <path d="M9 21h6" />
          </svg>
        </div>

        <h2 class="mt-5 text-center text-xl font-semibold text-ink">{{ playback.title }}</h2>
        <div v-if="errorText" class="mt-2 flex items-center justify-center gap-3 text-sm">
          <span class="text-red-500">{{ errorText }}</span>
          <button
            type="button"
            class="rounded-md border border-line px-2 py-1 text-ink-2 transition hover:bg-card-hover hover:text-ink"
            aria-label="重试播放"
            @click="retryPlayback"
          >
            重试
          </button>
        </div>

        <div class="mt-4">
          <PodcastSeekBar :current="current" :duration="duration" @seek="seekTo" />
          <div class="mt-1 flex justify-between font-mono text-xs text-ink-3">
            <span>{{ formatTime(current) }}</span>
            <span>{{ formatTime(duration) }}</span>
          </div>
        </div>

        <div class="mt-4 flex items-center justify-center gap-2 sm:gap-4">
          <button
            type="button"
            class="grid h-11 w-11 shrink-0 place-items-center rounded-full border border-line text-ink-2 transition hover:bg-card-hover hover:text-ink disabled:opacity-40 sm:h-12 sm:w-12"
            aria-label="上一集"
            :disabled="!prev"
            @click="playPrev"
          >
            <svg class="h-5 w-5" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
              <path d="M7 5h2v14H7zM19 5v14L9 12z" />
            </svg>
          </button>
          <button
            type="button"
            class="grid h-11 w-11 shrink-0 place-items-center rounded-full border border-line text-ink-2 transition hover:bg-card-hover hover:text-ink sm:h-12 sm:w-12"
            aria-label="后退 15 秒"
            @click="seekBy(-15)"
          >
            <svg class="h-7 w-7 sm:h-8 sm:w-8" viewBox="0 0 32 32" fill="currentColor" aria-hidden="true">
              <path d="M16 6.67V1.33l-6.67 6.67L16 14.67V9.33c4.41 0 8 3.59 8 8s-3.59 8-8 8-8-3.59-8-8H5.33c0 5.89 4.77 10.67 10.67 10.67s10.67-4.77 10.67-10.67S21.33 6.67 16 6.67z" />
              <text x="16" y="20.6" text-anchor="middle" font-size="9" font-weight="700" fill="currentColor">15</text>
            </svg>
          </button>
          <button
            type="button"
            class="grid h-14 w-14 shrink-0 place-items-center rounded-full bg-accent text-inverse transition hover:opacity-90 sm:h-16 sm:w-16"
            :aria-label="playing ? '暂停' : '播放'"
            @click="togglePlay"
          >
            <svg v-if="playing" class="h-6 w-6 sm:h-7 sm:w-7" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
              <path d="M6 4h4v16H6zM14 4h4v16h-4z" />
            </svg>
            <svg v-else class="ml-0.5 h-6 w-6 sm:ml-1 sm:h-7 sm:w-7" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
              <path d="M8 5v14l11-7z" />
            </svg>
          </button>
          <button
            type="button"
            class="grid h-11 w-11 shrink-0 place-items-center rounded-full border border-line text-ink-2 transition hover:bg-card-hover hover:text-ink sm:h-12 sm:w-12"
            aria-label="前进 30 秒"
            @click="seekBy(30)"
          >
            <svg class="h-7 w-7 sm:h-8 sm:w-8" viewBox="0 0 32 32" fill="currentColor" aria-hidden="true">
              <path d="M16 6.67V1.33l6.67 6.67L16 14.67V9.33c-4.41 0-8 3.59-8 8s3.59 8 8 8 8-3.59 8-8h2.67c0 5.89-4.77 10.67-10.67 10.67s-10.67-4.77-10.67-10.67S10.1 6.67 16 6.67z" />
              <text x="16" y="20.6" text-anchor="middle" font-size="9" font-weight="700" fill="currentColor">30</text>
            </svg>
          </button>
          <button
            type="button"
            class="grid h-11 w-11 shrink-0 place-items-center rounded-full border border-line text-ink-2 transition hover:bg-card-hover hover:text-ink disabled:opacity-40 sm:h-12 sm:w-12"
            aria-label="下一集"
            :disabled="!next"
            @click="playNext"
          >
            <svg class="h-5 w-5" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
              <path d="M15 5h2v14h-2zM5 5v14l10-7z" />
            </svg>
          </button>
        </div>

        <div class="mt-4 flex flex-wrap items-center justify-center gap-2">
          <button
            type="button"
            class="rounded-md border border-line px-3 py-1.5 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink"
            aria-label="播放倍速"
            @click="changeSpeed"
          >
            {{ speed }}×
          </button>
          <button
            type="button"
            class="rounded-md border border-line px-3 py-1.5 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink"
            @click="cycleSleep"
          >
            {{ sleepLabel }}
          </button>
        </div>

        <div v-if="next" class="mt-6 rounded-lg border border-line bg-card p-3">
          <div class="text-xs text-ink-3">接下来播放</div>
          <div class="mt-1 truncate text-sm text-ink">{{ next.title }}</div>
        </div>
      </div>
    </div>

    <!-- 真正的音频元素：mini / 全屏共用，切页不会重建 -->
    <audio
      ref="audio"
      preload="metadata"
      @timeupdate="onTimeUpdate"
      @loadedmetadata="onDurationChange"
      @durationchange="onDurationChange"
      @ended="onEnded"
      @pause="onAudioPause"
      @play="onAudioPlay"
      @error="errorText = '音频加载失败'"
    />
  </Teleport>
</template>
