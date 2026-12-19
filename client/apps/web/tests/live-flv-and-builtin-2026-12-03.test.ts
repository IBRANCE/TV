import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 直播源升级（2026-12-03 飞牛论坛反馈）回归门禁：
 *  ① 内置直播源加入 vbskycn 社区 m3u（实测 43% 可播，比 Guovin 新鲜）；
 *  ② http-flv 直播流播放支持：mpegts.js 解复用走 MSE（实测 37% 的频道
 *     是 FLV——"PotPlayer 能放、猫窝放不出"的根因就是 Chromium 不认 FLV）。
 */
const REPO = join(__dirname, '..', '..', '..', '..')

function read(...parts: string[]): string {
  return readFileSync(join(REPO, ...parts), 'utf8').replace(/\r\n/g, '\n')
}

const api = read('server', 'host', 'src', 'shared', 'ApiServer.java')
const live = read('client', 'apps', 'web', 'src', 'views', 'LiveView.vue')
const pkg = read('client', 'apps', 'web', 'package.json')

describe('内置直播源：vbskycn 社区源', () => {
  it('BUILTIN_LIVES 含社区源且放第一位（liveMerge 分类归属按源顺序）', () => {
    expect(api).toContain(
      '"https://gh-proxy.com/raw.githubusercontent.com/vbskycn/iptv/refs/heads/master/tv/iptv4.m3u"',
    )
    const table = api.slice(api.indexOf('BUILTIN_LIVES = {'))
    const vbs = table.indexOf('vbskycn')
    const guovin = table.indexOf('guovin.github.io')
    expect(vbs, '社区源要写进 BUILTIN_LIVES 表').toBeGreaterThan(-1)
    expect(vbs, '社区源要排在 Guovin 前面（看电视先看到央视）').toBeLessThan(guovin)
  })
})

describe('http-flv 直播播放支持（mpegts.js）', () => {
  it('LiveView 引入 mpegts.js 且懒加载（不进首屏 chunk）', () => {
    expect(pkg).toContain('"mpegts.js"')
    expect(live).toContain("import('mpegts.js')")
    expect(live).toContain('loadMpegts')
  })

  it('.flv 直连 / 嗅探到 x-flv 都走 mpegts（MSE），unsupported 给人话', () => {
    // 显式 .flv 扩展名直连
    expect(live).toContain('isFlvUrl')
    expect(live).toContain('startMpegtsFlv(v, src)')
    // 无扩展名：经同源代理嗅探 Content-Type 再路由（直连 fetch 会被 CORS 拦）
    expect(live).toContain('sniffLiveType')
    expect(live).toContain("ct.includes('flv')")
    expect(live).toContain('FLV 直播流，当前内核不支持')
  })

  it('mpegts 实例跟随换台/卸载销毁（不拆会残留后台拉流）', () => {
    expect(live).toContain('mpegtsPlayer.value = null')
    const destroy = live.slice(live.indexOf('function destroyHls()'))
    expect(destroy).toContain('mp.detachMediaElement()')
    expect(destroy).toContain('mp.destroy()')
  })

  it('mpegts 错误同样判坏台并换线（与 hls fatal 同语义）', () => {
    const mpegts = live.slice(live.indexOf('async function startMpegtsFlv'))
    expect(mpegts).toContain('markBadAndAdvance')
  })
})
