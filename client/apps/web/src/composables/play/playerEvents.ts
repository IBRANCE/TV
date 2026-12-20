/**
 * 播放器事件 → 播放页动作：起播、慢源降档、丢帧自愈、播放失败、403 换地址、重试。
 *
 * 从 `views/PlayView.vue` 原样搬出（行为未改）：本域只做"事件翻译"，真正的
 * 转码/换线/落盘由播放页以回调注入（依赖方向永远是域 → 主文件）。
 *
 * ★ 域内不复制任何状态：可变的控制流标记走调用方传入的 `tx` 盒子
 *   （见 PlayView 里 tx 的注释），响应式状态一律是注入的 ref。
 */
import { computed } from 'vue'
import type { ComputedRef, Ref } from 'vue'
import type { Router } from 'vue-router'
import { fetchPlay, proxyStream } from '@/api'
import { firstPlayUrl } from '@/api/playExtras'
import { activeTrace, addSpan, endTrace, lastFailHint } from '@/trace'
import { dbg } from './common'
import type { PlayResult } from '@/api/types'
import { isHi10p } from '@/utils/playRoute'
import { fmtSeekClock } from '@/utils/transcodeSeek'
import { failureStartAt, isPlayErrorPayload, shouldTranscode, type PlayErrorKind, type PlayErrorPayload } from '@/utils/playError'
import type { PlayTx } from './tx'

/** 403 刷新回包只认发起时的那一集/线路；await 期间换集必须整轮作废 */
let staleEpoch = 0
let staleRawId = ''
let staleFlag = ''

export interface PlayerEventsDeps {
  router: Router
  tx: PlayTx
  site: string
  rawId: Ref<string>
  flag: Ref<string>
  play: Ref<PlayResult | null>
  error: Ref<string>
  errorSource: Ref<'fetch' | 'play'>
  playError: Ref<string>
  hopError: Ref<string>
  lastPlayKind: Ref<PlayErrorKind | ''>
  autoRetryHint: Ref<string>
  transcodeWaiting: Ref<boolean>
  refreshSeekAt: Ref<number>
  flvFallbackSrc: Ref<string>
  mediaProbe: Ref<{ ok?: boolean; acodec?: string; vcodec?: string; pixfmt?: string } | null>
  libraryNoDirect: Ref<boolean>
  isLibraryPlay: Ref<boolean>
  libraryLib: Ref<string>
  libraryFile: Ref<string>
  libraryStrmUrl: Ref<string>
  lines: Ref<Array<{ name: string; episodes: Array<{ name: string; url: string }> }>>
  nextLineCandidate: ComputedRef<{ name: string } | null>
  player: Ref<{ getTime?: () => number; stop?: () => void; pauseSilent?: () => void } | undefined>
  lineHint: Ref<string>
  // ---- 动作（主文件注入）----
  load: () => void
  switchLine: (name: string, opts?: { auto?: boolean }) => void
  addFailedLine: (name: string, weight?: number, human?: string) => void
  ensureTranscodeProbe: () => Promise<boolean>
  tryTranscode: (src: string, copy?: boolean, repair?: boolean, startAt?: number, allowHevc?: boolean) => Promise<void>
  tryLibraryTranscode: (lib: string, file: string, copy?: boolean, repair?: boolean, startAt?: number, allowHevc?: boolean) => Promise<void>
  clientCanHevc: () => boolean
  unwrapProxyUrl: (u: string) => string
  showSilentHint: (text: string, withNative?: boolean, withTranscode?: boolean) => void
  /** 失败线路落在 sessionStorage 里的键（重试时清空） */
  failedLinesKey: string
  /**
   * 清空「已试过线路」后通知播放页重算候选（sessionStorage 不是响应式的）。
   *
   * <p>实测（2026-12-18）：重试清掉失败记录后 `nextLineCandidate` 仍返回缓存值，
   * 于是错误页永远没有「切换到 X」按钮，用户只能反复点重试。
   */
  onFailedLinesChanged?: () => void
  /** 链路提示（traceHint 是播放页的 ref，失败时写一句） */
  traceHint: Ref<string>
  showLineHint: (name: string) => void
  libraryIsStrm: Ref<boolean>
}

