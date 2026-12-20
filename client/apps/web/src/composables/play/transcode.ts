/**
 * 转码编排域：起转 → 等首片 → 边转边看 → 停任务的整条链路。
 *
 * 从 `views/PlayView.vue` 原样搬出（行为未改）：只把外部依赖改成显式
 * `deps` 注入；域内状态（等待标记、已转码坐标、排队重试、轮询计时器、
 * 直播 FLV 回落）全部随域走，跨域共读写的控制流标记收进调用方传入的
 * `tx` 盒子（见 ./tx.ts），不留一半在主文件（重构 playbook §1 第 2 条）。
 *
 * 依赖方向：本模块只吃 `api/`、`utils/` 与同目录 `common.ts` / `tx.ts`。
 * 能力探测、静音提示与自愈重试由 `audioRoute.ts` 提供，经 deps 注入 ——
 * 两个域互相要对方的入口（它要起转、本域要探测），由播放页用惰性闭包
 * 打破构造顺序，两个模块之间不互相 import。
 */
import { computed, ref, watch } from 'vue'
import type { Ref } from 'vue'
import { apiBase } from '@/api'
import {
  cancelTranscode,
  cancelTranscodeOnLeave,
  transcodeErrorMessage,
  transcodePhaseText,
  waitLibraryTranscode,
  waitTranscode,
} from '@/api/library'
import { fmtSeekClock, transcodeRestartStart } from '@/utils/transcodeSeek'
import { transcodeBadge, transcodeMediaInfo, type MediaSourceInfo } from '@/utils/mediaInfo'
import { isAndroid, isFirefox } from '@/compat/ua'
import type { PlayResult } from '@/api/types'
import { dbg } from './common'
import type { PlayTx } from './tx'

/** 转码域的外部依赖：播放页的状态 ref + 音频路由域的能力入口 */
export interface TranscodeDeps {
  tx: PlayTx
  play: Ref<PlayResult | null>
  error: Ref<string>
  errorSource: Ref<'fetch' | 'play'>
  playError: Ref<string>
  hopError: Ref<string>
  loading: Ref<boolean>
  loadingText: Ref<string>
  refreshSeekAt: Ref<number>
  isLibraryPlay: Ref<boolean>
  offlinePlay: Ref<boolean>
  libraryNoDirect: Ref<boolean>
  lines: Ref<Array<{ name: string; episodes: Array<{ name: string; url: string }> }>>
  flag: Ref<string>
  player: Ref<{ stop?: () => void } | undefined>
  // ---- 音频路由 / 自愈 / 换线（播放页注入）----
  ensureTranscodeProbe: () => Promise<boolean>
  showSilentHint: (text: string, withNative?: boolean, withTranscode?: boolean) => void
  canRetryRepair: (code?: string) => boolean
  scheduleHealRetry: () => void
  switchLine: (name: string, opts?: { auto?: boolean }) => void
}

