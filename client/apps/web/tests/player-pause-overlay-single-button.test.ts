import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import VideoPlayer from '../src/components/player/VideoPlayer.vue'

/**
 * 暂停浮层只能有**一个**播放按钮（2026-12-18 实机）。
 *
 * 现象：暂停后画面中央出现两个一模一样的圆形播放键（一个 aria-hidden 的
 * 装饰 div + 一个真 button 叠在同一点），用户只看到重复按钮，点下去只有
 * 一个是有效的。
 *
 * 判据三条：
 *   1. 浮层里 aria-label 为 播放/暂停 的按钮只有一个（底栏那颗不算）；
 *   2. 浮层里播放三角图标也只有一个（装饰 div 删干净了）；
 *   3. 那个按钮 tabindex="-1"：TV 的方向键留给进度，别被它抢焦点。
 */

function mountPlayer() {
  return mount(VideoPlayer, { props: { src: '', autoPlay: false }, attachTo: document.body })
}

function fakeMedia(wrapper: ReturnType<typeof mountPlayer>, duration = 600) {
  const v = wrapper.find('video').element as HTMLVideoElement
  Object.defineProperty(v, 'duration', { value: duration, configurable: true })
  Object.defineProperty(v, 'paused', { value: true, configurable: true, writable: true })
  Object.defineProperty(v, 'buffered', { value: { length: 0, end: () => 0 }, configurable: true })
  return v
}

describe('暂停浮层只有一个播放按钮', () => {
  it('浮层里 aria-label 为 播放/暂停 的按钮只有一个，且退出 TV 焦点候选集', async () => {
    const w = mountPlayer()
    const v = fakeMedia(w)
    v.dispatchEvent(new Event('loadedmetadata'))
    v.currentTime = 30
    v.dispatchEvent(new Event('timeupdate'))
    await w.vm.$nextTick()

    const overlay = w.find('[data-overlay="pause"]')
    expect(overlay.exists()).toBe(true)
    // 浮层确实显示了（时间显示是浮层的一部分）
    expect(overlay.text()).toContain('0:30 / 10:00')

    const playButtons = overlay.findAll('button').filter((b) => {
      const label = b.attributes('aria-label')
      return label === '播放' || label === '暂停'
    })
    expect(playButtons).toHaveLength(1)
    expect(playButtons[0].attributes('tabindex')).toBe('-1')
    w.unmount()
  })

  it('播放三角图标只有一个（没有 aria-hidden 的装饰副本）', async () => {
    const w = mountPlayer()
    const v = fakeMedia(w)
    v.dispatchEvent(new Event('loadedmetadata'))
    await w.vm.$nextTick()
    const overlay = w.find('[data-overlay="pause"]')
    const triangles = overlay.findAll('svg path').filter((p) => p.attributes('d') === 'M8 5v14l11-7z')
    expect(triangles).toHaveLength(1)
    w.unmount()
  })
})
