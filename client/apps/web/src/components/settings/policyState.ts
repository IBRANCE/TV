import { computed, ref } from 'vue'
import { apiBase, fetchPolicy, resolveDns, savePolicy } from '@/api'

/**
 * 后端策略（policy.json）域的共享状态。fetchPolicy 一次回包会同时喂四个域：
 * 网络（DNS/代理）、弹幕源（danmakuApi/order/prefetch）、弹幕缓存配额、源自动检查，
 * 所以这些 ref 集中在这里，由 loadPolicy 统一初始化；各分区子组件按需导入
 * （任务 #3：状态不复制到多处，单一数据源）。
 */
// ---------------------------------------------------------------- 安全 DNS（后端策略）

const safeDns = ref(false)
const dnsProvider = ref('dnspub')
const dnsBusy = ref(false)
const dnsProbe = ref<{ ok: boolean; text: string } | null>(null)

/** 对齐影视仓：关闭 / 腾讯 / 阿里 / 360 / Google，另加 Cloudflare */
const dnsOptions = [
  { value: 'off', label: '关闭' },
  { value: 'dnspub', label: '腾讯 DoH' },
  { value: 'ali', label: '阿里 DoH' },
  { value: '360', label: '360 DoH' },
  { value: 'google', label: 'Google DoH' },
  { value: 'cloudflare', label: 'Cloudflare' },
]

const dnsChoice = computed({
  get: () => (safeDns.value ? dnsProvider.value : 'off'),
  set: (v: string) => {
    if (v === 'off') safeDns.value = false
    else {
      safeDns.value = true
      dnsProvider.value = v
    }
    dnsProbe.value = null
    void savePolicy({ safeDns: safeDns.value, dnsProvider: dnsProvider.value })
  },
})

// ---------------------------------------------------------------- 代理（后端策略）
const proxyUrl = ref('')
/** 后端回显的脱敏值（密码为 ***）；原样提交时不写回，避免把 *** 当密码保存 */
const proxyMasked = ref('')
const proxyBusy = ref(false)
const proxyMsg = ref('')
const proxyMsgOk = ref(false)
/** 原生播放器（TV/iOS）是否也经后端中转；只在配置了代理时有意义 */
const playViaProxy = ref(false)

async function savePlayViaProxy() {
  await savePolicy({ playViaProxy: playViaProxy.value })
}

async function saveProxy() {
  const url = proxyUrl.value.trim()
  // 脱敏值原样回来 = 用户没改代理（含只改了别的设置），不覆盖真实密码
  if (url && url === proxyMasked.value) return
  await savePolicy({ proxy: url ? { url } : null })
  proxyMasked.value = url
  // 后端在代理启用时会让 safeDns 让位；这里同步 UI，避免"两个开关同时亮"。
  if (url && safeDns.value) {
    safeDns.value = false
    await savePolicy({ safeDns: false })
  }
  // 代理清空后播放中转没有意义，一起关掉，避免留下"开了但没代理"的假状态
  if (!url && playViaProxy.value) {
    playViaProxy.value = false
    await savePolicy({ playViaProxy: false })
  }
  proxyMsgOk.value = true
  proxyMsg.value = url ? '已保存，下一次请求生效' : '已关闭代理'
}

async function testProxy() {
  proxyBusy.value = true
  proxyMsg.value = ''
  try {
    const res = await fetch(`${apiBase()}/api/proxy/test`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ url: 'https://www.baidu.com/' }),
    })
    const r = await res.json()
    proxyMsgOk.value = Boolean(r.ok)
    proxyMsg.value = r.ok
      ? `通过 ${r.proxyType || '直连'} · ${r.ms}ms · HTTP ${r.code}`
      : `失败：${r.error || '未知原因'}`
  } catch (e) {
    proxyMsgOk.value = false
    proxyMsg.value = '测试失败：' + String(e)
  } finally {
    proxyBusy.value = false
  }
}

async function loadPolicy() {
  try {
    const p = await fetchPolicy()
    safeDns.value = Boolean(p.safeDns)
    if (typeof p.dnsProvider === 'string' && p.dnsProvider) dnsProvider.value = p.dnsProvider
    const po = (p as any).proxy
    proxyUrl.value = po && typeof po.url === 'string' ? po.url : ''
    proxyMasked.value = proxyUrl.value
    playViaProxy.value = p.playViaProxy === true
    if (proxyUrl.value) {
      try {
        const health = await (await fetch(`${apiBase()}/api/health`)).json()
      } catch {
      }
    }
    if (typeof p.danmakuApi === 'string') danmakuApi.value = p.danmakuApi
    // 后端的缺省值也是 true（腾讯时间轴问题已修，2026-11-02），
    // 所以 undefined 要当成 true，而不是 false。
    danmakuTencent.value = p.danmakuTencent !== false
    if (Array.isArray(p.danmakuOrder) && p.danmakuOrder.length) {
      orderFirst.value = p.danmakuOrder[0] === 'aggregator' ? 'aggregator' : 'builtin'
    } else if (typeof p.danmakuApi === 'string' && p.danmakuApi.trim()) {
      /*
       * 没有显式顺序、但已经配置了 danmu_api：默认「弹幕 API 优先」。
       * 否则首播的并发抢占几乎总是内置直连先到（1–3s vs 7–10s），
       * 用户会以为 danmu_api 没生效（2026-11-09 与后端注释对齐）。
       */
      orderFirst.value = 'aggregator'
    }
    // 预取：缺省开（undefined 要当成 true）
    prefetchOn.value = p.danmakuPrefetch !== false
    if (typeof p.danmakuPrefetchLead === 'number' && p.danmakuPrefetchLead >= 10) {
      prefetchLead.value = p.danmakuPrefetchLead
    }
    // 弹幕缓存配额/淘汰（缺省 200MB + lru，与后端一致）
    if (typeof p.danmakuCacheQuotaMb === 'number') {
      danmakuQuotaMb.value = p.danmakuCacheQuotaMb
    }
    if (p.danmakuCacheEvictMode === 'off' || p.danmakuCacheEvictMode === 'lru') {
      danmakuEvictMode.value = p.danmakuCacheEvictMode
    }
    // 源更新定时检查（默认关闭，只提示不自动应用）
    const sac = (p as any).sourceAutoCheck
    sourceAutoCheck.value = Boolean(sac && sac.enabled)
  } catch {
    /* 后端未连上时保持默认 */
  }
}

