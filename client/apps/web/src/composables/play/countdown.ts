/**
 * 连播倒计时域：状态 + 计时器。
 *
 * 从 `views/PlayView.vue` 原样搬出（行为未改）。跳集动作由调用方注入 ——
 * 倒计时到点走的是和「立即播放」同一条 switchEpisode。
 */
import { computed, ref, onBeforeUnmount } from 'vue'
import type { Ref } from 'vue'

export interface CountdownDeps {
  /** 设置的「自动连播」延迟秒数（0/未设 → 5 秒） */
  prefs: { autoNextDelay?: number }
  playlist: Ref<Array<{ name: string }>>
  switchEpisode: (i: number) => void
}

export function useCountdown(deps: CountdownDeps) {
  const { prefs, playlist } = deps
  const { switchEpisode } = deps

  /** 倒计时浮层状态；null = 不显示 */
  const countdown = ref<{ next: number; left: number } | null>(null)
  let countdownTimer: number | undefined

  function startCountdown(nextIndex: number) {
    cancelCountdown()
    countdown.value = { next: nextIndex, left: prefs.autoNextDelay || 5 }
    countdownTimer = window.setInterval(() => {
      const c = countdown.value
      if (!c) return
      c.left -= 1
      if (c.left > 0) return
      cancelCountdown()
      switchEpisode(c.next)
    }, 1000)
  }

  function cancelCountdown() {
    clearInterval(countdownTimer)
    countdownTimer = undefined
    countdown.value = null
  }

  /** 倒计时浮层上的「立即播放」 */
  function playNextNow() {
    const c = countdown.value
    if (!c) return
    const next = c.next
    cancelCountdown()
    switchEpisode(next)
  }

  const nextEpName = computed(() => {
    const c = countdown.value
    if (!c) return ''
    return playlist.value[c.next]?.name || `第 ${c.next + 1} 集`
  })

  /* 计时器随域收尾（原来在播放页的 onBeforeUnmount 里清） */
  onBeforeUnmount(cancelCountdown)

  return { countdown, startCountdown, cancelCountdown, playNextNow, nextEpName }
}
