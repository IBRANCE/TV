// HGhubX v1 宿主原语（hgx-engine 专用）
//
// HGhubX 的源是**命令式 JS**：拿 `host.fetch` 同步取页、自己解析 DOM 字符串、
// 读 `host.storage` 做 KV、可能用 `host.crypto` 解接口签名。它既不是 drpy 规则
// （var rule），也不是 Park 的 `Park.register` 插件，所以在 drpy 进程里单开
// 第三个引擎（见 site/docs/dev/source-runtimes.md 的 B 方案）。
//
// 本文件只做"宿主能力"这一层，动作映射在 hgx-engine.js。
//
// ★ 安全边界（如实记录）：
//   包代码跑在 `vm` 上下文里，语法上看不到 require/process/Buffer，但 **vm 不是
//   安全沙箱**（`host.fetch.constructor` 这类路能摸回宿主 realm）。v1 的前提是
//   "源包可信度 = 源镜像可信度"（上游同样不验签）。真要跑不可信包，需要子进程隔离，
//   不在 v1 范围。

'use strict'

const fs = require('fs')
const path = require('path')
const net = require('net')
const crypto = require('crypto')
const { parseHTML } = require('linkedom')
const { syncRequest } = require('./sync-http')

/** 单次响应上限（上游规范 2 MiB） */
const MAX_RESPONSE_BYTES = 2 * 1024 * 1024
/** htmlQuery 返回节点数上限（防止大页面把结果序列化爆掉） */
const MAX_NODES = 200
/** 单节点文本上限 */
const MAX_NODE_TEXT = 8 * 1024
/** storage 配额：64 键 / 单值 32 KiB（上游规范） */
const STORAGE_MAX_KEYS = 64
const STORAGE_MAX_VALUE = 32 * 1024
/**
 * 单次 fetch 的硬上限。
 *
 * ★ 为什么是 6 秒而不是包自带的 15 秒：后端 `SCRIPT_RUNTIME_TIMEOUT_MS = 8s`，
 *   而宿主侧同步 HTTP 是**不可中断**的（阻塞在 C 里，vm 的 timeout 掐不到），
 *   给包 15 秒只会让后端先超时、用户白等，错误信息还是"运行时超时"。
 */
const FETCH_TIMEOUT_MAX = 6000

/** 测试与内网部署用：允许 http 源（默认只认 https） */
const ALLOW_HTTP = (process.env.HGX_ALLOW_HTTP || '').trim() === '1'
/** 测试与内网部署用：允许私网地址（默认拒绝） */
const ALLOW_PRIVATE = (process.env.HGX_ALLOW_PRIVATE || '').trim() === '1'

const HOST_VERSION = '1.0.0'

/** 私网 / 保留地址判定：SSRF 的第一道闸 */
function isPrivateHost(hostname) {
  const h = String(hostname || '').toLowerCase().replace(/^\[|\]$/g, '')
  if (!h) return true
  if (h === 'localhost' || h.endsWith('.localhost')) return true
  if (h.endsWith('.local') || h.endsWith('.internal')) return true
  if (net.isIP(h) === 4) {
    const p = h.split('.').map(Number)
    if (p[0] === 10 || p[0] === 127 || p[0] === 0) return true
    if (p[0] === 169 && p[1] === 254) return true
    if (p[0] === 172 && p[1] >= 16 && p[1] <= 31) return true
    if (p[0] === 192 && p[1] === 168) return true
    if (p[0] === 100 && p[1] >= 64 && p[1] <= 127) return true
    return false
  }
  if (net.isIP(h) === 6) {
    if (h === '::1' || h === '::') return true
    if (/^f[cd][0-9a-f]{2}:/.test(h)) return true
    if (/^fe[89ab][0-9a-f]:/.test(h)) return true
    return false
  }
  return false
}

/** base64 / hex / 原文都认，按目标长度归一化密钥 */
function keyBuffer(key, bytes) {
  if (Buffer.isBuffer(key)) return key.length === bytes ? key : null
  const s = String(key == null ? '' : key)
  if (/^[0-9a-fA-F]+$/.test(s) && s.length === bytes * 2) return Buffer.from(s, 'hex')
  const b64 = Buffer.from(s, 'base64')
  if (b64.length === bytes) return b64
  const raw = Buffer.from(s, 'utf8')
  if (raw.length === bytes) return raw
  return null
}

