/**
 * 后端「形态」判定：决定离线时**谁能修、该给什么按钮**。
 *
 * 为什么不能只用一个 `online` 布尔：同一个「连不上」在不同环境里含义不同 ——
 * 同源部署要等服务重启、桌面插件要用户去插件页、远端地址只能改地址。
 * 文案和动作必须按形态分。
 *
 * 判定顺序：先看壳身份，再看地址来源。
 */

import { currentShell } from '@/compat/shell'
import { apiBase, pluginBase, readManualApi } from './index'
import { isLoopbackUrl } from '@/utils/loopback'

/** 后端形态（不是壳身份；同一壳可以有多种形态） */
export type BackendProvider =
  | 'same-origin' // 浏览器：base 为空，和页面同源
  | 'remote' // 任意壳显式填了地址（NAS / Tailscale / 反代）
  | 'desktop-plugin' // Tauri 的本机插件托管

export interface BackendProfile {
  provider: BackendProvider
  /** 生效地址；同源为空串 */
  base: string
}

export interface BackendProfileInput {
  shell: string
  base: string
  pluginBase?: string
  manual?: string
}

/**
 * 纯函数：按壳 + 地址来源算 provider。
 *
 * 单测直接喂这个函数，不在测试里模拟 window/localStorage。
 */
export function resolveBackendProvider(i: BackendProfileInput): BackendProvider {
  const shell = (i.shell || 'web').toLowerCase()
  const base = (i.base || '').trim()
  const plugin = (i.pluginBase || '').trim()
  const manual = (i.manual || '').trim()

  if (shell === 'tauri') {
    /*
     * 与 resolveBase 的优先级一致：手填地址优先，但「回环手填 + 插件端口顺延」
     * 时插件地址更权威（9979 被占会顺延 9980/9981）。不能让 provider 判成远端
     * 而实际请求打到插件端口。
     */
    if (manual) {
      if (!(isLoopbackUrl(manual) && plugin && manual !== plugin)) return 'remote'
    }
    return 'desktop-plugin'
  }

  // 浏览器 / 自建服务
  return base ? 'remote' : 'same-origin'
}

/** 从运行态取一次 profile（组件/调度器用；纯判定逻辑在 resolveBackendProvider） */
export function currentBackendProfile(): BackendProfile {
  const provider = resolveBackendProvider({
    shell: currentShell(),
    base: apiBase(),
    pluginBase: pluginBase(),
    manual: readManualApi(),
  })
  return { provider, base: apiBase() }
}
