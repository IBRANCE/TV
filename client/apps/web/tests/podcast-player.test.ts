import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import PodcastPlayer from '@/components/player/PodcastPlayer.vue'
import {
  episodeKey,
  findPodcast,
  getPlayback,
  getProgress,
  listPodcasts,
  listProgress,
  nextEpisode,
  playableAudioUrl,
  playEpisode,
  removePodcast,
  saveProgress,
  subscribePodcast,
  type PodcastFeed,
} from '@/stores/podcast'

const FEED_URL = 'https://example.com/podcast.xml'
const FEED: PodcastFeed = {
  title: '测试播客',
  author: '测试作者',
  description: '一档用于测试的节目',
  feedUrl: FEED_URL,
  siteUrl: '',
  image: { url: '' },
  episodes: [
    {
      guid: 'ep-1',
      title: '第 1 期',
      description: '',
      pubDate: '2026-12-18',
      duration: '32:15',
      link: '',
      audio: 'https://example.com/ep1.mp3',
      image: '',
    },
    {
      guid: 'ep-2',
      title: '第 2 期',
      description: '',
      pubDate: '2026-12-19',
      duration: '28:00',
      link: '',
      audio: 'https://example.com/ep2.mp3',
      image: '',
    },
  ],
}

const EP1 = {
  feedUrl: FEED_URL,
  index: 0,
  title: '第 1 期',
  image: '',
  audio: FEED.episodes[0].audio,
}

const EP2 = {
  feedUrl: FEED_URL,
  index: 1,
  title: '第 2 期',
  image: '',
  audio: FEED.episodes[1].audio,
}

afterEach(() => {
  vi.restoreAllMocks()
})

// jsdom 没实现媒体播放，stub 掉避免 play() 返回 undefined / 抛 Not implemented
beforeEach(() => {
  vi.spyOn(HTMLMediaElement.prototype, 'play').mockResolvedValue(undefined)
  vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {})
})

