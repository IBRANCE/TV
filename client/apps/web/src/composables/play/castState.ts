/**
 * 投屏域（DLNA / 猫窝接收端）：设备发现、会话推送、轮询、遥控。
 *
 * 从 `views/PlayView.vue` 原样搬出，**行为未改**：只把外部依赖改成显式
 * `deps` 注入；域内状态（设备表、会话、轮询计时器）全部随域走，
 * 不留一半在主文件（重构 playbook §1 第 2 条）。
 *
 * 依赖方向：本模块只吃 `api/`、`compat/shell` 与同目录 `common.ts`；
 * 反向回调（写历史 / 播完连播）由调用方以函数注入。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { ComputedRef, Ref } from 'vue'
import { castBase, fetchPlay, proxyDanmaku, proxyStream, sanitizeCastHeader } from '@/api'
import type { CastEpisode } from '@/api/library'
import type { PlayResult } from '@/api/types'
import { isWideLayout } from '@/compat/shell'
import { safeDecode } from './common'

/** 播放器只需要这几个方法（结构化类型，不把 12k 行的 SFC 拉进类型依赖） */
export interface PlayPlayer {
  pauseSilent: () => void
  play: () => void
  seekTo: (sec: number) => void
  stop: () => void
}

/** 投屏域的外部依赖：都是播放页已经算好的状态与回调 */
export interface CastDeps {
  isLibraryPlay: Ref<boolean>
  needsParser: Ref<boolean>
  play: Ref<PlayResult | null>
  needsParse: (r: PlayResult) => boolean
  src: Ref<string>
  site: string
  flag: Ref<string>
  title: string
  titleYear: string
  vodId: string
  epName: Ref<string>
  playlist: Ref<Array<{ name: string; url: string }>>
  currentIndex: ComputedRef<number>
  player: Ref<PlayPlayer | undefined>
  flushToHistory: (final: boolean, info?: { pos: number; dur: number }) => void
  onEnded: () => void
}

/** 投屏设备：DLNA 标准渲染器，或装了我们的设备（kind=meow）。 */
export type CastDev = {
  name: string
  host: string
  location: string
  controlUrl: string
  connControlUrl?: string
  udn?: string
  type?: string
  kind?: 'dlna' | 'meow'
  base?: string
  token?: string
}

