// HGhubX v1 引擎 · drpy 内置形态（2026-12-11）
//
// HGhubX 源包 = `{schemaVersion:1, manifest, code}`，一个包一个源；
// 站点 api 是 `hgx:<manifest.id>`。drpy 的 server.js / mobile 的 park-server.js
// 见到 `hgx:` 前缀就转到这里 —— 和 Park 同一个进程、同一个端口，不新增服务。
//
// 设计依据：site/docs/dev/source-runtimes.md（B 方案）。
//
// 与 Park 的关键差别：
//   · 包带 manifest：分类是**静态**的（catalog.channels），详情**不含**播放地址
//   · 每次动作都在新 vm 上下文里重建实例（状态只走 host.storage）
//   · 播放走占位地址懒解析（详见下面 playPlaceholder 的注释）
//
// ★ 时限：动作 7 秒（不是上游建议的 12 秒）。后端 callScriptRuntime 的
//   SCRIPT_RUNTIME_TIMEOUT_MS 是 8 秒，引擎先超时才能回一条可读原因；
//   12 秒只会让后端先放弃，用户看到的是笼统的"运行时超时"。见 hgx-host 的
//   FETCH_TIMEOUT_MAX 注释。

'use strict'

const fs = require('fs')
const os = require('os')
const path = require('path')
const vm = require('vm')
const { createHost } = require('./hgx-host')

const SOURCES_DIR = process.env.HGXRT_SOURCES || ''
const CACHE_DIR = (process.env.HGXRT_CACHE || path.join(os.tmpdir(), 'meow-hgx-cache')).replace(/\/$/, '')
const STATE_DIR = process.env.HGXRT_STATE || path.join(CACHE_DIR, 'state')
const SOURCE_BASE = (process.env.HGXRT_SOURCE_BASE || '').replace(/\/$/, '')
const ACTION_TIMEOUT_MS = Number(process.env.HGXRT_TIMEOUT_MS || 7000)
const INIT_TIMEOUT_MS = Math.min(6000, ACTION_TIMEOUT_MS)

/** 占位地址的保留域：永远解析不到，保证 detail 里的地址不会被真播 */
const PLACEHOLDER_HOST = 'hgx.invalid'
/** 占位播放地址缓存：90 秒（低于常见 HLS 令牌有效期） */
const PLAY_CACHE_TTL = 90 * 1000
/** 包代码上限（上游规范 2 MiB） */
const MAX_CODE_BYTES = 2 * 1024 * 1024

/** id → { pack, at } */
const packs = new Map()
/** `<packId>|<videoId>|<ep>` → { at, out } */
const playCache = new Map()

function ensureCacheDir() {
  try {
    fs.mkdirSync(CACHE_DIR, { recursive: true })
    return CACHE_DIR
  } catch (_) {
    return os.tmpdir()
  }
}

/** 从源镜像拉一个包落缓存（与 park-engine 的 fetchRemoteSource 同构） */
function fetchRemotePack(id, dest) {
  if (!SOURCE_BASE) return null
  try {
    const url = SOURCE_BASE + '/' + encodeURIComponent(id) + '.json'
    const r = require('./sync-http').syncRequest(url, { timeout: 15000 })
    const text = r && r.ok ? r.text() : ''
    if (!text || !text.trim().startsWith('{')) return null
    fs.writeFileSync(dest, text, 'utf8')
    console.log('[hgx] fetched pack ' + id + ' ← ' + url + ' (' + text.length + 'B)')
    return dest
  } catch (e) {
    console.warn('[hgx] 拉包失败 ' + id + ': ' + ((e && e.message) || e))
    return null
  }
}

/** id 白名单 + 三处查找：源目录 → 缓存 → 源镜像 */
function packFile(id) {
  if (!/^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/.test(id)) return null
  if (SOURCES_DIR) {
    const f = path.join(SOURCES_DIR, id + '.json')
    if (fs.existsSync(f)) return f
  }
  const cached = path.join(ensureCacheDir(), id + '.json')
  if (fs.existsSync(cached)) return cached
  return fetchRemotePack(id, cached)
}

/**
 * 校验包并归一化。
 *
 * 校验点与上游 host.md 对齐：schemaVersion=1、manifest.id 与文件名一致、
 * apiVersion="1"、runtime 只支持 quickjs+inline、code 非空且 ≤2 MiB。
 */
