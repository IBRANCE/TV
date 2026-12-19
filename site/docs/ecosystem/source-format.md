# 源包与配置格式

源包的核心是一个 `config.all.json`。这一页说明它的字段：桌面端真正读哪些、
写错了会怎样。规范源包以 CatVod **dex** 为主入口，桌面端的 JVM 会在导入时自动
把 dex 转成 class jar。

::: warning 只为排障与自制源包
这里描述的是 CatVod / TVBox / Fongmi 系的通用配置格式。项目不提供任何真实配置，
示例中的域名与令牌都是占位符。
:::

::: tip 只想快速起一个源
先看 [导入源包](/guide/source-pack)：现成的聚合源填地址就能导入。
要自己托管，目录结构、`source-pack.json` 与校验脚本见
[静态源服务](/ecosystem/source-service)。
:::

## 顶层结构

```json
{
  "spider": "https://example.com/spider-dex.jar;md5;<32位小写hex>",
  "sites": [],
  "parses": [],
  "lives": [],
  "rules": [],
  "ads": [],
  "proxy": [],
  "hosts": [],
  "doh": [],
  "headers": [],
  "parkSources": "https://example.com/packs/18no/park-sources"
}
```

| 键 | 桌面端是否使用 | 作用 |
|---|---|---|
| `spider` | ✅ | 爬虫 **dex** jar 地址，格式 `url;md5;<hex>` |
| `spiderJvm` | ✅ | 可选：class jar，JVM 侧优先读它；不写就自动把 `spider` 的 dex 转成 class |
| `sites` | ✅ | 站点表 |
| `parses` | ✅ | 解析器表 |
| `lives` | ✅ | 直播表 |
| `rules` | ✅ | 播放地址嗅探规则；开「广告分片过滤」时也用于删分片（见下） |
| `ads` | ✅ | 整域屏蔽（按 host），仅在 `policy.filterAds=true` 时生效 |
| `proxy` | ❌ | 按 host 的代理表：桌面后端不读它。全局出站代理在设置页「网络与加速 → 代理」（`policy.json`） |
| `hosts` | ✅ | 域名改写（仅 http） |
| `doh` | ✅ | DNS over HTTPS 服务商；只在开了安全 DNS 时用 |
| `headers` | ✅ | 默认请求头（扁平表） |
| `parkSources` | ✅ | Park 源脚本目录，导入时按 `index.json` 同步到 `{dataDir}/park-sources` |
| `hgxSources` | ✅ | HGhubX 源包目录，导入时同步到 `{dataDir}/hgx-sources`（站点写 `hgx:<id>`） |

`proxy` 保留字段只为给其它 CatVod 客户端用：填错、填成对象数组都不影响桌面端播放。

## `spider`

```
"spider": "https://example.com/spider-dex.jar;md5;d41d8cd98f00b204e9800998ecf8427e"
```

- 分号后是**该 jar 文件本身**的 MD5
- 已有同 MD5 缓存时复用，不重复下载
- 请求时**不把 `;md5;` 段发出去**：客户端先取前半段 URL 下载，再对文件算 MD5 比对
- 默认是**宽松模式**：MD5 不一致只记日志并继续挂载（配置作者换了包忘改 hash 很常见，
  直接拒绝会让整站静默消失）；要严格拒绝，设 `policy.jarStrictMd5=true`
  或启动参数 `-Dmeow.jarStrictMd5=true`
- **jar URL 必须带 `;md5;`**（或用带版本的不可变文件名）；不写时缓存命中就直接复用，
  换 jar 后客户端会一直用旧缓存
- 规范要求是 dex jar（ZIP 内有 `classes.dex`）。桌面端不写 `spiderJvm` 时，
  导入期用 `Dex2Jvm` 把它转成 class jar 并缓存；写了 `spiderJvm` 就直接用那份

## `sites`

