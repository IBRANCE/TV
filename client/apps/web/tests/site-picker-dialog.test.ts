import { beforeEach, describe, it, expect } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import SitePickerDialog from '../src/components/common/SitePickerDialog.vue'
import {
  SITE_PICKER_PAGE_SIZE,
  sitePickerMove,
  sitePickerPageCount,
  sitePickerPageOfIndex,
  sitePickerPageSlice,
} from '../src/utils/sitePickerPage'
import {
  filterSitesByQuery,
  isSitePickerSort,
  sitePickerTermMatch,
  sortSites,
} from '../src/utils/sitePickerFilter'
import type { Site } from '../src/api/types'

/**
 * 站点选择弹窗（2026-12-16）：6 列 × 6 行 = 36 张/页。
 * 锁住：215 → 6 页（末页 35）、打开落当前源页、翻页、选源 emit、
 * 隐私源入口不丢。
 */
function site(i: number): Site {
  return { key: `s${i}`, name: `源${i}`, api: `csp_s${i}` }
}
const LIST: Site[] = Array.from({ length: 215 }, (_, i) => site(i))

// 排序 / 最近使用会写 localStorage，单测之间隔离；不打别的用例的键
beforeEach(() => {
  localStorage.removeItem('meow.sitePicker.sort')
  localStorage.removeItem('meow.sitePicker.recent')
})

describe('sitePickerPage 纯函数', () => {
  it('215 个 → 6 页；前 5 页 36 个、末页 35 个', () => {
    expect(SITE_PICKER_PAGE_SIZE).toBe(36)
    expect(sitePickerPageCount(215)).toBe(6)
    expect(sitePickerPageSlice(LIST, 0).length).toBe(36)
    expect(sitePickerPageSlice(LIST, 4).length).toBe(36)
    expect(sitePickerPageSlice(LIST, 5).length).toBe(35)
    expect(sitePickerPageSlice(LIST, 5)[0].key).toBe('s180')
    expect(sitePickerPageSlice(LIST, 5)[34].key).toBe('s214')
  })

  it('索引 → 页码；越界夹回', () => {
    expect(sitePickerPageOfIndex(0)).toBe(0)
    expect(sitePickerPageOfIndex(35)).toBe(0)
    expect(sitePickerPageOfIndex(36)).toBe(1)
    expect(sitePickerPageOfIndex(40)).toBe(1)
    expect(sitePickerPageOfIndex(-1)).toBe(0)
    expect(sitePickerPageSlice(LIST, 999).length).toBe(35)
  })

  it('6 列网格移动：行首/行尾不绕行', () => {
    expect(sitePickerMove(0, 'left', 36)).toBe(0)
    expect(sitePickerMove(0, 'right', 36)).toBe(1)
    expect(sitePickerMove(5, 'right', 36)).toBe(5)
    expect(sitePickerMove(0, 'up', 36)).toBe(0)
    expect(sitePickerMove(0, 'down', 36)).toBe(6)
    expect(sitePickerMove(30, 'down', 35)).toBe(30) // 末页只有 35 个 → 下一行是越界
    expect(sitePickerMove(34, 'right', 35)).toBe(34)
  })
})

function mountDialog(open = true, current = 's0', extra: Record<string, unknown> = {}) {
  return mount(SitePickerDialog, {
    props: { open, sites: LIST, current, ...extra },
    global: { stubs: { teleport: true } },
  })
}

