import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import VideoPlayer from '../src/components/player/VideoPlayer.vue'
import { __resetPrefsCache, savePrefs } from '../src/stores/prefs'

/**
 * TV 切集后音量掉到最小（2026-12-10 用户实报）。
 *
 * 真机路径：TV 有系统音量桥时，系统音量与元素音量是**相乘**的，
 * 元素音量必须固定 1。切集走 setupSource → 恢复音量时把 `volume.value`
 * （TV 上跟的是系统音量百分比，如 40%）写进元素 → 实际响度 40%×40%=16%，
 * 听感就是"切集后音量变成最小"；按音量键/静音恢复走 applySystemVolume
 * 把元素音量拉回 1 → 又"恢复成切集前的音量"。
 *
 * 锁三处恢复点：setupSource（切集/换线）、onLoaded（metadata）、挂载。
 */
function mountPlayer(props: Record<string, unknown> = {}) {
  return mount(VideoPlayer, { props: { src: '', ...props }, attachTo: document.body })
}

function fakeMedia(wrapper: ReturnType<typeof mountPlayer>, duration = 2400) {
  const v = wrapper.find('video').element as HTMLVideoElement
  Object.defineProperty(v, 'duration', { value: duration, configurable: true })
  Object.defineProperty(v, 'paused', { value: true, configurable: true, writable: true })
  Object.defineProperty(v, 'buffered', { value: { length: 0, end: () => 0 }, configurable: true })
  v.load = () => {}
  return v
}

let sysVol = 40

beforeEach(() => {
  __resetPrefsCache()
  localStorage.clear()
  document.documentElement.removeAttribute('data-tv')
  ;(window as any).__meowTvKeyOwner = false
  sysVol = 40
  ;(window as unknown as { meowTv?: unknown }).meowTv = {
    getVolume: () => sysVol,
    setVolume: (v: number) => {
      sysVol = v
      return true
    },
  }
})

afterEach(() => {
  delete (window as unknown as { meowTv?: unknown }).meowTv
  delete (window as unknown as { __meowVolumeChanged?: unknown }).__meowVolumeChanged
})

describe('TV 切集音量不塌陷', () => {
  it('有系统音量桥时元素音量固定 1（挂载即生效，不是系统音量的 40%）', async () => {
    const w = mountPlayer({ src: 'http://example.test/ep1.m3u8' })
    const v = fakeMedia(w)
    await nextTick()
    expect(v.volume).toBe(1)
    expect(v.muted).toBe(false)
    w.unmount()
  })

  it('切集（换 src）后元素音量仍是 1，不会被写成系统音量百分比', async () => {
    const w = mountPlayer({ src: 'http://example.test/ep1.m3u8' })
    const v = fakeMedia(w)
    await nextTick()
    await w.setProps({ src: 'http://example.test/ep2.m3u8' })
    await nextTick()
    // 关键：0.4 会让 40% 的系统音量再乘一次 → 16%，听感"掉到最小"
    expect(v.volume).toBe(1)
    expect(v.muted).toBe(false)
    w.unmount()
  })

  it('metadata 到达后的恢复点同样不写 0.4', async () => {
    const w = mountPlayer({ src: 'http://example.test/ep1.m3u8' })
    const v = fakeMedia(w)
    v.dispatchEvent(new Event('loadedmetadata'))
    await nextTick()
    expect(v.volume).toBe(1)
    w.unmount()
  })


  it('没有系统音量桥（PC/Web）时仍按偏好写元素音量', async () => {
    delete (window as unknown as { meowTv?: unknown }).meowTv
    savePrefs({ volume: 0.3, muted: false })
    const w = mountPlayer({ src: 'http://example.test/ep1.m3u8' })
    const v = fakeMedia(w)
    await nextTick()
    expect(v.volume).toBeCloseTo(0.3, 5)
    w.unmount()
  })



  })

describe('直播页音量：与点播分开 + 底栏控件', () => {
  const LIVE = readFileSync(
    join(__dirname, '..', 'src', 'views', 'LiveView.vue'),
    'utf8',
  )

  it('换台恢复音量走 applyElementVolume', () => {
    const at = LIVE.indexOf('恢复用户音量')
    expect(at).toBeGreaterThan(-1)
    const body = LIVE.slice(at, at + 700)
    expect(body).toContain('applyElementVolume(v)')
    expect(body).not.toContain('v.volume = Math.max(0, Math.min(1, p.volume))')
  })

  it('直播音量用 liveVolume/liveMuted，不再读点播的 volume/muted', () => {
    expect(LIVE).toContain('getPrefs().liveVolume')
    expect(LIVE).toContain('getPrefs().liveMuted')
    expect(LIVE).toContain('savePrefs({ liveVolume: volume.value, liveMuted: muted.value }')
    expect(LIVE).not.toContain('getPrefs().volume')
    expect(LIVE).not.toContain('getPrefs().muted')
    expect(LIVE).not.toContain('savePrefs({ volume: v.volume, muted: v.muted }')
  })

  it('直播底栏有可见的音量条和静音按钮（真实交互）', () => {
    expect(LIVE).toContain('onLiveVolumeInput')
    expect(LIVE).toContain('toggleVolumeMute')
    expect(LIVE).toContain('@input="onLiveVolumeInput"')
    expect(LIVE).toContain('@click.stop="toggleVolumeMute"')
    expect(LIVE).toContain('aria-label="音量"')
  })
})