export function useCast(deps: CastDeps) {
  /* 解构到同名局部量：域内代码保持搬出前的写法，搬移 diff 不带重命名 */
  const {
    isLibraryPlay,
    needsParser,
    play,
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
  } = deps
  const { needsParse, flushToHistory, onEnded } = deps
// ---------------------------------------------------------------- 投屏

/** 当前能不能投：要有可直接推的 http 地址（解析器出来的地址常带时效，不适合推） */
const canCastCurrent = computed(() => {
  if (isLibraryPlay.value) return false
  // 需要专用解析器的源投出去，电视端只会拿到一串加密串；组件 props 注释也是这么约定的
  if (needsParser.value) return false
  if (play.value && needsParse(play.value)) return false
  const raw = play.value?.url
  const u = typeof raw === 'string' ? raw : ''
  return !!u && /^https?:/i.test(u)
})

const castDevices = ref<CastDev[]>([])
const castLastDevice = ref<CastDev | null>(null)
const LAST_DEVICE_KEY = 'meow.cast.last-device'
const castBusy = ref(false)
const castSearching = ref(false)
const castMsg = ref('')
/** 成功提示画在播放器 overlay 里（全屏也看得见），面板 900ms 后自动收起 */
const castToast = ref('')
let castToastTimer: number | undefined
/** 面板打开序号：成功自动收起时避免把用户刚重开的面板关掉 */
let castPanelSeq = 0
function showCastToast(text: string, ms = 2200) {
  castToast.value = text
  window.clearTimeout(castToastTimer)
  castToastTimer = window.setTimeout(() => (castToast.value = ''), ms)
}

function castDeviceKey(d: CastDev): string {
  return d.udn || d.controlUrl || d.base || d.host || d.name
}

/** 上次投屏设备的 key（面板标「上次」用；模板不再直接调域内函数） */
const castLastKey = computed(() => (castLastDevice.value ? castDeviceKey(castLastDevice.value) : ''))

function readLastCastDevice(): CastDev | null {
  try {
    const raw = localStorage.getItem(LAST_DEVICE_KEY)
    const d = raw ? (JSON.parse(raw) as CastDev) : null
    return d?.controlUrl || d?.base ? d : null
  } catch {
    return null
  }
}

function saveLastCastDevice(d: CastDev) {
  try {
    localStorage.setItem(LAST_DEVICE_KEY, JSON.stringify(d))
  } catch {
    /* 隐私模式忽略 */
  }
}

/**
 * 不能投的原因。
 *
 * <p>★ 2026-11-20 起播放器右上角入口在不可投时**整颗不渲染**（用户定），
 * 所以这里不再给按钮当 tooltip，只留给 `openCast` 的兜底提示 —— 入口虽然
 * 没了，但代码路径（以及将来别的入口）仍要能说清楚为什么不能投。
 */
const castReason = computed(() => {
  if (isLibraryPlay.value) return '片库直连播放不能投屏'
  if (needsParser.value) return '该源需要专用解析器，投出去电视无法播放'
  if (play.value && needsParse(play.value)) return '这条线路需要解析，不能直接投屏'
  return '当前没有可投屏的播放地址'
})

/** 设备分组：猫窝（带弹幕/跳片头）优先，其它 DLNA 电视在后 */
const castGroups = computed(() =>
  [
    { kind: 'meow', title: 'TV 设备', items: castDevices.value.filter((d) => d.kind === 'meow') },
    { kind: 'dlna', title: 'DLNA 电视', items: castDevices.value.filter((d) => d.kind !== 'meow') },
  ].filter((g) => g.items.length > 0),
)

/** 宽屏（非 TV 壳）把面板锚到触发按钮；窄屏/TV 仍居中 */
const castAnchorLeft = ref<number | null>(null)
const castPanelAnchored = computed(() => {
  if (castAnchorLeft.value == null) return false
  return isWideLayout()
})
const castPanelStyle = computed(() => {
  if (!castPanelAnchored.value || castAnchorLeft.value == null) return {}
  const root = parseFloat(getComputedStyle(document.documentElement).fontSize) || 16
  const width = 22 * root
  const left = Math.max(8, Math.min(castAnchorLeft.value, window.innerWidth - width - 8))
  // 图标在右上角：面板挂在它下面；给底栏留出 5.75rem（4.25 + 5.75 合计 10rem）
  return { left: `${left}px`, top: '4.25rem', maxHeight: 'calc(100dvh - 10rem)' }
})

/** 已投的会话。null = 当前没在投屏。 */
interface CastSession {
  device: CastDev
  title: string
  /** B 类会话 id（DLNA 没有）。 */
  sessionId?: string
}

const castSession = ref<CastSession | null>(null)
const castState = ref('')
const castPosition = ref(0)
const castDuration = ref(0)
/** 连续 5 次轮询失败 → 判定接收端消失 */
const castLost = ref(false)
/** A 类设备"回了 playing 但 position/duration 一直是 0"的看门狗（V9 这类占位 DMR） */
const castStall = ref(false)
/** B 类接收端明确回报的播放失败（页面报错/起播超时） */
const castError = ref('')
const castSeekMax = computed(() => Math.max(1, Math.round(castDuration.value || 0)))
let castPollTimer: number | undefined
let castFailCount = 0
let castLastFlush = 0
let castEndedHandled = false
let castStallCount = 0

const CAST_STORE_KEY = 'meow.cast.session'

/** UPnPError → 人话。不同 code 处置完全不同。 */
const CAST_HINT: Record<string, string> = {
  '701': '电视状态不对，稍后重试',
  '402': '电视不接受这个地址',
  '602': '电视不支持这个操作',
  '710': '电视不支持这种拖动',
  '711': '拖动位置不合法',
}

function saveCastSession() {
  try {
    if (castSession.value) localStorage.setItem(CAST_STORE_KEY, JSON.stringify(castSession.value))
    else localStorage.removeItem(CAST_STORE_KEY)
  } catch {
    /* 忽略 */
  }
}

/** 离开播放页甚至重启应用后再回来，仍能恢复对电视会话的控制（电视一直在放）。 */
function restoreCastSession() {
  try {
    const raw = localStorage.getItem(CAST_STORE_KEY)
    if (!raw) return
    const s = JSON.parse(raw) as CastSession
    if (!s?.device?.controlUrl) return
    castSession.value = s
    startCastPoll()
  } catch {
    /* 忽略 */
  }
}

function stopCastPoll() {
  if (castPollTimer) window.clearInterval(castPollTimer)
  castPollTimer = undefined
}

function startCastPoll() {
  stopCastPoll()
  castFailCount = 0
  castStallCount = 0
  castLost.value = false
  castStall.value = false
  castError.value = ''
  castPollTimer = window.setInterval(() => void pollCast(), 1500)
  void pollCast()
}

async function pollCast() {
  const s = castSession.value
  if (!s) return
  const { castStatus, castSessionStatus } = await import('@/api/library')
  const st = s.device.kind === 'meow'
    ? await castSessionStatus(s.device, s.sessionId || '')
    : await castStatus(s.device)
  if (!st.ok) {
    castFailCount += 1
    if (castFailCount >= 5) {
      castLost.value = true
      stopCastPoll()
      castSession.value = null
      saveCastSession()
    }
    return
  }
  castFailCount = 0
  castState.value = st.state || ''
  castPosition.value = st.position || 0
  castDuration.value = st.duration || 0
  if (castState.value === 'failed') {
    castError.value = st.msg || '接收端播放失败'
  } else if (castState.value === 'playing') {
    castError.value = ''
  }
  /*
   * A 类里有"只回 PLAYING、不取流"的占位 DMR（投影仪的 投屏电视V9：Set 后
   * NrTracks=0、position/duration 永远 0）。9 秒还这样就在遥控条上明说，
   * 别让用户以为在缓冲。B 类不参与（页面起播前几秒 duration=0 是正常的）。
   */
  if (
    s.device.kind !== 'meow' &&
    castState.value === 'playing' &&
    castDuration.value === 0 &&
    castPosition.value === 0
  ) {
    castStallCount += 1
    if (castStallCount >= 6) castStall.value = true
  } else {
    castStallCount = 0
    castStall.value = false
  }
  // 投屏期间历史要写"电视的位置"，否则下次续播会跳回本机停在 0 的旧点
  const now = Date.now()
  if (castDuration.value > 0 && now - castLastFlush > 10000) {
    castLastFlush = now
    flushToHistory(false, { pos: castPosition.value, dur: castDuration.value })
  }
  // 播完：本地 onEnded 永远不会触发，由接收端状态驱动
  if (
    !castEndedHandled &&
    castDuration.value > 0 &&
    castPosition.value >= castDuration.value - 5 &&
    (castState.value === 'stopped' || castState.value === 'paused')
  ) {
    castEndedHandled = true
    onEnded()
  }
}

/**
 * B 类会话建立后，等接收页真正起播再算成功。
 *
 * <p>接收端现在先回 pending（会话接住），由接收页第一次进度回报切成 playing。
 * 没源的电视、白屏、解码失败都会停在 pending → failed；这里等不到就直接
 * 回失败，调用方不会把本机暂停掉。
 */
async function waitCastPlaying(
  s: CastSession,
  timeoutMs = 12_000,
): Promise<{ ok: boolean; msg?: string; state?: string }> {
  const { castSessionStatus } = await import('@/api/library')
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    const st = await castSessionStatus(s.device, s.sessionId || '')
    if (st.ok) {
      if (st.state === 'playing' || st.state === 'paused') {
        return { ok: true, state: st.state }
      }
      if (st.state === 'failed') {
        return { ok: false, msg: st.msg || '接收端播放失败' }
      }
    }
    await new Promise((r) => window.setTimeout(r, 500))
  }
  return { ok: false, msg: '接收端没有开始播放' }
}

