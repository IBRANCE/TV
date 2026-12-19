/**
 * drpy3 适配层：把 `drpy2(\.min)?\.js` 的规则文件交给 drpy3 的 load2x 兼容层跑。
 *
 * 为什么单独一层而不是改 host.js：
 *   host.js 执行的是「脚本蜘蛛」（__JS_SPIDER__ / vbox 短名），drpy3 的 Source 钩子签名
 *   与返回结构是另一套。两者混在一个文件里，任何一方改签名都会伤到另一方。
 *
 * 为什么只接 drpy2 规则：
 *   实测（2026-12-18）配置里 36 个 drpy2.min.js 站点全部加载失败，主因不是规则本身，
 *   而是旧引擎作为 ESM 去 import 相对模块（./cheerio.min.js 等）被我们的 host 拒绝（G1）。
 *   drpy3 的 load2x 直接在本地求值 `var rule`，绕开模块加载，抽样 5/6 条规则可装载。
 *   普通 `var spider` / ESM 蜘蛛仍然是旧签名，必须继续走 host.js，不能进这一层。
 *
 * 失败语义：任何异常都向上抛，由 worker 回落旧引擎；只有超时标记 noFallback，
 * 因为再跑一次旧引擎必然超过 worker 的 6s 上限。
 */
'use strict'

const fs = require('fs')
const path = require('path')
const { pathToFileURL } = require('url')
const host = require('./host')

const LIB_DIR = path.join(__dirname, 'lib', 'drpy3')
const ENGINE_FILE = path.join(LIB_DIR, 'drpy3.esm.min.js')

function envInt(name, fallback) {
  const n = Number(process.env[name])
  return Number.isFinite(n) && n > 0 ? Math.floor(n) : fallback
}

/*
 * 时间预算（单位 ms）：
 *   后端 callScriptRuntime 读超时 8000ms
 *   → server.js 单任务 6000ms（TASK_TIMEOUT_MS）
 *   → 这里整体 5000ms，给序列化/回包留 1s；单次 HTTP 3000ms，保证一次阻塞不会吃满预算。
 *
 * actionTimeoutMs 不取 8000：drpy3 的 action 通道是内部 setTimeout，8000 必然晚于 worker
 * 的 6000ms 被杀，用户只会看到「worker killed」。取 5000 才可能先返回可读原因。
 */
const DEADLINE_MS = envInt('DRPY3_DEADLINE_MS', 5_000)
const REQ_TIMEOUT_MS = envInt('DRPY3_REQ_TIMEOUT_MS', 3_000)
const ACTION_TIMEOUT_MS = envInt('DRPY3_ACTION_TIMEOUT_MS', 5_000)
/** 加载失败后的冷却：规则地址可能临时 404，过几分钟值得再试一次，但不该每单都重拉。 */
const LOAD_FAIL_TTL_MS = 5 * 60_000
/** 连续调用失败 3 次才判「这条规则不适合 drpy3」，避免一次网络抖动把好源关掉。 */
const ACTION_FAIL_LIMIT = 3
const ACTION_FAIL_TTL_MS = 10 * 60_000

let enginePromise = null
/** 加载期失败一次后不再反复 import；worker 生命周期内保持禁用，由旧引擎兜底。 */
let engineUnavailable = null
const sourceCache = new Map()
const disabled = new Map()
const actionFailures = new Map()
/**
 * 当前动作的绝对截止时间。worker 一次只跑一单，所以模块级单值够用；
 * makeReq 按剩余预算收紧单次 HTTP 超时，避免「第二次 3s 请求」把总时长顶过 6s。
 */
let activeDeadlineAt = 0

/** api 是否是 drpy2 规则引擎（大小写不敏感；允许 query/hash 后缀）。 */
function isDrpy2Api(api) {
  return /drpy2(\.min)?\.js/i.test(String(api || ''))
}

/**
 * 把宿主 sandbox 的 req 包成 drpy3 的 {content, headers} 契约。
 *
 * 复用 sandbox.req 的原因：它已经处理了 sync-fetch、重定向、超时和 iOS 的 worker 兜底，
 * 再写一份网络实现必然与旧引擎行为漂移。
 */
