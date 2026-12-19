// 故意不是 drpy2 规则：让 load2x 抛 "源代码未定义 var rule 对象"，
// 用来验证 worker 会回落到旧引擎，而不是把 drpy2.min.js 站点直接判死。
var something = 1
