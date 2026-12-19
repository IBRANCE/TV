/**
 * 设置页各分区子组件共用的小工具（任务 #3 起家）。二期拆分起也承载真正的跨域小件：
 * backupMsg —— 设置页反馈条（维护区显示；外链复制兜底、搜索缓存 TTL 写入都写它）；
 * openExternal —— 站外链接打开（TV/桌面/Web 三种壳分流；帮助域与关于域共用）。
 */
import { ref } from 'vue'
import { isDesktop, tauriInvoke } from '@/api'

const desktop = isDesktop()

// ---------------------------------------------------------------- 备份还原
const backupMsg = ref('')
/**
 * 打开站外链接（项目主页 / 教程 / 更新日志）。
 *
 * ★ TV 上**不能**用 `window.open`：TV 的 WebView 没开多窗口支持，
 *   `window.open(url, '_blank')` 会被 Chromium 直接丢弃，连 JS 都不报错 ——
 *   用户看到的就是"这个按钮点了没反应"（实测 MuMu 与投影仪都这样）。
 *
 * ★ TV 上也不该弹外部浏览器：多数电视没有浏览器；有的话会把用户弹到
 *   应用外，而遥控器没有任务切换入口，等于回不来。
 *
 * ★ 桌面端（Tauri/WebView2）同样不支持 `_blank`，必须走壳命令
 *   `desktop_open_url` 交给系统默认浏览器（issue #22 实测）。
 *
 * 所以按平台分流：
 *   · TV      → 复制链接 + 在按钮上提示（想让别人看就用浏览器）
 *   · 桌面端  → 壳命令开系统浏览器；失败兜底复制
 *   · Web     → 正常新标签打开
 */
async function openExternal(url: string, what: string) {
  if (desktop) {
    try {
      await tauriInvoke('desktop_open_url', { url })
      return
    } catch {
      const ok = await copyText(url)
      backupMsg.value = ok ? `已复制${what}：${url}` : `${what}：${url}`
      return
    }
  }
  window.open(url, '_blank', 'noopener')
}

/** 复制文本；剪贴板不可用（非 https / 老内核）时返回 false，由调用方兜底显示。 */
export async function copyText(text: string): Promise<boolean> {
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text)
      return true
    }
  } catch {
    /* 落到下面的兜底 */
  }
  try {
    const ta = document.createElement('textarea')
    ta.value = text
    // 必须在视口内且不可见，否则 iOS 上复制无效
    ta.style.cssText = 'position:fixed;left:-9999px;top:0;opacity:0'
    document.body.appendChild(ta)
    ta.select()
    const ok = document.execCommand('copy')
    document.body.removeChild(ta)
    return ok
  } catch {
    return false
  }
}

export function fmtBytes(n: number | null): string {
  // null = 后端没给这个字段（老版本），不能说成 0
  if (n === null) return '—'
  if (!n) return '0'
  const gb = n / 1024 / 1024 / 1024
  if (gb >= 1) return gb.toFixed(2) + ' GB'
  return Math.round(n / 1024 / 1024) + ' MB'
}

export const onOff = [
  { value: 'on', label: '开' },
  { value: 'off', label: '关' },
]

export { backupMsg, openExternal }
