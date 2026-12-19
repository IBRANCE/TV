/**
 * 隐私源（后端 core.Privacy）：默认隐藏，输密码解锁后才出现在站点表里。
 *
 * 锁定是后端进程状态，状态一律以后端为准；重启后端 / 15 分钟不操作都会回到锁定。
 * 本地只缓存「锁定态要隐藏哪些本地历史来源」，来源见下方 syncHiddenPrivacySites。
 */
import { request } from './index'
import { ref } from 'vue'

export interface PrivacyStatus {
  configured: boolean
  locked: boolean
  /** 被标记为隐私源的个数（锁着时只给数字，不给 key） */
  count: number
  /** 解锁有效期（毫秒） */
  ttlMs?: number
  /** 本次解锁还剩多久（毫秒） */
  remainingMs?: number
  /** 已解锁时才有：隐私源 key 列表 */
  sites?: string[]
}

interface PrivacyResult {
  ok?: boolean
  msg?: string
  status?: PrivacyStatus
}

/** 后端老版本没有这些端点：当成“未配置”，不影响其它功能。 */
const OFF: PrivacyStatus = { configured: false, locked: false, count: 0 }

/**
 * 从 request() 抛出的错误里取后端那句 msg。
 *
 * 形如 `[POST] /api/privacy/unlock → 401 {"code":-1,"msg":"密码不正确","ok":false}`；
 * 非 JSON（后端挂了/空响应）时返回原文，调用方直接上屏。
 */
function readableError(e: unknown): string {
  const raw = String((e as { message?: unknown })?.message ?? e)
  const m = /"msg"\s*:\s*"((?:[^"\\]|\\.)*)"/.exec(raw)
  if (!m) return raw
  try {
    return JSON.parse(`"${m[1]}"`) as string
  } catch {
    return m[1]
  }
}

export async function getPrivacyStatus(): Promise<PrivacyStatus> {
  const r = await request<PrivacyStatus>('/api/privacy/status', { timeout: 5000 })
  const st = normalize(r)
  rememberPrivacySites(st)
  return st
}

/** 启动时用：失败（老后端 / 后端未就绪）不抛，按未配置处理。 */
export async function fetchPrivacyStatus(): Promise<PrivacyStatus> {
  try {
    return await getPrivacyStatus()
  } catch {
    return { ...OFF }
  }
}

function normalize(r: PrivacyStatus | undefined): PrivacyStatus {
  if (!r || typeof r !== 'object') return { ...OFF }
  return {
    configured: r.configured === true,
    locked: r.locked === true,
    count: Number(r.count) || 0,
    ttlMs: r.ttlMs,
    remainingMs: r.remainingMs,
    sites: Array.isArray(r.sites) ? r.sites : undefined,
  }
}

async function post(path: string, body: Record<string, unknown>): Promise<PrivacyResult> {
  try {
    return await request<PrivacyResult>(path, { method: 'POST', body, timeout: 20_000 })
  } catch (e) {
    throw new Error(readableError(e))
  }
}

export async function setupPrivacy(password: string): Promise<PrivacyResult> {
  return post('/api/privacy/setup', { password })
}

export async function unlockPrivacy(password: string): Promise<PrivacyResult> {
  return post('/api/privacy/unlock', { password })
}

export async function lockPrivacy(): Promise<PrivacyResult> {
  return post('/api/privacy/lock', {})
}

export async function changePrivacyPassword(oldPassword: string, newPassword: string): Promise<PrivacyResult> {
  return post('/api/privacy/password', { old: oldPassword, new: newPassword })
}

export async function setSitePrivacy(key: string, priv: boolean): Promise<PrivacyResult> {
  return post('/api/privacy/site', { key, private: priv })
}

/** 锁定态下经后端筛出的隐藏 site key；null = 还没问过后端。 */
const HIDDEN_CACHE_KEY = 'meow.privacy.hidden'

function readHiddenSites(): string[] | null {
  try {
    const raw = localStorage.getItem(HIDDEN_CACHE_KEY)
    if (raw == null) return null
    const arr = JSON.parse(raw)
    return Array.isArray(arr) ? arr.filter((x): x is string => typeof x === 'string') : []
  } catch {
    return null
  }
}

