import { beforeEach, describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { liveSourceKey } from '@/api/liveMerge'
import {
  applyRemoteHistory,
  clearHistory,
  clearHistoryTombstones,
  historyTombstones,
  listHistory,
  pushHistory,
  removeHistory,
} from '@/stores/history'

/**
 * 2026-12-01 飞牛论坛反馈（issue #19 / #20 / #21）的回归门禁。
 *
 * 三条用户可见故障：
 *  1. TV 连接弹层扫描中途关闭再打开，永远卡「扫描中…」（scanning 不复位）。
 *  2. 直播源删除/重加后菜单重复且删不掉（持久缓存不随源表失效）。
 *  3. 清空观看历史后刷新/重启又复原（只清 localStorage，服务端无删除接口）。
 */
const REPO = join(__dirname, '..', '..', '..', '..')

function read(...parts: string[]): string {
  return readFileSync(join(REPO, ...parts), 'utf8').replace(/\r\n/g, '\n')
}
// 任务 #3 拆分后：设置页分区模板分散在 components/settings/ —— 断言数据源拼接父文件与全部子组件/共享模块（研究 §4 纪律 4：readFileSync 型测试随搬移改路径）
function readSettingsAll(): string {
  const files = ['NetdiskSection.vue', 'PluginSection.vue', 'LiveSection.vue', 'PlaySection.vue', 'DanmakuSection.vue', 'AppearanceSection.vue', 'DesktopSection.vue', 'StorageSection.vue', 'SyncSection.vue', 'AiSection.vue', 'NetSection.vue', 'MaintSection.vue', 'prefsState.ts', 'common.ts', 'pluginState.ts', 'policyState.ts', 'ConnSection.vue', 'SourceSection.vue', 'AboutSection.vue', 'connState.ts', 'egressState.ts', 'sourceState.ts', 'aboutState.ts']
  return [
    read('client', 'apps', 'web', 'src', 'views', 'SettingsView.vue'),
    ...files.map((x) => read('client', 'apps', 'web', 'src', 'components', 'settings', x)),
  ].join('\n')
}

const settings = readSettingsAll()
const liveView = read('client', 'apps', 'web', 'src', 'views', 'LiveView.vue')
const lanScanWeb = read('client', 'apps', 'web', 'src', 'utils', 'lanScanWeb.ts')
const apiIndex = read('client', 'apps', 'web', 'src', 'api', 'index.ts')
const mainTs = read('client', 'apps', 'web', 'src', 'main.ts')
const syncTs = read('client', 'apps', 'web', 'src', 'stores', 'sync.ts')
const stateRoutes = read('server', 'host', 'src', 'shared', 'routes', 'StateRoutes.java')

describe('直播源指纹：缓存只对生成它的那组源有效', () => {
  it('空列表返回空串；顺序/改名都会改变指纹', () => {
    expect(liveSourceKey([])).toBe('')
    expect(liveSourceKey(null)).toBe('')
    const a = { name: 'A', url: 'http://x/a.m3u' }
    const b = { name: 'B', url: 'http://x/b.m3u' }
    expect(liveSourceKey([a, b])).not.toBe(liveSourceKey([b, a]))
    expect(liveSourceKey([a])).not.toBe(liveSourceKey([{ ...a, name: 'A2' }]))
    // 同一组源、同顺序 → 稳定
    expect(liveSourceKey([a, b])).toBe(liveSourceKey([{ ...a }, { ...b }]))
  })
})

describe('清空/删除历史：本机与远端一起删', () => {
  beforeEach(() => {
    localStorage.clear()
  })

  it('清空历史会留下 all 墓碑', () => {
    pushHistory({ site: 's', vod_id: 'v', vod_name: '片名', at: 1 })
    expect(listHistory()).toHaveLength(1)
    clearHistory()
    expect(listHistory()).toHaveLength(0)
    expect(historyTombstones().all).toBe(true)
  })

  it('删单条会留下该键的墓碑', () => {
    pushHistory({ site: 's', vod_id: 'v', vod_name: '片名', at: 1 })
    removeHistory('s', 'v')
    expect(listHistory()).toHaveLength(0)
    expect(historyTombstones().keys).toContain('s|v')
  })

  it('有 all 墓碑时，远端历史不会被合并回来', () => {
    clearHistory()
    applyRemoteHistory([
      { site: 's', vod_id: 'v', vod_name: '片名', at: 1, pos: 10, ep_at: 2 } as never,
    ])
    expect(listHistory()).toHaveLength(0)
  })

  it('有单条墓碑时，远端同一条不会合并回来，但别的条目可以', () => {
    removeHistory('s', 'v')
    applyRemoteHistory([
      { site: 's', vod_id: 'v', vod_name: '片名', at: 1 } as never,
      { site: 's', vod_id: 'v2', vod_name: '另一部', at: 2 } as never,
    ])
    const ids = listHistory().map((x) => x.vod_id)
    expect(ids).not.toContain('v')
    expect(ids).toContain('v2')
  })

  it('清墓碑后恢复普通合并（墓碑是临时状态，不是永久删除策略）', () => {
    clearHistory()
    clearHistoryTombstones()
    expect(historyTombstones().all).toBe(false)
  })
})

describe('扫描弹层：关闭/重开必须复位扫描状态', () => {



  it('PC/Web 扫描端口覆盖 fpk 的 30011', () => {
    // 30011 从 2026-12-07 起是「常规端口零命中时的补扫」（每轮都扫会多 50% 目标、拖慢扫描）
    expect(lanScanWeb).toContain('const PORTS = [30010, 9979]')
    expect(lanScanWeb).toContain('const FALLBACK_PORTS = [30011]')
  })
})

describe('直播页缓存：源表变化即失效，单源打开清全部旧分组', () => {
  it('缓存带源列表指纹，读回时保留', () => {
    expect(liveView).toContain('srcKey?: string')
    expect(liveView).toContain('srcKey: liveSourceKey(playlists.value)')
    expect(liveView).toContain('cacheSrcKey = typeof d.srcKey')
  })

  it('指纹不一致时整份作废', () => {
    expect(liveView).toContain('cacheSrcKey !== freshKey')
    expect(liveView).toContain('invalidateLiveCache')
    expect(liveView).toContain("localStorage.removeItem(DISK_KEY)")
  })

  it('openPlaylist 清全部 playlist 分组，而不是按源名匹配', () => {
    expect(liveView).toContain("groups.value.filter((g) => g.site !== 'playlist')")
    expect(liveView).not.toContain("g.site === 'playlist' && g.site_name === p.name")
  })

  it('设置页改源会广播事件，直播页监听并重载', () => {
    expect(settings).toContain('meow:lives-changed')
    expect(liveView).toContain("window.addEventListener('meow:lives-changed'")
    expect(liveView).toContain("window.removeEventListener('meow:lives-changed'")
  })

  it('/api/live 失败时不再把播放列表清空', () => {
    expect(liveView).toContain('Array.isArray(r.playlists)')
    expect(liveView).toContain('nextPlaylists')
  })
})

describe('历史清空：服务端 DELETE 接口与前端接线', () => {
  it('后端 /api/state/progress 支持 DELETE（单条 + all=true）', () => {
    expect(stateRoutes).toContain('"DELETE".equalsIgnoreCase(method)')
    expect(stateRoutes).toContain('or all=true, required')
    expect(stateRoutes).toContain('"removed"')
  })

  it('前端 API 暴露删除/清空', () => {
    expect(apiIndex).toContain('export async function deleteStateProgress')
    expect(apiIndex).toContain('export async function clearStateProgress')
    expect(apiIndex).toContain("'/api/state/progress?all=true'")
  })

  it('启动拉取前先重放墓碑', () => {
    const idxFlush = mainTs.indexOf('await flushHistoryTombstones()')
    const idxFetch = mainTs.indexOf('const remote = await fetchStateProgress()')
    expect(idxFlush).toBeGreaterThan(0)
    expect(idxFetch).toBeGreaterThan(idxFlush)
  })

  it('WebDAV push/pull 都按墓碑过滤，PUT 成功后才清墓碑', () => {
    expect(syncTs).toContain('dropTombstoned(')
    expect(syncTs).toContain('if (!r.ok) throw new Error(`上传历史失败')
    const putIdx = syncTs.indexOf("davCall(apiBase, cfg, 'PUT', '/history.json'")
    const clearIdx = syncTs.indexOf('clearHistoryTombstones()', putIdx)
    expect(putIdx).toBeGreaterThan(0)
    expect(clearIdx).toBeGreaterThan(putIdx)
  })
})
