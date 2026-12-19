import { beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

vi.mock('@/api/browserSniff', () => ({
  browserSniffAvailable: vi.fn(),
  sniffMedia: vi.fn(),
}))
vi.mock('@/compat/shell', () => ({ isDesktopShell: vi.fn() }))

import { browserSniffAvailable, sniffMedia } from '@/api/browserSniff'
import { isDesktopShell } from '@/compat/shell'
import { browserParsePage } from '@/composables/play/browserParse'

/**
 * type 0 的内置浏览器降级链（2026-12-18）。
 *
 * 锁三件事：
 * 1. 非桌面端 / 非 http 页面 / 命令不存在时**不尝试**，不改变原有错误文案；
 * 2. 桌面端可用时用**原始播放页**调 `sniff_media`，成功带回 url+header；
 * 3. 失败只返回 ok:false，由 PlayView 继续换线，不能抛异常或重试。
 */

const PLAYVIEW = readFileSync(join(__dirname, '..', 'src', 'views', 'PlayView.vue'), 'utf8')

beforeEach(() => {
  vi.clearAllMocks()
  vi.mocked(isDesktopShell).mockReturnValue(true)
  vi.mocked(browserSniffAvailable).mockResolvedValue(true)
})

describe('browserParsePage：只在真正能试的时候开浏览器', () => {
  it('非桌面端直接降级，连可用性都不问', async () => {
    vi.mocked(isDesktopShell).mockReturnValue(false)
    const r = await browserParsePage('https://site/v/1.html')
    expect(r).toMatchObject({ ok: false, attempted: false })
    expect(browserSniffAvailable).not.toHaveBeenCalled()
    expect(sniffMedia).not.toHaveBeenCalled()
  })

  it('加密串/非 http 播放地址不打开浏览器', async () => {
    const r = await browserParsePage('xfy-encrypted-line')
    expect(r).toMatchObject({ ok: false, attempted: false })
    expect(browserSniffAvailable).not.toHaveBeenCalled()
  })

  it('命令不存在（可用性探测 false）时静默降级', async () => {
    vi.mocked(browserSniffAvailable).mockResolvedValue(false)
    const r = await browserParsePage('https://site/v/1.html')
    expect(r.ok).toBe(false)
    expect(r.attempted).toBe(false)
    expect(r.msg).toContain('不可用')
    expect(sniffMedia).not.toHaveBeenCalled()
  })

  it('可用时用原始播放页调 sniff_media，并透传 header', async () => {
    vi.mocked(sniffMedia).mockResolvedValue({
      ok: true,
      url: 'https://cdn.site/a/index.m3u8',
      candidates: ['https://cdn.site/a/index.m3u8'],
      from: 'webkit',
      ms: 423,
      header: '{"Referer":"https://site/v/1.html"}',
    })
    const onStart = vi.fn()
    const r = await browserParsePage('https://site/v/1.html', { onStart })
    expect(sniffMedia).toHaveBeenCalledWith('https://site/v/1.html', 8000)
    expect(onStart).toHaveBeenCalledTimes(1)
    expect(r).toEqual({
      ok: true,
      url: 'https://cdn.site/a/index.m3u8',
      header: '{"Referer":"https://site/v/1.html"}',
      from: '内置浏览器',
      msg: undefined,
      attempted: true,
    })
  })

  it('嗅探失败返回可读原因，attempted=true 供调用方合并', async () => {
    vi.mocked(sniffMedia).mockResolvedValue({
      ok: false,
      from: 'webkit',
      msg: '内置浏览器解析超时（8000ms）',
    })
    const r = await browserParsePage('https://site/v/1.html')
    expect(r.ok).toBe(false)
    expect(r.attempted).toBe(true)
    expect(r.msg).toContain('超时')
  })

  it('嗅探给出非 http 地址按失败处理', async () => {
    vi.mocked(sniffMedia).mockResolvedValue({ ok: true, url: 'blob:https://x/y', from: 'webkit' })
    const r = await browserParsePage('https://site/v/1.html')
    expect(r.ok).toBe(false)
    expect(r.attempted).toBe(true)
  })

  it('超时参数可覆盖默认 8 秒', async () => {
    vi.mocked(sniffMedia).mockResolvedValue({ ok: false, from: 'webkit', msg: 'x' })
    await browserParsePage('https://site/v/1.html', { timeoutMs: 3000 })
    expect(sniffMedia).toHaveBeenCalledWith('https://site/v/1.html', 3000)
  })
})

describe('PlayView 接入：解析失败后才走内置浏览器', () => {
  const at = PLAYVIEW.indexOf('browserParsePage(')
  const guard = PLAYVIEW.lastIndexOf('if (!(p.ok && p.url) && p.browser)', at)
  const block = guard < 0 ? '' : PLAYVIEW.slice(guard, PLAYVIEW.indexOf('if (p.ok && p.url)', at))

  it('调用点在 fetchParse 之后，且在成功分支之前', () => {
    expect(at).toBeGreaterThan(PLAYVIEW.indexOf('await fetchParse'))
    expect(PLAYVIEW.indexOf('if (p.ok && p.url)', at)).toBeGreaterThan(at)
  })

  it('只在解析失败时触发，并提示正在用内置浏览器', () => {
    expect(block).toContain('if (!(p.ok && p.url) && p.browser)')
    expect(block).toContain('正在用内置浏览器解析…')
  })

  it('成功替换 url+header，失败只合并原因（不改变换线）', () => {
    expect(block).toContain('p.url = b.url')
    expect(block).toContain('p.header = b.header || p.header')
    expect(block).toContain('b.attempted && b.msg')
    // 失败时不能自己重试/递归：整页只允许一个调用点，换线仍由后面的既有逻辑处理
    expect(PLAYVIEW.match(/browserParsePage\(/g)?.length ?? 0).toBe(1)
  })

  it('代次守卫仍在：await 回来若已换线则作废', () => {
    expect(block).toContain('myEpoch !== tx.playEpoch')
  })
})
