/**
 * 后端离线文案：按「形态 × 壳」生成，**不把 fetch 原文直接给用户**。
 *
 * 约束（来自真实报障）：
 *   · `Failed to fetch` / `Load failed` 对用户没有信息量，只说明"没连上"；
 *   · 同源部署不该让用户"去设置页填写后端地址"—— 它们没有可填的地址，
 *     只能等服务重启；
 *   · 桌面插件要引导到「设置 → 本机插件」。
 */

// 纯类型引入（运行期擦除）：门禁口径下 utils→api 的 type-only 引用不算违规
import type { BackendProvider } from '@/api/backendProfile'

export interface BackendErrorInput {
  provider: BackendProvider
  /** 壳身份：web / tauri */
  shell: string
  base: string
  /** 原始错误，只作为诊断附注，不整段透传 */
  detail?: string
  /** 桌面插件是否已安装；false 时文案改成安装引导 */
  pluginInstalled?: boolean
}

/** 给用户看的后端错误文案（`store.error` 的唯一来源） */
export function backendErrorText(i: BackendErrorInput): string {
  const base = (i.base || '').trim()
  const shell = (i.shell || 'web').toLowerCase()

  switch (i.provider) {
    case 'same-origin':
      return `TV 服务未就绪（同源 ${base || '/api'}）。桌面端请确认「TV 后端」插件已启动，远程后端请确认服务在跑；稍后会自动重试。`

    case 'desktop-plugin':
      if (i.pluginInstalled === false) {
        return '应用本身不含后端，需要先安装「TV 后端」插件（约 37MB）。到「设置 → 本机插件」下载安装，装完会自动启动。'
      }
      return 'TV 后端未就绪：插件没安装、已被停止，或还没启动完成。到「设置 → 本机插件」启动它，或在「连接」里填一个可访问的后端地址。'

    case 'remote':
    default: {
      /*
       * 桌面端的两种历史文案保留（用户已经熟悉，且有测试锁着关键短语）：
       * 回环地址没响应 / 远端不可达。
       */
      if (shell === 'tauri' && !base) {
        return 'TV 后端未就绪：插件没安装、已被停止，或还没启动完成。到「设置 → 本机插件」启动它，或在「连接」里填一个可访问的后端地址。'
      }
      if (shell === 'tauri' && /^(127\.0\.0\.1|localhost|\[::1\])/i.test(base)) {
        return `本机后端（${base}）暂时没有响应。若刚启动应用请稍等几秒；仍失败请到「设置 → 本机插件」查看后端状态。`
      }
      return `后端（${base || '同源 /api'}）暂时无法连接。请检查地址、网络或服务状态；也可到设置页更换后端地址。`
    }
  }
}

/** 卡片标题：短、能一眼看出该找谁 */
export function backendErrorTitle(i: Pick<BackendErrorInput, 'provider'>): string {
  switch (i.provider) {
    case 'same-origin':
      return '服务未就绪'
    case 'desktop-plugin':
      return '本机后端未启动'
    case 'remote':
    default:
      return '连不上后端'
  }
}

/** 错误卡 / 设置页诊断行：地址 + 形态 */
export function backendProfileLine(i: BackendErrorInput): string {
  const base = i.base || (i.provider === 'same-origin' ? '同源 /api' : '')
  const parts: string[] = []
  if (base) parts.push(base)
  switch (i.provider) {
    case 'same-origin':
      parts.push('同源服务')
      break
    case 'remote':
      parts.push('远端后端')
      break
    case 'desktop-plugin':
      parts.push('本机插件')
      break
  }
  return parts.join(' · ')
}
