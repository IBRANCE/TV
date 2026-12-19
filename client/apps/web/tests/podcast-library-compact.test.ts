import { beforeEach, describe, expect, it } from 'vitest'
import {
  hydratePodcastStore,
  listPodcasts,
  subscribePodcast,
  type PodcastFeed,
} from '@/stores/podcast'

const FEED_URL = 'https://example.com/long.xml'
const LONG = 'x'.repeat(3000)

const FEED: PodcastFeed = {
  title: '长描述播客',
  author: '测试作者',
  description: LONG,
  feedUrl: FEED_URL,
  siteUrl: '',
  image: { url: '' },
  episodes: Array.from({ length: 3 }, (_, i) => ({
    guid: `ep-${i}`,
    title: `第 ${i + 1} 期`,
    description: LONG,
    pubDate: '2026-12-19',
    duration: '10:00',
    link: '',
    audio: `https://example.com/${i}.mp3`,
    image: '',
  })),
}

describe('播客资料库写入裁剪', () => {
  beforeEach(() => {
    localStorage.clear()
  })

  it('订阅时裁剪节目与单集描述，其它字段原样保留', () => {
    subscribePodcast(FEED)
    const [item] = listPodcasts()
    expect(item.feed.description.length).toBe(2000)
    expect(item.feed.episodes[0].description.length).toBe(600)
    expect(item.feed.episodes[0].audio).toBe('https://example.com/0.mp3')
    expect(item.feed.episodes).toHaveLength(3)
    expect(item.feed.title).toBe('长描述播客')
  })

  it('短描述不被改动', () => {
    subscribePodcast({ ...FEED, description: '短描述' })
    const [item] = listPodcasts()
    expect(item.feed.description).toBe('短描述')
  })
})

describe('没有 IndexedDB 时的水合', () => {
  beforeEach(() => {
    localStorage.clear()
  })

  it('水合后仍按 localStorage 同步读写', async () => {
    await hydratePodcastStore()
    subscribePodcast(FEED)
    expect(localStorage.getItem('meow.podcast.library')).not.toBeNull()
    expect(listPodcasts()).toHaveLength(1)
  })
})
