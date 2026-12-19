import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import PodcastView from '@/views/PodcastView.vue'
import { dialogState, settleDialog } from '@/composables/useConfirm'
import { findPodcast, removePodcast } from '@/stores/podcast'
import realRouter from '@/router'
import { cleanupMount, expectNoUnstubbedCalls, mountView, type StubRoute } from './mount-kit'

const FEED_URL = 'https://example.com/podcast.xml'
const FEED = {
  title: '测试播客',
  author: '测试作者',
  description: '一档用于测试的节目',
  feedUrl: FEED_URL,
  siteUrl: 'https://example.com',
  image: { url: 'https://example.com/cover.jpg' },
  episodes: [
    {
      guid: 'ep-1',
      title: '第 1 期',
      description: '第一期内容',
      pubDate: '2026-12-18',
      duration: '32:15',
      link: 'https://example.com/ep1',
      audio: 'https://example.com/ep1.mp3',
      image: '',
    },
    {
      guid: 'ep-2',
      title: '第 2 期',
      description: '第二期内容',
      pubDate: '2026-12-17',
      duration: '28:40',
      link: 'https://example.com/ep2',
      audio: 'https://example.com/ep2.mp3',
      image: '',
    },
  ],
}

const feedRoute: StubRoute = {
  match: /\/api\/podcast\/feed/,
  method: 'GET',
  json: FEED,
}

const toasts: string[] = []
function onToast(e: Event) {
  toasts.push((e as CustomEvent<string>).detail)
}

function seedLibrary() {
  localStorage.setItem(
    'meow.podcast.library',
    JSON.stringify([
      {
        feedUrl: FEED_URL,
        title: FEED.title,
        author: FEED.author,
        description: FEED.description,
        image: '',
        siteUrl: '',
        subscribedAt: 1,
        refreshedAt: 2,
        feed: FEED,
      },
    ]),
  )
}

function seedPlayback(index = 0) {
  localStorage.setItem(
    'meow.podcast.play',
    JSON.stringify({
      feedUrl: FEED_URL,
      index,
      title: FEED.episodes[index].title,
      image: '',
      audio: FEED.episodes[index].audio,
      at: Date.now(),
    }),
  )
}

function seedProgress(index: number, position: number, duration: number, played = false) {
  localStorage.setItem(
    'meow.podcast.progress',
    JSON.stringify({
      [`${FEED_URL}#${index}`]: { position, duration, played, updatedAt: 1 },
    }),
  )
}

async function openShow(wrapper: VueWrapper) {
  const card = wrapper.findAll('button').find((b) => b.text().includes(FEED.title))
  expect(card).toBeTruthy()
  await card!.trigger('click')
}

async function addRss(wrapper: VueWrapper, url: string) {
  const addBtn = wrapper.findAll('button').find((b) => b.text().includes('添加 RSS'))
  expect(addBtn).toBeTruthy()
  await addBtn!.trigger('click')

  const input = document.querySelector<HTMLInputElement>('input[type="url"]')
  expect(input).toBeTruthy()
  input!.value = url
  input!.dispatchEvent(new Event('input', { bubbles: true }))
  const form = document.querySelector<HTMLFormElement>('form')
  expect(form).toBeTruthy()
  form!.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }))
  await flushPromises()
}

afterEach(() => {
  window.removeEventListener('meow:toast', onToast)
  settleDialog(false)
  cleanupMount()
  vi.restoreAllMocks()
})

