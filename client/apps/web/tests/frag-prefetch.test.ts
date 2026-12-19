import { describe, expect, it } from 'vitest'
import { fragPrefetchQuery, fragPrefetchTarget } from '../src/components/player/fragPrefetch'

/**
 * 分片预取的 URL 归一（2026-12-18 实机：`/api/proxy/prefetch` 恒 403）。
 *
 * hls.js 手里的分片地址就是我们自己的 `/api/proxy/stream?url=<源站>`，
 * 直接递预取端点会被后端 SSRF 防线判成回环地址回 403 `url not allowed`。
 * 这几条断言锁住"先剥代理、剥完仍本机就放弃"的语义。
 */

const BASE = 'http://127.0.0.1:9979/api/proxy/stream?url=https%3A%2F%2Fcdn.example%2Fv%2Findex.m3u8'

describe('分片预取 URL 归一', () => {
  it('把自家代理地址剥回源站地址，并带出注入过的头', () => {
    const raw =
      'http://127.0.0.1:9979/api/proxy/stream?url=' +
      encodeURIComponent('https://cdn.example/v/frag12.ts') +
      '&referer=' +
      encodeURIComponent('https://site.example/play') +
      '&ua=' +
      encodeURIComponent('Mozilla/5.0 X') +
      '&headers=' +
      encodeURIComponent('{"Cookie":"a=b"}')
    const t = fragPrefetchTarget(raw, BASE)
    expect(t).not.toBeNull()
    expect(t!.url).toBe('https://cdn.example/v/frag12.ts')
    expect(t!.referer).toBe('https://site.example/play')
    expect(t!.ua).toBe('Mozilla/5.0 X')
    expect(t!.headers).toBe('{"Cookie":"a=b"}')
  })

  it('相对分片按清单地址解析后再剥', () => {
    const t = fragPrefetchTarget('/api/proxy/stream?url=' + encodeURIComponent('https://cdn.example/v/f7.ts'), BASE)
    expect(t!.url).toBe('https://cdn.example/v/f7.ts')
  })

  it('套了两层代理也能剥到底', () => {
    const inner = 'http://127.0.0.1:9979/api/proxy/stream?url=' + encodeURIComponent('https://cdn.example/v/f8.ts')
    const outer = 'http://127.0.0.1:9979/api/proxy/stream?url=' + encodeURIComponent(inner) + '&ua=UA1'
    const t = fragPrefetchTarget(outer, BASE)
    expect(t!.url).toBe('https://cdn.example/v/f8.ts')
    // 外层没给的参数由内层补，外层有就用外层的
    expect(t!.ua).toBe('UA1')
  })

  it('剥完仍是本机（pyrt / 网盘本地代理）返回 null，不白发一次 403', () => {
    const raw =
      'http://127.0.0.1:9979/api/proxy/stream?url=' +
      encodeURIComponent('http://127.0.0.1:19331/proxy?do=py&url=https%3A%2F%2Fcdn.example%2Fa.ts')
    expect(fragPrefetchTarget(raw, BASE)).toBeNull()
    expect(fragPrefetchTarget('http://localhost:19331/x.ts', BASE)).toBeNull()
  })

  it('非 http(s) 与解析不了的地址返回 null', () => {
    expect(fragPrefetchTarget('rtmp://cdn.example/live', BASE)).toBeNull()
    expect(fragPrefetchTarget('', BASE)).toBeNull()
  })

  it('查询串把 url/url2…url6 与头都编码进去', () => {
    const mk = (url: string) => ({ url, referer: '', ua: '', headers: '', ct: '' })
    const q = fragPrefetchQuery(
      { url: 'https://cdn.example/a.ts?x=1', referer: 'https://s.example/', ua: 'UA', headers: '', ct: '' },
      [
        mk('https://cdn.example/b.ts'),
        mk('https://cdn.example/c.ts'),
        mk('https://cdn.example/d.ts'),
        mk('https://cdn.example/e.ts'),
        mk('https://cdn.example/f.ts'),
      ],
    )
    expect(q).toBe(
      'url=' + encodeURIComponent('https://cdn.example/a.ts?x=1') +
        '&url2=' + encodeURIComponent('https://cdn.example/b.ts') +
        '&url3=' + encodeURIComponent('https://cdn.example/c.ts') +
        '&url4=' + encodeURIComponent('https://cdn.example/d.ts') +
        '&url5=' + encodeURIComponent('https://cdn.example/e.ts') +
        '&url6=' + encodeURIComponent('https://cdn.example/f.ts') +
        '&referer=' + encodeURIComponent('https://s.example/') +
        '&ua=UA',
    )
  })

  it('末尾不足 6 片时只拼实际有的那几条', () => {
    const q = fragPrefetchQuery(
      { url: 'https://cdn.example/a.ts', referer: '', ua: '', headers: '', ct: '' },
      [{ url: 'https://cdn.example/b.ts', referer: '', ua: '', headers: '', ct: '' }],
    )
    expect(q).toBe(
      'url=' + encodeURIComponent('https://cdn.example/a.ts') +
        '&url2=' + encodeURIComponent('https://cdn.example/b.ts'),
    )
  })

  it('自适应窗口上限 8 片：拼到 url8（与后端 follow 数组对齐）', () => {
    const mk = (url: string) => ({ url, referer: '', ua: '', headers: '', ct: '' })
    const follow = ['b', 'c', 'd', 'e', 'f', 'g', 'h'].map((n) => mk(`https://cdn.example/${n}.ts`))
    const q = fragPrefetchQuery(mk('https://cdn.example/a.ts'), follow)
    expect(q).toContain('&url8=' + encodeURIComponent('https://cdn.example/h.ts'))
    // 8 条参数：url + url2…url8，没有头（referer/ua/headers 都为空）
    expect(q.split('&')).toHaveLength(8)
  })
})