describe('播客播放状态', () => {
  beforeEach(() => {
    localStorage.clear()
  })

  it('playEpisode 存当前播放，重复点不改写时间', () => {
    playEpisode(EP1)
    const first = getPlayback()!
    expect(first.title).toBe('第 1 期')
    expect(first.at).toBeGreaterThan(0)

    playEpisode(EP1)
    expect(getPlayback()!.at).toBe(first.at)
  })

  it('进度按 (feedUrl, index) 分别保存', () => {
    saveProgress(FEED_URL, 0, { position: 120, duration: 300, played: false, updatedAt: 1 })
    saveProgress(FEED_URL, 1, { position: 60, duration: 200, played: true, updatedAt: 2 })
    expect(getProgress(FEED_URL, 0)?.position).toBe(120)
    expect(getProgress(FEED_URL, 0)?.played).toBe(false)
    expect(getProgress(FEED_URL, 1)?.played).toBe(true)
    expect(getProgress('https://other.com/feed', 0)).toBeNull()
  })

  it('nextEpisode 取同节目下一集，最后一集返回 null', () => {
    subscribePodcast(FEED)
    expect(nextEpisode(FEED_URL, 0)?.title).toBe('第 2 期')
    expect(nextEpisode(FEED_URL, 1)).toBeNull()
  })

  it('移除订阅时清理当前播放', () => {
    subscribePodcast(FEED)
    playEpisode(EP1)
    removePodcast(FEED_URL)
    expect(getPlayback()).toBeNull()
  })

  it('荔枝 CDN 的音频地址仅在播放时降级为 HTTP，其余地址不变', () => {
    expect(playableAudioUrl('https://cdn.lizhi.fm/audio/2026/12/16/3251656537842320390_hd.mp3')).toBe(
      'http://cdn.lizhi.fm/audio/2026/12/16/3251656537842320390_hd.mp3',
    )
    expect(playableAudioUrl('http://cdn.lizhi.fm/audio/1_hd.mp3')).toBe(
      'http://cdn.lizhi.fm/audio/1_hd.mp3',
    )
    expect(playableAudioUrl('https://example.com/ep1.mp3')).toBe('https://example.com/ep1.mp3')
    expect(playableAudioUrl('https://cdn.lizhi.fm.evil.com/a.mp3')).toBe(
      'https://cdn.lizhi.fm.evil.com/a.mp3',
    )
  })

  it('episodeKey 优先 guid，缺 guid 时退回 audio', () => {
    expect(episodeKey({ guid: 'g-1', audio: 'https://example.com/a.mp3' })).toBe('g-1')
    expect(episodeKey({ guid: '', audio: 'https://example.com/a.mp3' })).toBe(
      'https://example.com/a.mp3',
    )
    expect(episodeKey({ audio: 'https://example.com/a.mp3' })).toBe('https://example.com/a.mp3')
    expect(episodeKey({})).toBe('')
  })

  it('带主键保存进度时迁移旧 index 键', () => {
    saveProgress(FEED_URL, 0, { position: 30, duration: 100, played: false, updatedAt: 1 })
    // 旧数据没有主键时仍按 index 回落
    expect(getProgress(FEED_URL, 0)?.position).toBe(30)
    expect(getProgress(FEED_URL, 0, 'ep-1')?.position).toBe(30)

    saveProgress(
      FEED_URL,
      0,
      { position: 40, duration: 100, played: false, updatedAt: 2 },
      'ep-1',
    )
    expect(getProgress(FEED_URL, 0, 'ep-1')?.position).toBe(40)
    // 新键落盘后旧 index 键必须删掉，否则刷新换序会读回旧进度
    expect(getProgress(FEED_URL, 0)).toBeNull()

    const keys = Object.keys(listProgress())
    expect(keys).toContain(`${FEED_URL}#k:ep-1`)
    expect(keys).not.toContain(`${FEED_URL}#0`)
  })

  it('Feed 前面插入新集后，主键定位的下一集与进度不漂移', () => {
    subscribePodcast(FEED)
    saveProgress(
      FEED_URL,
      0,
      { position: 50, duration: 100, played: false, updatedAt: 1 },
      'ep-1',
    )

    // 刷新后新集插到最前，ep-1 的下标从 0 漂到 1
    const refreshed: PodcastFeed = {
      ...FEED,
      episodes: [
        {
          ...FEED.episodes[0],
          guid: 'ep-0',
          title: '第 0 期',
          audio: 'https://example.com/ep0.mp3',
        },
        FEED.episodes[0],
        FEED.episodes[1],
      ],
    }
    subscribePodcast(refreshed)

    const up = nextEpisode(FEED_URL, 0, 'ep-1')
    expect(up?.title).toBe('第 2 期')
    expect(up?.index).toBe(2)
    expect(up?.key).toBe('ep-2')
    expect(getProgress(FEED_URL, 1, 'ep-1')?.position).toBe(50)
    // index 0 现在指向新集，不能把 ep-1 的进度错给新集
    expect(getProgress(FEED_URL, 0, 'ep-0')).toBeNull()
  })

  it('removePodcast 清理该订阅全部进度键，不动其他订阅', () => {
    subscribePodcast(FEED)
    saveProgress(FEED_URL, 0, { position: 10, duration: 100, played: false, updatedAt: 1 }, 'ep-1')
    saveProgress(FEED_URL, 1, { position: 20, duration: 100, played: false, updatedAt: 1 })
    saveProgress('https://other.com/feed', 0, {
      position: 30,
      duration: 100,
      played: false,
      updatedAt: 1,
    })

    removePodcast(FEED_URL)

    const keys = Object.keys(listProgress())
    expect(keys.filter((key) => key.startsWith(`${FEED_URL}#`))).toEqual([])
    expect(keys).toContain('https://other.com/feed#0')
  })

  it('资料库超过 100 条不截断，订阅与进度都保留', () => {
    const items = Array.from({ length: 100 }, (_, i) => ({
      feedUrl: `https://example.com/feed-${i}.xml`,
      title: `节目 ${i}`,
      author: '',
      description: '',
      image: '',
      siteUrl: '',
      subscribedAt: 1000 - i,
      refreshedAt: 0,
      feed: { ...FEED, feedUrl: `https://example.com/feed-${i}.xml`, episodes: [] },
    }))
    localStorage.setItem('tv.podcast.library', JSON.stringify(items))

    const playingUrl = items[99].feedUrl
    playEpisode({
      feedUrl: playingUrl,
      index: 0,
      title: '节目 99',
      image: '',
      audio: 'https://example.com/99.mp3',
    })
    saveProgress(
      playingUrl,
      0,
      { position: 9, duration: 10, played: false, updatedAt: 1 },
      'k99',
    )
    const oldUrl = items[98].feedUrl
    saveProgress(oldUrl, 0, { position: 1, duration: 2, played: false, updatedAt: 1 })

    subscribePodcast({ ...FEED, feedUrl: 'https://example.com/new.xml', title: '新节目' })

    const urls = listPodcasts().map((item) => item.feedUrl)
    expect(urls).toHaveLength(101)
    expect(urls).toContain('https://example.com/new.xml')
    expect(urls).toContain(playingUrl)
    expect(urls).toContain(oldUrl)
    expect(findPodcast(playingUrl)).toBeTruthy()
    expect(getProgress(playingUrl, 0, 'k99')?.position).toBe(9)
    expect(getProgress(oldUrl, 0)?.position).toBe(1)
  })

  it('localStorage 写失败时只派发一次存储空间不足提示', () => {
    const toasts: string[] = []
    const onToast = (e: Event) => toasts.push(String((e as CustomEvent).detail))
    window.addEventListener('tv:toast', onToast)
    const setItem = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('quota', 'QuotaExceededError')
    })

    try {
      subscribePodcast(FEED)
      subscribePodcast({ ...FEED, feedUrl: 'https://example.com/other.xml' })
    } finally {
      setItem.mockRestore()
      window.removeEventListener('tv:toast', onToast)
    }

    expect(toasts).toEqual(['本地资料库保存失败，可能是存储空间不足'])
  })

  it('listPodcasts 过滤损坏条目并归一字段', () => {
    localStorage.setItem(
      'tv.podcast.library',
      JSON.stringify([
        null,
        'oops',
        42,
        { feedUrl: 123, title: 'bad' },
        { feedUrl: '', title: 'empty' },
        {
          feedUrl: FEED_URL,
          title: 42,
          author: {},
          description: null,
          image: [],
          siteUrl: 7,
          subscribedAt: 'x',
          feed: { ...FEED, episodes: 'bad' },
        },
      ]),
    )

    const list = listPodcasts()
    expect(list).toHaveLength(1)
    expect(list[0]).toMatchObject({
      feedUrl: FEED_URL,
      title: '',
      author: '',
      description: '',
      image: '',
      siteUrl: '',
    })
    expect(list[0].feed?.episodes).toEqual([])
  })
})