describe('播客 Tab · 资料库与添加 RSS', () => {
  beforeEach(() => {
    localStorage.clear()
    toasts.length = 0
    window.addEventListener('meow:toast', onToast)
  })

  it('路由紧跟直播之后注册', () => {
    const routes = realRouter.getRoutes()
    const live = routes.findIndex((r) => r.name === 'live')
    const podcast = routes.findIndex((r) => r.name === 'podcast')
    expect(podcast).toBeGreaterThan(-1)
    expect(podcast).toBe(live + 1)
  })

  it('空资料库提示添加 RSS，不主动打后端', async () => {
    const m = await mountView(PodcastView)
    expect(m.wrapper.text()).toContain('播客')
    expect(m.wrapper.text()).toContain('资料库还是空的')
    expect(m.fetchCalls).toEqual([])
    m.expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('添加 RSS 后显示订阅网格，点开进入节目主页', async () => {
    const m = await mountView(PodcastView, { fetchRoutes: [feedRoute] })
    const addBtn = m.wrapper.findAll('button').find((b) => b.text().includes('添加 RSS'))
    expect(addBtn).toBeTruthy()
    await addBtn!.trigger('click')
    // 弹框要用不透明的厚玻璃底；bg-card 只有 5.5% 白，会和透明白框一样看不清
    expect(document.querySelector('[role="dialog"]')?.classList.contains('glass-dialog')).toBe(true)

    const input = document.querySelector<HTMLInputElement>('input[type="url"]')
    expect(input).toBeTruthy()
    input!.value = FEED_URL
    input!.dispatchEvent(new Event('input', { bubbles: true }))
    const form = document.querySelector<HTMLFormElement>('form')
    expect(form).toBeTruthy()
    form!.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }))
    await flushPromises()

    const feedCalls = m.fetchCalls.filter((c) => c.url.includes('/api/podcast/feed'))
    expect(feedCalls.length).toBe(1)
    expect(feedCalls[0].url).toContain(encodeURIComponent(FEED_URL))

    // 添加后直接进入节目主页
    expect(m.wrapper.text()).toContain('测试播客')
    expect(m.wrapper.text()).toContain('第 1 期')
    expect(m.wrapper.text()).toContain('返回资料库')

    // 点「播放」会写入当前播放状态，按钮切到「播放中」
    const playBtn = m.wrapper
      .findAll('button')
      .find((b) => b.attributes('aria-label') === '播放单集')
    expect(playBtn).toBeTruthy()
    await playBtn!.trigger('click')
    const saved = JSON.parse(localStorage.getItem('meow.podcast.play') || 'null')
    expect(saved?.feedUrl).toBe(FEED_URL)
    expect(saved?.index).toBe(0)
    expect(saved?.key).toBe('ep-1')
    expect(saved?.title).toBe('第 1 期')
    expect(m.wrapper.text()).toContain('播放中')

    m.expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('有当前播放时显示「继续收听」，点击不报错', async () => {
    localStorage.setItem(
      'meow.podcast.library',
      JSON.stringify([
        {
          feedUrl: FEED_URL,
          title: FEED.title,
          author: FEED.author,
          description: FEED.description,
          image: '',
          siteUrl: '',
          subscribedAt: Date.now(),
          refreshedAt: Date.now(),
          feed: FEED,
        },
      ]),
    )
    localStorage.setItem(
      'meow.podcast.play',
      JSON.stringify({
        feedUrl: FEED_URL,
        index: 0,
        title: '第 1 期',
        image: '',
        audio: FEED.episodes[0].audio,
        at: Date.now(),
      }),
    )
    localStorage.setItem(
      'meow.podcast.progress',
      JSON.stringify({
        [`${FEED_URL}#0`]: { position: 60, duration: 120, played: false, updatedAt: 1 },
      }),
    )

    const m = await mountView(PodcastView)
    expect(m.wrapper.text()).toContain('继续收听')
    expect(m.wrapper.text()).toContain('第 1 期')
    const resume = m.wrapper.findAll('button').find((b) => b.text().includes('继续播放'))
    expect(resume).toBeTruthy()
    await resume!.trigger('click')
    expect(JSON.parse(localStorage.getItem('meow.podcast.play') || 'null')?.index).toBe(0)
    m.expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('刷新全部会逐个抓取已订阅的 Feed', async () => {
    const other = 'https://example.com/other.xml'
    localStorage.setItem(
      'meow.podcast.library',
      JSON.stringify([
        { feedUrl: FEED_URL, title: '测试播客', author: '', description: '', image: '', siteUrl: '', subscribedAt: 2, refreshedAt: 0, feed: FEED },
        { feedUrl: other, title: '另一个播客', author: '', description: '', image: '', siteUrl: '', subscribedAt: 1, refreshedAt: 0, feed: { ...FEED, feedUrl: other } },
      ]),
    )
    const m = await mountView(PodcastView, {
      fetchRoutes: [
        {
          match: /\/api\/podcast\/feed/,
          method: 'GET',
          json: (url: string) => {
            const target = new URL(url, 'http://stub.local').searchParams.get('url') || ''
            return { ...FEED, feedUrl: target, title: target === other ? '另一个播客' : '测试播客' }
          },
        },
      ],
    })
    const btn = m.wrapper.findAll('button').find((b) => b.text().includes('刷新全部'))
    expect(btn).toBeTruthy()
    await btn!.trigger('click')
    await flushPromises()

    const calls = m.fetchCalls.filter((c) => c.url.includes('/api/podcast/feed'))
    expect(calls.map((c) => c.url)).toEqual([
      expect.stringContaining(encodeURIComponent(FEED_URL)),
      expect.stringContaining(encodeURIComponent(other)),
    ])
    expect(m.wrapper.text()).toContain('刷新全部')
    m.expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('本地已有订阅时挂载即显示节目卡片', async () => {
    localStorage.setItem(
      'meow.podcast.library',
      JSON.stringify([
        {
          feedUrl: FEED_URL,
          title: '测试播客',
          author: '测试作者',
          description: '一档用于测试的节目',
          image: '',
          siteUrl: '',
          subscribedAt: Date.now(),
          refreshedAt: Date.now(),
          feed: FEED,
        },
      ]),
    )
    const m = await mountView(PodcastView)
    expect(m.wrapper.text()).toContain('测试播客')
    expect(m.wrapper.find('input[type="search"]').exists()).toBe(true)
    expect(m.fetchCalls).toEqual([])
    m.expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('移除订阅走 confirmDialog，确认后本地订阅才消失', async () => {
    seedLibrary()
    const confirmSpy = vi.spyOn(window, 'confirm')
    const m = await mountView(PodcastView)
    await openShow(m.wrapper)

    const remove = m.wrapper.findAll('button').find((b) => b.text().includes('移除订阅'))
    expect(remove).toBeTruthy()
    await remove!.trigger('click')

    expect(dialogState.open).toBe(true)
    expect(dialogState.title).toBe('移除订阅')
    expect(dialogState.okText).toBe('移除')
    expect(dialogState.danger).toBe(true)
    expect(JSON.parse(localStorage.getItem('meow.podcast.library') || '[]')).toHaveLength(1)
    expect(confirmSpy).not.toHaveBeenCalled()

    settleDialog(true)
    await flushPromises()
    expect(JSON.parse(localStorage.getItem('meow.podcast.library') || '[]')).toHaveLength(0)
    expect(m.wrapper.text()).toContain('资料库还是空的')
    m.expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('重复添加同一 RSS 提示「已更新」而不是「已添加」', async () => {
    seedLibrary()
    const m = await mountView(PodcastView, { fetchRoutes: [feedRoute] })
    await addRss(m.wrapper, FEED_URL)

    expect(toasts).toContain('已更新《测试播客》')
    expect(toasts).not.toContain('已添加《测试播客》')
    expect(JSON.parse(localStorage.getItem('meow.podcast.library') || '[]')).toHaveLength(1)
    m.expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('单集筛选「未播」隐藏已播单集', async () => {
    seedLibrary()
    seedProgress(0, 100, 100, true)
    const m = await mountView(PodcastView)
    await openShow(m.wrapper)
    expect(m.wrapper.text()).toContain('第 1 期')

    const unplayed = m.wrapper.findAll('button').find((b) => b.text() === '未播')
    expect(unplayed).toBeTruthy()
    await unplayed!.trigger('click')

    expect(m.wrapper.text()).not.toContain('第 1 期')
    expect(m.wrapper.text()).toContain('第 2 期')
    m.expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('「最早在前」把第 2 集排到第 1 集之前', async () => {
    seedLibrary()
    const m = await mountView(PodcastView)
    await openShow(m.wrapper)
    expect(m.wrapper.text().indexOf('第 1 期')).toBeLessThan(m.wrapper.text().indexOf('第 2 期'))

    const earliest = m.wrapper.findAll('button').find((b) => b.text() === '最早在前')
    expect(earliest).toBeTruthy()
    await earliest!.trigger('click')

    const text = m.wrapper.text()
    expect(text.indexOf('第 2 期')).toBeGreaterThanOrEqual(0)
    expect(text.indexOf('第 2 期')).toBeLessThan(text.indexOf('第 1 期'))
    m.expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('meow:podcast-progress 事件实时更新「继续收听」进度条', async () => {
    seedLibrary()
    seedPlayback(0)
    seedProgress(0, 60, 120)
    const m = await mountView(PodcastView)

    const bar = () => m.wrapper.find('[data-role="continue-progress"]')
    expect(bar().exists()).toBe(true)
    expect(bar().element.style.width).toBe('50%')

    window.dispatchEvent(
      new CustomEvent('meow:podcast-progress', {
        detail: { feedUrl: FEED_URL, index: 0, position: 90, duration: 120, played: false },
      }),
    )
    await flushPromises()
    expect(bar().element.style.width).toBe('75%')
    m.expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('刷新插入新集后播放高亮与进度仍按主键命中', async () => {
    const drifted = {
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
    localStorage.setItem(
      'meow.podcast.library',
      JSON.stringify([
        {
          feedUrl: FEED_URL,
          title: FEED.title,
          author: FEED.author,
          description: FEED.description,
          image: '',
          siteUrl: '',
          subscribedAt: 1,
          refreshedAt: 2,
          feed: drifted,
        },
      ]),
    )
    localStorage.setItem(
      'meow.podcast.play',
      JSON.stringify({
        feedUrl: FEED_URL,
        index: 0,
        key: 'ep-1',
        title: '第 1 期',
        image: '',
        audio: FEED.episodes[0].audio,
        at: 1,
      }),
    )
    localStorage.setItem(
      'meow.podcast.progress',
      JSON.stringify({
        [`${FEED_URL}#k:ep-1`]: { position: 50, duration: 100, played: false, updatedAt: 1 },
      }),
    )

    const m = await mountView(PodcastView)
    await openShow(m.wrapper)

    const playing = m.wrapper.findAll('button').filter((b) => b.text() === '播放中')
    expect(playing).toHaveLength(1)
    const row = playing[0].element.closest('li')!
    expect(row.textContent).toContain('第 1 期')
    expect(row.textContent).toContain('已听 50%')

    // 新插到最前的一集不能误继承旧 index 0 的进度
    const newRow = m.wrapper.findAll('li').find((li) => li.text().includes('第 0 期'))!
    expect(newRow.text()).not.toContain('已听')
    m.expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('「更新节目」返回新单集时节目主页立即更新', async () => {
    seedLibrary()
    const fresh = {
      ...FEED,
      episodes: [
        {
          ...FEED.episodes[0],
          guid: 'ep-0',
          title: '第 0 期',
          audio: 'https://example.com/ep0.mp3',
        },
        ...FEED.episodes,
      ],
    }
    const m = await mountView(PodcastView, {
      fetchRoutes: [{ match: /\/api\/podcast\/feed/, method: 'GET', json: fresh }],
    })
    await openShow(m.wrapper)
    expect(m.wrapper.text()).not.toContain('第 0 期')

    const refresh = m.wrapper.findAll('button').find((b) => b.text().includes('更新节目'))
    expect(refresh).toBeTruthy()
    await refresh!.trigger('click')
    await flushPromises()

    // 新单集必须立刻出现在当前页面，而不是等重新进入节目主页
    expect(m.wrapper.text()).toContain('第 0 期')
    expect(m.wrapper.findAll('li')).toHaveLength(3)
    m.expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('刷新期间移除订阅不会被旧快照复活', async () => {
    seedLibrary()
    const m = await mountView(PodcastView)
    let resolveFetch!: (r: Response) => void
    const pending = new Promise<Response>((resolve) => {
      resolveFetch = resolve
    })
    vi.stubGlobal('fetch', vi.fn(() => pending))

    const btn = m.wrapper.findAll('button').find((b) => b.text().includes('刷新全部'))!
    await btn.trigger('click')

    // 模拟用户等刷新时移除了这个订阅
    removePodcast(FEED_URL)
    expect(JSON.parse(localStorage.getItem('meow.podcast.library') || '[]')).toHaveLength(0)

    resolveFetch(
      new Response(JSON.stringify(FEED), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }),
    )
    await flushPromises()

    expect(findPodcast(FEED_URL)).toBeUndefined()
    expect(JSON.parse(localStorage.getItem('meow.podcast.library') || '[]')).toHaveLength(0)
    m.expectNoVueWarn()
  })

  it('刷新返回空 episodes 时保留已有单集缓存', async () => {
    seedLibrary()
    const m = await mountView(PodcastView, {
      fetchRoutes: [{ match: /\/api\/podcast\/feed/, method: 'GET', json: { ...FEED, episodes: [] } }],
    })
    await openShow(m.wrapper)

    const refresh = m.wrapper.findAll('button').find((b) => b.text().includes('更新节目'))
    expect(refresh).toBeTruthy()
    await refresh!.trigger('click')
    await flushPromises()

    expect(findPodcast(FEED_URL)?.feed?.episodes).toHaveLength(2)
    expect(m.wrapper.text()).toContain('第 1 期')
    expect(m.wrapper.text()).toContain('第 2 期')
    m.expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('损坏的本地资料库不崩溃，非法条目被过滤', async () => {
    localStorage.setItem(
      'meow.podcast.library',
      JSON.stringify([
        null,
        'oops',
        42,
        { feedUrl: 123, title: 'bad' },
        { feedUrl: '', title: 'empty' },
        {
          feedUrl: 'https://example.com/ok.xml',
          title: '正常节目',
          author: 42,
          description: { a: 1 },
          image: null,
          siteUrl: [],
          subscribedAt: 'x',
          refreshedAt: null,
          feed: { title: 1, episodes: 'bad', image: 'bad' },
        },
      ]),
    )

    const m = await mountView(PodcastView)
    expect(m.wrapper.text()).toContain('正常节目')
    expect(m.wrapper.text()).toContain('未知作者')

    const card = m.wrapper.findAll('button').find((b) => b.text().includes('正常节目'))
    expect(card).toBeTruthy()
    await card!.trigger('click')
    expect(m.wrapper.text()).toContain('这个节目还没有可播放的单集')
    m.expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('节目简介与单集描述按富文本渲染并清洗危险标签', async () => {
    const richFeed = {
      ...FEED,
      description:
        '<p>Hello，欢迎收听<strong>测试播客</strong></p><script>window.__pwned=1</script><a href="javascript:alert(1)">坏链</a>',
      episodes: [
        {
          ...FEED.episodes[0],
          description:
            '<p>今集<strong>重点</strong></p><br><p>第二段<img src=x onerror="alert(2)"></p>',
        },
      ],
    }
    localStorage.setItem(
      'meow.podcast.library',
      JSON.stringify([
        {
          feedUrl: FEED_URL,
          title: FEED.title,
          author: FEED.author,
          description: richFeed.description,
          image: '',
          siteUrl: '',
          subscribedAt: 1,
          refreshedAt: 2,
          feed: richFeed,
        },
      ]),
    )

    const m = await mountView(PodcastView)
    await openShow(m.wrapper)

    const showDesc = m.wrapper.find('[data-role="show-description"]')
    expect(showDesc.exists()).toBe(true)
    expect(showDesc.find('p').exists()).toBe(true)
    expect(showDesc.find('strong').text()).toBe('测试播客')
    expect(showDesc.find('script').exists()).toBe(false)
    expect(showDesc.find('a[href^="javascript"]').exists()).toBe(false)
    expect(showDesc.text()).toContain('坏链')
    expect(m.wrapper.text()).not.toContain('<p>Hello')

    const epDesc = m.wrapper.find('[data-role="episode-description"]')
    expect(epDesc.exists()).toBe(true)
    expect(epDesc.find('strong').text()).toBe('重点')
    expect(epDesc.find('img').exists()).toBe(false)
    expect(epDesc.html()).not.toContain('onerror')
    expect(m.wrapper.text()).not.toContain('<strong>')
    expect((window as unknown as Record<string, unknown>).__pwned).toBeUndefined()
    m.expectNoVueWarn()
    expectNoUnstubbedCalls()
  })

  it('资料库搜索按富文本纯文本匹配，不把标签名当正文', async () => {
    localStorage.setItem(
      'meow.podcast.library',
      JSON.stringify([
        {
          feedUrl: FEED_URL,
          title: FEED.title,
          author: FEED.author,
          description: '<p>今集<strong>重点</strong>内容</p>',
          image: '',
          siteUrl: '',
          subscribedAt: 1,
          refreshedAt: 2,
          feed: FEED,
        },
      ]),
    )
    const m = await mountView(PodcastView)
    const input = m.wrapper.find('input[type="search"]')
    expect(input.exists()).toBe(true)

    await input.setValue('strong')
    await flushPromises()
    expect(m.wrapper.findAll('button').some((b) => b.text().includes(FEED.title))).toBe(false)

    await input.setValue('重点')
    await flushPromises()
    expect(m.wrapper.findAll('button').some((b) => b.text().includes(FEED.title))).toBe(true)
    m.expectNoVueWarn()
    expectNoUnstubbedCalls()
  })
})