function validatePack(id, doc) {
  if (!doc || typeof doc !== 'object') throw new Error('包不是 JSON 对象')
  if (Number(doc.schemaVersion) !== 1) throw new Error('schemaVersion 必须是 1（实际 ' + doc.schemaVersion + '）')
  const m = doc.manifest
  if (!m || typeof m !== 'object') throw new Error('包缺少 manifest')
  if (String(m.id || '') !== id) throw new Error('manifest.id(' + m.id + ') 与文件名(' + id + ') 不一致')
  if (String(m.apiVersion || '') !== '1') throw new Error('apiVersion 必须是 "1"（实际 ' + m.apiVersion + '）')
  const rt = m.runtime || {}
  if (String(rt.kind || '') !== 'quickjs') throw new Error('runtime.kind 只支持 quickjs（实际 ' + rt.kind + '）')
  if (rt.entry && String(rt.entry) !== 'inline') throw new Error('runtime.entry 只支持 inline（实际 ' + rt.entry + '）')
  const code = String(doc.code || '')
  if (!code.trim()) throw new Error('包缺少内联 code')
  if (Buffer.byteLength(code, 'utf8') > MAX_CODE_BYTES) throw new Error('code 超过 2 MiB 上限')
  /*
   * 浏览器取页类源：v1 不实现 host.browserFetch（PC 后端没有 WebView，
   * TV 跨进程桥成本高）。导入期就把它标成"不支持"，而不是每次调用超时。
   * 文案要能被 HealthRoutes.classify 认成 unsupported（见那里的判据）。
   */
  const net = m.network || {}
  if (String(net.mode || '') === 'browser' || /host\s*\.\s*browserFetch/.test(code)) {
    throw new Error('这个源需要浏览器取页（browserFetch），当前不可用')
  }
  return { id, manifest: m, code }
}

function readPack(id) {
  const hit = packs.get(id)
  const file = packFile(id)
  if (!file) throw new Error('HGhubX 包不存在：' + id)
  let mtime = 0
  try {
    mtime = fs.statSync(file).mtimeMs
  } catch (_) {
    mtime = 0
  }
  if (hit && hit.mtime === mtime && hit.file === file) return hit.pack
  let doc
  try {
    doc = JSON.parse(fs.readFileSync(file, 'utf8'))
  } catch (e) {
    throw new Error('HGhubX 包解析失败（' + path.basename(file) + '）：' + ((e && e.message) || e))
  }
  const pack = validatePack(id, doc)
  packs.set(id, { pack, mtime, file })
  return pack
}

/** 建一个新上下文：只有 ECMAScript 内建 + host（没有 require/process/Buffer/timers） */
function createContext(pack) {
  const sandbox = {
    host: createHost(pack, { stateDir: STATE_DIR }),
    console: {
      log() {},
      warn() {},
      error() {},
      info() {},
    },
  }
  vm.createContext(sandbox, { name: 'hgx:' + pack.id })
  return sandbox
}

/** 执行包代码，拿 module.exports（上游契约就是 CommonJS 形态） */
function evaluate(pack, ctx) {
  const src =
    '(function (host) {\n' +
    'var module = { exports: {} }\n' +
    'var exports = module.exports\n' +
    pack.code +
    '\n;return module.exports\n})(host)'
  const script = new vm.Script(src, { filename: pack.id + '.js' })
  try {
    return script.runInContext(ctx, { timeout: INIT_TIMEOUT_MS })
  } catch (e) {
    throw new Error('HGhubX 包初始化失败（' + pack.id + '）：' + ((e && e.message) || e))
  }
}

/**
 * 调包里一个方法。
 *
 * ★ 必须在上下文内调用（把 api 与 payload 挂到 sandbox 上再 runInContext），
 *   直接在 Node 侧 `api.search(...)` 会绕过 vm 的 timeout —— 死循环就再也掐不住。
 */
function callApi(pack, ctx, api, method, payload) {
  const fn = api && api[method]
  if (typeof fn !== 'function') return null
  ctx.__hgxApi = api
  ctx.__hgxPayload = payload || {}
  const script = new vm.Script('__hgxApi.' + method + '(__hgxPayload)', { filename: pack.id + '#' + method })
  try {
    return script.runInContext(ctx, { timeout: ACTION_TIMEOUT_MS })
  } catch (e) {
    const msg = String((e && e.message) || e)
    if (/Script execution timed out/.test(msg)) {
      throw new Error('HGhubX 调用超时（' + method + ' > ' + ACTION_TIMEOUT_MS + 'ms）')
    }
    throw new Error('HGhubX 调用失败（' + method + '）：' + msg)
  }
}

// ───────────────────────────────────────────── CatVod 映射

function tagsOf(v) {
  if (!v || !Array.isArray(v.tags)) return []
  return v.tags.map((t) => String(t)).filter(Boolean)
}

