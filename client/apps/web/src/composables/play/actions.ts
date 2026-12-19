/**
 * 播放页对外的「动作」注册（AI 面板 / 外部 MCP 调）：换线、重试、换集。
 *
 * 从 `views/PlayView.vue` 原样搬出（行为未改），依赖由播放页注入。
 */
import { onBeforeUnmount, onMounted } from 'vue'
import type { ComputedRef, Ref } from 'vue'
import { registerAction, unregisterAction, waitPlaying } from '@/actions/registry'
import { episodeNumber } from '@/stores/history'

export interface PlayActionsDeps {
  flag: Ref<string>
  lines: Ref<Array<{ name: string; episodes: Array<{ name: string; url: string }> }>>
  playlist: Ref<Array<{ name: string; url: string }>>
  nextLineCandidate: ComputedRef<{ name: string } | null>
  switchLine: (name: string) => void
  retryFromError: () => void
  switchEpisode: (i: number) => void
}

export function usePlayActions(deps: PlayActionsDeps) {
  const { flag, lines, playlist, nextLineCandidate } = deps
  const { switchLine, retryFromError, switchEpisode } = deps

/**
 * 把播放页的能力注册成"动作"，供 AI 面板 / 外部 MCP 调用。
 *
 * 只注册可逆、无数据损失的动作（danger: none）：换线、重试、换集。
 * 转码/清缓存这类改状态的操作留 confirm 级，不让模型自主执行。
 */
function registerPlayActions() {
  registerAction({
    id: 'play.switch_line',
    title: '换播放线路',
    desc: '当前这一集播放失败/卡顿时切到另一条线路。用户说「换条线路 / 换条源试试」时用；不传 line 就切到下一条候选。',
    scope: 'play',
    danger: 'none',
    params: [
      { name: 'line', type: 'string', desc: '线路名；不填则切到下一条候选', required: false },
    ],
    run: async (args) => {
      const before = flag.value
      const want = String(args.line || '').trim()
      let target = want
        ? lines.value.find((l) => l.name === want)
        : nextLineCandidate.value
      /*
       * 显式指定当前线路、或候选算回了当前线路 → 必须换一条。
       * 踩过（2026-11-30）：候选为空时回退到"任意非当前线路"，但算出来的
       * 仍是当前那条，switchLine 内部 `name === flag` 直接 return，
       * 而工具层照样报"已切到线路 X" —— 假成功比失败更难查。
       */
      if (!target || target.name === before) {
        target = lines.value.find((l) => l.name !== before)
      }
      if (!target || target.name === before) {
        return { ok: false, detail: `当前已是线路「${before}」，没有其它线路可换` }
      }
      switchLine(target.name)
      return { ok: true, detail: `已请求切换到线路「${target.name}」` }
    },
    verify: () => waitPlaying(8000),
  })
  registerAction({
    id: 'play.retry',
    title: '重试当前线路',
    desc: '重新取一次当前线路的播放地址并起播。用户说「重试 / 再试一次 / 重新加载」时用。',
    scope: 'play',
    danger: 'none',
    run: async () => {
      retryFromError()
      return { ok: true, detail: '已重新请求当前线路' }
    },
    verify: () => waitPlaying(10_000),
  })
  registerAction({
    id: 'play.switch_episode',
    title: '切集',
    desc: '切到指定的一集。参数 ep 用集名或集号（如「第3集」或「3」）。',
    scope: 'play',
    danger: 'none',
    params: [{ name: 'ep', type: 'string', desc: '集名或集号', required: true }],
    run: async (args) => {
      const want = String(args.ep || '').trim()
      if (!want) return { ok: false, detail: '缺少集数' }
      const n = episodeNumber(want)
      let idx = playlist.value.findIndex((e) => e.name === want)
      if (idx < 0 && n) {
        idx = playlist.value.findIndex((e) => episodeNumber(e.name) === n)
      }
      if (idx < 0) {
        return { ok: false, detail: `没有找到第「${want}」集（共 ${playlist.value.length} 集）` }
      }
      switchEpisode(idx)
      return { ok: true, detail: `已切到「${playlist.value[idx].name}」` }
    },
    verify: () => waitPlaying(12_000),
  })
}

onMounted(registerPlayActions)
onBeforeUnmount(() => {
  unregisterAction('play.switch_line')
  unregisterAction('play.retry')
  unregisterAction('play.switch_episode')
})


}
