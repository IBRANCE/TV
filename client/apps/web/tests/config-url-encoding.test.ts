import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 2026-12-07 用户问「肥猫新多仓为什么猫窝用不了」。
 *
 * 根因不是加密（ConfigText 早就支持 2423 Hex+AES），而是**中文 path 没有
 * percent-encode**：`https://6296.kstore.vip/多仓` 在 Java 的 HttpURLConnection
 * 里原样进请求行 → 502 fetch failed；Fongmi 的 OkHttp 会自动编码，所以
 * 「影视能用、猫窝连探测都失败」。这里锁住编码入口与本地包条目的识别。
 */
const REPO = join(__dirname, '..', '..', '..', '..')
const readRepo = (rel: string) => readFileSync(join(REPO, rel), 'utf8')

describe('配置地址：中文 path 必须 percent-encode', () => {
  const text = readRepo('server/host/src/shared/core/ConfigText.java')
  // 2026-12-17 图片域搬出 ApiServer → routes/ImageRoutes.java；openAgainst 随域迁移。
  const imageRoutes = readRepo('server/host/src/shared/routes/ImageRoutes.java')

  it('idnUrl 同时处理 IDN 与 path/query 编码', () => {
    expect(text).toContain('public static String idnUrl(String url)')
    expect(text).toContain('encodeTail(out.substring(outAuthEnd))')
    expect(text).toContain('private static String encodeTail(String s)')
    // 已有 %XX 不能被二次编码
    expect(text).toContain("c == '%' && i + 2 < s.length()")
  })

  it('所有抓取入口都经过 idnUrl（含 IP 直连分支）', () => {
    const openAgainst = imageRoutes.slice(imageRoutes.indexOf('private static HttpURLConnection openAgainst'))
    expect(openAgainst.slice(0, 400)).toContain('url = idnUrl(url)')
  })
})

describe('本地包条目：file:// / clan:// 给专门说明', () => {
  // 2026-12-17 配置域已搬到 routes/ConfigRoutes.java（多仓探测的本地协议说明）。
  const server = readRepo('server/host/src/shared/routes/ConfigRoutes.java')

  it('不再把本地协议报成「连不上」', () => {
    expect(server).toContain('lowerUrl.startsWith("file://")')
    expect(server).toContain('lowerUrl.startsWith("clan://")')
    expect(server).toContain('本地包条目（需设备上放好本地包；TV 暂不支持这种协议）')
    expect(server).toContain('.put("local", true)')
  })
})
