import { settingsSource } from './settings-source'
import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 播放器浮层布局契约（2026-11-06 用户实测报障后加的）。
 *
 * 三个真问题，全部有实测数据：
 *  1. 选集列表"被挤扁"：165 集在 2000×1260 下应为 33 行 × 30px = 1182px，
 *     但 grid 行高被压到 27.6px（小视口 12px）——按钮带 `truncate`
 *     （overflow:hidden）让 auto 行的最小高度变 0，flex 受限高度下被无限压缩，
 *     结果既不滚也不正常显示。`auto-rows-min` 后行高 30px、scrollHeight 1182。
 *  2. 投影仪「更多」弹框右侧出界：面板宽度是 rem（w-44 = 11rem），
 *     收边逻辑却用写死的 px（176）。TV 根字号放大到 24px 时实际宽 264px，
 *     按 176 算左边界 → 右侧溢出 88px（实测 2560 宽时 right=2640 > 2560）。
 *  3. TV 聚焦到当前集时列表不滚：`focusInPanel` 拿面板本身当滚动容器，
 *     而真正滚的是里层 overflow-y-auto 的 grid —— 永远判不出需要滚。
 */
const PLAYER = join(__dirname, '..', 'src', 'components', 'player', 'VideoPlayer.vue')
const HOME = join(__dirname, '..', 'src', 'views', 'HomeView.vue')

describe('选集面板：行高不能被压扁', () => {
  const src = readFileSync(PLAYER, 'utf8')

  it('grid 用 auto-rows-min（min-content 兜住行高，压缩改滚动）', () => {
    const gridLine = src
      .split(String.fromCharCode(10))
      .find((l) => l.includes('grid-cols-5') && l.includes('overflow-y-auto')) || ''
    expect(gridLine).toContain('auto-rows-min')
    // min-h-0 + flex-1 必须保留：面板 max-h 生效时把剩余高度给 grid
    expect(gridLine).toContain('min-h-0')
    expect(gridLine).toContain('flex-1')
  })
})

describe('面板收边：宽度必须与模板同单位（rem）', () => {
  const src = readFileSync(PLAYER, 'utf8')

  it('用 PANEL_REM 换算根字号，不再写死 px', () => {
    expect(src).toContain('PANEL_REM')
    expect(src).toContain('rootFontSize()')
    // 旧常量必须消失（写死 px 是投影仪出界的根因）
    expect(src).not.toContain('const PANEL_W')
  })

  it('rem 值与模板宽度类一致（ep 22 / dm 19 / more 11 / help 20）', () => {
    const m = src.match(/PANEL_REM[^=]*=\s*\{([^}]+)\}/)
    expect(m).toBeTruthy()
    const body = m![1]
    expect(body).toMatch(/ep:\s*22/)
    expect(body).toMatch(/line:\s*22/)
    expect(body).toMatch(/dm:\s*19/)
    expect(body).toMatch(/more:\s*11/)
    expect(body).toMatch(/help:\s*20/)
    // 模板里对应的宽度类必须还在（对不上就说明有人改了宽度忘了改常量）
    // ★ 不能写 min()：Chrome 66（投影仪）不支持 CSS min()，整条声明会被丢弃
    //   → 宽度回到 auto、右侧溢出。w + max-w 等价且是老特性。
    expect(src).toContain('w-[22rem] max-w-[calc(100%-1rem)]')
    expect(src).toContain('w-[19rem] max-w-[calc(100%-1rem)]')
    expect(src).toContain('w-44')
    expect(src).toContain('w-[20rem]')
    expect(src).not.toContain('w-[min(')
  })
})

describe('选集定位：打开即定位当前集', () => {
  const src = readFileSync(PLAYER, 'utf8')

  it('打开面板时滚到当前集（PC 与 TV 都生效）', () => {
    expect(src).toContain('centerCurrentEp')
    expect(src).toContain('data-panel="ep"')
    // 当前集要有可定位的锚（aria-current 而不是靠转义类名）
    expect(src).toContain(`:aria-current="i === currentIndex ? 'true' : undefined"`)
  })

  it('滚动容器要往上找真正能滚的那层（面板本身 overflow 可见）', () => {
    expect(src).toContain('scrollIntoViewInScroller')
    expect(src).toContain(`cs.overflowY === 'auto' || cs.overflowY === 'scroll'`)
    // 原来直接拿 closest('[data-tv-scope]') 当滚动容器 —— 已废弃
    expect(src).not.toContain(`const scroller = pick.closest('[data-tv-scope]')`)
  })
})

