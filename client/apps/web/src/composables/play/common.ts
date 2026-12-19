/*
 * 播放页各域共用的小工具（无状态）。
 *
 * 依赖方向（refactor-playbook §1）：`components/play/*` 与 `composables/play/*`
 * 只往下依赖这里与 `api/`、`stores/`，**不反向 import `views/PlayView.vue`**。
 */

/** vue-router 只解一层 query 编码；源站把整条 URL 塞进 id 时这里再解一层兜底 */
export function safeDecode(s: string): string {
  if (!s.includes('%')) return s
  try {
    return decodeURIComponent(s)
  } catch {
    return s
  }
}

/**
 * 「本次播放已试过的线路」sessionStorage 键。
 *
 * 存在 sessionStorage 是刻意的：App.vue 用 fullPath 做 key，换线路会重建
 * 整个页面；跨集不清，所以换集/手动换线必须显式清（见 switchEpisode/switchLine）。
 */
export const FAILED_LINES_KEY = 'meow.play.failedLines'

/** 秒 → m:ss / h:mm:ss（投屏遥控条用；错误页与播放器各自另有格式） */
export function fmtSec(sec: number): string {
  const s = Math.max(0, Math.floor(sec || 0))
  const h = Math.floor(s / 3600)
  const m = Math.floor((s % 3600) / 60)
  const ss = String(s % 60).padStart(2, '0')
  return h > 0 ? `${h}:${String(m).padStart(2, '0')}:${ss}` : `${m}:${ss}`
}

/**
 * TEMP 诊断（localStorage meow.debug=1 打开）：记录分配层关键决策。
 *
 * 播放页与各子域共用一份实现（原来只在主文件里），避免两处口径漂移。
 */
export function dbg(...a: unknown[]): void {
  try {
    if (localStorage.getItem('meow.debug') !== '1') return
    const w = window as unknown as { __dbg?: string[] }
    if (!w.__dbg) w.__dbg = []
    w.__dbg.push(a.map(String).join(' '))
  } catch {
    /* 忽略 */
  }
}
