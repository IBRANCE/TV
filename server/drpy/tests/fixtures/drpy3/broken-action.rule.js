// 能装载、但 detail 片段必抛：验证「调用异常」也回落旧引擎（不只是加载异常）。
var rule = {
  title: 'drpy3 broken action',
  host: 'http://127.0.0.1:1',
  detailUrl: 'http://127.0.0.1:1/detail/fyid',
  二级: 'js: throw new Error("drpy3 action boom")',
}
