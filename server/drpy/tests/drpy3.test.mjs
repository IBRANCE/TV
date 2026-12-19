// drpy3 接入的离线回归：mock 站 + 最小 drpy2 var rule。
//
// 为什么 mock 站必须独立进程：sync-fetch 用 Atomics.wait 阻塞调用方线程，
// 同进程的 http server 永远没机会回包（smoke.mjs 踩过同款）。
//
// 覆盖：
//   a) drpy2 规则走 drpy3：home / category / search 的字段形状
//   b) 非 drpy2 源仍走旧 host.loadSpider
//   c) drpy3 加载失败时回落到旧引擎
//   d) 动作超时先于 worker 6s 返回可读错误（子进程跑，避免拖慢主测试）

import { createRequire } from 'node:module'
import { spawn, spawnSync } from 'node:child_process'
import net from 'node:net'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const require = createRequire(import.meta.url)
const here = path.dirname(fileURLToPath(import.meta.url))
const fixtures = path.join(here, 'fixtures', 'drpy3')
const worker = require('../worker.js')

let pass = 0
let fail = 0
function check(name, ok, detail) {
  if (ok) {
    pass++
    console.log('PASS | ' + name)
  } else {
    fail++
    console.log('FAIL | ' + name + (detail === undefined ? '' : ' → ' + String(detail)))
  }
}

function freePort() {
  return new Promise((resolve) => {
    const s = net.createServer()
    s.listen(0, '127.0.0.1', () => {
      const p = s.address().port
      s.close(() => resolve(p))
    })
  })
}

function waitReady(child) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('mock server 启动超时')), 5000)
    let err = ''
    child.stderr.on('data', (d) => (err += String(d)))
    child.stdout.on('data', (d) => {
      if (String(d).includes('ready')) {
        clearTimeout(timer)
        resolve()
      }
    })
    child.on('exit', (code) => {
      clearTimeout(timer)
      reject(new Error('mock server 退出 code=' + code + ' ' + err))
    })
  })
}

async function run(msg) {
  const out = await worker.runOnce(msg)
  return { ok: out.ok, text: out.text, error: out.error, json: safeJson(out.text) }
}

function safeJson(text) {
  try {
    return JSON.parse(String(text))
  } catch (e) {
    return null
  }
}

const tmpRule = path.join(os.tmpdir(), 'meow-drpy3-rule-' + process.pid + '.js')
const port = await freePort()
const origin = 'http://127.0.0.1:' + port
const child = spawn(process.execPath, [path.join(fixtures, 'mock-site.mjs'), String(port), tmpRule], {
  stdio: ['ignore', 'pipe', 'pipe'],
})

