import { beforeEach, describe, expect, it, vi } from 'vitest'
import {
  __resetTraceForTest,
  activeTrace,
  addSpan,
  beginTrace,
  currentTraceId,
  endTrace,
  hash8,
  hostOf,
  listTraces,
  noteHttp,
  pathClass,
  recentFails,
  sessionState,
  setTraceSink,
  summarizeTrace,
} from '@/trace'

describe('链路核心（trace）', () => {
  beforeEach(() => {
    __resetTraceForTest()
    setTraceSink(() => {})
  })

  it('开链路后 currentTraceId 非空，结束后清空', () => {
    const id = beginTrace('play', 'play', { site: 'AppDrama2', ep: '3' })
    expect(id).toMatch(/^[0-9a-f]{8,32}$/)
    expect(currentTraceId()).toBe(id)
    endTrace(true)
    expect(currentTraceId()).toBe('')
    expect(listTraces()).toHaveLength(1)
  })

  it('span 记录耗时与失败码，摘要能指出断在哪一段', () => {
    beginTrace('play', 'play', { site: 'S', ep: '1' })
    addSpan('play.resolve', true, 120, undefined, { site: 'S' })
    addSpan('stream.frag', false, 0, 'fragLoadError', { status: 403 })
    const t = activeTrace()!
    endTrace(false, 'PLAY_FAIL')
    const text = summarizeTrace(t)
    expect(text).toContain('stream.frag')
    expect(text).toContain('fragLoadError')
    expect(t.spans).toHaveLength(2)
    expect(t.spans[1].meta?.status).toBe(403)
  })

  it('失败链路必定上报、成功链路按采样（这里只验证失败必报）', () => {
    const sink = vi.fn()
    setTraceSink(sink)
    beginTrace('play', 'play')
    addSpan('player.error', false, 0, 'PLAYER_TIMEOUT')
    endTrace(false, 'PLAY_TIMEOUT')
    expect(sink).toHaveBeenCalledTimes(1)
    expect(sink.mock.calls[0][0].traceId).toBeTruthy()
  })

  it('meta 白名单：完整 URL / 未知字段不会进链路', () => {
    beginTrace('play', 'play')
    addSpan('poster.fetch', true, 10, undefined, {
      host: 'cdn.example.com',
      url: 'https://cdn.example.com/a.m3u8?token=secret',
      weird: 'should-drop',
    } as any)
    const span = activeTrace()!.spans[0]
    expect(span.meta?.host).toBe('cdn.example.com')
    expect(span.meta?.url).toBeUndefined()
    expect(span.meta?.weird).toBeUndefined()
  })

  it('span 上限 64：满了先挤掉最老的成功段，失败段保留', () => {
    beginTrace('play', 'play')
    for (let i = 0; i < 70; i++) addSpan('http', true, 1)
    addSpan('player.error', false, 0, 'BOOM')
    const spans = activeTrace()!.spans
    expect(spans.length).toBeLessThanOrEqual(64)
    expect(spans.some((s) => s.code === 'BOOM')).toBe(true)
  })

  it('没有活动链路时 noteHttp 不记任何东西（健康检查不能打满环）', () => {
    noteHttp('GET', '/api/health', 200, 3)
    expect(listTraces()).toHaveLength(0)
  })

  it('本地环保留 50 条且优先挤成功', () => {
    for (let i = 0; i < 55; i++) {
      beginTrace('play', 'play')
      endTrace(i !== 0) // 第 0 条失败
    }
    const all = listTraces(50)
    expect(all.length).toBeLessThanOrEqual(50)
    expect(all.some((t) => !t.ok)).toBe(true)
  })

  it('会话记忆记录动作与最近失败', () => {
    beginTrace('play', 'play')
    addSpan('play.resolve', false, 0, 'PLAY_FAIL')
    endTrace(false, 'PLAY_FAIL')
    const s = sessionState()
    expect(s.sessionId).toMatch(/[0-9a-z]{6,24}/)
    expect(s.lastFails[0]?.traceId).toBeTruthy()
    expect(s.lastFails[0]?.topStage).toBe('play.resolve')
    expect(recentFails(1)).toHaveLength(1)
  })

  it('pathClass 把分片/图片归成可聚合的形状（不含 query 值）', () => {
    expect(pathClass('/api/proxy/stream?url=https%3A%2F%2Fx%2Fa.m3u8')).toBe(
      '/api/proxy/stream',
    )
    expect(pathClass('/api/proxy/image?url=abc')).toBe('/api/poster')
    expect(pathClass('/api/AppDrama2/play')).toBe('/api/*/play')
  })

  it('hostOf 只返回 host，不泄露 path/query；hash8 稳定且不反向', () => {
    expect(hostOf('https://cdn.example.com/a/b.m3u8?token=1')).toBe('cdn.example.com')
    expect(hostOf('not a url')).toBe('')
    const h = hash8('庆余年 第一季')
    expect(h).toMatch(/^[0-9a-f]{8}$/)
    expect(hash8('庆余年 第一季')).toBe(h)
    expect(hash8('庆余年 第二季')).not.toBe(h)
  })
})
