/**
 * 播客 API。
 *
 * 只做一件事：让宿主帮忙抓 RSS（桌面壳是 tauri://localhost，直接 fetch
 * 外部源会被 CORS 拦掉）。订阅、已播、进度等个人数据全在前端 localStorage，
 * 不经过后端，也不做跨端同步。
 */

import { request } from './index'

export interface PodcastEpisode {
  guid: string
  title: string
  description: string
  pubDate: string
  duration: string
  link: string
  audio: string
  image: string
}

export interface PodcastFeed {
  title: string
  author: string
  description: string
  feedUrl: string
  siteUrl: string
  image: { url: string }
  episodes: PodcastEpisode[]
}

/** 拉取并解析一个 RSS/Atom Feed。错误由后端返回 code != 0。 */
export async function fetchPodcastFeed(url: string): Promise<PodcastFeed> {
  const r = await request<PodcastFeed & { code?: number; msg?: string }>(
    `/api/podcast/feed?url=${encodeURIComponent(url)}`,
  )
  if (r.code !== undefined && r.code !== 0) throw new Error(r.msg || '抓取 Feed 失败')
  return r
}
