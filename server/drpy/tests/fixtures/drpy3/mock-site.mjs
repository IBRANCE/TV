// drpy3 测试用 mock 站：必须独立进程。
// 同步 req（sync-fetch）会阻塞调用方事件循环，同进程的 http server 永远回不了包。

import http from 'node:http'
import fs from 'node:fs'

const port = Number(process.argv[2])
const origin = 'http://127.0.0.1:' + port
const ruleFile = process.argv[3] || ''

function page(title, items) {
  const rows = items
    .map(
      (it) =>
        '<div class="item"><a href="/detail/' + it.id + '">' + it.name + '</a>' +
        '<img src="/pic/' + it.id + '.jpg"><span class="remark">' + it.remark + '</span></div>',
    )
    .join('')
  return '<html><head><title>' + title + '</title></head><body><div class="list">' + rows + '</div></body></html>'
}

const server = http.createServer((req, res) => {
  const u = new URL(req.url, origin)
  const send = (type, body) => {
    res.writeHead(200, { 'Content-Type': type + '; charset=utf-8', 'Content-Length': Buffer.byteLength(body) })
    res.end(body)
  }
  if (u.pathname === '/mock.rule.js' && ruleFile) {
    return send('text/javascript', fs.readFileSync(ruleFile, 'utf8'))
  }
  if (u.pathname === '/api/home') {
    return send('application/json', JSON.stringify({ classes: [{ id: 'movie', name: '电影' }, { id: 'tv', name: '剧集' }] }))
  }
  if (u.pathname === '/api/list') {
    const type = u.searchParams.get('type') || 'movie'
    return send('application/json', JSON.stringify({ list: [1, 2, 3].map((i) => ({ id: type + '-' + i, name: '片名 ' + i })) }))
  }
  if (u.pathname === '/api/search') {
    const wd = u.searchParams.get('wd') || ''
    return send('application/json', JSON.stringify({ list: [{ id: 's1', name: '搜索结果 ' + wd }] }))
  }
  if (u.pathname === '/list') {
    const type = u.searchParams.get('type') || 'movie'
    const pg = u.searchParams.get('page') || '1'
    return send('text/html', page('list', [
      { id: type + '-' + pg + '-1', name: '列表一 ' + type, remark: '第' + pg + '页' },
      { id: type + '-' + pg + '-2', name: '列表二 ' + type, remark: 'HD' },
    ]))
  }
  if (u.pathname === '/search') {
    const wd = u.searchParams.get('wd') || ''
    return send('text/html', page('search', [{ id: 's-' + encodeURIComponent(wd), name: '搜索: ' + wd, remark: '找到' }]))
  }
  return send('text/html', page('home', [
    { id: 'h1', name: '首页一', remark: 'HD' },
    { id: 'h2', name: '首页二', remark: '更新中' },
  ]))
})

server.listen(port, '127.0.0.1', () => console.log('ready'))
process.on('SIGTERM', () => server.close(() => process.exit(0)))