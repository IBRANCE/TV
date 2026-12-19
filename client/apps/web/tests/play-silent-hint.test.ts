import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import SilentHintBar from '../src/components/play/SilentHintBar.vue'
import { stripHtmlComments } from './source-text'

/**
 * 「音频零解码」提示条的回归门禁（2026-12-17 三期自查）。
 *
 * 状态一直在（composables/play/audioRoute.ts 的 silentHint / silentHintTranscode /
 * useTranscodeFromHint），但 PlayView 模板**从来没有渲染点** —— 用户零音频时
 * 既看不到原因、也点不到「转码播放」，而 native-hint 分支还专门把
 * silentHintTranscode 置真等这个按钮。两件事必须一起锁：
 *   1. 组件本身（文案 / 按钮显隐 / 两个 emit）；
 *   2. PlayView `#overlay` 里的接线（否则渲染点会再次静默丢失，且 sfc-template
 *      与挂载冒烟都测不出来 —— 同 playview-overlay-order.test.ts 的教训）。
 */

function mountBar(props: Record<string, unknown> = {}) {
  return mount(SilentHintBar, {
    props: { text: '该文件音轨（AC3）网页解不了，建议转码播放或换线路', ...props },
  })
}

describe('SilentHintBar 组件行为', () => {
  it('有文本时渲染提示条与文案（testid 用 play-silent-hint）', () => {
    const w = mountBar()
    const bar = w.get('[data-testid="play-silent-hint"]')
    expect(bar.text()).toContain('音轨（AC3）网页解不了')
    // 没请求转码时不能出现「转码播放」：那是点了没反应的死按钮
    expect(w.find('[data-testid="play-silent-hint-transcode"]').exists()).toBe(false)
    w.unmount()
  })

  it('showTranscode=true 才出现「转码播放」按钮，点击 emit transcode', async () => {
    const w = mountBar({ showTranscode: true })
    const btn = w.get('[data-testid="play-silent-hint-transcode"]')
    expect(btn.text()).toContain('转码播放')
    await btn.trigger('click')
    expect(w.emitted('transcode')).toHaveLength(1)
    w.unmount()
  })

  it('关闭按钮 emit close', async () => {
    const w = mountBar()
    await w.get('[data-testid="play-silent-hint-close"]').trigger('click')
    expect(w.emitted('close')).toHaveLength(1)
    w.unmount()
  })
})

// ★ 先剥注释：渲染点被换成同名 HTML 注释时，toContain/indexOf 不能再算数（P0 假绿）。
const PLAY = stripHtmlComments(
  readFileSync(join(__dirname, '..', 'src', 'views', 'PlayView.vue'), 'utf8'),
)

/** 只取 `#overlay` 插槽内容：渲染点必须在播放器子树里（真全屏只渲染其后代） */
function overlayBlock(): string {
  const start = PLAY.indexOf('<template #overlay>')
  expect(start, 'PlayView.vue 里找不到 <template #overlay>').toBeGreaterThan(-1)
  const end = PLAY.indexOf('</template>', start)
  expect(end, 'overlay 模板没有闭合').toBeGreaterThan(start)
  return PLAY.slice(start, end)
}

describe('PlayView 里的提示条渲染点（防再次静默丢失）', () => {
  it('#overlay 内挂了 SilentHintBar，绑定 silentHint 与转码入口', () => {
    const block = overlayBlock()
    const at = block.indexOf('<SilentHintBar')
    expect(at, 'overlay 里没有 <SilentHintBar>（提示条又会变成只有状态、没有渲染点）').toBeGreaterThan(-1)
    const tag = block.slice(at, block.indexOf('/>', at) + 2)
    // v-if 挪到纵向栈的外层 div（底部三层提示分槽定位），仍受 silentHint 驱动
    expect(block.slice(Math.max(0, at - 400), at)).toContain('v-if="silentHint"')
    expect(tag).toContain(':text="silentHint"')
    expect(tag).toContain(':show-transcode="silentHintTranscode"')
    expect(tag).toContain('@transcode="useTranscodeFromHint"')
    expect(tag).toContain('@close="clearSilentHint"')
  })

  it('无 src 时还有页面级提示条与返回按钮，避免起播前拦截只剩黑屏', () => {
    expect(PLAY).toContain('v-if="!src && (silentHint || cacheHint)"')
    expect(PLAY).toContain('data-testid="play-precheck-back"')
    // 页面级与 overlay 各一个渲染点：播放器不存在时也能看见提示
    expect(PLAY.split('<SilentHintBar').length - 1).toBe(2)
  })

  it('提示条状态与两个动作确实从音频路由域解构出来（不是模板里的野名字）', () => {
    expect(PLAY).toContain("import SilentHintBar from '@/components/play/SilentHintBar.vue'")
    const at = PLAY.indexOf('} = audioRoute')
    expect(at).toBeGreaterThan(-1)
    const block = PLAY.slice(PLAY.lastIndexOf('const {', at), at)
    for (const name of ['silentHint', 'silentHintTranscode', 'useTranscodeFromHint', 'clearSilentHint']) {
      expect(block, `缺少 ${name} 的解构`).toContain(name)
    }
  })
})