function remarksOf(v) {
  const eps = Number(v.episode_count || v.total_episodes || 0) || 0
  if (v.is_finished) return eps > 1 ? '已完结 ' + eps + ' 集' : '已完结'
  return eps > 1 ? '更新至 ' + eps + ' 集' : ''
}

function toVod(v) {
  const item = v || {}
  const id = item.id != null ? String(item.id) : ''
  const tags = tagsOf(item)
  return {
    vod_id: id,
    vod_name: String(item.title || id),
    vod_pic: String(item.cover || ''),
    vod_remarks: remarksOf(item),
    vod_class: tags.join(','),
    vod_tag: tags.join(','),
    vod_score: item.score ? String(item.score) : '',
    vod_content: String(item.description || ''),
    vod_actor: item.author && item.author.name ? String(item.author.name) : '',
    vod_director: '',
    vod_year: '',
    vod_area: '',
    vod_lang: '',
    type_name: tags.length ? tags[0] : '',
  }
}

function listOf(data) {
  const items = data && Array.isArray(data.items) ? data.items : []
  return items.filter((it) => it && it.id != null).map(toVod)
}

function paginationOf(data, fallbackPage) {
  const p = (data && data.pagination) || {}
  const page = Number(p.page || fallbackPage || 1) || 1
  const size = Number(p.size || 0) || 0
  const pages = Number(p.pages || 0) || 0
  const total = Number(p.total || 0) || 0
  return {
    page,
    pagecount: pages,
    limit: size,
    total,
  }
}

/** 分类：manifest.catalog.channels 是静态的；没有就退化成"最新" */
function channelsOf(pack) {
  const catalog = (pack.manifest && pack.manifest.catalog) || {}
  const list = Array.isArray(catalog.channels) ? catalog.channels : []
  const out = []
  for (const c of list) {
    if (!c) continue
    const id = String(c.id != null ? c.id : (c.label || ''))
    if (!id) continue
    out.push({ type_id: id, type_name: String(c.label || id) })
  }
  if (!out.length) out.push({ type_id: '', type_name: '最新' })
  return out
}

/** 详情里每集的占位地址 */
function placeholderOf(packId, videoId, ep) {
  return 'https://' + PLACEHOLDER_HOST + '/' + encodeURIComponent(packId) + '/' +
    encodeURIComponent(videoId) + '/' + encodeURIComponent(String(ep))
}

