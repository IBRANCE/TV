// 护栏（playview 拆分时自查发现）：投屏 overlay 搬移曾把夹在遥控条与面板之间的
// 连播倒计时浮层整块删掉，而 sfc-template/挂载冒烟都测不出来——没有测试覆盖顺序。
// 这里锁住 #overlay 内三层浮层的相对顺序：遥控条 → 倒计时 → 投屏面板。
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'
import { stripHtmlComments } from './source-text'

const SRC = join(__dirname, '..', 'src')

function overlayBlock(): string {
  // ★ 先剥注释再找节点：注释里写着同样名字也能骗过 indexOf（P0 假绿）。
  const src = stripHtmlComments(readFileSync(join(SRC, 'views', 'PlayView.vue'), 'utf8'))
  const start = src.indexOf('<template #overlay>')
  expect(start, 'PlayView.vue 里找不到 <template #overlay>').toBeGreaterThan(-1)
  const end = src.indexOf('</template>', start)
  expect(end, 'overlay 模板没有闭合').toBeGreaterThan(start)
  return src.slice(start, end)
}

describe('PlayView 投屏 overlay 浮层顺序', () => {
  it('遥控条、连播倒计时、投屏面板三层都在且顺序不变', () => {
    const block = overlayBlock()
    const remote = block.indexOf('<CastRemote')
    const countdown = block.indexOf('<EpisodeCountdown')
    const panel = block.indexOf('<CastPanel')
    expect(remote, '缺少 CastRemote 遥控条').toBeGreaterThan(-1)
    expect(countdown, '缺少 EpisodeCountdown 连播倒计时（拆分时曾整块丢失）').toBeGreaterThan(-1)
    expect(panel, '缺少 CastPanel 投屏面板').toBeGreaterThan(-1)
    expect(remote, '遥控条必须在倒计时之前').toBeLessThan(countdown)
    expect(countdown, '倒计时必须在投屏面板之前（夹在两者之间是原始布局）').toBeLessThan(panel)
  })
})
