<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import VideoPlayer from '@/components/player/VideoPlayer.vue'
import CastPanel from '@/components/play/CastPanel.vue'
import CastRemote from '@/components/play/CastRemote.vue'
import ImageListReader from '@/components/play/ImageListReader.vue'
import ParseRequiredState from '@/components/play/ParseRequiredState.vue'
import PlayErrorState from '@/components/play/PlayErrorState.vue'
import PlayToastBar from '@/components/play/PlayToastBar.vue'
import EpisodeCountdown from '@/components/play/EpisodeCountdown.vue'
import SilentHintBar from '@/components/play/SilentHintBar.vue'
import { pickVodName } from '@/utils/introText'
import { isDesktopShell } from '@/compat/shell'
import { mseSeekSupported } from '@/compat/mediaEngine'
import {
  apiBase,
  fetchDetail,
  fetchParse,
  fetchPlay,
  fetchPolicy,
  parsePlayLines,
  prefetchDanmaku,
  probeLine,
  proxyDanmaku,
  proxyStream,
} from '@/api'
import {
  cacheIdFor,
  cachedPlaylist,
  cancelTranscode,
  isStrmFile,
  libraryStream,
  peekMediaProbe,
  resolveLibraryStrm,
} from '@/api/library'
import {
  firstPlayUrl,
  friendlyPlayError,
  imagesFrom,
  skipWindowFrom,
  startAtFrom,
  subTracksFrom,
} from '@/api/playExtras'
import { isHi10p, webCanDecodeVideo } from '@/utils/playRoute'
import type { MediaProbeResult } from '@/api/library'
import { activeTrace, addSpan, beginTrace, endTrace, hash8, lastFailHint } from '@/trace'
import type { PlayErrorKind } from '@/utils/playError'
import type { PlayResult } from '@/api/types'
import { getPrefs } from '@/stores/prefs'
import { getLinePref } from '@/stores/linePref'
import { lineBudget, noteLineFail, noteLineOk, sortLinesByHealth } from '@/stores/lineHealth'
import {
  clearProgress,
  episodeNumber,
  findHistoryByTitle,
  getProgress,
  pushHistory,
  saveProgress,
} from '@/stores/history'
import {
  consumeNewEpisodes,
  markSeen,
  sessionNewEpisodes,
  type NewEpisodesRange,
} from '@/stores/favUpdates'
import { useAppStore } from '@/stores/app'
import { addWatchTime } from '@/stores/watchStats'
import {
  notePrefetch,
  notePrefetchProgress,
  prefetchDiag,
  prefetchKey,
  takePlayPrefetch,
} from '@/utils/playPrefetch'
import { useSiteName } from '@/composables/useSiteName'
import { useCast } from '@/composables/play/castState'
import { dbg, FAILED_LINES_KEY, fmtSec, safeDecode } from '@/composables/play/common'
import { useLineSwitch } from '@/composables/play/lineSwitch'
import { useOfflineCache } from '@/composables/play/offlineCache'
import { usePlayActions } from '@/composables/play/actions'
import { useDiagnosis } from '@/composables/play/diagnosis'
import { usePlayerEvents } from '@/composables/play/playerEvents'
import { useCountdown } from '@/composables/play/countdown'
import { createPlayTx } from '@/composables/play/tx'
import { useTranscode } from '@/composables/play/transcode'
import { useAudioRoute } from '@/composables/play/audioRoute'
import { useLibraryPlay } from '@/composables/play/libraryPlay'
import { usePlayPrefetch } from '@/composables/play/playPrefetch'
import { browserParsePage } from '@/composables/play/browserParse'
import {
  chooseMpvUrl,
  headerObject,
  mpvAvailable,
  mpvClose,
  mpvErrorMessage,
  mpvOpen,
  mpvStatus,
  absoluteMediaUrl,
} from '@/api/mpv'
import { remuxStatus, startRemux } from '@/api/remux'

/** 跨域可变盒子（字段、初始化值与理由见 composables/play/tx.ts 的 createPlayTx）。 */
const tx = createPlayTx()

/** 片库文件编码探测结果（后端 ffprobe + 内存缓存）；null = 未探测/老后端 */
const mediaProbe = ref<MediaProbeResult | null>(null)

/** 播放器上报的累计观看秒数（每集从 0 重计），用于取增量 */
let lastWatched = 0

const route = useRoute()
const router = useRouter()
const store = useAppStore()
/**
 * 站点 key → 当前站点表里的中文名（历史写盘用）。
 *
 * ★ 不能用 `store.currentSite?.name`：那是首页当前选中的源。从搜索/换源
 *   进来的播放会被写成本地首页源（如豆瓣索引）的名字；等该源以后从配置里
 *   消失，历史页按 key 查不到站点表，就会 fallback 显示这个错名。
 */
const siteNameOf = useSiteName()

const site = route.params.site as string
/**
 * 片库直链模式：地址由片库页放在 query 里。
 *
 * **必须绕开 fetchPlay 与 proxyStream**——片库没有 spider 的 play 契约；
 * 而 proxyStream 那条端点用 isSafeMediaUrl 校验、目标是"任意 URL"，
 * 片库流是独立端点 `/api/library/stream`（只认配置里的库 + 相对路径）。
 *
 * ★ 必须是 computed，不能是 `const x = route.query.direct`（2026-11-02 修）。
 *   App.vue 的 key 是 `route.path`，而片库播放页的 path 恒为
 *   `/play/__library__` —— 在片库页连点两集时组件**不会重建**，
 *   读一次的快照会一直指着上一集，表现是"点了 B 还在播 A"。
 */
const libraryDirect = computed(() => (route.query.direct as string) || '')
const isLibraryPlay = computed(() => !!libraryDirect.value)
/** TEMP 诊断（localStorage tv.debug=1 打开）：记录分配层关键决策。定案后删。 */
// 实现与各子域共用一份（composables/play/common.ts）。
/**
 * 片库播放的原始坐标（lib id + 相对路径）。
 *
 * <p>转码兜底要用它们而不是流地址：流地址在 TV 本地网关上是回环地址
 * （SSRF 防线会拒），而 SMB 里的文件 ffmpeg 也读不到，只能让后端
 * 按配置自己取。
 */
const libraryLib = computed(() => (route.query.library as string) || '')
const libraryFile = computed(() => (route.query.file as string) || '')
const flag = ref((route.query.flag as string) || '')
/**
 * 剧集 id。
 *
 * 源站经常把整条 URL 塞进 id（含 ? & |），详情页做了 encodeURIComponent
 * 以避免 query 被截断；vue-router 读取时只解一层，所以这里再解一次兜底，
 * 对没编码过的普通 id 是无害的。
 */
const rawId = ref(safeDecode((route.query.id as string) || ''))
/**
 * 剧名。
 *
 * <p>兜底洗一次 `pickVodName`（2026-11-27）：DetailView 已经在入口洗过一遍，
 * 但**旧历史记录 / 收藏**里存的是当时的 `vod_name`，可能是
 * `id$$$片名$$$海报$$$备注` 的打包串。这个值同时用于顶栏显示和弹幕接口的
 * `name` 参数，不洗就会「标题显示一串 id、弹幕永远搜不到」。
 */
const title = pickVodName(route.query.name as string)
/** 年份：详情页透传，仅供弹幕后端挑候选（同名不同年的剧） */
const titleYear = (route.query.year as string) || ''
const epName = ref((route.query.ep as string) || '')
/** 影片 id：从历史页直达播放时没有 list，靠它把剧集表补回来 */
const vodId = (route.query.vod as string) || ''
/**
 * 当前线路的看门狗预算（#16）：未验证线路用短预算，死链更快跳走。
 * 用 ref 而不是 computed —— 线路健康存在 localStorage，不是响应式数据；
 * 成功/失败时手动刷新。
 */
const lineWatch = ref(lineBudget(site, flag.value))
/** 本集是否已经给这条线路记过一次成功（每次换集/换线重置） */
let lineOkNoted = false
function refreshLineWatch() {
  lineWatch.value = lineBudget(site, flag.value)
}

/** 同线路的剧集列表，由详情页带过来（JSON），用于自动连播 */
const playlist = ref<Array<{ name: string; url: string }>>(
  parsePlaylist(route.query.list as string | undefined),
)

/** 所有线路（含剧集），用于播放页内直接换源 */
const lines = ref<Array<{ name: string; episodes: Array<{ name: string; url: string }> }>>([])
/** 补剧集表时记录当前线路的剧集，切线路后要替换 playlist */
let linesLoaded = false

function parsePlaylist(raw?: string): Array<{ name: string; url: string }> {
  if (!raw) return []
  try {
    const arr = JSON.parse(raw)
    if (!Array.isArray(arr)) return []
    return arr
      .filter((x) => x && typeof x.url === 'string')
      .map((x) => ({ name: String(x.name ?? ''), url: safeDecode(x.url) }))
  } catch {
    return []
  }
}

const play = ref<PlayResult | null>(null)
const loading = ref(true)
const error = ref('')
/**
 * 错误来源。
 *  - fetch：根本没拿到播放地址（可能是 parse=1 / 线路挂了）
 *  - play：拿到了地址但播不出来（解码失败 / CDN 拒绝）
 *
 * 两者给用户的提示不一样，混在一起会误导（实测踩过：
 * 解码失败却提示"部分源需要解析器"）。
 */
const errorSource = ref<'fetch' | 'play'>('fetch')
const isFetchError = computed(() => errorSource.value === 'fetch')

/** 正在自动换源时的提示文案 */
const autoRetryHint = ref('')

/*
 * 两级错误，错误页分两行显示：
 *   playError —— 播放器/源站给的原始原因（用户最该看到的）
 *   hopError  —— 我们这一跳失败的原因（转码没起来、代理 502…）
 *
 * 原来只有一个 error 字段，转码失败会把它覆盖成"找不到 ffmpeg"，
 * 用户看到一个跟影片无关的报错，永远不知道真实原因是网络抖动。
 */
const playError = ref('')
const hopError = ref('')
/**
 * 最近一次播放失败的类别（诊断用）。
 *
 * ★ 2026-11-27：`runDiagnosis` 原来把 `watchdogFired` 写成
 *   `!!error && errorSource==='play'` —— 任何播放失败都被当成"起播看门狗到期"，
 *   于是「后端没有 ffmpeg」也被判成 NETWORK_TIMEOUT（high），建议用户"换线路"。
 *   只有播放器真的报 timeout / stall 才算看门狗到期。
 */
const lastPlayKind = ref<PlayErrorKind | ''>('')

/**
 * 拿到地址但播不出来，且所有线路都试过了。
 *
 * <p>T4 重定义（2026-12-05）：不再"数线路总数"，而是看**本轮线路清单**——
 * 妈祖案例里量子线起播成功后这句"均失败"还挂着，就是旧定义只看
 * `lines.length > 1` 造成的。现在：有失败的线路、且没有可换的候选，
 * 才算"全都失败了"。
 */
const allLinesFailed = computed(
  () =>
    errorSource.value === 'play' &&
    lineAttempts.value.length > 0 &&
    !nextLineCandidate.value,
)

const prefs = getPrefs()
const player = ref<InstanceType<typeof VideoPlayer>>()

/** 加载态文案：解析比普通取地址慢，需要告诉用户现在在干什么 */
const loadingText = ref('正在获取播放地址…')
/** token 过期换新地址后续播的位置（秒）；播放器应用后清零 */
const refreshSeekAt = ref(0)

/** 本次成功解析的解析器名（来自 /api/parse 的 from） */
const parseFrom = ref('')

/** 续播提示 */
const resumeTip = ref<{ at: number; label?: string } | null>(null)
let resumeApplied = false

/**
 * 进度回调是否可以落盘。
 *
 * <p><b>为什么需要这个门禁</b>（2026-11-03 实测：切集后直接跳到 36 分钟）：
 * 切集是「先 flush 旧进度 → router.replace → load() 换地址」三步，
 * 而播放器的 `props.src` 监听会在地址变化时**再补发一次 flushProgress**，
 * 那次携带的是**旧片**的 `currentTime`，但 PlayView 的 `rawId`/`epName`
 * 此时已经换成新集 —— 于是历史里被写成「新集 + 旧集的位置」，
 * 新片 `loaded` 之后 `getProgress` 命中，一开场就 seek 到旧集看了多久的位置
 * （实测第 4 集看到 36:34 点下一集，第 5 集直接从 36:34 开播）。
 *
 * <p>窗口期 = 路由变化 → 新片 `loaded`。这期间旧片的位置已经在
 * `switchEpisode` / `switchLine` 里显式 flush 过了，这里丢掉不会丢数据。
 */
let progressArmed = false

/**
 * 播放地址（走后端代理，解决 Referer/CORS）。
 *
 * 注意：不是所有 source 都返回可直链的 http 地址。实测有源返回
 * `Ksvideo-xxxx` 这类内部加密串，需要平台自己的解析器，
 * 这种情况必须明确提示而不是静默留空（否则页面一片黑，看不出原因）。
 */
/** 这一集是从本地缓存播的（顶栏/提示条据此显示「离线播放」） */
const offlinePlay = ref(false)
/**
 * 片库播放已经放弃直连（预判容器不支持，或直连真的报错了）。
 * 为真时 playableSrc 取 play.value.url（转码产物），不再回落到 query.direct。
 */
const libraryNoDirect = ref(false)
/**
 * `.strm` 直链解析结果（#6）。非空时这一集按**在线播放**处理：
 * playableSrc 包代理、失败走 tryTranscode（不是片库 ffprobe 转码）。
 */
const libraryStrmUrl = ref('')