try {
  await waitReady(child)
  fs.writeFileSync(tmpRule, fs.readFileSync(path.join(fixtures, 'mock.rule.js'), 'utf8').replaceAll('__HOST__', origin))

  check('drpy2.min.js 判据（大小写/query 不敏感）',
    worker.isDrpy2Api('https://x/api/drpy2.min.js?t=1') && worker.isDrpy2Api('https://x/DRPY2.JS') &&
      !worker.isDrpy2Api('https://x/spider.js'), 'isDrpy2Api')

  // ---------------------------------------------------------------- a) drpy3 路径
  const home = await run({ api: 'https://example.invalid/api/drpy2.min.js', ext: origin + '/mock.rule.js', action: 'home', body: {} })
  check('drpy3 home 返回分类', home.ok && Array.isArray(home.json.class) && home.json.class.length === 2,
    home.text)
  check('drpy3 home 分类字段', (home.json.class || [])[0].type_id === 'movie' && home.json.class[0].type_name === '电影',
    JSON.stringify(home.json.class))

  const localRule = await run({ api: 'https://example.invalid/api/drpy2.min.js', ext: tmpRule, action: 'home', body: {} })
  check('drpy3 规则也可用本地绝对路径', localRule.ok && (localRule.json.class || []).length === 2,
    localRule.ok ? localRule.text : localRule.error)

  const cat = await run({
    api: 'https://example.invalid/api/drpy2.min.js',
    ext: tmpRule,
    action: 'category',
    body: { tid: 'movie', pg: '1', filter: false, extend: {} },
  })
  check('drpy3 category 返回列表', cat.ok && (cat.json.list || []).length === 2, cat.text)
  check('drpy3 category 字段', (cat.json.list || [])[0].vod_name === '列表一 movie' &&
    (cat.json.list || [])[0].vod_pic === origin + '/pic/movie-1-1.jpg', JSON.stringify((cat.json.list || [])[0]))

  const se = await run({
    api: 'https://example.invalid/api/drpy2.min.js',
    ext: tmpRule,
    action: 'search',
    body: { wd: '关键词', quick: false, pg: '1' },
  })
  check('drpy3 search 返回列表', se.ok && (se.json.list || []).length === 1, se.text)
  check('drpy3 search 关键词透传', String(((se.json.list || [])[0] || {}).vod_name || '').includes('关键词'),
    JSON.stringify((se.json.list || [])[0]))

  // ---------------------------------------------------------------- b) 非 drpy2 仍走旧路径
  const legacyHome = await run({
    api: path.join(here, 'stub-engine.js'),
    ext: origin,
    action: 'home',
    body: {},
  })
  check('非 drpy2 源走 host.loadSpider', legacyHome.ok && (legacyHome.json.class || [])[0].type_name === '电影',
    legacyHome.ok ? legacyHome.text : legacyHome.error)

  const legacyCat = await run({
    api: path.join(here, 'stub-engine.js'),
    ext: origin,
    action: 'category',
    body: { tid: 'tv', pg: '1' },
  })
  check('旧路径 category 不受 drpy3 影响', legacyCat.ok && (legacyCat.json.list || []).length === 3,
    legacyCat.ok ? legacyCat.text : legacyCat.error)

  // ---------------------------------------------------------------- c) drpy3 失败回落
  const fallback = await run({
    api: path.join(fixtures, 'drpy2.min.js'),
    ext: path.join(fixtures, 'not-a-rule.js'),
    action: 'home',
    body: {},
  })
  check('drpy3 加载失败回落旧引擎', fallback.ok && (fallback.json.class || [])[0].type_id === 'legacy',
    fallback.ok ? fallback.text : fallback.error)

  const callFallback = await run({
    api: path.join(fixtures, 'drpy2.min.js'),
    ext: path.join(fixtures, 'broken-action.rule.js'),
    action: 'detail',
    body: { id: 'abc' },
  })
  check('drpy3 调用失败回落旧引擎', callFallback.ok && (callFallback.json.list || [])[0].vod_id === 'legacy-detail',
    callFallback.ok ? callFallback.text : callFallback.error)

  // ---------------------------------------------------------------- d) 超时先于 worker 6s
  const enginePath = path.join(here, '..', 'drpy3-engine.js')
  const slowRule = path.join(fixtures, 'slow.rule.js')
  const probeScript =
    'const e = require(' + JSON.stringify(enginePath) + ');' +
    'e.dispatch("https://example.invalid/drpy2.min.js", ' + JSON.stringify(slowRule) + ', "search", {wd:"x", pg:"1"})' +
    '.then(function(){ console.log("NO_ERROR") })' +
    '.catch(function(err){ console.log("ERR " + err.message); process.exit(0) })'
  const t0 = Date.now()
  const probe = spawnSync(process.execPath, ['-e', probeScript], {
    encoding: 'utf8',
    timeout: 15000,
    env: { ...process.env, DRPY3_DEADLINE_MS: '800', DRPY3_REQ_TIMEOUT_MS: '500' },
  })
  const probeMs = Date.now() - t0
  check('动作超时返回可读错误（不是 worker killed）',
    /超时/.test(String(probe.stdout)) && probeMs < 10_000,
    String(probe.stdout).trim() + ' ' + String(probe.stderr).trim().slice(0, 200) + ' ' + probeMs + 'ms')
} finally {
  try { child.kill() } catch (e) { /* ignore */ }
  try { fs.unlinkSync(tmpRule) } catch (e) { /* ignore */ }
}

console.log('')
console.log('===== drpy3 ' + pass + '/' + (pass + fail) + ' 通过 =====')
if (fail > 0) process.exit(1)