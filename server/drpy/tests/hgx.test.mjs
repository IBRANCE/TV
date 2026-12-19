// HGhubX v1 引擎 · 离线金标
//
// 覆盖：包校验、五个动作的字段映射、占位地址懒解析 + playCache、
// host.storage 跨上下文持久、host.crypto 确定性、错误分类文案。
// 零网络：fixture 里的 fetch 不参与，直接用本地 fixtures 目录。
//
// 用法：node tests/hgx.test.mjs

import { createRequire } from 'node:module'
import path from 'node:path'
import fs from 'node:fs'
import os from 'node:os'
import { fileURLToPath } from 'node:url'

const require = createRequire(import.meta.url)
const here = path.dirname(fileURLToPath(import.meta.url))

const stateDir = fs.mkdtempSync(path.join(os.tmpdir(), 'hgx-test-'))
process.env.HGXRT_SOURCES = path.join(here, 'fixtures', 'hgx')
process.env.HGXRT_STATE = stateDir

const engine = require('../hgx-engine.js')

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

// ---------------------------------------------------------------- home
const home = engine.handle('demo.offline', 'home', {})
check('home 分类来自 manifest.catalog.channels', home.class.length === 2 && home.class[0].type_id === 'hot',
  JSON.stringify(home.class))
const first = home.list[0] || {}
check('home 列表字段映射', first.vod_id === '101' && first.vod_name === '替身新娘#1' &&
  first.vod_pic === 'https://img.example/101.jpg' && first.vod_remarks === '已完结 12 集' &&
  first.vod_class === '短剧', JSON.stringify(first))
check('home 第二集数的 remarks（未完结算更新至）', (home.list[1] || {}).vod_remarks === '更新至 3 集',
  (home.list[1] || {}).vod_remarks)

// ---------------------------------------------------------------- storage 持久
const home2 = engine.handle('demo.offline', 'home', {})
check('host.storage 跨上下文持久（第二次 visits=2）', (home2.list[0] || {}).vod_name === '替身新娘#2',
  (home2.list[0] || {}).vod_name)

// ---------------------------------------------------------------- category
const cat = engine.handle('demo.offline', 'category', { tid: 'new', pg: 2 })
check('category 分页映射', cat.page === 2 && cat.pagecount === 3 && cat.limit === 20 && cat.total === 6,
  JSON.stringify({ page: cat.page, pagecount: cat.pagecount, limit: cat.limit, total: cat.total }))
check('category 列表非空', cat.list.length === 2, cat.list.length)

// ---------------------------------------------------------------- search
const found = engine.handle('demo.offline', 'search', { wd: '替身', pg: 1 })
check('search 关键词透传', (found.list[0] || {}).vod_name === '搜索:替身', (found.list[0] || {}).vod_name)
check('search 分页字段', found.page === 1 && found.pagecount === 3, JSON.stringify(found.pagecount))

// ---------------------------------------------------------------- detail
const det = engine.handle('demo.offline', 'detail', { ids: ['101'] })
const vod = (det.list || [])[0] || {}
check('detail 基础字段', vod.vod_id === '101' && vod.vod_name === '详情:101' &&
  vod.vod_actor === '测试作者' && vod.vod_class === '短剧', JSON.stringify(vod).slice(0, 200))
check('detail 描述里的 sha256 正确', String(vod.vod_content || '').includes('sha=ba7816bf'),
  vod.vod_content)
const playFrom = String(vod.vod_play_from || '')
const playUrl = String(vod.vod_play_url || '')
const rows = playUrl.split('#')
check('detail 播放线路名', playFrom === 'HGhubX', playFrom)
check('detail 每集是 hgx.invalid 占位地址（http(s) 形态，避开 needsParse）',
  rows.length === 2 && /^第1集\$https:\/\/hgx\.invalid\/demo\.offline\/101\/1$/.test(rows[0]) &&
  /^第2集\$https:\/\/hgx\.invalid\/demo\.offline\/101\/2$/.test(rows[1]), playUrl)

// ---------------------------------------------------------------- play
const placeholder = rows[0].slice(rows[0].lastIndexOf('$') + 1)
const play1 = engine.handle('demo.offline', 'play', { flag: 'HGhubX', id: placeholder })
check('play 解析占位地址 → 真实地址', /^https:\/\/cdn\.example\/101\/1\.m3u8\?k=[0-9a-f]{8}$/.test(String(play1.url)),
  play1.url)
check('play 返回 parse=0 且带 header', play1.parse === 0 &&
  play1.header && play1.header.Referer === 'https://demo.example/', JSON.stringify(play1.header))
const play2 = engine.handle('demo.offline', 'play', { flag: 'HGhubX', id: placeholder })
check('playCache：第二次同集不再调用包（随机串相同）', play2.url === play1.url, play2.url)
const play3 = engine.handle('demo.offline', 'play', { flag: 'HGhubX', id: rows[1].slice(rows[1].lastIndexOf('$') + 1) })
check('playCache 按集区分（第2集是新地址）', play3.url !== play1.url, play3.url)
check('play 也认「第1集$https://…」整串', (() => {
  try {
    return engine.handle('demo.offline', 'play', { id: rows[0] }).url === play1.url
  } catch (e) {
    return false
  }
})())

