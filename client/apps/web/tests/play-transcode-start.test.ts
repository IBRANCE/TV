import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { failureStartAt } from '../src/utils/playError'

/**
 * 媒体类失败回退转码必须带失败位置（2026-12-18 定因）。
 *
 * 后端 `Transcode.java` 的规则是 `startSec > 1 → copyVideo=false`（强制重编码）。
 * 只传 src 时 start=0 → copyVideo=true → 后端把**同一段原码流**搬回来，播放器在
 * 同一位置照样解不出来，用户还得从头等一遍。修法：播放器的错误 payload 带上
 * `pos`（含 seek 目标），播放页把它当 startAt 传给转码。
 *
 * 三条判据：
 *   1. `failureStartAt` 取 pos / lastTickPos 的较大值，>1 才生效（≤1 = 起播就坏，从 0 转）；
 *   2. 在线转码与片库转码两个调用点都要透传 startAt（对应 copy=false, repair=false）；
 *   3. 播放器的 `emit('error')` 必须带 pos，且 pos 取 currentTime / 媒体重置前位置 / seek 目标的最大值。
 */
const SRC = join(__dirname, '..', 'src')
const EVENTS = readFileSync(join(SRC, 'composables', 'play', 'playerEvents.ts'), 'utf8')
const PLAYER = readFileSync(join(SRC, 'components', 'player', 'VideoPlayer.vue'), 'utf8')

describe('failureStartAt：失败位置 → 转码起点', () => {
  it('普通位置原样取整（秒）', () => {
    expect(failureStartAt(42.7)).toBe(42)
    expect(failureStartAt(1200)).toBe(1200)
  })

  it('currentTime 被打回 0 时用进度回调兜底', () => {
    // 内核关掉 MediaSource 后 currentTime=0，进度回调 lastTickPos 还停在上次的位置
    expect(failureStartAt(0, 19.6)).toBe(19)
    expect(failureStartAt(undefined, 19.6)).toBe(19)
    // 两个信号取较大值：seek 目标比进度回调新
    expect(failureStartAt(24.6, 19.6)).toBe(24)
  })

  it('≤1 秒从 0 起转（起播就坏，整条流都坏，copy 也无害）', () => {
    expect(failureStartAt(0)).toBe(0)
    expect(failureStartAt(1, 1)).toBe(0)
    expect(failureStartAt(0.9, 0.4)).toBe(0)
    expect(failureStartAt()).toBe(0)
  })

  it('脏数据不炸（NaN / 负数）', () => {
    expect(failureStartAt(Number.NaN, 30)).toBe(30)
    expect(failureStartAt(-5, 0)).toBe(0)
    expect(failureStartAt(Number.POSITIVE_INFINITY)).toBe(0)
  })
})

describe('播放页把 startAt 透传给转码（两个调用点）', () => {
  it('在线源：tryTranscode(u, false, false, startAt)', () => {
    expect(EVENTS).toContain('void tryTranscode(u, false, false, startAt)')
  })

  it('片库/strm：tryTranscode 与 tryLibraryTranscode 同样带 startAt', () => {
    expect(EVENTS).toContain('void tryTranscode(libraryStrmUrl.value, false, false, startAt)')
    expect(EVENTS).toContain(
      'void tryLibraryTranscode(libraryLib.value, libraryFile.value, false, false, startAt)',
    )
  })

  it('startAt 由 failureStartAt(payload.pos, tx.lastTickPos) 算，不是写死 0', () => {
    const at = EVENTS.indexOf('const startAt = failureStartAt(')
    expect(at).toBeGreaterThan(-1)
    const block = EVENTS.slice(at, at + 180)
    expect(block).toContain('payload.pos')
    expect(block).toContain('tx.lastTickPos')
  })
})

describe('播放器上报失败位置', () => {
  it("emit('error') 带 pos，取 currentTime / mediaResetFrom / lastSeekAt 的最大值", () => {
    const at = PLAYER.indexOf('const failPos = Math.max(')
    expect(at, '缺少 failPos').toBeGreaterThan(-1)
    const line = PLAYER.slice(at, PLAYER.indexOf('\n', at))
    expect(line).toContain('mediaResetFrom')
    expect(line).toContain('lastSeekAt')
    // payload 必须带 pos，否则父组件只能拿到 0（内核重置后 currentTime 就是 0）
    expect(PLAYER).toContain('emit(\'error\', { kind, msg: errorMsg.value, pos: failPos > 1 ? failPos : undefined })')
  })
})
