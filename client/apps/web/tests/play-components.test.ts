import { describe, it, expect } from 'vitest'
import { mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import CastPanel from '../src/components/play/CastPanel.vue'
import CastRemote from '../src/components/play/CastRemote.vue'
import ImageListReader from '../src/components/play/ImageListReader.vue'
import ParseRequiredState from '../src/components/play/ParseRequiredState.vue'
import PlayErrorState from '../src/components/play/PlayErrorState.vue'
import type { CastDev } from '../src/composables/play/castState'

/**
 * 5 个新拆出来的播放组件在 views/playview.test.ts 里被 stub，真实 DOM 行为一直零覆盖。
 * 这里逐组件挂载：状态→DOM、按钮→emit 都走真身，补上拆分后的回归门禁。
 */

const DEVICE: CastDev = {
  name: '客厅电视',
  host: '192.168.1.20',
  location: 'http://192.168.1.20/desc.xml',
  controlUrl: 'http://192.168.1.20/ctrl',
  udn: 'uuid:tv-1',
  kind: 'meow',
}

describe('CastPanel 投屏面板', () => {
  it('搜索中文案与设备列表都按状态渲染，点设备 emit pick', async () => {
    const w = mount(CastPanel, {
      props: {
        searching: false, busy: false,
        groups: [{ kind: 'meow', title: '本机设备', items: [DEVICE] }],
        msg: '', anchored: false, panelStyle: {}, lastKey: 'uuid:tv-1',
      },
    })
    expect(w.get('[data-testid="play-cast-panel"]').text()).toContain('本机设备')
    expect(w.get('[data-testid="play-cast-device"]').text()).toContain('上次')
    await w.get('[data-testid="play-cast-device"]').trigger('click')
    expect(w.emitted('pick')?.[0]?.[0]).toEqual(DEVICE)
    await w.get('[data-testid="play-cast-close"]').trigger('click')
    expect(w.emitted('close')).toHaveLength(1)
    w.unmount()
  })
  it('searching=true 时只显示搜索中，不渲染设备', () => {
    const w = mount(CastPanel, {
      props: { searching: true, busy: false, groups: [], msg: '', anchored: true, panelStyle: {}, lastKey: '' },
    })
    expect(w.get('[data-testid="play-cast-searching"]').text()).toContain('正在搜索')
    expect(w.find('[data-testid="play-cast-device"]').exists()).toBe(false)
    w.unmount()
  })
})

describe('CastRemote 投屏遥控条', () => {
  function remote() {
    return mount(CastRemote, {
      props: {
        deviceName: '客厅电视', position: 125, duration: 300, state: 'playing',
        seekMax: 300, lost: false, stall: false, error: '',
      },
    })
  }
  it('播放中显示暂停，点击 emit toggle；拖动进度 emit seek', async () => {
    const w = remote()
    expect(w.get('[data-testid="play-cast-toggle"]').text()).toContain('暂停')
    await w.get('[data-testid="play-cast-toggle"]').trigger('click')
    expect(w.emitted('toggle')).toHaveLength(1)
    const input = w.get('[data-testid="play-cast-seek"]')
    expect(input.attributes('value')).toBe('125')
    await input.setValue('200')
    expect(w.emitted('seek')?.[0]?.[0]).toBe(200)
    w.unmount()
  })
  it('失联与停滞文案按状态出现，停止按钮 emit stop', async () => {
    const w = remote()
    await w.setProps({ lost: true })
    expect(w.get('[data-testid="play-cast-lost"]').text()).toContain('已断开')
    await w.setProps({ lost: false, stall: true })
    expect(w.get('[data-testid="play-cast-stall"]').text()).toContain('换一台电视')
    await w.get('[data-testid="play-cast-stop"]').trigger('click')
    expect(w.emitted('stop')).toHaveLength(1)
    w.unmount()
  })
})

describe('ImageListReader 图集阅读器', () => {
  const IMAGES = ['http://img.example/1.jpg', 'http://img.example/2.jpg']
  function reader() {
    return mount(ImageListReader, { props: { images: IMAGES, title: '示例图集' } })
  }
  it('上一张/下一张真的切图，边界按钮禁用', async () => {
    const w = reader()
    expect(w.get('[data-testid="play-image-prev"]').attributes('disabled')).toBeDefined()
    await w.get('[data-testid="play-image-next"]').trigger('click')
    expect(w.get('[data-testid="play-image-current"]').attributes('src')).toContain(encodeURIComponent('http://img.example/2.jpg'))
    expect(w.get('[data-testid="play-image-next"]').attributes('disabled')).toBeDefined()
    await w.get('[data-testid="play-image-prev"]').trigger('click')
    expect(w.get('[data-testid="play-image-current"]').attributes('src')).toContain(encodeURIComponent('http://img.example/1.jpg'))
    w.unmount()
  })
  it('换图片列表回到第一张（换片不能停在旧下标）', async () => {
    const w = reader()
    await w.get('[data-testid="play-image-next"]').trigger('click')
    await w.setProps({ images: ['http://img.example/a.jpg', 'http://img.example/b.jpg'] })
    await nextTick()
    expect(w.get('[data-testid="play-image-current"]').attributes('src')).toContain(encodeURIComponent('http://img.example/a.jpg'))
    w.unmount()
  })
})

describe('ParseRequiredState 解析器提示页', () => {
  it('多画质按钮 emit pickQuality，换线与返回各 emit 一次', async () => {
    const w = mount(ParseRequiredState, {
      props: {
        qualities: [{ name: '高清', url: 'http://media.example/hd' }, { name: '标清', url: 'http://media.example/sd' }],
        currentQuality: -1, canSwitchLine: true,
      },
    })
    const buttons = w.findAll('[data-testid="play-parse-qualities"] button')
    expect(buttons).toHaveLength(2)
    await buttons[1].trigger('click')
    expect(w.emitted('pickQuality')?.[0]?.[0]).toBe('http://media.example/sd')
    await w.get('[data-testid="play-parse-next-line"]').trigger('click')
    await w.get('[data-testid="play-parse-back"]').trigger('click')
    expect(w.emitted('nextLine')).toHaveLength(1)
    expect(w.emitted('back')).toHaveLength(1)
    w.unmount()
  })
  it('只有一条线路时不渲染换线按钮（不给死按钮）', () => {
    const w = mount(ParseRequiredState, { props: { qualities: [], currentQuality: -1, canSwitchLine: false } })
    expect(w.find('[data-testid="play-parse-next-line"]').exists()).toBe(false)
    expect(w.find('[data-testid="play-parse-back"]').exists()).toBe(true)
    w.unmount()
  })
})

describe('PlayErrorState 错误页', () => {
  function errorPage() {
    return mount(PlayErrorState, {
      props: {
        mainText: '播放失败', subText: '源站拒绝', showGuide: false, fetchError: false,
        lineAttempts: [{ name: '线路A', human: '403' }], allLinesFailed: true,
        diagnosis: null, explainText: '', explainBusy: false, nextLineName: '线路B',
      },
    })
  }
  it('错误文案、失败线路与出口按钮都按状态渲染', async () => {
    const w = errorPage()
    expect(w.get('[data-testid="play-error"]').text()).toContain('播放失败')
    expect(w.get('[data-testid="play-error-lines"]').text()).toContain('403')
    expect(w.get('[data-testid="play-error-next-line"]').text()).toContain('线路B')
    await w.get('[data-testid="play-error-next-line"]').trigger('click')
    await w.get('[data-testid="play-error-retry"]').trigger('click')
    await w.get('[data-testid="play-error-back"]').trigger('click')
    expect(w.emitted('nextLine')).toHaveLength(1)
    expect(w.emitted('retry')).toHaveLength(1)
    expect(w.emitted('back')).toHaveLength(1)
    w.unmount()
  })
  it('转码能力缺失时给出指南入口，点击 emit guide', async () => {
    const w = errorPage()
    await w.setProps({ showGuide: true })
    await w.get('[data-testid="play-error-guide"]').trigger('click')
    expect(w.emitted('guide')).toHaveLength(1)
    w.unmount()
  })
})
