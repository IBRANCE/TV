import { describe, it, expect, vi } from 'vitest'
import { probeLine } from '../src/api'

/**
 * 115 原画直链按账号限并发：实测并发第 2 个请求就 403 `pmt user 2-1`。
 * 预检会挤掉真正的播放请求，所以这类地址必须直接放行（unknown）。
 */
describe('起播前预检：115 原画直链', () => {
  it('不发预检请求，直接交给播放器', async () => {
    const f = vi.fn()
    vi.stubGlobal('fetch', f)
    expect(await probeLine('https://cdnfhnfile.115cdn.net/a/风生水起.mp4?t=1&k=2')).toBe('unknown')
    expect(f).not.toHaveBeenCalled()
    vi.unstubAllGlobals()
  })

  it('普通 CDN 仍然预检', async () => {
    const f = vi.fn(async () => new Response(JSON.stringify({ state: 'ok' }), { status: 200 }))
    vi.stubGlobal('fetch', f)
    expect(await probeLine('https://cdn.example.com/a.mp4')).toBe('ok')
    expect(f).toHaveBeenCalledTimes(1)
    vi.unstubAllGlobals()
  })
})