function ivBuffer(iv, bytes) {
  const buf = keyBuffer(iv, bytes)
  if (!buf) throw new Error('host.crypto: IV 长度必须是 ' + bytes + ' 字节（base64/hex/原文）')
  return buf
}

function cryptoApi() {
  return {
    sha256(v) {
      return crypto.createHash('sha256').update(String(v == null ? '' : v), 'utf8').digest('hex')
    },
    sha1(v) {
      return crypto.createHash('sha1').update(String(v == null ? '' : v), 'utf8').digest('hex')
    },
    md5(v) {
      return crypto.createHash('md5').update(String(v == null ? '' : v), 'utf8').digest('hex')
    },
    hmacSha256(key, data) {
      return crypto.createHmac('sha256', String(key == null ? '' : key))
        .update(String(data == null ? '' : data), 'utf8').digest('hex')
    },
    randomBytes(n) {
      const len = Math.max(1, Math.min(Number(n) || 16, 256))
      return crypto.randomBytes(len).toString('hex')
    },
    base64Encode(v) {
      return Buffer.from(String(v == null ? '' : v), 'utf8').toString('base64')
    },
    base64Decode(v) {
      return Buffer.from(String(v == null ? '' : v), 'base64').toString('utf8')
    },
    aesGcmEncrypt(key, iv, plain, aad) {
      const k = keyBuffer(key, 32) || keyBuffer(key, 24) || keyBuffer(key, 16)
      if (!k) throw new Error('host.crypto: AES 密钥必须是 16/24/32 字节（base64/hex/原文）')
      const c = crypto.createCipheriv('aes-' + (k.length * 8) + '-gcm', k, ivBuffer(iv, 12))
      if (aad) c.setAAD(Buffer.from(String(aad), 'utf8'))
      const enc = Buffer.concat([c.update(Buffer.from(String(plain == null ? '' : plain), 'utf8')), c.final()])
      return { ciphertext: enc.toString('base64'), tag: c.getAuthTag().toString('base64') }
    },
    aesGcmDecrypt(key, iv, ciphertext, tag, aad) {
      const k = keyBuffer(key, 32) || keyBuffer(key, 24) || keyBuffer(key, 16)
      if (!k) throw new Error('host.crypto: AES 密钥必须是 16/24/32 字节（base64/hex/原文）')
      const d = crypto.createDecipheriv('aes-' + (k.length * 8) + '-gcm', k, ivBuffer(iv, 12))
      if (aad) d.setAAD(Buffer.from(String(aad), 'utf8'))
      d.setAuthTag(Buffer.from(String(tag == null ? '' : tag), 'base64'))
      return Buffer.concat([d.update(Buffer.from(String(ciphertext == null ? '' : ciphertext), 'base64')), d.final()])
        .toString('utf8')
    },
  }
}

/** 把 linkedom 节点裁成可 JSON 化的小对象（上游规范：返回受限节点，不是真 DOM） */
function describeNode(el) {
  const attrs = {}
  try {
    const list = el.attributes || []
    for (let i = 0; i < list.length; i++) attrs[list[i].name] = String(list[i].value)
  } catch (_) {
    /* 没有 attributes 就留空 */
  }
  let text = ''
  try {
    text = String(el.textContent || '').replace(/\s+/g, ' ').trim()
  } catch (_) {
    /* ignore */
  }
  if (text.length > MAX_NODE_TEXT) text = text.slice(0, MAX_NODE_TEXT)
  let html = ''
  try {
    html = String(el.outerHTML || '')
  } catch (_) {
    /* ignore */
  }
  if (html.length > MAX_NODE_TEXT) html = html.slice(0, MAX_NODE_TEXT)
  return {
    tag: String((el.tagName || '') + '').toLowerCase(),
    text,
    html,
    attrs,
    href: attrs.href || '',
    src: attrs.src || attrs['data-src'] || attrs['data-original'] || '',
  }
}

function headerMap(res) {
  const out = {}
  try {
    res.headers.forEach((v, k) => {
      out[String(k).toLowerCase()] = String(v)
    })
  } catch (_) {
    /* 不可枚举就留空 */
  }
  return out
}