/**
 * 组接收端可切的剧集清单。
 *
 * <p>接收端不查自己的站点列表，也不调用解析器；发送端在投屏前把当前集和
 * 接下来两集地址算成可直链/代理链。更远集解析失败就降级成只播已就绪集，
 * 不能因此挡住首次投屏。
 */
async function buildCastEpisodes(
  currentUrl: string,
  currentOrigin: string,
  currentDanmakuUrl: string,
  text: string,
  cb: { base: string; token: string },
): Promise<CastEpisode[]> {
  const episodes: CastEpisode[] = [
    {
      name: epName.value || text,
      url: currentUrl,
      title: text,
      danmakuUrl: currentDanmakuUrl,
      originUrl: currentOrigin,
    },
  ]
  const after = playlist.value.slice(currentIndex.value + 1)
  if (!after.length) return episodes
  for (let j = 0; j < after.length; j++) {
    const next = after[j]
    if (!next?.name) continue
    if (j >= 2) {
      // 更远的集只带标题占位；接收端展示为不可选，避免投屏前把整剧全解析一遍。
      episodes.push({ name: next.name, url: '' })
      continue
    }
    try {
      const nr = await fetchPlay(site, flag.value, safeDecode(next.url))
      const raw = Array.isArray(nr.url) ? nr.url[0] : nr.url
      if (!raw || needsParse(nr)) continue
      const nextUrl = proxyStream(raw, sanitizeCastHeader(nr.header), {
        base: cb.base,
        token: cb.token,
        site,
      })
      const nextDm = proxyDanmaku(title, next.name, {
        base: cb.base,
        token: cb.token,
        year: titleYear,
      })
      episodes.push({
        name: next.name,
        url: nextUrl,
        title: `${title} · ${next.name}`,
        danmakuUrl: nextDm,
        originUrl: raw,
      })
    } catch {
      /* 下一集不可用时不影响当前投屏 */
    }
  }
  return episodes
}

