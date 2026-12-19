/**
 * 站点选择弹窗的分页纯函数（6 列 × 6 行 = 36 张/页）。
 *
 * 215 个站点 → 6 页：前 5 页 36 条、末页 35 条。抽出来给组件和单测共用，
 * 不依赖 Vue。
 */
export const SITE_PICKER_COLS = 6
export const SITE_PICKER_PAGE_SIZE = 36

/** 总页数（空列表也至少 1 页，界面不用再判空）。 */
export function sitePickerPageCount(total: number): number {
  return Math.max(1, Math.ceil(Math.max(0, total) / SITE_PICKER_PAGE_SIZE))
}

/** 第 index 个站点（0 起）落在第几页（0 起）；找不到（-1）回第 0 页。 */
export function sitePickerPageOfIndex(index: number): number {
  return index < 0 ? 0 : Math.floor(index / SITE_PICKER_PAGE_SIZE)
}

/** 取第 page 页的站点（越界会夹到合法页）。 */
export function sitePickerPageSlice<T>(items: T[], page: number): T[] {
  const p = Math.min(Math.max(0, Math.trunc(page) || 0), sitePickerPageCount(items.length) - 1)
  const start = p * SITE_PICKER_PAGE_SIZE
  return items.slice(start, start + SITE_PICKER_PAGE_SIZE)
}

/**
 * 6 列网格内的方向键移动（0 起 slot）。
 * 行首 / 行尾 / 上下越界都不绕行，返回原 slot —— 防止用户误跳到别的格子。
 */
export function sitePickerMove(
  slot: number,
  dir: 'left' | 'right' | 'up' | 'down',
  pageLen: number,
): number {
  if (slot < 0 || slot >= pageLen) return slot
  const col = slot % SITE_PICKER_COLS
  if (dir === 'left') return col > 0 ? slot - 1 : slot
  if (dir === 'right') return col < SITE_PICKER_COLS - 1 && slot + 1 < pageLen ? slot + 1 : slot
  if (dir === 'up') return slot - SITE_PICKER_COLS >= 0 ? slot - SITE_PICKER_COLS : slot
  const next = slot + SITE_PICKER_COLS
  return next < pageLen ? next : slot
}
