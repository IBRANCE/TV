// 最小 drpy2 var rule：只用到 home/category/search 的声明式规则。
// __HOST__ 由测试替换成 mock 站地址（规则文件不能写死随机端口）。
var rule = {
  title: 'drpy3 mock',
  host: '__HOST__',
  homeUrl: '/',
  url: '/list?type=fyclass&page=fypage',
  searchUrl: '/search?wd=**&page=fypage',
  class_name: '电影&剧集',
  class_url: 'movie&tv',
  searchable: 2,
  quickSearch: 0,
  filterable: 0,
  一级: 'div.item;a&&Text;img&&src;span.remark&&Text;a&&href',
  搜索: 'div.item;a&&Text;img&&src;span.remark&&Text;a&&href',
}