/* ---------------------------------------------------------------- 弹幕源 */

/**
 * 自定义弹幕 API（danmu_api 或兼容站）。
 *
 * 填了之后后端会把它排在内置源之前优先尝试，多个地址用换行分隔。
 * 例：http://192.168.1.10:9321/87654321
 */
const danmakuApi = ref('')
const danmakuTencent = ref(true)

/**
 * 自动播放时先用谁。
 *
 * <p><b>为什么给个开关而不是写死</b>（2026-11-02 用户要求）：
 * 内置直连（爱奇艺/腾讯）拿的是官方原始弹幕，但只覆盖两个平台；
 * 自建 danmu_api 覆盖 20+ 平台，对同一部剧常有更全的分集。谁更准
 * 取决于用户装了什么、看的什么剧，写死任何一方都不对。
 *
 * <p>对应 policy.json 的 `danmakuOrder` 数组（后端按数组顺序降级）。
 * `builtin` → `["iqiyi","tencent","aggregator"]`；
 * `aggregator` → `["aggregator","iqiyi","tencent"]`。
 */
const orderFirst = ref<'builtin' | 'aggregator'>('builtin')
/**
 * 下集弹幕预取（2026-11-02 用户要求）。
 *
 * <p>触发公式由前端算：`min(片尾标记, 时长) - 提前量`。
 * 提前量给用户调，是因为它取决于用户的上游有多慢：
 *   · 只用内置源（1–3 秒）→ 60 秒就够
 *   · 用 danmu_api（7–12 秒）→ 180 秒（默认）留足余量
 */
const prefetchOn = ref(true)
const prefetchLead = ref(180)
const danmakuSaving = ref(false)
const danmakuMsg = ref('')

async function saveDanmakuApi() {
  danmakuSaving.value = true
  danmakuMsg.value = ''
  try {
    const order =
      orderFirst.value === 'aggregator'
        ? ['aggregator', 'iqiyi', 'tencent']
        : ['iqiyi', 'tencent', 'aggregator']
    await savePolicy({
      danmakuApi: danmakuApi.value.trim(),
      danmakuTencent: danmakuTencent.value,
      danmakuOrder: order,
      danmakuPrefetch: prefetchOn.value,
      danmakuPrefetchLead: prefetchLead.value,
    })
    danmakuMsg.value = '已保存'
  } catch (e: any) {
    danmakuMsg.value = e?.message || String(e)
  } finally {
    danmakuSaving.value = false
  }
}

async function probeDns() {
  if (!safeDns.value) {
    dnsProbe.value = { ok: false, text: '安全 DNS 已关闭，当前使用系统解析' }
    return
  }
  dnsBusy.value = true
  dnsProbe.value = null
  try {
    const r = await resolveDns('ppvod01.kqgfbs.com', dnsProvider.value)
    dnsProbe.value = r.ip
      ? { ok: true, text: `${r.host} → ${r.ip}${r.cached ? '（缓存）' : ''}` }
      : { ok: false, text: r.msg || '未解析到 A 记录' }
  } catch (e: any) {
    dnsProbe.value = { ok: false, text: e?.message || String(e) }
  } finally {
    dnsBusy.value = false
  }
}

/**
 * 弹幕缓存配额与淘汰（policy.json 的 danmakuCacheQuotaMb /
 * danmakuCacheEvictMode）。语义与视频缓存那对完全一致，只是单位用 MB
 * —— 弹幕一集才 ~1.4MB，用 GB 会全是小数。
 */
const danmakuQuotaMb = ref(200)
const danmakuEvictMode = ref<'lru' | 'off'>('lru')
const dmQuotaMsg = ref('')

const sourceAutoCheck = ref(false)

export { dnsChoice, dnsBusy, dnsProbe, dnsOptions, proxyUrl, proxyMasked, proxyBusy, proxyMsg, proxyMsgOk, saveProxy, testProxy, probeDns, loadPolicy, danmakuApi, danmakuTencent, orderFirst, prefetchOn, prefetchLead, danmakuSaving, danmakuMsg, saveDanmakuApi, danmakuQuotaMb, danmakuEvictMode, dmQuotaMsg, sourceAutoCheck }