/** storage 文件名：id 已过白名单，这里再兜一次，防 ../ */
function safeName(id) {
  return String(id || '').replace(/[^A-Za-z0-9._-]/g, '_').slice(0, 128) || 'pack'
}

function makeStorage(id, stateDir) {
  const dir = stateDir
  const file = path.join(dir, safeName(id) + '.json')
  let data = {}
  try {
    if (fs.existsSync(file)) {
      const parsed = JSON.parse(fs.readFileSync(file, 'utf8'))
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) data = parsed
    }
  } catch (e) {
    console.warn('[hgx] storage 读取失败，按空处理 ' + file + ': ' + (e && e.message))
  }

  function flush() {
    try {
      fs.mkdirSync(dir, { recursive: true })
      const tmp = file + '.' + process.pid + '.' + Date.now() + '.tmp'
      fs.writeFileSync(tmp, JSON.stringify(data), 'utf8')
      fs.renameSync(tmp, file)
    } catch (e) {
      throw new Error('host.storage 写入失败：' + (e && e.message))
    }
  }

  return {
    get(key) {
      const k = String(key == null ? '' : key)
      return Object.prototype.hasOwnProperty.call(data, k) ? data[k] : undefined
    },
    getItem(key) {
      return this.get(key)
    },
    set(key, value) {
      const k = String(key == null ? '' : key)
      if (!k) throw new Error('host.storage: key 不能为空')
      if (k.length > 128) throw new Error('host.storage: key 超过 128 字符')
      const v = value == null ? '' : String(value)
      if (Buffer.byteLength(v, 'utf8') > STORAGE_MAX_VALUE) {
        throw new Error('host.storage: 单值超过 ' + Math.round(STORAGE_MAX_VALUE / 1024) + ' KiB')
      }
      if (!Object.prototype.hasOwnProperty.call(data, k) && Object.keys(data).length >= STORAGE_MAX_KEYS) {
        throw new Error('host.storage: 键数超过 ' + STORAGE_MAX_KEYS + ' 上限')
      }
      data[k] = v
      flush()
    },
    setItem(key, value) {
      return this.set(key, value)
    },
    remove(key) {
      const k = String(key == null ? '' : key)
      if (Object.prototype.hasOwnProperty.call(data, k)) {
        delete data[k]
        flush()
      }
    },
    removeItem(key) {
      return this.remove(key)
    },
    keys() {
      return Object.keys(data)
    },
    clear() {
      data = {}
      flush()
    },
  }
}

/**
 * 建一个包的宿主对象。
 *
 * @param {{id:string, manifest:object}} pack 已校验的包
 * @param {{stateDir:string}} opts
 */
