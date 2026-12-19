import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { __resetPrefsCache, getPrefs, setPref, UI_SCALES } from '@/stores/prefs'
import { applyUiScale, syncUiScaleFromPrefs } from '@/stores/uiScale'
import { refreshDeviceProfile, SCALE_CHANGED_EVENT } from '@/compat/deviceProfile'

/**
 * 界面缩放偏好与档位变化自愈（Omarchy/Hyprland 分数缩放适配）。
 *
 * 约定都是纯 CSS / DOM 副作用或跨语言字面量，typecheck 看不见，只能锁在
 * tokens.css 的选择器、deviceProfile 的事件路径、lib.rs 的派发与 prefs
 * 白名单上。根字号没有自动阶梯：1080p@100% 恒为 16px。
 */
const ROOT = join(__dirname, '..', '..', '..', '..')
const CSS = join(ROOT, 'client', 'apps', 'web', 'src', 'styles', 'tokens.css')
const SETTINGS = join(ROOT, 'client', 'apps', 'web', 'src', 'views', 'SettingsView.vue')
const APPEARANCE = join(ROOT, 'client', 'apps', 'web', 'src', 'components', 'settings', 'AppearanceSection.vue')
const INDEX_HTML = join(ROOT, 'client', 'apps', 'web', 'index.html')
const PROFILE = join(ROOT, 'client', 'apps', 'web', 'src', 'compat', 'deviceProfile.ts')
const RUST = join(ROOT, 'client', 'apps', 'desktop', 'src-tauri', 'src', 'lib.rs')

