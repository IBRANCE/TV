/**
 * 跨路由的资源缓存（stale-while-revalidate 基础件）。
 *
 * <p><b>为什么需要</b>：路由没有 keep-alive，页面返回时组件会重新挂载
 * （`App.vue` 的 `<RouterView>` 是裸的），而各页面都在挂载时先清空再拉，
 * 于是"返回 = 闪骨架 + 重新请求"。直播页早就有会话缓存（见
 * `views/LiveView.vue` 顶部模块级 `cache`），这里把它抽成公共件，
 * 首页 / 搜索 / 分类 / 详情 / 片库共用。
 *
 * <p><b>为什么放模块作用域</b>：`<script setup>` 顶层的变量是**每个组件实例
 * 一份**，卸载即销毁，缓存永远命不中（LiveView 踩过并写在注释里）。
 *
 * <p><b>语义</b>：只做"记住上一次的结果 + 新鲜期"，不做自动重试、不做持久化。
 * - `cacheGet` 同步取（可能过期，由调用方决定要不要先渲染）
 * - `cachedLoad` 新鲜期内直接返回；过期则去重后重拉；失败时若有旧值回退旧值
 *   （stale-on-error），避免"返回后源抖一下就整页报错"
 * - 容量有界（默认 80 条），按写入顺序淘汰最旧
 */

export interface CacheHit<T> {
  data: T
  /** 写入时间（毫秒时间戳） */
  at: number
  /** 是否还在新鲜期内 */
  fresh: boolean
}

interface Entry {
  data: unknown
  at: number
}

const MAX_ENTRIES = 80
const mem = new Map<string, Entry>()
/** 同一个 key 的并发请求合并成一次（避免首页 + 详情同时打同一接口） */
const inflight = new Map<string, Promise<unknown>>()

export function cacheGet<T>(key: string, ttlMs = 0): CacheHit<T> | null {
  const e = mem.get(key)
  if (!e) return null
  // 命中时把条目移到末尾：Map 的插入顺序就是淘汰顺序（近似 LRU）
  mem.delete(key)
  mem.set(key, e)
  return { data: e.data as T, at: e.at, fresh: ttlMs > 0 ? Date.now() - e.at < ttlMs : false }
}

export function cacheSet<T>(key: string, data: T): void {
  mem.delete(key)
  mem.set(key, { data, at: Date.now() })
  while (mem.size > MAX_ENTRIES) {
    const oldest = mem.keys().next().value
    if (oldest === undefined) break
    mem.delete(oldest)
  }
}

/** 按前缀删除（例如换站点 / 清空缓存） */
export function cacheDrop(prefix: string): void {
  for (const k of [...mem.keys()]) {
    if (k.startsWith(prefix)) mem.delete(k)
  }
}

export interface LoadResult<T> {
  data: T
  /** true = 直接用的缓存（新鲜期内），没有发请求 */
  hit: boolean
  /** true = 请求失败，回退的是过期缓存 */
  stale?: boolean
}

/**
 * 取资源：新鲜期内直接用缓存，否则请求一次。
 *
 * @param force 跳过新鲜期（用户手动刷新 / 后台刷新用）
 * @param ttlMs 新鲜期；0 表示永不过期（每次都要请求，但仍会回退旧值）
 */
export async function cachedLoad<T>(
  key: string,
  ttlMs: number,
  fn: () => Promise<T>,
  opts: { force?: boolean } = {},
): Promise<LoadResult<T>> {
  const hit = cacheGet<T>(key, ttlMs)
  if (hit && hit.fresh && !opts.force) return { data: hit.data, hit: true }

  const running = inflight.get(key)
  if (running) {
    const data = (await running) as T
    return { data, hit: false }
  }

  const p = (async () => {
    try {
      const data = await fn()
      cacheSet(key, data)
      return data
    } finally {
      inflight.delete(key)
    }
  })()
  inflight.set(key, p)
  try {
    return { data: await p, hit: false }
  } catch (e) {
    // 源抖了但手上有旧数据：返回旧值，不把整页打成错误态
    if (hit) return { data: hit.data, hit: true, stale: true }
    throw e
  }
}