```json
{
  "key": "示例站",
  "name": "示例站",
  "type": 3,
  "api": "csp_Example",
  "ext": "com.example.app",
  "searchable": 1,
  "changeable": 1,
  "timeout": 20
}
```

| 字段 | 说明 |
|---|---|
| `key` | **必须唯一**；同一个 jar 多个 ext 时要起不同 key（如 `Bili`、`Bili#2`） |
| `name` | 展示名 |
| `api` | 决定用哪个运行时，见下表 |
| `ext` | 传给 spider / 脚本的扩展参数；drpy 的 `./json/xxx.json` 导入时补成绝对 URL |
| `type` | CatVod 约定。桌面端按 `api` 形态分派，`type` 用于兼容与展示（`1` = CMS 直连） |
| `searchable` | 是否参与聚合搜索 |
| `jar` | 可选：站点级 **dex** jar 地址；省略时用顶层 `spider` |

导入时会保留的字段：`key`、`name`、`type`、`api`、`ext`、`searchable`、`filterable`、
`changeable`、`playerType`、`timeout`、`jar`、`style`；`hide`、`indexs` 等其它字段
落盘时丢弃（不会报错）。

`api` 的形态与去向：

| 写法 | 运行时 | 说明 |
|---|---|---|
| `csp_Xxx` | jar | 映射到 `com.github.catvod.spider.Xxx`，`key` / `name` 不参与选类 |
| `./js/xxx.js`（可带 `?v=3`） | drpy | 相对路径按**配置地址**补全；也接受 `js:` 前缀 |
| `./py/xxx.py` | pyrt | `.py` 在 pyrt 里执行，`.js` 由 pyrt 转发给 drpy |
| `park:<key>` | drpy（Park 引擎） | 脚本来自顶层 `parkSources`，`key` 即 `<key>.js` |
| `hgx:<包 id>` | drpy（HGhubX 引擎） | 包来自顶层 `hgxSources` |
| `http(s)://…` | 宿主直连 | 按 CMS 协议拉 `ac=list` / `ac=detail`，不需要 jar |

`api`、`ext`、`jar` 里的相对路径（`./x`、`../x`）在导入时按配置文件地址补成绝对
URL；`park:` / `hgx:` 不是路径，不会被拼成地址。`node:` 与内联 `py:` 没有对应运行时，
导入时会跳过并在 `skipped` 里给出原因。

::: tip 站点 jar 可以省略
没有 `jar` 时用顶层 `spider`；JVM 侧优先 `spiderJvm`，没有再走 dex→class 转换。
只有某站确实需要另一个 jar 时才写站点级 `jar`，写就要写 dex（class-only 的站点 jar
过不了源包校验）。
:::

## `parses`

```json
[
  { "name": "示例解析", "type": 1, "url": "https://example.com/parse?url=",
    "ext": { "header": { "User-Agent": "okhttp/3.12.0" },
             "flag": ["qq", "qiyi", "youku"] } }
]
```

| `type` | 行为 | 桌面端能否执行 |
|---|---|---|
| `0` | WebView 嗅探 | ⚠️ 服务端抓 HTML 近似（苹果CMS `player_aaaa`、JSON 里塞 m3u8 这两类）；纯 JS 拼地址拿不到 |
| `1` | `GET parseUrl + target` | ✅ |
| `2` | jar 里 `Json<Key>.parse` | 需要 jar 有对应类 |
| `3` | jar 里 `Mix<Key>.parse` | 同上 |
| `4` | 超级解析（并发） | ❌ 不执行（只收 0–3，其余报「服务端跑不了」） |

`ext.flag` 是**优先适配**：命中 flag 的解析器先跑；一条都没命中会回退到全部可用类型
（不是硬白名单），flag 必须原样透传。`ext.header` 是请求解析接口时带的头。

`type` 2 / 3 的 `url` 是 **jar 里的类后缀**（`Json<url>` / `Mix<url>`），不是网络地址；
`type` 1 / 0 的 `url` 才是地址（`type 1` 拼在播放地址前面，`type 0` 的 `url` 可留空）。