describe('新集角标：数字不带色、角标走主题色', () => {
  const src = readFileSync(PLAYER, 'utf8')

  it('新集格子不再染红数字，只留角点', () => {
    // epCellClass 里不能出现 text-hot/text-accent 分支
    const fn = src.slice(src.indexOf('function epCellClass'), src.indexOf('function epCellClass') + 400)
    expect(fn).not.toContain('text-hot')
    expect(fn).not.toContain('text-accent')
  })

  it('角点用 bg-accent（换肤跟随），不用写死的 bg-hot', () => {
    const newDot = src
      .split(String.fromCharCode(10))
      .filter((l) => l.includes('rounded-full') && l.includes('h-1.5'))
      .join(' ')
    expect(newDot).toContain('bg-accent')
    expect(newDot).not.toContain('bg-hot')
  })
})

describe('首页分类胶囊：聚焦时跟随居中', () => {
  const src = readFileSync(HOME, 'utf8')


  it('胶囊条监听 focusin，把聚焦项滚到中间', () => {
    expect(src).toContain('ref="chipsEl"')
    expect(src).toContain('@focusin="onChipFocus"')
    expect(src).toContain('box.scrollTo(')
    // 不能用 scrollIntoView（会连带滚竖向容器把页面拽回去）
    expect(src).not.toContain('scrollIntoView(')
  })
})

describe('投影仪（Chrome 66）遗留焦点框：只认 tv-nav 的 class', () => {
  const legacy = readFileSync(join(__dirname, '..', 'src', 'styles', 'legacy-css.css'), 'utf8')



  it('backdrop-filter 兜底只收「吸顶条」，不再统一刷实（2026-12-06）', () => {
    /*
     * 投影仪实报：旧规则把所有 `.backdrop-blur*` 刷成实色 --color-elevated，
     * 播放器浮层（bg-black/45~85 + blur）全变成实心深蓝 —— 右上角时间徽标、
     * 返回提示、播放信息面板都一样。现在只兜底真正需要盖住滚动内容的
     * header-veil 吸顶条，播放器浮层保留自身 rgba（不模糊但透画面）。
     */
    const code = legacy.replace(/\/\*[\s\S]*?\*\//g, '')
    expect(code).toContain("[class*='header-veil']")
    expect(code).not.toMatch(/\.backdrop-blur(-[a-z0-9]+)?[\s,{]/)
  })
})

describe('焦点遗漏审计（2026-11-06 全页扫描后补的）', () => {
  const tokens = readFileSync(join(__dirname, '..', 'src', 'styles', 'tokens.css'), 'utf8')
  const settings = settingsSource()

  /**
   * 2026-11-13 用户口径：「分段控件的焦点环要和确认导入按钮一致」。
   *
   * 原来这里是内嵌细环（因为容器 overflow-hidden 会裁外扩环）。但内嵌环只
   * 是一圈贴着文字的细线，和实心 accent 的选中段挤在一起时根本看不出焦点。
   * 现在改成：容器**不裁**（去掉 overflow-hidden），环用默认外扩环；配套
   * 首尾按钮自己承担圆角，否则方角会顶出容器圆角。
   */
  it('分段控件不再裁切外扩焦点环，且首尾按钮自带圆角', () => {
    expect(settings).toContain('seg-group')
    // 去掉 overflow-hidden（三条：两个分段控件 + 预览卡片，都不能裁环）
    expect(settings).not.toMatch(/seg-group[^"]*overflow-hidden/)
    // 不再有 TV 内嵌特例（否则和确认导入的环不一致）。
    // 触屏那条 `html[data-input='touch'] .seg-group .meow-tv-focus` 要留着：
    // 它负责在触屏上把环整个关掉。
    expect(tokens).not.toContain("html[data-tv='1'] .seg-group .meow-tv-focus")
    // 首尾圆角在，掉 overflow-hidden 后子元素方角才不会顶出容器
    expect(tokens).toContain('.seg-group > button:first-child')
    expect(tokens).toContain('.seg-group > button:last-child')
  })

  it('旧的 tv-nav 副本已删除（docs/49 明确"勿用旧副本"）', () => {
    expect(() => readFileSync(join(__dirname, '..', 'public', 'tv-nav-inject.js'), 'utf8')).toThrow()
  })
})
