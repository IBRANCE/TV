import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'
import {
  absoluteMediaUrl,
  chooseMpvUrl,
  headerObject,
  mpvAvailable,
  mpvErrorMessage,
} from '@/api/mpv'

describe('absoluteMediaUrl：播放页地址 → mpv 能打开的绝对地址', () => {
  it('http(s) 原样保留（含查询串）', () => {
    expect(absoluteMediaUrl('https://cdn.example/a.m3u8?token=1', '')).toBe(
      'https://cdn.example/a.m3u8?token=1',
    )
    expect(absoluteMediaUrl('HTTP://cdn.example/a.mp4', '')).toBe('HTTP://cdn.example/a.mp4')
  })

  it('自家 /api 相对地址用后端基地址补全（桌面端端口是协商出来的）', () => {
    expect(absoluteMediaUrl('/api/cache/x/index.m3u8', 'http://127.0.0.1:9980/')).toBe(
      'http://127.0.0.1:9980/api/cache/x/index.m3u8',
    )
  })

  it('没有后端基地址时拒绝相对地址，不把 /api 当文件路径交给 mpv', () => {
    expect(absoluteMediaUrl('/api/cache/x.m3u8', '')).toBe('')
  })

  it('非 http(s) 一律拒绝（rtmp/file/加密串）', () => {
    expect(absoluteMediaUrl('rtmp://x/live', 'http://127.0.0.1:9979')).toBe('')
    expect(absoluteMediaUrl('file:///etc/passwd', '')).toBe('')
    expect(absoluteMediaUrl('Ksvideo-abc', '')).toBe('')
    expect(absoluteMediaUrl('', '')).toBe('')
  })
})

describe('chooseMpvUrl：源站直链优先，其余回落网页当前地址', () => {
  it('源站 http(s) 直链直接交给 mpv（header 由 mpv 自己带，不挤代理槽）', () => {
    expect(
      chooseMpvUrl(
        'https://cdn.example/movie/index.m3u8?token=1',
        'http://127.0.0.1:9979/api/proxy/stream?url=x',
        'http://127.0.0.1:9979',
      ),
    ).toBe('https://cdn.example/movie/index.m3u8?token=1')
  })

  it('加密源 proxy://、相对 /api、空 url 都回落 src', () => {
    expect(
      chooseMpvUrl('proxy://do=bili', '/api/transcode/x/index.m3u8', 'http://127.0.0.1:9980'),
    ).toBe('http://127.0.0.1:9980/api/transcode/x/index.m3u8')
    expect(
      chooseMpvUrl('proxy://do=bili', 'http://127.0.0.1:9979/proxy/bili.mpd', ''),
    ).toBe('http://127.0.0.1:9979/proxy/bili.mpd')
    expect(chooseMpvUrl('', '', '')).toBe('')
  })
})

describe('headerObject：play.header 的三种真实形状', () => {
  it('对象只保留非空字符串值', () => {
    expect(
      headerObject({ Referer: 'https://a.example/', 'User-Agent': 'UA/1', Empty: '', N: 1 as unknown as string }),
    ).toEqual({ Referer: 'https://a.example/', 'User-Agent': 'UA/1' })
  })

  it('JSON 字符串按后端透传的形状解析', () => {
    expect(headerObject('{"Referer":"https://b.example/","Cookie":"a=1"}')).toEqual({
      Referer: 'https://b.example/',
      Cookie: 'a=1',
    })
  })

  it('原型键不落进返回对象（源站 JSON 不可信）', () => {
    const h = headerObject('{"__proto__":"polluted","constructor":"x","Referer":"https://d.example/"}')
    expect(h).toEqual({ Referer: 'https://d.example/' })
    expect(({} as { polluted?: unknown }).polluted).toBeUndefined()
  })

  it('坏 JSON 当没有头，不影响打开 mpv', () => {
    expect(headerObject('{not json')).toEqual({})
    expect(headerObject('null')).toEqual({})
    expect(headerObject('[]')).toEqual({})
    expect(headerObject('')).toEqual({})
  })

  it('少数源给的 Key: value 行文本也收下（Rust 侧再校验一遍）', () => {
    expect(headerObject('Referer: https://c.example/\r\nUser-Agent: UA/2')).toEqual({
      Referer: 'https://c.example/',
      'User-Agent': 'UA/2',
    })
  })
})

describe('mpvErrorMessage：把 Tauri 的字符串拒绝变成可读原因', () => {
  it('字符串原样返回', () => {
    expect(mpvErrorMessage('未找到 mpv')).toBe('未找到 mpv')
  })

  it('Error / 带 message 的对象取 message', () => {
    expect(mpvErrorMessage(new Error('启动失败'))).toBe('启动失败')
    expect(mpvErrorMessage({ message: 'IPC 超时' })).toBe('IPC 超时')
  })

  it('无法识别时给兜底文案', () => {
    expect(mpvErrorMessage(undefined)).toBe('未知错误')
    expect(mpvErrorMessage({})).toBe('未知错误')
  })
})

describe('mpvAvailable：Web 端不抛错', () => {
  it('非桌面端直接返回不可用，调用方据此隐藏入口', async () => {
    const a = await mpvAvailable()
    expect(a.available).toBe(false)
    expect(a.reason).toBeTruthy()
  })
})
describe('播放页接线：入口只在桌面端可用时出现', () => {
  const WEB = join(__dirname, '..')
  const PLAYER = readFileSync(join(WEB, 'src/components/player/VideoPlayer.vue'), 'utf8')
  const PLAY = readFileSync(join(WEB, 'src/views/PlayView.vue'), 'utf8')

  it('播放器「更多」菜单里有原画（mpv）入口，且由 mpvAvailable 控制', () => {
    expect(PLAYER).toContain('mpvAvailable?: boolean')
    expect(PLAYER).toContain('原画（mpv）')
    const at = PLAYER.indexOf("$emit('mpv', getTime())")
    expect(at).toBeGreaterThan(-1)
    const before = PLAYER.slice(Math.max(0, at - 300), at)
    expect(before).toContain('v-if="mpvAvailable"')
  })

  it('PlayView 传入可播地址判断并处理 mpv 事件', () => {
    expect(PLAY).toContain(':mpv-available="canMpv"')
    expect(PLAY).toContain('@mpv="openMpv"')
    expect(PLAY).toContain('mpvOpen({ url, headers: headerObject(play.value?.header), startSeconds: start })')
    expect(PLAY).toContain('player.value?.pauseSilent()')
  })
})