/**
 * 把当前媒体重推到电视（切集 / 切线路 / 首次投屏共用）。
 *
 * 顺序：SetAVTransportURI + Play，再等设备进播放态后 Seek 到原位置
 * （Set 会把位置重置为 0；不等就 Seek 会被 701 拒）。
 */
async function pushCast(mediaUrl: string, position: number, titleText?: string): Promise<boolean> {
  const s = castSession.value
  if (!s) return false
  const cb = await castBase(s.device.host)
  if (!cb) {
    castMsg.value = '没有可用的局域网地址，无法投屏'
    return false
  }
  const proxied = proxyStream(mediaUrl, sanitizeCastHeader(play.value?.header), {
    base: cb.base,
    token: cb.token,
    site,
  })
  const text = titleText || `${title}${epName.value ? ' · ' + epName.value : ''}`
  const { castControl, castProtocols, castSessionCommand, castSessionPlay } =
    await import('@/api/library')

  if (s.device.kind === 'meow') {
    // B 类：推会话（带弹幕地址），接收端自己播放并汇报状态
    const danmakuUrl = proxyDanmaku(title, epName.value || '1', {
      base: cb.base,
      token: cb.token,
      year: titleYear,
    })
    const episodes = await buildCastEpisodes(proxied, mediaUrl, danmakuUrl, text, cb)
    const r = await castSessionPlay(
      s.device,
      {
        url: proxied,
        title: text,
        danmakuUrl,
        episodes,
        episodeIndex: 0,
        originUrl: mediaUrl,
        site,
        vodId: vodId || undefined,
        ep: epName.value || undefined,
        position: Math.round(position),
      },
    )
    if (!r.ok) {
      castMsg.value = r.msg || '投屏失败'
      return false
    }
    s.sessionId = r.sessionId || ''
    s.title = text
    saveCastSession()
    castState.value = r.state || 'pending'
    castPosition.value = position
    castEndedHandled = false
    castLastFlush = Date.now()
    if (!castPollTimer) startCastPoll()
    // 老接收端会直接回 playing；新接收端回 pending，等接收页确认起播。
    if (castState.value !== 'playing' && castState.value !== 'paused') {
      const w = await waitCastPlaying(s)
      if (!w.ok) {
        await castSessionCommand(s.device, s.sessionId, 'stop')
        castMsg.value = w.msg || '接收端没有开始播放'
        castSession.value = null
        saveCastSession()
        stopCastPoll()
        return false
      }
      castState.value = w.state || 'playing'
    }
    return true
  }

  /*
   * A 类（DLNA）能力预判：Sink 列表里完全没有 video/* 的（典型是小爱音箱这类音频渲染器）
   * 直接拒，别让用户等了半天只看到"设备没有响应"。
   * 列表为空表示设备没实现 GetProtocolInfo，只能放行（很多电视确实不报）。
   */
  const sink = await castProtocols(s.device)
  // `http-get:*:*:*` 是"什么都收"的通用声明（GUPnP 常见），不能当成不支持视频
  const videoish = (p: string) =>
    /video\//i.test(p) || /mpegurl/i.test(p) || /http-get:\*:\*:\*/i.test(p)
  if (sink.length && !sink.some(videoish)) {
    castMsg.value = '这台设备只支持音频，不能投视频'
    return false
  }
  const r = await castControl('play', s.device, { url: proxied, title: text })
  if (!r.ok) {
    const hint = r.code ? CAST_HINT[r.code] || '' : ''
    castMsg.value = `${r.msg || '投屏更新失败，电视仍在播上一集'}${hint ? '（' + hint + '）' : ''}`
    return false
  }
  s.title = text
  saveCastSession()
  castState.value = 'playing'
  castPosition.value = position
  castEndedHandled = false
  castLastFlush = Date.now()
  if (position > 2) {
    window.setTimeout(() => {
      void castControl('seek', s.device, { seconds: Math.round(position) })
    }, 1200)
  }
  if (!castPollTimer) startCastPoll()
  return true
}