function makeReq(sandbox) {
  return function req(url, options) {
    const o = options && typeof options === 'object' ? options : {}
    let target = String(url == null ? '' : url)
    const init = { headers: o.headers || {} }
    const method = String(o.method || 'GET').toUpperCase()
    if (o.method) init.method = method
    if (o.data && typeof o.data === 'object') {
      if (method === 'GET' || method === 'HEAD') {
        target = appendQuery(target, o.data)
      } else if (o.body === undefined || o.body === null) {
        init.body = JSON.stringify(o.data)
        if (!hasHeader(init.headers, 'content-type')) init.headers['Content-Type'] = 'application/json'
      }
    }
    if (o.body !== undefined && o.body !== null) {
      init.body = typeof o.body === 'string' ? o.body : JSON.stringify(o.body)
    }
    const cap = Math.min(Number(o.timeout) || REQ_TIMEOUT_MS, REQ_TIMEOUT_MS)
    init.timeout = cap
    if (activeDeadlineAt) {
      const left = activeDeadlineAt - Date.now()
      // 剩余不足一次有意义请求时直接回空，别让规则再发起一次阻塞调用。
      if (left <= 250) return { content: '', headers: { error: 'drpy3 deadline' } }
      init.timeout = Math.max(50, Math.min(cap, left - 250))
    }
    /*
     * drpy3 的 buffer 约定是 1=Uint8Array / 2=base64；宿主 sandbox 的 2 会被当成
     * Uint8Array 返回（它只认 3=ArrayBuffer）。这里显式转一次，否则 wasm 下载拿到的是字节数组，
     * drpy3 按 base64 解码会直接空数组。
     */
    if (Number(o.buffer) === 2) {
      init.buffer = 1
      const r = sandbox.req(target, init, o.redirect === 0 ? false : undefined)
      const bytes = r instanceof Uint8Array ? r : r instanceof ArrayBuffer ? new Uint8Array(r) : new Uint8Array(0)
      return { content: Buffer.from(bytes).toString('base64'), headers: {} }
    }
    if (o.buffer) init.buffer = o.buffer
    const r = sandbox.req(target, init, o.redirect === 0 ? false : undefined)
    if (o.buffer) return { content: r, headers: {} }
    return { content: String(r == null ? '' : r), headers: (r && r.headers) || {} }
  }
}

function hasHeader(headers, name) {
  return Object.keys(headers || {}).some((k) => k.toLowerCase() === name)
}

function appendQuery(url, data) {
  const qs = new URLSearchParams()
  for (const key of Object.keys(data || {})) {
    const value = data[key]
    if (Array.isArray(value)) {
      for (const item of value) qs.append(key, String(item))
    } else if (value !== undefined && value !== null) {
      qs.append(key, String(value))
    }
  }
  const q = qs.toString()
  if (!q) return url
  return url + (url.includes('?') ? '&' : '?') + q
}

