// Park 源宿主（原型）：把 Hentai-Park 的 assets/sources/*.js 跑在 Node 里。
//
// 源格式：`Park.register({ key, name, feeds, search, detail, play/videos, ... })`
// 宿主契约（从 101 个源统计得出）：
//   Park.error / Park.html{parse,text,attr,strip,unescape,paragraphs}
//   Park.url{parse,site,response} / Park.utils{...} / Park.crypto{...} / Park.comments
//   实例上：this.BASE / this.config / this.store / this.http{get,post,ensureOk} / this.getPage
//
// 与 drpy 的差别：Hentai-Park 的源用标准 DOM（querySelector/getAttribute/closest），
// 不是 drpy 的 pdfh/pdfa，所以这里用 linkedom 提供真 DOM。

const fs = require('fs')
const crypto = require('crypto')
const { parseHTML } = require('linkedom')

class ParkError extends Error {
  constructor(code, message, extra) {
    super(message || code)
    this.code = code
    if (extra && typeof extra === 'object') Object.assign(this, extra)
  }
}

const hexToBuf = (h) => Buffer.from(String(h || ''), 'hex')

function createPark() {
  const registry = new Map()

  const Park = {
    __pending: null,
    error(code, message, extra) {
      throw new ParkError(code, message, extra)
    },
    register(def) {
      if (!def || !def.key) throw new ParkError('CONFIG', 'register 缺少 key')
      registry.set(def.key, def)
      Park.__pending = def
      return def
    },
    enableUpdateSubscriptions() {},
    /*
     * 域名解析器：上游 feed 站（feedheiliao/feedmrds/feed51cg）用
     * Park.createDomainResolver({initialOrigin, accept, discover, verify})。
     * 原来只是 stub（resolve/domains，没有 request），源脚本调
     * resolver.request 直接 "is not a function"，整站不可用。
     * 这里按源脚本的用法实现：discover 返回候选 origin，request 依次试、
     * verify 校验页面，命中后记住当前 origin。
     */
    createDomainResolver(opts) {
      const o = opts || {}
      let current = String(o.initialOrigin || '')
      let ready = false
      const candidates = []
      const resolver = {
        get origin() { return current },
        get domains() { return [current, ...candidates].filter(Boolean) },
        resolve() { return current || null },
        async ensure(http) {
          if (ready) return current
          ready = true
          if (typeof o.discover !== 'function') return current
          try {
            const list = await o.discover(http)
            for (const item of (Array.isArray(list) ? list : [])) {
              try {
                const u = new URL(String(item))
                if (u.protocol !== 'https:') continue
                if (typeof o.accept === 'function' && !o.accept(u.origin)) continue
                if (u.origin !== current) candidates.push(u.origin)
              } catch (_) { /* 非法候选跳过 */ }
            }
          } catch (_) { /* discover 失败保留 initialOrigin */ }
          return current
        },
        async request(plugin, path, reqOpts) {
          const http = plugin && plugin.http
          if (!http) throw new ParkError('CONFIG', 'resolver.request 缺少 http')
          await resolver.ensure(http)
          const bases = [current, ...candidates].filter(Boolean)
          let last = null
          for (const base of bases) {
            const url = /^https?:\/\//i.test(String(path)) ? String(path) : new URL(String(path), base).href
            try {
              const response = await http.get(url, reqOpts || {})
              if (!response || !response.ok) {
                last = new ParkError('HTTP', 'HTTP ' + ((response && response.status) || '?'))
                continue
              }
              if (reqOpts && reqOpts.verify === true && typeof o.verify === 'function'
                  && !o.verify(response.body)) {
                last = new ParkError('PARSE', '页面校验失败')
                continue
              }
              current = base
              return { response, origin: base }
            } catch (e) {
              last = e
            }
          }
          throw last || new ParkError('HTTP', '域名解析失败')
        },
      }
      return resolver
    },
    createVoiceArchive() {
      return null
    },

    html: {
      parse(html) {
        return parseHTML(String(html == null ? '' : html)).document
      },
      text(el) {
        if (!el) return ''
        if (typeof el === 'string') return el
        return String(el.textContent || '').replace(/\s+/g, ' ').trim()
      },
      attr(el, name) {
        return el && typeof el.getAttribute === 'function' ? el.getAttribute(name) : null
      },
      unescape(s) {
        return String(s == null ? '' : s)
          .replace(/&amp;/g, '&')
          .replace(/&lt;/g, '<')
          .replace(/&gt;/g, '>')
          .replace(/&quot;/g, '"')
          .replace(/&#39;|&#x27;/g, "'")
          .replace(/&nbsp;/g, ' ')
          .replace(/&#(\d+);/g, (_, n) => String.fromCodePoint(Number(n)))
          .replace(/&#x([0-9a-f]+);/gi, (_, n) => String.fromCodePoint(parseInt(n, 16)))
      },
      strip(html) {
        return Park.html
          .unescape(String(html == null ? '' : html).replace(/<[^>]*>/g, ' '))
          .replace(/\s+/g, ' ')
          .trim()
      },
      paragraphs(el) {
        if (!el) return []
        const out = []
        const ps = typeof el.querySelectorAll === 'function' ? el.querySelectorAll('p') : []
        if (ps.length) {
          for (const p of ps) {
            const t = Park.html.text(p)
            if (t) out.push(t)
          }
        } else {
          const t = Park.html.text(el)
          if (t) out.push(t)
        }
        return out
      },
    },

    url: {
      // href 绝对化 + 协议/凭据/域名白名单校验；非法返回 null（源里普遍用 `?.href || ''`）
      parse(href, base, domains) {
        try {
          const u = new URL(String(href), base || undefined)
          if (u.protocol !== 'http:' && u.protocol !== 'https:') return null
          if (u.username || u.password) return null
          if (domains && domains.length) {
            const ok = domains.some((d) => {
              const dd = String(d || '').toLowerCase()
              return dd && (u.hostname === dd || u.hostname.endsWith('.' + dd))
            })
            if (!ok) return null
          }
          return u
        } catch (_) {
          return null
        }
      },
      site(plugin, href) {
        const base = plugin && (plugin.BASE || plugin.homepage)
        const u = Park.url.parse(href, base)
        if (!u || !base) return null
        try {
          if (u.origin !== new URL(base).origin) return null
        } catch (_) {
          return null
        }
        return u
      },
      // 签名是 (plugin, response, fallbackUrl)：拿重定向后的最终地址，
      // 校验同域后返回 URL。xhamster 的 page() 直接读 `.href`，返回 null 会崩。
      response(plugin, resp, fallback) {
        const base = plugin && (plugin.BASE || plugin.homepage)
        const loc = (resp && resp.url) || fallback
        if (!loc) return null
        const u = Park.url.parse(loc, base)
        if (!u) return null
        try {
          if (base && u.origin !== new URL(base).origin) return null
        } catch (_) {
          /* base 非法时不做同域校验 */
        }
        return u
      },
    },

    utils: {
      toInt(v) {
        const n = parseInt(String(v == null ? '' : v).replace(/[^\d-]/g, ''), 10)
        return Number.isFinite(n) ? n : 0
      },
      toFloat(v) {
        const n = parseFloat(String(v == null ? '' : v).replace(/[^\d.-]/g, ''))
        return Number.isFinite(n) ? n : 0
      },
      parseCount(v) {
        const s = String(v == null ? '' : v).replace(/,/g, '').trim()
        const m = /([\d.]+)\s*([kKmM万億亿]?)/.exec(s)
        if (!m) return 0
        const n = parseFloat(m[1])
        if (!Number.isFinite(n)) return 0
        const unit = m[2].toLowerCase()
        if (unit === 'k') return Math.round(n * 1000)
        if (unit === 'm') return Math.round(n * 1e6)
        if (unit === '万') return Math.round(n * 1e4)
        if (unit === '億' || unit === '亿') return Math.round(n * 1e8)
        return Math.round(n)
      },
      formatDate(v) {
        return String(v == null ? '' : v)
      },
      lruMap(limit) {
        const m = new Map()
        const max = Math.max(1, Number(limit) || 100)
        return {
          get: (k) => m.get(k),
          set(k, v) {
            m.delete(k)
            m.set(k, v)
            if (m.size > max) m.delete(m.keys().next().value)
            return v
          },
          has: (k) => m.has(k),
          delete: (k) => m.delete(k),
          clear: () => m.clear(),
          get size() {
            return m.size
          },
        }
      },
      async mapLimit(items, limit, fn) {
        const arr = Array.from(items || [])
        const n = Math.max(1, Number(limit) || 1)
        const out = new Array(arr.length)
        let i = 0
        const worker = async () => {
          while (i < arr.length) {
            const idx = i++
            out[idx] = await fn(arr[idx], idx)
          }
        }
        await Promise.all(Array.from({ length: Math.min(n, arr.length) }, worker))
        return out
      },
      rateLimiter() {
        return (fn) => fn()
      },
    },

    crypto: {
      async md5Hex(v) {
        const one = (s) => crypto.createHash('md5').update(String(s)).digest('hex')
        return Array.isArray(v) ? v.map(one) : one(v)
      },
      async sha256Hex(v) {
        const one = (s) => crypto.createHash('sha256').update(String(s)).digest('hex')
        return Array.isArray(v) ? v.map(one) : one(v)
      },
      async randomBytes(n) {
        return new Uint8Array(crypto.randomBytes(Number(n) || 12))
      },
      // 入参/出参都是 hex 字符串（源里 this.hex() 先转成 hex）；返回值末尾拼 16 字节 tag
      async aesGcmEncrypt(hexData, hexKey, hexIv, hexAad) {
        const c = crypto.createCipheriv('aes-256-gcm', hexToBuf(hexKey), hexToBuf(hexIv))
        if (hexAad) c.setAAD(hexToBuf(hexAad))
        const enc = Buffer.concat([c.update(hexToBuf(hexData)), c.final()])
        return new Uint8Array(Buffer.concat([enc, c.getAuthTag()]))
      },
      async aesGcmDecrypt(hexData, hexKey, hexIv, hexAad) {
        const buf = hexToBuf(hexData)
        const tag = buf.subarray(buf.length - 16)
        const data = buf.subarray(0, buf.length - 16)
        const d = crypto.createDecipheriv('aes-256-gcm', hexToBuf(hexKey), hexToBuf(hexIv))
        if (hexAad) d.setAAD(hexToBuf(hexAad))
        d.setAuthTag(tag)
        return new Uint8Array(Buffer.concat([d.update(data), d.final()]))
      },
    },

    comments: {
      html(s) {
        return String(s == null ? '' : s)
          .replace(/<script[\s\S]*?<\/script>/gi, '')
          .replace(/<style[\s\S]*?<\/style>/gi, '')
          .replace(/\son\w+\s*=\s*"[^"]*"/gi, '')
          .replace(/\son\w+\s*=\s*'[^']*'/gi, '')
      },
      url(href, base) {
        const u = Park.url.parse(href, base)
        return u ? u.href : null
      },
    },
  }

  return { Park, registry }
}

// 源文件是裸脚本（Park.register(...)），不是模块：包一层函数执行
function loadSource(Park, file) {
  const code = fs.readFileSync(file, 'utf8')
  const fn = new Function('Park', 'console', code + '\n;return Park.__pending;')
  return fn(Park, console)
}

function makeInstance(def, opts = {}) {
  const inst = Object.create(def)
  inst.BASE = def.BASE || def.homepage
  inst.config = Object.assign({}, opts.config)
  // 源级默认请求头（年龄门 Cookie、固定 UA 等），由 parkrt 的 sources.json 提供
  const defaultHeaders = Object.assign({}, opts.headers)
  const store = new Map()
  inst.store = {
    get: (k) => store.get(k),
    set: (k, v) => {
      store.set(k, v)
      return v
    },
    delete: (k) => store.delete(k),
  }

  const fetchImpl = opts.fetch || globalThis.fetch

  async function doFetch(url, o = {}) {
    const u = new URL(String(url))
    if (o.params) {
      for (const [k, v] of Object.entries(o.params)) {
        if (v !== undefined && v !== null) u.searchParams.set(k, String(v))
      }
    }
    const ctrl = new AbortController()
    const timer = setTimeout(() => ctrl.abort(), Number(o.timeout) || 20000)
    // 先铺源级默认头，再叠本次调用的头（本次优先）
    const headers = Object.assign({}, defaultHeaders, o.headers)
    let body
    if (o.json !== undefined) {
      body = JSON.stringify(o.json)
      if (!Object.keys(headers).some((h) => h.toLowerCase() === 'content-type')) {
        headers['Content-Type'] = 'application/json'
      }
    } else if (o.body !== undefined) {
      body = o.body
    }
    try {
      const r = await fetchImpl(u.href, {
        method: o.method || (body !== undefined ? 'POST' : 'GET'),
        headers,
        body,
        redirect: o.redirect || 'follow',
        signal: ctrl.signal,
      })
      const text = await r.text()
      const resp = {
        ok: r.ok,
        status: r.status,
        body: text,
        url: r.url,
        // 源脚本普遍写 res.json()/res.text()（宿主原来只有 body 字段）
        json() { return JSON.parse(text) },
        text() { return text },
        // 兼容 Headers 对象（fetch）与普通对象（sync-fetch 适配层）：
        // Object.fromEntries 只吃可迭代的 entries，普通对象会抛
        // "object is not iterable"（iOS/TV 的 sync-fetch 路径实测）。
        headers: (function () {
          const out = {}
          try {
            if (r.headers && typeof r.headers.forEach === 'function') {
              r.headers.forEach((v, k) => { out[k] = v })
            } else if (r.headers) {
              Object.assign(out, r.headers)
            }
          } catch (_) { /* 头不可读时留空 */ }
          return out
        })(),
        json() {
          try {
            return JSON.parse(text)
          } catch (_) {
            throw new ParkError('PARSE', 'JSON 解析失败')
          }
        },
      }
      return resp
    } finally {
      clearTimeout(timer)
    }
  }

  inst.http = {
    get: (url, o) => doFetch(url, o),
    post: (url, o) => doFetch(url, Object.assign({}, o, { method: 'POST' })),
    /*
     * json/text：上游源脚本大量直接调 this.http.json(url, {params, json})，
     * 宿主原来只给了 get/post，报 "this.http.json is not a function"，
     * 一批站（danbooru/nhentai/galgamex/kungal/pornpics…）整站不可用。
     * doFetch 已支持 params/json 选项，这里只补"发请求 + 校验 + 解析"。
     */
    async json(url, o) {
      const r = await doFetch(url, o)
      inst.http.ensureOk(r)
      try {
        return JSON.parse(r.body)
      } catch (_) {
        throw new ParkError('PARSE', 'JSON 解析失败: ' + String(r.body || '').slice(0, 80))
      }
    },
    async text(url, o) {
      const r = await doFetch(url, o)
      inst.http.ensureOk(r)
      return r.body
    },
    /*
     * request({url, ...opts})：部分源（storiesonline 等）按对象传参，
     * 原来只有 get/post，报 "source.http.request is not a function"。
     */
    async request(o) {
      const opts = o || {}
      const url = opts.url
      if (!url) throw new ParkError('CONFIG', 'http.request 缺少 url')
      return doFetch(url, opts)
    },
    ensureOk(resp) {
      if (!resp || !resp.ok) {
        const status = resp && resp.status
        throw new ParkError(status === 404 ? 'NOT_FOUND' : 'HTTP', 'HTTP ' + (status || '?'), { status })
      }
      return resp
    },
  }

  inst.getPage = async (url, o = {}) => {
    const r = await inst.http.get(url, o)
    inst.http.ensureOk(r)
    return { doc: parseHTML(r.body).document, html: r.body, url: r.url }
  }

  return inst
}

module.exports = { createPark, loadSource, makeInstance, ParkError }