function sanitizeLabel(s) {
  return String(s == null ? '' : s).replace(/[$#|]/g, ' ').replace(/\s+/g, ' ').trim()
}

// ───────────────────────────────────────────── 五个动作

function doHome(pack, ctx, api) {
  const channels = channelsOf(pack)
  let list = []
  /*
   * 首页列表取第一个频道。按上游语义 `home({page,size,channel})`；
   * 没有 home() 的包退到 category() —— 两者在多数包里是同一条列表接口。
   */
  try {
    let data = callApi(pack, ctx, api, 'home', { page: 1, size: 20, channel: channels[0].type_id })
    if (data == null) data = callApi(pack, ctx, api, 'category', { cate: channels[0].type_id, page: 1, size: 20 })
    list = listOf(data)
  } catch (e) {
    // 首页列表失败不影响分类返回：与 Park 的行为一致
    if (/超时/.test(String(e && e.message))) throw e
  }
  return { class: channels, filters: {}, list }
}

function doCategory(pack, ctx, api, body) {
  const tid = String(body.tid || body.id || body.cate || '')
  const page = Math.max(1, parseInt(String(body.pg || body.page || '1'), 10) || 1)
  const data = callApi(pack, ctx, api, 'category', { cate: tid, page, size: 20 })
  const meta = paginationOf(data, page)
  return {
    page: meta.page,
    pagecount: meta.pagecount,
    limit: meta.limit || listOf(data).length,
    total: meta.total,
    list: listOf(data),
  }
}

function doSearch(pack, ctx, api, body) {
  const keyword = String(body.wd || body.key || body.q || '').trim()
  const page = Math.max(1, parseInt(String(body.pg || body.page || '1'), 10) || 1)
  if (!keyword) return { list: [], page, pagecount: 0, limit: 0, total: 0 }
  const data = callApi(pack, ctx, api, 'search', { q: keyword, page, size: 20 })
  const meta = paginationOf(data, page)
  return {
    list: listOf(data),
    page: meta.page,
    pagecount: meta.pagecount,
    limit: meta.limit || listOf(data).length,
    total: meta.total,
  }
}

function doDetail(pack, ctx, api, body) {
  let ids = body.ids
  if (!Array.isArray(ids)) ids = [body.id != null ? body.id : ids]
  ids = ids.filter((x) => x != null && String(x) !== '').map(String)
  if (!ids.length) return { list: [] }
  const id = ids[0]
  const data = callApi(pack, ctx, api, 'detail', { id })
  if (!data) return { list: [] }
  const vod = toVod(data)
  vod.vod_id = String(data.id != null ? data.id : id)
  /*
   * ★ 详情里**不放真实地址**：上游 detail 只有 episodes（每集一个 ep_num），
   *   地址要 playback 现取。这里写占位地址（https + 保留域），
   *   前端 needsParse() 只判 `parse===1 || url 不是 http`，所以必须是 http(s)。
   */
  const eps = Array.isArray(data.episodes) ? data.episodes : []
  const rows = []
  if (eps.length) {
    for (let i = 0; i < eps.length; i++) {
      const one = eps[i] || {}
      const ep = Number(one.ep_num || i + 1) || i + 1
      const label = sanitizeLabel(one.title || '第' + ep + '集') || '第' + ep + '集'
      rows.push(label + '$' + placeholderOf(pack.id, vod.vod_id, ep))
    }
  } else {
    rows.push('正片$' + placeholderOf(pack.id, vod.vod_id, 1))
  }
  vod.vod_play_from = 'HGhubX'
  vod.vod_play_url = rows.join('#')
  return { list: [vod] }
}

function stripEpisodePrefix(raw) {
  const s = String(raw == null ? '' : raw)
  const cut = s.lastIndexOf('$')
  if (cut >= 0 && /^https?:\/\//i.test(s.slice(cut + 1))) return s.slice(cut + 1)
  return s
}

function doPlay(pack, ctx, api, body) {
  const raw = String(body.id == null ? '' : body.id)
  const id = stripEpisodePrefix(raw)
  if (!/^https?:\/\//i.test(id)) throw new Error('播放参数不是地址：' + raw)
  let u
  try {
    u = new URL(id)
  } catch (e) {
    throw new Error('播放地址解析失败：' + id)
  }
  // 真实地址（detail 直接给过的情况）原样回，不去猜
  if (u.host !== PLACEHOLDER_HOST) {
    return { parse: 0, url: id, header: {} }
  }
  const parts = u.pathname.split('/').filter(Boolean).map((x) => decodeURIComponent(x))
  if (parts.length < 3) throw new Error('占位地址不完整：' + id)
  const packId = parts[0]
  if (packId !== pack.id) throw new Error('占位地址属于其它包（' + packId + '），本站是 ' + pack.id)
  const videoId = parts[1]
  const ep = Math.max(1, parseInt(parts[2], 10) || 1)
  const key = pack.id + '|' + videoId + '|' + ep
  const hit = playCache.get(key)
  if (hit && Date.now() - hit.at < PLAY_CACHE_TTL) return hit.out
  const data = callApi(pack, ctx, api, 'playback', { id: videoId, ep })
  if (!data) throw new Error('这个包没有实现 playback()')
  const url = String(
    data.video_url || data.url ||
    (data.streams && (data.streams.main || data.streams.hls)) || ''
  )
  if (!/^https?:\/\//i.test(url)) throw new Error('playback 没有返回可播地址（' + pack.id + '）')
  const out = { parse: 0, url, header: data.headers && typeof data.headers === 'object' ? data.headers : {} }
  playCache.set(key, { at: Date.now(), out })
  // 简单清一下过期项，避免长期运行堆积
  if (playCache.size > 512) {
    const now = Date.now()
    for (const [k, v] of playCache) if (now - v.at > PLAY_CACHE_TTL) playCache.delete(k)
  }
  return out
}

/** 对外入口：id = manifest.id，action/body 是 CatVod 语义 */
function handle(id, action, body) {
  const pack = readPack(String(id || ''))
  const ctx = createContext(pack)
  const api = evaluate(pack, ctx)
  if (!api || typeof api !== 'object') throw new Error('HGhubX 包没有导出对象（' + pack.id + '）')
  const b = body && typeof body === 'object' ? body : {}
  switch (action) {
    case 'home':
      return doHome(pack, ctx, api)
    case 'category':
      return doCategory(pack, ctx, api, b)
    case 'search':
      return doSearch(pack, ctx, api, b)
    case 'detail':
      return doDetail(pack, ctx, api, b)
    case 'play':
      return doPlay(pack, ctx, api, b)
    default:
      throw new Error('HGhubX 不支持的动作：' + action)
  }
}

/** 已缓存的包 id（/health 用） */
function packages() {
  return Array.from(packs.keys())
}

exports.handle = handle
exports.packages = packages
