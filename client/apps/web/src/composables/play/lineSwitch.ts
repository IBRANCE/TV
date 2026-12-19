/**
 * 线路切换域：换线时把用户"停在同一集"，并处理手动/自动换线的记账差异。
 *
 * 从 `views/PlayView.vue` 原样搬出（行为未改）。路由跳转仍是唯一入口
 * （App.vue 用 fullPath 做 key），所以这里只发 router.replace。
 */
import type { ComputedRef, Ref } from 'vue'
import type { Router } from 'vue-router'
import { setLinePref } from '@/stores/linePref'
import { FAILED_LINES_KEY } from './common'

export interface LineSwitchDeps {
  router: Router
  site: string
  title: string
  vodId: string
  flag: Ref<string>
  lines: Ref<Array<{ name: string; episodes: Array<{ name: string; url: string }> }>>
  epName: Ref<string>
  currentIndex: ComputedRef<number>
  lineAttempts: Ref<Array<{ name: string; human: string }>>
  nextLineCandidate: ComputedRef<{ name: string } | null>
  player: Ref<{ pauseSilent?: () => void } | undefined>
  /**
   * 换线失败时要落的错误文案（可选）。
   *
   * <p>2026-12-18 实机：错误页点「切换到「X」」后整页空白。调用方在这之前已经把
   * `error` 清空、只留一个 autoRetryHint，而那段提示渲染在**播放器内部**——
   * 没有 src 就没有播放器，于是提示和错误页一起消失，页面只剩纯黑。
   * 换线这条路只要走不通，就必须留下一条用户看得见的错误。
   */
  error?: Ref<string>
  /**
   * 清空「已试过线路」后通知调用方（换线成功会清，错误页的候选要跟着重算）。
   *
   * <p>sessionStorage 不是响应式的：不 bump 的话 `nextLineCandidate` 会一直用
   * 缓存值 —— 实测表现为自动换线一轮之后错误页再也没有「切换到 X」按钮。
   */
  onFailedLinesChanged?: () => void
  /** 换线前落盘当前进度（必须在路由跳转之前） */
  flushToHistory: (final: boolean, info?: { pos: number; dur: number }) => void
}

export function useLineSwitch(deps: LineSwitchDeps) {
  const { router, site, title, vodId, flag, lines, epName, currentIndex, lineAttempts, nextLineCandidate, player } = deps
  const { flushToHistory } = deps

// ---------------------------------------------------------------- 线路切换

/**
 * 在新线路里找"同名的集"。
 *
 * 不同线路的集名一般一致（「第03集」），但地址必然不同（签名/域名各异），
 * 所以只能按名字对；名字对不上时退回同下标，再不行才回第一集。
 *
 * 实测必须做这层映射：换线路回第一集等于把用户看到的第 12 集丢掉，
 * 而且进度也没法接着用（进度是"这一集看到第几秒"）。
 */
function sameEpisodeIn(line: { episodes: Array<{ name: string; url: string }> }) {
  const eps = line.episodes
  if (!eps.length) return null
  if (epName.value) {
    const byName = eps.find((e) => e.name === epName.value)
    if (byName) return byName
  }
  const i = currentIndex.value
  if (i >= 0 && i < eps.length) return eps[i]
  return eps[0]
}

/**
 * 换一条线路，停在当前这一集。
 *
 * `auto` 为 true 表示这是播放失败后的自动换源：不记线路偏好
 * （用户没选，是程序挑的），也不重置已试过的线路记录，只带一个轻提示。
 */
function switchLine(name: string, opts: { auto?: boolean } = {}) {
  if (name === flag.value) return
  const line = lines.value.find((l) => l.name === name)
  const ep = line ? sameEpisodeIn(line) : null
  if (!line || !ep) {
    // 走不通也要留下可见结论：静默返回 = 调用方那边已经是空白页（见 error 的注释）
    if (deps.error) {
      deps.error.value = line
        ? `线路「${name}」里没有「${epName.value || '这一集'}」，换一条线路或返回重选`
        : `找不到线路「${name}」（线路表已更新），返回列表重选`
    }
    return
  }
  // 与换集同因：播放器保持挂载，换线期间必须先把旧视频停下来。
  // 端内原生渲染例外（声音在 VLC 那边，pause() 打不到它），交给 open 换片。
  player.value?.pauseSilent?.()
  if (!opts.auto) {
    // 手动换线路：用户主动选择，清掉自动换源的失败记录重新计
    try {
      sessionStorage.removeItem(FAILED_LINES_KEY)
    } catch {
      /* 忽略 */
    }
    // 失败记录清空了：让错误页的候选重算（sessionStorage 不是响应式的）
    deps.onFailedLinesChanged?.()
    // 线路清单也从头记（T4：错误页只列本轮尝试过的）
    lineAttempts.value = []
    // 记住这次选择，下次同片直接用它（切集/重进详情页/历史续播都生效）
    if (vodId) setLinePref(site, vodId, name)
  }
  // 换线前落盘当前进度。**不能 clearProgress**——上一版在这里清了一次，
  // 紧接着的 flushToHistory 又被它自己抹掉，表现成"换过线路就没了进度"。
  flushToHistory(true)
  router.replace({
    name: 'play',
    params: { site },
    query: {
      flag: name,
      id: ep.url,
      name: title,
      ep: ep.name,
      vod: vodId || undefined,
      list: JSON.stringify(line.episodes),
    },
  })
}

/**
 * 错误页的「换个线路」：直接切到下一条线路。
 *
 * 线路面板已经收进播放器底栏，错误页这里不再弹面板——
 * 页面本身就是"没播起来"的状态，再弹一个列表反而更绕。
 */
function switchToNextLine() {
  const cand =
    nextLineCandidate.value || lines.value.find((l) => l.name !== flag.value)
  if (!cand) {
    // 没有候选也要说话：错误页那个按钮已经按下去了，静默 = 没反应
    if (deps.error) deps.error.value = '没有其它可换的线路了，返回重选源或稍后再试'
    return
  }
  switchLine(cand.name)
}


  return { sameEpisodeIn, switchLine, switchToNextLine }
}
