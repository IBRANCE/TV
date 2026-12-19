// 只用于超时测试：搜索片段自己 await 5s，让适配层的 5s 预算先返回可读错误。
var rule = {
  title: 'drpy3 slow',
  host: 'http://127.0.0.1:1',
  searchUrl: '/search?wd=**',
  搜索: 'js: await new Promise(function (r) { setTimeout(r, 5000) }); VODS = []',
}
