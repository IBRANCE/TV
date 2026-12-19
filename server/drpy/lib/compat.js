/**
 * Fongmi / TVBox 宿主兼容层（唯一真源）。
 *
 * 这份文件同时被两处加载：
 *   1. Node（PC / Web / iOS / TV 的 Park）—— `require('./lib/compat')`
 *   2. TV 的 QuickJS —— `ctx.evaluate(assets/js/lib/compat.js)`
 *
 * 所以它必须是**纯 JS**：不 require、不 import、不碰 Node 内置模块；
 * 需要宿主能力（HTTP / DOM / crypto）时一律走 `install(target, host)` 传进来的原语。
 * 这样「全局叫什么、参数怎么摆、错误怎么报」只有一份，引擎差异只剩原语实现。
 *
 * 同步要求：`client/apps/tv/app/src/main/assets/js/lib/compat.js` 是这份文件的
 * 构建期副本，`deploy/scripts/verify.ps1` 会比对 sha256，两份不一致直接失败。
 * 改这里之后跑 `deploy/scripts/sync-compat.ps1`。
 */
;(function (root, factory) {
  var api = factory()
  if (typeof module === 'object' && module && module.exports) module.exports = api
  if (root) root.__meowCompat = api
})(typeof globalThis !== 'undefined' ? globalThis : this, function () {
  'use strict'

  var VERSION = 1

  /**
   * P0 方言归一：vbox/Fongmi 短名 → CatVod `*Content`。
   *
   * 与旧版 `server/drpy/host.js` 的实现逐行一致；TV 端以前是 Java 里的
   * 字符串常量，两处各写一遍已经漂过一次（P0 改了两处），现在只留这份。
   */
  function normalizeSpider(exported) {
    if (!exported || typeof exported !== 'object') return exported
    var content = ['homeContent', 'categoryContent', 'detailContent', 'searchContent', 'playerContent', 'localProxy']
    var i
    for (i = 0; i < content.length; i++) {
      if (typeof exported[content[i]] === 'function') return exported
    }
    var short = ['home', 'category', 'detail', 'search', 'play', 'proxy']
    var has = false
    for (i = 0; i < short.length; i++) {
      if (typeof exported[short[i]] === 'function') has = true
    }
    if (!has) return exported

    var call = function (name, args) {
      var fn = exported[name]
      return typeof fn === 'function' ? fn.apply(exported, args) : undefined
    }
    var out = Object.assign({}, exported)
    out.homeContent = function (filter) {
      var home = call('home', [filter])
      var vod
      try {
        vod = call('homeVod', [])
      } catch (e) {
        // 部分 drpy 规则也有 homeVod，但签名不同；拿不到就当没有，不能拖垮 home
        vod = undefined
      }
      if (home == null) return vod
      if (vod == null) return home
      try {
        var h = typeof home === 'string' ? JSON.parse(home) : home
        var v = typeof vod === 'string' ? JSON.parse(vod) : vod
        if (h && v && typeof h === 'object' && typeof v === 'object') return Object.assign({}, h, v)
      } catch (e) {
        /* 不是 JSON 就按 home 原样返回 */
      }
      return home
    }
    out.categoryContent = function (tid, pg, filter, extend) {
      return call('category', [tid, pg, filter, extend])
    }
    out.detailContent = function (ids) {
      return call('detail', [Array.isArray(ids) ? ids[0] : ids])
    }
    out.searchContent = function (wd, quick, pg) {
      return call('search', [wd, quick, pg])
    }
    out.playerContent = function (flag, id, vipFlags) {
      return call('play', [flag, id, vipFlags])
    }
    out.localProxy = function (params) {
      return call('proxy', [params])
    }
    out.__meowDialect = 'vbox'
    return out
  }

  /**
   * URL 拼接。Node 有全局 URL，QuickJS 没有 —— 有就用 URL（保留 ../、?、// 的
   * 正确语义），没有就退回字符串拼接（与 TV 旧版 GLOBALS_JS 一致）。
   */
  function joinUrl(base, path) {
    if (!path) return base || ''
    if (/^https?:\/\//i.test(path)) return path
    if (typeof URL === 'function') {
      try {
        return new URL(path, base || undefined).toString()
      } catch (e) {
        /* 落到字符串拼接 */
      }
    }
    if (!base) return path
    return String(base).replace(/\/+$/, '') + '/' + String(path).replace(/^\/+/, '')
  }

  // ---------------------------------------------------------------- base64

  var B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/'
  var B64_REV = (function () {
    var m = {}
    for (var i = 0; i < B64.length; i++) m[B64.charAt(i)] = i
    return m
  })()

  /** 字符串 → UTF-8 字节数组（QuickJS 没有 TextEncoder） */
  function utf8Bytes(str) {
    var s = String(str == null ? '' : str)
    var out = []
    for (var i = 0; i < s.length; i++) {
      var c = s.charCodeAt(i)
      if (c < 0x80) {
        out.push(c)
      } else if (c < 0x800) {
        out.push(0xc0 | (c >> 6), 0x80 | (c & 0x3f))
      } else if (c >= 0xd800 && c <= 0xdbff && i + 1 < s.length) {
        var c2 = s.charCodeAt(i + 1)
        if (c2 >= 0xdc00 && c2 <= 0xdfff) {
          var cp = 0x10000 + ((c - 0xd800) << 10) + (c2 - 0xdc00)
          out.push(0xf0 | (cp >> 18), 0x80 | ((cp >> 12) & 0x3f), 0x80 | ((cp >> 6) & 0x3f), 0x80 | (cp & 0x3f))
          i++
        } else {
          out.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 0x3f), 0x80 | (c & 0x3f))
        }
      } else {
        out.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 0x3f), 0x80 | (c & 0x3f))
      }
    }
    return out
  }

  /** UTF-8 字节数组 → 字符串 */
  function utf8String(bytes) {
    var out = ''
    for (var i = 0; i < bytes.length; ) {
      var c = bytes[i++]
      if (c < 0x80) {
        out += String.fromCharCode(c)
      } else if (c < 0xe0) {
        out += String.fromCharCode(((c & 0x1f) << 6) | (bytes[i++] & 0x3f))
      } else if (c < 0xf0) {
        out += String.fromCharCode(((c & 0x0f) << 12) | ((bytes[i++] & 0x3f) << 6) | (bytes[i++] & 0x3f))
      } else {
        var cp = ((c & 0x07) << 18) | ((bytes[i++] & 0x3f) << 12) | ((bytes[i++] & 0x3f) << 6) | (bytes[i++] & 0x3f)
        cp -= 0x10000
        out += String.fromCharCode(0xd800 + (cp >> 10), 0xdc00 + (cp & 0x3ff))
      }
    }
    return out
  }

  function base64Encode(str) {
    var bytes = utf8Bytes(str)
    var out = ''
    for (var i = 0; i < bytes.length; i += 3) {
      var b0 = bytes[i]
      var b1 = i + 1 < bytes.length ? bytes[i + 1] : 0
      var b2 = i + 2 < bytes.length ? bytes[i + 2] : 0
      out += B64.charAt(b0 >> 2)
      out += B64.charAt(((b0 & 3) << 4) | (b1 >> 4))
      out += i + 1 < bytes.length ? B64.charAt(((b1 & 15) << 2) | (b2 >> 6)) : '='
      out += i + 2 < bytes.length ? B64.charAt(b2 & 63) : '='
    }
    return out
  }

  /** base64 → 原始字节数组（二进制用，不做 UTF-8 解释） */
  function base64ToBytes(str) {
    var s = String(str == null ? '' : str).replace(/[^A-Za-z0-9+/=]/g, '')
    var bytes = []
    for (var i = 0; i < s.length; i += 4) {
      var c0 = B64_REV[s.charAt(i)]
      var c1 = B64_REV[s.charAt(i + 1)]
      var c2 = B64_REV[s.charAt(i + 2)]
      var c3 = B64_REV[s.charAt(i + 3)]
      if (c0 === undefined || c1 === undefined) break
      bytes.push((c0 << 2) | (c1 >> 4))
      if (c2 !== undefined) bytes.push(((c1 & 15) << 4) | (c2 >> 2))
      if (c3 !== undefined) bytes.push(((c2 & 3) << 6) | c3)
    }
    return bytes
  }

  function base64Decode(str) {
    return utf8String(base64ToBytes(str))
  }

  /** CatVod 的 base64(s, mode)：mode='decode' 时解码，否则编码 */
  function base64(value, mode) {
    return String(mode).toLowerCase() === 'decode' ? base64Decode(value) : base64Encode(value)
  }

  // ---------------------------------------------------------------- 宿主注入

  /**
   * 安装全局。`target` 不传就是 globalThis。
   *
   * host 里都是「原语」，各端自己实现：
   *   req / pdfh / pdfa / pd / md5 / aes / des / rsa / getProxy / getProxyUrl
   * 缺哪个就装一个会抛可读错误的函数——静默 undefined 会把「缺能力」
   * 伪装成「源没数据」，是最难查的一类。
   */
  function install(target, host) {
    var g = target || (typeof globalThis !== 'undefined' ? globalThis : this)
    var h = host || {}

    function missing(name) {
      return function () {
        throw new Error(name + ' not implemented in this runtime')
      }
    }
    function pick(name) {
      return typeof h[name] === 'function' ? h[name] : missing(name)
    }

    g.joinUrl = typeof h.joinUrl === 'function' ? h.joinUrl : joinUrl
    g.urljoin = g.joinUrl
    g.getProxy = typeof h.getProxy === 'function' ? h.getProxy : function () {
      return '/api/proxy/image?'
    }
    // 旧 drpy 规则依赖 getProxyUrl 为空串（见 host.js 的注释），别拿 getProxy 顶替
    g.getProxyUrl = typeof h.getProxyUrl === 'function' ? h.getProxyUrl : function () {
      return ''
    }

    g.base64 = base64
    g.base64Encode = base64Encode
    g.base64Decode = base64Decode

    g.md5 = pick('md5')
    g.md5X = g.md5
    g.aesX = pick('aes')
    g.desX = pick('des')
    g.rsaX = pick('rsa')

    g.pdfh = pick('pdfh')
    g.pdfa = pick('pdfa')
    g.pdf = g.pdfa
    g.pd = typeof h.pd === 'function' ? h.pd : g.pdfh

    // ★ 必须保留 install / wrapReq 自身：TV 的 QuickJsSpider 是
    //   `install(...)` 之后紧跟 `req = __meowCompat.wrapReq(req)`，
    //   install 里若把它换成精简对象，第二步就 TypeError: not a function，
    //   于是 req 没被包装（实测 .77）。
    g.__meowCompat = {
      version: VERSION,
      install: install,
      wrapReq: wrapReq,
      normalizeSpider: normalizeSpider,
      detectRuntime: detectRuntime
    }
    return g
  }

  // ---------------------------------------------------------------- req 包装

  /**
   * 把宿主 req 的返回值包成「字符串包装对象」：
   * 既能 `req(u).match(...)`（Fongmi/TVBox 老写法），也能 `r.content`（CatVod）。
   *
   * Node 的 req 本来就这么返回；TV 的 Java bind 返回纯对象，所以需要这层。
   * 宿主返回 `{__meowBuffer: <base64>}` 时（TV 取二进制），解成 Uint8Array。
   */
  function wrapReq(rawReq) {
    return function (url, options) {
      var o = rawReq(url, options)
      var opts = options && typeof options === 'object' ? options : {}
      if (!o || typeof o !== 'object') return o
      if (o.__meowBuffer !== undefined) {
        // Fongmi NetOptions：buffer=1 → Uint8Array，buffer=3 → ArrayBuffer
        var bytes = base64ToBytes(o.__meowBuffer)
        var u8 = typeof Uint8Array === 'function' ? new Uint8Array(bytes) : bytes
        return Number(o.__meowBufferType) === 3 ? u8.buffer : u8
      }
      if (opts.returnObj || opts.return_obj) return o
      var s = new String(o.content == null ? '' : o.content)
      s.content = o.content
      s.code = o.code
      s.status = o.status
      s.headers = o.headers
      s.url = o.url
      s.ok = o.ok
      s.error = o.error
      if (opts.withHeaders || opts.with_headers) return [s, o.headers]
      return s
    }
  }

  // ---------------------------------------------------------------- 能力探测

  /**
   * 判断一份源码必须走哪个引擎。
   *
   * 判据只认「结构性依赖」，不猜运行时行为：
   *   - 带绑定的 ESM import / require / node: → 需要模块系统 → Node
   *   - 副作用 import 里的 cheerio / drpy2 / linkedom / npm 包 → Node
   *   - `import '.../crypto-js.js'` 例外：QuickJS 会按需把同一份 UMD eval 成全局
   * 其余（自包含脚本、只用 12 个常用全局）→ QuickJS。
   *
   * 返回 { runtime: 'node'|'quickjs', reason }。
   */
  var NPM_HINTS = [
    'cheerio',
    'drpy2',
    'linkedom',
    'parse5',
    'axios',
    'dayjs',
    'moment',
    'lodash',
    'iconv-lite',
    'html-entities',
    'qs',
    'uuid',
    'node-html-parser',
  ]

  /**
   * 去掉行/块注释，字符串原样保留（import 的模块名就在字符串里）。
   *
   * 逐字符扫而不是用正则：`http://…` 里的 `//` 会被朴素正则当成行注释切掉，
   * 而源里 URL 遍地都是。
   */
  function stripComments(src) {
    var out = ''
    var q = ''
    for (var i = 0; i < src.length; i++) {
      var c = src.charAt(i)
      var n = src.charAt(i + 1)
      if (q) {
        out += c
        if (c === '\\') {
          if (i + 1 < src.length) out += src.charAt(++i)
          continue
        }
        if (c === q) q = ''
        continue
      }
      if (c === '"' || c === "'" || c === '`') {
        q = c
        out += c
        continue
      }
      if (c === '/' && n === '/') {
        while (i < src.length && src.charAt(i) !== '\n') i++
        out += '\n'
        continue
      }
      if (c === '/' && n === '*') {
        i += 2
        while (i < src.length && !(src.charAt(i) === '*' && src.charAt(i + 1) === '/')) i++
        i++
        out += ' '
        continue
      }
      out += c
    }
    return out
  }

  /** 把字符串/模板字面量的内容抹掉（保留引号），只留可执行的代码骨架。 */
  function stripStrings(src) {
    var out = ''
    var q = ''
    for (var i = 0; i < src.length; i++) {
      var c = src.charAt(i)
      if (q) {
        if (c === '\\') {
          i++
          continue
        }
        if (c === q) {
          q = ''
          out += c
        }
        continue
      }
      if (c === '"' || c === "'" || c === '`') {
        q = c
        out += c
        continue
      }
      out += c
    }
    return out
  }

  function detectRuntime(source) {
    var s = stripComments(String(source == null ? '' : source))
    // 「真的调了 require」要在去掉字符串之后判断：源里的提示文案
    // （"请先 require('x')"）会把本可跑的 vbox 源误判成 node。
    var flat = stripStrings(s)
    if (/(^|[;}\s])import\s+[^'"]*from\s*['"]/.test(s)) return { runtime: 'node', reason: 'esm-import' }
    if (/(^|[^.\w$])require\s*\(/.test(flat)) return { runtime: 'node', reason: 'require' }
    if (/\bnode:/.test(s)) return { runtime: 'node', reason: 'node-builtin' }
    // QuickJS 的 wrapper 没有动态 import：写成 import('npm包') 的源只能走 Node
    if (/(^|[;{}\s])import\s*\(\s*['"]/.test(s)) return { runtime: 'node', reason: 'dynamic-import' }
    var re = /import\s*['"]([^'"]+)['"]/g
    var m
    while ((m = re.exec(s))) {
      var spec = m[1]
      if (/crypto-js(\.min)?\.js$/i.test(spec)) continue
      for (var i = 0; i < NPM_HINTS.length; i++) {
        if (spec.toLowerCase().indexOf(NPM_HINTS[i]) >= 0) {
          return { runtime: 'node', reason: 'asset-module:' + spec }
        }
      }
    }
    return { runtime: 'quickjs', reason: '' }
  }

  return {
    version: VERSION,
    normalizeSpider: normalizeSpider,
    joinUrl: joinUrl,
    base64: base64,
    base64Encode: base64Encode,
    base64Decode: base64Decode,
    install: install,
    wrapReq: wrapReq,
    detectRuntime: detectRuntime,
  }
})