describe('sitePickerFilter 纯函数', () => {
  it('按名字模糊搜索：子串 / key / 大小写 / 空格分词 AND / 子序列兜底', () => {
    const items = [
      { key: 'Bili', name: '哔哩哔哩' },
      { key: 'douban', name: '豆瓣' },
      { key: 'baidu', name: '百度视频' },
      { key: 'x', name: 'XYZ' },
    ]
    expect(filterSitesByQuery(items, '豆瓣').map((s) => s.key)).toEqual(['douban'])
    expect(filterSitesByQuery(items, 'bili').map((s) => s.key)).toEqual(['Bili'])
    expect(filterSitesByQuery(items, '百度 视频').map((s) => s.key)).toEqual(['baidu'])
    expect(filterSitesByQuery(items, '百视频').map((s) => s.key)).toEqual(['baidu'])
    expect(filterSitesByQuery(items, '   ')).toBe(items)
    expect(sitePickerTermMatch({ key: 'x', name: 'XYZ' }, 'x')).toBe(true)
    expect(sitePickerTermMatch({ key: 'x', name: 'XYZ' }, 'yz')).toBe(true)
    expect(sitePickerTermMatch({ key: 'x', name: 'XYZ' }, 'zx')).toBe(false)
  })

  it('五种排序：default 原样、名称升降、健康优先、最近使用，且不改入参', () => {
    const items = [
      { key: 'z', name: 'Zulu' },
      { key: 'a', name: 'Alpha' },
      { key: 'm', name: 'Mike', health: { ok: 0, fail: 5, degraded: true } },
      { key: 'd', name: 'Delta', health: { ok: 1, fail: 0 } },
    ]
    expect(sortSites(items, 'default')).toBe(items)
    expect(sortSites(items, 'name-asc').map((s) => s.key)).toEqual(['a', 'd', 'm', 'z'])
    expect(sortSites(items, 'name-desc').map((s) => s.key)).toEqual(['z', 'm', 'd', 'a'])
    expect(sortSites(items, 'health').map((s) => s.key)).toEqual(['d', 'z', 'a', 'm'])
    expect(sortSites(items, 'recent', ['m', 'a']).map((s) => s.key)).toEqual(['m', 'a', 'z', 'd'])
    expect(items.map((s) => s.key)).toEqual(['z', 'a', 'm', 'd'])
    expect(isSitePickerSort('health')).toBe(true)
    expect(isSitePickerSort('bogus')).toBe(false)
  })
})

describe('SitePickerDialog 搜索与排序', () => {
  it('搜索按名字过滤、回到第一页；回车直接选第一个', async () => {
    const w = mountDialog(true, 's40')
    await flushPromises()
    const input = w.get('[data-site-search]')
    await input.setValue('源12')
    await flushPromises()
    expect(w.text()).toContain('命中')
    expect(w.text()).toContain('第 1 / 1 页')
    expect(w.findAll('[data-site-card]').length).toBeGreaterThan(0)
    expect(w.findAll('[data-site-card]').length).toBeLessThan(36)
    await input.trigger('keydown.enter')
    expect(w.emitted('pick')?.[0]).toEqual(['s12'])
    w.unmount()
  })

  it('无匹配显示提示；点清空恢复全量', async () => {
    const w = mountDialog(true, 's0')
    await flushPromises()
    await w.get('[data-site-search]').setValue('不存在的站点xyz')
    await flushPromises()
    expect(w.text()).toContain('没有匹配的站点')
    expect(w.findAll('[data-site-card]').length).toBe(0)
    await w.get('[data-clear-search]').trigger('click')
    await flushPromises()
    expect(w.findAll('[data-site-card]').length).toBe(36)
    w.unmount()
  })

  it('带搜索词关闭再打开：词清空且仍落当前源所在页', async () => {
    const w = mountDialog(true, 's40')
    await flushPromises()
    await w.get('[data-site-search]').setValue('源12')
    await flushPromises()
    await w.setProps({ open: false })
    await flushPromises()
    await w.setProps({ open: true })
    await flushPromises()
    expect((w.get('[data-site-search]').element as HTMLInputElement).value).toBe('')
    expect(w.text()).toContain('第 2 / 6 页')
    w.unmount()
  })

  it('排序胶囊改顺序并持久化；搜索框里按方向键不翻页', async () => {
    const w = mount(SitePickerDialog, {
      props: {
        open: true,
        sites: [
          { key: 'z', name: 'Zulu', api: '' },
          { key: 'a', name: 'Alpha', api: '' },
          { key: 'm', name: 'Mike', api: '' },
        ],
        current: 'z',
      },
      global: { stubs: { teleport: true } },
    })
    await flushPromises()
    await w.get('[data-site-search]').trigger('keydown', { key: 'ArrowRight' })
    await flushPromises()
    expect(w.text()).toContain('第 1 / 1 页')
    await w.get('[data-sort="name-asc"]').trigger('click')
    await flushPromises()
    expect(w.findAll('[data-site-card]').map((c) => c.attributes('data-site-card'))).toEqual(['a', 'm', 'z'])
    expect(localStorage.getItem('meow.sitePicker.sort')).toBe('"name-asc"')
    w.unmount()
  })
})

