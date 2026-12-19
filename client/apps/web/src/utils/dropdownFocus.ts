/**
 * 下拉框打开时：把焦点和滚动都落到**当前选中项**上（2026-11-29 用户要求：
 * 「点开下拉框时要聚焦显示到所选处，便于用户调整」）。
 *
 * <p>为什么需要单独一个工具：四个自绘下拉（PillSelect / TileSelect /
 * RateSelect / 顶栏站点菜单）各自实现开合，但"当前项可能不在可视区"是
 * 共性问题——站点菜单 100+ 项、模块筛选十几项、倍速十几项，打开后列表
 * 从头开始，用户要滚很久才找到自己现在的值。
 *
 * <p>三件事按顺序做：
 *   1. `scrollIntoView({ block: 'nearest' })` —— 先把当前项滚进可视区
 *      （'nearest' 而不是 'center'：已经可见时不跳动，符合"最小惊讶"）；
 *      scope 入场逻辑——它有 1.2s 按键宽限期等时序分支，靠不住）；
 *   3. 找不到当前项时回退到容器（tv-nav 会落容器内第一个可用元素）。
 *
 * @param menu 下拉菜单容器（v-if 渲染后的真实节点）
 */
export function focusCurrentOption(menu: Element | null | undefined): void {
  if (!menu) return
  const cur = menu.querySelector<HTMLElement>('[aria-selected="true"]')
  if (cur) {
    try {
      cur.scrollIntoView({ block: 'nearest' })
    } catch {
      /* 老内核不支持选项参数 */
    }
  }
  if (document.documentElement.dataset.tv !== '1') return
}