describe('播客播放器组件', () => {
  beforeEach(() => {
    localStorage.clear()
  })

  it('有播放时显示 mini 条，展开后显示全屏控制', async () => {
    subscribePodcast(FEED)
    playEpisode(EP1)
    const wrapper = mount(PodcastPlayer, { attachTo: document.body })
    await wrapper.vm.$nextTick()

    const text = document.body.textContent || ''
    expect(text).toContain('第 1 期')
    expect(text).not.toContain('-15')
    expect(text).not.toContain('+30')
    // 控件图标统一走 SVG，并保留无障碍名称
    expect(document.querySelector('[aria-label="后退 15 秒"] svg')).toBeTruthy()
    expect(document.querySelector('[aria-label="前进 30 秒"] svg')).toBeTruthy()
    expect(document.querySelector('[aria-label="播放"] svg')).toBeTruthy()
    expect(document.querySelector('[aria-label="播放进度"]')).toBeTruthy()

    // 点展开按钮（aria-label）
    const expand = document.querySelector<HTMLButtonElement>('[aria-label="展开播放器"]')
    expect(expand).toBeTruthy()
    expand!.click()
    await wrapper.vm.$nextTick()

    const full = document.querySelector('[aria-label="播客全屏播放器"]')
    expect(full).toBeTruthy()
    expect(full!.textContent).toContain('接下来播放')
    expect(full!.textContent).toContain('第 2 期')
    expect(full!.textContent).not.toContain('▶')
    expect(full!.textContent).not.toContain('⏸')
    expect(document.querySelector('[aria-label="下一集"] svg')).toBeTruthy()
    wrapper.unmount()
  })

  it('mini 条仅在 miniVisible 为真时显示，音频仍保留播放', async () => {
    subscribePodcast(FEED)
    playEpisode(EP1)
    const wrapper = mount(PodcastPlayer, { attachTo: document.body, props: { miniVisible: false } })
    await wrapper.vm.$nextTick()

    expect(document.querySelector('[aria-label="播客播放器"]')).toBeNull()
    expect(document.querySelector('audio')).toBeTruthy()
    expect(document.body.textContent || '').not.toContain('第 1 期')

    await wrapper.setProps({ miniVisible: true })
    await wrapper.vm.$nextTick()
    expect(document.querySelector('[aria-label="播客播放器"]')).toBeTruthy()
    wrapper.unmount()
  })

  it('订阅刷新后「接下来播放」按新列表重算', async () => {
    // 订阅时只有一集，next 为空；刷新新增一集后要立即出现下一集
    subscribePodcast({ ...FEED, episodes: [FEED.episodes[0]] })
    playEpisode(EP1)
    const wrapper = mount(PodcastPlayer, { attachTo: document.body })
    await wrapper.vm.$nextTick()
    document.querySelector<HTMLButtonElement>('[aria-label="展开播放器"]')!.click()
    await wrapper.vm.$nextTick()

    const full = () => document.querySelector('[aria-label="播客全屏播放器"]')!
    expect(full().textContent).not.toContain('接下来播放')

    subscribePodcast(FEED)
    await wrapper.vm.$nextTick()
    expect(full().textContent).toContain('接下来播放')
    expect(full().textContent).toContain('第 2 期')
    wrapper.unmount()
  })

  /** jsdom 没有 PointerEvent 布局；用 MouseEvent 模拟并 mock 进度条矩形 */
  function mockSeekBar(root: Element) {
    root.getBoundingClientRect = () =>
      ({ left: 10, top: 0, width: 200, height: 24, right: 210, bottom: 24, x: 10, y: 0, toJSON() {} }) as DOMRect
  }

  function pointer(type: string, clientX: number) {
    return new MouseEvent(type, { clientX, button: 0, bubbles: true }) as unknown as PointerEvent
  }

  it('全屏播放器拖动进度条只预览，松手才跳转并落盘', async () => {
    subscribePodcast(FEED)
    playEpisode(EP1)
    const wrapper = mount(PodcastPlayer, { attachTo: document.body })
    await wrapper.vm.$nextTick()
    const expand = document.querySelector<HTMLButtonElement>('[aria-label="展开播放器"]')
    expand!.click()
    await wrapper.vm.$nextTick()

    // 让 audio 有可跳转的时长，并通知组件更新 duration
    const audio = document.querySelector('audio')!
    Object.defineProperty(audio, 'duration', { value: 200, configurable: true })
    audio.dispatchEvent(new Event('durationchange'))
    await wrapper.vm.$nextTick()

    const slider = document.querySelector<HTMLElement>('[aria-label="播放进度"]')!
    expect(slider.getAttribute('role')).toBe('slider')
    mockSeekBar(slider)

    // 按下并拖到 150s：只更新气泡预览，不写 currentTime
    slider.dispatchEvent(pointer('pointerdown', 60))
    slider.dispatchEvent(pointer('pointermove', 160))
    await wrapper.vm.$nextTick()
    expect(audio.currentTime).toBe(0)
    expect(document.querySelector('[aria-label="播客全屏播放器"]')!.textContent).toContain('2:30')

    // 松手在 100s：落点生效并立即写入进度
    slider.dispatchEvent(pointer('pointerup', 110))
    await wrapper.vm.$nextTick()
    expect(audio.currentTime).toBe(100)
    expect(document.querySelector('[aria-label="播客全屏播放器"]')!.textContent).toContain('1:40')
    expect(getProgress(FEED_URL, 0, 'ep-1')?.position).toBe(100)
    wrapper.unmount()
  })

  it('mini 条进度条支持点击跳转，松手立即落盘', async () => {
    subscribePodcast(FEED)
    playEpisode(EP1)
    const wrapper = mount(PodcastPlayer, { attachTo: document.body })
    await wrapper.vm.$nextTick()

    const audio = document.querySelector('audio')!
    Object.defineProperty(audio, 'duration', { value: 200, configurable: true })
    audio.dispatchEvent(new Event('durationchange'))
    await wrapper.vm.$nextTick()

    const slider = document.querySelector<HTMLElement>('[aria-label="播放进度"]')!
    mockSeekBar(slider)
    // 滑块 left=10 width=200；clientX=110 → 一半时长 100s
    slider.dispatchEvent(pointer('pointerdown', 110))
    slider.dispatchEvent(pointer('pointerup', 110))
    await wrapper.vm.$nextTick()

    expect(audio.currentTime).toBe(100)
    expect(getProgress(FEED_URL, 0, 'ep-1')?.position).toBe(100)
    wrapper.unmount()
  })

  it('进度条键盘左右每次 5 秒，不叠加全局 15/30 秒快捷键', async () => {
    subscribePodcast(FEED)
    playEpisode(EP1)
    const wrapper = mount(PodcastPlayer, { attachTo: document.body })
    await wrapper.vm.$nextTick()
    document.querySelector<HTMLButtonElement>('[aria-label="展开播放器"]')!.click()
    await wrapper.vm.$nextTick()

    const audio = document.querySelector('audio')!
    Object.defineProperty(audio, 'duration', { value: 200, configurable: true })
    audio.dispatchEvent(new Event('durationchange'))
    await wrapper.vm.$nextTick()

    const slider = document.querySelector<HTMLElement>('[aria-label="播放进度"]')!
    slider.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowRight', code: 'ArrowRight', bubbles: true }))
    await wrapper.vm.$nextTick()
    expect(audio.currentTime).toBe(5)

    slider.dispatchEvent(new KeyboardEvent('keydown', { key: 'PageUp', code: 'PageUp', bubbles: true }))
    await wrapper.vm.$nextTick()
    expect(audio.currentTime).toBe(35)

    slider.dispatchEvent(new KeyboardEvent('keydown', { key: 'End', code: 'End', bubbles: true }))
    await wrapper.vm.$nextTick()
    expect(audio.currentTime).toBe(200)
    wrapper.unmount()
  })

  it('空格切换播放，焦点在输入框时不抢键', async () => {
    subscribePodcast(FEED)
    playEpisode(EP1)
    const wrapper = mount(PodcastPlayer, { attachTo: document.body })
    await wrapper.vm.$nextTick()

    const playSpy = vi.mocked(HTMLMediaElement.prototype.play)
    playSpy.mockClear()
    window.dispatchEvent(new KeyboardEvent('keydown', { code: 'Space' }))
    expect(playSpy).toHaveBeenCalledTimes(1)

    playSpy.mockClear()
    const input = document.createElement('input')
    document.body.appendChild(input)
    input.dispatchEvent(new KeyboardEvent('keydown', { code: 'Space', bubbles: true }))
    expect(playSpy).not.toHaveBeenCalled()
    input.remove()
    wrapper.unmount()
  })

  it('timeupdate 每 5 秒把进度落盘', async () => {
    subscribePodcast(FEED)
    playEpisode(EP1)
    const wrapper = mount(PodcastPlayer, { attachTo: document.body })
    await wrapper.vm.$nextTick()

    const audio = document.querySelector('audio')!
    Object.defineProperty(audio, 'duration', { value: 300, configurable: true })
    audio.currentTime = 12
    audio.dispatchEvent(new Event('timeupdate'))
    expect(getProgress(FEED_URL, 0, 'ep-1')?.position).toBe(12)
    wrapper.unmount()
  })

  it('关闭播放器后 mini 条消失', async () => {
    subscribePodcast(FEED)
    playEpisode(EP1)
    const wrapper = mount(PodcastPlayer, { attachTo: document.body })
    await wrapper.vm.$nextTick()

    const close = document.querySelector<HTMLButtonElement>('[aria-label="关闭播放器"]')
    expect(close).toBeTruthy()
    close!.click()
    await wrapper.vm.$nextTick()

    expect(getPlayback()).toBeNull()
    expect(document.body.textContent).not.toContain('第 1 期')
    wrapper.unmount()
  })

  it('ESC 关闭全屏层，输入框内也生效', async () => {
    subscribePodcast(FEED)
    playEpisode(EP1)
    const wrapper = mount(PodcastPlayer, { attachTo: document.body })
    await wrapper.vm.$nextTick()

    const expand = document.querySelector<HTMLButtonElement>('[aria-label="展开播放器"]')!
    expand.click()
    await wrapper.vm.$nextTick()
    expect(document.querySelector('[aria-label="播客全屏播放器"]')).toBeTruthy()

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape' }))
    await wrapper.vm.$nextTick()
    expect(document.querySelector('[aria-label="播客全屏播放器"]')).toBeNull()

    // 再次展开后从输入框里按 ESC，仍应关闭
    document.querySelector<HTMLButtonElement>('[aria-label="展开播放器"]')!.click()
    await wrapper.vm.$nextTick()
    const input = document.createElement('input')
    document.body.appendChild(input)
    input.dispatchEvent(
      new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true }),
    )
    await wrapper.vm.$nextTick()
    expect(document.querySelector('[aria-label="播客全屏播放器"]')).toBeNull()
    input.remove()
    wrapper.unmount()
  })

  it('切换倍速后写入 localStorage', async () => {
    subscribePodcast(FEED)
    playEpisode(EP1)
    const wrapper = mount(PodcastPlayer, { attachTo: document.body })
    await wrapper.vm.$nextTick()

    document.querySelector<HTMLButtonElement>('[aria-label="展开播放器"]')!.click()
    await wrapper.vm.$nextTick()

    const speedBtn = document.querySelector<HTMLButtonElement>('[aria-label="播放倍速"]')!
    expect(speedBtn.textContent).toContain('1×')
    speedBtn.click()
    await wrapper.vm.$nextTick()

    expect(localStorage.getItem('tv.podcast.speed')).toBe('1.25')
    expect(document.querySelector<HTMLButtonElement>('[aria-label="播放倍速"]')!.textContent).toContain(
      '1.25×',
    )
    wrapper.unmount()
  })

  it('启动时恢复上次单集但不自动播放，点播放才开始', async () => {
    subscribePodcast(FEED)
    playEpisode(EP1)
    const playSpy = vi.mocked(HTMLMediaElement.prototype.play)
    playSpy.mockClear()

    const wrapper = mount(PodcastPlayer, { attachTo: document.body })
    await flushPromises()

    // 恢复出 mini 条，但没有加载/播放音频
    expect(document.body.textContent || '').toContain('第 1 期')
    expect(playSpy).not.toHaveBeenCalled()
    expect(document.querySelector('audio')!.getAttribute('src')).toBeNull()

    document.querySelector<HTMLButtonElement>('[aria-label="播放"]')!.click()
    await flushPromises()

    expect(playSpy).toHaveBeenCalledTimes(1)
    expect(document.querySelector('audio')!.getAttribute('src')).toBe(EP1.audio)
    wrapper.unmount()
  })

  it('播放失败时出现重试按钮，点击后重新加载并清空错误', async () => {
    subscribePodcast(FEED)
    playEpisode(EP1)
    const playSpy = vi.mocked(HTMLMediaElement.prototype.play)
    playSpy.mockRejectedValueOnce(new Error('blocked'))

    const wrapper = mount(PodcastPlayer, { attachTo: document.body })
    await flushPromises()

    // 启动不自动播，先点播放触发一次失败
    document.querySelector<HTMLButtonElement>('[aria-label="播放"]')!.click()
    await flushPromises()

    document.querySelector<HTMLButtonElement>('[aria-label="展开播放器"]')!.click()
    await wrapper.vm.$nextTick()

    const retry = document.querySelector<HTMLButtonElement>('[aria-label="重试播放"]')
    expect(retry).toBeTruthy()

    const callsBefore = playSpy.mock.calls.length
    retry!.click()
    await flushPromises()

    expect(playSpy.mock.calls.length).toBe(callsBefore + 1)
    expect(document.querySelector('[aria-label="重试播放"]')).toBeNull()
    expect(document.body.textContent).not.toContain('浏览器阻止自动播放')
    wrapper.unmount()
  })

  it('进度落盘派发 tv:podcast-progress', async () => {
    subscribePodcast(FEED)
    playEpisode(EP1)
    const wrapper = mount(PodcastPlayer, { attachTo: document.body })
    await wrapper.vm.$nextTick()

    const events: Array<Record<string, unknown>> = []
    const onProgress = (e: Event) => events.push((e as CustomEvent).detail)
    window.addEventListener('tv:podcast-progress', onProgress)

    const audio = document.querySelector('audio')!
    Object.defineProperty(audio, 'duration', { value: 300, configurable: true })
    audio.currentTime = 12
    audio.dispatchEvent(new Event('timeupdate'))
    await wrapper.vm.$nextTick()

    expect(events.length).toBeGreaterThan(0)
    expect(events[0]).toMatchObject({
      feedUrl: FEED_URL,
      index: 0,
      key: 'ep-1',
      position: 12,
      duration: 300,
      played: false,
    })
    window.removeEventListener('tv:podcast-progress', onProgress)
    wrapper.unmount()
  })

  it('上一集：第一集禁用，第二集可用并切回第一集', async () => {
    subscribePodcast(FEED)
    playEpisode(EP1)
    const wrapper = mount(PodcastPlayer, { attachTo: document.body })
    await wrapper.vm.$nextTick()

    document.querySelector<HTMLButtonElement>('[aria-label="展开播放器"]')!.click()
    await wrapper.vm.$nextTick()
    expect(document.querySelector<HTMLButtonElement>('[aria-label="上一集"]')!.disabled).toBe(true)

    playEpisode(EP2)
    await wrapper.vm.$nextTick()
    const prevBtn = document.querySelector<HTMLButtonElement>('[aria-label="上一集"]')!
    expect(prevBtn.disabled).toBe(false)

    prevBtn.click()
    await wrapper.vm.$nextTick()
    expect(getPlayback()?.index).toBe(0)
    wrapper.unmount()
  })

  it('播放荔枝音频时仅 audio.src 降级为 HTTP，库里的原地址不变', async () => {
    const lizhi = 'https://cdn.lizhi.fm/audio/2026/12/16/3251656537842320390_hd.mp3'
    subscribePodcast({
      ...FEED,
      episodes: [{ ...FEED.episodes[0], guid: 'lz-1', audio: lizhi }],
    })
    playEpisode({ ...EP1, key: 'lz-1', audio: lizhi })
    const wrapper = mount(PodcastPlayer, { attachTo: document.body })
    await wrapper.vm.$nextTick()
    // 启动恢复不加载音频，点播放后才设 src
    document.querySelector<HTMLButtonElement>('[aria-label="播放"]')!.click()
    await flushPromises()

    expect(document.querySelector('audio')!.getAttribute('src')).toBe(
      'http://cdn.lizhi.fm/audio/2026/12/16/3251656537842320390_hd.mp3',
    )
    expect(getPlayback()!.audio).toBe(lizhi)
    wrapper.unmount()
  })

  it('重复点击当前集不重设音频 src', async () => {
    subscribePodcast(FEED)
    playEpisode(EP1)
    const wrapper = mount(PodcastPlayer, { attachTo: document.body })
    await wrapper.vm.$nextTick()
    // 先真正起播，再验证重复点当前集不会重设 src（启动恢复态本来就没有 src）
    document.querySelector<HTMLButtonElement>('[aria-label="播放"]')!.click()
    await flushPromises()

    const audio = document.querySelector('audio')!
    let srcWrites = 0
    Object.defineProperty(audio, 'src', {
      configurable: true,
      get: () => '',
      set: () => {
        srcWrites++
      },
    })

    window.dispatchEvent(new CustomEvent('tv:podcast-play', { detail: { ...EP1 } }))
    await wrapper.vm.$nextTick()

    expect(srcWrites).toBe(0)
    expect(getPlayback()?.audio).toBe(EP1.audio)
    wrapper.unmount()
  })

  it('duration 非有限值时 seek 不生效，落盘 duration 为 0', async () => {
    subscribePodcast(FEED)
    playEpisode(EP1)
    const wrapper = mount(PodcastPlayer, { attachTo: document.body })
    await wrapper.vm.$nextTick()

    const audio = document.querySelector('audio')!
    Object.defineProperty(audio, 'duration', { value: Number.NaN, configurable: true })
    audio.currentTime = 12
    audio.dispatchEvent(new Event('timeupdate'))
    expect(getProgress(FEED_URL, 0, 'ep-1')?.position).toBe(12)
    expect(getProgress(FEED_URL, 0, 'ep-1')?.duration).toBe(0)

    // 元数据没就绪时不能用 duration 做边界，直接忽略跳转
    audio.currentTime = 20
    window.dispatchEvent(new KeyboardEvent('keydown', { code: 'ArrowRight' }))
    expect(audio.currentTime).toBe(20)
    wrapper.unmount()
  })

  it('睡眠定时到点暂停后抑制紧随其后的自动续播', async () => {
    vi.useFakeTimers()
    const toasts: string[] = []
    const onToast = (e: Event) => toasts.push(String((e as CustomEvent).detail))
    try {
      subscribePodcast(FEED)
      playEpisode(EP1)
      const wrapper = mount(PodcastPlayer, { attachTo: document.body })
      await wrapper.vm.$nextTick()

      document.querySelector<HTMLButtonElement>('[aria-label="展开播放器"]')!.click()
      await wrapper.vm.$nextTick()
      const sleepBtn = Array.from(document.querySelectorAll('button')).find(
        (btn) => btn.textContent?.trim() === '睡眠定时',
      )!
      expect(sleepBtn).toBeTruthy()
      sleepBtn.click()
      await wrapper.vm.$nextTick()

      vi.advanceTimersByTime(5 * 60 * 1000 + 1000)
      window.addEventListener('tv:toast', onToast)
      document.querySelector('audio')!.dispatchEvent(new Event('ended'))
      await wrapper.vm.$nextTick()

      expect(getPlayback()?.audio).toBe(EP1.audio)
      expect(toasts).not.toContain('自动播放下一集')
      window.removeEventListener('tv:toast', onToast)
      wrapper.unmount()
    } finally {
      vi.useRealTimers()
    }
  })
})
