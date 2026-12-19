import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import PlayToastBar from '../src/components/play/PlayToastBar.vue'
import { stripHtmlComments } from './source-text'

/**
 * 播放页轻提示的回归门禁（2026-12-17 四期自查）。
 *
 * 状态早就在写、页面零渲染：PlayView.load()/showLineHint()/onDownshift 写 lineHint，
 * transcode.ts 写 transcodeHint，但三期搬移把转码提示的返回出口也一起丢了，
 * 模板里更是没有渲染点。两件事必须一起锁：
 *   1. 组件本身（文案 / action 按钮显隐 / 两个 emit）；
 *   2. PlayView `#overlay` 里的两个渲染点与 transcode 域的出口（否则会再次静默丢失，
 *      sfc-template 与挂载冒烟都测不出来 —— 同 play-silent-hint.test.ts 的教训）。
 */

function mountBar(props: Record<string, unknown> = {}) {
  return mount(PlayToastBar, {
    props: { text: '线路「A」不可用，已切到「B」', ...props },
  })
}

describe('PlayToastBar 组件行为', () => {
  it('有文本时渲染提示条与文案（testid 用 play-toast）', () => {
    const w = mountBar()
    expect(w.get('[data-testid="play-toast"]').text()).toContain('已切到「B」')
    // 纯文本提示有自己的定时消失，不渲染按钮：按钮只会白占位置
    expect(w.findAll('button')).toHaveLength(0)
    w.unmount()
  })

  it('actionText 才出现动作按钮，点击 emit action', async () => {
    const w = mountBar({ actionText: '查看' })
    const btn = w.get('[data-testid="play-toast-action"]')
    expect(btn.text()).toContain('查看')
    await btn.trigger('click')
    expect(w.emitted('action')).toHaveLength(1)
    w.unmount()
  })

  it('关闭按钮 emit close（只有可操作 toast 才出现）', async () => {
    const w = mountBar({ actionText: '查看' })
    await w.get('[data-testid="play-toast-close"]').trigger('click')
    expect(w.emitted('close')).toHaveLength(1)
    w.unmount()
  })

  it('无 actionText 时连关闭按钮都不渲染（纯文本 toast）', () => {
    const w = mountBar()
    expect(w.find('[data-testid="play-toast-action"]').exists()).toBe(false)
    expect(w.find('[data-testid="play-toast-close"]').exists()).toBe(false)
    w.unmount()
  })
})

const WEB = join(__dirname, '..')
// ★ 两个源码断言前都先剥注释：注释里写 showTranscodeHint 同样能让 toContain 变绿，
//   而真实实现已经丢了（P0 假绿，rv-tests 实测）。
const PLAY = stripHtmlComments(readFileSync(join(WEB, 'src', 'views', 'PlayView.vue'), 'utf8'))
const TRANSCODE = stripHtmlComments(
  readFileSync(join(WEB, 'src', 'composables', 'play', 'transcode.ts'), 'utf8'),
)

/** 只取 `#overlay` 插槽内容：渲染点必须在播放器子树里（真全屏只渲染其后代） */
function overlayBlock(): string {
  const start = PLAY.indexOf('<template #overlay>')
  expect(start, 'PlayView.vue 里找不到 <template #overlay>').toBeGreaterThan(-1)
  const end = PLAY.indexOf('</template>', start)
  expect(end, 'overlay 模板没有闭合').toBeGreaterThan(start)
  return PLAY.slice(start, end)
}

describe('PlayView 里的轻提示渲染点（防再次静默丢失）', () => {
  it('#overlay 内挂了三个 PlayToastBar，分别绑定 lineHint / transcodeHint / mpvNotice', () => {
    const block = overlayBlock()
    const tags = [...block.matchAll(/<PlayToastBar[\s\S]*?\/>/g)].map((m) => m[0])
    expect(tags, 'overlay 里应有 lineHint、transcodeHint、mpvNotice 三个渲染点').toHaveLength(3)
    expect(tags.some((t) => t.includes('v-if="lineHint"') && t.includes(':text="lineHint"'))).toBe(true)
    expect(tags.some((t) => t.includes('v-if="transcodeHint"') && t.includes(':text="transcodeHint"'))).toBe(true)
    expect(tags.some((t) => t.includes('v-if="mpvNotice"') && t.includes(':text="mpvNotice"'))).toBe(true)
  })

  it('组件 import 与状态解构都在（不是模板里的野名字）', () => {
    expect(PLAY).toContain("import PlayToastBar from '@/components/play/PlayToastBar.vue'")
    const at = PLAY.indexOf('} = transcode')
    expect(at).toBeGreaterThan(-1)
    const block = PLAY.slice(PLAY.lastIndexOf('const {', at), at)
    expect(block).toContain('transcodeHint')
    expect(block).toContain('clearTranscodeHint')
  })
})

describe('transcodeHint 的返回出口与计时器', () => {
  it('useTranscode() 返回对象包含 transcodeHint 与清理函数（三期丢过出口）', () => {
    const at = TRANSCODE.lastIndexOf('return {')
    expect(at).toBeGreaterThan(-1)
    const ret = TRANSCODE.slice(at)
    expect(ret).toContain('transcodeHint')
    expect(ret).toContain('clearTranscodeHint')
  })

  it('transcodeHint 用自己的计时器，不再抢 lineHint 的 tx.lineHintTimer', () => {
    expect(TRANSCODE).not.toContain('clearTimeout(tx.lineHintTimer)')
    expect(TRANSCODE).toContain('clearTimeout(transcodeHintTimer)')
    expect(TRANSCODE).toContain('function showTranscodeHint')
  })
})