// ---------------------------------------------------------------- 错误面
function expectThrow(fn, needle) {
  try {
    fn()
    return false
  } catch (e) {
    return String(e && e.message).includes(needle)
  }
}
check('未知包 → 可读错误', expectThrow(() => engine.handle('nope.pack', 'home', {}), 'HGhubX 包不存在'))
check('未知动作 → 可读错误', expectThrow(() => engine.handle('demo.offline', 'videos', {}), '不支持的动作'))
check('占位地址跨包 → 拒绝', expectThrow(
  () => engine.handle('demo.offline', 'play', { id: 'https://hgx.invalid/other.pack/101/1' }), '属于其它包'))

// 坏包：schemaVersion=2
const badDir = fs.mkdtempSync(path.join(os.tmpdir(), 'hgx-bad-'))
fs.writeFileSync(path.join(badDir, 'bad.schema.json'),
  JSON.stringify({ schemaVersion: 2, manifest: { id: 'bad.schema', apiVersion: '1', runtime: { kind: 'quickjs' } }, code: 'x' }))
// 需要重启引擎才能换 SOURCES_DIR：直接调 validate 路径不方便，这里用子进程方式验证
const { spawnSync } = require('node:child_process')
const probe = spawnSync(process.execPath, ['-e', `
  process.env.HGXRT_SOURCES = ${JSON.stringify(badDir)};
  const e = require(${JSON.stringify(path.join(here, '..', 'hgx-engine.js'))});
  try { e.handle('bad.schema','home',{}); console.log('NO_ERROR') }
  catch (err) { console.log(String(err.message)) }
`], { encoding: 'utf8' })
check('schemaVersion!=1 被拒', String(probe.stdout).includes('schemaVersion'), String(probe.stdout).trim())

// browserFill 包：导入期/运行时都标"需要浏览器取页"
fs.writeFileSync(path.join(badDir, 'needs.browser.json'), JSON.stringify({
  schemaVersion: 1,
  manifest: { id: 'needs.browser', apiVersion: '1', runtime: { kind: 'quickjs', entry: 'inline' },
    network: { mode: 'browser' } },
  code: 'module.exports = { home: function(){ return { items: [] } } }',
}))
const probe2 = spawnSync(process.execPath, ['-e', `
  process.env.HGXRT_SOURCES = ${JSON.stringify(badDir)};
  const e = require(${JSON.stringify(path.join(here, '..', 'hgx-engine.js'))});
  try { e.handle('needs.browser','home',{}); console.log('NO_ERROR') }
  catch (err) { console.log(String(err.message)) }
`], { encoding: 'utf8' })
check('browser 模式包 → 需要浏览器取页', String(probe2.stdout).includes('需要浏览器取页'), String(probe2.stdout).trim())

// 死循环：动作超时必须抛可读错误，且进程能正常退出（vm timeout 生效）
fs.writeFileSync(path.join(badDir, 'loop.forever.json'), JSON.stringify({
  schemaVersion: 1,
  manifest: { id: 'loop.forever', apiVersion: '1', runtime: { kind: 'quickjs', entry: 'inline' },
    network: { origins: [] } },
  code: 'module.exports = { home: function () { while (true) {} } }',
}))
const tLoop = Date.now()
const probe3 = spawnSync(process.execPath, ['-e', `
  process.env.HGXRT_SOURCES = ${JSON.stringify(badDir)};
  process.env.HGXRT_TIMEOUT_MS = '1200';
  const e = require(${JSON.stringify(path.join(here, '..', 'hgx-engine.js'))});
  try { e.handle('loop.forever','home',{}); console.log('NO_ERROR') }
  catch (err) { console.log(String(err.message)) }
`], { encoding: 'utf8', timeout: 20000 })
const loopMs = Date.now() - tLoop
check('死循环包被 vm timeout 掐断（不是进程挂死）',
  String(probe3.stdout).includes('超时') && loopMs < 15000, String(probe3.stdout).trim() + ' ' + loopMs + 'ms')

// ---------------------------------------------------------------- 真实包结构（可选）
// 仓库里不放真实源；若本机把黄果短剧包放在 fixtures/real 下就顺带验证 manifest 能过校验
const realDir = path.join(here, 'fixtures', 'hgx-real')
if (fs.existsSync(realDir)) {
  const files = fs.readdirSync(realDir).filter((f) => f.endsWith('.json'))
  for (const f of files) {
    const id = f.replace(/\.json$/, '')
    const probe3 = spawnSync(process.execPath, ['-e', `
      process.env.HGXRT_SOURCES = ${JSON.stringify(realDir)};
      process.env.HGX_ALLOW_PRIVATE = '1';
      const e = require(${JSON.stringify(path.join(here, '..', 'hgx-engine.js'))});
      try { const r = e.handle(${JSON.stringify(id)}, 'detail', { id: '1' }); console.log('OK') }
      catch (err) { console.log('ERR ' + String(err.message).slice(0, 120)) }
    `], { encoding: 'utf8', timeout: 30000 })
    const out = String(probe3.stdout).trim()
    // 无网络时允许"没连上"，但不能是包校验失败
    check('真实包 ' + id + ' 通过 manifest 校验（不报 schema/id/apiVersion）',
      !/schemaVersion|manifest\.id|apiVersion|runtime\.kind/.test(out), out)
  }
}

// ---------------------------------------------------------------- 汇总
try {
  fs.rmSync(stateDir, { recursive: true, force: true })
  fs.rmSync(badDir, { recursive: true, force: true })
} catch (_) {
  /* Windows 上偶发占用，忽略 */
}
console.log('\n===== HGhubX ' + pass + '/' + (pass + fail) + ' 通过 =====')
if (fail) process.exitCode = 1
