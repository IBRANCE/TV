/**
 * drpy 运行时的宿主契约测试（**不联网**、不依赖 drpy2）。
 *
 * 跑法：`cd server/drpy && npm test`
 *
 * 覆盖：ESM→CJS 转换（含 CJS default 兼容）、`req().content` 形状、
 * `String.prototype.rstrip`、`cheerio.jinja2`、`compatPatch`（let/var 冲突）、
 * 以及动作分派。
 *
 * 为什么不连真实站点：CI 与受限环境都可能没有出网；而且真实 drpy2
 * 有 64KB 且会 import 第三方 CDN，两个都不适合进仓库。
 * 需要验真实 HTTP 时另用 `scripts/verify-drpy-live.mjs`（手动、需网络）。
 */
import { createRequire } from 'node:module'

// --worker：强制同步 HTTP 走 worker_threads（iOS 端内路径，见 sync-http.js）。
// 必须在 require host.js 之前设，sync-http 在加载期读这个开关。
if (process.argv.includes('--worker')) process.env.TV_SYNC_HTTP = 'worker'

const require = createRequire(import.meta.url)
const { loadSpider } = require('../host.js')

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

/** 固定数据的 req 替身：形状必须与宿主一致（对象 + content + 可字符串化） */
function fakeReq(url) {
  const u = new URL(url)
  let body
  if (u.pathname === '/api/home') {
    body = { classes: [{ id: '1', name: '电影' }, { id: '2', name: '剧集' }] }
  } else if (u.pathname === '/api/list') {
    const t = u.searchParams.get('type') || '1'
    body = { list: [1, 2, 3].map((i) => ({ id: t + '-' + i, name: '片名 ' + i })) }
  } else if (u.pathname === '/api/search') {
    body = { list: [{ id: 's1', name: '搜索结果 ' + (u.searchParams.get('wd') || '') }] }
  } else {
    body = {}
  }
  const content = JSON.stringify(body)
  const out = { code: 200, headers: {}, content }
  out.toString = () => content
  return out
}

function localPath(rel) {
  return new URL(rel, import.meta.url).pathname.replace(/^\/([A-Za-z]:)/, '$1')
}