describe('SitePickerDialog', () => {
  it('打开落「当前源」所在页并只渲染 36 张卡（s40 → 第 2/6 页）', async () => {
    const w = mountDialog(true, 's40')
    await flushPromises()
    expect(w.text()).toContain('第 2 / 6 页')
    expect(w.findAll('[data-site-card]').length).toBe(36)
    expect(w.find('[data-site-card="s36"]').exists()).toBe(true)
    expect(w.find('[data-site-card="s0"]').exists()).toBe(false)
    expect(w.find('[data-site-card="s40"]').attributes('aria-selected')).toBe('true')
    w.unmount()
  })

  it('点下一页翻页；点卡片 emit pick', async () => {
    const w = mountDialog(true, 's0')
    await flushPromises()
    const next = w.findAll('button').find((b) => b.text().includes('下一页'))
    expect(next).toBeTruthy()
    await next!.trigger('click')
    await flushPromises()
    expect(w.text()).toContain('第 2 / 6 页')
    expect(w.find('[data-site-card="s36"]').exists()).toBe(true)
    await w.find('[data-site-card="s36"]').trigger('click')
    expect(w.emitted('pick')?.[0]).toEqual(['s36'])
    w.unmount()
  })

  it('← / → 方向键换页，焦点保持同一格位', async () => {
    const w = mount(SitePickerDialog, {
      props: { open: true, sites: LIST, current: 's0' },
      global: { stubs: { teleport: true } },
      attachTo: document.body,
    })
    await flushPromises()
    expect(document.activeElement?.getAttribute('data-site-card')).toBe('s0')
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowRight' }))
    await flushPromises()
    expect(w.text()).toContain('第 2 / 6 页')
    expect(document.activeElement?.getAttribute('data-site-card')).toBe('s36')
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowLeft' }))
    await flushPromises()
    expect(w.text()).toContain('第 1 / 6 页')
    w.unmount()
  })

  it('鼠标滚轮换页（向下下一页、向上上一页）', async () => {
    const w = mountDialog(true, 's0')
    await flushPromises()
    const dialog = w.find('[role="dialog"]').element
    dialog.dispatchEvent(new WheelEvent('wheel', { deltaY: 100, bubbles: true, cancelable: true }))
    await flushPromises()
    expect(w.text()).toContain('第 2 / 6 页')
    await new Promise((r) => setTimeout(r, 250))
    dialog.dispatchEvent(new WheelEvent('wheel', { deltaY: -100, bubbles: true, cancelable: true }))
    await flushPromises()
    expect(w.text()).toContain('第 1 / 6 页')
    w.unmount()
  })

  it('隐私源入口保留（锁着时可点）', async () => {
    const w = mountDialog(true, 's0', { privacy: { configured: true, locked: true, count: 117 } })
    await flushPromises()
    expect(w.text()).toContain('隐私源（已锁）')
    expect(w.text()).toContain('117')
    w.unmount()
  })

  it('Esc → emit close', async () => {
    const w = mountDialog(true, 's0')
    await flushPromises()
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    expect(w.emitted('close')).toBeTruthy()
    w.unmount()
  })
})