/** 去掉块注释，避免注释里的示例值被误判成真实规则（同 tv-font-scale 的写法） */
function stripComments(s: string): string {
  return s.replace(/\/\*[\s\S]*?\*\//g, '')
}

function countOf(s: string, needle: string): number {
  return s.split(needle).length - 1
}

describe('界面缩放偏好', () => {
  beforeEach(() => {
    localStorage.clear()
    __resetPrefsCache()
  })

  it('prefs.uiScale 只接受白名单档位，野值回落 1', () => {
    // getPrefs() 有模块级缓存：每次改完 localStorage 都要重置，否则读到旧值
    localStorage.setItem('meow.prefs', JSON.stringify({ uiScale: 1.3 }))
    __resetPrefsCache()
    expect(getPrefs().uiScale).toBe(1)
    // 数字字符串与其它数值型偏好同口径：Number() 后过白名单
    localStorage.setItem('meow.prefs', JSON.stringify({ uiScale: '1.1' }))
    __resetPrefsCache()
    expect(getPrefs().uiScale).toBe(1.1)
    localStorage.setItem('meow.prefs', JSON.stringify({ uiScale: NaN }))
    __resetPrefsCache()
    expect(getPrefs().uiScale).toBe(1)
    for (const s of UI_SCALES) {
      localStorage.setItem('meow.prefs', JSON.stringify({ uiScale: s }))
      __resetPrefsCache()
      expect(getPrefs().uiScale).toBe(s)
    }
  })

  it('applyUiScale 写 data-ui-scale；1 删属性（缺省 = 基准字号）', () => {
    const root = document.documentElement
    applyUiScale(1.25)
    expect(root.dataset.uiScale).toBe('1.25')
    applyUiScale(0.9)
    expect(root.dataset.uiScale).toBe('0.9')
    applyUiScale(1)
    expect(root.dataset.uiScale).toBeUndefined()
    // 野值不允许落属性：宁可无缩放，也不要一条永远匹配不上的死规则
    applyUiScale(1.3)
    expect(root.dataset.uiScale).toBeUndefined()
  })

  it("setPref('uiScale') 后 meow:prefs 广播实时落到 <html>（不是死开关）", () => {
    const root = document.documentElement
    syncUiScaleFromPrefs()
    expect(root.dataset.uiScale).toBeUndefined()
    setPref('uiScale', 1.25)
    expect(root.dataset.uiScale).toBe('1.25')
    setPref('uiScale', 1)
    expect(root.dataset.uiScale).toBeUndefined()
  })

  it('桌面壳根字号没有 min-height 自动阶梯，1080p@100% 仍是 16px', () => {
    const css = stripComments(readFileSync(CSS, 'utf8'))
    expect(css).toContain('font-size: calc(16px * 0.9)')
    expect(css).not.toContain('font-size: 17px')
    expect(css).not.toContain('font-size: 18px')
    expect(css).not.toContain('min-height: 800px')
    expect(css).not.toContain('min-height: 1080px')
    expect(css).not.toContain("html[data-shell='tauri'][data-form='desktop'][data-ui-scale=")
  })

  it('tokens.css 只留 3 条手工倍率规则（全局，无桌面壳加高副本）', () => {
    const css = stripComments(readFileSync(CSS, 'utf8'))
    for (const s of ['0.9', '1.1', '1.25']) {
      expect(css).toContain("html[data-ui-scale='" + s + "'] {\n  font-size: calc(16px * " + s + ");")
    }
    expect(css).not.toContain("data-ui-scale='1'")
    expect(css).not.toContain('var(--ui-scale')
  })

  it('DOM：桌面壳无 data-ui-scale 时根字号 16px，手工 125% 才是 20px', () => {
    const css = stripComments(readFileSync(CSS, 'utf8'))
    const rules = css.match(/html\[data-ui-scale='[^']+'\] \{[^}]+\}/g) ?? []
    expect(rules.length).toBe(3)
    const root = document.documentElement
    const prev = {
      shell: root.dataset.shell,
      form: root.dataset.form,
      scale: root.dataset.uiScale,
    }
    const style = document.createElement('style')
    style.textContent = rules.join('\n')
    document.head.appendChild(style)
    try {
      root.dataset.shell = 'tauri'
      root.dataset.form = 'desktop'
      delete root.dataset.uiScale
      expect(getComputedStyle(root).fontSize).toBe('16px')
      applyUiScale(1.25)
      expect(getComputedStyle(root).fontSize).toBe('20px')
      applyUiScale(1)
      expect(getComputedStyle(root).fontSize).toBe('16px')
    } finally {
      style.remove()
      if (prev.shell === undefined) delete root.dataset.shell
      else root.dataset.shell = prev.shell
      if (prev.form === undefined) delete root.dataset.form
      else root.dataset.form = prev.form
      if (prev.scale === undefined) delete root.dataset.uiScale
      else root.dataset.uiScale = prev.scale
    }
  })

  it('设置页外观区从 UI_SCALES 派生缩放磁贴，文案不再声称自动补偿', () => {
    const parent = stripComments(readFileSync(SETTINGS, 'utf8'))
    const i = parent.indexOf('data-sec="appearance"')
    const j = parent.indexOf('data-sec="desktop"')
    expect(i).toBeGreaterThan(-1)
    expect(j).toBeGreaterThan(i)
    expect(parent.slice(i, j)).toContain('<AppearanceSection>')
    const child = stripComments(readFileSync(APPEARANCE, 'utf8'))
    expect(child).toContain('label="界面缩放"')
    expect(child).toContain("update('uiScale', Number(v))")
    expect(child).toContain('UI_SCALES.map(')
    expect(child).not.toContain('跟随自动阶梯')
    expect(child).not.toContain('自动阶梯补偿')
    for (const v of ['0.9', '1.1', '1.25']) {
      expect(child).not.toContain('value: ' + v)
    }
  })

  it('index.html 首帧白名单用 Number() 归一，数字字符串不漏判', () => {
    const html = readFileSync(INDEX_HTML, 'utf8')
    expect(html).toContain('data-ui-scale')
    expect(html).toContain('Number(p.uiScale)')
    expect(html).toContain('UI_SCALES.indexOf(us)')
    expect(html).not.toContain('us === 1.25')
  })
})

describe('缩放档位变化自愈', () => {
  beforeEach(() => {
    vi.useFakeTimers()
  })
  afterEach(() => {
    vi.useRealTimers()
    delete document.documentElement.dataset.form
    delete document.documentElement.dataset.orient
  })

  it(SCALE_CHANGED_EVENT + ' 触发重算：错写的 data-form 会被纠正', () => {
    const root = document.documentElement
    // jsdom 视口 1024×768 → 横屏、短边 768 ≥ 480 → desktop
    root.dataset.form = 'narrow'
    window.dispatchEvent(
      new CustomEvent(SCALE_CHANGED_EVENT, { detail: { scale: 1.25 } }),
    )
    // 防抖 100ms 内不写（合并事件先于/晚于 matchMedia 的双触发）
    vi.advanceTimersByTime(50)
    expect(root.dataset.form).toBe('narrow')
    vi.advanceTimersByTime(100)
    expect(root.dataset.form).toBe('desktop')
  })

  it('防抖窗口内多次触发只算一次，结果幂等', () => {
    const root = document.documentElement
    root.dataset.form = 'compact'
    window.dispatchEvent(new CustomEvent(SCALE_CHANGED_EVENT, { detail: { scale: 1 } }))
    window.dispatchEvent(new CustomEvent(SCALE_CHANGED_EVENT, { detail: { scale: 1.25 } }))
    vi.advanceTimersByTime(200)
    expect(root.dataset.form).toBe('desktop')
    // 再来一发（Rust 事件 + matchMedia 双路径场景），结果稳定
    root.dataset.form = 'narrow'
    window.dispatchEvent(new CustomEvent(SCALE_CHANGED_EVENT, { detail: { scale: 1.25 } }))
    vi.advanceTimersByTime(200)
    expect(root.dataset.form).toBe('desktop')
  })

  it('refreshDeviceProfile 同步重算并强制重排', () => {
    const root = document.documentElement
    root.dataset.form = 'narrow'
    root.dataset.orient = 'portrait'
    refreshDeviceProfile()
    expect(root.dataset.form).toBe('desktop')
    expect(root.dataset.orient).toBe('landscape')
    expect(root.dataset.shell).toBe('web')
  })

  it('事件名是跨语言常量：前端监听与 Rust 派发同源，无裸字面量', () => {
    const ts = readFileSync(PROFILE, 'utf8')
    const rs = readFileSync(RUST, 'utf8')
    const tsConst = ts.match(/export const SCALE_CHANGED_EVENT = '([^']+)'/)?.[1]
    const rsConst = rs.match(/const SCALE_CHANGED_EVENT: &str = "([^"]+)"/)?.[1]
    expect(tsConst).toBe('meow-scale-changed')
    expect(rsConst).toBe(tsConst)
    expect(ts).toContain('addEventListener(SCALE_CHANGED_EVENT')
    expect(rs).toMatch(/new CustomEvent\('\{\}'/)
    expect(countOf(rs, 'SCALE_CHANGED_EVENT')).toBeGreaterThanOrEqual(2)
    // 去注释后，字面量只在常量定义处出现一次
    const tsCode = stripComments(ts).replace(/^\s*\/\/.*$/gm, '')
    const rsCode = rs.replace(/^\s*\/\/.*$/gm, '')
    expect(countOf(tsCode, "'meow-scale-changed'")).toBe(1)
    expect(countOf(rsCode, '"meow-scale-changed"')).toBe(1)
  })

  it('Rust 尾沿去抖：代号作废旧任务，最后一次稳定后才派发', () => {
    const rs = readFileSync(RUST, 'utf8')
    expect(rs).toContain('GENERATION.fetch_add(1, Ordering::SeqCst)')
    expect(rs).toContain('if GENERATION.load(Ordering::SeqCst) != gen')
    expect(rs).toContain('Duration::from_millis(200)')
    expect(rs).toContain('LAST_DISPATCHED.swap(pending, Ordering::Relaxed)')
  })

  it('dpr 只当变化信号：resolution 重武装 + 补派 resize，不作布局判据', () => {
    const ts = stripComments(readFileSync(PROFILE, 'utf8'))
    expect(ts).toContain('resolution: ')
    expect(ts).toContain('dppx')
    expect(ts).toContain("window.dispatchEvent(new Event('resize'))")
    expect(ts).toContain('if (isTauriRuntime()) watchDpr()')
  })
})
