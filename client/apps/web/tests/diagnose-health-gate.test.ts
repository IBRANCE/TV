import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { diagnose, type DiagSources } from '../src/ai/diagnose'

/**
 * 诊断卡不许在「后端明明活着」时报「后端不可达」（2026-12-18 实机）。
 *
 * 现场：错误页（内核解码失败）的建议卡写着「后端不可达 | 置信度 low」，
 * 而同一时刻 `/api/health` ok=true、同一页的 `/api/line/probe` 还是 200。
 * 旧判据只看「最近 60 秒 ≥5 条 /api 网络失败」，而：
 *   · hls.js 每次 seek / 换档 / 重建管线都会 abort 一批在途分片请求，
 *     这些请求的 URL 带 `/api/proxy/`、status=0 —— 一次失败页就凑够 5 条；
 *   · 老版本持久化的 netFail 记录没有 `at`，被当成「永远新鲜」。
 *
 * 三条判据：
 *   1. `backendHealthy === true`（现探 /api/health 成功）→ 一票否决不可达；
 *   2. 只统计**控制面** /api 请求，媒体流路径与 aborted 一律不算；
 *   3. 网络证据必须有时间戳（否则旧会话的记录永远新鲜）。
 */
function s(patch: Partial<DiagSources>): DiagSources {
  return { netFail: [], errors: [], backendLogs: [], ...patch }
}

const now = Date.now()

function fails(
  url: string,
  n = 6,
  patch: Partial<{ status: number | null; error: string | null; at: number; aborted: boolean }> = {},
) {
  return Array.from({ length: n }, (_, i) => ({
    method: 'GET',
    url,
    status: patch.status === undefined ? null : patch.status,
    ok: false,
    ms: 4,
    error: patch.error === undefined ? 'Failed to fetch' : patch.error,
    at: patch.at === undefined ? now - i * 500 : patch.at,
    ...(patch.aborted ? { aborted: true } : {}),
  }))
}

describe('诊断：后端不可达的证据校验', () => {
  it('seek 时被 abort 的分片请求不算后端网络失败（/api/proxy/stream）', () => {
    const d = diagnose(
      s({
        route: '#/play/demo?vod=1',
        netFail: fails('http://127.0.0.1:9979/api/proxy/stream?url=https%3A%2F%2Fcdn%2Fa.ts', 8, {
          error: 'aborted',
        }),
      }),
    )
    expect(d.cause?.code).not.toBe('BACKEND_UNREACHABLE')
    // aborted 的请求也不该出现在网络证据里（列出来只会误导排障）
    expect(d.evidence.some((e) => e.kind === 'network')).toBe(false)
  })

  it('健康探针成功 → 即使控制面有 6 条网络失败也不报不可达', () => {
    const d = diagnose(
      s({
        netFail: fails('http://127.0.0.1:9979/api/demo/play'),
        backendHealthy: true,
        healthAt: now,
      }),
    )
    expect(d.cause).toBeNull()
    // 探针结论要进证据，用户才知道「后端可达」这个判断的依据
    expect(d.evidence.some((e) => e.detail.includes('健康探针'))).toBe(true)
  })

  it('探针失败 + 控制面成批网络失败 → 仍然报 BACKEND_UNREACHABLE', () => {
    const d = diagnose(
      s({
        netFail: fails('http://127.0.0.1:9979/api/demo/play'),
        backendHealthy: false,
        healthAt: now,
      }),
    )
    expect(d.cause?.code).toBe('BACKEND_UNREACHABLE')
    expect(d.evidence.some((e) => e.detail.includes('健康探针'))).toBe(true)
  })

  it('没有时间戳的旧记录不再当「当前现场」（老版本持久化数据）', () => {
    const old = fails('http://127.0.0.1:9979/api/demo/play', 6, { at: 0 })
    const d = diagnose(s({ netFail: old }))
    expect(d.cause?.code).not.toBe('BACKEND_UNREACHABLE')
  })

  it('媒体流路径（缓存/转码/片库/直播）的失败不算后端不可达', () => {
    for (const url of [
      'http://127.0.0.1:9979/api/cache?id=x',
      'http://127.0.0.1:9979/api/transcode/start?src=y',
      'http://127.0.0.1:9979/api/library/stream?lib=1&path=a.mkv',
      'http://127.0.0.1:9979/api/live.flv?url=z',
    ]) {
      const d = diagnose(s({ netFail: fails(url) }))
      expect(d.cause?.code, url).not.toBe('BACKEND_UNREACHABLE')
    }
  })
})

describe('meowDiagnose：诊断前先探后端', () => {
  const TOOLS = readFileSync(join(__dirname, '..', 'src', 'ai', 'tools.ts'), 'utf8')

  it('meow_diagnose 会现探 /api/health 并写进证据（不是只看历史失败）', () => {
    expect(TOOLS).toContain('async function probeBackendHealth()')
    expect(TOOLS).toContain('src.backendHealthy = (await healthP).ok')
    // 探针必须自带超时：后端卡住时诊断不能一起挂住
    expect(TOOLS).toContain('2_500')
    expect(TOOLS).toContain('AbortController')
  })
})
