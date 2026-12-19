'use strict'

/**
 * 同步 HTTP 统一入口：桌面走 sync-fetch，iOS（nodejs-mobile）走 worker。
 *
 * <p>iOS 不能只用 sync-fetch：它是 `execFileSync(process.execPath, ...)`，
 * 而 nodejs-mobile 的 execPath 是 `libnode.so`，不可执行、iOS 也不允许
 * fork/exec —— 所有 `req()` 会直接失败。worker 版用 worker_threads +
 * `Atomics.wait` 实现同一套同步语义，见 sync-http-worker.js。
 *
 * <p>返回对象对齐 sync-fetch 的常用面：`status / ok / headers.get|forEach /
 * text() / json() / buffer() / arrayBuffer()`，host.js 与 park-engine 只用到这些。
 */

const path = require('path')
const os = require('os')
const fs = require('fs')

// 端内（iOS）强制 worker；也可以在测试里用 MEOW_SYNC_HTTP=worker 强行走同一条路
const FORCE_WORKER = process.env.MEOW_SYNC_HTTP === 'worker' || process.platform === 'ios'

function makeResponse(payload) {
  const buf = Buffer.from(payload.body || '', 'base64')
  const h = payload.headers || {}
  const status = payload.status || 0
  return {
    status,
    ok: status >= 200 && status < 400,
    headers: {
      get: (k) => h[String(k).toLowerCase()],
      forEach: (fn) => Object.keys(h).forEach((k) => fn(h[k], k)),
      ...h,
    },
    text: () => buf.toString('utf8'),
    json: () => JSON.parse(buf.toString('utf8')),
    buffer: () => buf,
    arrayBuffer: () => buf.buffer.slice(buf.byteOffset, buf.byteOffset + buf.byteLength),
  }
}

function workerFetch(url, init) {
  const { Worker } = require('worker_threads')
  const sab = new SharedArrayBuffer(4)
  const ctl = new Int32Array(sab)
  const outFile = path.join(
    os.tmpdir(),
    'meow-sync-' + process.pid + '-' + Date.now() + '-' + Math.random().toString(16).slice(2) + '.json',
  )
  const timeout = Number(init && init.timeout) || 25000
  const w = new Worker(path.join(__dirname, 'sync-http-worker.js'), {
    workerData: { url, init, outFile, sab },
  })
  try {
    w.unref()
  } catch (e) {
    /* 老 Node 没有 unref，忽略 */
  }
  const waited = Atomics.wait(ctl, 0, 0, timeout + 3000)
  if (waited === 'timed-out') {
    try {
      w.terminate()
    } catch (e) {
      /* ignore */
    }
    throw new Error('sync http timeout after ' + timeout + 'ms')
  }
  let payload = {}
  try {
    payload = JSON.parse(fs.readFileSync(outFile, 'utf8'))
  } catch (e) {
    // 读不到 = worker 没写完就退了，按失败处理
  }
  try {
    fs.unlinkSync(outFile)
  } catch (e) {
    /* ignore */
  }
  if (Atomics.load(ctl, 0) !== 1) throw new Error((payload && payload.error) || 'sync http failed')
  return makeResponse(payload)
}

function syncRequest(url, init) {
  if (FORCE_WORKER) return workerFetch(url, init)
  try {
    return require('sync-fetch')(url, init)
  } catch (e) {
    // 桌面偶发 exec 失败时也别让整站挂：退到 worker 再试一次
    return workerFetch(url, init)
  }
}

module.exports = { syncRequest, workerFetch }
