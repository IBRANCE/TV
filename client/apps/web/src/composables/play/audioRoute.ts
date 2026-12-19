/**
 * 音频路由 + 自愈域：解码能力表、转码能力探测、「音频零解码」的出路分配、
 * 高丢帧自愈的重试安排。
 *
 * 从 `views/PlayView.vue` 原样搬出（行为未改）：只把外部依赖改成显式
 * `deps` 注入；静音提示条状态（silentHint / silentHintTranscode / 计时器）
 * 随域走。起转入口由转码域提供、由播放页注入 —— 两个域互相要对方的入口，
 * 由播放页用惰性闭包打破构造顺序，模块之间不互相 import。
 */
import { ref } from 'vue'
import type { ComputedRef, Ref } from 'vue'
import { fetchMediaProbe, transcodeAvailable } from '@/api/library'
import type { MediaProbeResult } from '@/api/library'
import { isAndroid } from '@/compat/ua'
import { isHi10p, resolvePlaybackRoute, webviewAudioCodecs } from '@/utils/playRoute'
import { detectCodecCaps } from '@/utils/codecCaps'
import { getPrefs, setPref } from '@/stores/prefs'
import type { PlayResult } from '@/api/types'
import { dbg } from './common'
import type { PlayTx } from './tx'

/** 音频路由域的外部依赖：播放页状态 + 转码域入口 */
export interface AudioRouteDeps {
  tx: PlayTx
  play: Ref<PlayResult | null>
  loading: Ref<boolean>
  error: Ref<string>
  playError: Ref<string>
  hopError: Ref<string>
  mediaProbe: Ref<MediaProbeResult | null>
  isLibraryPlay: ComputedRef<boolean>
  libraryLib: ComputedRef<string>
  libraryFile: ComputedRef<string>
  libraryDirect: ComputedRef<string>
  libraryStrmUrl: Ref<string>
  libraryNoDirect: Ref<boolean>
  player: Ref<{ stop?: () => void; pauseSilent?: () => void } | undefined>
  // ---- 动作（播放页注入）----
  tryTranscode: (src: string, copy?: boolean, repair?: boolean, startAt?: number, allowHevc?: boolean) => Promise<void>
  tryLibraryTranscode: (lib: string, file: string, copy?: boolean, repair?: boolean, startAt?: number, allowHevc?: boolean) => Promise<void>
  onHighDrop: (p: {
    dropped: number
    total: number
    ratio: number
    levelUrl?: string
    height?: number
  }) => void
}

