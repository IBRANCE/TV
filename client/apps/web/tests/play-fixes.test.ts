import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { stripHtmlComments } from './source-text'

/**
 * 播放 P1/P2 修复的回归门禁：竞态守卫、提示可达性、跨集状态重置。
 * 只断言结构性事实，避免把 2100 行页面再挂一遍。
 */
const WEB = join(__dirname, '..')
const read = (rel: string) => stripHtmlComments(readFileSync(join(WEB, rel), 'utf8'))

const PLAY = read('src/views/PlayView.vue')
const EVENTS = read('src/composables/play/playerEvents.ts')
const AUDIO = read('src/composables/play/audioRoute.ts')
const TX = read('src/composables/play/transcode.ts')

describe('起播前拦截：无 src 也要有可见反馈', () => {
  it('页面级提示条 + 返回按钮存在，且与 overlay 的渲染点各一份', () => {
    expect(PLAY).toContain('v-if="!src && (silentHint || cacheHint)"')
    expect(PLAY).toContain('data-testid="play-precheck-back"')
    expect(PLAY.split('<SilentHintBar').length - 1).toBe(2)
  })
  it('下载失败提示 cacheHint 真的接到页面渲染', () => {
    expect(PLAY).toContain('cacheHint,')
    expect(PLAY).toContain('<PlayToastBar v-if="cacheHint" :text="cacheHint" />')
  })
  it('silent / toast / countdown / busy / resume 分槽，不再共用 bottom-28', () => {
    expect(PLAY).toContain('bottom-32')
    expect(PLAY).toContain('bottom-20')
    expect(PLAY).toContain('bottom-[11rem]')
    expect(PLAY).toContain('bottom-[15rem]')
    expect(PLAY).toContain('bottom-[19rem]')
    expect(PLAY).not.toContain('bottom-28')
  })
})

describe('异步回包与状态重置', () => {
  it('403 换新地址带 epoch/rawId 守卫，且换集能抢过旧请求', () => {
    expect(EVENTS).toContain('let staleEpoch = 0')
    expect(EVENTS).toContain('if (myEpoch !== staleEpoch || rawId.value !== myRawId || flag.value !== myFlag) return')
    expect(EVENTS).toContain('if (myEpoch === staleEpoch) tx.staleBusy = false')
  })
  it('离页清掉排队重试的 15 秒定时器', () => {
    expect(PLAY).toContain('cancelBusyQueue()')
    expect(PLAY).toContain('tx.busyTimer = undefined')
  })
  it('直播 FLV 回落跨集/跨线重置，load 也主动清一次', () => {
    expect(TX).toContain('function resetFlvFallback()')
    expect(TX).toContain("flvFallbackSrc.value = ''")
    expect(PLAY).toContain('resetFlvFallback()')
  })
  it('.strm 提示条转码按外部地址走，不按片库文件走', () => {
    expect(AUDIO).toContain('void tryTranscode(libraryStrmUrl.value)')
  })
})

describe('playError 下沉', () => {
  it('实现落在 utils，composables 不再反向 import components', () => {
    const utils = read('src/utils/playError.ts')
    expect(utils).toContain('export function parseHlsError')
    expect(EVENTS).toContain("from '@/utils/playError'")
    expect(EVENTS).not.toContain("from '@/components/player/playError'")
  })
})
