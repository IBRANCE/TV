import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 两台设备抢 4K（2026-11-23 用户点单）：
 * 后端已经只放行一路并回 hw_busy；前端不能直接丢错误页，
 * 要给「排队重试」和「换 1080p 线路」两个选择。
 */
const REPO = join(__dirname, '..', '..', '..', '..')
const P = readFileSync(
  join(REPO, 'client', 'apps', 'web', 'src', 'views', 'PlayView.vue'),
  'utf8',
)
// 2026-12-17：busy 队列（排队/降 1080p）搬到 composables/play/transcode.ts
const TC = readFileSync(
  join(REPO, 'client', 'apps', 'web', 'src', 'composables', 'play', 'transcode.ts'),
  'utf8',
)

describe('hw_busy 选择浮层', () => {
  it('hw_busy 不落错误页，而是弹出选择条', () => {
    expect(TC).toContain("if (r.code === 'hw_busy')")
    expect(TC).toContain('busyHint.value = true')
    // 分支里必须先把 error/hopError 清掉再 return
    const i = TC.indexOf("if (r.code === 'hw_busy')")
    const body = TC.slice(i, i + 900)
    expect(body).toContain("error.value = ''")
    expect(body).toContain('return')
  })

  it('排队：每 15s 重试、最多 5 分钟，成功后清状态', () => {
    expect(TC).toContain('BUSY_RETRY_MS = 15_000')
    expect(TC).toContain('BUSY_MAX_RETRIES = 20')
    expect(TC).toContain('function scheduleBusyRetry')
    expect(TC).toContain('function startBusyQueue')
    expect(TC).toContain('busyRetrying.value = false')
    // 排队中必须在浮层里可见，并给取消入口
    expect(P).toContain('排队中：另一台设备正在转 4K')
    expect(P).toContain('取消排队')
    // VOD 与片库两条转码路径都要接
    expect(TC).toContain("tx.busyKind = 'lib'")
  })

  it('降线路：只挑非 4K 线路，并保留当前集（走 switchLine）', () => {
    expect(TC).toContain('function lowerLineName')
    expect(TC).toMatch(/4k\|2160\|uhd\|原盘/)
    expect(TC).toContain('switchLine(n)')
    expect(P).toContain('v-if="lowerLine"')
  })
})