// ---------------------------------------------------------------- 域装配
// 转码编排 / 音频路由 / 下集地址预取三域。两个域互相要对方的入口（转码要
// 能力探测与静音提示，音频路由要起转入口，自愈重试要播放器事件的 onHighDrop），
// 构造期用惰性闭包打破循环 —— 全部是用户操作/事件触发时才调用，没有初始化窗口。
const audioRoute = useAudioRoute({
  tx,
  play,
  loading,
  error,
  playError,
  hopError,
  mediaProbe,
  isLibraryPlay,
  libraryLib,
  libraryFile,
  libraryDirect,
  libraryStrmUrl,
  libraryNoDirect,
  player,
  tryTranscode: (...args) => tryTranscode(...args),
  tryLibraryTranscode: (...args) => tryLibraryTranscode(...args),
  onHighDrop: (p) => void onHighDrop(p),
})
const {
  ensureTranscodeProbe, showSilentHint, canRetryRepair, scheduleHealRetry, clearSilentHint,
  onNoAudio, fetchProbeRoute, unwrapProxyUrl, routeInput, clientCanHevc, audioCodecsNow,
  // 「音频零解码」提示条：状态早就有，三期拆分把渲染点整块丢了（2026-12-17 接通）
  silentHint, silentHintTranscode, useTranscodeFromHint,
} = audioRoute

const transcode = useTranscode({
  tx,
  play,
  error,
  errorSource,
  playError,
  hopError,
  loading,
  loadingText,
  refreshSeekAt,
  isLibraryPlay,
  offlinePlay,
  libraryNoDirect,
  lines,
  flag,
  player,
  ensureTranscodeProbe,
  showSilentHint,
  canRetryRepair,
  scheduleHealRetry,
  switchLine: (name, opts) => switchLine(name, opts),
})
const {
  transcodeWaiting, libraryReadyCap, libraryAhead, libraryStart, libraryTotalDuration, transcodeHint, clearTranscodeHint,
  flvFallbackSrc, busyHint, busyRetries, busyRetrying, lowerLine, resetFlvFallback,
  startBusyQueue, cancelBusyQueue, switchToLowerLine, cancelTranscodeWait, onSeekBeyond,
  tryTranscode, tryLibraryTranscode, dropActiveTranscode, dropActiveTranscodeOnLeave,
  stopLibraryPoll, absoluteApi, cantPlayContainerDirectly, unsupportedContainer,
  isTranscodeUnavailableText, errorMainText, errorSubText, mediaInfo,
} = transcode

// ---------------------------------------------------------------- 片库播放
// 容器预判与 `.strm` 直链判定在 composables/play/libraryPlay.ts（状态随域走）。
const { libraryIsStrm, libraryNeedsTranscode } = useLibraryPlay({
  isLibraryPlay, libraryLib, libraryFile, cantPlayContainerDirectly, unsupportedContainer,
})

const playableSrc = computed(() => {
  /*
   * `.strm` 的目标是**外部地址**：必须包代理（源站防盗链、302、CORS 都由
   * /api/proxy/stream 处理），不能像片库直连那样原样交给 <video>（#6）。
   *
   * ★ 直链还没解析出来前**不能给任何地址**：`.strm` 本身不是媒体，
   *   直接播它必然 404（实测：播放器先挂 libraryDirect → manifestLoadError，
   *   错误页把后面的正常流程盖掉）。这里返回空串，等 resolveLibraryStrm
   *   回来再给代理地址。
   */
  if (libraryIsStrm.value) {
    if (!libraryStrmUrl.value) return ''
    const cur = typeof play.value?.url === 'string' ? play.value.url : ''
    // 已经切到转码/修复产物：让它接管（否则会一直退回原直链）
    if (cur.includes('/api/transcode')) return cur
    return proxyStream(libraryStrmUrl.value)
  }
  // 片库直链：后端已给成本地可播地址，**不再包代理**。
  // 转码产物可能是相对路径 /api/transcode/...（TV 走同源代理时 apiBase() 为空），
  // 相对地址交给 <video> 会按当前页面域名解析，正好命中代理，不需要也不该加前缀。
  //
  // ★ 直连只是首选，不是唯一（2026-11-17 实测踩过）：一旦决定转码
  //   （预判命中或直连报错），就必须让位给转码产物。原来这里无条件返回
  //   libraryDirect → <video> 永远挂在直连地址上，转码把 289 个分片全转完了
  //   页面还停在「播放失败」，等于 4K MKV 永远播不出来。
  if (libraryDirect.value) {
    if (libraryNeedsTranscode.value || libraryNoDirect.value) {
      const u = play.value?.url
      return typeof u === 'string' ? u : ''
    }
    return libraryDirect.value
  }
  // 离线缓存：playlist.m3u8 是自家相对地址，直接交给播放器。
  // 走 proxyStream 会被当成"外部 URL"再包一层（实测变成
  // /api/proxy/stream?url=%2Fapi%2Fcache%2F... → 403），而分片是相对本目录的，
  // 套上代理后按代理地址解析必然 404。
  if (offlinePlay.value) {
    const u = play.value?.url
    return typeof u === 'string' ? u : ''
  }
  const raw = play.value?.url
  const url =
    typeof raw === 'string'
      ? raw
      : Array.isArray(raw)
        ? raw.find((x) => x.startsWith('http') || x.startsWith('proxy://')) || ''
        : ''
  /*
   * Guard 加密源的 Bili/BiliYs 会返回 proxy://do=...：这是“让客户端找本地
   * 代理”的约定（ProxyOrigin.proxy），不是可播放地址。把它翻成后端的
   * /proxy/<do>.mpd，路径里带 .mpd 才能让播放器走 dash.js；header 也一起
   * 带过去，后端要用 Referer/UA 代理 DASH 分片（浏览器不能自己设 Referer）。
   */
  if (url.startsWith('proxy://')) {
    const rest = url.slice('proxy://'.length)
    const qs = new URLSearchParams(rest)
    const doName = qs.get('do') || 'proxy'
    const h = play.value?.header
    const headerText = typeof h === 'string' ? h : h ? JSON.stringify(h) : ''
    if (headerText) qs.set('__h', headerText)
    return absoluteApi(`/proxy/${encodeURIComponent(doName)}.mpd?${qs.toString()}`)
  }
  // 自家的 /api 路径（转码产物、缓存清单）已经是"本机可播地址"，再套 proxyStream
  // 只会得到一层 url= 编码，播放器解析不到相对分片。
  if (url.startsWith('/api/')) return url
  /*
   * 自家后端的**绝对**地址（转码产物 /api/transcode/...）也不能套代理：
   * 包一层会变成 /api/proxy/stream?url=http://127.0.0.1:9979/... → 回环地址
   * 被 SSRF 防线拒（实测：4K 自愈切到转封装后画面还停在旧源）。
   */
  const apiRoot = apiBase().replace(/\/+$/, '')
  if (apiRoot && url.startsWith(apiRoot + '/api/')) return url
  if (!url || !/^https?:/i.test(url)) return ''
  /*
   * iOS：媒体**不经过 JVM 代理**（2026-11-24 真机实测）。
   *
   * 端内 JVM 是 Zero 解释执行，TLS 解密 + 字节拷贝全在解释器里跑：一个 500KB
   * 分片要 4~6 秒（~100KB/s），HLS 永远起不来；更糟的是每个分片请求会**长时间
   * 占住网关线程**，十几路之后线程池满 → 图片、接口一起超时（用户看到的就是
   * "图片全碎 + 按钮没反应 + 所有线路都播不出来"）。
   * 源站不需要额外请求头时直连最快；确实要 Referer/UA 的（play.header 非空）
   * 才退回代理。
   */
  return proxyStream(url, play.value?.header, { site })
})

/**
 * 真正交给播放器的地址：**只前进、不回退**。
 *
 * <p><b>为什么不能直接绑 `playableSrc`</b>（2026-11-09，用户报「PC 全屏下
 * 自动下一集总是退出全屏」）：换集/换线时 `play.value` 会短暂变成还没解析
 * 的加密串（或直接为空），`playableSrc` 随之变空。模板上一旦 `src` 变空，
 * `VideoPlayer` 就会被卸载；全屏元素离开 DOM 后 WebView2/Tauri 会**立即退出
 * 窗口全屏**（标题栏/任务栏回来），而重建时没有用户手势，`requestFullscreen`
 * 必被拒，只能恢复「CSS 撑满」的伪全屏 —— 窗口却回不到全屏。
 *
 * <p>所以这里保留上一个可播地址，直到新的可播地址到达；换集前的
 * `player.pause()` + 播放器里的加载浮层负责这段时间的体验。只有出错时才
 * 清空（见下方 watch(error)），让重试从干净状态开始。
 */
const src = ref('')
watch(
  playableSrc,
  (v) => {
    if (v) src.value = v
  },
  { immediate: true },
)

/*
 * 起播前拦截（Hi10P / 不支持容器）会在拿到 src 之前就给出提示条，
 * 这时整页加载遮罩会把用户唯一的反馈盖住；提示出现就以它为准。
 */
watch([silentHint, src], () => {
  if (silentHint.value && !src.value && loading.value && !transcodeWaiting.value) {
    loading.value = false
  }
})

// ---------------------------------------------------------------- 原画（mpv）
//
// 网页播放器继续负责默认路径；mpv 只在桌面端、且真的能找到可执行文件时出现。
// 两条路互斥：mpv 窗口开着时网页必须暂停，否则同一部片会出两路声音。
const mpvReady = ref(false)
const mpvNotice = ref('')
let mpvActive = false
let mpvDisposed = false
/** mpv 打开前网页是否在播：关闭 mpv 时恢复到这个状态，而不是一律自动播 */
let mpvWebWasPlaying = false
/** resumeAfterMpv 发现管线已死、只能从头重起（finishMpv 据此补一句原因） */
let mpvRestartedFromZero = false
let mpvLastPos = 0
let mpvPoll = 0
let mpvNoticeTimer = 0

/** 当前源站直链（数组形状由 src 已经选好一档，这里只处理字符串） */
function directPlayUrl(): string {
  const raw = play.value?.url
  return typeof raw === 'string' ? raw : ''
}

const canMpv = computed(
  () => mpvReady.value && !!chooseMpvUrl(directPlayUrl(), src.value, apiBase()),
)

if (isDesktopShell()) {
  // 探测失败 / 未安装都只是隐藏入口，不打扰正在播放的用户。
  void mpvAvailable().then((a) => {
    mpvReady.value = a.available
  })
}

function showMpvNotice(text: string) {
  mpvNotice.value = text
  clearTimeout(mpvNoticeTimer)
  mpvNoticeTimer = window.setTimeout(() => (mpvNotice.value = ''), 8000)
}

function stopMpvPoll() {
  if (!mpvPoll) return
  clearInterval(mpvPoll)
  mpvPoll = 0
}

/** mpv 窗口没了：把网页播放器接回 mpv 最后的位置。 */
function resumeAfterMpv() {
  const p = player.value
  if (!p) return
  // 用户自己在这期间点了网页播放，就不要再抢他的进度。
  if (!p.isPaused()) return
  /*
   * 交给 mpv 往往就是因为网页管线已经死了（内核不支持 MSE 定位、seek 把
   * MediaSource 关掉了）。这种情况先整条重起：在这里 seek 回去只会再死一次。
   * 管线还活着（用户就是为原画手动开的）时保持原行为，不动他的进度。
   */
  if (!p.isMediaAlive()) {
    p.reloadFromStart()
    mpvRestartedFromZero = true
    return
  }
  if (mpvLastPos > 0) p.seekTo(mpvLastPos)
  if (mpvWebWasPlaying) p.play()
}

async function finishMpv(text: string) {
  if (!mpvActive) return
  mpvActive = false
  stopMpvPoll()
  resumeAfterMpv()
  // 管线已死、只能从头重起时把原因一并说清（否则用户以为进度丢了）
  showMpvNotice(mpvRestartedFromZero ? `${text}（这个内核不支持跳转，已从头播放）` : text)
  mpvRestartedFromZero = false
  try {
    await mpvClose()
  } catch {
    /* 进程已经退出时 close 也会报错，状态已经回落，不影响网页播放 */
  }
}

function pollMpv() {
  stopMpvPoll()
  mpvPoll = window.setInterval(async () => {
    if (!mpvActive) return
    try {
      const st = await mpvStatus()
      if (typeof st.timePos === 'number' && st.timePos > 0) mpvLastPos = st.timePos
      // 先报播放错误：失败时 mpv 往往同时退出，running=false 会把真实原因盖掉。
      if (st.error) {
        void finishMpv(`mpv 播放失败：${st.error}；已回到网页播放器`)
      } else if (!st.running) {
        void finishMpv('mpv 已关闭，已回到网页播放器')
      }
    } catch {
      /* 单次查询失败不代表进程没了；下一轮再看 */
    }
  }, 2000)
}

async function openMpv(at?: number) {
  const url = chooseMpvUrl(directPlayUrl(), src.value, apiBase())
  if (!url) {
    showMpvNotice('当前地址不能交给 mpv（只支持 http(s)）')
    return
  }
  const start =
    typeof at === 'number' && Number.isFinite(at) && at > 0 ? at : (player.value?.getTime() ?? 0)
  const openedFor = src.value
  try {
    await mpvOpen({ url, headers: headerObject(play.value?.header), startSeconds: start })
    // 等待 IPC 连接期间用户可能已经离开/换集：这时窗口是给旧片开的，收掉。
    if (mpvDisposed || src.value !== openedFor) {
      void mpvClose().catch(() => {})
      return
    }
    mpvActive = true
    mpvLastPos = start
    mpvWebWasPlaying = !(player.value?.isPaused() ?? true)
    player.value?.pauseSilent()
    showMpvNotice('已用 mpv 打开原画窗口；关闭后回到网页播放器')
    pollMpv()
  } catch (e) {
    // 半启动的进程也要收掉，别留一个空窗口。
    void mpvClose().catch(() => {})
    showMpvNotice(`mpv 打开失败：${mpvErrorMessage(e)}`)
  }
}

