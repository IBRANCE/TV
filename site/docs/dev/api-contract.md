# API 契约

> 定位：前后端契约的**唯一权威来源**。形状以 `server/host/src/shared/ApiServer.java`
> 及 `routes/` 模块为准；本文只写代码当前会返回什么。
> 配套：[桌面架构](./architecture.md)、[前端手册](./frontend.md)、
> [播放](./playback.md)、[数据与状态](./data-state.md)。

---

## 目录

- [第零章 使用方式](#第零章-使用方式)
- [第一章 通用约定](#第一章-通用约定)
- [第二章 系统与配置](#第二章-系统与配置)
- [第三章 内容接口](#第三章-内容接口)
- [第四章 播放与解析](#第四章-播放与解析)
- [第五章 代理与弹幕](#第五章-代理与弹幕)
- [第六章 状态](#第六章-状态)
- [第七章 运维与本地能力](#第七章-运维与本地能力)
- [第八章 错误与降级](#第八章-错误与降级)
- [第九章 版本兼容](#第九章-版本兼容)
- [附录 A 显式路由全表](#附录-a-显式路由全表)

---

## 第零章 使用方式

### 0.1 这份文档解决什么

前端按本文写请求与解析，后端按本文输出。样例是**形状**不是固定值；
字段只增不改，前端必须容忍未知字段。

### 0.2 读取响应的四条规则

1. **先看 HTTP 状态码，再看 body。** 4xx/5xx 的错误信封固定为
   `{"code":-1,"msg":"…"}`；`code` 恒为 `-1`，没有符号化错误码。
2. **200 也可能是业务失败。** `/api/parse`、`/api/live/playlist`、`/api/lives`
   靠 `ok:false` + `msg` 区分；`/api/{site}/{action}` 返回**裸 CatVod JSON**，没有 `ok` 包装。
3. **时间单位不统一：** 毫秒是 `position` / `skips[].start,end` / `at` / `ep_at`；
   秒是 `pos` / `dur`。
4. **站点不存在不是 404。** 返回 200 + `{"code":-1,"msg":"该源在当前构建不可用…"}`。

---

## 第一章 通用约定

### 1.1 Base URL

| 形态 | 地址 |
|---|---|
| 桌面（插件宿主） | `http://127.0.0.1:9979`；被占时插件顺延 9980–9985，**以 `boot_info` 协商值为准** |
| 裸 JVM | `java … ApiServer --port=9979`；`TV_PORT` / `TV_BIND` 可覆盖（默认绑 `0.0.0.0`） |
| Web 开发 | Vite 代理 `/api` 到 `http://127.0.0.1:9979`（`VITE_API_TARGET` 可改），base 留空 |

前端 `api/index.ts` 的 `resolveBase()`：桌面端 `tv.api`（仅 `scope=desktop`）+ `boot_info`
的 `backend_base`（手填回环地址会让位给插件协商值）；Web 端带 scope 的 `tv.api` +
`VITE_API_BASE`；最后才是同源空串。
**桌面端没拿到确定地址时报错，绝不退化成同源请求**（否则会显示另一个后端的数据）；
仍是单后端 + 手填覆盖，没有多后端列表。

**本地插件端口**（manifest 的 `port` + `portFallback`，占用即顺延）：

| 插件 | 默认 | 备用 |
|---|---|---|
| apiserver | 9979 | 9980–9985 |
| drpy | 9330 | 9331–9334 |
| pyrt | 19331 | 19332–19335 |
| danmu-api | 9321 | 9322–9325 |

前端只能信 `boot_info` 的协商结果；jar 内 `Proxy` 的握手端口由 `Jars.pinProxyPort(port)` 固定成同一端口。

**站点 key 里的 `#` 必须百分号编码**：多实例 key 形如 `Bili#2`，直接拼 URL 会被当
fragment 截掉。后端按 `/` 切段后 `URLDecoder.decode`，传 `Bili%232`。

### 1.2 请求头、鉴权、限流

```
Content-Type: application/json      （POST 必带）
X-TV-Token: <token>               （可选；写操作）
```

- 令牌来源：`TV_AUTH_TOKEN` 优先，其次 `policy.authToken`；两处都空 = 关闭（默认）。
- **GET/HEAD/OPTIONS 永不拦**；写端点（`/api/state/*`、`config/{import,backup,history,site/remove,packs/remove,netdisk-cookie}`、
  `lives`、`policy`、`webdav`、`library/*`、`cache/*`、`health/*`、`transcode/*`、`logs`、
  `_clientlog`、`posters`、`scrape`、`source/*`、`egress/{scan,audit}`、`search/cache`、
  `llm/relay`、`cast`）需要令牌，也接受 `?token=`。
  缺失/不匹配 → `401 {"code":-1,"msg":"unauthorized: X-TV-Token required"}`。
- **跨源写**：默认 `TV_CORS` 未设或为 `*` 时不拦；只有配了 CORS 白名单，来源不在名单里
  的写请求才 403（`cross-origin write blocked`）。curl / 本机脚本不带 Origin，放行。
- 固定窗口限流（默认 10s）：`/api/parse` 30 次/窗口，`/api/proxy/*` 240 次/窗口；
  `policy.rateLimit` 可调，设 0 关闭。超限 → `429 {"code":-1,"msg":"too many requests"}`。

### 1.3 响应头

```
Content-Type: application/json; charset=utf-8
Access-Control-Allow-Origin: <请求的 Origin>      （无 Origin 时回 *）
Access-Control-Allow-Methods: GET,POST,DELETE,OPTIONS
Access-Control-Allow-Headers: Content-Type,Range,X-TV-Token,X-TV-Trace,X-TV-Scene,X-TV-Goal
Access-Control-Expose-Headers: Content-Length,Content-Range,Accept-Ranges,X-Danmaku-*
Cache-Control: no-store, no-cache, must-revalidate
```

- **CORS 默认放行任何来源**（`TV_CORS` 未设置或 `*`）；设逗号分隔白名单才收紧，
  `none` 只放行本机（`localhost` / `127.0.0.1`）与桌面壳（`tauri://localhost`、
  `http(s)://tauri.localhost`）。下发**请求的 Origin**，不是 `*`；非 `*` 时带 `Vary: Origin`。
- `no-store` 由 `ApiServer.sendText` 统一加；`routes/` 模块里用 `Api.sendJson` 的响应
  **不带**这个头（`/api/state/*` 等）。
- 文本响应超过 1KB 且客户端声明 `Accept-Encoding: gzip` 时会 gzip（图片/分片不走这里）。
- `Access-Control-Allow-Methods` 必须含 `DELETE`：浏览器对 DELETE 先发 OPTIONS，
  漏了会让收藏删除卡在预检。

### 1.4 错误信封

形如 `{"code":-1,"msg":"site and vod_id required"}`。
只有 `code` 与 `msg`；没有 `error`/`detail`/符号化 `code`。`msg` 可能含内部异常
（如 `cannot load spider X: ClassNotFoundException`），前端不要直接当用户文案。
例外：`/api/llm/relay` 用 `{"ok":false,"error":"…","hint":"…"}`（§7）。

---

## 第二章 系统与配置

### 2.1 `GET /api/health`

`ok` 的判据是 `(spiderJar || nativeSources > 0) && configLoaded`——只有原生源也能为真。
响应字段（`healthJson()`）：

| 字段 | 语义 |
|---|---|
| `version` / `sites` / `ext` / `configLoaded` / `spiderJar` / `nativeSources` | 版本、可见站点数、有 ext 的站点数、站点表非空、jar 可加载、原生源数 |
| `configuredSites` / `implementedSites` | 配置里的站点条数 / 当前真正可用的条数；差距大时看 `jars` 与 `/api/sites/pending` |
| `jars` / `jarFailedCount` / `jarEncrypted` | 每条外部 jar 的 `{spec,name,ok,md5Ok,bytes,encrypted,error?,encryptedReason?,md5Expected?,md5Actual?}` / 装载失败条数 / 加密 Guard 壳原因 |
| `spiderError` | 最近一次外部 jar 装载失败原因；空串 = 正常 |
| `capabilities` | 固定 `danmaku/search/proxy/webdav/dns/state/parse`，配外部弹幕时加 `danmakuExternal`。**没有** `live`/`multiDepot`/`progress`/`favorites` |
| `degraded` / `unsupported` / `disabled` | 降级 / 环境不支持（缺类、运行时未接）/ 手动停用 的 key 列表（各带 `*Count`） |
| `now` | 服务器毫秒。一批源用本机时间生成签名，偏差过大会「搜索静默为空」 |
| `authRequired` / `authSource` | 是否要令牌；`env`/`policy`/`none`（**绝不回显令牌**） |
| `danmakuApi` | `configured` 或 `builtin` |
| `dataDir` / `uptime` / `heap*` / `jsRuntime*` / `pyRuntimeAddr` | 运维诊断：数据目录、运行秒数、堆、脚本运行时熔断与 Python 地址 |
| `searchConcurrency` / `searchConcurrencyCapped` / `lastSearchMs` | 实际并发 / 是否被人为压低 / 上次聚合耗时 |
| `pool*` / `search*` / `threads` | 请求池与搜索池水位（`poolActive`、`poolQueue`、`searchActive`、`searchQueue`…） |

**能力位只能按实际名字判断**：Web 目前只消费 `state`（`hasStateCapability()`）。

### 2.2 `GET /api/sites`

```json
{"sites":[{"key":"Bili#2","name":"哔哩2","api":"csp_Bili","ext":"…",
           "health":{"ok":3,"fail":0,"degraded":false,"lastCostMs":880}}]}
```

- 只有 `key`/`name`/`api`/`ext?`/`health?`；**没有** `searchable`/`timeout`/`categories`。
- 默认只列「有实现 + 被配置承认」的站。`?includePending=1` 时追加配置里有、本构建
  加载不了的站：多带 `pending:true` 与 `reason`（加密壳 / jar 未装载 / 缺类）。
  **前端默认用不带 pending 的形态**；把 pending 项塞进可点列表只会变成点开即失败的幽灵站。
- `ext` 是**已转义的 JSON 字符串**（双重编码），前端 `tryParse` 一次。
- `health` 仅在有过记录时出现，字段：`ok/fail/degraded/disabled/unsupported/
  unsupportedReason/lastCount/lastCostMs/slowEmpty/timeoutStreak/lastTimeoutAt/
  lastOkAt/lastFailAt/skippedTimeout/skippedFailed/lastError`。
- 已按「有实现 + 被配置承认」过滤（`siteVisible`），没有实现的基线名不会出现。
- **隐私源**（见 2.2.2）：锁定时整条不下发；解锁后正常出现并多一个 `privacy:true`。
  这是“默认隐藏”的唯一真源，前端不要自己按名字过滤。
- 有 `health.unsupported` 的站也会出现在这里（类在、但实例化/初始化失败），
  同时会进 `/api/sites/pending`（见 2.2.1）。

### 2.2.1 `GET /api/sites/pending`

`[]` 或 `[{"key":"GuardOne","name":"加密一","api":"csp_GuardOne","reason":"加密接口…"}]`。
数据 = 配置里 `siteVisible` 为假、或运行期实例化失败过的站；原因由后端统一给，
前端不要自己猜。**不影响 `/api/sites` 的既有语义**。

### 2.2.2 `/api/privacy/*`（隐私源）

默认隐藏、输密码解锁的一组源。标记与密码都存在数据目录的 `privacy.json`
（PBKDF2 摘要 + 随机盐，文件仅属主可读写）；**不写进 `config.sites.json`**，
所以重新导入源配置不会冲掉标记。解锁是后端进程内状态：超过 `ttlMs`（由
`GET /api/privacy/status` 下发）自动回锁，重启后端也回到锁定。

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/privacy/status` | `{configured,locked,count,ttlMs,remainingMs?}`；仅解锁时带 `sites:[key…]` |
| POST | `/api/privacy/setup` | `{"password":"…"}`，首次设置（≥4 位），成功后立刻处于解锁态 |
| POST | `/api/privacy/unlock` | `{"password":"…"}`，成功 `{ok:true,status:{…}}`；错 401、连错 5 次 429 |
| POST | `/api/privacy/lock` | 立即锁定，并清空聚合搜索缓存 |
| POST | `/api/privacy/password` | `{"old":"…","new":"…"}` |
| POST | `/api/privacy/site` | `{"key":"X","private":true}`，需已解锁 |
| POST | `/api/privacy/visible` | `{"sites":["A","B#2"]}` → `{"ok":true,"sites":[…]}`，只回调用方送来的 key 里当前可见的；锁定的隐私源被剔除 |

锁定期间的对外行为是**一致地当作不存在**：`/api/sites`、`/api/sites/pending`、
`/api/config`、`/config.json` 不下发；`/api/{site}/{action}` 回 404（与拼错 key 同款、
不暴露“存在但被藏起来”）；`/api/search`、`/api/live`、`/api/health/probe` 跳过；
`/api/health/state` 与 disabled/degraded 名单里也不出现。解锁后这些出口恢复，
且 `/api/sites` 的条目带 `privacy:true` 供设置页画徽标。
`/api/state/progress` 的读取同样过滤：`site` 是锁定隐私源的条目不下发（单条查询回
`item:null`，与没有该记录同口径）。观看历史页面上对应的本地历史条目也隐藏，直到解锁。
本地历史在 localStorage，后端没法直接删；前端用 `/api/privacy/visible` 让后端筛一遍
本地已有的 site key，只记住其中被剔除的那些。该端点不下发调用方没提供的 key，
所以它不绕过“锁定期间不暴露隐私源名单”的约束。

### 2.3 `GET /api/config`

`{"sites":[{"key":"Douban","name":"豆瓣","api":"csp_Douban","type":3}],"lives":[…]}`。
仅 `{sites,lives?}`；`type` 固定 3、`api` 固定 `csp_<key>`。
**这是旧兼容端点，不是 CatVod 配置**；CatVod 客户端用 `/config.json`。

### 2.4 `GET /config.json`（CatVod 出口）

```json
{"spider":"http://<host>:9979/spider-latest.jar;md5;<实际下发文件的 md5>",
 "sites":[{"key":"干饭","name":"干饭","type":3,"api":"csp_AppDrama2",
           "ext":"com.juechufsh.android.xpg1","jar":"./spider-latest.jar"}],
 "parses":[],"lives":[],"rules":[],"ads":[],"proxy":[],"hosts":[],"doh":[],"headers":[]}
```

- `sites` 来自数据目录的 `config.sites.json`，**不是** `/api/sites` 的表；没有配置文件时为空数组。
- `type` 原样透传。`type=1` 的 api 是 http 地址，写成 3 会让客户端按 `csp_` 找类，整站消失。
- `ext` 可能是字符串或对象，**不能转 String**（会破坏 `{"json":…}`）。
- `csp_` 站点没写 `jar` 时补 `"./spider-latest.jar"`（相对路径，客户端按配置地址补全）。
- 只下发 **8 张数组表**；`wallpaper`/`logo`/`danmaku` 三个字符串字段**不下发**。
- `spider` 的 md5 必须是**这份响应实际给出的 jar** 的 md5；取不到 jar 时不写 `;md5;` 段。
- Base URL 由 `Host`/`Origin`/`Referer`/`X-Forwarded-Proto` 推导，并拼 `X-Forwarded-Prefix`；
  反代子路径部署（如 `/app/tv`）依赖它。

### 2.5 `GET /spider-latest.jar`

优先发 **dex 形态**（jar 内有 `classes.dex`），没有才回落 class 版。`ETag` = 文件 md5
（带引号），`If-None-Match` 命中 → `304`；不存在 → `404 {"code":-1,"msg":"spider jar not found"}`。

### 2.6 `GET/POST /api/policy`

- `GET` 返回 policy 全量但**摘掉 `authToken`**、补 `authRequired`；`POST` 浅合并
  （只覆盖传入的键），返回完整 policy（**含 `authToken`**）。坏 JSON → 400。
常用键：`authToken`、`corsOrigins`、`rateLimit{parse,proxy,windowSec}`、`filterAds`、
`safeDns`、`dnsProvider`、`jsRuntime`、`pyRuntimeAddr`、`parkRuntimeAddr`、`hgxRuntimeAddr`、
`danmakuApi`、`danmakuOrder`、`danmakuPrefetch`、`trustProxy`、`cacheQuotaGb`、
`cacheEvictMode`、`cacheDir`、`ffmpegPath`、`jarStrictMd5`、`llmRelay.enabled`、
`proxy{url,connectTimeoutMs}`、`playViaProxy`。
`proxy` 是应用级出站代理（HTTP/SOCKS5），与站点配置里的按 host `proxy` 表不是一回事；
`GET` 会把 `proxy.url` 的密码脱敏为 `***` 并带 `passwordSet`，脱敏值原样 `POST` 回来会被忽略。
`jarStrictMd5=true` 时 jar 的 `;md5;` 不一致按致命错误处理（默认 `false`：
不匹配仍挂载 + WARN，避免配置作者忘了改 hash 就整站消失）。

### 2.7 `GET/POST /api/config/import`

```json
{"url":"http://host/config.json","mode":"replace|merge","onConflict":"keep|replace|both",
 "dryRun":false,"replaceSpider":false,"proxies":["http://127.0.0.1:7890"]}
```

| 字段 | 默认 | 说明 |
|---|---|---|
| `mode` | `replace` | `merge` 保留现有站点再并入 |
| `onConflict` | `keep` | 仅 merge 生效；`both` 另起 `key#N` |
| `dryRun` | `false` | 只算 diff，不写盘 |
| `replaceSpider` | `false` | 用导入配置的顶层 `spider` 覆盖本地；装源包时必须 true |
| `proxies` | — | 拉配置时依次尝试的 HTTP 代理 |

成功响应：`{"ok":true,"imported":true,"url":"…","mode":"replace","sites":40,
"configured":45,"totalSites":56,"skipped":[{"api":"csp_X","reason":"…"}],
"pendingSites":[{"key":"X","name":"…","api":"csp_X","reason":"…"}],
"jars":[{"spec":"…","ok":true,"md5Ok":true,"encrypted":false}],
"hint":"已写入 45 站，当前只有 56 站可用（…）","depot":[],"dex2jvm":{},
"diff":{"toAdd":[],"toUpdate":[],"conflicts":[],"unchanged":0,"removed":[],
"total":40,"healthLost":[],"mode":"replace","onConflict":""},
"backup":{"exists":true,"at":0,"bytes":0,"sites":0}}`。

- `sites` 是**可用**站数；`configured` 是写进站点表的条数（含不可实现的）。
- `pendingSites`（字段名不能叫 `pending`：`GET` 的同名字段是后台任务布尔）列出
  未生效站与原因；`jars` 给每条外部 jar 的装载结果；`hint` 在「导入成功但一个站
  都用不了」时给一句可行动的结论。

`GET` 回最近一次摘要；从未导入 → `{"ok":true,"imported":false}`。
坏 JSON / 缺 url / 非 http(s) → 400；拉取失败 / 非 JSON → 502。

### 2.8 `POST /api/config/depot`（多仓探测）与 `GET`（缓存）

```json
POST {"url":"https://…/tvboxmuti.json"}
→ {"ok":true,"index":"…","active":"","probedAt":1732…,
   "entries":[{"name":"仓1","url":"…","ok":true,"sites":151,"csp":96,
               "inJar":96,"direct":0,"hint":"可用 96 站"}]}

GET  → {"ok":true,"cached":true,"index":"…","active":"…","probedAt":…,
        "stale":false,"entries":[…]}
```

- `POST` 探测：只读 `config.sites.json`、不重建站点表；单仓地址也接受（回一条
  `name:"当前地址"`）。`inJar + direct` 才是「导入后真能用几站」，排序按它。
- 探测结果落盘 `config.depot.json`（`{index,probedAt,active,entries}`），
  `GET` 不传 url 直接回缓存；探测超过 24h 只标 `stale`（不删）。
- `entries[].ok` 可能缺失：由“直接导入索引”生成的缓存条目录有 `name/url`，
  `ok` 未知（显示「未探测」）。
- `POST` 非 http(s) → 400；拉取失败 → 502。`GET` 无缓存 → `cached:false, entries:[]`。
- 导入接口（2.7）成功时额外回 `active`（当前生效的仓），并更新这份缓存。

### 2.9 `GET/POST/DELETE /api/config/backup`

`GET` → `{"ok":true,"backup":{"exists":bool,"at":ms,"bytes":N,"sites":N}}`；
`POST` 用备份覆盖并重建站点表（没有备份 → 404）；`DELETE` 删除备份。
全新安装不产生空备份（否则「恢复」按钮看起来可用、点了却清空一切）；
恢复前先解析一次 JSON，坏备份不写回。

### 2.10 `GET/DELETE /api/logs`

`GET` 参数 `level`/`tag`/`since`/`limit`（默认 500，上限 2000）。
响应 `{"ok":true,"stats":{…,"capacity":2000},"items":[…]}`；
`DELETE` → `{"ok":true}`。高频路径（`/api/health`、`/api/logs`、`/api/proxy/*`、
`/api/cache/*`、`/api/library/stream`、`/api/transcode/*`）不写入缓冲。

### 2.11 源探测 `/api/source-probe`

把「源在 TV 里能不能用」拆成三层逐层验证：**探活 → tab/列表/剧集 → 播放**。
`checks[].ok=false` 的项就是坏点，`problems` 是一句人话。结论看四个字段，不能只看 `ok`：

- `ok`：本次执行到的最深一层通过（`full`/`sample` 为播放项全过，`alive`/`display` 为浅层通过）。
- `scope`：本次结论覆盖范围——`full` 完整逐集 / `sample` 随机抽检 / `partial` 截断抽验 /
  `alive` 只探活 / `display` 到剧集。`full` 因 `maxEpisodes`/上限截断时降为 `partial`。
- `verified`：**只有** `scope=full`、未截断、所有播放项通过、且多轮稳定时才是 `true`；
  `sample`/`partial`/`alive`/`display`、多轮不稳、取消/预算耗尽一律 `false`。
- `note`：后端生成的结论说明（抽检、截断、多轮抖动/漂移、取消原因），前端直接展示。
  预算/取消/异常中断时后端会补一个失败 `check`（当前档），不会让前端误显示成「未测」；
  前端对旧数据里“有 note/problems 但没有失败 check”的结果显示「中断」，并直接展示原因。

兼容统计 `normal`/`abnormal`：后端 `isNormalResult()` 统计 `ok=true` 且 `depth` 不是
`alive`/`display` 的结果（即 `full` 与 `sample` 都可能计入 `normal`），所以抽检、截断或
多轮不稳仍可能被算进 `normal`；判断是否「完整验证」必须同时看 `verified` 与 `scope`。
前端角标把 `sample` 标为「抽检」、其他未完整验证标为「未全验」，不冒充正常源。

- `POST /api/source-probe`：body 字段
  - `sites` / `site`：站 key；**都不传**或 `all:true` = 全部已实现源（`allSiteKeys`，
    **含锁定中的隐私源**；对外站点表 / health 仍隐藏隐私源）。显式传 `sites: []` 表示空目标，
    直接回 `total:0`，不会退回全量。
  - `depth`：`alive` / `display` / `full`（默认）/ `sample`；未知值按 `full`。
    `sample` 每站覆盖，但随机抽一个 tab 下一部剧的一集。
  - `maxEpisodes`：每站最多验多少集。`full` 不传或 `0` 用上限 **50**，传 >50 也截到 50
    （不是“全部”）；`sample` 恒为 1。截断时 `scope=partial`、`play.limited:true`、`verified:false`。
  - `maxItems`：兼容保留字段，默认 1；当前探测主体不按它截断列表/搜索结果。
  - `parallelism`（别名 `concurrency`）：站级并行度 1–16，默认 8（可用 JVM 参数
    `-Dtv.probe.parallelism` 改默认）。每个源仍是一个串行链路，只是多个源同时跑；
    单站预算从该源真正开始执行时计时，排队不消耗预算。
    Guard 源（`Jars.isGuardSite`）走单独的低并行通道（默认 2，可用
    `-Dtv.probe.guardParallelism` 调整）：实测 4 路时 companion 会把 Guard 调用互相拖住，
    10 个 Guard 源全部超时；普通源并行度不受影响。
  - `rounds`：多轮复跑轮数 1–5（默认 1，自动夹到范围内）。同站独立跑 N 轮、**共享单站总预算**：
    任一轮通过取首个通过轮作为结论并带 `rounds`/`okRounds`，但若并非每轮都通过则标
    `unstable:true`、`verified:false`，`note` 写「复跑 N 轮仅 K 轮通过…」；
    全失败取多数坏点轮，`rounds`/`okRounds:0`、`verified:false`；各轮坏点不同时再标
    `unstable:true` 并追加坏点漂移 `note`/problem。预算耗尽提前结束时退化为实际跑过的轮数
    （通常 `rounds:1`）。
  - `async`：不传时 `targets>1` 默认异步。
  同步回 `{"ok":true,"total":N,"normal":N,"depth":"…","results":[publicResult…]}`；
  异步回 `{"ok":true,"taskId":"…","total":N,"depth":"…","parallelism":N}`。
- `GET /api/source-probe/task/{id}` → `{ok,taskId,done,depth,parallelism,total,finished,startedAt,endedAt,cancelled,normal,abnormal,results}`（边跑边看部分结果；结果同样过 `publicResult`）
- `POST /api/source-probe/task/{id}/cancel` → `{ok:true,taskId,cancelled:true}`；置取消标记并中断站级线程池，
  排队中的源不再启动，已返回结果保留；任务不存在/过期回 404
- `GET /api/source-probe/state` → 最近一次盘点 `{ok,at,durationMs,total,normal,abnormal,results,running,runningTask}`；
  `running` 是运行中任务 id 或空串；`runningTask` **始终存在**——没在跑时为 `{}`，在跑时
  `{id,depth,parallelism,total,finished,startedAt,elapsedMs,cancelled}`，刷新/重启后的前端靠它接回进度。
  `results` **只包含当前已实现站点**（`allSiteKeys`，含锁定隐私源，出口仍 `masked`）的结果，
  配置删站/改名留下的历史结果不再出口，`total/normal/abnormal` 与 `results` 同口径
  （2026-12-18 验收实测：文件里曾累积 897 条历史，而当前只有 101 源/100 配置）
- `DELETE /api/source-probe/state` → `{"ok":true}`；清空结果、取消运行中任务并递增状态代数，
  旧任务晚到的结果不会写回。

结果项（`results[i]`，未脱敏）：

```json
{"site":"…","name":"…","ok":false,"privacy":false,"at":1797432498735,"ms":4321,
 "depth":"full","scope":"full","verified":false,"rounds":2,"okRounds":1,"unstable":true,
 "note":"复跑 2 轮仅 1 轮通过（坏点：play→play），单轮结论有抖动",
 "checks":[{"id":"alive","ok":true,"detail":"home 正常（300ms）"},
           {"id":"tab","ok":true,"detail":"分类 8 个：…"},
           {"id":"list","ok":true,"detail":"分类列表 14 条 / 首页 0 条"},
           {"id":"episode","ok":true,"detail":"《…》28 集"},
           {"id":"play","ok":false,"detail":"0/28 集应用内可播，2 集失败"}],
 "problems":["不能播放：2/28 集失败（第01集 HTTP 404）"],
 "play":{"total":28,"checked":2,"okCount":0,"failCount":2,"external":0,"limited":false,
         "failed":[{"index":1,"name":"第01集","error":"HTTP 404"}],"ms":2315},
 "sample":{"mode":"full","tabId":"…","tabName":"…","tabs":[],"listFrom":"category",
           "vodId":"…","vodName":"…","episodes":28,"lines":1}}
```

`sample` 还可能带 `searchOnly:true`（纯搜索源）、`episodeIndex`/`episodeName`（`sample` 抽中的集）。
`play.limited:true` 表示只验了前 `checked` 集（被 `maxEpisodes` 或 50 集上限截断）。
`play.checked`/`okCount`/`failCount` 是应用内链路验证后的统计；`failed[].error` 是直接可读的坏点原因。
`play.external` 是失败集里「链接有效、但只能在网盘应用打开」的条数；`external===checked===failCount`
时前端角标标「外部」而不是红色「播不了」，链接本身失效（浅检不可达）不计入 `external`。

判据：`alive`=home 非空、合法 JSON 且不是错误包（`code<0`，或 `class`/`list` 都空但 `msg` 有值，
实测 Bili 会把内部异常吞成这种包）；`tab`=home.class 非空；`list`=首个 tab 的 category list 或
home.list 非空；`episode`=detail 的 `vod_play_url` 能拆出剧集；`play`=每集逐线 play（需要时走与
`/api/parse` 同源的解析），再按**应用页面实际使用的链路**验证。

**播放判据 = 应用内可播**（用户点播放后网页播放器真的能拿到媒体，而不是源站直链单独能打开）：

- http(s) 视频：回环调用 `GET /api/proxy/stream?url=…&referer=…&ua=…&headers=…&site=…`，
  与前端 `proxyStream()` 同形。这样 pyrt 代理解包、hosts 映射、代理出口/直连重试、m3u8 重写、
  本机 jar 分片代理（19979–19989）都按真实播放路径生效。源站直链私网会被 SSRF 挡住，
  但应用内通过本机代理能播的网盘分片仍判可播。
- HLS：读代理**重写后**的清单；master 跟一个变体，媒体清单再验首个 `#EXT-X-KEY`/`#EXT-X-MAP`
  与首个真实分片都能经同一代理取到字节。分片请求不带 `Range`（hls.js 也不带），避免把
  「源站不认 Range」误判成死链。
- DASH：Guard 的 `proxy://do=…` 由前端映射成 `/proxy/<do>.mpd`；探测调同一端点，并验 MPD
  的首个 `BaseURL`。Guard 的 BaseURL 已被重写成 `/api/proxy/stream?…`，分片仍走应用代理；
  直链 `.mpd` 的绝对 BaseURL 按浏览器行为直连验证（CORS 由浏览器决定，服务端无法代替）。
- 图集：前端 `<img>` 走 `/api/proxy/image?url=…&referer=…&ua=…`；探测调同一端点并只认
  `image/*`/图片魔数，绝不把网页当图。
- 网盘分享页（`parse=0` 且命中已知网盘域名）：只浅检链接可达，**不算应用内可播**；
  `play` 项失败并写「网盘分享链接有效，但只能在网盘应用里打开，应用内不能播放」，
  同时计入 `play.external`，前端标「外部」；浅检不可达则是真坏点，不计入 `external`、标「播不了」。
- 需要解析的地址（`parse!=0` 或非 http URL）解析结果必须是 `http(s)`，否则失败
  `解析返回无效地址：…`。
- CDN 出口差异仍由代理自身处理（403/404/451 或连接级失败直连重试一次），探测不再另写一套。

底层媒体预检（`probeMediaUrl*`）仍保留给网盘分享页可达性判断与自测/未启动宿主的兜底；
它**不再是** `play` 的最终判据——拿不到应用内链路的确定证据就判失败，超时/未知/未验证一律按不可播计。

三个特例（2026-12-17 抽检实测）：① 纯搜索源——home 无分类/列表的聚合源改用一次真实搜索验证，
搜得到就按搜索链路走 detail/play，`checks` 记「以搜索代替」、结果标 `sample.searchOnly:true`；
② 图集源——按上述应用内图片代理验首图，不再误报解析失败；③ 探测专用解析回退——包内无服务端解析器时借顶层表
做一次验证性解析（播放路径的包隔离不变），播放明细加注记「包内无服务端解析器，探测回退顶层表解析验证」，
这类站应补包内 parses 而不是当源坏。

`parsePlayLines` 与前端 `api/index.ts` 同规则（后端 `SourceProbeRoutes.parsePlayLines`）：
`vod_play_from` / `vod_play_url` 任一为空返回空；都按 `$$$` 拆线路、线路数以 froms 为准（不合成「线路N」，
缺失 group 为空）；每行按 `#` 拆集、跳过空段；单个 `$` 第一次出现处分名称/地址，没有 `$` 则名称和地址都取原串。

**锁定隐私源的脱敏出口**（`publicResult`，按**输出时当前锁定态**判断，解锁后旧结果恢复可见）：
输出恒为
`{"site":"","name":"","privacy":true,"masked":true,"maskedKey":"m-…","ok":…,"at":…,"ms":…,"depth":"…",…}`，
不泄露 site/name/剧名/tab/坏点上下文：

- `maskedKey` = `"m-"` + `SHA-256("source-probe:"+site)` 前 6 字节十六进制，同一源稳定不变；
  前端按它（缺省时按数组下标）做结果 map 的 key，不能用空 `site` 合并，否则多个脱敏源会互相覆盖。
  仍照常计入 `total/normal/abnormal` 统计，但只展示「隐私源结果已隐藏」，不对应任何真实站点。
- 仅保留 `ok/at/ms/depth`，若存在则保留 `scope/verified/rounds/okRounds/unstable`；
  `play` 只保留 `{total,checked,okCount,failCount,external,limited,ms}`（**不含 `failed` 明细**）；
  `sample` 只保留 `{mode,searchOnly?,episodes,lines}`；`checks:[]`、`problems:[]`。
- `note` 不直接透传，由匿名 `scope`/`unstable` 重建：`sample`→「抽检模式」、`partial`→「截断抽验」，
  不稳时追加「多轮结论不稳」，避免泄漏源名/剧名。

探测与生产链路**隔离**：探测调用经 `callProbe` 带线程级探针标记，`callInner` 对探针调用跳过
`HealthRoutes` 健康分记录、慢源/不支持标记、脚本运行时熔断与状态写入、`runtime` 告警日志，
 也不走搜索/缓存包装；不会因为一次盘点把正常源降档或让全站搜索误判运行时熔断。
 应用内播放自检的回环请求带进程内 `X-TV-Internal` 令牌，只跳过代理/解析限流；
 `/api/proxy/stream` 对这些请求不写 `stream/proxy/ads` 日志、`EgressStats` 与 trace，
 避免探测失败被诊断页当成生产播放故障。
结果写 `data/source-probe.json`，重启可读回；读取出口与落盘都按当前站点集合收敛，
不会把已删除站点的旧结果一直带下去。

> 探测是运维全量视角：默认覆盖所有已实现源，包括锁定中的隐私源；未锁定结果用 `privacy:true` 标记，
> 锁定中的结果在出口脱敏。这不改变 `/api/sites`、`health`、聚合搜索与直播对隐私源的隐藏口径。
---

## 第三章 内容接口

### 3.1 统一入口

```
POST /api/{site}/{action}
```

- `{site}` 是站点 **key**（多实例含 `#N`，需百分号编码），不是类名。
- `{action}`：`home|category|detail|search|play|live|action`。
- 响应是 spider 的 CatVod JSON **原样透传**（`play` 经 `normalizePlay`），没有 `ok` 包装。
- 站点不存在 / 类加载失败 → **200** + `{"code":-1,"msg":"该源在当前构建不可用（缺少 X）"}`；
  未知 action → 500（`IllegalArgumentException` 冒到最外层）。

**空结果兜底**（`emptyFallback`）：`home` → `{"class":[],"filters":{}}`；
`category`/`detail`/`search` → `{"list":[]}`；
`play` → `{"parse":0,"url":"","msg":"该源未提供播放地址"}`；`action` → 空 body。

### 3.2 `home`

请求里的 `filter` 被忽略：后端恒调 `homeContent(true)`。

```json
{"class":[{"type_id":"tv_hot","type_name":"热播剧集"}],
 "list":[{"vod_id":"1","vod_name":"…","vod_pic":"…","vod_remarks":"…"}],
 "filters":{"tv_hot":[{"key":"class","name":"类型","value":[{"n":"全部","v":"全部"}]}]}}
```

`filters` 是 `{type_id:[{key,name,value:[{n,v}]}]}`；筛选值用 `n`/`v`，不是 `name`/`value`。

### 3.3 `category`

`{"id":"tv_hot","page":1,"filters":{"class":"喜剧"}}`；`page` 可为数字或字符串。
响应字段完全由 spider 决定：`{"page":1,"pagecount":11,"limit":20,"total":219,"list":[…]}`。
**后端不做分页推算**：spider 不给 `pagecount`，响应里就没有；前端不能靠它以外的字段猜下一页。

### 3.4 `detail`

`{"id":"1292052"}`。`id` 以 `{`/`[` 开头时**整串传给 spider**，不按逗号拆——SP360 的 id
本身是 JSON；其余按逗号拆成 `List<String>` 批量详情。线路字段（前端侧）：`from` 用 `$$$`
分线路；`url` 线路间 `$$$`、集间 `#`、每集 `名称$地址`（用**最后一个** `$` 分割）。
豆瓣原生源的 `vod_play_from` 恒为空串（只有元数据没有线路），这是有意行为。

### 3.5 `search`

`{"wd":"兰香如故","pg":"1","quick":false}`；`quick` 被忽略。响应由 spider 决定，通常是
`{"list":[…],"page":1,"pagecount":1}`；空结果统一成 `{"list":[]}`，不会 200 + 空 body。
单站不聚合；聚合走 `POST /api/search`。

### 3.6 `live`

`POST /api/{site}/live` body `{"url":"…"}`，调 `liveContent(url)`，经 `normalizeLive` 归一
为数组（非数组当空）：`[{"name":"央视","channel":[{"name":"CCTV1","urls":["…"]}]}]`。
`urls` 里的 `$备用名` 原样保留，前端按 `$` 拆成同频道多线路。

### 3.7 `POST /api/search`（聚合）

请求 `{"wd":"…","threads":12,"sites":["A","B"]}`。

- `threads` 夹在 1–32；低内存设备按堆再压一层，`searchConcurrencyCapped` 说明被压低了。
- `sites` 省略 = 全站；跳过手动停用、环境不支持、连续超时、已失效的源，
  并保留至少 `MIN_ALIVE_SITES` 个源保底。
- 响应：`{"groups":[{"vod_name":"片名","vod_pic":"…","vod_remarks":"…",
  "sources":[{"site":"AppRJ","site_name":"潮流","vod_id":"123","remarks":"…"}]}],
  "skippedDegraded":3}`。
- **不按片名合并**：每源一条，否则详情页会丢线路；同名分组由前端做。
  噪音词命中时条目带 `"noise":true` 或被剔除。

**异步**：body 含 `"async":true` → 立即回 `{"taskId":"…","done":false,"returned":0,
"total":0,"noiseFiltered":0,"noiseDowngraded":0,"wd":"…"}`。
轮询 `GET /api/search/task/{id}`，`done:true` 时追加 `groups` 与 `count`；
任务保留最近 3 个、至少 60 秒。

**缓存**：`GET /api/search/cache` → `{size,max,fresh,stale,ttlHitSec,ttlMissSec}`；
`DELETE` → `{ok,cleared}`。默认命中 TTL 2 小时，空结果 180 秒。

---

## 第四章 播放与解析

### 4.1 `POST /api/{site}/play`

请求 `{"flag":"线路1","id":"http://a"}`（后端只读 `flag`/`id`，其余 body 键忽略）；响应是
spider 对象经 `normalizePlay` 的结果，**不是** `{ok,data}` 包装：

```json
{"parse":0,"url":"https://cdn.example/hls/index.m3u8",
 "header":"{\"Referer\":\"https://site/\",\"User-Agent\":\"…\"}",
 "qualities":[{"name":"1080P","url":"https://…/1080.m3u8"}],
 "subs":[{"url":"https://…/zh.srt","name":"简体","lang":"zh","format":"srt"}],
 "skips":[{"type":"opening","start":0,"end":95000},{"type":"ending","start":1380000}],
 "position":120000,
 "danmaku":"http://127.0.0.1:9979/api/proxy/danmaku?name=…&episode=1","jx":0}
```

| `url` 输入 | 处理 |
|---|---|
| 字符串 `"http://…"` | 原样 |
| 成对数组 `["标清","http://a","高清","http://b"]` | 取第一对地址，`qualities` 带标签 |
| 对象 `{"values":[{"n":"1080P","v":"http://h"}],"position":0}` | 取 `position` 指向项，`qualities` 全量 |

- 成对判定要求「奇数位是 http **且** 偶数位不是 http」；否则纯地址数组
  `["http://a","http://b"]` 会被误读成「标签=http://a」。纯地址数组按无标签处理，取第一个。
- `header` 统一成 **JSON 字符串**（spider 给对象时 `toString()`）。
- `position` / `skips` 单位**毫秒**；`skips[].type` 是 `opening|middle|ending`。
- `playerContent` 抛异常时返回 `{"parse":1,"url":"","msg":"该线路暂不可用：<Exception>"}`，
  不让整个请求 500。

### 4.2 `POST /api/parse`

请求 `{"url":"https://www.iqiyi.com/v_x.html","flag":"线路1","name":"可选"}`。
成功 `{"ok":true,"url":"https://cdn.example/parsed.m3u8",
"header":"{\"Referer\":\"https://jx.example/\"}","from":"解析器名"}`；
失败 `{"ok":false,"msg":"所有解析器都没返回可用地址","tried":4}`。

- `url` 先过**严格档 SSRF**（拒私网/回环），否则这端点就是「读内网 JSON」的探测口。
- 候选来自 `parses` 表；`flag` 是**优先适配**不是白名单：过滤后为空会退回全部可用解析器。
- 服务端支持 type 0/1/2/3，并发跑、先成功者胜（即 type 4 语义），
  总超时 `PARSE_TIMEOUT_MS = 15s`。
  - type 0 是**近似**：抓 HTML 按 `player_aaaa` / JSON 里的 m3u8 找地址；纯 JS 计算的拿不到。
  - type 2/3 反射 jar 里的 `parser.JsonXxx` / `parser.MixXxx`。
- `from` 是命中的解析器名，必须回传。`header` 合并解析器响应里的 `ua`/`referer`/`cookie`
  与配置头。解析器返回 `jx` 时原样带回，表示「还需再解析一次」。
- **没有 `skippedBrowser` 字段**：type 0 现在也会尝试。
- URL 是字符串直拼（`{parse.url}` + 播放页地址），不是 URL 编码——与上游一致。

---

## 第五章 代理与弹幕

### 5.1 `GET /proxy`（jar 端口握手）

不是 `/api/proxy`，是 jar 内 `com.github.catvod.spider.Proxy` 的探测端点：

- `?do=ck` → 纯文本 `ok`；其他 `do` → 反射 `Proxy.proxy(Map)`，把
  `(status, contentType, InputStream)` 原样回传；反射失败 / 无该类 → `501`，
  jar 内部抛异常 / 无 body → `502`。必须排在 `/api/proxy/` 兜底之前。

**为什么必须回 `ok`**：`Proxy` 的端口初值是 `-1`，首次 `getPort()` 从 9978 扫到 9999
请求 `{origin}/proxy?do=ck`，正文为 `ok` 才记住；否则 Hxq/Bili 会产出
`http://127.0.0.1:-1/proxy?...`。

### 5.2 `GET /api/proxy/stream`

```
/api/proxy/stream?url=<urlencoded>&referer=<urlencoded>&ua=<urlencoded>&headers=<JSON>
```

| 参数 | 说明 |
|---|---|
| `url` | 必填 |
| `referer` / `ua` | 留空时回退 `headers` 表；UA 最终兜底 `Mozilla/5.0` |
| `headers` | 额外请求头，JSON 对象；**最多 24 个**、序列化 **≤2048 字符**，超限整体丢弃 |

**禁用头**：`host`、`connection`、`content-length`、`content-type`、`transfer-encoding`、
`range`、`accept-encoding`、`te`、`upgrade`、`proxy-authorization`、`proxy-connection`。
值含 `\r`/`\n` 的条目丢弃（防注入）。分片 URL 继承同一份 `headers`，否则首片拿到、
后续分片又 403。

**行为：** SSRF 入口宽松档（允许局域网，拒回环/链路本地），重定向逐跳严格档、最多 5 跳
（超限 502）；Range 回 `206` + `Content-Range` + `Accept-Ranges: bytes`；同时最多 24 个分片
代理，超限 `503 {"code":-1,"busy":true,"msg":"分片代理繁忙，请重试"}`。m3u8 重写：
`/` 开头 → `origin + uri`，相对路径 → 当前清单目录 + uri，分片基准用**最终** URL。
`ads`/`rules` 默认关闭，`policy.filterAds=true` 才生效：`ads` 命中 host 丢弃；`rules`
按条目删时长或正则替换；护栏是「分片清零或删掉超过 50% 时长 → 回退原清单」。

### 5.3 `GET /api/proxy/image`

`/api/proxy/image?url=<urlencoded>[&referer=…][&ua=…]`。

- `url` 支持 `图片地址@Referer=…@User-Agent=…` 内嵌尾巴，也接受独立 `referer`/`ua`。
- 入口宽松档 SSRF；回环与云元数据仍拒绝。
- **先查磁盘海报缓存**：命中零网络请求，`Cache-Control: public, max-age=604800`，
  `X-TV-Poster: disk`。
- 未命中：按魔数判真实格式，不信任 `Content-Type`；能识别就按 `jpeg/png/gif/webp` 下发，
  识别不出退回上游类型。**AVIF/HEIC 一律 415**（内核支持参差，统一拒绝比让封面黑块好排查）。响应
  `Cache-Control: public, max-age=86400`，并顺手落盘。

### 5.4 `GET /api/proxy/danmaku`

```
/api/proxy/danmaku?name=片名&episode=1[&fresh=1]
/api/proxy/danmaku?url=<urlencoded>
```

- `name` 模式：多个弹幕源**并发**抓取、先命中先用（不再按顺序串行）。源集合与顺序由
  `policy.danmakuOrder` 配置，缺省 `iqiyi,tencent,aggregator`；配了自建 danmu_api 时
  默认顺序变为 `aggregator,iqiyi,tencent`（aggregator 桶 = `policy.danmakuApi` + 内置镜像）。
  30 分钟 TTL 缓存；`fresh=1` 跳过缓存强制重抓。`url` 模式：自家 `/xml?id=…` 就地解析、
  不做 HTTP 自调用，否则直接抓取。
- 响应 `text/xml`：`<i><d p="时间,模式,字号,颜色,时间戳,池,用户ID,弹幕ID">文本</d></i>`。
- 空结果也返回合法 XML `<?xml version="1.0"?><i></i>`，**不返回空 body**。
- 响应头：`X-Danmaku-Source`（命中的源）、`X-Danmaku-Count`（`<d ` 数量）、
  `X-Danmaku-Empty: 1`（这集没有弹幕）。

### 5.5 弹幕候选与两段式

**`GET /api/proxy/danmaku/search?name=…`**

```json
{"name":"片名","fixed":["爱爱","腾疼","悠悠","哔哔","…"],
 "sources":[{"label":"腾疼","count":197,"direct":130,"aggregator":67}],
 "items":[{"name":"片名 第1集","url":"/api/proxy/danmaku/xml?id=tencent:xxx:1",
           "source":"tencent","label":"腾疼","episode":1,"via":"direct"}]}
```

`name` 空 → `{"items":[],"sources":[],"fixed":[]}`（200）。上限 3000 条；
`sources[].count` 统计**截断后**的条数，保证「胶囊数字 == 能翻到的条数」。
排序：`episode` 升序 → `via`（direct 先）→ 源优先级 → name。

**`/list`** → 裸数组 `[{"name":"… 第N集","url":"/api/proxy/danmaku?name=…&episode=N"}]`，
无候选回 `[]`。**`/xml?id=源:资源ID:集数`** → `text/xml`，未知/空 id 也返回空 XML；
id 由我们自己的 `/list` 或 `/search` 生成，不依赖上游临时地址。
**`/prefetch`**（POST）立即返回 `{"ok":true,"queued":true|cached:true|disabled:true}`，
后台抓取；走与主请求**同一条降级链**（含用户配的 danmu_api，其默认限流 3 次/分钟——
预取一集只用 1 次额度，打不满）。开关：`policy.danmakuPrefetch`，默认开。

### 5.6 直播

**`POST /api/live`**（不校验 method，GET 空 body 也回 200）：
`{"groups":[{"site":"Xxx","site_name":"…","group":"央视",
"channels":[{"name":"CCTV1","urls":["…"]}]}],"tried":55,"failed":12,
"playlists":[{"name":"源名","url":"http://…/live.m3u"}]}`。总预算 12s；`urls` 可能带
`$备用名`，原样透传；`playlists` 只列直连地址，**不解析内容**。

**`POST /api/live/playlist`** body `{"url":"…"}` → `{"ok":true,"groups":[…],
"channels":42,"updated":"<Last-Modified>"}`；失败始终 200
`{"ok":false,"msg":"url required"|"url not allowed"|"HTTP 404"|"parse failed: …"}`。
认 `group-title` 与 `#genre#`；BOM/CRLF 会被清掉。

**`GET/POST/DELETE /api/lives`**：

- `GET` → `{ok,lives:[{name,url}],builtin:[url…]}`；`builtin` 是尚未被删的内置源 URL。
- `POST {name,url,verify?}` → 同 url 已存在只更新名字并回 `duplicate:true`；`verify:true`
  真拉一遍，失败回 `{ok:false,verified:false,msg}`（不写盘）。
- `DELETE {url}` → 删该 url 全部条目；不存在 → 404；缺 url → 400。删内置源时写
  `builtinLiveOff` 逐条禁用标记，否则下次读表又会补回默认值。

---

## 第六章 状态

存储 `state-progress.json` / `state-favorites.json` / `state-prefs.json`；
写入用 `STATE_LOCK` 串行化；文件缺失/损坏一律当空，不 500。

### 6.1 `GET/POST /api/state/progress`

**GET 单条** `?site=…&vodId=…`（`vod_id` 也认）→ `{"ok":true,"item":{"site":"AppRJ",
"vod_id":"123","pos":1421,"dur":2700,"flag":"线路1","ep":"第3集","ep_url":"…",
"ep_at":1792550000000}}`。无记录 → `{"ok":true,"item":null}`；只带一个键 → 400。
**GET 全量**（一个键都不带）→ `{"ok":true,"items":[…最多 500 条，按 ep_at 倒序…]}`。

**POST**（并集写）：`{"site":"AppRJ","vod_id":"123","ep":"第3集","pos":1421,
"dur":2700,"ep_at":1792550000000}` → `{"ok":true,"merged":true}`。

| 约束 | 说明 |
|---|---|
| `pos`/`dur` 单位 | **秒** |
| 合并键 | `site + vod_id`；只有 `ep_at` **严格大于**旧值才覆盖，否则 `merged:false` |
| `ep_at` / `pos` | `ep_at` 缺省或 ≤0 填服务端时间；`pos` 非有限数或 <0 → 400，`0` 合法 |
| 字段沿用 | 未带 `flag`/`ep`/`ep_url` 沿用旧值（显式空串可清空）；`dur=0` 不覆盖已知时长 |
| 容量 | 2000 条，超限按 `ep_at` 静默淘汰最旧 |

### 6.2 `GET/POST/PUT/DELETE /api/state/favorites`

**GET** → `{"ok":true,"items":[{site,vod_id,vod_name,vod_pic?,at}]}`，按 `at` 倒序，上限 5000。

**POST/PUT** `{"site":"AppRJ","vod_id":"123","vod_name":"片名"}` → `{"ok":true,"count":1}`。
幂等：同 `site+vod_id` 只更新元信息、**保留首次 `at`**；缺 `site`/`vod_id` → 400。
**DELETE** `?site=…&vodId=…` → `{"ok":true,"count":0}`；不存在也回 200（幂等），
且**不写盘**。其它方法 → 405。

### 6.3 `GET/POST/PUT /api/state/prefs`

**GET** → `{"ok":true,"at":1792737523880,"prefs":{"homeCols":8,"themeMode":"light"}}`。
从未写过 → `at=0`、`prefs={}`；前端据此判断「没有远端设置」，**不能拿空对象覆盖本地**。

**POST/PUT** 两种写法都收：`{"prefs":{…}}` 或字段摊在顶层。
响应 `{"ok":true,"applied":N,"prefs":{…合并后全量…},"at":…}`。

| 行为 | 说明 |
|---|---|
| 白名单才落盘 | 只接受 `STATE_PREFS_SYNC` 的 19 个键，未知键静默丢弃 |
| `applied:0` / 空 body | 全是不可同步字段 → 200 不写盘；空 body 或空 `prefs` → 400 |
| 增量合并 / 方法 | 只更新提交的键（`null` 删除）；只接受 GET/POST/PUT，其余 405 |

**可同步（19 项）**：`homeCols`、`searchThreads`、`searchLayout`、`cacheDays`、
`historyLimit`、`danmaku*`（6 项）、`autoNext*`（2 项）、`skip*`（4 项）、
`themeStyle`、`themeMode`。**不同步**：`volume`/`muted`/`liveVolume`/`liveMuted`/`rate`/`videoFit`、`wallpaper*`、
`webdavUrl`/`webdavPass`/`webdavUser`（**凭据绝不上传**）。

**没有 `/api/state/history`**：观看历史由 progress 派生。

---

## 第七章 运维与本地能力

按域分组的骨架；字段细节以代码为准，只列调用方必须知道的形状与约束。

| 端点 | 作用 | 关键约束 |
|---|---|---|
| `GET/POST /api/library`、`GET /api/library/stream` | 片库配置、列目录、流 | `path` 是**相对库根**的路径，服务端拼接；`stream` 必须透传 Range |
| `POST /api/webdav` | WebDAV 转发（PUT/GET/DELETE/MKCOL/PROPFIND） | **始终 200** + `{ok,status,body}`；传输失败 `ok:false,status:0,msg`；`PROPFIND` 默认 `Depth: 1`；body 截断 200KB |
| `/api/cache*`（10 条） | 离线缓存：批次、状态、续传、导出 | `GET /api/cache` 带 `cacheDirReloadRequired`；导出格式由 `X-TV-Export-Format`（mp4/ts）说明；`export-to` 仅回环可用 |
| `POST/GET/DELETE /api/transcode` | MKV/HEVC 现转 HLS | 不带 `src` 回 `{available,bytes}`（探测 ffmpeg）；首次 `state=running` 且清单为空**不能判失败**；状态 JSON 含 `duration`（源真实总时长，秒）/ `readySeconds`（已转出，含 `startOffset`，按清单 EXTINF 求和）/ `startOffset`；`start=N` 从源第 N 秒起转（参与幂等键，status/DELETE 必须带同一个值） |
| `GET/POST/DELETE /api/scrape` | 刮削 | 缺 `groups` / `title` → 400 |
| `GET/POST /api/cast` | DLNA 发现 / 控制 | POST 需 `device{controlUrl,…}`；投的 url 走宽松档 SSRF |
| `GET /api/dns/resolve?host=&provider=` | DoH A 记录 | provider 默认 `ali`，缓存 5 分钟；失败也 200，`ip:""` + `msg` |
| `GET/DELETE /api/posters` | 海报缓存统计 / 清空 | 清空回 `{ok:<删除数>}` |
| `POST /api/llm/relay` | 纯 Web 环境转发模型请求 | 默认 **403**，需 `policy.llmRelay.enabled=true`；body `{baseUrl,apiKey,body}` |

---

## 第八章 错误与降级

### 8.1 HTTP 状态码

| 状态 | 什么时候 | body |
|---|---|---|
| `200` | 正常；也可能业务失败 | 领域 JSON / `{"code":-1,"msg"}` / `{"ok":false,…}` |
| `400` | 坏 JSON、缺必填参数、参数超范围 | `{"code":-1,"msg":"…"}` |
| `401` | 写操作缺令牌 / 不匹配 | `unauthorized: X-TV-Token required` |
| `403` | SSRF 拒绝、跨源写、`export-to` 非回环、relay 未启用 | `{"code":-1,"msg":"…"}` 或 `{ok:false,error}` |
| `404` | 未知端点、任务/备份/缓存导出/jar 不存在 | `{"code":-1,"msg":"…"}` |
| `405` | 方法不允许 | `{"code":-1,"msg":"…"}` |
| `415` | 图片是 AVIF/HEIC | `upstream image format not supported: …` |
| `429` | 限流 | `too many requests` |
| `500` | 未知 action、未捕获异常、配置/状态写失败 | `{"code":-1,"msg":"<异常>"}` |
| `501` | `/proxy` 无 jar 能力 / 未知 `/api/proxy/*` | `{"code":-1,"msg":"…"}` |
| `502` | 上游拉取失败、重定向过多、代理无 body | `{"code":-1,"msg":"…"}` |
| `503` | 分片代理并发满 | `{"code":-1,"busy":true,"msg":"分片代理繁忙，请重试"}` |
| `304` | jar 的 `If-None-Match` 命中 | 无 body |

**站点不可用不是错误状态**：`/api/{site}/{action}` 类加载失败仍回 200 +
`{"code":-1,"msg":"该源在当前构建不可用（缺少 X）"}`。前端按 `code:-1` 处理。

### 8.2 业务失败的形状

| 场景 | 形状 |
|---|---|
| 解析失败 | 200 `{"ok":false,"msg":"…","tried":N}` |
| 线路不可用 | 200 `{"parse":1,"url":"","msg":"该线路暂不可用：…"}` |
| 站点返回空 | 200 `{"list":[]}` / `{"class":[],"filters":{}}` / play 兜底 |
| 搜索无词 | 200 `{"groups":[]}` |
| 直播列表失败 | 200 `{"ok":false,"msg":"…"}` |
| 片库单库连不上 | 200 `{"ok":false,"msg":"…"}`（其它库仍渲染） |
| WebDAV 传输失败 | 200 `{"ok":false,"status":0,"msg":"…"}` |
| 缓存导出无分片 | 404 `{"code":-1,"msg":"这一集还没有缓存分片；先下载完成再导出"}` |

### 8.3 降级

`capabilities` 是**声明**不是承诺：后端只报实际可用的能力。前端不应根据 `version`
猜能力（版本号不带语义）。当前 Web 只消费 `state` 一位。

---

## 第九章 版本兼容

1. **只增字段**：新增字段必须有默认值；删除/改名字段 = 破坏性变更。
2. **站点接口的顶层字段保留**：`home`/`category`/`detail`/`search` 直接透传
   `class`/`list`/`filters`/`page`，不额外包 `ok`。
3. **`/api/policy` 与 `/api/config` 保留**：新状态端点、`/config.json` 与它们并存。
4. 前端判断能力只看 `/api/health.capabilities`（缺失按空集合处理），不比较 `version`。

---

## 附录 A 显式路由全表

`equals(path)` 显式路由 90 余条 + 少量前缀兜底；准确数量以 `ApiServer.java` 的路由表为准
（2026-12-19 实测 95 处 `"...".equals(path)`）。
**路径即契约**：新增固定端点必须写进显式表，否则会掉到 `/api/{site}/{action}` 被当成站点名。

下表按 `ApiServer.handleInner()` 的显式 `equals(path)` 分支整理；
`/api/sites`、`/api/config`、`/api/search`、`/api/live`、`/spider-latest.jar` 是历史契约，
一并保留。

| 域 | 方法 | 路径 |
|---|---|---|
| 系统 | GET | `/api/health`、`/api/sites`、`/api/sites/pending`、`/api/config`、`/api/runtime/status`、`/config.json`、`/spider-latest.jar` |
| 系统 | GET/POST | `/api/policy`、`/api/config/import`、`/api/config/history`、`/api/config/netdisk-cookie` |
| 系统 | POST | `/api/config/depot`、`/api/config/site/remove`、`/api/config/packs/remove` |
| 系统 | GET/POST/DELETE | `/api/config/backup` |
| 系统 | GET | `/api/config/packs`、`/api/config/export` |
| 系统 | GET/DELETE | `/api/logs`、`/api/posters` |
| 系统 | POST | `/api/_clientlog`、`/api/source/refresh`、`/api/source/check-update` |
| 系统 | GET | `/api/source/*` |
| 内容 | POST | `/api/{site}/{home\|category\|detail\|search\|play\|live\|action}`、`/api/search`、`/api/search/cancel` |
| 内容 | GET | `/api/search/task/{id}` |
| 内容 | GET/DELETE | `/api/search/cache` |
| 内容 | GET/POST/DELETE | `/api/lives` |
| 内容 | POST | `/api/live`、`/api/live/playlist` |
| 内容 | GET/POST | `/api/podcast/feed`（`?url=` 抓取并解析 RSS/Atom） |
| 解析 | POST | `/api/parse` |
| 代理 | GET | `/proxy`、`/api/proxy/stream`、`/api/proxy/image`、`/api/proxy/danmaku`、`/api/proxy/danmaku/search`、`/api/proxy/danmaku/list`、`/api/proxy/danmaku/xml` |
| 代理 | POST | `/api/proxy/danmaku/prefetch`、`/api/proxy/test`（`{"url":"https://…"}`，只回出口类型/状态码/耗时，不回正文；目标限公网 http(s)） |
| 状态 | GET/POST | `/api/state/progress` |
| 状态 | GET/POST/PUT/DELETE | `/api/state/favorites` |
| 状态 | GET/POST/PUT | `/api/state/prefs` |
| 健康 | POST | `/api/health/probe`、`/api/health/degrade`、`/api/health/reset`、`/api/source-probe`、`/api/source-probe/task/{id}/cancel` |
| 健康 | GET | `/api/health/state`、`/api/source-probe/state`、`/api/source-probe/task/{id}` |
| 投屏 | GET/POST | `/api/cast`、`/api/cast/health`、`/api/cast/base`、`/api/cast/receiver`、`/api/cast/receiver/pending`、`/api/cast/session`、`/api/cast/command`、`/api/cast/progress` |
| 片库 | GET/POST | `/api/library` |
| 片库 | GET | `/api/library/stream` |
| 本地 | POST | `/api/webdav`、`/api/llm/relay` |
| 本地 | GET | `/api/dns/resolve`、`/api/transcode/status`、`/api/transcode/{id}/index.m3u8`、`/api/transcode/{id}/{seg}` |
| 本地 | GET/POST/DELETE | `/api/cache`、`/api/transcode`、`/api/scrape` |
| 本地 | POST | `/api/remux`（在线源 `-c copy` 成可 seek 的渐进式 MP4） |
| 本地 | GET | `/api/remux/status`、`/api/remux/{id}/full.mp4` |
| 本地 | POST/GET | `/api/cache/batch`、`/api/cache/status`、`/api/cache/tasks`、`/api/cache/resume`、`/api/cache/control`、`/api/cache/grouped`、`/api/cache/poster` |
| 本地 | GET/POST | `/api/cache/export`、`/api/cache/export-to` |
| 运维 | POST | `/api/egress/scan`、`/api/egress/audit`、`/api/egress/observe` |
| 运维 | GET | `/api/egress`、`/api/net/lan`、`/api/net/scan`、`/api/trace`、`/api/metrics`、`/api/diagnostics/bundle`、`/api/diagnostics/client` |
| 运维 | POST | `/api/trace/ingest` |

**兜底：** `/api/search/task/*`、`/api/library/*`、`/api/cache/*`、`/api/state/*`、
`/api/health/*` 未知子路径 → 404；`/api/proxy/*` 未知 → 501 `proxy not implemented`；
其余 `/api/*` 按 `{site}/{action}` 分派，段数不足 → 404。
