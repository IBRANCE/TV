import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 自动起播的接线门禁（2026-11-29）。
 *
 * 用户报的是「切集后（或跳过片头）直接暂停」——症状在播放器，根因却分散在
 * 三个地方，任何一个改回去都会复发，且单测（纯函数）锁不到：
 *
 *   ① 换集/换线的"先停旧片"必须走 pauseSilent：pause() 会写 userPausedAt，
 *      play 事件的 2.5 秒窗口据此把新集自动起播压回暂停；
 *   ② seek 后的续播判据要认 `!v.paused`：起播瞬间跳片头时 playing 还是 false，
 *      只认 playing 会让 hls 重载把内核打回 paused 后无人恢复；
 *   ③ pause 事件只在"用户暂停"时清 800ms 补播欠账：内核换源/重载也会派
 *      pause，一律清掉等于把自动起播的兜底提前作废。
 *
 * 另外锁住弹幕面板诊断行（来源 + 抓取参数）的前后端接线，
 * 它靠一个自定义响应头，删一边就静默失效。
 */
const REPO = join(__dirname, '..', '..', '..', '..')

function read(...parts: string[]): string {
  return readFileSync(join(REPO, ...parts), 'utf8')
}

const player = read('client', 'apps', 'web', 'src', 'components', 'player', 'VideoPlayer.vue')
const play = read('client', 'apps', 'web', 'src', 'views', 'PlayView.vue')
// 2026-12-17 弹幕域搬出 ApiServer：X-Danmaku-Params 两侧都在用，拼接两处。
const host = [
  read('server', 'host', 'src', 'shared', 'ApiServer.java'),
  read('server', 'host', 'src', 'shared', 'routes', 'DanmakuRoutes.java'),
].join('\n')

describe('自动起播：程序性暂停不能污染 userPausedAt', () => {
  it('VideoPlayer 暴露 pauseSilent，且它不写 userPausedAt', () => {
    expect(player).toContain('function pauseSilent()')
    expect(player).toContain('pauseSilent,')
    const fn = player.slice(player.indexOf('function pauseSilent()'))
    const body = fn.slice(0, fn.indexOf('\n}'))
    expect(body).not.toContain('userPausedAt')
    expect(body).not.toContain('bgKeepPlaying')
  })

  })

describe('自动起播：seek 与 pause 的判据', () => {
  it('seeking 里续播意图取 playing 与 !v.paused 的并集', () => {
    const at = player.indexOf("addEventListener('seeking'")
    expect(at).toBeGreaterThan(-1)
    const seg = player.slice(at, at + 900)
    expect(seg).toContain('resumeAfterSeek = playing.value || !v.paused')
  })

  it('pause 事件只在用户暂停时清 800ms 补播欠账', () => {
    const at = player.indexOf("addEventListener('pause'")
    expect(at).toBeGreaterThan(-1)
    const seg = player.slice(at, at + 3000)
    expect(seg).toContain('autoPlayPending = false')
    // 条件化：判据必须带 userPausedAt，否则内核换源 pause 也会清掉欠账
    expect(seg).toMatch(/if \(userPausedAt[^\n]*\) autoPlayPending = false/)
  })

  it('同地址切集（多集共用一份清单/文件）也会重新起播', () => {
    expect(player).toContain('watch(\n  () => props.currentIndex,')
    // 判据：新集地址与当前 src 相同才补这一下（不同地址由 watch(src) 负责）
    expect(player).toContain('next.url !== props.src')
    expect(player).toContain('setupSource(props.src)')
  })
})

describe('弹幕面板诊断行：来源 + 抓取参数', () => {
  it('后端把本次抓取参数编码后放进 X-Danmaku-Params，并允许跨源读取', () => {
    expect(host).toContain('X-Danmaku-Params')
    expect(host).toContain('private static String urlEnc(String s)')
    // 前端是跨源请求（dev/PC 走 :9979），不在 Expose 列表里读不到
    const exposeCount = host.split('X-Danmaku-Params').length - 1
    expect(exposeCount).toBeGreaterThanOrEqual(3)
  })

  it('前端解码该头并在弹幕面板展示', () => {
    expect(player).toContain("res.headers.get('X-Danmaku-Params')")
    expect(player).toContain('function decodeDmParams(')
    expect(player).toContain('const dmDiag = ref')
    // 面板里要真的渲染出来，不能只存不用
    expect(player).toContain('v-if="dmDiag"')
    expect(player).toContain('{{ dmDiag }}')
    // 换集会清掉，避免把上一集的片名留在面板上
    expect(player).toContain("dmDiag.value = ''")
  })
})