export function usePlayerEvents(deps: PlayerEventsDeps) {
  const {
    router, tx, site, rawId, flag, play, error, errorSource, playError, hopError, lastPlayKind,
    autoRetryHint, transcodeWaiting, refreshSeekAt, flvFallbackSrc, mediaProbe, libraryNoDirect,
    isLibraryPlay, libraryLib, libraryFile, libraryStrmUrl, lines, nextLineCandidate, player, lineHint,
    traceHint, libraryIsStrm,
  } = deps
  const {
    load, switchLine, addFailedLine, ensureTranscodeProbe, tryTranscode, tryLibraryTranscode,
    clientCanHevc, unwrapProxyUrl, showSilentHint, failedLinesKey, showLineHint,
    onFailedLinesChanged,
  } = deps
  const FAILED_KEY = failedLinesKey

/**
 * 源地址中途过期（403）→ 重新调 play 拿新 token，在原位置续播。
 *
 * 只在"已经成功播过分片后遇到 403"时由播放器触发（见 VideoPlayer 的 stale-src），
 * 每条源一次；刷新失败就落回原来的换线/报错流程。
 */
async function onStaleSrc(p: { at: number; http: number }) {
  if (!site || !rawId.value) return
  // 同一集/线路只刷一次；换集/换线要能抢过旧请求，避免旧请求占着 busy 不放
  if (tx.staleBusy && rawId.value === staleRawId && flag.value === staleFlag) return
  tx.staleBusy = true
  staleRawId = rawId.value
  staleFlag = flag.value
  const myEpoch = ++staleEpoch
  const myRawId = rawId.value
  const myFlag = flag.value
  try {
    const r = await fetchPlay(site, myFlag, myRawId)
    if (myEpoch !== staleEpoch || rawId.value !== myRawId || flag.value !== myFlag) return
    const fresh = firstPlayUrl(r)
    if (!r || !fresh) throw new Error('empty url')
    /*
     * 需要解析的线路（token 过期后源又给回分享页）：新地址直接塞给播放器
     * 只会再 403 一次并换线。重走 load() 的完整解析链；它会把 seek 点清零，
     * 所以同步段执行完后再把位置补回去（之后由播放器 seek-applied 清零）。
     */
    if (r.parse === 1 || !/^https?:/i.test(fresh)) {
      const pending = load()
      refreshSeekAt.value = p.at > 1 ? p.at : 0
      await pending
      if (myEpoch !== staleEpoch || rawId.value !== myRawId || flag.value !== myFlag) return
      // load() 自己失败/换线时不要用"已刷新"盖住错误页
      if (error.value || !firstPlayUrl(play.value)) return
    } else {
      refreshSeekAt.value = p.at > 1 ? p.at : 0
      // 换源交给播放器（它监听 src 变化重建 hls；onLoaded 时按 seekAt 回到原位置）
      play.value = r
    }
    autoRetryHint.value = '播放地址已刷新，继续播放'
    window.setTimeout(() => {
      if (myEpoch === staleEpoch && autoRetryHint.value === '播放地址已刷新，继续播放') autoRetryHint.value = ''
    }, 6000)
  } catch {
    /* 刷新失败：不打断，交给原错误流程换线 */
  } finally {
    window.setTimeout(() => {
      if (myEpoch === staleEpoch) tx.staleBusy = false
    }, 10_000)
  }
}
/**
 * 慢源自动降档提示（2026-12-05）：只提示一次、不打断播放。
 * 不走 autoRetryHint（那是"这条线挂了"的语义），走 lineHint 轻提示。
 */
function onDownshift(p: { height: number }) {
  // 文案要说清"临时"和"会自己回来"：hls.js 在带宽恢复后会自动升回原档，
  // 用户不需要手动操作（2026-12-05 用户要求有体验感、别像出了故障）。
  lineHint.value = p.height > 0
    ? `网络较慢，已临时降到 ${p.height}P，网络恢复后自动切回`
    : '网络较慢，已临时降低清晰度，网络恢复后自动切回'
  clearTimeout(tx.lineHintTimer)
  tx.lineHintTimer = window.setTimeout(() => (lineHint.value = ''), 4000)
}

/**
 * T3（2026-12-05）：画面真的出来了 → 错误页无条件撤。
 *
 * <p>妈祖案例：西瓜失败留下的错误状态盖住了已经播起来的量子线。
 * 以前错误页只在"换线也失败"时才撤；现在只要 started（playing）就来一次，
 * 任何陈旧的失败状态都清掉——正常播放是最高优先级的事实。
 */
function onPlayStarted() {
  error.value = ''
  playError.value = ''
  hopError.value = ''
  autoRetryHint.value = ''
  transcodeWaiting.value = false
}

/**
 * 高丢帧自愈（2026-11-24）。
 *
 * 某些 4K 源的分片时间轴有缝（实测每片边界丢 1 帧、整集 874 片），Chromium
 * 渲染器只能靠丢帧追赶媒体时钟 → 25fps 只出 18fps，肉眼"一顿一顿"。
 * 这里切到后端"原画转封装"：视频 copy（画面零损失），由 ffmpeg 重新切分片、
 * 重排时间轴；从当前位置续播。
 *
 * 只对点播直链生效：片库已走 remux/直连策略；转码产物本身不再自愈。
 */
async function onHighDrop(p: {
  dropped: number
  total: number
  ratio: number
  levelUrl?: string
  height?: number
}) {
  if (tx.tried) return
  if (tx.healAttempts >= 3 || Date.now() < tx.healRetryAt) return
  const libMode = isLibraryPlay.value
  const u = typeof play.value?.url === 'string' ? play.value.url : ''
  if (libMode) {
    if (!libraryLib.value || !libraryFile.value) return
  } else if (!u || !/^https?:/i.test(u) || u.includes('/api/transcode')) {
    // 已经是转码产物/转码请求（query 或 path 两种形态）→ 不再套娃
    return
  }
  /*
   * ★ transcodeOk 初值是 null（还没探过后端），不能直接 `!transcodeOk.value`
   *   判断 —— 那会在第一次卡顿时直接 return（实测踩过：自愈一次都没触发）。
   */
  const ok = await ensureTranscodeProbe()
  ;(window as unknown as { __highDrop?: unknown }).__highDrop = {
    p, u, ok, tried: tx.tried, lib: libMode,
  }
  if (!ok || tx.tried) return
  dbg('highDrop', JSON.stringify(p))
  tx.tried = true
  tx.healAttempts++
  tx.healPayload = p
  tx.healMinHeight = p.height && p.height > 0 ? p.height : 0
  tx.healPrev = { url: u, header: typeof play.value?.header === 'string' ? play.value.header : undefined }
  /*
   * ★ 原画转封装（copy）修不了这种丢帧（2026-11-24 实测）：
   *   某 4K 源整段 GOP 全是 B 帧（has_b_frames=5），Chromium 解得出但渲染
   *   稳定丢 28% 帧；copy 保留码流结构，重封装后照样丢。只有**保持原分辨率
   *   用显卡重编**（NVENC，4K 仍是 4K）实测丢帧 0。所以自愈改走 repair。
   */
  /*
   * 从当前位置起修（2026-11-24 实报「还在卡」）：用户往往看到第 10 分钟才丢帧，
   * 从头转要等转码追上播放点。后端用 -ss 快进 + 黑场填充把时间轴垫到当前位置，
   * 前端时间/进度/弹幕/字幕都还是绝对时间，不需要偏移换算。
   */
  /*
   * 用播放器**实时**位置（getTime）而不是 tx.lastTickPos：进度回调 5 秒一次，
   * 用户刚拖动过时 tx.lastTickPos 还停在旧位置（实测 seek 到 20s 后自愈仍从 0 起转）。
   */
  const nowPos = Math.max(tx.lastTickPos || 0, Number(player.value?.getTime?.() || 0))
  const startAt = Math.max(0, Math.floor(nowPos) - 8)
  // 低端设备（解不了 HEVC）让后端 repair 只出 H.264，避免"修完更卡/黑屏"
  const allowHevc = clientCanHevc()
  /*
   * 修复流的可播范围是 [startAt, 已转出]：切换后不能直接 seek 回当前点
   * （转码刚起步，那个位置还没转出来，会卡住）。从 startAt+2 起播，
   * 只回退 6 秒左右，随后正常往前播。
   */
  refreshSeekAt.value = startAt + 2
  showSilentHint('检测到画面丢帧，正在用显卡从当前位置按原分辨率修复（分辨率不变）…', false, false)
  /*
   * 用播放器当前选中的那一档变体（4K），别把母清单交给 ffmpeg（它会选 1080p）。
   * hls.js 的 level url 常被后端代理成 /api/proxy/stream?url=...，要还原成源站地址。
   */
  const level = p.levelUrl && /^https?:/i.test(p.levelUrl) ? unwrapProxyUrl(p.levelUrl) : ''
  if (libraryStrmUrl.value) {
    // `.strm` 与在线源同构：repair 的 src 用目标地址（level 已在上面还原）
    void tryTranscode(level || libraryStrmUrl.value, false, true, startAt, allowHevc)
    return
  }
  if (libMode) {
    void tryLibraryTranscode(libraryLib.value, libraryFile.value, false, true, startAt, allowHevc)
    return
  }
  void tryTranscode(level || u, false, true, startAt, allowHevc)
}

async function onPlayerError(payload: PlayErrorPayload | string) {
  dbg('playerError', JSON.stringify(payload).slice(0, 120))
  /*
   * 10-bit（Hi10P）直连必然解码失败（PIPELINE_ERROR_DECODE），这是**预期**：
   * 提示条已经给出「转码播放」，不能再把错误页盖上去（2026-11-23 实测：
   * 冷探测时 probe 先到、错误后到，先清 playError 会被它重新写回来）。
   */
  if (
    isLibraryPlay.value &&
    (libraryNoDirect.value || isHi10p(mediaProbe.value || {}))
  ) {
    // 已经决定不走直连（转码/原生/10-bit）：直连元素残余的解码错误不应再弹错误页
    playError.value = ''
    return
  }
  /*
   * 直播流 HTTP-FLV 直通失败（源站拒绝，或编码装不进 FLV：HEVC/AV1/非 AAC 音频）
   * → 回落到 HLS 转码。只回落一次：flvFallbackSrc 用完即清，
   * 否则转码成功后再报错会无限循环。
   */
  if (flvFallbackSrc.value) {
    const src = flvFallbackSrc.value
    flvFallbackSrc.value = ''
    playError.value = ''
    hopError.value = ''
    void tryTranscode(src)
    return
  }
  autoRetryHint.value = ''
  // kind 要先取出来：下面记账的权重按它分档
  const kind = isPlayErrorPayload(payload) ? payload.kind : 'unknown'
  const msg = isPlayErrorPayload(payload) ? payload.msg : String(payload)
  // 已有失败记录说明这次换过来也没成，先把当前线路也记上。
  // stall/timeout 记半分：多半是源站慢，不该把这条线永久打入冷宫（2026-12-05）
  addFailedLine(
    flag.value,
    kind === 'stall' || kind === 'timeout' ? 0.5 : 1,
    msg,
  )

  // ★ 不再自动切到原生播放器（ExoPlayer）。
  //
  //   原来这里"TV 一出错就 openNative()"，理由是 ExoPlayer 能解 HEVC。
  //   实测后果：任何一次起播超时 / 流抖动都会把用户**整页切走**到另一个
  //   Activity——用户看到的就是"偶尔自己弹出内置播放器"，而且回来时
  //   播放进度、弹幕、控制栏全没了。错误处理里做页面级跳转，代价太大。
  //
  //   现在保留入口但不自动触发：错误页上有「用原生播放器打开」按钮
  //   （见 useNativePlayer），用户想试才点。换线路 / 转码兜底不变。
  // 链路：播放器侧失败也要落树。code 用 kind，便于按"起播超时 / 解码失败"聚合
  addSpan('player.error', false, 0, `PLAYER_${String(kind).toUpperCase()}`)
  if (activeTrace()) {
    endTrace(false, `PLAYER_${String(kind).toUpperCase()}`)
    traceHint.value = lastFailHint()
  }
  // 诊断用：只有 timeout/stall 才算"起播看门狗到期"（见 lastPlayKind 注释）
  lastPlayKind.value = kind
  /*
   * `.strm` 的地址通常是**时效链接**（网盘签名几十分钟就过期）。
   * 打不开时要说清"是直链过期了、不是播放器坏了"，否则用户只会一直重试。
   */
  if (libraryIsStrm.value && (kind === 'http' || kind === 'network' || kind === 'stall')) {
    playError.value = `直链打不开（.strm 里的地址多半已过期，需要重新生成直链）\n${msg}`
    hopError.value = ''
    return
  }
  playError.value = msg
  hopError.value = ''
  /*
   * ★ 媒体类失败回退转码必须带上失败位置（2026-12-18 定因）。
   *
   * 后端 `Transcode.java` 的规则是 `startSec > 1 → copyVideo=false`（强制重编码）。
   * 只传 src 时 start=0 → copyVideo=true → 后端把**同一段原码流**搬回来，
   * 播放器在同一位置照样解不出来，用户还得从头等。
   * 位置取自播放器报的 pos（含 seek 目标）与进度回调 lastTickPos 的较大值：
   * 内核关掉 MediaSource 后 currentTime 会被打回 0，不能只读它。
   */
  const startAt = failureStartAt(
    isPlayErrorPayload(payload) ? payload.pos : undefined,
    tx.lastTickPos,
  )
  /*
   * ★ 没有可换线路就**立刻**落错误页（2026-12-18 实机复验）。
   *
   * 下面还有一次 `await ensureTranscodeProbe()`：探针 + 起转实测要 5–7 秒，
   * 这段时间用户只看到播放器内部的「播放失败」浮层，而错误页（换线/重试/返回）
   * 迟迟不出现 —— 复验口径「≤6 秒出错误页」正是卡在这里。先落错误页，
   * 探针回来且真能转码时再撤掉（转码有自己的等待浮层）。
   */
  const cand = nextLineCandidate.value
  /*
   * 媒体类失败（内核解不出这一段）**先落错误页**，再考虑换线：
   * 这类失败已经被"整条重建"试过一轮（见 VideoPlayer.rebuildHlsPipeline），
   * 用户需要立刻看到「换线路 / 重试 / 返回」的出口（实测复验口径：≤6 秒）。
   * 换线一旦开始，load() 会把 error 清掉；旧错误页不会盖住新起播的线路
   * （onPlayStarted 也会再清一次）。
   */
  if (!cand || kind === 'media') {
    errorSource.value = 'play'
    error.value = msg
  }

  // 浏览器解不了的格式（MKV 容器 / HEVC / DTS 音轨）换线路也没用：
  // 同一集在不同源上编码基本一样。这里让后端现转 HLS 兜一次——
  // 实测 11 倍速、源文件不动，H.265 4K 的 MKV 在浏览器里能播且能拖。
  //
  // ★ 片库播放走另一条兜底（2026-11-02）：直链失败时按 lib+path 让后端
  //   自己读文件转码。片库没有"换线路"的概念，转码是唯一出路。
  //
  // ★ 但只对**格式类失败**生效（2026-11-23 实测修正）：原来任何错误
  //   （包括一次网络抖动、以及播放器换源时的无 MediaError 伪错误）都会
  //   把整集送去转码，用户看到的就是"一进去就自己转码 / 弹转码失败"。
  //   网络类交给播放器自身重连和错误页的「重试」。
  if (!tx.tried && isLibraryPlay.value && shouldTranscode(kind)) {
    tx.tried = true
    // `.strm` 是外部地址，转码要按点播 src 传，不能按片库文件（#6）
    if (libraryStrmUrl.value) {
      // 失败位置一起带过去：后端 start>1 才会强制重编码（见 startAt 的注释）
      void tryTranscode(libraryStrmUrl.value, false, false, startAt)
      return
    }
    if (libraryLib.value && libraryFile.value) {
      void tryLibraryTranscode(libraryLib.value, libraryFile.value, false, false, startAt)
      return
    }
  }
  /*
   * 只有**解码/容器类**失败才转码。
   *
   * 网络抖动、超时、403 换线就有用，送去转码只会白等（PC 最多 90 秒），
   * TV 网关更是没有 ffmpeg，直接弹一句"找不到 ffmpeg"——用户看到的是
   * 一个跟影片无关的报错。先探测一次后端能力，没有 ffmpeg 就不走这条路。
   */
  if (!tx.tried && shouldTranscode(kind)) {
    const raw = play.value?.url
    const u = typeof raw === 'string' ? raw : ''
    if (u && /^https?:/i.test(u) && (await ensureTranscodeProbe())) {
      tx.tried = true
      // 转码有自己的等待浮层：先把上面刚落下的错误页撤掉
      if (!nextLineCandidate.value) error.value = ''
      /*
       * ★ 把失败位置交给后端（2026-12-18 定因）：Transcode 的 `startSec > 1`
       * 才会 copyVideo=false（强制重编码）。只传 src 时 start=0 → copy →
       * 同一段原码流搬回来还是解不出来；传了失败位置才可能真的恢复 seek。
       */
      void tryTranscode(u, false, false, startAt)
      return
    }
  }

  if (!cand) {
    // 全试完了：错误页在上面已经落过（探针跑完也还是它），这里只收尾
    errorSource.value = 'play'
    error.value = msg
    return
  }


  autoRetryHint.value = `正在尝试线路「${cand.name}」…`
  showLineHint(cand.name)
  switchLine(cand.name, { auto: true })
}

/** 错误页的「重试」：清掉失败记录，重新走一遍（含自动换源的机会） */
function retryFromError() {
  error.value = ''
  playError.value = ''
  hopError.value = ''
  errorSource.value = 'fetch'
  try {
    sessionStorage.removeItem(FAILED_KEY)
  } catch {
    /* 忽略 */
  }
  // 失败记录清空：错误页的候选要重算（否则重试后仍显示"都失败了"）
  onFailedLinesChanged?.()
  void load()
}

function onPlayerRetry() {
  const cand = nextLineCandidate.value || lines.value.find((l) => l.name !== flag.value)
  if (cand) switchLine(cand.name)
}


  return {
    onStaleSrc,
    onDownshift,
    onPlayStarted,
    onHighDrop,
    onPlayerError,
    retryFromError,
    onPlayerRetry,
  }
}
