/**
 * 播放页跨域共用的可变盒子（普通对象，**不是** reactive —— 它们不是渲染
 * 数据，只是控制流标记，赋值即生效）。
 *
 * <p>2026-12-17 按域拆 PlayView 时，这些字段原来是一堆散落的 let：转码编排、
 * 音频路由、播放器事件三处跨域读写，必然要一份"可变盒子"。域模块通过
 * `deps.tx` 拿到同一个对象，赋值点与搬移前一一对应（类型单一真源在这里）。
 */

/** 一次转码任务的坐标（后端幂等键含模式与起点，取消/轮询必须带同一个值） */
export interface TranscodeCoords {
  src?: string
  lib?: string
  path?: string
  copy?: boolean
  repair?: boolean
  /** 起点秒数（起点参与后端幂等键，取消/轮询必须带同一个值） */
  start?: number
}

/** 已经在播、但后端仍在边转边看的任务坐标（多一个源站请求头） */
export interface ActiveTranscodeCoords extends TranscodeCoords {
  /** 源站请求头（点播线路常要 UA/Referer；重转时必须带上） */
  header?: string
}

export interface PlayTx {
  /** 上一次进度回调的位置，用来算"播放器实际推进了多少秒" */
  lastTickPos: number
  /** 本集是否已经试过转码（同一集只试一次） */
  tried: boolean
  /** 403 换新地址正在进行中 */
  staleBusy: boolean
  /** 线路轻提示的计时器 */
  lineHintTimer: number | undefined
  /** 高丢帧自愈的重试预算（最多 3 次、间隔 15 秒） */
  healAttempts: number
  healRetryAt: number
  healPayload: {
    dropped: number
    total: number
    ratio: number
    levelUrl?: string
    height?: number
  } | null
  /** 高丢帧自愈要求的最小输出高度（0 = 不检查）；tryTranscode 读一次就清零 */
  healMinHeight: number
  /** 自愈前的播放地址：转封装失败/被降分辨率时原样恢复，不把用户丢到错误页 */
  healPrev: { url: string; header?: string } | null
  /**
   * 转码等待的代次。
   *
   * <p>转码等待是 120~600 秒的长任务。每次 load/切集自增；旧等待回来时先比对，
   * 不是当前这一集就只取消后端任务，绝不回写 play.value/error/loadingText
   * （否则切集后旧集的清单会把新集顶掉——2026-11-20 复核发现）。
   */
  playEpoch: number
  /** 正在等的转码任务坐标；copy / repair 必须跟着一起记（后端幂等键含模式） */
  pendingTranscode: TranscodeCoords | null
  /** 已经在播、但后端仍在边转边看的任务（离页/切集/换线时主动 DELETE） */
  activeTranscode: ActiveTranscodeCoords | null
  /** 排队重试的计时器 */
  busyTimer: number | undefined
  /** 排队重试要沿用的是哪条任务（vod 点播 / lib 片库） */
  busyKind: 'vod' | 'lib'
  busySrc: string
  busyLib: string
  busyFile: string
  /** 排队重试要沿用原任务的模式（copy/repair 的幂等键不同，丢了会起成另一个任务） */
  busyCopy: boolean
  busyRepair: boolean
  /** 排队重试同样要沿用起点与 HEVC 能力（否则会从 0 起转 / 输出错编码） */
  busyStart: number
  busyHevc: boolean
  /** 转码未完成时每 5 秒刷新「已转出」的计时器 */
  libraryPollTimer: number | undefined
  /** 进度轮询是否已有请求在飞，避免后端变慢时并发堆积 */
  libraryPollBusy: boolean
  /** 拖动 seek 超界 → 从目标点重转后，新清单要在起播时跳回的位置（秒） */
  pendingSeekAfterRestart: number
}

/**
 * 创建播放页的跨域可变盒子（每次进播放页一份）。
 *
 * <p>2026-12-17 按域拆 PlayView 时，这些字段原来是一堆散落的 let：跨域读写
 * 必然要一份"可变盒子"，收成一个普通对象（**不是** reactive —— 它们不是渲染
 * 数据，只是控制流标记，保持赋值即生效的语义）。域内模块通过参数拿到同一个
 * 对象，赋值点与搬移前一一对应；类型与初始化值集中在这个文件（单一真源）。
 */
export function createPlayTx(): PlayTx {
  return {
    /** 上一次进度回调的位置，用来算"播放器实际推进了多少秒" */
    lastTickPos: 0,
    /** 本集是否已经试过转码（同一集只试一次） */
    tried: false,
    /** 403 换新地址正在进行中 */
    staleBusy: false,
    /** 线路轻提示的计时器 */
    lineHintTimer: undefined as number | undefined,
    /** 高丢帧自愈的重试预算（最多 3 次、间隔 15 秒） */
    healAttempts: 0,
    healRetryAt: 0,
    healPayload: null as {
      dropped: number
      total: number
      ratio: number
      levelUrl?: string
      height?: number
    } | null,
    /** 高丢帧自愈要求的最小输出高度（0 = 不检查）；tryTranscode 读一次就清零 */
    healMinHeight: 0,
    /** 自愈前的播放地址：转封装失败/被降分辨率时原样恢复，不把用户丢到错误页 */
    healPrev: null as { url: string; header?: string } | null,
    /** 转码等待的代次（旧等待回来时先比对，不是当前这一集就只取消后端任务） */
    playEpoch: 0,
    /** 正在等的转码任务坐标（copy / repair 必须跟着记：后端幂等键含模式） */
    pendingTranscode: null as {
      src?: string
      lib?: string
      path?: string
      copy?: boolean
      repair?: boolean
      start?: number
    } | null,
    /** 已经在播、但后端仍在边转边看的任务（离页/切集/换线时主动 DELETE） */
    activeTranscode: null as {
      src?: string
      lib?: string
      path?: string
      copy?: boolean
      repair?: boolean
      start?: number
      header?: string
    } | null,
    /** 排队重试的计时器 */
    busyTimer: undefined as number | undefined,
    busyKind: 'vod' as 'vod' | 'lib',
    busySrc: '',
    busyLib: '',
    busyFile: '',
    /** 排队重试要沿用原任务的模式（copy/repair 的幂等键不同，丢了会起成另一个任务） */
    busyCopy: false,
    busyRepair: false,
    /** 排队重试同样要沿用起点与 HEVC 能力（否则会从 0 起转 / 输出错编码） */
    busyStart: 0,
    busyHevc: true,
    /** 转码未完成时每 5 秒刷新「已转出」的计时器 */
    libraryPollTimer: undefined as number | undefined,
    libraryPollBusy: false,
    /** 拖动 seek 超界 → 从目标点重转后，新清单要在起播时跳回这个位置（秒） */
    pendingSeekAfterRestart: 0,
  }
}