export function useTranscode(deps: TranscodeDeps) {
  const {
    tx, play, error, errorSource, playError, hopError, loading, loadingText, refreshSeekAt,
    isLibraryPlay, offlinePlay, libraryNoDirect, lines, flag, player,
  } = deps
  const { ensureTranscodeProbe, showSilentHint, canRetryRepair, scheduleHealRetry, switchLine } = deps
  /** 当前播放源的编码信息（转码/原生回传），播放器面板与提示条用。状态随域走：只有本域写它 */
  const mediaInfo = ref<MediaSourceInfo | null>(null)
/**
 * 两台设备同时要 4K 硬转：后端只允许一路，第二台会得到 hw_busy。
 * 不再直接丢错误页，而是给用户两个真实选择：
 *   · 排队：每 15 秒重试一次（最多 5 分钟），前一台结束就自动接上；
 *   · 换 1080p：切到同片的第一条非 4K 线路（保留当前集）。
 */
const busyHint = ref(false)
const busyRetries = ref(0)
const BUSY_RETRY_MS = 15_000
const BUSY_MAX_RETRIES = 20
const busyRetrying = ref(false)

/** 「已转码播放」提示：用户要知道画面为什么晚了几秒才出 */
const transcodeHint = ref('')
/**
 * 这条提示自己的计时器。
 *
 * <p>★ 不能借 tx.lineHintTimer：lineHint（换线/解析）与 transcodeHint（起转成功）
 * 是两条独立渲染的提示，共用一个槽位时后写的一方 clearTimeout 会取消先出现那条的
 * 消失计时，先出的提示就永远挂在画面上（2026-12-17 实查）。各用各的计时器。
 */
let transcodeHintTimer: number | undefined
function showTranscodeHint(text: string) {
  transcodeHint.value = text
  clearTimeout(transcodeHintTimer)
  transcodeHintTimer = window.setTimeout(() => (transcodeHint.value = ''), 8000)
}
/** 离页清场：文案与计时器一起清，避免卸载后定时器还持着 ref */
function clearTranscodeHint() {
  clearTimeout(transcodeHintTimer)
  transcodeHintTimer = undefined
  transcodeHint.value = ''
}

/** 正在等转码：加载遮罩上给一个「停止等待」入口 */
const transcodeWaiting = ref(false)

/**
 * 拖动 seek 超界 → 从目标点重转后，新清单要在起播时跳回这个位置（秒）。
 * 用 seek-at prop 传递：它由播放器在 loadedmetadata 时应用，比定时器可靠。
 */

function applySeekAfterRestart() {
  if (tx.pendingSeekAfterRestart <= 0) return
  refreshSeekAt.value = Math.floor(tx.pendingSeekAfterRestart)
  tx.pendingSeekAfterRestart = 0
}

/**
 * 片库转码「已经转出多少秒」。续播位置超过它就只能从已转好的地方开始。
 *
 * <p>不夹的话：历史里存着 11:30，而清单里只有 74 秒 → hls.js 去等一个
 * 永远不会来的分片，用户看到的就是「播几秒就卡死」（2026-11-17 实测）。
 */
const libraryReadyCap = ref(0)
/**
 * 片库转码的「真实总时长」与「已转出秒数」，直接交给播放器：
 * 转码没转完时 hls 清单只有已转出的分片，`video.duration` 会从 12 秒一路涨到
 * 整集时长（用户看到进度条总长自己在变），有了这两个数就能一次显示对。
 */
const libraryTotalDuration = ref(0)
const libraryAhead = ref(0)
/** 当前清单真实内容的起点（起点重转时 >0；前段是黑场填充，拖回去要重转） */
const libraryStart = ref(0)
/** 转码未完成时每 5 秒刷新一次「已转出」，进度条与可拖动上界跟着走 */

function stopLibraryPoll() {
  if (tx.libraryPollTimer) {
    window.clearInterval(tx.libraryPollTimer)
    tx.libraryPollTimer = undefined
  }
  tx.libraryPollBusy = false
}

function pollTranscodeProgress(params: Record<string, string>) {
  stopLibraryPoll()
  tx.libraryPollTimer = window.setInterval(async () => {
    if (tx.libraryPollBusy) return
    tx.libraryPollBusy = true
    try {
      const q = new URLSearchParams({ ...params, mode: 'status' })
      const r = await fetch(`${apiBase()}/api/transcode?${q}`)
      if (!r.ok) return
      const j = (await r.json()) as {
        state?: string
        readySeconds?: number
        duration?: number
        startOffset?: number
      }
      if (j.readySeconds) {
        libraryAhead.value = j.readySeconds
        libraryReadyCap.value = j.readySeconds
      }
      if (typeof j.startOffset === 'number') libraryStart.value = j.startOffset
      if (j.duration) libraryTotalDuration.value = j.duration
      if (j.state === 'ready' || j.state === 'failed' || j.state === 'cancelled') stopLibraryPoll()
    } catch {
      /* 单次失败继续 */
    } finally {
      tx.libraryPollBusy = false
    }
  }, 5000)
}

/**
 * 本端没有转码能力时的统一判定（错误页与诊断共用）。
 *
 * <p>后端 502 的中文 msg（「找不到 ffmpeg…」）和技术性原因（iOS 不能起子
 * 进程）对用户毫无意义，错误页要换成人话；原始 msg 留在 hopError 里给诊断用。
 */
function isTranscodeUnavailableText(s: string | null | undefined): boolean {
  return !!s && /找不到\s*ffmpeg|ffmpeg/i.test(s)
}

/** 本端没有转码能力的主文案（当前只支持 Linux 桌面，无需按端分支） */
function transcodeUnavailableMain(): string {
  return '这个格式本机播不了：当前后端没有 ffmpeg'
}

/**
 * 错误页首行文案。
 *
 * <p>后端 502 的 msg 与"iOS 不能起子进程"这类原因对用户没有信息量，还会
 * 让人以为是片子的问题。命中转码缺失就换成能力说明（2026-11-27 用户实报：
 * 错误页大字显示「找不到 ffmpeg（policy.json 或 PATH 均未配置）」）。
 */
const errorMainText = computed(() =>
  isTranscodeUnavailableText(error.value) || isTranscodeUnavailableText(hopError.value)
    ? transcodeUnavailableMain()
    : error.value,
)

/** 错误页第二行：命中转码缺失时给可执行的下一步，否则照旧显示技术原因 */
const errorSubText = computed(() => {
  if (isTranscodeUnavailableText(error.value) || isTranscodeUnavailableText(hopError.value)) {
    return '换 MP4/HLS 源，或用装了 ffmpeg 的端播放（桌面端装「TV 后端」插件即可转码）'
  }
  return hopError.value
})

/**
 * 能力预检失败时的统一收尾（2026-11-27）。
 *
 * <p>片库的扩展名预判、直连失败兜底、诊断建议三条路原来都直接去起转码，
 * iOS / 桌面 Safari / 没装插件的 PC 上必然 502，错误页显示「找不到 ffmpeg」——
 * 跟用户选的片子毫无关系（用户实报）。收在这里比逐点补守卫更彻底。
 *
 * @param silent true = 自愈/后台动作：恢复原样播放，不弹错误页
 */
function handleTranscodeUnavailable(silent: boolean): void {
  transcodeWaiting.value = false
  tx.tried = false
  const pv = tx.healPrev
  tx.healPrev = null
  if (pv) {
    // 自愈切走前记了原地址：原样播回去，别把用户丢在错误页
    play.value = { url: pv.url, header: pv.header } as PlayResult
    return
  }
  if (silent) return
  libraryNoDirect.value = false
  loading.value = false
  loadingText.value = ''
  playError.value = ''
  // 原始技术原因留在 hopError：诊断靠它命中 TRANSCODE_UNAVAILABLE，UI 层再降级
  hopError.value = 'ffmpeg 不可用（本端没有转码能力）'
  error.value = transcodeUnavailableMain()
}

/** 播放器报错 */
/**
 * 让后端把这个源现转成 HLS（H.264）。
 *
 * 只对"浏览器解不了"这种失败有意义：换线路解决不了编码问题，
 * 因为同一集在不同源上编码基本一样。转码产物落在后端缓存目录，
 * **源文件不动**。
 *
 * 已转好的分片是增量的：前几个分片就绪即可起播，不用等整片转完。
 */async function tryTranscode(src: string, copy = false, repair = false, startAt = 0,
                            allowHevc = true) {
  /*
   * ★ 能力预检收在函数入口（2026-11-27）：调用点有 10+ 处（自愈、换线、
   *   诊断建议、排队重试…），逐点补守卫总会漏，而且以后新加的还会漏。
   *   放在这里既覆盖全部，也不改变"有 ffmpeg 的端"任何行为。
   */
  if (!(await ensureTranscodeProbe())) {
    /*
     * iOS 端内 VLCKit 能真播这些格式（MKV/AVI/FLV/DTS）：有它就先交给它，
     * 别直接给"本端没有转码能力"。自愈（repair）不切原生 —— 用户正在网页里
     * 正常看，突然跳原生页体验更差，宁可保持原样播。
     */
    handleTranscodeUnavailable(repair)
    return
  }
  const minH = tx.healMinHeight
  tx.healMinHeight = 0
  const myEpoch = tx.playEpoch
  tx.pendingTranscode = { src, copy, repair, start: startAt }
  transcodeWaiting.value = true
  errorSource.value = 'play'
  hopError.value = ''
  loadingText.value = busyRetrying.value
    ? `排队中：另一台设备正在转 4K（第 ${busyRetries.value} 次重试）…`
    : repair
      ? '正在用显卡按原分辨率重编码（修复丢帧，分辨率不变）…'
      : '正在准备播放（这个格式需要转码，已转部分可边看边转）…'
  error.value = ''
  try {
    // 首次响应只代表"任务已排上"，要等分片落盘到能起播
    // 头必须带上：很多线路的 m3u8 校验 UA/Referer，转码由后端拉流（2026-11-23 咕噜4K 实测）
    const hdr = play.value?.header
    const headerStr = typeof hdr === 'string' ? hdr : hdr ? JSON.stringify(hdr) : ''
    const r = await waitTranscode(
      src,
      (sec, ph, stalled) => {
        if (myEpoch !== tx.playEpoch) return
        loadingText.value = transcodePhaseText(sec, ph, stalled)
      },
      undefined,
      headerStr,
      copy,
      repair,
      startAt,
      allowHevc,
    )
    ;(window as unknown as { __tvLastTranscode?: unknown }).__tvLastTranscode = {
      ok: r.ok, state: r.state, code: r.code, error: r.error,
    }
    if (myEpoch !== tx.playEpoch) {
      // 已经切集/换线：后端任务没人要了，停掉（仍在跑才停，转完的留着）
      if (r.state === 'running') void cancelTranscode({ src, copy, repair, start: startAt })
      return
    }
    tx.pendingTranscode = null
    transcodeWaiting.value = false
    busyRetrying.value = false
    busyRetries.value = 0
    clearTimeout(tx.busyTimer)
    busyHint.value = false
    /*
     * 转码失败**不能覆盖播放器给的原因**。
     *
     * 原来这里直接 `error.value = r.error`，于是 TV 上（网关没有 ffmpeg）
     * 一次网络抖动换来的是"找不到 ffmpeg。装一个才能播这个格式"——用户
     * 看到的是一个跟影片无关的报错，真实原因被盖掉了。
     * 现在：主文案保留播放器的原因，转码失败只作为第二行（按 code 说人话）。
     */
    if (!r.ok || r.state === 'failed' || !r.playlist) {
      /*
       * 自愈失败（探测不到头/源站限流/拿不到同一档变体）：**恢复原样播放**，
       * 不把用户丢到错误页 —— 卡顿总比"播放失败"好，而且用户还能自己换线路。
       */
      if (tx.healPrev) {
        const pv = tx.healPrev
        tx.healPrev = null
        tx.tried = false
        hopError.value = ''
        error.value = ''
        playError.value = ''
        loadingText.value = ''
        transcodeWaiting.value = false
        play.value = { url: pv.url, header: pv.header } as PlayResult
        showSilentHint(
          repair && r.code === 'no_repair_encoder'
            ? '这个源的时间轴特殊，当前后端没有硬件编码器，无法在不降画质的前提下修复'
            : '原分辨率修复不可用，继续原样播放',
          false,
          false,
        )
        // 探测超时/上游限流是暂时的：15 秒后自动再试（最多 3 次）
        if (repair && canRetryRepair(r.code) && tx.healAttempts < 3) scheduleHealRetry()
        return
      }
      if (r.code === 'hw_busy') {
        // 不是源/编码问题：另一台设备在转 4K。给"排队/换 1080p"两个选择。
        hopError.value = ''
        error.value = ''
        loadingText.value = ''
        transcodeWaiting.value = false
        tx.busyKind = 'vod'
        tx.busySrc = src
        tx.busyCopy = copy
        tx.busyRepair = repair
        tx.busyStart = startAt
        tx.busyHevc = allowHevc
        // 清掉播放器的"解码失败"错误页，否则它会盖住下面的排队/换线选择
        player.value?.stop?.()
        ;(window as unknown as { __tvBusy?: unknown }).__tvBusy = {
          at: Date.now(), retrying: busyRetrying.value, code: r.code,
        }
        if (busyRetrying.value) scheduleBusyRetry()
        else busyHint.value = true
        return
      }
      // 排队中遇到别的失败（源挂/没 ffmpeg）：收起排队浮层，按原错误流程走
      busyHint.value = false
      busyRetrying.value = false
      clearTimeout(tx.busyTimer)
      hopError.value = !r.playlist
        ? transcodeErrorMessage(r)
        : (r.error || '转码失败')
      error.value = playError.value || '播放失败'
      loadingText.value = ''
      return
    }
    libraryReadyCap.value = r.readySeconds || 0
    libraryAhead.value = r.readySeconds || 0
    libraryStart.value = r.startOffset || 0
    libraryTotalDuration.value = r.duration || 0
    if (r.duration && r.readySeconds && r.readySeconds < r.duration - 5) {
      pollTranscodeProgress({
        src,
        ...(repair ? { repair: '1' } : copy ? { copy: '1' } : {}),
      })
    }
    /*
     * ★ 原画转封装的硬门槛（2026-11-24）：请求了 copy 就必须真的是 copy，
     *   且输出高度不能低于当前画面。探测拿不到头/拿错变体时后端会退回
     *   软编 1080p —— 那种情况宁可不起播，也不能静默降画质。
     */
    if (copy) {
      // 源高度优先用触发时抓到的（此时播放器可能已停，videoHeight 会变 0）
      const curH = minH || document.querySelector('video')?.videoHeight || 0
      const outH = Number(r.outHeight || 0)
      if (r.copyVideo !== true || (curH > 0 && outH > 0 && outH < curH)) {
        void cancelTranscode({ src, copy })
        showSilentHint('该源无法原画转封装，已保持原样播放（避免降画质）', false, false)
        tx.tried = false
        return
      }
    } else if (repair) {
      /*
       * 修复转码的硬门槛：**分辨率不许降**（2026-11-24 用户口径：宁可卡也不降画质）。
       * 后端 repair 分支不做任何缩放，这里再兜一层，防止将来改坏后静默降级。
       */
      const curH = minH || document.querySelector('video')?.videoHeight || 0
      const outH = Number(r.outHeight || 0)
      if (curH > 0 && outH > 0 && outH < curH) {
        void cancelTranscode({ src, repair })
        showSilentHint('修复输出被降了分辨率，已停止并保持原样播放', false, false)
        tx.tried = false
        return
      }
    }
    // 已经在边转边看：记住坐标，离页/切集时主动撤（#15）
    tx.activeTranscode = { src, copy, repair, start: startAt, header: headerStr }
    tx.healPrev = null
    mediaInfo.value = transcodeMediaInfo(r)
    // 提示条压在单行里：HEVC 10-bit 4K → H.264 1080p（拿不到编码就退回原文案）
    const badge = transcodeBadge(mediaInfo.value)
    showTranscodeHint(
      r.partial
        ? `本次只转出 ${r.readySeconds || 0} 秒（另一台设备接手了转码），看到断点会停住`
        : r.copyVideo
          // remux：视频原样 copy（原画），只把音轨转成 AAC
          ? '已转封装播放（原画视频，仅音轨转 AAC）'
          : repair
            // 修复：分辨率不变、显卡重编（源头码流结构问题，copy 修不了）
            ? `已按原分辨率修复播放（${badge || '显卡重编码'}，分辨率不变）`
            : badge
              ? `已转码播放（${badge}）`
              : '已转码播放（源文件未改动）',
    )
    // 播放器直接吃后端给的清单地址；hls.js 会按需拉分片
    play.value = { url: absoluteApi(r.playlist) } as PlayResult
    applySeekAfterRestart()
  } catch (e) {
    if (myEpoch !== tx.playEpoch) return
    transcodeWaiting.value = false
    hopError.value = e instanceof Error ? e.message : String(e)
    error.value = playError.value || '播放失败'
    loadingText.value = ''
  }
}

/**
 * 用户拖到「还没转出来」的位置（issue #17）。
 *
 * <p>旧行为：夹到"已转出 - 2 秒"再跳 —— 用户看到的是拖了没反应/回弹。
 * 现在从目标点重转一条（后端 `start=N` + 重复黑场分片保持绝对时间轴），
 * 转出首片后自动跳回用户要的位置。
 *
 * <p>为什么必须停掉旧任务：两个 ffmpeg 写两份缓存事小，抢同一个硬件编码器
 * 会互相把对方挤成 Generic error（见 stopOtherJobs 的实测注释）。
 */
/**
 * 源站给的是直播流协议（rtmp/rtsp）。
 *
 * <p>web 的 `<video>` 放不了，但 ffmpeg 能拉，交给后端转 HLS 即可；
 * 这和"加密串"（`Ksvideo-…`，没有平台解析器就没戏）是两件事 —— 飞球体育
 * 每条线路都是 `rtmp://…hunbiad.cn/…`，原来被当成加密串直接落到错误页。
 */
const streamProtocolSrc = computed(() => {
  const raw = play.value?.url
  const url = typeof raw === 'string' ? raw : ''
  if (!url) return ''
  if (isLibraryPlay.value || offlinePlay.value) return ''
  return /^(rtmps?|rtsp):/i.test(url) ? url : ''
})

/**
 * 直播源（rtmp/rtsp）原始地址：HTTP-FLV 直通失败时回落到 HLS 转码用。
 * 空 = 当前不是直播源，或已经回落过（避免二次触发）。
 */
const flvFallbackSrc = ref('')

/*
 * 拿到直播流协议先走 HTTP-FLV 直通，用户点开就能看，不用先撞一次错误页：
 *
 *  - HTTP-FLV（/api/live.flv）：后端 -c copy 转封装，一条长连接推到底，
 *    mpegts.js 边收边解，延迟 1~3 秒 —— 国内直播平台（B 站/斗鱼/虎牙）的标准做法；
 *  - 失败（源是 HEVC/非 AAC 等 FLV 装不下的编码，或源站拒绝）时，
 *    onPlayerError 会回落到 /api/transcode 的 HLS 转码（稳定优先）。
 *
 * 原生播放器（TV / iOS / 外部 mpv）本来能吃 rtmp，不抢它们的路由。
 */
watch(
  streamProtocolSrc,
  async (u) => {
    // 换集/换线后不再是这条直播源：旧回落地址必须作废，否则下一次失败会转回上一集
    if (!u) {
      flvFallbackSrc.value = ''
      return
    }
    const hdr = play.value?.header
    const headerStr = typeof hdr === 'string' ? hdr : hdr ? JSON.stringify(hdr) : ''
    flvFallbackSrc.value = u
    play.value = {
      ...(play.value as PlayResult),
      url:
        `/api/live.flv?src=${encodeURIComponent(u)}` +
        (headerStr ? `&header=${encodeURIComponent(headerStr)}` : ''),
      parse: 0,
      header: undefined,
    }
  },
  { immediate: true },
)

async function onSeekBeyond(target: number) {
  const t = tx.activeTranscode
  if (!t) return
  const start = transcodeRestartStart(target)
  // 已经在从更早的位置转：目标多半没超出那份任务的覆盖范围，别来回重启
  if ((t.start || 0) >= 2 && start >= (t.start || 0) && start - (t.start || 0) < 8) return
  tx.pendingSeekAfterRestart = Math.max(0, Math.floor(target))
  showSilentHint(`正在从 ${fmtSeekClock(start)} 开始转码…`, false)
  const old = { ...t }
  // 先保留旧坐标：新任务失败时用户还能再拖一次重试；成功会由 try* 覆盖。
  // （旧任务已经取消，重复取消是幂等的）
  void cancelTranscode(old)
  // play.value 此刻是上一次的转码清单，header 已经不在里面：从任务坐标补回去，
  // 否则需要 UA/Referer 的线路会在重转时 404（2026-11-23 咕噜4K 同类问题）
  if (t.header) play.value = { ...(play.value as PlayResult), header: t.header }
  /*
   * copy（原画转封装）不能用于起点重转：`-ss` + `-c:v copy` 实测不裁切，
   * 清单会从 0 重放。这里改走普通转码（重编码、分辨率按后端规则），
   * 提示文案已说明"正在从 xx 开始转码"。repair 本来就是重编码，保持。
   */
  if (t.lib && t.path) {
    await tryLibraryTranscode(t.lib, t.path, false, !!t.repair, start)
  } else if (t.src) {
    await tryTranscode(t.src, false, !!t.repair, start)
  }
}

/**
 * 用户主动放弃等待：作废本次等待、停掉后端 ffmpeg、回到错误页（可重试/换线）。
 * 与切集不同，这里明确把停止原因写给用户看，不能静默回首页。
 */
function cancelTranscodeWait() {
  const t = tx.pendingTranscode
  tx.playEpoch++
  tx.pendingTranscode = null
  transcodeWaiting.value = false
  if (t) void cancelTranscode(t)
  loading.value = false
  loadingText.value = ''
  errorSource.value = 'play'
  hopError.value = '已停止等待，后端转码任务已取消'
  error.value = playError.value || '已取消转码等待'
}

/** 后端返回的是 `/api/...` 相对路径；PC 端 base 是绝对地址，要拼上。 */
function absoluteApi(p: string): string {
  if (/^https?:/i.test(p)) return p
  const b = apiBase()
  return b ? b.replace(/\/$/, '') + p : p
}

/**
 * 这个内核能不能播 MKV/AVI 这类容器（不能就直接转码，别先白等 25 秒 watchdog）。
 *
 * <p>2026-11-17 实测的边界：
 * <ul>
 *   <li>**桌面 Chrome / Edge / Chromium、全平台 Safari**：不支持 Matroska 容器
 *       → 直连必失败（Chrome 上还会先黑等 25 秒）→ 直接转码；</li>
 *   <li>**Android WebView / Android Chrome**：带 Matroska demuxer，能播大多数
 *       MKV/H265（TV 就靠它）→ 保持先直连；</li>
 *   <li>**Firefox**：自带 ffmpeg 后端，能解 mkv → 保持先直连。</li>
 * </ul>
 * 判错的最坏结果是多转一次码（慢一点但能播），不会变成播不了。
 */
function cantPlayContainerDirectly(): boolean {
  if (isFirefox()) return false
  if (isAndroid()) return false
  return true
}

/**
 * 当前内核肯定播不了的容器（F5 预判，2026-11-17）。
 *
 * <p>只列"确定不行"的：这些内核从不支持 Matroska/AVI/WebM/FLV 等容器，
 * 裸 .ts 文件也播不了（HLS 分片是另一条链路，不经过这里）。
 * 误判的最坏结果是多转一次码（慢一点但能播），不会变成播不了。
 */
function unsupportedContainer(url: string): boolean {
  const p = (url.split('?')[0].split('#')[0] || '').toLowerCase()
  return /\.(?:mkv|avi|webm|flv|rmvb|rm|wmv|m2ts|ts|vob)$/.test(p)
}

/**
 * 片库文件直连失败后的转码兜底。
 *
 * <p><b>为什么必须用 lib + path 而不是流地址</b>：片库流是后端自己按
 * 配置读出来的（SMB / 本地目录）。把 `http://127.0.0.1:.../api/library/stream?...`
 * 交给 ffmpeg 有两个问题：① 回环地址会被 SSRF 防线拒；② ffmpeg 根本不认
 * SMB 协议。所以这里传原始 lib + path，让后端自己取文件。
 *
 * <p><b>为什么兜底放在播放页</b>（2026-11-02 改）：原来在片库页按扩展名
 * 预判"MKV/H265 必须转码"，而 TV 本地网关没有 ffmpeg → 直接失败。
 * 实测 WebView 110 能播大多数 MKV/H265，先直连才是对的；
 * 只有真的报错了才需要转码。
 */
async function tryLibraryTranscode(lib: string, file: string, copy = false, repair = false,
                                  startAt = 0, allowHevc = true) {
  dbg('startTranscode', file)
  /*
   * ★ 能力预检（2026-11-27 用户实报）：片库这条原来只有 4 个调用点自己做了
   *   预检，**扩展名预判**（起播前）与**直连失败兜底**两条漏了 —— iOS /
   *   桌面 Safari / 没装插件的 PC 上必然撞 502，错误页显示「找不到 ffmpeg」，
   *   跟用户选的片子毫无关系。收在函数入口，一处覆盖全部。
   */
  if (!(await ensureTranscodeProbe())) {
    /*
     * iOS 端内 VLCKit 能真播这些格式（MKV/AVI/FLV/DTS）：有它就先交给它，
     * 别直接给"本端没有转码能力"。自愈（repair）不切原生 —— 用户正在网页里
     * 正常看，突然跳原生页体验更差，宁可保持原样播。
     */
    handleTranscodeUnavailable(repair)
    return
  }
  // 转码一旦开始，之前那条错误页要收掉（否则错误页盖着、用户在等转码却看着报错）
  playError.value = ''
  const myEpoch = tx.playEpoch
  tx.pendingTranscode = { lib, path: file, copy, repair, start: startAt }
  transcodeWaiting.value = true
  errorSource.value = 'play'
  // 从这一刻起不再把 query.direct 交给播放器（否则 <video> 会一直重试直连，
  // 转码好了也播不到；见 playableSrc 里的注释）
  libraryNoDirect.value = true
  loadingText.value = busyRetrying.value
    ? `排队中：另一台设备正在转 4K（第 ${busyRetries.value} 次重试）…`
    : repair
      ? '正在用显卡按原分辨率重编码（修复丢帧，分辨率不变）…'
      : '直连播不了，正在启动转码（可边转边看）…'
  error.value = ''
  try {
    const r = await waitLibraryTranscode(lib, file, (sec, ph, stalled) => {
      if (myEpoch !== tx.playEpoch) return
      loadingText.value = transcodePhaseText(sec, ph, stalled)
    }, undefined, copy, repair, startAt, allowHevc)
    if (myEpoch !== tx.playEpoch) {
      if (r.state === 'running') void cancelTranscode({ lib, path: file, copy, repair, start: startAt })
      return
    }
    tx.pendingTranscode = null
    transcodeWaiting.value = false
    if (r.state === 'failed' || !r.playlist) {
      // 高丢帧自愈失败：恢复原样播放（不把用户丢到错误页，卡顿也比重来好）
      if (tx.healPrev) {
        const pv = tx.healPrev
        tx.healPrev = null
        tx.tried = false
        libraryNoDirect.value = false
        error.value = ''
        playError.value = ''
        loadingText.value = ''
        transcodeWaiting.value = false
        play.value = { url: pv.url, header: pv.header } as PlayResult
        showSilentHint(
          repair && r.code === 'no_repair_encoder'
            ? '这个文件的时间轴特殊，当前后端没有硬件编码器，无法在不降画质的前提下修复'
            : '原分辨率修复不可用，继续原样播放',
          false,
          false,
        )
        if (repair && canRetryRepair(r.code) && tx.healAttempts < 3) scheduleHealRetry()
        return
      }
      if (r.code === 'hw_busy') {
        error.value = ''
        loadingText.value = ''
        tx.busyKind = 'lib'
        tx.busyLib = lib
        tx.busyFile = file
        tx.busyCopy = copy
        tx.busyRepair = repair
        tx.busyStart = startAt
        tx.busyHevc = allowHevc
        if (busyRetrying.value) scheduleBusyRetry()
        else busyHint.value = true
        return
      }
      busyHint.value = false
      busyRetrying.value = false
      clearTimeout(tx.busyTimer)
      // 按后端 code 说人话（slow_4k / no_ffmpeg / source_timeout…）
      error.value = transcodeErrorMessage(r)
      // 收掉整页加载遮罩：否则 error 分支会被「loading && !src」遮住，
      // 用户只看到一直转圈（F5 预判路径进这里时 loading 还是 true）
      loading.value = false
      return
    }
    libraryReadyCap.value = r.readySeconds || 0
    libraryAhead.value = r.readySeconds || 0
    libraryStart.value = r.startOffset || 0
    libraryTotalDuration.value = r.duration || 0
    if (r.duration && r.readySeconds && r.readySeconds < r.duration - 5) {
      pollTranscodeProgress({
        lib,
        path: file,
        ...(repair ? { repair: '1' } : copy ? { copy: '1' } : {}),
      })
    }
    /*
     * 片库 remux 同样有"必须真 copy、且不能降分辨率"的硬门槛：
     * 探测失败时后端会退回软编 1080p，那种情况宁可保持原样也不静默降画质。
     */
    if (copy) {
      const curH = document.querySelector('video')?.videoHeight || 0
      const outH = Number(r.outHeight || 0)
      if (r.copyVideo !== true || (curH > 0 && outH > 0 && outH < curH)) {
        void cancelTranscode({ lib, path: file, copy })
        showSilentHint('该文件无法原画转封装，已保持原样播放（避免降画质）', false, false)
        tx.tried = false
        return
      }
    } else if (repair) {
      // 修复转码同样不许降分辨率（片库 4K 源）
      const curH = tx.healMinHeight || document.querySelector('video')?.videoHeight || 0
      const outH = Number(r.outHeight || 0)
      if (curH > 0 && outH > 0 && outH < curH) {
        void cancelTranscode({ lib, path: file, repair })
        showSilentHint('修复输出被降了分辨率，已停止并保持原样播放', false, false)
        tx.tried = false
        return
      }
    }
    // 已经在边转边看：记住坐标，离页/切集时主动撤（#15）
    tx.activeTranscode = { lib, path: file, copy, repair, start: startAt }
    tx.healPrev = null
    mediaInfo.value = transcodeMediaInfo(r)
    // 提示条压在单行里：HEVC 10-bit 4K → H.264 1080p（拿不到编码就退回原文案）
    const badge = transcodeBadge(mediaInfo.value)
    showTranscodeHint(
      r.partial
        ? `本次只转出 ${r.readySeconds || 0} 秒（另一台设备接手了转码），看到断点会停住`
        : r.copyVideo
          // remux：视频原样 copy（原画），只把音轨转成 AAC
          ? '已转封装播放（原画视频，仅音轨转 AAC）'
          : repair
            ? `已按原分辨率修复播放（${badge || '显卡重编码'}，分辨率不变）`
            : badge
              ? `已转码播放（${badge}）`
              : '已转码播放（源文件未改动）',
    )
    play.value = { url: absoluteApi(r.playlist) } as PlayResult
    applySeekAfterRestart()
    loading.value = false
  } catch (e) {
    if (myEpoch !== tx.playEpoch) return
    transcodeWaiting.value = false
    error.value = e instanceof Error ? e.message : String(e)
    loading.value = false
  }
}

/** 同片里第一条非 4K 线路（用于"自动降 1080p"） */
function lowerLineName(): string {
  const ls = (lines.value || []).filter(
    (l) => l.name !== flag.value && !/4k|2160|uhd|原盘/i.test(l.name),
  )
  return ls[0]?.name || ''
}

const lowerLine = computed(() => lowerLineName())

function scheduleBusyRetry() {
  clearTimeout(tx.busyTimer)
  tx.busyTimer = window.setTimeout(() => {
    if (!busyRetrying.value) return
    busyRetries.value++
    if (busyRetries.value > BUSY_MAX_RETRIES) {
      busyRetrying.value = false
      transcodeWaiting.value = false
      loadingText.value = ''
      error.value = '排队超时：另一台设备仍在转码，稍后再试或换 1080p 线路'
      return
    }
    loadingText.value = `排队中：另一台设备正在转 4K（第 ${busyRetries.value} 次重试）…`
    transcodeWaiting.value = true
    if (tx.busyKind === 'lib') {
      void tryLibraryTranscode(tx.busyLib, tx.busyFile, tx.busyCopy, tx.busyRepair, tx.busyStart, tx.busyHevc)
    } else {
      void tryTranscode(tx.busySrc, tx.busyCopy, tx.busyRepair, tx.busyStart, tx.busyHevc)
    }
  }, BUSY_RETRY_MS)
}

function startBusyQueue() {
  // 浮层保持可见、文案切到"排队中"：不依赖加载遮罩（直连失败后 src 还在，
  // loading 遮罩不显示，用户会以为点了没反应）
  busyHint.value = true
  busyRetrying.value = true
  busyRetries.value = 0
  scheduleBusyRetry()
}

function cancelBusyQueue() {
  busyRetrying.value = false
  clearTimeout(tx.busyTimer)
  busyHint.value = false
}

function switchToLowerLine() {
  const n = lowerLineName()
  if (!n) {
    showSilentHint('没有找到非 4K 线路，可以排队等前一台结束', false, false)
    return
  }
  cancelBusyQueue()
  switchLine(n)
}

/** 主动停掉"还在边转边看"的任务（切集/重试前调用）。 */
function dropActiveTranscode() {
  // 转码提示与任务同寿：新一轮 load 不撤的话，新集会挂着上一集的「已转码播放」
  clearTranscodeHint()
  const t = tx.activeTranscode
  tx.activeTranscode = null
  if (t) void cancelTranscode(t)
}

/** 离页/关闭页面：keepalive 版，请求能在卸载后继续发出。 */
function dropActiveTranscodeOnLeave() {
  const t = tx.activeTranscode
  tx.activeTranscode = null
  if (t) cancelTranscodeOnLeave(t)
}
  /** 每次 load（换集/换线/重试）都清掉直播 FLV 回落，防止跨集播回上一集 */
  function resetFlvFallback() {
    flvFallbackSrc.value = ''
  }

  return {
    resetFlvFallback,
    transcodeWaiting,
    libraryReadyCap,
    libraryAhead,
    libraryStart,
    libraryTotalDuration,
    flvFallbackSrc,
    busyHint,
    transcodeHint,
    clearTranscodeHint,
    busyRetries,
    busyRetrying,
    lowerLine,
    startBusyQueue,
    cancelBusyQueue,
    switchToLowerLine,
    cancelTranscodeWait,
    onSeekBeyond,
    tryTranscode,
    tryLibraryTranscode,
    dropActiveTranscode,
    dropActiveTranscodeOnLeave,
    stopLibraryPoll,
    absoluteApi,
    cantPlayContainerDirectly,
    unsupportedContainer,
    isTranscodeUnavailableText,
    transcodeUnavailableMain,
    errorMainText,
    errorSubText,
    mediaInfo,
  }
}