export function useAudioRoute(deps: AudioRouteDeps) {
  const {
    tx, play, loading, error, playError, hopError, mediaProbe, isLibraryPlay, libraryLib,
    libraryFile, libraryDirect, libraryStrmUrl, libraryNoDirect, player,
  } = deps
  const { tryTranscode, tryLibraryTranscode, onHighDrop } = deps
/** WebView 解码能力表（分配决策的输入；按端差异收敛在这里） */
const WEBVIEW_VIDEO_CODECS_TV = ['h264', 'hevc']
const WEBVIEW_VIDEO_CODECS_DESKTOP = ['h264']
/**
 * 实测能力（2026-11-24 降画质实报）：只在 Chromium/Android WebView 里探，
 * 探测不到（Safari/SSR/老内核）就退回上面的硬编码表 —— 不回归。
 */
const codecCaps = detectCodecCaps()
function audioCodecsNow(): string[] {
  return codecCaps.probed ? codecCaps.audio : webviewAudioCodecs()
}
function videoCodecsNow(): string[] {
  if (codecCaps.probed) return codecCaps.video
  return isAndroid() ? WEBVIEW_VIDEO_CODECS_TV : WEBVIEW_VIDEO_CODECS_DESKTOP
}
/** 组一次路由输入，避免四处调用各写一遍 */
function routeInput(probe: Parameters<typeof resolvePlaybackRoute>[0]['probe']) {
  return {
    probe,
    audioCodecs: audioCodecsNow(),
    videoCodecs: videoCodecsNow(),
    hasNative: false,
    preferNativeOnSilent: false,
    transcodeAvailable: transcodeOk.value,
    caps: codecCaps,
    nativeCaps: codecCaps,
    // remux 只对片库开：在线源 copy 成 HLS 的时间戳风险大、4K copy 带宽也高
    allowRemux: isLibraryPlay.value,
  }
}
/** 客户端能否解 HEVC：repair 的输出编码门禁（低端 TV 只出 H.264） */
function clientCanHevc(): boolean {
  if (!codecCaps.probed) return false
  return codecCaps.video.includes('hevc') || codecCaps.highBitVideo.includes('hevc')
}

/** 后端有没有 ffmpeg；null = 还没探测过 */
const transcodeOk = ref<boolean | null>(null)

async function ensureTranscodeProbe(): Promise<boolean> {
  /*
   * true 是稳定事实（装了就是装了）→ 短路，不再问。
   * false / null 都可能变（ffmpeg 插件刚装好、后端刚起来）→ 每次都重新问，
   * 由 api/library.ts 的 30 秒 TTL 挡掉重复请求。
   */
  if (transcodeOk.value === true) return true
  let v: boolean | null = null
  try {
    v = await transcodeAvailable()
  } catch {
    v = null
  }
  /*
   * null = 没问到（网络失败 / 老后端）。**按"可用"处理**，保持旧行为：
   * 真不能转的时候后端会回 502 + 人话 msg；把桌面端误判成"不支持"
   * 反而是新引入的伤害（2026-11-27 回归审查）。
   */
  if (v === null) return true
  transcodeOk.value = v
  return v
}

/** 「音频零解码」出路提示条；带原生按钮时不清计时 */
const silentHint = ref('')
function showSilentHint(text: string, _withNative = false, withTranscode = false) {
  clearTimeout(silentHintTimer)
  silentHint.value = text
  silentHintTranscode.value = withTranscode && isLibraryPlay.value && !!libraryLib.value && !!libraryFile.value
  if (!silentHintTranscode.value) {
    silentHintTimer = window.setTimeout(() => (silentHint.value = ''), 8000)
  }
}

/**
 * 提示条上的「转码播放」按钮（2026-11-23 实报）：设备没有 Dolby 解码
 * （模拟器 / 无授权的盒子）时原生播放也没音，转码（AAC）是唯一有声路径 ——
 * 不能只给「原生播放」一条死路。
 */
const silentHintTranscode = ref(false)
let silentHintTimer: number | undefined

/** 切集/换线时把出路提示条连同计时器一起清掉（原来在主文件里逐行清） */
function clearSilentHint() {
  clearTimeout(silentHintTimer)
  silentHint.value = ''
  silentHintTranscode.value = false
}

/**
 * 直连「有画面、零音频」——音轨编码是内核没有解码器的（AC3/E-AC3/DTS）。
 *
 * <p>错误兜底接不到这种情况：起播全程无 MediaError，播放器一切正常，
 * 用户只是听不到（2026-11-21 投影仪实报《武林外传》h264+AC3：TV WebView
 * 直连，画面正常、dumpsys 里连播放器登记都没有）。这类文件的唯一出路
 * 与直连失败一样：转码。
 *
 * <p>只在片库直连启用（no-audio-fallback 只传了 isLibraryPlay）：
 * 点播走 hls.js/MSE，音频本来就是 AAC，不存在这条路径。
 */
/**
 * 「音频零解码」的统一出口：运行时检测（no-audio 事件）与编码预判
 * （probe 命中超纲）都落到这里，由 {@link resolvePlaybackRoute} 分配：
 *   · TV 壳 + 用户开了「无声自动用原生」→ 直接切原生播放器（设备解 AC3/DTS）
 *   · TV 壳（默认提示式）→ 提示条给「原生播放」按钮，不自动打断
 *   · 其余（PC/网页）→ 后端转码（能力预检后），预检失败也落到原生提示
 */
function onNoAudio(zeroAudio = false) {
  dbg('onNoAudio', 'tt=' + tx.tried, 'nd=' + libraryNoDirect.value)
  if (tx.tried || libraryNoDirect.value) {
    /*
     * 已经在转/已决定不转：只补一条提示。
     * ★ 但**不能覆盖已有的按钮提示**（2026-11-23 实测踩过）：检测是周期性的，
     *   第二次回调会把「原生/转码」按钮条换成无按钮文本条，8 秒后自清 ——
     *   用户刚看到按钮就没了，点不到。已有提示时直接忽略。
     */
    if (!libraryNoDirect.value && !silentHint.value) {
      showSilentHint('该文件音轨网页解不了（AC3/DTS），建议换一条线路或用 MP4/HLS 源')
    }
    return
  }
  if (!isLibraryPlay.value) {
    /*
     * 点播直链音轨超纲（站点给 mp4+AC3 直链的场景）：与错误兜底同链路，
     * 走 src 式转码（能力预检后），没有直链就只提示换线路。
     */
    tx.tried = true
    const u = typeof play.value?.url === 'string' ? play.value.url : ''
    void ensureTranscodeProbe().then((ok) => {
      if (!ok || !/^https?:/i.test(u)) {
        showSilentHint('该线路音轨网页解不了（AC3/DTS），建议换一条线路')
        return
      }
      void tryTranscode(u)
    })
    return
  }
  if (!libraryLib.value || !libraryFile.value) return
  /*
   * ★ 运行时已确认「音频零解码」（这是比 probe 更硬的证据）：决策输入必须
   *   伪造为超纲 —— probe=null 时 resolvePlaybackRoute 会返回 direct（未探测
   *   按"交给运行时兜底"），而此刻兜底已经响了，不能再回 direct（实测：
   *   .76 上老后端无 probe 端点 → 检测触发却什么都不发生）。
   */
  const route = resolvePlaybackRoute(
    routeInput(
      mediaProbe.value && mediaProbe.value.ok
        ? {
            ...mediaProbe.value,
            // 运行时"零解码"是比 probe 更硬的证据：probe 说 AAC 也要按超纲处理
            acodec: zeroAudio ? 'ac3' : mediaProbe.value.acodec,
          }
        : { acodec: 'ac3' },
    ),
  )
  /*
   * 记忆化选择（2026-11-23 实报「每次进都弹提示」）：用户点过一次提示条上的
   * 按钮就按记忆直接执行，不再每集重复询问 —— 设备能力不会变。
   */
  const remembered = getPrefs().silentAction
  const effective: typeof route =
    route === 'native-hint' && remembered === 'native'
      ? 'native'
      : route === 'native-hint' && remembered === 'transcode'
        ? 'transcode'
        : route
  dbg('route', route, 'eff=' + effective, 'remembered=' + String(remembered))
  /*
   * remux：视频能解、只有音频超纲 → 让后端把视频原样 copy、音频转 AAC。
   * 画面零损失（4K 不再被砍成 1080p），代价是带宽（4K copy 较高，片库局域网可承受）。
   */
  if (effective === 'remux') {
    tx.tried = true
    void ensureTranscodeProbe().then((ok) => {
      if (!ok) {
        showSilentHint('后端不支持转码，建议换一条线路或用 MP4/HLS 源')
        return
      }
      // `.strm` 的目标是外部 URL，走点播式 remux（视频 copy + 音频 AAC）
      if (libraryStrmUrl.value) {
        void tryTranscode(libraryStrmUrl.value, true)
        return
      }
      if (!libraryLib.value || !libraryFile.value) return
      void tryLibraryTranscode(libraryLib.value, libraryFile.value, true)
    })
    return
  }
  if (effective === 'native-hint') {
    tx.tried = true
    showSilentHint(
      `该文件音轨（${(mediaProbe.value?.acodec || 'AC3').toUpperCase()}）网页解不了，建议转码播放或换线路`,
      false,
      true,
    )
    return
  }
  /*
   * H.264 Hi10P：转码是唯一出路（WebView 与电视硬解的共同盲区），但 RK3566
   * 软解+软编实测 0.34x，播 1 秒要转 3 秒 —— **边转边看必然卡死**。
   * HEVC Main10/AV1 10-bit 不在这里：它们要么直连、要么原生，轮不到这条提示。
   */
  if (effective === 'transcode') {
    const hi10p = isHi10p(mediaProbe.value || {})
    // 10-bit 是"这集文件"的属性，不是一次性选择：每次都提示（按钮仍可强行转码）
    if (hi10p) {
      tx.tried = true
      // 起播前拦截的路径不会有播放器加载遮罩收尾，这里手动收掉
      loading.value = false
      error.value = ''
      playError.value = ''
      // ★ 直连必崩（PIPELINE_ERROR_DECODE）：立刻停掉 <video>，否则解码错误
      //   会把错误页盖在提示条下面（2026-11-23 实测：冷探测第一次进必现）
      libraryNoDirect.value = true
      player.value?.stop?.()
      showSilentHint('10-bit 片源，转码约 0.3 倍速，建议换 8-bit 源', false, true)
      return
    }
  }
  // transcode：能力预检后再起转（TV 本机执行模式没有 ffmpeg，直接给原生引导）
  tx.tried = true
  void ensureTranscodeProbe().then((ok) => {
    if (!ok) {
      showSilentHint('后端不支持转码，建议换一条线路或用 MP4/HLS 源')
      return
    }
    // `.strm`：转码源是它指向的外部地址，不是库里的文本文件（#6）
    if (libraryStrmUrl.value) {
      void tryTranscode(libraryStrmUrl.value)
      return
    }
    /*
     * ② WebDAV 片库的直链是**外网 src**（handleLibraryTranscode 对 WebDAV
     *   直接 400，只认 lib+path），lib+path 那条会失败 —— 判据：direct 不是
     *   自家 /api/library/stream 形态时改走点播式 src 转码（同一后端能力）。
     */
    const direct = libraryDirect.value
    if (/^https?:/i.test(direct) && !direct.includes('/api/library/stream')) {
      void tryTranscode(direct)
      return
    }
    void tryLibraryTranscode(libraryLib.value, libraryFile.value)
  })
}

/** 提示条上的「转码播放」（2026-11-23）：
 * 设备没有 Dolby 解码时，转码（AAC）是唯一有声路径。
 */
/**
 * 提示条上的「转码播放」（2026-11-23）：
 * 设备没有 Dolby 解码时原生也没音，转码出 AAC 才有声。与 onNoAudio 的
 * transcode 分支同一链路：能力预检 → WebDAV 直链走 src 式、其余走 lib+path。
 */
function useTranscodeFromHint() {
  dbg('clickTranscode')
  clearTimeout(silentHintTimer)
  silentHint.value = ''
  silentHintTranscode.value = false
  // ★ 不能用 transcodeTried 当守卫（2026-11-23 实测踩过）：提示条由
  //   onNoAudio 的 native-hint 分支弹出，那个分支已经把 transcodeTried
  //   置真（防重复分配），于是按钮点了直接 return —— 表现就是"点了没反应"。
  //   按钮是用户显式选择，必须放行。
  if (!isLibraryPlay.value) return
  if (!libraryLib.value || !libraryFile.value) return
  tx.tried = true
  // 记住选择：下集直接转码，不再弹提示（设备没有 Dolby 时这就是最优路径）
  setPref('silentAction', 'transcode')
  libraryNoDirect.value = true
  player.value?.pauseSilent?.()
  void ensureTranscodeProbe().then((ok) => {
    if (!ok) {
      tx.tried = false
      showSilentHint('后端不支持转码；该文件音轨网页解不了，建议换一条线路')
      return
    }
    // `.strm` 指向外部地址：转码源是 target URL，不能按片库文件走（#6）
    if (libraryStrmUrl.value) {
      void tryTranscode(libraryStrmUrl.value)
      return
    }
    const direct = libraryDirect.value
    if (/^https?:/i.test(direct) && !direct.includes('/api/library/stream')) {
      void tryTranscode(direct)
      return
    }
    void tryLibraryTranscode(libraryLib.value, libraryFile.value)
  })
}

/**
 * 编码探测（后端 ffprobe 一次并缓存）。片库起播后异步拉，拿到就预判：
 * 命中超纲不等运行时检测，直接进分配（TV 原生 / 转码）。
 */
async function fetchProbeRoute() {
  // `.strm` 不是媒体文件，ffprobe 读不出编码（#6）；交给运行时检测
  if (libraryStrmUrl.value) return
  if (!isLibraryPlay.value || !libraryLib.value || !libraryFile.value) return
  // ★ 用「还是同一个 lib+file」判定结果是否作废，不用 epoch（2026-11-23 实测：
  //   挂载期的重复 load 会抬 epoch，把首个 probe 结果丢掉 → 预判形同虚设，
  //   只能等 ~10 秒后的运行时检测，用户看到的就是"提示条姗姗来迟"）
  const lib = libraryLib.value
  const file = libraryFile.value
  const p = await fetchMediaProbe(lib, file)
  if (!p?.ok) return
  if (!isLibraryPlay.value || libraryLib.value !== lib || libraryFile.value !== file) return
  mediaProbe.value = p
  dbg('probe', JSON.stringify({ a: p.acodec, v: p.vcodec, pf: p.pixfmt }))
  if (tx.tried || libraryNoDirect.value) return
  const route = resolvePlaybackRoute(routeInput(p))
  if (route === 'direct') return
  onNoAudio()
}

/**
 * 把后端的代理地址还原成源站真实地址。
 *
 * 为什么需要：hls.js 的 `levels[i].url` 可能是 `/api/proxy/stream?url=...`
 * （后端把变体清单也代理了），把它交给转码会被 SSRF 防线拒掉（回环地址），
 * 自愈就会失败并把用户丢到错误页。取 url 参数里的真实变体地址才对。
 */
function unwrapProxyUrl(u: string): string {
  try {
    const x = new URL(u, location.origin)
    if (x.pathname === '/api/proxy/stream') {
      const real = x.searchParams.get('url') || ''
      if (/^https?:/i.test(real)) return real
    }
  } catch {
    /* 解析失败就用原值 */
  }
  return u
}

/**
 * 这些失败是"暂时性"的（上游探测超时/限流/分片抖动），值得 15 秒后重试；
 * no_repair_encoder 是硬条件，重试也没用。
 */
function canRetryRepair(code?: string): boolean {
  return code === 'probe_failed' || code === 'source_timeout' || code === 'timeout'
    || code === 'stalled' || code === 'short_output'
}

/** 安排一次自愈重试（最多 3 次，间隔 15 秒） */
function scheduleHealRetry() {
  const ep = tx.playEpoch
  tx.healRetryAt = Date.now() + 15_000
  tx.tried = false
  showSilentHint('修复暂时失败（片源探测超时/上游限流），15 秒后自动重试', false, false)
  window.setTimeout(() => {
    if (ep !== tx.playEpoch) return
    if (tx.healPayload) void onHighDrop(tx.healPayload)
  }, 15_500)
}
  return {
    silentHint,
    silentHintTranscode,
    showSilentHint,
    clearSilentHint,
    transcodeOk,
    ensureTranscodeProbe,
    onNoAudio,
    useTranscodeFromHint,
    fetchProbeRoute,
    unwrapProxyUrl,
    canRetryRepair,
    scheduleHealRetry,
    audioCodecsNow,
    videoCodecsNow,
    routeInput,
    clientCanHevc,
  }
}
