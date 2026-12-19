import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * seek 后解码失败：必须「先整条重建一次，仍失败立刻报错」（2026-12-18 实机两轮定位）。
 *
 * 现象：点「跳到指定时间」/ 拖进度条到某个位置后播放器归零（readyState=0 /
 * currentTime=0），界面不报错，8–24 秒后靠超时或 fatal 才落错误页。
 *
 * 现场：WebKitGTK 解不出这一片，<video> 报 MediaError 3「Failed to send data
 * for decoding」并关掉 MediaSource，hls.js 转成 `mediaSourceRequiresReset`。
 * hls 自己重置一次要 ~7 秒，两轮预算 = 15 秒黑屏 0:00。
 *
 * 判据（缺一条就退回长时间静默或无限重建）：
 *   1. 内核关 MSE 的第一时间（非致命事件）就整条重建一次；
 *   2. 重建预算按条源算，只做 1 次，且不会被 setupSource 顺手清零；
 *   3. 重建后仍失败 → 立刻 failPlay(kind='media')，不再花两轮 7 秒；
 *   4. 没有可回跳的位置（起播第一帧就坏）才走原来的有界 MSE 重置；
 *   5. 重建有 6 秒兜底，没画面就报错，不等 20 秒起播看门狗。
 */
const REPO = join(__dirname, '..', '..', '..', '..')
const V = readFileSync(
  join(REPO, 'client', 'apps', 'web', 'src', 'components', 'player', 'VideoPlayer.vue'),
  'utf8',
)

/** 取两个锚点之间的源码窗口（注释里也会出现同样的词，按代码锚点切） */
function slice(from: string, to: string): string {
  const a = V.indexOf(from)
  expect(a).toBeGreaterThan(-1)
  const b = V.indexOf(to, a + from.length)
  expect(b).toBeGreaterThan(a)
  return V.slice(a, b)
}

describe('seek 后解码失败：重建一次，仍失败立刻报错', () => {
  it('内核关 MSE 的非致命事件就触发整条重建（不等 fatal 的那 7 秒）', () => {
    const nonFatal = slice('if (!data.fatal) {', "if (data.details === 'bufferStalledError')")
    expect(nonFatal).toContain("data.details === 'mediaSourceRequiresReset'")
    expect(nonFatal).toContain('rebuildHlsPipeline(')
    // 必须真的接管（return），否则下面还会被 hls 自己的重置流程拖走
    expect(nonFatal).toContain('return')
  })

  it('致命媒体错误先重建，重建过就直接判死（不再走两轮 MSE 重置）', () => {
    const media = slice('if (data.type === Hls.ErrorTypes.MEDIA_ERROR) {', 'const pr = parseHlsError(data)')
    const rebuildAt = media.indexOf('rebuildHlsPipeline(at)')
    const resetAt = media.indexOf('++mediaResetAttempts > MAX_MEDIA_RESET_ATTEMPTS')
    expect(rebuildAt).toBeGreaterThan(-1)
    // 重建必须排在重置之前：先试能真恢复的动作
    expect(rebuildAt).toBeLessThan(resetAt)
    // 重建过（pipelineRebuilds > 0）就立刻 failPlay('media')
    expect(media).toContain('pipelineRebuilds > 0')
    expect(media).toContain('failPlay(')
    expect(media).toContain("'media'")
    // 旧写法（共享 recoverAttempts）不能再出现：它会被 FRAG_LOADED 清零
    expect(media).not.toContain('++recoverAttempts <= MAX_RECOVER_ATTEMPTS')
  })

  it('原生解码错误（MediaError 3）同样先重建，且重建在途时不抢先落错误页', () => {
    const native = slice('// MediaError: 1 abort / 2 network / 3 decode / 4 src-not-supported', "failPlay(map[code ?? 0]")
    expect(native).toContain("kind === 'media' && code === 3")
    expect(native).toContain('rebuildHlsPipeline(')
    expect(native).toContain('rebuildInFlight()')
  })

  it('重建函数：一次上限 + 定位回目标位置 + 6 秒兜底', () => {
    const fn = slice('function rebuildHlsPipeline(at: number): boolean {', 'function failPlay(')
    expect(fn).toContain('MAX_PIPELINE_REBUILDS')
    expect(fn).toContain('pipelineRebuilds++')
    expect(fn).toContain('resumeAfterReload = pos')
    expect(fn).toContain('setupSource(props.src)')
    expect(fn).toContain('REBUILD_FAIL_MS')
    // 起播第一帧就解不出来（没有可回跳位置）不该重建，直接换线更快
    expect(fn).toContain('if (!(pos > 1)) return false')
    // 兜底到点必须自己判死，不能只挂着定时器
    const timeout = slice('function onRebuildTimeout() {', 'function rebuildHlsPipeline(')
    expect(timeout).toContain('failPlay(')
    expect(timeout).toContain("'media'")
  })

  it('FRAG_LOADED 只清网络故障计数，不清媒体重置/重建计数', () => {
    const frag = slice('h.on(Hls.Events.FRAG_LOADED', 'h.on(Hls.Events.FRAG_LOADING')
    expect(frag).toContain('recoverAttempts = 0')
    expect(frag).not.toContain('mediaResetAttempts')
    expect(frag).not.toContain('pipelineRebuilds')
  })

  it('换源清零媒体预算，但管线重建本身不清（否则无限重建）', () => {
    const setup = slice('function setupSource(url: string) {', '// 每次换源都允许')
    expect(setup).toContain('if (keepRebuildBudget) keepRebuildBudget = false')
    expect(setup).toContain('else pipelineRebuilds = 0')
    const reset = slice('// 每次换源/重试都从零开始计次', 'fragLoadedCount = 0')
    expect(reset).toContain('mediaResetAttempts = 0')
    expect(reset).toContain('mediaResetFrom = 0')
  })

  it('判"救回来了"只认播放位置真的往前走了', () => {
    const wd = slice('function armProgressWatchdog() {', 'const ahead = bufferedAheadSec(v)')
    expect(wd).toContain('mediaResetAttempts > 0 && v.currentTime > mediaResetFrom + 5')
    expect(wd).toContain('mediaResetAttempts = 0')
    // 重建的兜底定时器也在这里撤：位置前进 = 重建成功
    expect(wd).toContain('clearRebuildTimer()')
  })
})

