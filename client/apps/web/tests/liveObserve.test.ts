import { describe, expect, it, beforeEach, afterEach, vi } from 'vitest'
import {
  __resetLiveObserveForTest,
  clearLiveObserve,
  flushLiveObserve,
  observePlayFail,
  observePlayOk,
  observeSrcFetch,
  readLiveObservePending,
} from '../src/stores/liveObserve'

/**
 * 直播实测观测层：url + nkey 双写、play_ok 30s 去重、localStorage 防抖快照。
 * 这些数据是 tv-sources 探活免测的依据，key 对不上整条链路就白做。
 */

describe('直播实测观测层', () => {
  beforeEach(() => {
    localStorage.clear()
    vi.useFakeTimers()
    __resetLiveObserveForTest()
  })

  afterEach(() => {
    clearLiveObserve()
    vi.useRealTimers()
  })

  it('play_ok 双写 url 与归一化台名，host 自动推导', () => {
    observePlayOk({ name: 'CCTV-1 HD (1080p)', url: 'http://a.b.c/x.m3u8', src: 'Guovin' })
    const rows = readLiveObservePending()
    expect(rows.length).toBe(1)
    expect(rows[0].sig).toBe('play_ok')
    // 括号补充说明、1080p、分隔符、结尾 hd 都归一化掉
    expect(rows[0].nkey).toBe('cctv1')
    expect(rows[0].host).toBe('a.b.c')
    expect(rows[0].chName).toBe('CCTV-1 HD (1080p)')
    expect(rows[0].v).toBe(1)
    expect(typeof rows[0].ts).toBe('number')
  })

  it('同一条线路 30 秒内重复成功只记一条，窗口外再记', () => {
    observePlayOk({ name: 'CCTV1', url: 'http://a.b/x.m3u8' })
    vi.advanceTimersByTime(10_000)
    observePlayOk({ name: 'CCTV1', url: 'http://a.b/x.m3u8' })
    expect(readLiveObservePending().length).toBe(1)
    vi.advanceTimersByTime(21_000)
    observePlayOk({ name: 'CCTV1', url: 'http://a.b/x.m3u8' })
    expect(readLiveObservePending().length).toBe(2)
  })

  it('play_fail 不去重（消费侧按连续次数聚合）', () => {
    observePlayFail({ name: 'CCTV1', url: 'http://a.b/x.m3u8', failCode: 'watchdog' })
    observePlayFail({ name: 'CCTV1', url: 'http://a.b/x.m3u8', failCode: 'watchdog' })
    expect(readLiveObservePending().length).toBe(2)
  })

  it('src_fetch 带成功标记与台数，nkey 为空（源级信号无台名）', () => {
    observeSrcFetch({ name: 'Guovin', url: 'https://live.example.com/a.m3u', ok: true, chCount: 42 })
    const rows = readLiveObservePending()
    expect(rows.length).toBe(1)
    expect(rows[0].sig).toBe('src_fetch')
    expect(rows[0].ok).toBe(true)
    expect(rows[0].chCount).toBe(42)
    expect(rows[0].nkey).toBe('')
    expect(rows[0].host).toBe('live.example.com')
  })

  it('800ms 防抖后快照进 localStorage', () => {
    observePlayFail({ name: 'CCTV1', url: 'http://a.b/x.m3u8', failCode: 'watchdog' })
    expect(localStorage.getItem('meow.live.observe.v1')).toBeNull()
    vi.advanceTimersByTime(900)
    const raw = JSON.parse(localStorage.getItem('meow.live.observe.v1') || '[]')
    expect(raw.length).toBe(1)
    expect(raw[0].nkey).toBe('cctv1')
  })

  it('上报成功后清掉已确认条目；失败留在本地等重试', async () => {
    observePlayOk({ name: 'CCTV1', url: 'http://a.b/x.m3u8' })
    vi.stubGlobal('fetch', vi.fn(async () => ({ ok: true })))
    await flushLiveObserve()
    expect(readLiveObservePending().length).toBe(0)
    expect(JSON.parse(localStorage.getItem('meow.live.observe.v1') || '[]').length).toBe(0)

    observePlayOk({ name: 'CCTV2', url: 'http://a.b/y.m3u8' })
    vi.stubGlobal('fetch', vi.fn(async () => ({ ok: false })))
    await flushLiveObserve()
    expect(readLiveObservePending().length).toBe(1)
    vi.unstubAllGlobals()
  })

  it('超过 2000 条淘汰最老的', () => {
    for (let i = 0; i < 2010; i++) {
      observeSrcFetch({ name: 's' + i, url: 'https://h' + i + '.example.com/a.m3u', ok: true })
    }
    const rows = readLiveObservePending()
    expect(rows.length).toBe(2000)
    expect(rows[0].url).toBe('https://h10.example.com/a.m3u')
    expect(rows[1999].url).toBe('https://h2009.example.com/a.m3u')
  })
})