## `lives`

```json
[
  {
    "name": "示例直播",
    "type": 0,
    "url": "https://example.com/live.m3u",
    "epg": "https://example.com/epg.xml.gz",
    "ua": "okhttp/3.8.1",
    "timeout": 10
  }
]
```

- `type: 0`：纯 M3U / TXT
- `type: 3`：走 spider 的 `liveContent`（需要 jar 里有该实现；内置 jar 目前没有）
- `epg` 可选；桌面端当前不解析节目单，写不写都不影响播放
  （见 [点播与直播](/guide/vod-live)）

## `rules`：嗅探与广告分片

```json
[
  {
    "name": "示例规则",
    "hosts": ["lz", "ffzy"],
    "regex": ["#EXT-X-DISCONTINUITY\\r*\\n*#EXTINF:6.666667,[\\s\\S]*?#EXT-X-DISCONTINUITY"],
    "exclude": ["preview"]
  }
]
```

字段照抄 Fongmi 的 `Rule`：`hosts`、`regex`、`exclude`、`click`。桌面端用它做两件事：

1. **判播放地址**：页面嗅探出候选地址后，命中规则且不在 `exclude` 里 → 接受；
   命中 `exclude` → 拒绝。没有 `rules` 表时退回内置的三档判断。
2. **删广告分片**：`policy.filterAds=true` 时，m3u8 的 host 或任一分片 host 命中
   `hosts`，就用 `regex` 从清单里删匹配片段。**默认关闭**——规则来自网上，正则写宽了
   能把整集删空；开关打开时还有两条护栏：一个分片都不剩、或删掉超过一半时长，
   都回退原清单。

::: warning `hosts` 是子串匹配
`"lz"` 会匹配 `hd.lz.example.com`。写得太短会误伤正常分片。
:::

## `ads`：整域拒绝

```json
["static-ad.example.com", "/adcdn\\d+/"]
```

写法二选一：普通子串（域名），或 `/正则/`。匹配对象是**请求的 host**，
只在 `policy.filterAds=true` 时生效，与 `rules` 的语义不同，不要混用。

## `proxy`：按 host 代理表

```json
["raw.githubusercontent.com", ".*nivod.*"]
```

CatVod 生态里的按 host 代理表。**桌面后端不读这份表**，请求照常直连；
应用自己的全局出站代理在 设置 →「网络与加速 → 代理」（存 `policy.json`），
对所有后端出站生效，局域网与本机仍直连。

## `hosts`：域名改写

```json
[
  "hls.example.com=hls.example.com.cdn.example.net",
  "cdn9.example.xyz=203.0.113.10"
]
```

格式 `<原域名>=<替换域名或 IP>`。命中后请求的 host 被换掉，并补回原域名的 `Host` 头
（虚拟主机 / 防盗链需要）。**只在 http 上生效**：https 换 IP 会让 SNI 对不上，
多数 CDN 直接 421 / SSL 错误。

## `doh`：DNS over HTTPS

```json
[{ "name": "Google", "url": "https://dns.google/dns-query", "ips": ["8.8.4.4", "8.8.8.8"] }]
```

`ips` 是 DoH 服务的**引导 IP**，避免「解析 DoH 域名本身又要 DNS」的循环。
桌面端只在开启安全 DNS（`policy.safeDns`）时用它，并且 `policy.dnsProvider` 为空时
才取表里**第一个 `http` 地址**。

## `headers`：默认请求头

桌面后端读**扁平表**（全局生效，不按 host 过滤）：

```json
[{ "User-Agent": "okHttp/Mod-1.5.0.0" }]
```

只在调用方没给该头时兜底：spider 自己带的 `Referer` / `UA` 永远优先，
否则会把「某站点专用头」套到别的站点上。

## 多仓索引

```json
{
  "urls": [
    { "url": "https://example.com/site-a/config.json", "name": "仓 A" },
    "https://example.com/site-b/config.json"
  ]
}
```

