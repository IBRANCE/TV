/**
 * 私有 GitHub 仓库的访问令牌（插件下载 / 插件源清单用）。
 *
 * <p>只服务插件安装器与插件源。桌面端把令牌同时写进
 * 原生文件（`plugin-token.txt`），安装器的 curl 需要它读私有仓；Web 端只有
 * Prefs 那一份。
 */
import { getPrefs, savePrefs } from './prefs'

interface TauriInternals {
  __TAURI_INTERNALS__?: { invoke?: (cmd: string, args?: unknown) => Promise<unknown> }
}

function tauriInvoke(): ((cmd: string, args?: unknown) => Promise<unknown>) | null {
  try {
    const inv = (window as unknown as TauriInternals).__TAURI_INTERNALS__?.invoke
    return typeof inv === 'function' ? inv : null
  } catch {
    return null
  }
}

/** 读访问令牌（空串 = 匿名，公开源不需要）。 */
export function getGithubToken(): string {
  return (getPrefs().githubToken || '').trim()
}

/**
 * 写访问令牌。
 *
 * <p>两处都写：Prefs（页面内立即生效、随设置同步）+ 原生文件（PC 插件安装器
 * 也要用）。只写 Prefs 的话，PC 上安装器仍然读不到私有仓。
 */
export function setGithubToken(token: string): void {
  const t = (token || '').trim()
  savePrefs({ githubToken: t })
  const inv = tauriInvoke()
  if (inv) {
    // 失败不抛：令牌存不进原生时，页面内的下载仍能用 Prefs 里的那份
    void inv('plugin_token_set', { token: t }).catch(() => {})
  }
}
