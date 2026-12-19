import { useAppStore } from '@/stores/app'

/**
 * 站点 key → 展示名（2026-11-30）。
 *
 * <p><b>为什么需要</b>：历史/收藏落盘时写的是 `siteName`，而那个值来自
 * 写入那一刻的 `store.currentSite?.name`；站点表还没加载完（或老版本还没
 * 这个字段）时就会退化成 key —— 于是列表里出现 `AppRJ`、`Douban` 这类
 * 内部标识。这些记录**不会自愈**（跟缺封面的老历史同一个问题），
 * 只能在显示时按现在的站点表纠正一次。
 *
 * <p>多实例站点的 key 形如 `Bili#2`，站点表里只有 `Bili` —— 前缀匹配一次。
 */
export function useSiteName() {
  const store = useAppStore()

  // 站点表为空时补拉一次。store.boot() 幂等（loading 期间不会重复请求），
  // 且这里不 await：名字先按现有数据渲染，拿到表后 computed 自动重算。
  if (!store.sites.length && !store.loading) void store.boot()

  return (key: string, fallback?: string): string => {
    const k = String(key || '')
    if (!k) return String(fallback || '')
    const base = k.split('#')[0]
    const hit = store.sites.find((s) => s.key === base)
    return hit?.name || fallback || k
  }
}
