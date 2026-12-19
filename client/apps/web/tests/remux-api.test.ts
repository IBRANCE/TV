import { afterEach, describe, expect, it, vi } from 'vitest'
import { remuxStatus, startRemux } from '../src/api/remux'

function mockFetch(responses: Array<{ ok?: boolean; status?: number; json: unknown }>) {
  const fn = vi.fn(async () => {
    const r = responses.shift() || { ok: true, json: {} }
    return {
      ok: r.ok !== false,
      status: r.status ?? 200,
      json: async () => r.json,
    }
  })
  vi.stubGlobal('fetch', fn)
  return fn
}

describe('可拖动版 API', () => {
  afterEach(() => vi.unstubAllGlobals())

  it('发起转封装：URL 与请求头都带给后端，尾斜杠不重复', async () => {
    const f = mockFetch([{ json: { state: 'running', id: 'abc123', url: '/api/remux/abc123/full.mp4', bytes: 0 } }])
    const r = await startRemux('http://127.0.0.1:9979/', 'https://cdn/a.m3u8', { Referer: 'https://x/' })
    expect(r.state).toBe('running')
    expect(r.url).toBe('/api/remux/abc123/full.mp4')
    const [url, init] = f.mock.calls[0] as unknown as [string, RequestInit]
    expect(url).toBe('http://127.0.0.1:9979/api/remux')
    expect(init.method).toBe('POST')
    expect(JSON.parse(String(init.body))).toEqual({
      url: 'https://cdn/a.m3u8',
      header: { Referer: 'https://x/' },
    })
  })

  it('轮询进度：ready / failed 都能读出来', async () => {
    mockFetch([
      { json: { state: 'running', bytes: 123 } },
      { json: { state: 'ready', id: 'abc123', url: '/api/remux/abc123/full.mp4', bytes: 999 } },
      { json: { state: 'failed', id: 'abc123', error: 'ffmpeg 退出码 1' } },
    ])
    const a = await remuxStatus('http://127.0.0.1:9979', 'abc123')
    expect(a.state).toBe('running')
    expect(a.bytes).toBe(123)
    const b = await remuxStatus('http://127.0.0.1:9979', 'abc123')
    expect(b.state).toBe('ready')
    const c = await remuxStatus('http://127.0.0.1:9979', 'abc123')
    expect(c.state).toBe('failed')
    expect(c.error).toContain('ffmpeg')
  })

  it('后端非 2xx 要明确报错，别当作成功', async () => {
    mockFetch([{ ok: false, status: 400, json: { code: -1, msg: 'bad url' } }])
    await expect(startRemux('', 'ftp://x')).rejects.toThrow(/400/)
  })
})
