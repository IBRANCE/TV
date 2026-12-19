import { ref } from 'vue'

/**
 * 最新发布信息：资产名清单 + 版本 + 客户端更新清单。
 *
 * 下载直链是 `releases/latest/download/<资产名>`——latest 指当前最新 release，
 * 但 `<资产名>` 必须精确命中，GitHub 不支持通配（写 `*` 会 404）。
 * 资产名又带版本（`TV_1.3.10_amd64.deb`），所以：
 *
 *   **用模式匹配 latest release 的真实资产名**，而不是用版本号去猜文件名。
 *   命中就一定能下（名字是从 Release 里读出来的），清单晚同步也不会坏。
 *
 * 三级来源：
 *   1. GitHub API releases/latest 的 assets[] —— 唯一能保证名字正确的一路；
 *   2. Release 里的 packages.json —— 第 1 路被墙时按版本拼（同源清单，客户端也在用）；
 *   3. 都拿不到 → 调用方退回 Releases 页。
 *
 * 单例：同页多处调用只发一次请求。必须在 onMounted 里调 ensureLoaded()，
 * setup 阶段跑会进 SSR，构建时白白请求。
 */
const MANIFEST =
  'https://github.com/IBRANCE/TV/releases/latest/download/packages.json'
const LATEST_API = 'https://api.github.com/repos/IBRANCE/TV/releases/latest'
const RELEASES = 'https://github.com/IBRANCE/TV/releases/latest'

export type Pkg = {
  version?: string
  size?: number
  sha256?: string
  url?: string
}

const assets = ref<string[]>([])
const packages = ref<Record<string, Pkg> | null>(null)
const generatedAt = ref('')
const failed = ref(false)
const version = ref('')
let pending: Promise<void> | null = null

async function loadAssets() {
  const res = await fetch(LATEST_API, { cache: 'no-store' })
  if (!res.ok) throw new Error(`api ${res.status}`)
  const data = await res.json()
  assets.value = (data.assets || []).map((a: { name: string }) => a.name)
  version.value = String(data.tag_name || '').replace(/^release-v/, '')
}

async function loadManifest() {
  const res = await fetch(MANIFEST, { cache: 'no-store' })
  if (!res.ok) throw new Error(`manifest ${res.status}`)
  const data = await res.json()
  packages.value = data.packages || null
  generatedAt.value = (data.generated_at || '').slice(0, 10)
  if (!version.value) {
    version.value =
      data.packages?.['meow-pc']?.version ||
      data.packages?.['meow-tv']?.version ||
      ''
  }
}

async function load() {
  // 并行发：清单给 size / 更新时间，API 给资产名；任一路挂了另一路还能用。
  const results = await Promise.allSettled([loadAssets(), loadManifest()])
  if (results.every((r) => r.status === 'rejected')) failed.value = true
}

/**
 * 按模式取下载链接：
 *   1) latest release 里有匹配的资产 → 用它（名字来自 Release，必然可下）；
 *   2) 否则用清单版本拼（fallback 提供文件名模板）；
 *   3) 都没有 → Releases 页。
 */
function resolve(pattern: RegExp, fallback?: (v: string) => string) {
  const hit = assets.value.find((n) => pattern.test(n))
  if (hit) return `${RELEASES}/download/${hit}`
  const v = version.value
  if (fallback && v) return `${RELEASES}/download/${fallback(v)}`
  return RELEASES
}

/** 表格里展示的文件名：优先真实资产名，其次模板填版本，最后占位。 */
function resolveName(pattern: RegExp, fallback?: (v: string) => string) {
  const hit = assets.value.find((n) => pattern.test(n))
  if (hit) return hit
  const v = version.value
  return fallback && v ? fallback(v) : ''
}

export function useReleaseInfo() {
  function ensureLoaded() {
    if (!pending) pending = load()
    return pending
  }
  return {
    assets,
    packages,
    generatedAt,
    failed,
    version,
    ensureLoaded,
    resolve,
    resolveName,
  }
}