/** 投屏中切集/切线路：新地址到达后自动重推，本地保持暂停（否则两边同时出声）。 */
watch(src, () => {
  if (!castSession.value) return
  const raw = play.value?.url
  const u = typeof raw === 'string' ? raw : ''
  if (!u || !/^https?:/i.test(u)) return
  void pushCast(u, castPosition.value)
})

async function castToggle() {
  const s = castSession.value
  if (!s) return
  const { castControl, castSessionCommand } = await import('@/api/library')
  const pause = castState.value === 'playing'
  const action = pause ? 'pause' : 'play'
  const r = s.device.kind === 'meow'
    ? await castSessionCommand(s.device, s.sessionId || '', action)
    : await castControl(action, s.device)
  if (r.ok) castState.value = pause ? 'paused' : 'playing'
}

/** 遥控条拖动：秒数由 CastRemote 从 input 值解析后发上来 */
async function onCastSeek(value: number) {
  const v = Number(value)
  if (!Number.isFinite(v)) return
  castPosition.value = v
  const s = castSession.value
  if (!s) return
  const { castControl, castSessionCommand } = await import('@/api/library')
  if (s.device.kind === 'meow') {
    await castSessionCommand(s.device, s.sessionId || '', 'seek', Math.round(v))
  } else {
    await castControl('seek', s.device, { seconds: Math.round(v) })
  }
}

/** 停止投屏：读最后位置 → 本机从该位置续播。 */
async function stopCast(resume = true) {
  const s = castSession.value
  if (!s) return
  const { castControl, castSessionCommand } = await import('@/api/library')
  const pos = castPosition.value
  const dur = castDuration.value
  if (s.device.kind === 'meow') {
    await castSessionCommand(s.device, s.sessionId || '', 'stop')
  } else {
    await castControl('stop', s.device)
  }
  stopCastPoll()
  castSession.value = null
  castState.value = ''
  castLost.value = false
  castStall.value = false
  castError.value = ''
  castEndedHandled = false
  saveCastSession()
  castMsg.value = ''
  if (pos > 1) flushToHistory(true, { pos, dur })
  if (!resume) return
  window.setTimeout(() => {
    if (pos > 1) player.value?.seekTo?.(pos)
    player.value?.play?.()
  }, 300)
}