/** 响应式：展示层读它才能随刷新自动更新，不必等页面重挂载。 */
export const hiddenPrivacySites = ref<string[] | null>(readHiddenSites())

/** 把后端筛出的隐藏 key 落到 localStorage + 内存（null 表示清掉）。 */
export function setHiddenPrivacySites(sites: string[] | null): void {
  hiddenPrivacySites.value = sites
  try {
    if (sites == null) localStorage.removeItem(HIDDEN_CACHE_KEY)
    else localStorage.setItem(HIDDEN_CACHE_KEY, JSON.stringify(sites))
  } catch {
    /* 隐私模式 / 配额满：只在内存里生效，下次启动再问后端 */
  }
}

/**
 * 让后端筛一遍本地历史里出现的 site key，记住其中锁定态要隐藏的那些。
 *
 * <p>为什么要问后端：锁定态的 /api/privacy/status 故意不下发 sites，
 * 首次启动 / 清过 localStorage 的设备没有解锁名单可用。这个端点只处理调用方
 * 自己送来的 key，回“还能显示的那些”，不会下发任何调用方没提供的隐私源信息。
 */
export async function syncHiddenPrivacySites(sites: string[]): Promise<string[]> {
  const unique = [...new Set(sites.map((x) => String(x || '')).filter(Boolean))]
  if (!unique.length) return hiddenPrivacySites.value || []
  try {
    const r = await request<{ sites?: string[] }>('/api/privacy/visible', {
      method: 'POST',
      body: { sites: unique },
      timeout: 5000,
    })
    // 老后端没有这个端点：保留上一次结果，不把所有历史都藏掉
    if (!r || !Array.isArray(r.sites)) return hiddenPrivacySites.value || []
    const visible = new Set(r.sites.filter((x): x is string => typeof x === 'string'))
    const hidden = unique.filter((k) => !visible.has(k))
    setHiddenPrivacySites(hidden)
    return hidden
  } catch {
    return hiddenPrivacySites.value || []
  }
}

/** 上次解锁时记下的隐私源 key 名单的 localStorage 键。 */
const SITE_CACHE_KEY = 'meow.privacy.sites'

/**
 * 把解锁时 /api/privacy/status 下发的 sites 名单记到 localStorage。
 *
 * <p>锁定后 status 故意不下发 sites（“锁着时连哪些源是隐私源都不给”）；
 * 但观看历史 / 收藏是 localStorage 里的旧数据，不受后端出口管辖。
 * 要按「锁定的隐私源不展示」过滤它们，只能靠解锁时记下的这份名单。
 */
export function rememberPrivacySites(status: PrivacyStatus): void {
  try {
    if (!status.configured) {
      localStorage.removeItem(SITE_CACHE_KEY)
      setHiddenPrivacySites(null)
      return
    }
    if (!status.locked && Array.isArray(status.sites)) {
      localStorage.setItem(SITE_CACHE_KEY, JSON.stringify(status.sites))
      // 解锁期间不需要隐藏名单；锁定后重新向后端取最新结果
      setHiddenPrivacySites(null)
    }
  } catch {
    /* 隐私模式 / 配额满：记不了名单就不做本地过滤，不影响解锁 */
  }
}

/** 上次解锁时记下的隐私源 key 名单（锁定时后端不下发）。 */
export function cachedPrivacySites(): string[] {
  try {
    const raw = localStorage.getItem(SITE_CACHE_KEY)
    if (!raw) return []
    const arr = JSON.parse(raw)
    return Array.isArray(arr) ? arr.filter((x): x is string => typeof x === 'string') : []
  } catch {
    return []
  }
}

/**
 * 该站点在当前隐私状态下要不要隐藏（= 锁定的隐私源）。
 *
 * <p>口径与后端 core.Privacy.hidden 一致：多实例 key（Bili#2）跟随基名。
 */
export function privacyHidesSite(site: string, status: PrivacyStatus): boolean {
  if (!status || !status.configured || !status.locked) return false
  const s = String(site || '')
  if (!s) return false
  // 优先用锁定态问后端筛出的结果；没问过时退回上次解锁记住的隐私源名单
  const keys = hiddenPrivacySites.value ?? cachedPrivacySites()
  if (!keys.length) return false
  if (keys.includes(s)) return true
  const base = s.split('#')[0]
  return !!base && keys.includes(base)
}
