import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 直播页首屏（2026-12-16）：
 *  1) 磁盘缓存不再按 6 小时 TTL 硬过期——旧数据也先起播，后台刷新覆盖；
 *  2) 无缓存时不等 /api/live 的 12 秒预算：先 /api/lives 拿源表就开 m3u 合并；
 *  3) 播放列表先回来就收掉全屏 loading。
 */
const REPO = join(__dirname, '..', '..', '..', '..')
const live = readFileSync(join(REPO, 'client', 'apps', 'web', 'src', 'views', 'LiveView.vue'), 'utf8')

describe('直播页首屏：磁盘缓存不硬过期 + 不等 /api/live', () => {
  it('readDiskCache 不按 TTL 丢弃旧缓存', () => {
    const fn = live.slice(live.indexOf('function readDiskCache'), live.indexOf('function lastSourceUrl'))
    expect(fn).not.toContain('DISK_TTL')
    expect(fn).not.toContain('Date.now() - d.at >')
    expect(fn).toContain('if (!d || !d.at) return false')
  })

  it('无缓存时先用 /api/lives 拿源表并立刻开始解析播放列表', () => {
    const body = live.slice(live.indexOf('async function load('), live.indexOf('function enterFullscreenIfPlaying'))
    expect(body).toContain('const liveReq = fetchLive()')
    expect(body).toContain('fetchLives()')
    expect(body).toContain('kickPlaylist')
    expect(body.indexOf('const liveReq = fetchLive()')).toBeLessThan(body.indexOf('await liveReq'))
  })

  it('播放列表先回来就收掉全屏 loading', () => {
    const apply = live.slice(live.indexOf('function applyMerged'), live.indexOf('function syncCurrentUrls'))
    expect(apply).toContain('if (loading.value) loading.value = false')
  })
})
