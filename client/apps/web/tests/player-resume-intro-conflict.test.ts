import { beforeEach, describe, expect, it } from 'vitest'
import { defineComponent, nextTick, ref } from 'vue'
import { mount } from '@vue/test-utils'
import VideoPlayer from '../src/components/player/VideoPlayer.vue'
import { __resetPrefsCache, savePrefs } from '../src/stores/prefs'

/**
 * 片头标记 + 历史续播的冲突（2026-12-09 用户实报）。
 *
 * 复现：设了片头标记 → 从历史页进入播放几分钟退出 → 再进去丢进度，
 * 从片头标记开始；关闭片头跳过则正常。
 *
 * 根因：续播链路是 loadedmetadata → emit('loaded') → 父组件 applyResume →
 * seekTo(历史位置) → posReady=true。inIntro 用 `currentTime.value < 片头秒`
 * 判定，而 seekTo 只写 `<video>.currentTime`、不写响应式 ref，ref 仍是 0 →
 * posReady 置真那一刻 inIntro 误判为"在片头区间" → 立即跳/倒计时到点跳，
 * 把刚续播到的位置拉回片头结束点。
 */
function mountPlayer(props: Record<string, unknown> = {}) {
  return mount(VideoPlayer, {
    props: { src: '', ...props },
    attachTo: document.body,
  })
}

function fakeMedia(wrapper: ReturnType<typeof mountPlayer>, duration = 2400) {
  const v = wrapper.find('video').element as HTMLVideoElement
  Object.defineProperty(v, 'duration', { value: duration, configurable: true })
  Object.defineProperty(v, 'paused', { value: true, configurable: true, writable: true })
  Object.defineProperty(v, 'buffered', {
    value: { length: 0, end: () => 0 },
    configurable: true,
  })
  v.load = () => {}
  return v
}

/** 模拟 PlayView：收到 loaded 就按历史进度续播 */
function mountWithResume(resumeAt: number, props: Record<string, unknown> = {}) {
  const player = ref<InstanceType<typeof VideoPlayer> | null>(null)
  const Parent = defineComponent({
    components: { VideoPlayer },
    setup() {
      return { player }
    },
    template: `<VideoPlayer ref="player" src="" v-bind="props" @loaded="onLoaded" />`,
    data() {
      return { props }
    },
    methods: {
      onLoaded() {
        ;(this.player as unknown as { seekTo: (s: number) => void } | null)?.seekTo(resumeAt)
      },
    },
  })
  const w = mount(Parent, { attachTo: document.body })
  return { w, player }
}

beforeEach(() => {
  __resetPrefsCache()
  localStorage.clear()
  document.documentElement.removeAttribute('data-tv')
  window.__meowTvKeyOwner = false
})

describe('片头标记不覆盖历史续播位置', () => {
  it('续播到 10 分钟后，立即跳片头（skipCountdown=0）不应把位置拉回片头结束点', async () => {
    // 立即跳档：最严格的复现条件（倒计时 5s 会掩盖问题，但慢源下同样会跳）
    savePrefs({ skipCountdown: 0, skipIntro: 0 })
    const { w } = mountWithResume(600, { spiderIntro: 90 })
    const v = fakeMedia(w, 2400)

    v.dispatchEvent(new Event('loadedmetadata'))
    await nextTick()
    await new Promise((r) => setTimeout(r, 50))
    await nextTick()

    // 续播点 600 必须保留；被片头跳过覆盖时会是 90
    expect(Math.round(v.currentTime)).toBe(600)
    w.unmount()
  })

  it('seekTo 之后 currentTime ref 同步更新（inIntro 不再读旧值 0）', async () => {
    savePrefs({ skipCountdown: 0, skipIntro: 0 })
    const { w, player } = mountWithResume(0, { spiderIntro: 90 })
    const v = fakeMedia(w, 2400)
    v.dispatchEvent(new Event('loadedmetadata'))
    await nextTick()
    ;(player.value as unknown as { seekTo: (s: number) => void }).seekTo(600)
    await nextTick()
    // 若 ref 未同步，player 上的 inIntro 仍为真，下一个 tick 会跳回 90
    await new Promise((r) => setTimeout(r, 50))
    expect(Math.round(v.currentTime)).toBe(600)
    w.unmount()
  })

  it('续播点本身落在片头区间内时仍允许跳过（不误伤正常语义）', async () => {
    savePrefs({ skipCountdown: 0, skipIntro: 0 })
    const { w } = mountWithResume(30, { spiderIntro: 90 })
    const v = fakeMedia(w, 2400)
    v.dispatchEvent(new Event('loadedmetadata'))
    await nextTick()
    await new Promise((r) => setTimeout(r, 50))
    // 30 < 90：确实在片头里，跳过到 90 是预期行为
    expect(Math.round(v.currentTime)).toBe(90)
    w.unmount()
  })
})