function createHost(pack, opts) {
  const manifest = (pack && pack.manifest) || {}
  const id = String((pack && pack.id) || manifest.id || '')
  const network = manifest.network || {}
  const origins = []
  for (const key of ['origins', 'mediaOrigins', 'publishOrigins']) {
    const list = network[key]
    if (!Array.isArray(list)) continue
    for (const one of list) {
      try {
        origins.push(new URL(String(one)))
      } catch (_) {
        /* 非法 origin 直接忽略：宁可少放行 */
      }
    }
  }

  function assertAllowed(raw, what) {
    let u
    try {
      u = new URL(String(raw))
    } catch (e) {
      throw new Error(what + ': 不是合法 URL（' + raw + '）')
    }
    if (u.username || u.password) throw new Error(what + ': 不允许 URL 里带凭据')
    if (u.protocol !== 'https:' && !(ALLOW_HTTP && u.protocol === 'http:')) {
      throw new Error(what + ': 只允许 https（' + u.protocol + '//' + u.host + '）')
    }
    if (!origins.some((o) => o.host === u.host)) {
      throw new Error(what + ': ' + u.host + ' 不在包的 network.origins 白名单里')
    }
    if (!ALLOW_PRIVATE && isPrivateHost(u.hostname)) {
      throw new Error(what + ': 拒绝私网地址 ' + u.hostname)
    }
    return u
  }

  /**
   * 重定向终点的校验：只要求 https + 非私网 + 无凭据，**不要求**在 origins 里。
   *
   * ★ 实测（2026-12-11，黄果短剧 hsck）：站方把 444.9949hscc.cc 301 到
   *   444.abxck.cc（域名轮换）。按文档“每跳都过白名单”会让这个包每次都失败，
   *   而用户装它就是为了看这个站。起点仍然是包的 origins（谁被允许发起请求），
   *   终点只做协议/私网约束 —— 与 curl 自动跟随的行为对齐，也是 TVBox 系的惯例。
   */
  function assertFinalUrl(raw) {
    let u
    try {
      u = new URL(String(raw))
    } catch (e) {
      throw new Error('host.fetch: 重定向地址不合法（' + raw + '）')
    }
    if (u.username || u.password) throw new Error('host.fetch: 重定向带凭据，拒绝')
    if (u.protocol !== 'https:' && !(ALLOW_HTTP && u.protocol === 'http:')) {
      throw new Error('host.fetch: 重定向到非 https（' + u.protocol + '//' + u.host + '），拒绝')
    }
    if (!ALLOW_PRIVATE && isPrivateHost(u.hostname)) {
      throw new Error('host.fetch: 重定向到私网地址 ' + u.hostname + '，拒绝')
    }
    return u
  }

  const stateDir = (opts && opts.stateDir) || process.env.HGXRT_STATE || path.join(process.cwd(), 'hgx-state')

  return {
    info: {
      id,
      name: String(manifest.name || id),
      version: String(manifest.version || ''),
      apiVersion: String(manifest.apiVersion || ''),
      description: String(manifest.description || ''),
      author: String(manifest.author || ''),
      runtime: 'quickjs',
      host: 'meow',
      hostVersion: HOST_VERSION,
    },

    /**
     * 同步 HTTP。
     *
     * 两种调用形态都认（上游示例两种都有）：
     *   host.fetch({url, method, headers, body, timeoutMs})
     *   host.fetch(url, {method, headers, body})
     * 返回值是**属性**不是函数：`res.text` 是字符串（包里有 `String(res.text || '')`）。
     */
    fetch(input, init) {
      const o = typeof input === 'string'
        ? Object.assign({}, init || {}, { url: input })
        : Object.assign({}, input || {})
      const u = assertAllowed(o.url, 'host.fetch')
      const timeout = Math.max(1000, Math.min(Number(o.timeoutMs || o.timeout) || FETCH_TIMEOUT_MAX, FETCH_TIMEOUT_MAX))
      const headers = Object.assign({}, o.headers || {})
      const method = String(o.method || (o.body !== undefined ? 'POST' : 'GET')).toUpperCase()
      let res
      try {
        res = syncRequest(u.toString(), { method, headers, body: o.body, timeout })
      } catch (e) {
        throw new Error('host.fetch 失败（' + u.host + '）：' + ((e && e.message) || e))
      }
      let text = ''
      try {
        text = res.text()
      } catch (e) {
        text = ''
      }
      /*
       * 重定向由 curl 自动跟随，跳数在 C 层 —— 拿不到中间跳，只能校验最终地址。
       * 这是 v1 的已知边界（文档 §4.4），别把它当成"每跳都校验"。
       */
      const finalUrl = res && res.url ? String(res.url) : ''
      if (finalUrl && finalUrl !== u.toString()) assertFinalUrl(finalUrl)
      const size = Buffer.byteLength(text, 'utf8')
      if (size > MAX_RESPONSE_BYTES) {
        throw new Error('host.fetch 响应 ' + size + 'B 超过 ' + Math.round(MAX_RESPONSE_BYTES / 1024 / 1024) + ' MiB 上限')
      }
      return {
        ok: !!(res && res.ok),
        status: (res && res.status) || 0,
        url: finalUrl || u.toString(),
        headers: headerMap(res || {}),
        text,
      }
    },

    /** CSS 选择器查询：返回受限节点数组（文本/HTML/属性都有上限） */
    htmlQuery(html, selector, limit) {
      const doc = parseHTML(String(html == null ? '' : html)).document
      const sel = String(selector == null ? '' : selector).trim()
      if (!sel) return []
      const found = doc.querySelectorAll(sel)
      const max = Math.max(1, Math.min(Number(limit) || MAX_NODES, MAX_NODES))
      const out = []
      for (let i = 0; i < found.length && out.length < max; i++) out.push(describeNode(found[i]))
      return out
    },

    crypto: cryptoApi(),

    storage: makeStorage(id, stateDir),
  }
}

module.exports = { createHost, isPrivateHost, HOST_VERSION }