describe('重建失败后必须有人报错（不能静默 0:00）', () => {
  it('非致命 mediaSourceRequiresReset 在重建预算用尽后仍有 4 秒兜底', () => {
    const nonFatal = slice('if (!data.fatal) {', "if (data.details === 'bufferStalledError')")
    expect(nonFatal).toContain('armMediaFailGuard(4_000)')
    expect(nonFatal).toContain('rebuildHlsPipeline(')
  })

  it('只有「真的在播（rs>=3 且未暂停）」才撤兜底定时器', () => {
    // seek 落地那一下 currentTime 会从 0 跳到目标值，看起来像「进度前进了」，
    // 旧写法直接 clearRebuildTimer() → 兜底被撤 → 内核再关 MSE 就没人报错了（实测静默 20s）
    const prog = slice('const now = performance.now()', 'if (!lastProgressAt)')
    expect(prog).toContain('if (!v.paused && v.readyState >= 3) clearRebuildTimer()')
    const playing = slice("v?.addEventListener('playing', () => {", 'T3（2026-12-05）')
    expect(playing).toContain('if (v.readyState >= 3) clearRebuildTimer()')
  })

  it('armMediaFailGuard 会撤旧定时器再挂新的（不能两条同时活）', () => {
    const fn = slice('function armMediaFailGuard(ms: number) {', 'function onRebuildTimeout()')
    expect(fn).toContain('window.clearTimeout(rebuildTimer)')
    expect(fn).toContain('window.setTimeout(onRebuildTimeout, ms)')
  })
})

describe('重建后同一段仍坏：立刻判死（不再给 hls 那轮 ~7s 重置）', () => {
  it('预算用尽 + 重建未被验证 → 直接 failPlay，不留观察窗口', () => {
    const nonFatal = slice('if (!data.fatal) {', "if (data.details === 'bufferStalledError')")
    const failAt = nonFatal.indexOf("failPlay('这条线路这一段解不出来（内核解码失败），换一条线路试试', 'media')")
    expect(failAt).toBeGreaterThan(-1)
    // 判据必须是「兜底定时器还活着」= 重建还没被验证过
    expect(nonFatal).toContain('if (rebuildTimer !== null || rebuildScheduled) {')
    // 有观察窗口那条（重建已救回来过）要排在后面
    expect(nonFatal.indexOf('armMediaFailGuard(4_000)')).toBeGreaterThan(failAt)
  })
})