// 换集/换线后 src 会变：mpv 还在放旧片，再按旧进度恢复会跳到新集的错位置。
watch(src, () => {
  if (!mpvActive) return
  mpvActive = false
  stopMpvPoll()
  void mpvClose().catch(() => {})
  showMpvNotice('播放地址已切换，mpv 窗口已关闭')
})

/**
 * 可拖动版：把当前源 `-c copy` 成渐进式 MP4，再用普通 `<video src>` 打开。
 *
 * <p>这是唯一能在这个内核上真正 seek 的路（MSE 那条已被 compat/mediaEngine.ts
 * 拦掉）。转封装要等，且从 0 开始播——所以做成显式入口，不偷偷替用户切换。
 */
async function onRemux() {
  const raw = directPlayUrl()
  if (!raw) {
    showMpvNotice('当前地址还不能转封装')
    return
  }
  const abs = absoluteMediaUrl(raw, apiBase())
  if (!/^https?:\/\//i.test(abs)) {
    showMpvNotice('当前地址不能转封装（只支持 http(s)）')
    return
  }
  try {
    let r = await startRemux(apiBase(), abs, headerObject(play.value?.header))
    if (r.state === 'failed') {
      showMpvNotice(`转封装失败：${r.error || '未知原因'}`)
      return
    }
    // 最多等 10 分钟（后端 ffmpeg 自身超时 15 分钟）；每 2 秒刷一次提示
    const id = r.id
    for (let i = 0; i < 300 && r.state === 'running'; i++) {
      await new Promise((done) => window.setTimeout(done, 2000))
      r = await remuxStatus(apiBase(), id)
      showMpvNotice(`正在转成可拖动版… 已产出 ${(r.bytes / 1048576).toFixed(1)} MB`)
    }
    if (r.state !== 'ready') {
      showMpvNotice(`转封装没完成：${r.error || '超时，请稍后再试'}`)
      return
    }
    showMpvNotice('可拖动版已就绪，正在打开…')
    const full = absoluteMediaUrl(r.url, apiBase())
    await router.replace({ path: '/play/lib', query: { direct: full, name: '可拖动版' } })
  } catch (e) {
    showMpvNotice(`转封装失败：${mpvErrorMessage(e)}`)
  }
}

/**
 * 内核不支持 MSE 定位（webkit2gtk 实测，见 `compat/mediaEngine.ts`）。
 *
 * <p>播放器那边已经把“碰 currentTime”堵住了（不 seek、不重建、不判死线路），
 * 这里只负责说人话、以及该交接的交接：
 *   · `user`   —— 用户想拖动：播放继续，提示一句该用哪个入口；
 *   · `resume` —— 续播跳不过去、已从头：说清楚从哪儿能继续；
 *   · `dead`   —— 内核已经把 MediaSource 关掉了：有 mpv 就交接原画（唯一
 *                 能真救回来的），否则让播放器整条重起，**绝不把线路判死**。
 */
/** 上一次处置“管线已死”的 src 与时间：同一条源只处置一次，防 hls 反复 reset 带着重起 */
let seekDeadHandledFor = ''
let seekDeadHandledAt = 0

async function onSeekUnsupported(p: { at: number; reason: 'user' | 'resume' | 'dead' }) {
  if (p.reason === 'user') {
    showMpvNotice('这个内核不支持拖动进度，只能从头连续播完')
    return
  }
  if (p.reason === 'resume') {
    showMpvNotice(`这个内核不支持跳转，已从头播放（上次看到 ${fmtSec(p.at)}）`)
    return
  }
  /*
   * dead：同一条 src 只处置一次。hls.js 在 mediaSourceRequiresReset 之后还会
   * 自己再来几轮（每轮 ~7 秒），不拦一下会变成“重起→再报→再重起”的循环。
   */
  const now = Date.now()
  if (seekDeadHandledFor === src.value && now - seekDeadHandledAt < 15_000) return
  seekDeadHandledFor = src.value
  seekDeadHandledAt = now
  showMpvNotice('画面解码中断，已从头重起；线路本身没问题')
  /*
   * 延后一拍再拆管线：这条路径几乎总在 hls.js 自己的 ERROR 回调里，
   * 同步 setupSource→destroyHls 会把它的收尾流程踩掉（同 rebuildHlsPipeline 的注释）。
   */
  window.setTimeout(() => player.value?.reloadFromStart(), 0)
}

/** 拿到了地址但不是 http，说明需要专用解析器 */
const needsParser = computed(() => {
  // 片库（含转码产物）与离线缓存的地址都是自家 /api 路径，不是"加密串"。
  // 判据要排除它们：转码产物是相对路径 /api/transcode/...，按"非 http 即需要解析器"
  // 会被误判成加密串 —— 实测 TV 上片库点播放直接落到「该线路返回的是加密串」错误页。
  if (isLibraryPlay.value || offlinePlay.value) return false
  // 图集协议是图片列表，不是加密串
  if (imageList.value.length) return false
  const url = firstPlayUrl(play.value)
  if (url.startsWith('/api/')) return false
  // 直播流协议（rtmp/rtsp）不是"加密串"：ffmpeg 能拉，交给后端转 HLS（飞球体育实测）
  if (/^(rtmps?|rtsp):/i.test(url)) return false
  return !!url && !/^https?:/i.test(url)
})

/**
 * 源站给的分段（片头/片尾）与起播点。
 *
 * 单位换算集中在 `api/playExtras`，这里只负责取出来——两处各算一次
 * 是这类字段最容易出错的地方（毫秒/秒混用，错一个数量级）。
 */
const spiderSkip = computed(() => skipWindowFrom(play.value?.skips))
const spiderStartAt = computed(() => startAtFrom(play.value?.position))
const playSubs = computed(() => subTracksFrom(play.value?.subs))

/**
 * 图集阅读器：漫画/写真源的 play 返回的是图片列表，不是媒体流。
 * 阅读器本体与「换片回到第一张」的规则都在 components/play/ImageListReader.vue。
 */
const imageList = computed(() => imagesFrom(play.value))

/**
 * 多画质清单（后端 `normalizePlay` 折出来的）。
 *
 * 实测只有极少数源给多档（绝大多数是单地址），所以**不做常驻选择器**，
 * 只在播放失败时给一个"换画质"的出口——这才是"降档提示"，
 * 而不是在主界面上多一个 90% 情况只有一项的下拉。
 */
const qualityList = computed(() => (play.value?.qualities || []).filter((q) => q.url))
/** 当前正在播的那一档（按 url 匹配，因为后端已把选中项写进 url） */
const currentQuality = computed(() => {
  const url = typeof play.value?.url === 'string' ? play.value.url : ''
  return qualityList.value.findIndex((q) => q.url === url)
})

async function switchQuality(url: string) {
  if (!play.value) return
  // 换画质不是换线路：剧集、进度、弹幕都保持不变，只替换地址
  play.value = { ...play.value, url }
  error.value = ''
  resumeApplied = true // 已经在看了，不要再跳回续播点
}

/** 弹幕屏蔽词（设置页配置，随 prefs 变化） */
const dmBlockWords = computed(() => getPrefs().danmakuBlock || '')

/** 弹幕地址：后端多源抓取，前端不用关心源站 */
const danmakuUrl = computed(() => {
  // 优先用 spider 自己给的 danmaku（可能是本地代理形式，PC 上不可用）
  // 这里统一走我们自己的代理，保证 Web/PC 都能用
  if (!title) return ''
  return proxyDanmaku(title, epName.value || '1', { year: titleYear })
})

/**
 * 补剧集表。
 *
 * 从历史页一键续播时 URL 里只有 `vod` 没有 `list`：整条线路的剧集 JSON
 * 动辄 5–15KB，30 条历史就会把 localStorage 和每次同步的 history.json
 * 撑爆。所以这里用一次 detail 请求把它补回来，换来选集面板和自动连播。
 *
 * `linesLoaded` 是"这一页曾经拉过"的标记，不动它；
 * 切集时由 `linesCache` 直接复用，避免每集都打一次 detail。
 */
let linesCache: Array<{ name: string; episodes: Array<{ name: string; url: string }> }> | null = null

async function ensurePlaylist() {
  // 片库的剧集表由 LibraryView 随 query.list 带过来，没有 spider 可补
  if (isLibraryPlay.value) return
  if (!vodId) return
  // 没显式指定线路时，优先用用户上次在这部片上选过的（找不到名字就退回第一条）
  const want = flag.value || getLinePref(site, vodId)
  // 同一部片在本次会话内只拉一次 detail
  if (linesCache) {
    linesCache = sortLinesByHealth(site, linesCache)
    lines.value = linesCache
    if (!playlist.value.length) {
      const line = linesCache.find((l) => l.name === want) || linesCache[0]
      playlist.value = line?.episodes || []
      if (!flag.value && line) flag.value = line.name
    }
    return
  }
  if (linesLoaded) return
  linesLoaded = true
  try {
    const r = await fetchDetail(site, vodId)
    const v = r.list?.[0]
    if (!v) return
    /*
     * 顺手把展示元数据留下来。
     *
     * 这次 detail 已经把封面/正式片名/备注都拿到了，而历史里那条记录
     * （从搜索页或历史页写进去的）往往只有 vod_id 当片名、封面是空。
     * 只取剧集表把响应丢掉，就等于每次播放都白拿了一次元数据。
     */
    if (v.vod_pic) metaPic.value = v.vod_pic
    if (v.vod_name) metaName.value = v.vod_name
    if (v.vod_remarks) metaRemarks.value = v.vod_remarks
    // 按历史成功率排序（#16）：稳定能播的排前，全失败的排后
    lines.value = sortLinesByHealth(site, parsePlayLines(v.vod_play_from || '', v.vod_play_url || ''))
    linesCache = lines.value
    computeNewEps(v.vod_remarks || '')
    if (playlist.value.length || !lines.value.length) return
    // 线路名可能随源站改过，找不到就退回第一条
    const line = lines.value.find((l) => l.name === want) || lines.value[0]
    playlist.value = line?.episodes || []
    if (!flag.value && line) flag.value = line.name
  } catch {
    /* 补不到就降级成"只能播当前集"，不影响播放 */
  }
}

/**
 * 这条线路是不是"只给了一个播放页、需要解析器"。
 *
 * 后端只在 playerContent 抛异常时才补 `parse:1`，正常返回的 `parse` 原样透传，
 * 所以两种信号都要看：显式 `parse===1`，或者 url 不是 http（加密串）。
 * 之前前端完全不读 `parse`，这类源表现为"解码失败"，把能力不足伪装成了坏地址。
 */