async function main() {
  const spider = await loadSpider(localPath('../tests/stub-engine.js'), 'http://fake.local/', { req: fakeReq })

  check('脚本加载出 home/category/search', typeof spider.home === 'function' && typeof spider.category === 'function')

  const home = await spider.home()
  check('home 返回 2 个分类', (home.class || []).length === 2, JSON.stringify(home.class))
  check('req().content 拿到正文', home.class[0].type_name === '电影', JSON.stringify(home.class[0]))
  check('String.prototype.rstrip 生效', spider.host === 'http://fake.local', String(spider.host))
  check('cheerio.jinja2 渲染 {{...}}', home.filterUrl === 'area=1&page=2', String(home.filterUrl))

  const cat = await spider.category('2', '1')
  check('category 返回 3 条', (cat.list || []).length === 3, JSON.stringify(cat.list))
  check('category vod_id 正确', cat.list[0].vod_id === '2-1', JSON.stringify(cat.list[0]))

  const se = await spider.search('测试')
  check('search 返回 1 条', (se.list || []).length === 1, JSON.stringify(se.list))

  // ESM 命名导出：`export function/const` 必须挂到 module.exports，
  // 否则 `import {x}` 拿到 undefined（qist 系 14 个源曾整站加载失败）。
  const named = await loadSpider(localPath('../tests/fixtures/esm-named/engine.js'), '', { req: fakeReq })
  const nh = await named.home()
  check('ESM 命名导出可用', nh.tag === 'namednamed', JSON.stringify(nh))

  // P0：vbox/Fongmi 短名脚本 → CatVod *Content 归一
  const vbox = await loadSpider(localPath('../tests/vbox-short-spider.js'), '', { req: fakeReq })
  check(
    'vbox 短名归一出 *Content',
    typeof vbox.homeContent === 'function' && typeof vbox.categoryContent === 'function',
  )
  const vh = await vbox.homeContent(false)
  const vhj = typeof vh === 'string' ? JSON.parse(vh) : vh
  check('vbox homeContent 拿到分类', vhj.class?.[0]?.type_id === 'hg', JSON.stringify(vhj))

  const vc = await vbox.categoryContent('hg', '1', false, {})
  const vcj = typeof vc === 'string' ? JSON.parse(vc) : vc
  check('vbox categoryContent 拿到列表', vcj.list?.length === 1, JSON.stringify(vcj))
  check(
    'vbox getProxy 指向图片代理',
    String(vcj.list?.[0]?.vod_pic || '').startsWith('/api/proxy/image?'),
    String(vcj.list?.[0]?.vod_pic),
  )

  const vd = await vbox.detailContent(['abc'])
  const vdj = typeof vd === 'string' ? JSON.parse(vd) : vd
  check('vbox detailContent 取首 id', vdj.list?.[0]?.vod_id === 'abc', JSON.stringify(vdj))

  const vs = await vbox.searchContent('关键字', false, '1')
  const vsj = typeof vs === 'string' ? JSON.parse(vs) : vs
  check('vbox searchContent', vsj.list?.[0]?.vod_name === '关键字', JSON.stringify(vsj))

  const vp = await vbox.playerContent('黄果', 'e1', [])
  const vpj = typeof vp === 'string' ? JSON.parse(vp) : vp
  check('vbox playerContent', vpj.url === 'https://v/e1', JSON.stringify(vpj))

  const vx = await vbox.localProxy({ url: 'u' })
  check('vbox localProxy 别名', Array.isArray(vx) && vx[0] === 200, JSON.stringify(vx))

  // iOS 端内（nodejs-mobile）没有全局 fetch：V8 没编 WASM，undici 起不来。
  // 走 URL 的脚本必须能靠 sync-fetch 兜底，否则整站报 fetch is not defined。
  //
  // 服务端必须另起进程：sync-fetch 用 Atomics.wait 阻塞主线程，
  // 同进程的 http server 永远没机会回包（第一版就踩了这个，报 aborted）。
  const net = await import('node:net')
  const { spawn } = await import('node:child_process')
  const port = await new Promise((res) => {
    const s = net.createServer()
    s.listen(0, '127.0.0.1', () => {
      const p = s.address().port
      s.close(() => res(p))
    })
  })
  const fixturePath = localPath('../tests/vbox-short-spider.js')
  const srvCode =
    'const http=require("http"),fs=require("fs");' +
    'const t=fs.readFileSync(' + JSON.stringify(fixturePath) + ',"utf8");' +
    'http.createServer((q,s)=>{s.writeHead(200,{"Content-Type":"text/javascript"});s.end(t)})' +
    '.listen(' + port + ',"127.0.0.1")'
  const child = spawn(process.execPath, ['-e', srvCode], { stdio: 'ignore' })
  const savedFetch = globalThis.fetch
  try {
    await new Promise((r) => setTimeout(r, 500))
    globalThis.fetch = undefined
    const viaHttp = await loadSpider('http://127.0.0.1:' + port + '/spider.js', '', { req: fakeReq })
    check('无全局 fetch 时仍能下载 http 脚本', typeof viaHttp.homeContent === 'function')

    // req 要同时满足两派脚本：Fongmi 把返回值当字符串用（.includes/.length），
    // CatVod 读 .content。返回 String 包装对象即可两边都成立。
    const reqSpider = await loadSpider(
      'js:module.exports={homeContent:function(){var r=req("http://127.0.0.1:' + port + '/spider.js");' +
        'return JSON.stringify({class:[],list:[{vod_id:String(r.length===r.content.length),vod_name:String(r.content.length>100)}]})}}',
      '',
    )
    const rh = JSON.parse(String(await reqSpider.homeContent(false)))
    check('req 返回值可当字符串用', rh.list[0].vod_id === 'true', JSON.stringify(rh))
    check('req 返回值保留 .content', rh.list[0].vod_name === 'true', JSON.stringify(rh))
  } finally {
    globalThis.fetch = savedFetch
    child.kill()
  }

  /*
   * 远程模块磁盘缓存：qist 系一次加载要串行拉多个 lib，冷启动会撞 6s 任务超时；
   * worker 被杀后若还从零再拉就永远起不来（2026-12-20 实测 360影视冷 36s / 热 2.3s）。
   * 用两个**独立进程**加载同一个源：第二个进程必须命中磁盘缓存，lib.js 只该被请求一次。
   */
  const cacheDir = localPath('../tests/fixtures/http-cache')
  const cachePort = await new Promise((res) => {
    const s = net.createServer()
    s.listen(0, '127.0.0.1', () => {
      const p = s.address().port
      s.close(() => res(p))
    })
  })
  const cacheSrv =
    'const http=require("http"),fs=require("fs"),path=require("path");' +
    'let n=0;' +
    'http.createServer((q,s)=>{' +
    'if(q.url==="/__count"){s.end(String(n));return}' +
    'if(q.url==="/lib.js")n++;' +
    'const f=path.join(' + JSON.stringify(cacheDir) + ',q.url);' +
    'try{s.writeHead(200,{"Content-Type":"text/javascript"});s.end(fs.readFileSync(f))}' +
    'catch(e){s.writeHead(404);s.end()}' +
    '}).listen(' + cachePort + ',"127.0.0.1")'
  const cacheSrvProc = spawn(process.execPath, ['-e', cacheSrv], { stdio: 'ignore' })
  try {
    await new Promise((r) => setTimeout(r, 500))
    const { spawnSync } = await import('node:child_process')
    const childCode =
      'require(' + JSON.stringify(localPath('../host.js')) + ')' +
      '.loadSpider("http://127.0.0.1:' + cachePort + '/engine.js","")' +
      '.then((s)=>s.home()).then((h)=>process.stdout.write(JSON.stringify(h)))'
    const run = () => spawnSync(process.execPath, ['-e', childCode], { encoding: 'utf8' })
    const one = run()
    const two = run()
    const httpMod = await import('node:http')
    const hits = await new Promise((res, rej) => {
      httpMod.get('http://127.0.0.1:' + cachePort + '/__count', (r) => {
        let b = ''
        r.on('data', (d) => { b += d })
        r.on('end', () => res(Number(b)))
      }).on('error', rej)
    })
    check('远程模块首次加载可用', JSON.parse(one.stdout || '{}').tag === 'cached', one.stderr)
    check('远程模块第二次加载命中磁盘缓存', JSON.parse(two.stdout || '{}').tag === 'cached', two.stderr)
    check('lib.js 只被网络请求一次', hits === 1, 'hits=' + hits)
  } finally {
    cacheSrvProc.kill()
  }

  console.log('')
  console.log('===== ' + pass + '/' + (pass + fail) + ' 通过 =====')
  if (fail > 0) process.exit(1)
}

main().catch((e) => {
  console.log('FATAL', e && e.stack)
  process.exit(1)
})