async function getEngine() {
  if (engineUnavailable) throw new Error(engineUnavailable)
  if (!enginePromise) {
    enginePromise = (async () => {
      const mod = await import(pathToFileURL(ENGINE_FILE).href)
      const sandbox = host.createSandbox({ env: {} })
      const req = makeReq(sandbox)
      /*
       * host 的 pd 只是 pdfh 的别名，不做 URL 补全；drpy3 的 pd 契约要求按 baseUrl
       * 补全，否则封面/详情链接全是 /xxx 相对路径（前端会拼到应用 origin 上）。
       * 这里保留宿主提取，只补最后一步。
       */
      const pd = (html, selector, baseUrl) => {
        const raw = sandbox.pd(html, selector)
        if (!raw) return raw
        const value = String(raw)
        if (/^(?:[a-z][a-z0-9+.-]*:|\/\/|#)/i.test(value)) return value
        return baseUrl ? host.joinUrl(baseUrl, value) : value
      }
      const pdfl = (html, parse, listText, listUrl, myUrl) => {
        const items = sandbox.pdfa(html, parse) || []
        return items.map((it) => sandbox.pdfh(it, listText) + '$' + pd(it, listUrl, myUrl))
      }
      const rt = new mod.Runtime({
        req,
        // load2x 的 js: 片段是同步语义，引擎会走 syncReq；它必须同步阻塞返回。
        syncReq: req,
        pdfh: sandbox.pdfh,
        pdfa: sandbox.pdfa,
        pd,
        pdfl,
        joinUrl: host.joinUrl,
        engine: 'drpy3',
        version: String(mod.VERSION || '0.1.0').replace(/^drpy3\s+/i, ''),
        // 没有原生 WebAssembly 的宿主（部分 TV 端）让引擎自己降级；写死 native 会骗源。
        wasm: typeof WebAssembly === 'object' ? 'native' : 'none',
        actionTimeoutMs: ACTION_TIMEOUT_MS,
      })
      if (typeof mod.exposeRuntimeGlobals === 'function') mod.exposeRuntimeGlobals(rt)
      return { rt, mod, sandbox }
    })().catch((e) => {
      engineUnavailable = 'drpy3 引擎加载失败：' + String((e && e.message) || e)
      enginePromise = null
      throw new Error(engineUnavailable)
    })
  }
  return enginePromise
}

/** 规则文件的来源：http(s) URL / 绝对路径 / 相对本目录或 cwd 的路径。 */
function loadRuleText(ext, sandbox) {
  const raw = String(ext == null ? '' : ext).trim()
  if (!raw) throw new Error('ext 为空，不是 drpy2 规则文件')
  if (/^https?:\/\//i.test(raw)) {
    let timeout = REQ_TIMEOUT_MS
    if (activeDeadlineAt) {
      const left = activeDeadlineAt - Date.now()
      if (left <= 250) throw new Error('drpy3 规则下载超出时间预算')
      timeout = Math.max(50, Math.min(timeout, left - 250))
    }
    const res = sandbox.req(raw, { timeout, headers: { 'User-Agent': 'Mozilla/5.0' } })
    const text = String(res == null ? '' : res)
    if (!text.trim()) throw new Error('规则文件下载为空：' + raw)
    return { text, path: raw }
  }
  if (/^file:\/\//i.test(raw)) {
    return { text: fs.readFileSync(new URL(raw), 'utf8'), path: raw }
  }
  const candidates = path.isAbsolute(raw) ? [raw] : [path.resolve(__dirname, raw), path.resolve(process.cwd(), raw)]
  for (const file of candidates) {
    if (fs.existsSync(file) && fs.statSync(file).isFile()) return { text: fs.readFileSync(file, 'utf8'), path: file }
  }
  // ext 也可能是站点配置的 JSON（如 {"playArgOrder":"vbox"}），没有规则可跑。
  throw new Error('规则文件不存在，或 ext 不是 drpy2 规则：' + raw)
}

function sourceKey(api, ext) {
  return String(api || '') + '|' + String(ext || '')
}

function getSource(api, ext) {
  const key = sourceKey(api, ext)
  const blocked = disabled.get(key)
  if (blocked) {
    if (blocked.until > Date.now()) throw new Error(blocked.reason)
    disabled.delete(key)
  }
  if (sourceCache.has(key)) return sourceCache.get(key)
  const p = (async () => {
    const { rt, sandbox } = await getEngine()
    const rule = loadRuleText(ext, sandbox)
    // key 用 api|ext：同一份 drpy2 引擎可以服务多个规则，不能只按 api 缓存。
    const src = rt.load2x(rule.text, { key, path: rule.path })
    await src.init('')
    return src
  })().catch((e) => {
    sourceCache.delete(key)
    disabled.set(key, {
      until: Date.now() + LOAD_FAIL_TTL_MS,
      reason: 'drpy3 加载失败（' + String((e && e.message) || e) + '）',
    })
    throw e
  })
  sourceCache.set(key, p)
  return p
}

/**
 * 整体截止时间。同步 HTTP 阻塞期间定时器无法抢占，所以单次请求另有 REQ_TIMEOUT_MS
 * 上限；只要每次阻塞都短于 DEADLINE_MS，这里就能在 worker 被杀之前返回可读错误。
 */
function withDeadline(promise, ms, label) {
  let timer = null
  const timeout = new Promise((_, reject) => {
    timer = setTimeout(() => {
      const err = new Error('drpy3 ' + label + '超时（' + ms + 'ms，worker 上限 6000ms）')
      err.noFallback = true
      err.code = 'DRPY3_TIMEOUT'
      reject(err)
    }, Math.max(1, ms))
  })
  return Promise.race([promise, timeout]).finally(() => {
    if (timer) clearTimeout(timer)
  })
}

function pickIds(body) {
  const b = body || {}
  if (Array.isArray(b.ids)) return b.ids.map(String)
  if (b.ids !== undefined && b.ids !== null) return [String(b.ids)]
  return [String(b.id == null ? '' : b.id)]
}

async function callSource(src, action, body) {
  const b = body || {}
  switch (action) {
    case 'home':
      return await src.home(false)
    case 'category':
      return await src.category(
        String(b.tid == null ? (b.id == null ? '' : b.id) : b.tid),
        String(b.pg == null ? (b.page == null ? '1' : b.page) : b.pg),
        b.filter === true,
        b.extend || {},
      )
    case 'detail': {
      const ids = pickIds(b)
      if (ids.length <= 1) return await src.detail(ids[0] || '')
      // CatVod 的 detailContent 收数组；drpy3 的 detail 只收单个，逐条取再合并。
      const list = []
      for (const id of ids) {
        const one = await src.detail(id)
        if (one && Array.isArray(one.list)) list.push(...one.list)
      }
      return { list }
    }
    case 'search':
      return await src.search(String(b.wd == null ? (b.key == null ? '' : b.key) : b.wd), b.quick === true, String(b.pg == null ? '1' : b.pg))
    case 'play':
      return await src.play(String(b.flag == null ? '' : b.flag), String(b.id == null ? '' : b.id), b.vipFlags || [])
    case 'proxy':
      return await src.proxy(b)
    case 'action':
      return await src.action(String(b.action == null ? '' : b.action), b.value)
    default:
      throw new Error('unknown action: ' + action)
  }
}

/**
 * 执行一次 drpy2 规则动作。返回值形状与 worker 的旧 dispatch 一致（对象由 worker 序列化）。
 * 抛错表示这次必须回落旧引擎（超时错误带 noFallback，worker 不再回落）。
 */
async function dispatch(api, ext, action, body) {
  const key = sourceKey(api, ext)
  const started = Date.now()
  activeDeadlineAt = started + DEADLINE_MS
  try {
    const src = await withDeadline(getSource(api, ext), DEADLINE_MS, '加载')
    const remaining = DEADLINE_MS - (Date.now() - started)
    if (remaining <= 0) {
      const err = new Error('drpy3 加载超时（' + DEADLINE_MS + 'ms）')
      err.noFallback = true
      err.code = 'DRPY3_TIMEOUT'
      throw err
    }
    try {
      const out = await withDeadline(callSource(src, action, body), remaining, action)
      actionFailures.delete(key)
      return out
    } catch (e) {
      const n = (actionFailures.get(key) || 0) + 1
      actionFailures.set(key, n)
      if (n >= ACTION_FAIL_LIMIT) {
        actionFailures.delete(key)
        disabled.set(key, {
          until: Date.now() + ACTION_FAIL_TTL_MS,
          reason: 'drpy3 连续 ' + ACTION_FAIL_LIMIT + ' 次调用失败（' + String((e && e.message) || e) + '）',
        })
      }
      throw e
    }
  } finally {
    // 留 800ms 短预算给可能还在跑的旧动作：新任务开始会立刻覆盖成自己的截止时间。
    activeDeadlineAt = Date.now() + 800
  }
}

module.exports = { isDrpy2Api, dispatch }
