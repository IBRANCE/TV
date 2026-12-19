import { onBeforeUnmount, onMounted, type Ref } from 'vue'

interface SwipeTabsOptions {
  /** 手指向右滑（→ dx>0）：上一个页签 */
  onPrev?: () => void
  /** 手指向左滑（→ dx<0）：下一个页签 */
  onNext?: () => void
  /** 触发所需的最小水平位移，默认 64px（约屏宽 1/6） */
  minDx?: number
  /**
   * 当前是否允许滑动切页。
   * 页签是竖屏专属（横屏用顶栏进入），横屏必须同步禁用，
   * 否则页签已经藏了、左右滑却还能无声切页（2026-12-01）。
   */
  enabled?: () => boolean
}

/** 方向锁定：小于这个位移时还在判断「横滑还是纵向滚动」，不做任何事 */
const LOCK_PX = 8
/** 快速甩动阈值（px/ms）。0.35 ≈ 350px/s，比这快就不等位移攒够 64px */
const FLICK_V = 0.35
/** 超过这个时长的手势按「慢慢拖」处理，不参与速度判定（长按后松手会带出假速度） */
const FLICK_MAX_MS = 600

/**
 * Apple 的动量投影（Designing Fluid Interfaces 的样例函数）。
 *
 * <p>输入 px/s，decelerationRate 0.998 是常规滚动的减速手感。
 * 结果 = 按当前速度「还会滑多远」，用来判断一次快速轻扫是否够格切页 ——
 * 只看松手时的位移会漏掉「只滑了 40px 但甩得很快」的手势。
 */
function project(v: number) {
  return ((v / 1000) * 0.998) / (1 - 0.998)
}

/**
 * 页面级左右滑动切换页签（2026-11-30，2026-12-02 加速度判定）。
 *
 * <p>只监听 touch（鼠标不触发），并且**忽略落在横向可滚动容器里的手势**：
 * 分类胶囊、海报横滑、表格在窄屏上本来就要左右拖，不加这条判断的话
 * 拖胶囊会顺带切走页签（实测最容易踩的地方）。
 *
 * <p>判定两条路取或：位移 ≥ minDx（慢拖），或「位移 + 动量投影」≥ minDx
 * （快甩）。后者是这次补的：原来只认 64px 位移，快速轻扫完全没反应，
 * 手感像「滑了但没动」。
 *
 * <p><b>为什么不做 1:1 跟手位移</b>：rootEl 里嵌着 FavoritesView 的
 * 批量操作条（`position: fixed`）。给 rootEl 加 transform 会把它变成
 * 固定后代的包含块，操作条会跟着内容滚走 —— 这是实打实的回归。
 * 要做真正的跟手翻页，得先把固定条挪到 rootEl 外再谈。
 *
 * <p>不调 preventDefault：滑动时页面会跟着滚一点，和主流 App 的观感一致；
 * 调了反而要靠手动恢复滚动位置。
 */
export function useSwipeTabs(el: Ref<HTMLElement | null>, opts: SwipeTabsOptions) {
  const minDx = opts.minDx ?? 64
  let sx = 0
  let sy = 0
  let lastX = 0
  let lastT = 0
  let vx = 0
  let startedAt = 0
  let tracking = false
  let blocked = false

  /** 手势起点是否落在「可以横向滚动」的元素里（含自身） */
  function inHScroll(target: EventTarget | null): boolean {
    const root = el.value
    let n = target as HTMLElement | null
    while (n && n !== root && n.parentElement) {
      const st = getComputedStyle(n)
      if (
        (st.overflowX === 'auto' || st.overflowX === 'scroll') &&
        n.scrollWidth > n.clientWidth + 4
      ) {
        return true
      }
      n = n.parentElement
    }
    return false
  }

  function onStart(e: TouchEvent) {
    if (opts.enabled && !opts.enabled()) {
      tracking = false
      return
    }
    if (e.touches.length !== 1) {
      tracking = false
      return
    }
    blocked = inHScroll(e.target)
    sx = e.touches[0].clientX
    sy = e.touches[0].clientY
    lastX = sx
    lastT = e.timeStamp
    startedAt = e.timeStamp
    vx = 0
    tracking = true
    /*
     * 屏幕左右边缘 40px 内交给浏览器/系统：Chrome 的边缘横滑是"后退"，
     * 从左边开始右滑会被它抢走（实测：片库页右滑直接退到上一个文档，
     * 页面整页重载、window 被重置）。App 内壳（Tauri/TV WebView）没有这个
     * 手势，多这一条判断只是让 Web 端行为一致。
     */
    const edge = Math.min(40, window.innerWidth * 0.12)
    if (sx < edge || sx > window.innerWidth - edge) tracking = false
  }

  /**
   * 只做速度采样，不做任何视觉位移。
   *
   * <p>采样窗口是「最近一次 move」，不是全程平均 —— 用户先慢后快甩出去时，
   * 平均速度会被前半段拖死，松手判定反而漏掉。
   */
  function onMove(e: TouchEvent) {
    if (!tracking || blocked) return
    if (e.touches.length !== 1) return
    const x = e.touches[0].clientX
    const dt = e.timeStamp - lastT
    if (dt > 0) vx = (x - lastX) / dt
    lastX = x
    lastT = e.timeStamp
  }

  function onEnd(e: TouchEvent) {
    if (!tracking || blocked) return
    tracking = false
    const t = e.changedTouches[0]
    if (!t) return
    const dx = t.clientX - sx
    const dy = t.clientY - sy
    // 方向锁定：纵向滚动时手指的横向抖动不算手势
    if (Math.abs(dx) < LOCK_PX || Math.abs(dx) < Math.abs(dy) * 1.4) return

    // 长按后松手不带速度：那段时间的「速度」是手指停住前的残值
    const held = e.timeStamp - startedAt
    const v = held <= FLICK_MAX_MS && Math.abs(vx) >= FLICK_V ? vx : 0
    const projected = dx + project(v * 1000)

    if (Math.abs(dx) < minDx && Math.abs(projected) < minDx) return
    // 甩动反向时以最后一段速度的方向为准（Apple 的「跟手意图」）
    if (projected > 0) opts.onPrev?.()
    else opts.onNext?.()
  }

  function onCancel() {
    tracking = false
  }

  onMounted(() => {
    const n = el.value
    if (!n) return
    n.addEventListener('touchstart', onStart, { passive: true })
    n.addEventListener('touchmove', onMove, { passive: true })
    n.addEventListener('touchend', onEnd, { passive: true })
    n.addEventListener('touchcancel', onCancel, { passive: true })
  })

  onBeforeUnmount(() => {
    const n = el.value
    if (!n) return
    n.removeEventListener('touchstart', onStart)
    n.removeEventListener('touchmove', onMove)
    n.removeEventListener('touchend', onEnd)
    n.removeEventListener('touchcancel', onCancel)
  })
}
