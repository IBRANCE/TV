/**
 * compat.js 的契约测试（不联网，只起一个本地 HTTP 服务验 req buffer）。
 *
 * 跑法：`cd server/drpy && npm test`（smoke 之后执行）
 *
 * 覆盖：
 *   - 方言归一（短名 → *Content、homeVod 合并）
 *   - base64（UTF-8 往返）
 *   - md5 / md5X
 *   - aesX / desX（向量与 openssl 对拍；TV 的 Java 实现用同一组）
 *   - detectRuntime（ESM/npm → node；自包含 → quickjs）
 *   - wrapReq（字符串包装对象 / withHeaders / returnObj / buffer）
 *   - req({buffer:true}) 返回 ArrayBuffer
 */
import { spawn } from 'node:child_process'
import { createRequire } from 'node:module'

const require = createRequire(import.meta.url)
const compat = require('../lib/compat.js')
const { createSandbox, runQuery } = require('../host.js')

let pass = 0
let fail = 0
function check(name, cond, detail = '') {
  if (cond) {
    pass++
    console.log('PASS | ' + name)
  } else {
    fail++
    console.log('FAIL | ' + name + (detail ? ' | ' + detail : ''))
  }
}

const KEY16 = '1234567890123456'
const IV16 = '1234567890123456'
const IV8 = '12345678'
// 下面两个向量由 openssl 生成（不是拿同一份实现自证）：
//   printf hello | openssl enc -aes-128-cbc -K <hex(KEY16)> -iv <hex(IV16)> -base64
//   printf hello | openssl enc -des-ede3-cbc -K <hex(KEY16+KEY16[0:8])> -iv <hex(IV8)> -base64
const AES_HELLO = 'ObBxtb9plyPvM6ZEdBv6MQ=='
const DES_HELLO = 'JFARnMj7FwI='