function needsParse(r: PlayResult): boolean {
  // 图集协议（manga:// / pics://）是前端阅读器直接渲染，不是待解析的网页
  if (imagesFrom(r).length) return false
  if (r.parse === 1) return true
  const url = firstPlayUrl(r)
  /*
   * rtmp/rtsp 不是"加密串"：它们不需要平台解析器，而是交给后端 ffmpeg 转 HLS
   * （streamProtocolSrc 的 watch）。不排除的话会先撞 /api/parse，
   * 后端对 rtmp 做页面嗅探直接 ConnectException，用户看到「解析失败：ConnectException」
   * —— 飞球体育实测（2026-12-13）。
   */
  if (/^(rtmps?|rtsp):/i.test(url)) return false
  /*
   * parse=0 也可能是播放页：实测「影视 建安」的 qq 线路返回
   * `{parse:0, url:"https://v.qq.com/x/cover/.../p410314lrd4.html"}`。
   * 当媒体交给播放器只会解码失败，还会把同集可播的 bilibili 线路挡在外面
   * （媒体类错误优先转码、不换线）。有 .html 后缀就按网页解析。
   */
  if (/\.s?html?(?:[?#]|$)/i.test(url)) return true
  return !!url && !/^https?:/i.test(url)
}

/**
 * 当前这一集有没有已下好的本地缓存，有就返回其清单地址。
 *
 * <p>判据是**后端说 state=done**，不是"目录存在"：下载中可以边下边播，
 * 但用户点进播放页时若只下了一半，播到断点就停，看起来像"播到一半坏了"。
 * 所以宁可先走在线，等后台下完，下次进才是本地。
 *
 * <p>任何异常都返回空串——查缓存失败不该挡住正常播放。
 */
async function pickCachedPlaylist(): Promise<string> {
  if (!site || !vodId || !epName.value) return ''
  const id = cacheIdFor(site, vodId, epName.value)
  try {
    const r = await fetch(`${apiBase()}/api/cache?id=${encodeURIComponent(id)}`)
    if (!r.ok) return ''
    const j = (await r.json()) as {
      state?: string
      playlist?: string
      merged?: boolean
      mergedUrl?: string
    }
    if (j.state === 'done') {
      /*
       * 合并成 mp4 之后 HLS 分片已删（merged.mp4 还在）→ 直接播那个 mp4。
       * 没合并过（没装 ffmpeg 等）还是照旧播本地 HLS 清单。
       */
      if (j.merged && j.mergedUrl) return absoluteApi(j.mergedUrl)
      if (j.playlist) return cachedPlaylist(id)
    }
  } catch {
    /* 后端不可达：断网时它也可能已经挂了，此时只能靠在线路径报错 */
  }
  return ''
}

/** 错误页上的链路一句话（由 load/player 失败时写入）。 */
const traceHint = ref('')
let loadT0 = 0
let attemptNo = 0

/**
 * 播放链路：一次"看这一集"内的自动换线/解析重试共用一个 trace，
 * 换集或换源（ep/site 变化）才开新的。
 *
 * 为什么放在 load() 里而不是 onMounted：片库、.strm、离线三条分支也都要覆盖，
 * 而它们都从 load() 进入；挂在页面生命周期上会漏掉这些路径。
 */
function ensurePlayTrace() {
  const cur = activeTrace()
  /*
   * 集数 key 用**归一化后的集号**，不用原始集名：
   * 同一集在不同线路里可能叫「1」/「第1集」/「01 [1080P]」，
   * 用原文比较会在换线时误判成"换了一集"，把链路切碎。
   */
  const n = episodeNumber(epName.value)
  const epKey = n != null ? String(n) : epName.value
  const same =
    !!cur &&
    cur.scene === 'play' &&
    cur.subject?.site === site &&
    cur.subject?.ep === epKey
  if (same) {
    addSpan('play.attempt', true, 0, undefined, { line: flag.value, attempt: ++attemptNo })
    if (cur.subject) cur.subject.line = flag.value
    return
  }
  beginTrace('play', 'play', {
    site,
    vodId: vodId || undefined,
    ep: epKey,
    line: flag.value,
    vodHash: hash8(title),
  })
  // 首次尝试也要有 attempt 段，否则"只试了一条线"的链路会缺一段
  addSpan('play.attempt', true, 0, undefined, { line: flag.value, attempt: 1 })
  attemptNo = 1
}

async function load() {
  // 代次守卫：await 回来时若已有新的 load()（换线/换集/重试），这一轮就作废。
  // 实测：旧线路的慢 fetchParse 回包（6s）曾把已起播的新线路打成「解析失败」。
  const myEpoch = ++tx.playEpoch
  loadT0 = Date.now()
  ensurePlayTrace()
  /*
   * 换集/换线/重试 = 上一集的转码产物作废：让后端立刻停掉旧 ffmpeg，
   * 而不是等 120 秒空闲看门狗（#15）。必须在取新地址之前。
   */
  dropActiveTranscode()
  mediaInfo.value = null
  refreshSeekAt.value = 0
  // 上一轮的「正在尝试线路…」不能留到新一轮：它会压住错误页的判据
  autoRetryHint.value = ''
  dbg('load', location.hash.slice(0, 50))
  loading.value = true
  error.value = ''
  playError.value = ''
  hopError.value = ''
  lastPlayKind.value = ''
  errorSource.value = 'fetch'
  // 新一轮尝试：线路清单从头记（T4）
  lineAttempts.value = []
  loadingText.value = '正在获取播放地址…'
  // 换线路/换集都是新的尝试，允许原生再兜一次
  libraryStrmUrl.value = ''
  resetFlvFallback()
  /*
   * `.strm`（#6）：片库里的一行直链文本。先让后端读出目标地址，
   * 之后按**在线播放**走（代理 + 运行时兜底 + 点播式转码），
   * 不能交给片库 ffprobe/转码 —— 那会把 .strm 当二进制媒体。
   */
  if (isLibraryPlay.value && libraryLib.value && isStrmFile(libraryFile.value)) {
    loadingText.value = '正在读取直链…'
    try {
      const r = await resolveLibraryStrm(libraryLib.value, libraryFile.value)
      if (myEpoch !== tx.playEpoch) return
      if (!r.ok || !r.url) {
        error.value = r.msg || '直链文件读取失败（.strm 需要一行 http(s) 地址）'
        loading.value = false
        return
      }
      libraryStrmUrl.value = r.url
      play.value = { url: r.url } as PlayResult
      loading.value = false
      return
    } catch (e) {
      dbg('strm-err', String(e))
      error.value = e instanceof Error ? e.message : String(e)
      loading.value = false
      return
    }
  }  // 片库直链：没有 spider 的 play 可调，地址已经在 query 里。
  // 直接构造一个只有 url 的 PlayResult 交给播放器（它有 hls.js + 原生两条路）。
  if (isLibraryPlay.value) {
    /*
     * F5（2026-11-17）：不吃 MKV/AVI 等容器的内核（Safari 全平台、桌面
     * Chrome/Edge）直连必然失败，却要先白等播放器 25 秒 watchdog 才进转码兜底。
     * 带 lib+file 坐标的片库播放直接走转码；不带（外部拼的直链）只能试直连。
     */
    if (
      cantPlayContainerDirectly() &&
      /*
       * 判定容器要看**文件相对路径**（query.file），不能看 libraryDirect：
       * 后者是 `/api/library/stream?lib=…&path=…` 形态，扩展名在 query 里，
       * 取 URL 后缀永远拿不到 .mkv（2026-11-17 实测踩过，预判形同虚设）。
       */
      unsupportedContainer(libraryFile.value) &&
      libraryLib.value &&
      libraryFile.value
    ) {
      // 保持 loading 遮罩（还没有 src，遮罩就是唯一反馈）；成功/失败由
      // tryLibraryTranscode 内部收尾
      loadingText.value = '这个格式当前浏览器不支持，正在转码（可边转边看，4K 首次可能几分钟）…'
      void tryLibraryTranscode(libraryLib.value, libraryFile.value)
      return
    }
    dbg('library-direct-branch', 'precheck=' + cantPlayContainerDirectly())
    /*
     * 10-bit（Hi10P）直连必崩（实测 PIPELINE_ERROR_DECODE：video decoder
     * reinitialization failed）。探测结果已缓存时不再让 <video> 白试一遍，
     * 否则用户先看到错误页、再被自动转码。首次访问没有缓存，仍走
     * 直连→解码失败→自动转码兜底一次；之后每次都在这里拦下。
     */
    const known = peekMediaProbe(libraryLib.value!, libraryFile.value!)
    if (known?.ok) {
      /*
       * 2026-11-24 改：原来只要 pixfmt 是 10-bit 就拦下转码 —— 把 HEVC Main10
       * （4K HDR 的标准编码）也当成"只能转码"，PC/电视明明能解却看不到原画。
       * 现在只对 **H.264 Hi10P** 无条件拦；HEVC/AV1 按端侧实测能力判断。
       */
      const hi10p = isHi10p(known)
      const videoBad = !webCanDecodeVideo(known, routeInput(known))
      const ac = (known.acodec || '').toLowerCase()
      const audioBad = !!ac && !audioCodecsNow().includes(ac)
      const remembered = getPrefs().silentAction
      /*
       * 探测结果已知 + 用户已做过选择 → **不要先直连**（2026-11-23 实报：
       * 先播两秒无声再切转码，用户看到"闪一下才重新开始"）。直接按选择分流。
       * 只有「每次询问」(ask) 才保留直连 + 提示条的行为。
       */
      if (hi10p || videoBad || (audioBad && remembered !== 'ask')) {
        mediaProbe.value = known
        // 组件跨集复用：没有新 src 时旧片的 HLS 会继续在后台播，先停掉
        player.value?.stop?.()
        loadingText.value = hi10p
          ? '10-bit 片源，正在准备转码…'
          : videoBad
            ? '当前内核解不了这个编码，正在准备转码…'
            : '正在准备转码…'
        onNoAudio()
        return
      }
    }
    play.value = { url: libraryDirect.value } as PlayResult
    loading.value = false
    // 编码探测不阻塞起播：直连先跑（AAC 系零成本），probe 回来后命中
    // 超纲（AC3/DTS/H265）才按端分配（原生/转码），见 fetchProbeRoute
    void fetchProbeRoute()
    return
  }
  // 离线优先：这一集完整缓存过就直接播本地清单，不再打源站。
  // 断网时 fetchPlay 必然失败，而磁盘上的分片其实齐全——不先查本地的话
  // 用户看到的是"源站挂了"，而片子明明已经下好了。
  const cached = await pickCachedPlaylist()
  if (myEpoch !== tx.playEpoch) return
  if (cached) {
    play.value = { url: cached } as PlayResult
    loading.value = false
    offlinePlay.value = true
    return
  }
  try {
    /*
     * 先看有没有预取好的地址（下集预取，见 utils/playPrefetch）。
     *
     * 命中就直接用，省掉一次 fetchPlay（实测 0.4–1.9 秒）；
     * 没命中照常请求，预取只是加速，不影响正确性。
     */
    const hit = takePlayPrefetch(prefetchKey(site, flag.value, rawId.value))
    notePrefetch(hit ? 'use:hit' : 'use:miss')
    const r = hit
      ? ({ url: hit.url, header: hit.header, parse: hit.parse ?? 0 } as PlayResult)
      : await fetchPlay(site, flag.value, rawId.value)
    if (myEpoch !== tx.playEpoch) return
    /*
     * ★ 不能在 needsParse 之前 `play.value = r`：parse 类线路的 url 是分享页，
     * 先塞给播放器会被 hls 当清单去拉 → 立刻报错 → 触发自动换线；此时这一轮
     * 还在等 fetchParse，6s 后失败回包就会把已起播的新线路打成错误页（实测）。
     * 只有非 parse 线路才直接交给播放器。
     */
    if (needsParse(r)) {
      const target = firstPlayUrl(r)
      if (!target) {
        error.value = '该线路未返回播放地址'
        return
      }
      loadingText.value = '正在解析该线路…'
      const p = await fetchParse(target, flag.value, '', site)
      if (myEpoch !== tx.playEpoch) return
      /*
       * 服务端 type 0 是「抓 HTML + 正则」的近似，纯 JS 算出来的地址必然拿不到。
       * 解析失败后桌面端再用**原始播放页**跑一次真 WebKit 嗅探；其它端、旧桌面端、
       * 非 http 地址都会立刻跳过（attempted=false），不改变原有错误文案。
       * 只在本次 load() 里试一次，失败继续走下面的换线逻辑，不会循环重试。
       */
      if (!(p.ok && p.url) && p.browser) {
        const b = await browserParsePage(target, {
          onStart: () => (loadingText.value = '正在用内置浏览器解析…'),
        })
        if (myEpoch !== tx.playEpoch) return
        if (b.ok && b.url) {
          p.ok = true
          p.url = b.url
          p.header = b.header || p.header
          p.from = b.from
        } else if (b.attempted && b.msg) {
          p.msg = p.msg ? `${p.msg}；${b.msg}` : b.msg
        }
      }
      if (p.ok && p.url) {
        // 解析出的地址要连同 header 一起替换：jx 接口给的 Referer 通常
        // 就是播放必需的那个，丢了会 403
        play.value = { ...r, parse: 0, url: p.url, header: p.header || r.header }
        parseFrom.value = p.from || ''
        if (parseFrom.value) {
          lineHint.value = `已通过「${parseFrom.value}」解析`
          clearTimeout(tx.lineHintTimer)
          tx.lineHintTimer = window.setTimeout(() => (lineHint.value = ''), 5000)
        }
      } else {
        addFailedLine(flag.value, 1, p.msg || '该线路需要解析，但没有可用解析器')
        const cand = nextLineCandidate.value
        if (cand) {
          error.value = ''
          autoRetryHint.value = `正在尝试线路「${cand.name}」…`
          showLineHint(cand.name)
          switchLine(cand.name, { auto: true })
          return
        }
        const extra = p.skippedBrowser ? `；另有 ${p.skippedBrowser} 个解析器需要浏览器，当前端不支持` : ''
        error.value = `${p.msg || '该线路需要解析，但没有可用解析器'}${extra}`
        return
      }
    } else {
      play.value = r
    }
    if (!play.value?.url) {
      // 取不到地址也算"这条线路不可用"，要走自动换线。
      // 之前只设 error 就收工，导致首线路为空的片（实测 Wwys、AppGet 的
      // 第一条线路）直接停在错误页，而它后面几条线路其实能播。
      addFailedLine(flag.value, 1, friendlyPlayError(r.msg) || '未返回播放地址')
      const cand = nextLineCandidate.value
      if (cand) {
        error.value = ''
        autoRetryHint.value = `正在尝试线路「${cand.name}」…`
        showLineHint(cand.name)
        switchLine(cand.name, { auto: true })
        return
      }
      error.value =
        friendlyPlayError(r.msg) || '未获取到播放地址（可能该线路需要解析器 parse=1）'
    }
    /*
     * 起播前轻量预检（#16）：死链先 GET Range: bytes=0-1，2 秒判死。
     * 不预检 parse>0 的线路 —— 解析器给的地址不一定是最终流，结果不可信。
     * 预检 unknown（超时/老后端/私网）继续正常播放，不误杀。
     */
    const pu = typeof play.value?.url === 'string' ? play.value.url : ''
    if (pu && !needsParse(r) && /^https?:/i.test(pu)) {
      loadingText.value = '正在检查线路…'
      const pf = await probeLine(pu, play.value.header)
      if (myEpoch !== tx.playEpoch) return
      if (pf === 'dead') {
        addFailedLine(flag.value, 1, '预检失败（地址打不开）')
        const cand = nextLineCandidate.value
        if (cand) {
          error.value = ''
          autoRetryHint.value = `线路「${flag.value}」不可用，正在尝试「${cand.name}」…`
          showLineHint(cand.name)
          switchLine(cand.name, { auto: true })
          return
        }
        error.value = '这条播放地址预检失败，且没有其它线路可换'
      }
    }
  } catch (e: any) {
    if (myEpoch !== tx.playEpoch) return
    // 抛异常同样算"这条线路不可用"：后端在 id 不合法、或源站返回畸形数据时
    // 会抛（实测 AppGet 的 parse_api= 型 id 会触发 ArrayIndexOutOfBoundsException），
    // 只显示错误不换线的话，后面能播的线路就白白浪费了。
    const msg = e?.message || String(e)
    /*
     * iOS 回前台：端内 JVM 重启窗口内 fetch 必然 Load failed。
     * 先判"后端不可达"再换线——否则会把整部片的线路全部标失败，
     * 等后端起来后用户还得重进页面。恢复后自动重跑取址。
     */
      addFailedLine(flag.value, 1, `取址失败：${msg}`.slice(0, 60))
    const cand = nextLineCandidate.value
    if (cand) {
      error.value = ''
      autoRetryHint.value = `正在尝试线路「${cand.name}」…`
      showLineHint(cand.name)
      switchLine(cand.name, { auto: true })
      return
    }
    error.value = msg
  } finally {
    if (myEpoch !== tx.playEpoch) return
    loading.value = false
    /*
     * ★ 重新对齐 src（2026-12-18 实机定位：「重试 / 切回同一线路」后整页空白）。
     *
     * src 由 watch(playableSrc) 写入，而 watch 只在值**变化**时回调：
     *   ① 播放失败 → watch(error) 把 src 清空（错误页必须卸载播放器）；
     *   ② 用户点重试/换回同一条线路 → 后端返回**同一个**播放地址 →
     *      playableSrc 算出的字符串和上次一模一样 → 回调不触发 →
     *      src 永远停在空串，播放器再也不会挂载。
     *
     * 实机证据（2026-12-18，量子 lzm3u8 解码失败后点「重试全部」）：
     *   POST /api/<site>/play 200（url 与上次完全相同）→ GET /api/line/probe 200
     *   → 之后一个请求都没有；video 元素 0 个、没有 spinner、页面全黑。
     * 所以每轮 load() 收尾无条件对齐一次：这里用的是本轮 playableSrc，仍然只前进。
     */
    if (!error.value && playableSrc.value && src.value !== playableSrc.value) {
      src.value = playableSrc.value
    }
    /*
     * 兜底：load() 成功返回、却没有任何可播地址时，模板主内容分支全 false，
     * 页面只剩黑底（2026-12-14 BiliYsGuard proxy:// 实测）。不能让用户对着
     * 一块黑屏；至少要落错误页，能换线。
     */
    if (!src.value && !error.value && !autoRetryHint.value && play.value?.url && !imageList.value.length) {
      /*
       * src 是 watch(playableSrc) 写的，flush=pre，必须等它和渲染都跑完再判；
       * 直接在 finally 里判会误伤“刚拿到地址、下一 tick 才有 src”的正常线路
       * （2026-12-14 实测：Bili proxy:// 被误判成不可播）。
       */
      void nextTick(() => {
        if (myEpoch === tx.playEpoch && !src.value && !error.value && !autoRetryHint.value) {
          error.value = '这条线路没有当前端可播放的地址（协议或地址不被支持）'
        }
      })
    }
    /*
     * ★ 兜底二：等 3 秒仍然「没地址、没错误」（2026-12-18 实机）。
     *
     * 上面那条把 autoRetryHint 排除在外（自动换线期间本来就该没有错误页），
     * 但自动换线一旦没能真的换过去（目标线路找不到同一集 / 路由没变 / 守卫
     * 拦下），error 已被清空、hint 又不长在页面上 —— 模板落进纯黑分支，
     * 实机复现 3/3：点「切换到「X」」后整页空白，且没有任何网络请求可循。
     * 现在页面级渲染 hint（见模板的 play-pending 分支），这里再补一条时限：
     * 3 秒后既没有 src 也没有 error，就是失败，落错误页让用户能换线/返回。
     */
    if (!src.value && !error.value && !imageList.value.length) {
      const at = myEpoch
      window.setTimeout(() => {
        if (at !== tx.playEpoch) return
        if (src.value || error.value || imageList.value.length) return
        errorSource.value = 'fetch'
        error.value = play.value?.url
          ? '这条线路没有当前端可播放的地址（协议或地址不被支持）'
          : '换线路后没有拿到可播地址（没有响应），换一条线路或重试'
      }, 3000)
    }
    /*
     * 取址阶段就失败、且没有自动换线候选 → 这条链路到此为止。
     * 有候选时 error 已被清空、autoRetryHint 非空，继续共用同一 trace
     * （这样瀑布图里能看到"线路 A 失败 → 自动换 B"的完整过程）。
     */
    if (error.value && !autoRetryHint.value && activeTrace()) {
      endTrace(false, errorSource.value === 'fetch' ? 'PLAY_FETCH_FAIL' : 'PLAY_FAIL')
      traceHint.value = lastFailHint()
    }
  }
}

/** 当前集在播放列表里的下标；找不到为 -1 */
const currentIndex = computed(() => {
  if (!playlist.value.length) return -1
  // 源站签名地址会变（从历史回来时基本对不上），按集名再试一次。
  // 片库的"源坐标"是相对文件路径（存在 query.file），rawId 恒为空。
  const cur = isLibraryPlay.value ? libraryFile.value : rawId.value
  const byUrl = playlist.value.findIndex((x) => x.url === cur)
  if (byUrl >= 0) return byUrl
  if (!epName.value) return -1
  return playlist.value.findIndex((x) => x.name === epName.value)
})

/** 切到指定集（上一集 / 下一集 / 选集面板共用） */
function switchEpisode(i: number) {
  tx.lastTickPos = 0
  tx.healAttempts = 0
  tx.healRetryAt = 0
  tx.healPayload = null
  lastWatched = 0
  const target = playlist.value[i]
  if (!target) return
  cancelCountdown()
  // 换集时播放器不再卸载（见 src 的注释），旧视频不会自己停。
  // 先暂停：加载新地址的 0.4–2 秒里不能继续出声/继续走时间
  // （进度写入已由 progressArmed 挡住，但声音挡不住）。
  //
  // 端内原生渲染例外：声音在 VLC 那边，pause() 打不到它；让旧片继续放到
  // 新地址到达、由原生 open 直接换片，比先黑屏等地址更连续。
  player.value?.pauseSilent?.()
  /*
   * ★ 换集要清掉"这一集试过的线路"（2026-10-31 修"偶现无法播放"）。
   *
   * 那份记录是 sessionStorage、跨集不清，判据本意只是"这一集内别在两条
   * 坏线路之间来回横跳"。但不清的后果是：第 1 集试遍了几条线路之后，
   * 记录里已经把整部片的线路都标成 failed —— 到第 2 集时
   * `nextLineCandidate` 找不到任何候选，自动换源直接失效，
   * 用户看到的就是"这集突然播不了，换线也没用"，而重开一次又好了
   * （新页面 sessionStorage 是新的）。
   */
  try {
    sessionStorage.removeItem(FAILED_KEY)
  } catch {
    /* 忽略 */
  }
  // 换集前把当前进度写进去（App.vue 用 fullPath 做 key，页面会整个重建）
  flushToHistory(true)
  /*
   * 片库：站点是 __library__，没有 spider 可调，换集不能复用 fetchPlay。
   * 集坐标是相对文件路径，直接重算流地址并把 name/ep/list 一起带过去，
   * 播放页的 load() 走 library 分支（isLibraryPlay = 有 direct）。
   */
  if (isLibraryPlay.value && libraryLib.value) {
    const file = target.url
    void router.replace({
      name: 'play',
      params: { site },
      query: {
        library: libraryLib.value,
        file,
        direct: file ? libraryStream(libraryLib.value, file) : undefined,
        name: title,
        ep: target.name,
        vod: vodId || undefined,
        id: file || undefined,
        pic: metaPic.value || undefined,
        list: playlist.value.length ? JSON.stringify(playlist.value) : undefined,
      },
    })
    return
  }
  router.replace({
    name: 'play',
    params: { site },
    query: {
      flag: flag.value,
      id: target.url,
      name: title,
      ep: target.name,
      vod: vodId || undefined,
      // 有 list 就继续带，避免每次切集都要重新拉 detail
      list: playlist.value.length ? JSON.stringify(playlist.value) : undefined,
    },
  })
}

/** 播完一集之后的行为（设置页三态） */
function onEnded() {
  // 看完了，清掉进度，下次进来从头开始
  if (vodId) clearProgress({ site, vod_id: vodId })

  const i = currentIndex.value
  const hasNextEp = i >= 0 && i + 1 < playlist.value.length

  switch (prefs.autoNextMode) {
    case 'off':
      return
    case 'immediate':
      if (hasNextEp) switchEpisode(i + 1)
      return
    case 'countdown':
    default:
      if (!hasNextEp) return
      startCountdown(i + 1)
      return
  }
}

// ---------------------------------------------------------------- 连播倒计时
// 状态与计时器在 composables/play/countdown.ts；浮层是 EpisodeCountdown.vue。
const { countdown, startCountdown, cancelCountdown, playNextNow, nextEpName } = useCountdown({
  prefs,
  playlist,
  switchEpisode,
})

// ---------------------------------------------------------------- 播放失败 / 自动换源

/**
 * 本次播放已经试过的线路名。
 *
 * 换线路时带上它，避免在两条坏线路之间来回横跳。
 * 存在 sessionStorage：`App.vue` 用 fullPath 做 key，换线路会重建整个页面。
 */
const FAILED_KEY = FAILED_LINES_KEY
/**
 * 「已试过线路」的响应式版本号。
 *
 * <p>2026-12-18 实测：`nextLineCandidate` 在 computed 里读 sessionStorage，
 * 而 sessionStorage **不是响应式的** —— 只要 `lines`/`flag` 没变，computed 就一直
 * 返回上一次的缓存值。症状：自动换线后候选被算成 null 并缓存住，此后错误页
 * 永远没有「切换到 X」按钮（用户只能一遍遍点重试），而实际还有没试过的线路。
 * 所以凡是写/清 FAILED_KEY 的地方都要 bump 一次（addFailedLine / 换线 / 重试）。
 */
const failedLinesRev = ref(0)
function bumpFailedLines() {
  failedLinesRev.value++
}

function loadFailedLines(): string[] {
  try {
    const raw = sessionStorage.getItem(FAILED_KEY)
    const arr = raw ? JSON.parse(raw) : []
    return Array.isArray(arr) ? arr.filter((x) => typeof x === 'string') : []
  } catch {
    return []
  }
}

/**
 * @param weight 失败的记账权重（2026-12-05）：
 *   stall/timeout = 0.5 —— 很可能只是源站慢，不该让这条线被越用越差；
 *   其余（4xx/解析失败/预检死）= 1。
 * @param human 给错误页"线路清单"用的一句话真实原因（可选）
 */
function addFailedLine(name: string, weight = 1, human = '') {
  const list = loadFailedLines()
  if (!list.includes(name)) list.push(name)
  try {
    sessionStorage.setItem(FAILED_KEY, JSON.stringify(list))
  } catch {
    /* 存不下就算了，只影响防横跳 */
  }
  recordLineFail(name, human)
  // 失败记录变了：让 nextLineCandidate 重算（sessionStorage 不是响应式的）
  bumpFailedLines()
  // 跨会话的线路健康（#16）：下次进同站同线路直接排后 / 用短看门狗
  noteLineFail(site, name, weight)
}

/** 还有没有没试过的线路 */
const nextLineCandidate = computed(() => {
  // 显式依赖失败记录的版本号：sessionStorage 本身不是响应式的（见 failedLinesRev）
  void failedLinesRev.value
  const tried = loadFailedLines()
  return lines.value.find((l) => l.name !== flag.value && !tried.includes(l.name)) || null
})

/**
 * 本次播放各线路的尝试结果（T4，2026-12-05）。
 *
 * <p>错误页第二层：线路名 + 一句话真实原因（不再按看门狗位置猜）。
 * 只记失败——某条线播起来了，started 事件会把错误页整个撤掉。
 */
const lineAttempts = ref<Array<{ name: string; human: string }>>([])

function recordLineFail(name: string, human: string) {
  const hit = lineAttempts.value.find((a) => a.name === name)
  if (hit) hit.human = human || hit.human
  else lineAttempts.value.push({ name, human })
}

/** 转码能力缺失时，给「播放与转码」指南一个入口（设置页帮助弹框的深链） */
function openPlaybackGuide() {
  void router.push({ name: 'settings', query: { help: '1', topic: 'playback' } })
}


// ---------------------------------------------------------------- 投屏
// 投屏域整段搬到 composables/play/castState.ts（状态随域走），这里只做依赖注入。
const {
  canCastCurrent,
  castSession,
  castState,
  castPosition,
  castDuration,
  castSeekMax,
  castLost,
  castStall,
  castError,
  castGroups,
  castLastKey,
  castBusy,
  castSearching,
  castMsg,
  castToast,
  castPanelAnchored,
  castPanelOpen,
  castPanelStyle,
  openCast,
  closeCast,
  castTo,
  castToggle,
  onCastSeek,
  stopCast,
} = useCast({
  isLibraryPlay,
  needsParser,
  play,
  needsParse,
  src,
  site,
  flag,
  title,
  titleYear,
  vodId,
  epName,
  playlist,
  currentIndex,
  player,
  flushToHistory,
  onEnded,
})


/** 自动换源时给个轻提示（不打断播放） */
const lineHint = ref('')
function showLineHint(name: string) {
  lineHint.value = `线路「${flag.value}」不可用，已切到「${name}」`
  clearTimeout(tx.lineHintTimer)
  tx.lineHintTimer = window.setTimeout(() => (lineHint.value = ''), 6000)
}

// ---------------------------------------------------------------- 离线缓存
// 整段在 composables/play/offlineCache.ts（状态随域走），这里只注入上下文。
const {
  cacheState,
  cachePercent,
  cacheHint,
  canDownloadCurrent,
  canDownloadAll,
  syncCacheState,
  downloadAll,
  downloadCurrent,
} = useOfflineCache({
  site,
  vodId,
  title,
  epName,
  flag,
  play,
  playlist,
  isLibraryPlay,
  posterPic,
})

// ---------------------------------------------------------------- 进度

/** 进度落盘。`final` 表示关键节点，允许触发 WebDAV 同步 */
function flushToHistory(final: boolean, info?: { pos: number; dur: number }) {
  if (!vodId) return
  const pos = info?.pos ?? player.value?.getTime() ?? 0
  const dur = info?.dur ?? 0
  if (!Number.isFinite(pos) || pos < 1) return
  // 快看完了就别记了，否则下次进来直接跳到片尾
  if (dur > 0 && pos > dur - 10) {
    clearProgress({ site, vod_id: vodId }, { notify: final })
    return
  }
  // 顺带把元信息补齐，历史页才能显示出片名/封面
  pushHistory(
    {
      site,
      siteName: isLibraryPlay.value ? '片库' : siteNameOf(site),
      vod_id: vodId,
      vod_name: displayTitle(),
      vod_pic: posterPic(),
      vod_remarks: metaRemarks.value || undefined,
      at: Date.now(),
    },
    { notify: false },
  )
  saveProgress(
    { site, vod_id: vodId },
    { pos, dur, flag: flag.value, ep: epName.value, epUrl: rawId.value },
    { notify: final },
  )
}

/** 历史封面：详情页没传过来，取本地已有的那条 */
/**
 * 从详情补回来的展示元数据（封面 / 正式片名 / 备注）。
 *
 * <p><b>为什么需要</b>：从历史页或搜索页直达播放时，URL 里只有 `name`
 * （可能是空的、也可能就是 vod_id 这种数字），封面完全没有。
 * `ensurePlaylist()` 明明已经拉到了 detail（有 `vod_pic`、`vod_name`），
 * 但原来只取了剧集表就把响应扔了 —— 于是历史里那条记录的海报
 * 永远是空的（实测：10 条历史 10 条 vod_pic 为空）。
 */
const metaPic = ref((route.query.pic as string) || '')
const metaName = ref('')
const metaRemarks = ref('')

/** 写历史时用的片名：详情补回来的优先，它比 URL 里的 name 可靠。 */
function displayTitle(): string {
  return metaName.value || title || ''
}

// ---------------------------------------------------------------- 自上次看的新集数
//
// 与 DetailView 同一套快照（favUpdates.seen）。详情页先打开时范围已经在
// 会话里（consumeNewEpisodes 推过基线），这里只读；从历史页一键续播
// 直接进播放页时才在这里自己算。零额外请求 —— detail 是本来就拉的。

/** 自上次看新增的集数范围；from 是 1 起的序号，选集面板按下标标新 */
const newEps = ref<NewEpisodesRange | null>(null)

/** 正在播的是不是"新出的集"（看新集 = 消费了这次更新提醒） */
function playingNewEp(): boolean {
  const r = newEps.value
  return !!r && currentIndex.value >= r.from - 1
}

/**
 * 对比快照算新增范围。
 *
 * <p>会话里已有（详情页刚算过）就复用；否则自己算 —— 直接从历史页
 * 续播进来的场景根本没经过详情页。
 */
function computeNewEps(currentRemarks: string) {
  const total = lines.value.reduce((m, l) => Math.max(m, l.episodes.length), 0)
  newEps.value =
    sessionNewEpisodes(site, vodId) || consumeNewEpisodes(site, vodId, currentRemarks, total)
}

/** 本次页面生命周期里是否已经消费过（progress 心跳 5s 一次，不能每次都写盘） */
let updateConsumed = false

/**
 * 看到新集 = 消费了更新提醒：基线不动（打开页面时已推过），
 * 只把未读标记（hits）清掉 → 顶栏红点 / 收藏角标灭。
 *
 * <p>★ 只在 metaRemarks 非空时调：detail 挂了 remarks 是空串，
 * 把基线清空会让下次检查把"老更新"再报一遍。
 */
function consumeUpdateIfNew() {
  if (updateConsumed || !newEps.value || !playingNewEp()) return
  updateConsumed = true
  if (metaRemarks.value) markSeen(site, vodId, metaRemarks.value)
}

function posterPic(): string {
  // 详情已补 → 用它（最可靠）；否则读历史里已有的那条
  if (metaPic.value) return metaPic.value
  try {
    const raw = localStorage.getItem('tv.history.list')
    const arr = raw ? JSON.parse(raw) : []
    const hit = Array.isArray(arr)
      ? arr.find((x: any) => x?.site === site && x?.vod_id === vodId)
      : null
    return hit?.vod_pic || ''
  } catch {
    return ''
  }
}

function onProgress(p: { pos: number; dur: number; final: boolean; watched?: number }) {
  notePrefetchProgress(p.pos)
  /*
   * 线路真的播起来了（progress 只在播放推进时发）：给这条线路记一次成功，
   * 下次同站直接排前面、用正常看门狗预算（#16）。
   * 片库没有"线路"概念，跳过。
   */
  if (!lineOkNoted && p.pos > 3 && !isLibraryPlay.value && flag.value) {
    lineOkNoted = true
    noteLineOk(site, flag.value)
    refreshLineWatch()
  }
  // 真的在播新集 → 消费掉这次"有更新"提醒（顶栏红点/收藏角标灭）。
  // 放在 progress 回调而不是起播处：到这里才确定"真的播起来了"，
  // 起播失败/秒退不算看过。
  consumeUpdateIfNew()
  // 见 progressArmed 的注释：路由刚变、新片还没 loaded 时的回调属于旧片，
  // 只丢掉"写历史"这一步，观看时长照样累计（那是真实看掉的时间）
  if (progressArmed) flushToHistory(p.final, p)
  /*
   * 累计观看时长。
   *
   * ★ 不能用 `pos` 的增量（2026-11-02 第三次修）：进度心跳是 **5 秒一次**
   *   （VideoPlayer.onTimeUpdate 里 `>= 5` 才发），所以 `pos` 差恒为 5.0~5.3，
   *   而当时这里的门禁是 `delta <= 5` —— 几乎每条都被当成 seek 丢掉，
   *   统计永远是 0。播放器现在自己按墙钟累计"真正播了多久"（`watched`），
   *   这里只做增量与基准管理。
   *
   * 数值回落 = 播放器换了新实例/换了集（每集重新从 0 计），把基准一起重置。
   */
  if (typeof p.watched === 'number') {
    if (p.watched < lastWatched) lastWatched = 0
    const delta = p.watched - lastWatched
    // 上界 90s：心跳 5s、卸载时补一条，正常不会超；超了说明时钟异常，丢掉
    if (delta > 0 && delta <= 90) addWatchTime(delta)
    lastWatched = p.watched
  } else if (p.pos > 0) {
    // 兼容：没有 watched 字段的旧播放器（理论上不存在，留一层兜底）
    const delta = p.pos - tx.lastTickPos
    if (delta > 0 && delta <= 5) addWatchTime(delta)
    tx.lastTickPos = p.pos
  }
  maybePrefetchNextDanmaku(p.pos, p.dur)
  maybePrefetchNextPlay(p.pos)
}

// ---------------------------------------------------------------- 下集弹幕预取

/** 每集只预取一次（key = 集名），切集后自然换 key */
const prefetchedEp = new Set<string>()
/**
 * 预取提前量（秒）。
 *
 * <p><b>公式</b>（2026-11-02 用户定）：`min(片尾标记, 时长) - 提前量`。
 *
 * <p>为什么这样写而不是"到片尾标记才抓"：
 *   · 用户点「跳过片尾」时会立刻切集（`skipOutroNow` 直接 emit ended），
 *     那一刻才抓根本来不及；
 *   · 很多源压根没有片尾标记（spiderSkip 为空），只有"时长"可用；
 *   · 有标记时用标记（更精确），没标记时退回时长 —— 取 min 保证两者都覆盖。
 *
 * <p>默认 180 秒的依据：danmu_api 首次抓一集实测 7–12 秒、内置源 1–3 秒，
 * 3 分钟给足余量（连最慢的聚合都抓得完），又不会太早。
 * 可在设置页调（policy.json 的 `danmakuPrefetchLead`）。
 */
const prefetchLead = ref(180)
/** 预取开关（设置页可关，policy.json 的 danmakuPrefetch） */
const prefetchOn = ref(true)
/**
 * 原生播放器（TV ExoPlayer / iOS VLCKit）是否也经后端中转。
 *
 * <p>网页播放器本来就走 `/api/proxy/stream`；原生播放器拿的是源站直链，
 * 配了应用内代理也只有开这个开关才会生效（policy.json 的 playViaProxy）。
 */
const playViaProxy = ref(false)

// ---------------------------------------------------------------- 下集地址预取
// 地址预取整段在 composables/play/playPrefetch.ts；弹幕预取（maybePrefetchNextDanmaku）
// 留在本文件（tests/danmaku-360-tencent.test.ts 锁着它的 token）。
const { maybePrefetchNextPlay, resetPrefetchGuard } = usePlayPrefetch({
  site,
  flag,
  playlist,
  currentIndex,
  isLibraryPlay,
  needsParse,
})

function maybePrefetchNextDanmaku(pos: number, dur: number) {
  // 诊断通道（同 __tvDm 口径）：MCP/面板可读，判断"为什么没预取"
  /*
   * ★ 总时长要用"真实时长"：转码中的 HLS 清单只到已转出的边缘，
   *   video.duration 是边缘值（例如 106 秒），拿它算触发点会永远不到，
   *   下一集弹幕预取等于失效（2026-11-23 片库 10-bit/AC3 实报）。
   *   libraryTotalDuration 由转码结果/真实 duration 提供。
   */
  const total = libraryTotalDuration.value > 0 ? libraryTotalDuration.value : dur
  ;(window as unknown as { __tvPrefetch?: unknown }).__tvPrefetch = {
    on: prefetchOn.value,
    lead: prefetchLead.value,
    idx: currentIndex.value,
    len: playlist.value.length,
    pos: Math.round(pos),
    dur: Math.round(dur),
    total: Math.round(total),
    next: playlist.value[currentIndex.value + 1]?.name || '',
  }
  // 默认不加载弹幕时也不预取：开关关着就不该有任何弹幕请求（2026-12-16 用户口径）
  if (!getPrefs().danmaku) return
  if (!prefetchOn.value) return
  if (!Number.isFinite(pos) || !Number.isFinite(dur) || dur <= 0) return
  const i = currentIndex.value
  if (i < 0 || i + 1 >= playlist.value.length) return
  const next = playlist.value[i + 1]
  if (!next?.name) return
  const key = next.name
  if (prefetchedEp.has(key)) return

  /*
   * triggerAt = min(片尾标记, 时长) - 提前量
   *
   * 片尾标记是"该集开始出片尾字幕的秒数"（源站给），时长是整集长度。
   * 有标记时它一定 ≤ 时长，所以 min 实际取的是标记；没标记时退化成时长。
   */
  const mark = spiderSkip.value.endingStart > 0
    ? spiderSkip.value.endingStart
    : total
  const triggerAt = Math.min(mark, total) - prefetchLead.value
  // 短片（时长 < 提前量）不预取：triggerAt 可能是负数，一进来就抓，没意义
  if (triggerAt <= 0 || pos < triggerAt) return

  prefetchedEp.add(key)
  // fire-and-forget（POST，带副作用；失败静默）。实现见 api.prefetchDanmaku ——
  // 详情页预取第 1 集走同一个函数，避免两处 URL/方法漂移。
  prefetchDanmaku(displayTitle(), next.name, titleYear)
}

/** 读预取配置（policy.json）；失败保持默认，不该挡住播放 */
async function loadPrefetchPolicy() {
  try {
    const p = await fetchPolicy()
    if (typeof p.danmakuPrefetch === 'boolean') prefetchOn.value = p.danmakuPrefetch
    playViaProxy.value = p.playViaProxy === true
    if (typeof p.danmakuPrefetchLead === 'number' && p.danmakuPrefetchLead >= 10) {
      prefetchLead.value = p.danmakuPrefetchLead
    }
  } catch {
    /* 后端未连上：用默认值（开 + 180 秒） */
  }
}
void loadPrefetchPolicy()

/**
 * 跨源兜底命中的那条历史记录（`site` + `vod_id`）。
 *
 * 「从头开始」要把它一起清掉，否则退出再进来又会被同一条记录续播回原位——
 * 表现为"点了从头开始，下次还是跳到 45 分钟"（自查出来的死循环）。
 */
let resumedFromOther: { site: string; vod_id: string } | null = null

/** 恢复上次进度（`loaded` 事件带当前集的真实时长） */
function applyResume(ev?: { duration?: number }) {
  // 新片已 loaded：从这里开始收到的进度才属于当前这一集（见 progressArmed）
  progressArmed = true
  if (resumeApplied) return
  resumeApplied = true
  // 起播成功：落 player.start 后收尾（换 src 时 resumeApplied 会重置，每次起播都记）
  const cur = activeTrace()
  if (cur && cur.scene === 'play' && (!cur.subject?.line || cur.subject.line === flag.value)) {
    addSpan('player.start', true, Math.max(0, Date.now() - loadT0))
    endTrace(true)
    traceHint.value = ''
  }
  let it = vodId ? getProgress({ site, vod_id: vodId }, rawId.value, epName.value, store.privacy) : null
  let from = ''
  /*
   * 跨源兜底（2026-11-16）：A 源失效换 B 源后 `site`/`vod_id` 全变，
   * getProgress 按 `site+vod_id` 必然查不到，用户只能重新找集、拖进度。
   *
   * 判据与详情页一致：片名归一化后完全相等（挡掉解说版/粤语版/第一季），
   * 再用**集号**对齐（三个真实源实测集名是 第01集 / 01 [1080P] / 1，
   * 集名比较必然失败）。集号解析不出来或对不上就不兜底。
   */
  if (!it && vodId) {
    const want = episodeNumber(epName.value)
    if (want) {
      for (const h of findHistoryByTitle(title, store.privacy)) {
        if (h.site === site && h.vod_id === vodId) continue
        if (typeof h.pos !== 'number' || h.pos < 1) continue
        if (episodeNumber(h.ep) !== want) continue
        it = { pos: h.pos, dur: h.dur || 0, at: h.ep_at || 0 }
        from = h.siteName || h.site
        resumedFromOther = { site: h.site, vod_id: h.vod_id }
        break
      }
    }
  }
  /*
   * 时长校验要用**当前这集真实的 duration**，不能只看历史里存的 dur：
   * 跨源兜底时 `it.dur` 是 A 源的（48 分钟），B 源这集可能只有 30 分钟，
   * 照 `pos=40min` 跳过去会直接落到片尾（播完自动下一集）。
   */
  const realDur = Number.isFinite(ev?.duration) && (ev?.duration || 0) > 0 ? ev!.duration! : 0
  let target = 0
  let label = ''
  if (
    it &&
    it.pos > 5 &&
    !(it.dur > 0 && it.pos > it.dur - 10) &&
    !(realDur > 0 && it.pos > realDur - 10)
  ) {
    target = it.pos
    label = from ? `继续播放（来自 ${from}）` : '继续播放'
  }
  // 源站给的起播点（毫秒→秒）也参与比较，取较大的那个。
  // 与 Fongmi 的 VodSkipPolicy 一致：片头跳过本质上也是"从某个位置开始"，
  // 两个都想跳时当然该跳到更靠后的那个。
  if (spiderStartAt.value > target) {
    target = spiderStartAt.value
    label = '开始播放'
  }
  if (target <= 0) return
  /*
   * 片库转码还没转完时，续播位置可能落在"还没转出来"的地方 —— 直接跳过去
   * 就是干等一个不存在的分片（表现为起播即卡）。夹到已转出范围的安全边界。
   */
  if (libraryReadyCap.value > 0 && target > libraryReadyCap.value - 2) {
    target = Math.max(0, libraryReadyCap.value - 3)
    label = '转码进度还没到上次位置'
  }
  if (target <= 0) return
  /*
   * MSE 定位降级兜底（SHELL_MSE_SEEK_BROKEN 打开才走，见 compat/mediaEngine.ts）：
   * 不 seek（一 seek 就把整集弄死），也不弹那条“已从 0:10 继续播放”——
   * 提示条说它继续了、实际从头播，那是真骗人。
   */
  if (!mseSeekSupported()) {
    showMpvNotice(`这个内核不支持跳转，已从头播放（上次看到 ${fmtSec(target)}）`)
    return
  }
  player.value?.seekTo(target)
  resumeTip.value = { at: target, label }
  window.setTimeout(() => (resumeTip.value = null), 8000)
}

function restartFromTop() {
  player.value?.restart()
  resumeTip.value = null
  // 同时清掉已存的进度，否则退出再进来还会"续播"
  if (vodId) clearProgress({ site, vod_id: vodId })
  /*
   * 跨源兜底来的那条也要清：否则"从头开始 → 退出 → 再进来"又被它
   * 续播回原来的位置，用户看到的是"从头开始不生效"（死循环）。
   * A 源已经失效，留着这条进度只会反复干扰。
   */
  if (resumedFromOther) {
    clearProgress(resumedFromOther)
    resumedFromOther = null
  }
}

// ---------------------------------------------------------------- 线路切换
// 换线编排在 composables/play/lineSwitch.ts；路由跳转仍由它发（唯一入口）。
const { switchLine, switchToNextLine } = useLineSwitch({
  router,
  site,
  title,
  vodId,
  flag,
  lines,
  epName,
  currentIndex,
  lineAttempts,
  nextLineCandidate,
  player,
  // 换线走不通时落一条可见错误（否则调用方这边已经是空白页，见 lineSwitch 的注释）
  error,
  // 手动换线会清空失败记录：bump 一次让错误页的候选跟着重算
  onFailedLinesChanged: bumpFailedLines,
  flushToHistory,
})

// ---------------------------------------------------------------- 播放器事件
// 起播/降档/自愈/播放失败/403/重试的翻译在 composables/play/playerEvents.ts。
const {
  onStaleSrc,
  onDownshift,
  onPlayStarted,
  onHighDrop,
  onPlayerError,
  retryFromError,
  onPlayerRetry,
} = usePlayerEvents({
  router,
  tx,
  site,
  rawId,
  flag,
  play,
  error,
  errorSource,
  playError,
  hopError,
  lastPlayKind,
  autoRetryHint,
  transcodeWaiting,
  refreshSeekAt,
  flvFallbackSrc,
  mediaProbe,
  libraryNoDirect,
  isLibraryPlay,
  libraryLib,
  libraryFile,
  libraryStrmUrl,
  libraryIsStrm,
  lines,
  nextLineCandidate,
  player,
  lineHint,
  traceHint,
  showLineHint,
  load,
  switchLine,
  addFailedLine,
  ensureTranscodeProbe,
  tryTranscode,
  tryLibraryTranscode,
  clientCanHevc,
  unwrapProxyUrl,
  showSilentHint,
  failedLinesKey: FAILED_KEY,
  // 重试会清空失败记录：bump 一次，让错误页的「切换到 X」重新算出来
  onFailedLinesChanged: bumpFailedLines,
})

// ---------------------------------------------------------------- 诊断
// 诊断域在 composables/play/diagnosis.ts；这里只注入上下文与动作。
const { diagnosis, explainText, explainBusy, runDiagnosis, applySuggestion } = useDiagnosis({
  router,
  flag,
  lines,
  error,
  errorSource,
  hopError,
  play,
  lastPlayKind,
  switchToNextLine,
  retryFromError,
  tryTranscode,
})

// AI/MCP 动作注册（换线/重试/换集）在 composables/play/actions.ts，挂载与注销随域。
usePlayActions({ flag, lines, playlist, nextLineCandidate, switchLine, retryFromError, switchEpisode })

// ---------------------------------------------------------------- 生命周期

function onHide() {
  flushToHistory(true)
  /*
   * pagehide：页面真的要走（关 TV 端/刷新/退出 WebView）。用 keepalive 发 DELETE，
   * 否则普通 fetch 会随文档卸载被取消，后端 ffmpeg 继续空转（#15）。
   */
  dropActiveTranscodeOnLeave()
}

/**
 * TV 壳在 Activity 关闭/退后台时调（Java 侧 evaluateJavascript）。
 * 只撤"还在跑"的转码；没有活动任务时是空操作。
 */
function cancelTranscodeFromShell() {
  dropActiveTranscodeOnLeave()
}

/**
 * 错误页一出现就跑诊断。
 *
 * 放在 watch 而不是 onPlayerError 里：错误可能来自三条路径
 * （取地址失败 / 播放失败 / 换线后仍失败），三处各自调一次容易漏；
 * 以 error 变成非空为准，一处覆盖全部。
 */
watch(error, (v) => {
  if (v) {
    // 出错后播放器会整页卸载（错误页），sticky src 必须一起清掉：
    // 否则「重试」会先用失败的那条地址挂载播放器，可能在新的 load()
    // 完成前又触发一次播放错误，把重试链路搅乱。
    src.value = ''
    void runDiagnosis()
  } else {
    diagnosis.value = null
    explainText.value = ''
  }
})

/**
 * hopError 晚到时重跑诊断（2026-11-27）。
 *
 * <p>踩过：错误页的诊断卡说「网络超时 / 换一条线路」，主文案却写着
 * 「当前后端没有 ffmpeg」——两个结论互相矛盾。根因是诊断在 error 落地的
 * 那一刻就跑，而那时 hopError（"我们这一跳"失败的真实原因）还没写进去，
 * 规则层只能按"看门狗到期"倒推。hopError 一到就重跑，结论才对得上。
 */
watch(hopError, (v) => {
  if (v && error.value) void runDiagnosis()
})

watch(
  () => route.fullPath,
  () => {
    // 立即作废旧集的转码等待：ensurePlaylist→load 之间还有网络往返，
    // 不能等 load() 才失效（旧等待可能在这几秒里回写）。
    tx.playEpoch++
    // 同一组件内切集：fullPath 变了说明父级会重建组件，
    // 但这里仍然重新解一次参数，避免复用组件时拿到旧值
    flag.value = (route.query.flag as string) || flag.value
    rawId.value = safeDecode((route.query.id as string) || '')
    epName.value = (route.query.ep as string) || ''
    const l = route.query.list as string | undefined
    if (l) playlist.value = parsePlaylist(l)
    resumeApplied = false
    resumeTip.value = null
    // 新的一集要重新计"播过 30 秒"，否则换集后再也不预取下一集
    resetPrefetchGuard()
    // 换线/换集：线路成功标记与看门狗预算重算（#16）
    lineOkNoted = false
    refreshLineWatch()
    // 新片的进度回调要等它 loaded 之后才算数（见 progressArmed）
    progressArmed = false
    // 切集后缓存状态要重置，否则上一集的「已缓存」会显示在这一集上
    cacheState.value = ''
    cachePercent.value = 0
    offlinePlay.value = false
    // 换集/换片要重新允许直连：上一集可能因为容器不支持走了转码
    libraryNoDirect.value = false
    // 编码探测/出路提示都是"这一集"的：切集清掉，新一集重新探测
    mediaProbe.value = null
    clearSilentHint()
    // 转码机会也按集重置：上一集转过/无声检测触发过，下一集是另一个文件，
    // 音轨编码可能完全不同（AAC 直连有声、AC3 无声），不能沿用旧结论
    tx.tried = false
    libraryReadyCap.value = 0
    libraryTotalDuration.value = 0
    libraryAhead.value = 0
    libraryStart.value = 0
    stopLibraryPoll()
    // 必须**先**把线路表加载出来，再取播放地址：
    // load() 里失败时要靠 lines 找下一条候选线路，lines 还空着就只能停在错误页。
    // 实测 AppGet（首线路空 url）、Jianpian（首线路 SSL 失败）都因此卡死。
    void ensurePlaylist()
      .then(() => load())
      .then(() => syncCacheState())
  },
  { immediate: true },
)

window.addEventListener('pagehide', onHide)
/*
 * 返回键关投屏面板：面板自带 role=dialog，Escape 由 document 统一收。
 */
function onDocEscape(e: KeyboardEvent) {
  if (e.key !== 'Escape') return
  if (castPanelOpen.value) closeCast()
}
document.addEventListener('keydown', onDocEscape)
/*
 * 预取诊断入口（只读）。
 *
 * <p>预取的所有失败分支都是静默的，`playPrefetchSize()` 只能告诉你"没命中"，
 * 分不出是"没触发 / 位置没到 / 下标找不到 / 接口返回空 / 需要解析"。
 * 排查时在控制台读 `__playPrefetch()` 就能看到进度回调次数与最近的事件。
 */
;(window as any).__playPrefetch = prefetchDiag
/*
 * TV 壳关闭页面/退后台时的撤销入口。Java 侧在 onDestroy/onStop 里
 * evaluateJavascript 调它 —— WebView 销毁前 pagehide 不保证触发（#15）。
 */
;(window as any).__tvCancelTranscode = cancelTranscodeFromShell
onBeforeUnmount(() => {
  clearSilentHint()
  // 离开播放页：还在等的转码没人要了，停掉后端 ffmpeg（别让它空转到看门狗）
  tx.playEpoch++
  transcodeWaiting.value = false
  if (tx.pendingTranscode) {
    void cancelTranscode(tx.pendingTranscode)
    tx.pendingTranscode = null
  }
  // 已经在边转边看的那份也要撤（#15）；SPA 内跳转时普通 DELETE 就够了
  dropActiveTranscodeOnLeave()
  flushToHistory(true)
  clearTimeout(tx.lineHintTimer)
  // 排队重试的 15 秒定时器不能活到卸载之后，否则会把新页当旧页继续起转
  cancelBusyQueue()
  clearTimeout(tx.busyTimer)
  tx.busyTimer = undefined
  clearTranscodeHint()
  // 离开播放页：mpv 窗口没人接管了，直接收掉（不续播，页面已经走了）
  mpvDisposed = true
  clearTimeout(mpvNoticeTimer)
  stopMpvPoll()
  if (mpvActive) {
    mpvActive = false
    void mpvClose().catch(() => {})
  }
  window.removeEventListener('pagehide', onHide)
  document.removeEventListener('keydown', onDocEscape)
  ;(window as any).__playPrefetch = null
})
</script>

<template>
  <div class="fixed inset-0 bg-black">
    <!--
      整页加载态只在「还没有任何可播地址」时出现（首次进页面 / 出错后重试）。
      换集/换线时 src 保留上一集地址、播放器继续挂载，加载提示改成播放器里的
      浮层（见 #overlay）—— 整页替换会卸载 <video>，PC 上直接丢掉窗口全屏。
    -->
    <div v-if="loading && !src" class="grid h-full place-items-center">
      <div class="text-center">
        <div class="mx-auto h-10 w-10 animate-spin rounded-full border-2 border-white/20 border-t-accent" />
        <p class="mt-4 text-sm text-ink-3">{{ loadingText }}</p>
        <button
          v-if="transcodeWaiting"
          class="mt-5 rounded-full border border-white/25 px-4 py-2 text-sm text-ink-2 transition hover:border-white/40 hover:text-ink"
          @click="cancelTranscodeWait"
        >
          停止等待并取消转码
        </button>
      </div>
    </div>

    <!--
      无 src 时的页面级反馈（片库起播前拦截 / 下载失败）：VideoPlayer 还没挂载，
      #overlay 里的提示条不会出现；有 src 时整段不渲染，真全屏仍只看播放器子树。
    -->
    <div
      v-if="!src && (silentHint || cacheHint)"
      class="pointer-events-none absolute inset-x-0 bottom-20 z-40 flex flex-col items-center gap-2 px-2"
    >
      <SilentHintBar
        v-if="silentHint"
        :text="silentHint"
        :show-transcode="silentHintTranscode"
        @transcode="useTranscodeFromHint"
        @close="clearSilentHint"
      />
      <PlayToastBar v-if="cacheHint" :text="cacheHint" />
      <button
        v-if="silentHint"
        data-testid="play-precheck-back"
        class="pointer-events-auto rounded-full border border-white/25 px-4 py-2 text-sm text-ink-2 transition hover:border-white/40 hover:text-ink"
        @click="router.back()"
      >
        返回
      </button>
    </div>

    <!-- 图集源：manga:// / pics:// 是图片列表，直接走阅读器，不要交给视频播放器 -->
    <ImageListReader
      v-else-if="imageList.length"
      :images="imageList"
      :title="title"
      :header="play?.header"
    />

    <!-- 拿到地址但不是 http，且还没有可播地址（首次进页面）：需要平台专用解析器 -->
    <ParseRequiredState
      v-else-if="needsParser && !src"
      :qualities="qualityList"
      :current-quality="currentQuality"
      :can-switch-line="lines.length > 1"
      @pick-quality="switchQuality"
      @next-line="switchToNextLine"
      @back="router.back()"
    />

    <PlayErrorState
      v-else-if="error"
      :main-text="errorMainText"
      :sub-text="errorSubText"
      :show-guide="isTranscodeUnavailableText(error) || isTranscodeUnavailableText(hopError)"
      :fetch-error="isFetchError"
      :line-attempts="lineAttempts"
      :all-lines-failed="allLinesFailed"
      :diagnosis="diagnosis"
      :explain-text="explainText"
      :explain-busy="explainBusy"
      :next-line-name="nextLineCandidate ? nextLineCandidate.name : ''"
      @retry="retryFromError"
      @next-line="switchToNextLine"
      @back="router.back()"
      @guide="openPlaybackGuide"
      @apply-suggestion="applySuggestion"
    />

    <VideoPlayer
      v-else-if="src"
      ref="player"
      :src="src"
      :total-duration="libraryTotalDuration"
      :ahead-seconds="libraryAhead"
      :ahead-start-seconds="libraryStart"
      :auto-play="!castSession"
      :danmaku-url="danmakuUrl"
      :title="`${title}${epName ? ' · ' + epName : ''}`"
      :episodes="playlist"
      :current-index="currentIndex"
      :new-from-ep="newEps ? newEps.from : 0"
      :lines="lines"
      :line-name="flag"
      :can-switch-line="lines.length > 1"
      :startup-timeout-ms="lineWatch.startup"
      :stall-timeout-ms="lineWatch.stall"
      :auto-retry-hint="autoRetryHint"
      :site="site"
      :vod-id="vodId"
      :media-info="mediaInfo"
      :seek-at="refreshSeekAt"
      :spider-intro="spiderSkip.openingEnd"
      :spider-outro-at="spiderSkip.endingStart"
      :middles="spiderSkip.middles"
      :subs="playSubs"
      :dm-block-words="dmBlockWords"
      :no-audio-fallback="isLibraryPlay"
      @no-audio="onNoAudio(true)"
      @started="onPlayStarted"
      @high-drop="onHighDrop"
      @downshift="onDownshift"
      :mpv-available="canMpv"
      :can-download="canDownloadCurrent"
      :can-download-all="canDownloadAll"
      :can-cast="canCastCurrent"
      :casting="!!castSession"
      :cache-state="cacheState"
      :cache-percent="cachePercent"
      @loaded="applyResume"
      @seek-applied="refreshSeekAt = 0"
      @seek-beyond="onSeekBeyond"
      @seek-unsupported="onSeekUnsupported"
      @stale-src="onStaleSrc"
      @mpv="openMpv"
      @remux="onRemux"
      @ended="onEnded"
      @progress="onProgress"
      @error="onPlayerError"
      @retry="onPlayerRetry"
      @line="switchLine"
      @switch="switchEpisode"
      @download="downloadCurrent"
      @download-all="downloadAll"
      @cast="openCast"
    >
      <!--
        #overlay（2026-11-03）：连播倒计时与投屏面板必须画在播放器子树里。
        真全屏只渲染全屏元素及其后代，挂在外面（原来的位置）会被整个藏掉，
        TV 假全屏下也会被播放器的 z-[100] 压住 —— 表现就是"倒计时点不到"。
      -->
      <template #overlay>
        <!--
          换集/换线/解析中的加载浮层。

          ★ 必须放在播放器子树里：真全屏只渲染全屏元素及其后代，浮层挂在
            PlayView 下（播放器的兄弟节点）会被整个藏掉 —— 表现就是切集后
            画面还停在上一集、没有任何提示。
          ★ 不能用整页 v-if 替换播放器：那会卸载全屏元素，PC(WebView2)
            立刻退出窗口全屏，重建后只能恢复伪全屏（标题栏回不来）。
        -->
        <div
          v-if="loading"
          class="pointer-events-auto absolute inset-0 grid place-items-center bg-black/70 backdrop-blur-sm"
        >
          <div class="text-center">
            <div class="mx-auto h-10 w-10 animate-spin rounded-full border-2 border-white/20 border-t-accent" />
            <p class="mt-4 text-sm text-ink-3">{{ loadingText }}</p>
            <button
              v-if="transcodeWaiting"
              class="mt-5 rounded-full border border-white/25 px-4 py-2 text-sm text-ink-2 transition hover:border-white/40 hover:text-ink"
              @click="cancelTranscodeWait"
            >
              停止等待并取消转码
            </button>
          </div>
        </div>

        <!--
          「音频零解码」出路提示条（AC3/DTS、10-bit、后端无 ffmpeg…）：
          转码是这些场景唯一的有声路径，所以条上带「转码播放」按钮。
          ★ 必须留在 #overlay 里：真全屏只渲染全屏元素及其后代。
        -->
        <!-- 三条底部提示分槽定位：silent bottom-32 / toast bottom-20 / countdown bottom-[11rem]，互不遮挡 -->
        <div
          v-if="silentHint"
          class="pointer-events-none absolute inset-x-0 bottom-32 z-40 flex flex-col items-center gap-2 px-2"
        >
          <SilentHintBar
            :text="silentHint"
            :show-transcode="silentHintTranscode"
            @transcode="useTranscodeFromHint"
            @close="clearSilentHint"
          />
        </div>

        <!--
          换线/解析、转码起播的轻提示：纯文本 toast，自带定时消失（5–6s / 8s），所以不给按钮；
          ★ 位置比 SilentHintBar 低一行，且必须留在 #overlay 里（真全屏只渲染全屏元素及其后代）。
        -->
        <div v-if="lineHint || transcodeHint || mpvNotice" class="pointer-events-none absolute inset-x-0 bottom-20 z-40 flex flex-col items-center gap-2 px-2">
          <PlayToastBar v-if="lineHint" :text="lineHint" />
          <PlayToastBar v-if="transcodeHint" :text="transcodeHint" />
          <PlayToastBar v-if="mpvNotice" :text="mpvNotice" />
        </div>

        <!-- 投屏中：遥控条（进度 / 暂停 / 停止）。离开播放页不停止投屏。 -->
        <CastRemote
          v-if="castSession"
          :device-name="castSession.device.name"
          :position="castPosition"
          :duration="castDuration"
          :state="castState"
          :seek-max="castSeekMax"
          :lost="castLost"
          :stall="castStall"
          :error="castError"
          @toggle="castToggle"
          @seek="onCastSeek"
          @stop="stopCast()"
          @close="stopCast(false)"
        />

        <!-- 连播倒计时：播完到点自动下一集，可取消 -->
        <div
          v-if="countdown"
          class="pointer-events-none absolute inset-x-0 bottom-[11rem] z-40 flex flex-col items-center gap-2 px-2"
        >
          <EpisodeCountdown
            :left="countdown.left"
            :next-name="nextEpName"
            @play-now="playNextNow"
            @cancel="cancelCountdown"
          />
        </div>

        <!-- 投屏面板：设备列表 + 状态。宽屏（非 TV）锚到触发按钮，窄屏/TV 居中 -->
        <CastPanel
          v-if="castSearching || castGroups.length || castMsg"
          :searching="castSearching"
          :busy="castBusy"
          :groups="castGroups"
          :msg="castMsg"
          :anchored="castPanelAnchored"
          :panel-style="castPanelStyle"
          :last-key="castLastKey"
          @close="closeCast"
          @pick="castTo"
        />

        <!-- 投屏成功提示：画在 overlay 里，全屏也看得见；面板随后自动收起 -->
        <div
          v-if="castToast"
          data-testid="play-cast-toast"
          class="pointer-events-none absolute left-1/2 top-4 z-[140] -translate-x-1/2 rounded-full bg-black/85 px-4 py-1.5 text-xs text-ink shadow-2xl backdrop-blur"
        >
          {{ castToast }}
        </div>
      </template>
    </VideoPlayer>

    <!--
      兜底：既没有地址、也没有错误、还不在加载 —— 把模板所有分支都落空。

      ★ 2026-12-18 实机（错误页点「切换到「X」」，3/3 复现）：换线后 POST play 200、
        line/probe 200，之后既没 src 也没 error，`loading` 又已经被 load() 的
        finally 置回 false —— `v-if` 链全假，整页只剩窗口控制条（纯黑）。
        自动换线那条路径更隐蔽：它先把 error 清空、只留一个 autoRetryHint，
        而那段提示**渲染在播放器里**，没有 src 就没有播放器，于是提示也一起消失。

      所以这里必须有一个"有反馈、能退出"的兜底分支：至少给出加载、返回、重试。
      （load() 里另有一条 3 秒兜底，把长期没有地址的状态转成错误页。）
    -->
    <div v-else data-testid="play-pending" class="grid h-full place-items-center px-6">
      <div class="max-w-md text-center">
        <div class="mx-auto h-10 w-10 animate-spin rounded-full border-2 border-white/20 border-t-accent" />
        <p class="mt-4 text-sm text-ink-2">
          {{ autoRetryHint || loadingText || '正在准备播放…' }}
        </p>
        <p class="mt-1.5 text-xs text-ink-3">
          换线路/换集后还没拿到可播地址。可以重试，或返回上一页。
        </p>
        <div class="mt-5 flex flex-wrap items-center justify-center gap-2">
          <button
            data-testid="play-pending-retry"
            class="rounded-md bg-white/10 px-4 py-2 text-sm transition hover:bg-white/16"
            @click="retryFromError"
          >
            重试
          </button>
          <button
            data-testid="play-pending-back"
            class="rounded-md bg-white/8 px-4 py-2 text-sm text-ink-2 transition hover:bg-white/14"
            @click="router.back()"
          >
            返回
          </button>
        </div>
      </div>
    </div>

    <!--
      两台设备抢 4K 硬转（2026-11-23）：后端只放行一路，第二路会回 hw_busy。
      直接丢错误页等于逼用户换片；这里给"排队等"和"降 1080p"两个真实选择。
    -->
    <div
      v-if="busyHint"
      data-busy-hint
      class="absolute bottom-[15rem] left-1/2 z-40 flex max-w-[94%] -translate-x-1/2 items-center gap-3 whitespace-nowrap rounded-xl border border-white/10 bg-black/88 px-4 py-2.5 text-sm text-ink shadow-2xl backdrop-blur-xl"
    >
      <span class="min-w-0 text-ink-2">
        {{ busyRetrying
          ? `排队中：另一台设备正在转 4K（已重试 ${busyRetries} 次，每 15 秒一次）`
          : '另一台设备正在转 4K' }}
      </span>
      <button
        v-if="!busyRetrying"
        class="shrink-0 rounded-md bg-accent px-3 py-1.5 text-xs font-medium whitespace-nowrap text-on-accent transition hover:bg-accent-dim"
        @click="startBusyQueue"
      >
        排队重试
      </button>
      <button
        v-else
        class="shrink-0 rounded-md bg-white/10 px-3 py-1.5 text-xs font-medium whitespace-nowrap text-ink-2 transition hover:bg-white/20"
        @click="cancelBusyQueue"
      >
        取消排队
      </button>
      <button
        v-if="lowerLine"
        class="shrink-0 rounded-md bg-accent/15 px-3 py-1.5 text-xs font-medium whitespace-nowrap text-accent transition hover:bg-accent/25"
        @click="switchToLowerLine"
      >
        换 {{ lowerLine }}
      </button>
      <button class="shrink-0 text-xs text-ink-3 transition hover:text-ink" @click="cancelBusyQueue">
        ✕
      </button>
    </div>

    <!--
      续播提示 / 起播选择。
        控制栏就选不到了。改为 applyResume 后主动把焦点落到「从头开始」上
        （见 applyResume 里的 focusResumeBar），用户想改就按 ok，
        不想要就按方向键离开——提示 8 秒后自己消失。
    -->
    <div
      v-if="resumeTip"
      data-resume-bar
      class="absolute bottom-[19rem] left-1/2 z-40 flex -translate-x-1/2 items-center gap-3 rounded-full bg-black/85 px-4 py-2 text-xs text-ink tv-on-dark shadow-2xl backdrop-blur"
    >
      <span>已{{ resumeTip.label === '开始播放' ? '跳到' : '从' }} {{ Math.floor(resumeTip.at / 60) }}:{{
        String(Math.floor(resumeTip.at % 60)).padStart(2, '0')
      }} {{ resumeTip.label || '继续播放' }}</span>
      <button class="rounded bg-white/15 px-2 py-0.5 hover:bg-white/25" @click="restartFromTop">
        从头开始
      </button>
      <button class="text-ink-3 hover:text-ink" @click="resumeTip = null">✕</button>
    </div>

  </div>
</template>
