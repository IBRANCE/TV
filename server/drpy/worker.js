/**
 * 单个源请求的 worker 执行体。
 *
 * 为什么必须开 worker 而不是在主进程里跑：
 * drpy 脚本里的 `req()` 走 `sync-fetch`，它用 **SharedArrayBuffer + Atomics.wait
 * 阻塞当前线程** —— 这在 Node 主线程上会把整个事件循环钉死。
 * 实测后果（2026-10-30 OECT）：226 个脚本源并发进来，前一个卡在
 * sync-fetch 上，后面的全排队，连 `/health` 都超时（CPU 只有 2.3%，
 * 看起来"没在干活"，极具迷惑性）。
 *
 * 隔离后阻塞只影响这个 worker，主线程照常 accept 新请求和响应健康检查。
 */
'use strict'

const { parentPort } = require('worker_threads')

/*
 * 启动即预热（2026-11-27）。
 *
 * 以前 host.js 是**第一单任务**才 require 的，于是那一单要同时做完
 * 「编译 host.js + 解析 cheerio/sync-fetch/crypto-js + 抓源站」三件事，
 * 全部挤在 server.js 的 TASK_TIMEOUT（默认 6s）里。x86 PC 上勉强够，
 * **ARM NAS / 电视盒子上必然超时** → 任务被判超时并 retire(kill) 掉这个 worker
 * → 换上新 worker 又是冷的 → 下一单再超时，形成死循环（实测 OECT 1.2.25
 * 升级后所有 .js 源报 `drpy task timeout (worker killed)`，jar 源照常）。
 *
 * 所以 worker 一被创建就把 host 加载好：之后每个任务只剩"抓站"这一件事，
 * 与 PC 上的耗时一致。
 */
let host = null
try {
  host = require('./host')
} catch (e) {
  // 预热失败不致命：真实任务会再 require 一次并返回带 stack 的错误
  host = null
}

/*
 * drpy3 适配层只服务 `drpy2(\.min)?\.js`，普通 .js 源完全不碰它。
 * 这里再包一层 try：适配层自己的语法/装载错误不应该让整个 worker 起不来。
 */
let drpy3 = null
try {
  drpy3 = require('./drpy3-engine')
} catch (e) {
  console.warn('[drpy] drpy3 适配层不可用：' + String((e && e.message) || e))
}

/** api 是否走 drpy3（与 drpy3-engine 的同名判据保持一致，适配层缺失时仍能识别）。 */
function isDrpy2Api(api) {
  return /drpy2(\.min)?\.js/i.test(String(api || ''))
}

/** 回退日志按源只打一次：每单都打会把插件日志刷满，反而看不见真正的失败。 */
const drpy3Warned = new Set()

const cache = new Map()

function getSpider(api, ext) {
  const key = api + '|' + ext
  if (!cache.has(key)) {
    cache.set(
      key,
      host.loadSpider(api, ext).catch((e) => {
        cache.delete(key)
        throw e
      }),
    )
  }
  return cache.get(key)
}

async function dispatch(spider, action, body, ext) {
  const b = body || {}
  switch (action) {
    case 'home': {
      const fn = spider.homeContent || spider.home
      if (typeof fn !== 'function') return {}
      return await fn.call(spider, false)
    }
    case 'category': {
      const fn = spider.categoryContent
      if (typeof fn !== 'function') return {}
      return await fn.call(
        spider,
        String(b.tid ?? b.id ?? ''),
        String(b.pg ?? b.page ?? '1'),
        b.filter === true,
        b.extend || {},
      )
    }
    case 'detail': {
      const fn = spider.detailContent
      if (typeof fn !== 'function') return {}
      const ids = Array.isArray(b.ids) ? b.ids : [b.id ?? b.ids ?? '']
      return await fn.call(spider, ids.map(String))
    }
    case 'search': {
      const fn = spider.searchContent
      if (typeof fn !== 'function') return {}
      return await fn.call(spider, b.wd ?? b.key ?? '', b.quick === true, String(b.pg ?? '1'))
    }
    case 'play': {
      const fn = spider.playerContent
      if (typeof fn !== 'function') return {}
      /*
       * vbox/Fongmi 的 JS 蜘蛛把 playerContent 写成
       *   (vodId, sourceName, episodeId)
       * 与 CatVod 标准 (flag, id, vipFlags) 不同。实测上游 vbox-Ai/api 的
       * jumi/tyyszy/daishu 都是这种顺序：按标准传时第 3 参是数组，
       * 脚本里 `episodeId.split(...)` 直接抛 "split is not a function"。
       * 由站点 ext 显式声明 {"playArgOrder":"vbox"}，不猜。
       */
      let vboxOrder = false
      try {
        const e = ext ? JSON.parse(ext) : null
        if (e && typeof e === 'object' && e.playArgOrder === 'vbox') vboxOrder = true
      } catch (_) {
        /* ext 不是 JSON（多数站点是 host 或空）——按标准顺序 */
      }
      if (vboxOrder) {
        return await fn.call(spider, String(b.id ?? ''), String(b.flag ?? ''), String(b.id ?? ''))
      }
      return await fn.call(spider, String(b.flag ?? ''), String(b.id ?? ''), b.vipFlags || [])
    }
    case 'action': {
      const fn = spider.action
      if (typeof fn !== 'function') return {}
      return await fn.call(spider, String(b.action ?? ''))
    }
    case 'proxy': {
      const fn = spider.localProxy
      if (typeof fn !== 'function') return {}
      return await fn.call(spider, b)
    }
    default:
      throw new Error('unknown action: ' + action)
  }
}

function toJson(v) {
  if (v === undefined || v === null) return ''
  if (typeof v === 'string') return v
  return JSON.stringify(v)
}

/**
 * 跑一次任务并返回 worker 回包形状（不直接 postMessage，单测可以直调）。
 *
 * drpy2 规则优先走 drpy3；只有「加载/调用抛错」才回落旧引擎。
 * 但已经用掉大半预算时不再回落：旧引擎再拉一次 drpy2.min.js 必然超过
 * server.js 的 6s，回落等于把可读错误换成 worker killed。
 */
async function runOnce(msg) {
  const { api, ext, action, body } = msg
  const started = Date.now()
  try {
    if (!host) host = require('./host')
    let out
    if (drpy3 && isDrpy2Api(api)) {
      try {
        out = await drpy3.dispatch(api, ext, action, body)
      } catch (e) {
        if (e && e.noFallback) throw e
        if (Date.now() - started > 3_500) throw e
        const key = api + '|' + ext
        if (!drpy3Warned.has(key)) {
          drpy3Warned.add(key)
          console.warn('[drpy] drpy3 失败，回落旧引擎：' + String((e && e.message) || e))
        }
        out = await dispatchSpider(api, ext, action, body)
      }
    } else {
      out = await dispatchSpider(api, ext, action, body)
    }
    return { ok: true, text: toJson(out) }
  } catch (e) {
    return { ok: false, error: String((e && e.message) || e) }
  }
}

async function dispatchSpider(api, ext, action, body) {
  const spider = await getSpider(api, ext)
  return await dispatch(spider, action, body, ext)
}

if (parentPort) {
  parentPort.on('message', async (msg) => {
    const out = await runOnce(msg)
    parentPort.postMessage({ id: msg.id, ...out })
  })
}

module.exports = { runOnce, isDrpy2Api }