两种写法都认：对象 `{url,name}` 与**裸字符串**（影视仓 / 饭太硬生态常见）。
裸字符串没有名字时，仓名取 URL 的主机名；仓地址写相对路径时按索引地址补全。

导入时**只取第一个仓**（与 Fongmi 的 `VodConfig.parseDepot` 一致）；其余仓在多仓
列表里给出，点「切到这个仓」再导入——同一时刻只有一个仓生效。
多仓本质是收藏夹，全部合并会让同名站点互相覆盖、搜索目标翻几倍。

探测结果落盘到数据目录的 `config.depot.json`（索引地址、仓列表、当前仓、探测时间），
重启后设置页仍能直接列仓切换，不用重新粘贴索引地址；超过 24 小时只标 `stale`
（提示刷新），不会自动删。`file://`、`clan://` 这类本地包协议不支持，探测时会明确报出来。

## 伪装配置：加密与 base64

生态里配置常被伪装成非 JSON，导入前会先剥壳（`core/ConfigText.java` 的 `decode()`）：

- **`2423…` 开头**：Hex 编码的 AES-CBC 密文，按标记取 key / iv 解密
- **8 位字母数字 + `**` + base64**：`**` 之后整段按标准 base64 解成 JSON

剥完仍不是 JSON 时报「不是 JSON 配置」——先确认地址返回的是配置本身，
而不是网页或加密包（4xx / 登录页也会走到这里）。

## 苹果CMS 直连

站点写成：

```json
{ "key": "示例CMS", "name": "示例CMS", "type": 1, "api": "https://example.com/api.php/provide/vod" }
```

后端按 CMS 协议直接拉 `ac=list` / `ac=detail`，不需要 jar。

两个实测坑：

- `vod_play_url` 是 **`$$$` 分隔的字符串**（不是数组），按 CatVod 契约解析；
  个别站返回结构不规范，播放信息要看具体站实现
- 不少采集站**静默忽略** `type_id`：请求分类后要校验返回条目是否落在请求分类（及其
  子孙分类）里，不认就只提供「最新更新」

## 源服务：静态目录

源服务不解析配置、不改 jar，只做两件事：**按原样提供 JSON，按原样提供 jar**。
目录结构、`park-sources/`、`source-pack.json` 与校验脚本见
[静态源服务](/ecosystem/source-service)。

硬规则摘要：

| 规则 | 要求 |
|---|---|
| 唯一入口 | `config.all.json`（多仓时根文件只放 `urls`） |
| 顶层 `spider` | dex jar，URL 带 `;md5;`；源包规范要求绝对 `http(s)` 地址 |
| 站点级 `jar` | 可选；写了必须是 dex |
| `spiderJvm` | 可选 class jar，不能作为唯一产物 |
| 地址 | 禁止 `127.0.0.1` / `localhost`（在别人的设备上指他自己） |
| 缓存 | 配置用 `Cache-Control: no-cache`；jar 靠 md5 / 版本号破缓存 |
| 编码 | UTF-8，无 BOM |
| 扩展爬虫 | 独立站点用站点级 `jar`；不要假设它会自动合并进主 jar |

## 排障顺序

配置导入后不生效时，按这个顺序查：

1. JSON 本身是否合法（多余的逗号、注释、BOM）
2. `sites[].key` 是否重复、`api` 是否缺失
3. `api` 形态与运行时是否匹配（`csp_` 要 jar 里有类；`.js` 要 drpy；`.py` 要 pyrt）
4. `spider` 的 MD5 是否与文件一致；站点级 `jar` 是否写成了 class 形态
5. 地址是否指向 `127.0.0.1`（换台设备后就指设备自己）
6. 导入响应的 `skipped` / `pendingSites` 里每条的 `reason`——它比界面提示具体

更细的字段语义与导入流程见开发文档 [配置系统](/dev/config-system) 与
[源运行时](/dev/source-runtimes)。
