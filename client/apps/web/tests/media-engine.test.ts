import { afterEach, describe, expect, it } from 'vitest'
import { mseSeekSupported } from '../src/compat/mediaEngine'

/**
 * 内核能力判据（2026-12-19：桌面壳已在 lib.rs 的 prefer_openh264_decoder()
 * 里把 openh264dec 排到有缺陷的 avdec_h264 之前，MSE 定位恢复）。
 *
 * 这里只测判据本身：两种壳都允许定位。真正的 seek 行为由最小复现脚本覆盖，
 * 位置见 tmp/2026-12-19-webkit-kernel-research/。
 */
function setShell(shell: 'web' | 'tauri') {
  document.documentElement.dataset.shell = shell
}

describe('MSE 定位能力判据', () => {
  afterEach(() => {
    delete document.documentElement.dataset.shell
  })

  it('浏览器（开发态）：MSE 定位照常', () => {
    setShell('web')
    expect(mseSeekSupported()).toBe(true)
  })

  it('桌面壳（已换 OpenH264 解码器）：MSE 定位照常', () => {
    setShell('tauri')
    expect(mseSeekSupported()).toBe(true)
  })

  it('没有 data-shell 时按非桌面壳处理，不读 UA', () => {
    delete document.documentElement.dataset.shell
    expect(mseSeekSupported()).toBe(true)
  })
})
