/**
 * 播放失败的类型。
 *
 * <p>为什么不能只传一句话：父组件的兜底顺序依赖"失败属于哪一类"。
 * 只有**解码/容器**类失败值得转码（同一集在不同源上编码基本一样，换线没用）；
 * 网络、超时、403 换线才有意义——原来一律先转码，PC 上白等 90 秒、
 * TV 上直接弹"找不到 ffmpeg"，而真实原因只是一次网络抖动。
 */
export type PlayErrorKind =
  /** 解码/容器不支持（MEDIA_ERROR、video.error 3/4） */
  | 'media'
  /** 清单/分片网络错误（重试耗尽、连接断开） */
  | 'network'
  /** 起播看门狗超时（连清单/首帧都没拿到） */
  | 'timeout'
  /** 清单能开、分片全部失败（假死） */
  | 'stall'
  /** 源站返回 4xx（404/410/403 等） */
  | 'http'
  /** 源站把分片换成了图片（伪流） */
  | 'fake'
  /** 地址本身不是媒体（解析器给错） */
  | 'src'
  | 'unknown'

export interface PlayErrorPayload {
  kind: PlayErrorKind
  msg: string
  /**
   * 失败时的播放位置（秒，含 seek 目标；未知就不传）。
   *
   * <p>父组件的媒体类回退要把它当转码起点：Transcode.java 的规则是
   * `startSec > 1 → copyVideo=false`（强制重编码），只传 src 时 start=0 →
   * 后端按 copy 原样搬运同一段码流，搬回来还是解不出来（2026-12-18 定因）。
   *
   * <p>必须由播放器给：内核关掉 MediaSource 之后 `currentTime` 会被打回 0，
   * 父组件那时再读 `video.currentTime` 只能拿到 0。
   */
  pos?: number
}

export function isPlayErrorPayload(v: unknown): v is PlayErrorPayload {
  return !!v && typeof v === 'object'
    && typeof (v as PlayErrorPayload).kind === 'string'
    && typeof (v as PlayErrorPayload).msg === 'string'
}

/** 这一类失败换线有用，转码没用 */
export function shouldTranscode(kind: PlayErrorKind): boolean {
  return kind === 'media' || kind === 'src' || kind === 'fake'
}

/**
 * 媒体类失败回退转码时的起点（秒；0 = 从 0 起转）。
 *
 * <p>为什么要传：后端 `Transcode.java` 的规则是 `startSec > 1 → copyVideo=false`
 * （强制重编码）。只传 src 时 start=0 → copyVideo=true → 后端把**同一段原码流**
 * 搬回来，播放器还是在同一位置解不出来，而且用户得从头等（2026-12-18 定因）。
 * 传失败位置后后端从那一秒开始重编码，播放器回到同一位置才有可能真的恢复。
 *
 * <p>取两个信号的较大值：播放器报的失败位置（含 seek 目标）优先；内核关掉
 * MediaSource 后 `currentTime` 会被打回 0，所以再用进度回调的 lastTickPos 兜底。
 * ≤1 秒视为「起播就坏」，从 0 起转（此时 copy 也无害：整条流都坏）。
 */
export function failureStartAt(pos?: number, lastTick?: number): number {
  const a = Number(pos)
  const b = Number(lastTick)
  const best = Math.max(Number.isFinite(a) ? a : 0, Number.isFinite(b) ? b : 0)
  return best > 1 ? Math.floor(best) : 0
}

/**
 * hls.js 错误 → 用户可读文案（2026-12-05，交接清单 T1）。
 *
 * <p>以前错误页把 `${data.details}`（`manifestLoadError (403) [fatal]` 这种
 * 英文内部术语）直接拼给用户，再按"看门狗位置"猜一句括号——妈祖案例里
 * 猜的"清单能打开"与事实（清单本身 403）正好相反。
 *
 * <p>这里只用 hls.js 给的**真实值**（details + response.code）做映射，
 * 不猜。`kind` 语义与旧 classifyHlsDetail 完全一致：PlayView 靠它决定
 * 换线还是转码，不能变。
 */
export interface HlsErrorShape {
  details?: string
  fatal?: boolean
  type?: string
  response?: { code?: number }
}

export interface ParsedHlsError {
  kind: PlayErrorKind
  httpCode: number
  /** 一句话结论（第一层文案），无英文 code、无内部术语 */
  human: string
}

/** 是"清单/子清单"层的错误，而不是视频分片层 */
function isPlaylistError(details: string): boolean {
  return /manifest|levelload/i.test(details)
}

export function parseHlsError(data: HlsErrorShape): ParsedHlsError {
  const d = String(data.details || '')
  const httpCode = Number(data.response?.code) || 0
  const playlist = isPlaylistError(d)

  // kind：与 classifyHlsDetail 的语义逐条等价（换线/转码决策依赖它）
  let kind: PlayErrorKind = 'network'
  if (httpCode >= 400 && httpCode < 500) kind = 'http'
  else if (httpCode >= 500) kind = 'network'
  else if (/stall/i.test(d)) kind = 'stall'
  else if (/append|decode|remux|buffer/i.test(d)) kind = 'media'
  else if (/timeout/i.test(d)) kind = 'network'

  let human: string
  if (/keyload/i.test(d)) {
    human = '解密密钥拿不到，该线路可能已失效'
  } else if (httpCode === 403 || httpCode === 418) {
    human = playlist
      ? `这条线路已被源站拒绝（${httpCode}），大概率已失效`
      : '清单能打开，但视频分片被源站拒绝（防盗链）'
  } else if (httpCode === 404 || httpCode === 410) {
    human = playlist
      ? `这条线路的资源已下架（${httpCode}）`
      : '清单能打开，但视频分片已不存在（404）'
  } else if (httpCode >= 400 && httpCode < 500) {
    human = `源站返回 ${httpCode}，这条线路可能已失效`
  } else if (httpCode >= 500) {
    human = `源站开小差（${httpCode}），稍后再试或换一条线路`
  } else if (/timeout|time\s?out/i.test(d)) {
    human = '这条线路连不上（超时）'
  } else if (/stall/i.test(d)) {
    human = '画面长时间无进展（源站供流不稳）'
  } else if (/append|decode|remux/i.test(d)) {
    human = '浏览器解不了这条流的编码，换一条线路试试'
  } else {
    human = '连接源站失败（网络错误）'
  }
  return { kind, httpCode, human }
}
