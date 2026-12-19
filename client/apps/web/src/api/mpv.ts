/**
 * mpv 原画路径（桌面端）。
 *
 * 只把「当前播放地址 + 源站请求头 + 进度」交给 Rust；画面在 mpv 自己的窗口里，
 * 网页**没有**嵌入播放器。失败时返回可读原因，调用方继续用网页播放，不改变原链路。
 */

import { isDesktopShell } from '@/compat/shell'
import { tauriInvoke } from './index'

export interface MpvAvailability {
  available: boolean
  path: string
  version: string
  reason: string
}

export interface MpvStatus {
  running: boolean
  loaded: boolean
  paused: boolean
  idle: boolean
  ended: boolean
  timePos: number | null
  duration: number | null
  volume: number | null
  mediaTitle: string | null
  url: string | null
  error: string | null
}

export type MpvAction = 'pause' | 'resume' | 'seek' | 'volume'

export interface MpvOpenOptions {
  url: string
  headers?: Record<string, string> | string | null
  startSeconds?: number
}

function emptyStatus(): MpvStatus {
  return {
    running: false,
    loaded: false,
    paused: false,
    idle: false,
    ended: false,
    timePos: null,
    duration: null,
    volume: null,
    mediaTitle: null,
    url: null,
    error: null,
  }
}

export function mpvErrorMessage(e: unknown): string {
  if (typeof e === 'string') return e
  if (e && typeof e === 'object' && 'message' in e) {
    const msg = (e as { message?: unknown }).message
    if (typeof msg === 'string' && msg) return msg
  }
  return '未知错误'
}

async function invokeMpv<T>(cmd: string, args?: Record<string, unknown>): Promise<T> {
  if (!isDesktopShell()) throw new Error('mpv 仅桌面端可用')
  return tauriInvoke<T>(cmd, args)
}

/**
 * 探测本机 mpv。Web 端直接返回不可用，不抛错 —— 调用方据此隐藏入口即可。
 */
export async function mpvAvailable(): Promise<MpvAvailability> {
  if (!isDesktopShell()) {
    return { available: false, path: '', version: '', reason: '仅桌面端可用' }
  }
  try {
    return await tauriInvoke<MpvAvailability>('mpv_available')
  } catch (e) {
    return {
      available: false,
      path: '',
      version: '',
      reason: `mpv 探测失败：${mpvErrorMessage(e)}`,
    }
  }
}

export async function mpvOpen(opts: MpvOpenOptions): Promise<MpvStatus> {
  return invokeMpv<MpvStatus>('mpv_open', {
    url: opts.url,
    headers: opts.headers ?? null,
    startSeconds: opts.startSeconds ?? null,
  })
}

export async function mpvControl(action: MpvAction, value?: number): Promise<MpvStatus> {
  return invokeMpv<MpvStatus>('mpv_control', { action, value: value ?? null })
}

export async function mpvStatus(): Promise<MpvStatus> {
  if (!isDesktopShell()) return emptyStatus()
  return tauriInvoke<MpvStatus>('mpv_status')
}

export async function mpvClose(): Promise<void> {
  if (!isDesktopShell()) return
  await tauriInvoke<void>('mpv_close')
}

/**
 * 把播放页里的地址变成 mpv 能直接打开的绝对地址。
 *
 * 片库/缓存的 `/api/...` 是相对地址，交给 mpv 会按它自己的 cwd 解析；桌面端
 * 后端地址由插件协商（可能是 9980），所以必须用调用时的 `apiBase()` 补全。
 */
export function absoluteMediaUrl(url: string, base = ''): string {
  const u = (url || '').trim()
  if (!u) return ''
  if (/^https?:\/\//i.test(u)) return u
  if (u.startsWith('/')) {
    const b = base.replace(/\/+$/, '')
    return b ? b + u : ''
  }
  return ''
}

/**
 * 优先把源站直链交给 mpv：header 由 mpv 自己带，不必挤 /api/proxy/stream 的
 * 24 个并发槽；非 http、proxy://（加密源的本地代理约定）、相对 /api（缓存/
 * 转码产物）才退回网页当前地址。
 */
export function chooseMpvUrl(direct: string | undefined, current: string, base = ''): string {
  const d = (direct || '').trim()
  if (/^https?:\/\//i.test(d)) return d
  return absoluteMediaUrl(current, base)
}

/**
 * play.header 有两种形状：对象，或后端原样透传的 JSON 字符串。坏字符串当没有。
 *
 * 少数源也会给 `Key: value` 行文本；这里一并收下，Rust 侧还会再校验一次。
 */
export function headerObject(
  header?: Record<string, string> | string | null,
): Record<string, string> {
  if (!header) return {}
  if (typeof header === 'object') {
    const out: Record<string, string> = {}
    for (const [k, v] of Object.entries(header)) {
      if (typeof v === 'string' && v && !isUnsafeHeaderName(k)) out[k] = v
    }
    return out
  }
  const text = header.trim()
  if (!text) return {}
  if (text.startsWith('{')) {
    try {
      const parsed = JSON.parse(text) as unknown
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {}
      return headerObject(parsed as Record<string, string>)
    } catch {
      return {}
    }
  }
  const out: Record<string, string> = {}
  for (const line of text.split(/\r?\n/)) {
    const i = line.indexOf(':')
    if (i <= 0) continue
    const k = line.slice(0, i).trim()
    const v = line.slice(i + 1).trim()
    if (k && v && !isUnsafeHeaderName(k)) out[k] = v
  }
  return out
}

/** 源站 JSON 不可信：别让 __proto__ 这类键改到对象原型。 */
function isUnsafeHeaderName(k: string): boolean {
  return k === '__proto__' || k === 'constructor' || k === 'prototype'
}