// 离开播放页不停止投屏（电视继续放）；只停本地轮询。
onMounted(restoreCastSession)

onBeforeUnmount(stopCastPoll)

/** 成功提示的计时器也随域收尾（原来在播放页的 onBeforeUnmount 里清） */
onBeforeUnmount(() => window.clearTimeout(castToastTimer))

/** 打开投屏面板并开始发现设备。anchor 是触发按钮在播放器内的左偏移（宽屏锚定用）。 */
async function openCast(anchor?: { left?: number }) {
  if (!canCastCurrent.value) {
    showCastToast(castReason.value)
    return
  }
  castAnchorLeft.value = typeof anchor?.left === 'number' ? anchor.left : null
  castPanelSeq += 1
  castSearching.value = true
  castMsg.value = ''
  castDevices.value = []
  // 打开投屏面板 = 接受被投：同时把本机接收端开起来（只监听，不弹窗）
  try {
    const { setReceiver } = await import('@/api/library')
    localStorage.setItem('meow.cast.receiver', '1')
    void setReceiver(true)
  } catch {
    /* 忽略：接收端起不来不影响当发送端 */
  }
  try {
    const { castDiscover } = await import('@/api/library')
    const list = await castDiscover(3000)
    // 上次投屏的设备排最前；我们的设备排前面（B 类体验更好：带弹幕/跳片头）；其他电视在后
    const last = readLastCastDevice()
    castLastDevice.value = last
    if (last) {
      const idx = list.findIndex((d) => castDeviceKey(d) === castDeviceKey(last))
      if (idx >= 0) {
        const [found] = list.splice(idx, 1)
        list.unshift(found)
      }
      // 没重新发现到的旧设备不补死入口：端口/令牌已失效，点了只会失败。
    }
    castDevices.value = list.sort(
      (a, b) => (a.kind === 'meow' ? 0 : 1) - (b.kind === 'meow' ? 0 : 1),
    )
    if (!castDevices.value.length) {
      castMsg.value = '没找到可投屏的设备。确认电视和这台设备在同一个局域网，且电视开了投屏/DLNA。'
    }
  } finally {
    castSearching.value = false
  }
}

/** 关掉投屏面板（返回键 / 面板上的关闭按钮共用） */
/** 面板是否开着（返回键据此决定先关面板还是返回上一页） */
const castPanelOpen = computed(
  () => castSearching.value || castDevices.value.length > 0 || !!castMsg.value,
)

function closeCast() {
  castDevices.value = []
  castMsg.value = ''
  castSearching.value = false
  castAnchorLeft.value = null
}

/** 推给选中的设备 */
async function castTo(dev: CastDev) {
  const raw = play.value?.url
  const u = typeof raw === 'string' ? raw : ''
  if (!u) return
  castBusy.value = true
  try {
    const text = `${title}${epName.value ? ' · ' + epName.value : ''}`
    // 先建会话再推：pushCast 负责取局域网旁路地址、加令牌、抓描述失败回滚
    castSession.value = { device: dev, title: text }
    const ok = await pushCast(u, 0, text)
    if (ok) {
      saveLastCastDevice(dev)
      // 投上去了本地就暂停，避免两边同时放
      player.value?.pauseSilent?.()
      castMsg.value = ''
      showCastToast(`已投到「${dev.name}」`)
      // 成功后面板自动收起，别继续盖着画面；遥控条仍在左上角
      const seq = castPanelSeq
      window.setTimeout(() => {
        if (seq === castPanelSeq) closeCast()
      }, 900)
    } else {
      castMsg.value = castMsg.value || '投屏失败'
      castSession.value = null
      saveCastSession()
      stopCastPoll()
    }
  } finally {
    castBusy.value = false
  }
}
  return {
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
    /** 导出给「切集/切线路自动重推」之外的自愈路径（本域内已用） */
    pushCast,
  }
}
