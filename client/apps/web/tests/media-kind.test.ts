import { describe, expect, it } from 'vitest'
import { vi } from 'vitest'
import { hasNativeHls, looksLikeDirectMedia, looksLikeHls } from '../src/components/player/mediaKind'

/**
 * 2026-11-04 真机实测：源站给的 `wmm.php?...` 内容是清单但没有 `.m3u8`。
 * TV 有原生嗅探能播，PC 没有原生 HLS → 直接 src not supported。
 */
describe('播放引擎选择', () => {
  it('写明 .m3u8 的一律走 hls.js（两端一致）', () => {
    expect(looksLikeHls('https://cdn.example/a/index.m3u8', false)).toBe(true)
    expect(looksLikeHls('https://cdn.example/a/index.m3u8', true)).toBe(true)
    expect(looksLikeHls('https://cdn.example/a/index.m3u8?token=1', false)).toBe(true)
  })

  it('代理地址里编码的 .m3u8 也认得', () => {
    const u = 'http://127.0.0.1:9979/api/proxy/stream?url=https%3A%2F%2Fcdn%2Fa.m3u8'
    expect(looksLikeHls(u, false)).toBe(true)
  })

  it('没有扩展名的 .php 地址：PC 当清单试，Android 交回原生', () => {
    const u = 'http://103.236.72.182:2666/wmm.php?key=1&url=https://v.qq.com/x.html'
    expect(looksLikeHls(u, false), 'PC 无原生 HLS，要试 hls.js').toBe(true)
    expect(looksLikeHls(u, true), 'Android 有原生嗅探，保持旧行为').toBe(false)
  })

  it('明确的单文件扩展名不会被当清单', () => {
    for (const u of [
      'https://cdn.example/v/a.mp4',
      'https://cdn.example/v/a.mkv?token=2',
      'https://cdn.example/v/a.flv',
      'http://127.0.0.1:9979/api/proxy/stream?url=https%3A%2F%2Fcdn%2Fa.mp4',
    ]) {
      expect(looksLikeHls(u, false), u).toBe(false)
    }
  })

  it('代理里的直链带签名参数（115 的 .mp4%3F...）仍按单文件处理', () => {
    // 115 原画返回的是带 t/u/k 参数的 CDN 直链；proxyStream 编码后变成
    // `...mp4%3Ft=...`，外层直接匹配扩展名会漏，误交给 hls.js 后起播超时。
    const inner = 'https://cdnfhnfile.115cdn.net/a/风生水起.mp4?t=1&u=2&k=3'
    const wrapped = `http://127.0.0.1:9979/api/proxy/stream?${new URLSearchParams({ url: inner })}`
    expect(looksLikeHls(wrapped, false)).toBe(false)
    expect(looksLikeDirectMedia(wrapped)).toBe(true)
  })

  it('代理里的 HLS 清单带参数仍走 hls.js', () => {
    const inner = 'https://cdn.example/a/index.m3u8?token=1'
    const wrapped = `http://127.0.0.1:9979/api/proxy/stream?${new URLSearchParams({ url: inner })}`
    expect(looksLikeHls(wrapped, false)).toBe(true)
  })

  it('空地址不猜', () => {
    expect(looksLikeHls('', false)).toBe(false)
  })

  it('looksLikeDirectMedia 只认单文件', () => {
    expect(looksLikeDirectMedia('https://x/a.mp4')).toBe(true)
    expect(looksLikeDirectMedia('https://x/a.m3u8')).toBe(false)
  })
})

describe('原生 HLS 判据只认 Android', () => {
  const fake = { canPlayType: () => 'maybe' }

  it('Android WebView 回 maybe → 可信', () => {
    vi.stubGlobal('navigator', { userAgent: 'Mozilla/5.0 (Linux; Android 15; SM-S9110) wv' })
    expect(hasNativeHls(fake)).toBe(true)
    vi.unstubAllGlobals()
  })

  it('Windows Edge 也回 maybe，但不可信（实测播不了）', () => {
    vi.stubGlobal('navigator', { userAgent: 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) Edg/140' })
    expect(hasNativeHls(fake)).toBe(false)
    vi.unstubAllGlobals()
  })
})

describe('looksLikeHls：网盘分片代理不算清单', () => {
  it('壳的 chunk 地址（无扩展名）走原生直连，不走 hls.js', () => {
    expect(looksLikeHls('http://127.0.0.1:19979/chunk?id=abc&thread=32&chunk=64', false)).toBe(false)
  })

  it('被 /api/proxy/stream 包过一层也认得出', () => {
    const wrapped =
      'http://127.0.0.1:9979/api/proxy/stream?url=http%3A%2F%2F127.0.0.1%3A19979%2Fchunk%3Fid%3Dabc%26thread%3D32'
    expect(looksLikeHls(wrapped, false)).toBe(false)
  })

  it('真正的无扩展名清单仍然按清单处理（别把老 bug 改回来）', () => {
    expect(looksLikeHls('https://a.example/wmm.php?url=x', false)).toBe(true)
  })
})
