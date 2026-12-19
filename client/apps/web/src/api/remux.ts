/**
 * 可拖动版（remux）的 API 封装。
 *
 * 后端 `/api/remux` 把在线源 `-c copy` 成单文件渐进式 MP4，
 * 浏览器用普通 `<video src>` 播它就能 seek —— 绕开 webkit2gtk 那套不能定位的 MSE。
 *
 * 单独成模块是为了能在 vitest 里 mock fetch 测完整流程，不用挂载播放页。
 */

export interface RemuxResult {
  state: 'running' | 'ready' | 'failed' | 'missing'
  id: string
  url: string
  bytes: number
  error?: string
}

function base(apiBase: string): string {
  return apiBase.replace(/\/+$/, '')
}

function asResult(x: unknown): RemuxResult {
  const o = (x && typeof x === 'object' ? x : {}) as Record<string, unknown>
  return {
    state: (['running', 'ready', 'failed', 'missing'].includes(String(o.state))
      ? o.state
      : 'missing') as RemuxResult['state'],
    id: String(o.id || ''),
    url: String(o.url || ''),
    bytes: Number(o.bytes) || 0,
    error: o.error ? String(o.error) : undefined,
  }
}

/** 发起转封装；同一个 url+header 后端会复用在跑的任务或已完成的产物。 */
export async function startRemux(
  api: string,
  url: string,
  header?: Record<string, string> | string | null,
): Promise<RemuxResult> {
  const r = await fetch(`${base(api)}/api/remux`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ url, header: header ?? null }),
  })
  if (!r.ok) throw new Error(`转封装请求失败：HTTP ${r.status}`)
  return asResult(await r.json())
}

/** 轮询进度。ready 时 url 指向支持 Range 的 MP4；failed 时 error 有原因。 */
export async function remuxStatus(api: string, id: string): Promise<RemuxResult> {
  const r = await fetch(`${base(api)}/api/remux/status?id=${encodeURIComponent(id)}`)
  if (!r.ok) throw new Error(`查询进度失败：HTTP ${r.status}`)
  return asResult(await r.json())
}