async function main() {
  // ---------------------------------------------------------------- 归一
  const short = {
    home() {
      return '{"class":[{"type_id":"1","type_name":"电影"}]}'
    },
    homeVod() {
      return { list: [{ vod_id: '1', vod_name: '片' }] }
    },
    search() {
      return '{"list":[]}'
    },
  }
  const normalized = compat.normalizeSpider(short)
  check('短名归一：homeContent 存在', typeof normalized.homeContent === 'function')
  check('短名归一：searchContent 存在', typeof normalized.searchContent === 'function')
  check('短名归一：保留原方法', typeof normalized.home === 'function')
  check('短名归一：__meowDialect', normalized.__meowDialect === 'vbox')
  const home = normalized.homeContent(false)
  check('短名归一：homeVod 合并进 home', Array.isArray(home.class) && Array.isArray(home.list))

  const catvod = { homeContent() {}, searchContent() {} }
  check('已有 *Content 不包一层', compat.normalizeSpider(catvod) === catvod)

  // ---------------------------------------------------------------- base64
  const sb = createSandbox({})
  const samples = ['', 'abc', '你好', 'a😀b', 'line\nbreak\t"quote"']
  for (const s of samples) {
    const enc = compat.base64Encode(s)
    const dec = compat.base64Decode(enc)
    check('base64 往返：' + JSON.stringify(s), dec === s, enc + ' -> ' + dec)
  }
  check('base64(s)', compat.base64('abc') === 'YWJj')
  check("base64(s,'decode')", compat.base64('YWJj', 'decode') === 'abc')

  // ---------------------------------------------------------------- md5
  check('md5 已知向量', sb.md5('abc') === '900150983cd24fb0d6963f7d28e17f72')
  check('md5X === md5', sb.md5X('abc') === sb.md5('abc'))

  // ---------------------------------------------------------------- aes/des
  check('aesX 加密向量', sb.aesX('AES/CBC/PKCS5Padding', true, 'hello', false, KEY16, IV16, true) === AES_HELLO,
    sb.aesX('AES/CBC/PKCS5Padding', true, 'hello', false, KEY16, IV16, true))
  check('aesX 解密向量', sb.aesX('AES/CBC/PKCS5Padding', false, AES_HELLO, true, KEY16, IV16, false) === 'hello')
  check('desX 加密向量', sb.desX('DESede/CBC/PKCS5Padding', true, 'hello', false, KEY16, IV8, true) === DES_HELLO,
    sb.desX('DESede/CBC/PKCS5Padding', true, 'hello', false, KEY16, IV8, true))
  check('desX 解密向量', sb.desX('DESede/CBC/PKCS5Padding', false, DES_HELLO, true, KEY16, IV8, false) === 'hello')

  // ---------------------------------------------------------------- 能力探测
  check('自包含源 → quickjs', compat.detectRuntime('var spider={home:function(){}}').runtime === 'quickjs')
  check('绑定 import → node', compat.detectRuntime("import drpy2 from './lib/drpy2.min.js'").runtime === 'node')
  check('require → node', compat.detectRuntime("const c=require('cheerio')").runtime === 'node')
  check('node: → node', compat.detectRuntime("import fs from 'node:fs'").runtime === 'node')
  check('cheerio 副作用 import → node',
    compat.detectRuntime("import 'assets://js/lib/cheerio.min.js'").runtime === 'node')
  check('crypto-js 副作用 import → quickjs',
    compat.detectRuntime("import 'assets://js/lib/crypto-js.js'").runtime === 'quickjs')
  // 误判面（实测 .77 之前会把这些源拒成 node）：注释、字符串文案、对象属性、动态 import
  check('注释里的 require 不算', compat.detectRuntime("// require('cheerio')\nvar s={h:function(){}}").runtime === 'quickjs')
  check('块注释里的 import 不算', compat.detectRuntime("/* import x from 'cheerio' */var s={}").runtime === 'quickjs')
  check('字符串文案里的 require 不算',
    compat.detectRuntime('var t="please require(\'x\')";var s={}').runtime === 'quickjs')
  check('对象属性 .require 不算', compat.detectRuntime("var o={require:function(){}};o.require('x')").runtime === 'quickjs')
  check('动态 import → node', compat.detectRuntime("import('cheerio').then(function(){})").runtime === 'node')
  check('URL 里的 // 不当注释', compat.detectRuntime('var u="http://a/b";var s={}').runtime === 'quickjs')

  // ---------------------------------------------------------------- pdfh/pdfa 规则
  // 与 TV 的 Java Parser（CatVod 移植）对齐；同一组规则在两端应得到同样结果。
  const html2 =
    '<div class="list"><a class="item" href="/v/1" title="T1">第一<span>副</span></a>' +
    '<a class="item" title="T2">第二</a></div>'
  check('pdfh 多段 + Text', runQuery(html2, '.list&&a.item&&Text', false) === '第一副')
  check('pdfa 多段返回数组', runQuery(html2, '.list&&a.item', true).length === 2)
  check('pdfh -- 排除', runQuery(html2, '.list&&a.item--span&&Text', false) === '第一')
  check('pdfh || 属性回退', runQuery(html2, '.list&&a.item&&nope||href', false) === '/v/1')

  // ---------------------------------------------------------------- wrapReq
  const rawReq = () => ({ ok: true, status: 200, code: 200, content: 'abc', headers: { x: 'y' } })
  const wrapped = compat.wrapReq(rawReq)
  const r = wrapped('u')
  check('wrapReq 字符串可用', r.length === 3 && String(r) === 'abc')
  check('wrapReq .content', r.content === 'abc')
  const [rs, rh] = wrapped('u', { withHeaders: true })
  check('wrapReq withHeaders', String(rs) === 'abc' && rh.x === 'y')
  check('wrapReq returnObj', wrapped('u', { returnObj: true }).content === 'abc')
  const bin = compat.wrapReq(() => ({ __meowBuffer: Buffer.from([0, 255, 1]).toString('base64') }))('u')
  check('wrapReq __meowBuffer → Uint8Array', bin instanceof Uint8Array && bin.length === 3 && bin[1] === 255)
  const bin3 = compat.wrapReq(() => ({
    __meowBuffer: Buffer.from([0, 255, 1]).toString('base64'),
    __meowBufferType: 3,
  }))('u')
  check('wrapReq buffer=3 → ArrayBuffer', bin3 instanceof ArrayBuffer)

  // ---------------------------------------------------------------- req buffer
  // 服务必须跑在**子进程**里：syncRequest 会阻塞主线程（execFileSync/Atomics.wait），
  // 同进程的 HTTP 服务永远没机会 accept。
  const serverCode = [
    "const http=require('http')",
    "const s=http.createServer((req,res)=>{res.writeHead(200,{'Content-Type':'application/octet-stream'});res.end(Buffer.from([0,1,2,250,251,255]))})",
    "s.listen(0,'127.0.0.1',()=>console.log(s.address().port))",
  ].join(';')
  const child = spawn(process.execPath, ['-e', serverCode], { stdio: ['ignore', 'pipe', 'inherit'] })
  try {
    const port = await new Promise((resolve, reject) => {
      let buf = ''
      const timer = setTimeout(() => reject(new Error('子进程 HTTP 服务启动超时')), 8000)
      child.stdout.on('data', (d) => {
        buf += String(d)
        const m = buf.match(/^(\d+)\s*$/m)
        if (m) {
          clearTimeout(timer)
          resolve(Number(m[1]))
        }
      })
    })
    const ab = sb.req('http://127.0.0.1:' + port + '/bin', { buffer: 3 })
    const bytes = new Uint8Array(ab)
    check('req buffer=3 返回 ArrayBuffer', ab instanceof ArrayBuffer)
    check('req buffer 字节正确', bytes.length === 6 && bytes[3] === 250 && bytes[5] === 255,
      bytes.length + ':' + Array.from(bytes).join(','))
    const u8 = sb.req('http://127.0.0.1:' + port + '/bin', { buffer: 1 })
    check('req buffer=1 返回 Uint8Array', u8 instanceof Uint8Array && u8.length === 6 && u8[3] === 250)
  } finally {
    child.kill()
  }

  console.log('')
  console.log('===== ' + pass + '/' + (pass + fail) + ' 通过 =====')
  if (fail > 0) process.exit(1)
}

main().catch((e) => {
  console.log('FATAL', e && e.stack)
  process.exit(1)
})
