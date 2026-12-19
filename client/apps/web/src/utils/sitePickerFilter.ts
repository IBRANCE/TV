/**
 * 站点选择弹窗的搜索 / 排序纯函数（不依赖 Vue，组件与单测共用）。
 *
 * 搜索按站点名做「子串优先 + 顺序子序列兜底」的模糊匹配，空格分词、词间 AND；
 * 排序提供五种常见方式。default 严格保留调用方给的顺序 —— store.sortedSites
 * 已经含豆瓣置顶 / 追加包顺序 / 健康沉底等业务规则，不能在这里重排。
 */
export type SitePickerSort = 'default' | 'name-asc' | 'name-desc' | 'health' | 'recent'

export interface SitePickerSortOption {
  value: SitePickerSort
  label: string
  title: string
}

export const SITE_PICKER_SORTS: readonly SitePickerSortOption[] = [
  { value: 'default', label: '默认', title: '保留站点表的原有顺序' },
  { value: 'name-asc', label: '名称 A→Z', title: '按站点名升序（中文按拼音）' },
  { value: 'name-desc', label: '名称 Z→A', title: '按站点名降序' },
  { value: 'health', label: '健康优先', title: '可用源在前，降级 / 停用沉底' },
  { value: 'recent', label: '最近使用', title: '最近选过的源排前面' },
]

export function isSitePickerSort(v: unknown): v is SitePickerSort {
  return SITE_PICKER_SORTS.some((o) => o.value === v)
}

export interface SitePickerItem {
  key: string
  name: string
  health?: {
    ok?: number
    fail?: number
    degraded?: boolean
    disabled?: boolean
    unsupported?: boolean
  }
}

function normalized(s: string): string {
  return s.trim().toLowerCase()
}

/** 顺序子序列：允许中间漏字，例如「百视频」命中「百度视频」。 */
function subsequence(haystack: string, needle: string): boolean {
  const chars = [...needle]
  let i = 0
  for (const ch of haystack) {
    if (ch === chars[i]) i++
    if (i === chars.length) return true
  }
  return false
}

/** 单个词是否命中：名字 / key 的子串优先；≥2 字再允许子序列，避免单字乱命中。 */
export function sitePickerTermMatch(item: SitePickerItem, term: string): boolean {
  const t = normalized(term)
  if (!t) return true
  const name = normalized(item.name)
  const key = normalized(item.key)
  if (name.includes(t) || key.includes(t)) return true
  if (t.length < 2) return false
  return subsequence(name, t) || subsequence(key, t)
}

/** 按名字模糊过滤；空查询原样返回同一数组（不复制）。 */
export function filterSitesByQuery<T extends SitePickerItem>(items: T[], query: string): T[] {
  const terms = normalized(query).split(/\s+/).filter(Boolean)
  if (!terms.length) return items
  return items.filter((s) => terms.every((t) => sitePickerTermMatch(s, t)))
}

function compareName(a: SitePickerItem, b: SitePickerItem): number {
  return a.name.localeCompare(b.name, 'zh-CN', { numeric: true })
}

/** 0=可用 1=未探测 2=环境不支持 3=降级 4=停用；与 store.sortedSites 的沉底口径一致。 */
function healthRank(s: SitePickerItem): number {
  const h = s.health
  if (h?.disabled) return 4
  if (h?.degraded) return 3
  if (h?.unsupported) return 2
  if (h && (h.ok ?? 0) > 0) return 0
  return 1
}

/**
 * 排序。非 default 都返回新数组，绝不改动 props.sites。
 * 同档位保持原顺序（Array.sort 稳定），让 store 的精选顺序在组内继续生效。
 */
export function sortSites<T extends SitePickerItem>(
  items: T[],
  sort: SitePickerSort,
  recentKeys: readonly string[] = [],
): T[] {
  if (sort === 'default' || items.length < 2) return items
  const arr = [...items]
  if (sort === 'name-asc') return arr.sort(compareName)
  if (sort === 'name-desc') return arr.sort((a, b) => compareName(b, a))
  if (sort === 'health') return arr.sort((a, b) => healthRank(a) - healthRank(b))
  const rank = new Map(recentKeys.map((k, i) => [k, i]))
  return arr.sort((a, b) => {
    const ra = rank.get(a.key)
    const rb = rank.get(b.key)
    if (ra === undefined && rb === undefined) return 0
    if (ra === undefined) return 1
    if (rb === undefined) return -1
    return ra - rb
  })
}
