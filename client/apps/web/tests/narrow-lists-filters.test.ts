import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 竖屏列表类页面的改造契约（2026-11-30，#A~#D）。
 *
 * 四项改动都是"照着大厂 App 补”的：
 *  · 分类页：顶部筛选胶囊（类型/地区/年份）—— 后端 `fetchHome().filters` 和
 *    `fetchCategory(…, filters)` 早就支持，只是前端从没渲染过；
 *  · 历史页：按站点筛（多源用户找不到"上次在哪个源看的"）；
 *  · 收藏页：排序（最近添加/名称）+ 批量管理（收藏几十部后只能一张张删）；
 *  · 片库页：面包屑折叠（路径超过两级时把中间折成 …）。
 *
 * 这里锁的是"逻辑还在不在 + 竖屏类有没有丢"，不是像素值。
 */
const SRC = join(__dirname, '..', 'src')

function read(rel: string): string {
  return readFileSync(join(SRC, rel), 'utf8')
}

describe('分类页：筛选条', () => {
  const view = read('views/CategoryView.vue')

  it('filters 是「分类 id → 组数组」，按当前分类取（不是拍平整个对象）', () => {
    expect(view).toContain('const allFilters = ref<Record<string, FilterGroup[]>>({})')
    expect(view).toContain('allFilters.value[activeTid.value] || []')
    expect(view).toContain('allFilters.value = h.filters || {}')
  })

  it('首屏/翻页都把已选筛选传下去（否则点筛选只改 UI 不生效）', () => {
    expect(view).toContain('fetchCategory(site.value, activeTid.value, 1, filterValues.value)')
    expect(view).toContain('fetchCategory(site.value, activeTid.value, next, filterValues.value)')
  })

  it('换分类清空筛选：不同分类的键不同，带旧值会被后端忽略或误过滤', () => {
    const pick = view.slice(view.indexOf('function pickClass'))
    expect(pick).toContain('filterValues.value = {}')
  })

  it('没有 filters 的源整块不渲染（豆瓣这类原生源返回空对象）', () => {
    expect(view).toContain('v-if="filterGroups.length"')
  })

  it('★ 分类胶囊在竖屏是横滑：按钮必须 shrink-0 + nowrap（缺一个就竖排文字）', () => {
    expect(view).toContain('max-sm:flex-nowrap')
    expect(view).toContain('max-sm:overflow-x-auto')
    expect(view).toContain('shrink-0 whitespace-nowrap rounded-full border px-3 py-1 text-xs')
    // 筛选条同样横滑
    expect(view).toContain('no-scrollbar flex min-w-0 flex-1 gap-1.5 overflow-x-auto')
  })
})

describe('历史页：站点筛选', () => {
  const view = read('views/HistoryView.vue')

  it('站点选项从 items 聚合，按条数倒序', () => {
    expect(view).toContain('const siteOptions = computed')
    expect(view).toMatch(/sort\(\(a, b\) => b\.count - a\.count\)/)
  })

  it('筛选只影响展示，不影响分组统计的输入顺序', () => {
    expect(view).toContain('const shownItems = computed')
    expect(view).toContain('groupByDay(shownItems.value)')
  })

  it('只有多个站点才出现筛选行（单源用户不该多一行）', () => {
    expect(view).toContain('v-if="siteOptions.length > 1"')
  })
})

describe('收藏页：排序 + 批量', () => {
  const view = read('views/FavoritesView.vue')

  it('排序纯前端做（localStorage 快照量级几十~几百，不走后端）', () => {
    expect(view).toContain("const sortBy = ref<'recent' | 'name'>('recent')")
    expect(view).toContain("localeCompare(String(b.vod_name || ''), 'zh')")
  })

  it('批量删除走 removeFavorite 逐条 + 二次确认，删完重读列表', () => {
    const fn = view.slice(view.indexOf('async function removeSelected'))
    expect(fn).toContain('confirmDialog')
    expect(fn).toContain('removeFavorite(it.site, it.vod_id)')
    expect(fn).toContain('items.value = listFavorites()')
    // 退出选择态要清空选中集，否则下次进管理模式还记着上次的
    expect(fn).toContain('exitSelect()')
  })

  it('选中模式下卡片点击是选择而不是进详情', () => {
    expect(view).toContain('@click="selectMode ? toggleSelect(it) : open(it)"')
    // 删除按钮在选中模式下隐藏（两个按钮会叠在同一个角）
    expect(view).toContain('v-if="!selectMode"')
  })

  it('★ 批量条是 fixed，列表要留出它的高度（否则最后一行被盖住）', () => {
    expect(view).toContain(":class=\"selectMode ? 'pb-24' : ''\"")
    expect(view).toContain("marginBottom: 'var(--tabbar-clear, 0px)'")
  })

  it('副标题用相对时间：3 列卡片宽 ~110px，`2026-11-30` 必被截断', () => {
    expect(view).toContain('{{ fmtAgo(it.at) }}')
    expect(view).not.toMatch(/Douban · 2026-11-30/)
  })
})

describe('片库页：面包屑折叠', () => {
  const view = read('views/LibraryView.vue')

  it('超过两级折成 …，首尾始终可见', () => {
    expect(view).toContain('const crumb = computed')
    expect(view).toContain("'…'")
  })

  it('片库挂同一条 MeTabs（方案 B：片库是「我的」页签之一）并支持右滑逐级返回', () => {
    expect(view).toContain('<MeTabs active="library" />')
    expect(view).toContain('useSwipeTabs(rootEl')
    // 2026-12-02 用户口径：右滑 = 逐级返回（影片层→目录层→上一级，走返回按钮
    // 同一条 back() 路径），退到根层才切回「我的收藏」。原行为「深层右滑忽略」
    // 被用户实测报为 bug（手势直接退出片库，没有逐级返回）。
    expect(view).toContain('if (trail.value.length > 1 || activeGroup.value) {')
    expect(view).toMatch(/onPrev[\s\S]{0,240}back\(\)/)
  })
})

describe('首页：竖屏左右滑动切换分类', () => {
  const view = read('views/HomeView.vue')

  it('复用 useSwipeTabs，且只在竖屏 / 多分类 / 非加载中启用', () => {
    expect(view).toContain('useSwipeTabs(rootEl')
    expect(view).toContain('isLandscapeViewport')
    expect(view).toMatch(/enabled:\s*\(\)\s*=>[\s\S]{0,160}classes\.value\.length > 1/)
    expect(view).toContain('!loading.value')
  })

  it('右滑上一类、左滑下一类，到头不越界', () => {
    expect(view).toContain('function stepClass(delta: number)')
    expect(view).toMatch(/onPrev:\s*\(\)\s*=>\s*stepClass\(-1\)/)
    expect(view).toMatch(/onNext:\s*\(\)\s*=>\s*stepClass\(1\)/)
    expect(view).toContain('j < 0 || j >= classes.value.length')
  })
})
