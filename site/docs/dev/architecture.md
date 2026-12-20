# 单端桌面架构

> 定位：**当前架构与决策记录**。写代码里已经成立的结构、边界与约束。
> 「当前」陈述以 `server/host/src/shared/`、`client/apps/desktop/src-tauri/src/`
> 与 `client/apps/web/src/api/index.ts` 为准；引用代码只写「文件 + 符号名」，
> 行号会漂，定位请自己 grep。
> 相关：[API 契约](./api-contract.md)、[配置系统](./config-system.md)、
> [插件系统](./plugin-system.md)、[源运行时矩阵](./source-runtimes.md)、
> [前端手册](./frontend.md)、[播放](./playback.md)、[测试](./testing.md)。

---

## 目录

- [第零章 结论先行](#第零章-结论先行)
- [第一章 分层与目录](#第一章-分层与目录)
- [第二章 站点注册与分派](#第二章-站点注册与分派)
- [第三章 三个出口](#第三章-三个出口)
- [第四章 运行时与解析](#第四章-运行时与解析)
- [第五章 桌面装配](#第五章-桌面装配)
- [第六章 安全与运维](#第六章-安全与运维)
- [第七章 已知坑与约束](#第七章-已知坑与约束)
- [第八章 决策记录](#第八章-决策记录)
- [第九章 分层与依赖规则](#第九章-分层与依赖规则)
- [附录 A 关键数据结构](#附录-a-关键数据结构)
- [附录 B 术语表](#附录-b-术语表)

---

## 第零章 结论先行

### 0.1 一句话架构

> **一个内核（JVM 宿主）+ 一份配置（CatVod 语义）+ 一套本地状态 + 一个桌面壳（Tauri 2，内置同一份 Vue 前端）。**

产品只有 **Linux x86_64 桌面版**一种交付：`deb` 安装后是一个 Tauri 2 应用，
窗口里加载内置的 Vue 前端；后端、脚本运行时、弹幕组件都是**本地 sidecar 插件**，
由壳的插件管理器按 manifest 拉起。

内核只有一份实现：`shared/ApiServer.java`（**11,894 行**，2026-12-19 实测）+
`routes/` 16 个模块、`core/` 30 个模块、`sources/` 4 个模块。

### 0.2 四条判断

**判断一：只做一端，架构不再为「多端编译」让路。**

历史的多端目录与发版链已删除。`shared/`
仍然保留 `platform/` 抽象与 `android.*` stub，但它们服务的是**加载外部 jar 的
编译期依赖**，不是第二端（见 §1.4）。

**判断二：宿主是产品，客户端只是壳。**

源站数据 → CatVod JSON 的转换全在 JVM 宿主里完成（`/api/{site}/{action}`）；
前端只消费 REST，不加载 jar、不碰 dex、不做站点适配。壳负责窗口、托盘、插件
进程与 MCP，不实现业务逻辑。

**判断三：源是单位，运行时是插件，配置是唯一接口。**

站点以 `key` 寻址、`ext` 是每站参数，实现可以是 jar 类、drpy/pyrt 脚本、
苹果 CMS 直连、宿主原生源或 Guard 加密源——调用方只看 `/api/{site}/{action}`，
不关心背后是谁。

**判断四：配置驱动而非硬编码。**

新增源、换域名、调 ext 都不发版；`SITES` 静态表只是基线，真源是数据目录的
`config.sites.json`。

### 0.3 四层骨架

```
┌─────────────────────────────────────────────────────────────────────┐
│  L4 渲染层（一套）                                                    │
│  Vue 3 + Vite（hash 路由）跑在 Tauri 的 WebKitGTK WebView 里           │
│  播放器 hls.js / mpegts.js / <video>；桌面 MCP 注入 pc_* 工具          │
└───────────────────────────────┬─────────────────────────────────────┘
                                │ REST（地址由插件协商）
┌───────────────────────────────┴─────────────────────────────────────┐
│  L3 出口层（三种形状，一个来源）                                      │
│  /config.json + /spider-latest.jar │ /api/* │ /api/state/*            │
└───────────────────────────────┬─────────────────────────────────────┘
┌───────────────────────────────┴─────────────────────────────────────┐
│  L2 内核层（唯一真相来源）                                            │
│  ApiServer：站点表 + 分派 + 归一化 + 代理/弹幕/片库/转码/诊断          │
│  routes/ 14 · core/ 30 · sources/ 4                                   │
└───────────────────────────────┬─────────────────────────────────────┘
┌───────────────────────────────┴─────────────────────────────────────┐
│  L1 执行层（按 api 形态分派，顺序敏感，见 §2.2）                       │
│  jar(csp_*) │ drpy(.js) │ pyrt(.py) │ 苹果CMS 直连 │ 原生源 │ Guard    │
└─────────────────────────────────────────────────────────────────────┘
```

**⚠️ L2 里没有 `SiteRegistry` / `ParseEngine` / `ConfigTables` / `ProxyRouter`
这四个类。** 实际落地的是「一个 `ApiServer` + 路由/核心/源三个包」，
对应能力见 §2.1（站点表）、§2.3（配置表）、§3.2（代理）、§4.4（解析）。

### 0.4 一句话边界

仓库只保留 Linux 桌面一条交付线；历史端目录与旧发版链已删除。
文档与代码都以当前 `compat/` 与 `deploy/units.json` 为准。

---

## 第一章 分层与目录

### 1.1 分层职责（严格边界）

| 层 | 职责 | 实际实现 | 禁止 |
|---|---|---|---|
| **L1 执行层** | 把源站数据转成 CatVod JSON | jar 类（`csp_*`）、drpy（Node 插件）、pyrt（Python 插件）、`sources/CmsSource`、`sources/NativeSource`、Guard companion | 不碰 UI、不碰配置解析 |
| **L2 内核层** | 注册、分派、归一化、代理路由 | `ApiServer` + `routes/` + `core/` + `sources/` | 不直接拼 UI 形状 |
| **L3 出口层** | 按消费者习惯转换形状 | `/config.json`、`/api/*`、`/api/state/*` | 不含业务逻辑 |
| **L4 渲染层** | UI、播放器、交互 | Vue Web（Tauri WebView） | 不直连源站、不加载 jar |

**硬规则：L2 只依赖接口，不依赖具体运行时。** `call()` 按 `api` 形态决定交给
原生源、Guard、CMS、脚本运行时还是 jar；具体类加载走 `platform.Bridge.loadClass`，
内核里不出现 `DexClassLoader`。

### 1.2 目录实况

```
server/host/src/
├── shared/
│   ├── ApiServer.java           入口 + 路由表 + 分派 + 归一化（11,894 行）
│   ├── platform/                5 个类：HttpServer / HttpExchange / Headers /
│   │                            ServerProvider / Bridge
│   ├── core/                    30 个：DataPaths / ConfigText / ConfigFetch / Doh /
│   │                            UrlSafety / Privacy / Jars / Dex2Jvm / DexJvmFix / Library /
│   │                            LibraryRoots / PosterStore / Scrape / Transcode /
│   │                            VideoCache / SearchCache / Cast / CastLan /
│   │                            CastReceiver / LogBuffer / SiteCtx / EgressObserver /
│   │                            EgressStats / Trace / TraceStore / MetricStore /
│   │                            MemoryExchange / Outbound / SourceDiag / HeaderPass
│   ├── routes/                  16 个：Api / CacheRoutes / ConfigRoutes /
│   │                            DanmakuRoutes / HealthRoutes / ImageRoutes /
│   │                            JarProxyRoutes / LibraryRoutes / LlmRelay / LogRoutes /
│   │                            PodcastRoutes / RemuxRoutes / SearchRoutes /
│   │                            SourceProbeRoutes / StateRoutes / TraceRoutes
│   └── sources/                 4 个：CmsSource / DoubanSource / NativeSource /
│                                NativeSources
├── jvm/                         JvmHttpServer / GuardShell / SmbShareLister
├── android/                     118 个 android.* stub（给外部 jar 编译用）
├── com/github/catvod/           bean / crawler / net 等编译桩（Spider 基类 ABI）
├── Main.java / SpiderHost.java / Test.java
```

| 组件 | 位置 | 规模（实测） |
|---|---|---|
| **Web 前端** | `client/apps/web/` | 209 个 `.vue`/`.ts`（72 vue + 137 ts，不含 `.d.ts`；2026-12-19 复核，复核用 `find` 按扩展名统计），17 条页面路由（含 `/ext-play` 投屏接收、`/podcast` 播客、`/diagnostics` 诊断中心）。拆分子目录：`views/` 17 个页面、`components/settings/` 15 个分区组件 + 8 个共享状态模块、`components/play/` 8 个播放页界面块、`composables/play/` 14 个播放域策略/副作用模块 |
| **桌面壳** | `client/apps/desktop/` | Tauri 2，`identifier` `com.tv.player`，`src-tauri/src/` 13 个 Rust 模块；出 `deb` + Arch pacman 包（`makepkg` 预构建二进制打包） |
| **本地插件** | `server/plugin-manifests/` | 4 份 manifest：apiserver / drpy / pyrt / danmu-api（node / ffmpeg 由构建脚本生成） |

### 1.3 启动序列

```
1. main()：解析 --port / --bind / --data-dir，TV_PORT / TV_BIND 覆盖
2. DataPaths：-Dtv.data > TV_DATA > --data-dir=... > ./data
3. boot()
   sun.net.http.allowRestrictedHeaders=true   ← 必须早于任何 HttpURLConnection
   initAfterArgs()
     snapshotBaseline()        ← 必须在 loadMultiInstances 之前拍
     loadMultiInstances()      ← 读 data/config.sites.json，叠加多实例
     seedNetdiskCookiesToContext()
     Jars.reload()             ← 外部 spider jar（多包分组挂载）
     Jars.pinProxyPort(port)   ← jar 内 Proxy 的端口握手
     computeUnsupportedReasons()
     HealthRoutes.bind(...)    ← 先注入站点源，再读回落盘健康表
4. listen(bind, port, 48)
   platform.ServerProvider.autoDetect() → jvm.JvmHttpServer
   默认 9979、48 个连接线程；桌面插件额外注入 TV_BIND=127.0.0.1
   startHostKeeper()（守夜 + 自探活）/ resumePendingJarConversion()
```

**五条约束：**

1. **基线必须在 `loadMultiInstances()` 之前拍。** 它会把多实例塞进 `SITES`，晚拍就会把
   「配置导入的站」当内置基线，替换式导入后永远删不掉。
2. **静态块早于 `main()`。** 任何依赖 `--data-dir` 的初始化都必须放在
   `initAfterArgs()` 里，否则参数被静默忽略、落到 cwd。
3. **站点懒加载。** 首次访问才建实例（按站点加锁）；预热是可选路径，且有超时，
   不能把启动拖成同步全量初始化。
4. **jar 缺失不是「服务没起来」。** `health.ok` 的判据是
   `(spiderJarPresent() || nativeSources > 0) && configLoaded`；只有原生源时也能出榜单/详情，
   `ok` 必须为真，否则前端会把整个后端判成离线。
5. **写配置一律走 `DataPaths`**，不要写相对路径。

**数据目录**：`{appData}/data`（Linux 上是 `~/.local/share/com.tv.player/data`）。
关键内容：`config.sites.json`（站点真源）、`policy.json`（策略与插件接线）、
`state-*.json`（进度/收藏/设置）、`site-health.json`、`jars/`（jar 与转换产物）、
`cache/`（离线缓存与转码）、`logs/`。插件的 `--data-dir` 由 manifest 传入；
完整清单见 [配置系统](./config-system.md) §三。

### 1.4 JVM 侧的三个历史包袱（改之前必须知道）

产品只剩 JVM，但下面三样仍在，且**删了会挂**：

| 项 | 为什么还在 | 现状 |
|---|---|---|
| `platform.HttpServer` / `HttpExchange` 抽象 | `com.sun.net.httpserver` 不能自带同名包（javac 报「程序包已存在于另一个模块中: jdk.httpserver」） | JVM 用 `jvm.JvmHttpServer` 包一层；抽象保留，内核不直接 import |
| `android.*` 118 个 stub | 外部 spider jar 里到处是 `android.content.Context` / `SharedPreferences` / `android.util.Base64`，没有 stub 就编译不过 | 只做「能编译 + 最小行为」，不是 Android 运行时 |
| `com.github.catvod.*` 编译桩 | `crawler.Spider` 的 ABI 是 jar 加载的前提：`static Dns safeDns()`、`getActivity()`、`getProxyUrl()`、`proxy(Map)`、`siteKey`、`Init.context()` seed | 改 stub 签名等于改 ABI，会 `IncompatibleClassChangeError` / `NoSuchMethodError` |

> `android.*` stub 只是外部 jar 的编译依赖，不是 Android 运行时；桌面路径不会实例化
> Android 组件。

---

## 第二章 站点注册与分派

### 2.1 三张表与真源

```
SITES : key → 展示名     API : key → api（csp_Xxx / xxx.js / http 地址）     EXT : key → 每站参数
```

**真源是数据目录的 `config.sites.json`，不是源码静态表。** 静态表只提供基线
（`grep -o 'SITES.put("' server/host/src/shared/ApiServer.java | wc -l` = 44 处、
`grep -o 'EXT.put("' … | wc -l` = 8 处，不含注释与运行时 `put` / `putAll`），
启动时先 `snapshotBaseline()` 再 `loadMultiInstances()` 叠加配置。

**站点身份 = `key + api`：**

- 同 key 同 api = 重复条目，跳过；同 key 不同 api = 并列，后者变成 `key#2`、`key#3`……；
- `csp_` 站点的实例类名 = key 去掉 `#N`：`AppDrama2#2` → `com.github.catvod.spider.AppDrama2`，
  ext 用 `EXT.get("AppDrama2#2")`。这就是「一个类服务多站点」的落地方式。

**可见性有两道闸**（`siteImplemented` / `siteVisible`）：

1. 有实现：原生源、`spiderClassPresent(key)`、或 api 不是 `csp_`；
2. 被配置承认：配置里已有站点时，基线里没进配置的条目不再下发。

第 2 条必需：`rebuildSites()` 每次都把基线灌回 `SITES`，否则替换式导入重启后又会冒出
跑不起来的基线站，用户删不掉、列表里永远有 500。

**约束：改站点不要加硬编码。** 新增内置站走原生源或配置基线；能用 `ext` 解决的不要改代码。

### 2.2 分派顺序（顺序即正确性）

`call()` → `callInner()` 按以下顺序判定，**先后不能换**：

| 序 | 判据 | 交给谁 | 为什么必须在这个位置 |
|---|---|---|---|
| 1 | 站点名在 `NativeSources` | `NativeSources.invoke` | 同名站只能有一个实现者。放后面会被 `csp_Douban` 抢走（它没有 `detailContent`），详情页永远空 |
| 2 | Guard 加密源 | `Jars.forwardGuard` → companion 进程 | 必须在原生源之后；companion 返回空串也要兜底成空结构，不能透传 200/0 字节 |
| 3 | `API.get(site)` 以 `http` 开头且 `!isScriptApi` | `sources.CmsSource` | 苹果 CMS 直连；`drpy2.min.js` 也是 http 开头，不先排除会被当采集接口 GET |
| 4 | `isScriptApi`：`.js/.mjs` / `js:` / `node:` / `.py` / `py:` / `park:` / `hgx:` | 外部插件（drpy / pyrt） | 放 `instance()` 前，否则先撞类找不到 |
| 5 | 其余 | jar 实例（`Bridge.loadClass`） | 默认路径 |

原生源返回 `null` 表示「本源不实现这个 action」（目前只有 search）：有 jar 就继续往下，
没有就给空结构，**不能变成 500**——否则搜索结果里这个站显示「出错」而不是「没结果」。

**action 映射：**

| action | jar 方法 | 备注 |
|---|---|---|
| `home` | `homeContent(true)` | |
| `category` | `categoryContent(tid, pg, true, filters)` | filters 来自 body |
| `detail` | `detailContent(List ids)` | id 像 JSON（`{`/`[` 开头）就整串传，不按逗号拆——SP360 的 id 本身含逗号 |
| `search` | `searchContent` 系 | 见 `invokeSearch` |
| `play` | `playerContent(flag, id, [])` | 抛异常时降级成 `{parse:1,url:"",msg:"该线路暂不可用：…"}`，不让整个请求 500 |
| `live` | `liveContent(url)` | 结果经 `normalizeLive` 归一；实际直播几乎都靠 config 的 `lives` 表 |
| `action` | `action(String)` | |

### 2.3 配置表（8 张数组 + 3 个字符串）

CatVod 语义：`parses / lives / rules / ads / proxy / hosts / doh / headers`，
另有 `wallpaper / logo / danmaku` 三个字符串字段。

**关键事实：`/config.json` 只下发 8 张数组表，不下发三个字符串字段。**
表由 `loadConfigSites()` 每次读文件，带 5 秒快照（`CFG_SNAPSHOT`），
导入/写入时 `invalidateConfigTables()` 失效。

| 表 | 宿主消费点 | 实际行为 |
|---|---|---|
| `parses` | `handleParse` | 解析器候选集；type 0–3 都能在服务端跑（§4.4） |
| `lives` | `/api/live`、`/api/lives` | 内置源 + 用户 IPTV 列表，聚合成频道 |
| `rules` | 页面嗅探 + 播放清单改写 | 嗅探用 `hosts/regex/exclude/click`；删分片**只在 `policy.filterAds=true` 时生效** |
| `ads` | `buildProxiedPlaylist` / `isAdHost` | **默认关闭**。开启后按 host 子串或 `/正则/` 丢弃分片 |
| `proxy` | **仅透传** `/config.json` | 宿主代理决策不看这张表；白/黑名单靠 `UrlSafety` + CORS |
| `hosts` | `mapHost` | `a.com=b.com`，**只对 http 生效**；https 换 IP 会破坏 SNI |
| `doh` | `dohProviderFromTable` | 取第一个 http(s) 的 DoH 地址，优先于硬编码公共 DoH |
| `headers` | `defaultHeader` | 全局兜底请求头；spider 自带的 Referer/UA 优先 |

**`ads` / `rules` 的两条护栏**：一个分片都不剩、或删掉超过一半时长 → 回退原清单。
没有护栏时用户看到的是 hls.js「没有可播档位」，根本不会想到是去广告规则干的。

### 2.4 导入与备份

导入是**整表替换或合并**，不是追加。`planSites` 的冲突键是 `key + api`，
`onConflict` 三选一：`keep` / `replace` / `both`（`both` 另起 `key#N`）。

- 预览结果只留最近一次、60 秒过期；导入前把旧配置写到 `config.sites.json.bak`，
  `/api/config/backup` 支持查、恢复（POST）、丢弃（DELETE），恢复失败不覆盖现有配置。
- 多仓索引只取第一个子仓导入，其余作为 `depot` 回给前端挑；探测与缓存见 §3.2。
- 导入后必须重建站点表（`loadMultiInstances()`），否则新站不生效。

---

## 第三章 三个出口

### 3.1 出口 A：`/config.json`（CatVod 形状）

```json
{ "spider": "http://127.0.0.1:9979/spider-latest.jar;md5;<实际下发文件的 md5>",
  "sites": [{ "key": "...", "name": "...", "type": 3, "api": "csp_Xxx",
              "ext": "...", "jar": "./spider-latest.jar" }],
  "parses": [], "lives": [], "rules": [], "ads": [],
  "proxy": [], "hosts": [], "doh": [], "headers": [] }
```

**实现要点（`catVodConfigJson()`）：**

- `sites` 来自 `config.sites.json`，**不是** `SITES` 静态表；没有配置文件时是空数组。
- `type` 用配置原值。`type=1` 的 api 是 http 地址，写成 3 会让客户端按 `csp_` 找类，整站消失。
- `ext` 原样透传（可能是字符串也可能是对象），转 String 会破坏 `{"json":...}` 结构。
- `csp_` 站点没写 `jar` 时补 `"./spider-latest.jar"`（相对路径，客户端按配置地址补全）。
- 8 张表整表透传，空表也发 `[]`。

**`spider` 的 MD5 语义**是 `"<url>;md5;<md5-of-that-exact-file>"`：

- md5 是**我们实际下发的那份 jar** 的 md5（`spiderJarMd5()` 按文件路径 + mtime 缓存）；
- 取不到 jar 时不写 md5 段——客户端对空 md5 会「总是下载」，比写错稳；
- `ETag` 用同一 md5 并加引号（RFC 7232），配合 `If-None-Match` 回 304；
- 优先发 **dex 形态**（判据：jar 里有 `classes.dex`），没有才回落 class 版；
  启动日志会打印是哪种形态。

**`/api/config` 不是 CatVod 出口。** 它给自家前端做旧兼容，只输出 `{sites, lives?}`，
api 一律拼成 `csp_<key>`、type 固定 3。CatVod 形状只走 `/config.json`。

### 3.2 出口 B：`/api/*`（给内置前端）

路由是**逐条 `equals` + 少量前缀兜底**。显式路由表在 `ApiServer.java` 的
`handleInner()`（`call()` / `callInner()` 是 `/api/{site}/{action}` 站点分派，不是路由表）。
判据可复跑（2026-12-17 实测 **92 个**去重 `equals(path)` 字面量）：

```bash
grep -o '"/[^"]*"\.equals(path)' server/host/src/shared/ApiServer.java | sort -u | wc -l   # 92
```

另有 `/api/proxy/*`、`/api/library/*` 这类按后缀二次分派的端点族，完整清单以路由表为准。
顺序是正确性的一部分：所有 `/api/xxx/yyy` 形式的专用端点必须排在
`/api/{site}/{action}` 兜底之前，否则会被当成 `site=xxx, action=yyy` 去加载不存在的类。

| 类别 | 路径 |
|---|---|
| 系统 | `GET /api/health`、`GET /api/sites`、`GET /api/config`、`GET /config.json`、`GET /spider-latest.jar` |
| 站点 | `POST /api/{site}/{home\|category\|detail\|search\|play\|live\|action}` |
| 搜索 | `POST /api/search`（`async:true` 建任务）、`GET /api/search/task/{id}`、`GET/DELETE /api/search/cache` |
| 解析 | `POST /api/parse` |
| 直播 | `POST /api/live`、`GET/POST/DELETE /api/lives`、`POST /api/live/playlist` |
| 代理 | `GET /api/proxy/stream`、`/api/proxy/image`、`/proxy`（jar 端口握手，不是 `/api/proxy`） |
| 弹幕 | `GET /api/proxy/danmaku`、`/search`、`/list`、`/xml`、`POST /prefetch` |
| 数据 | `POST /api/webdav`、`GET/POST /api/policy`、`GET /api/dns/resolve`、`/api/library/*`、`/api/cache/*`、`/api/state/*`、`GET/DELETE /api/posters` |
| 配置 | `POST /api/config/{import,depot}`、`GET/POST/DELETE /api/config/backup`、`/api/config/{history,export,site/remove,packs/remove,netdisk-cookie}` |
| 运维 | `GET /api/logs`、`/api/health/{probe,degrade,state,reset}`、`/api/scrape`、`/api/cast`、`/api/transcode`、`/api/egress/{scan,audit}`、`/api/source/*`、`/api/diagnostics/{bundle,client}`、`/api/trace*`、`/api/metrics` |
| AI | `POST /api/llm/relay`（`policy.llmRelay.enabled` 显式打开才生效） |

**`/proxy` 是 jar 的端口握手，不是普通代理**：`Proxy` 的端口初值是 `-1`，首次 `getPort()`
从 9978 扫到 9999 请求 `/proxy?do=ck`，正文为 `ok` 才记住。所以 `do=ck` 必须回 `ok`，
其余原样反射给 `Proxy.proxy(Map)`；否则 Hxq/Bili 会产出 `http://127.0.0.1:-1/proxy?...`。
桌面宿主的端口是插件协商出来的（9979 起），`Jars.pinProxyPort(port)` 会把它钉进去。

**所有 API JSON 响应一律 `Cache-Control: no-store`**（`sendText` 统一加）。
踩过：WebView 把 `/api/...` 的 JSON 也缓存住，弹幕搜索永远返回第一次那一条。
中间层缓存防不住，只能从源头声明（图片代理与分片流不走这个函数）。

### 3.3 `capabilities` 协商

`/api/health` 当前返回（`healthJson()`）：

`ok, version, capabilities, sites, configuredSites, implementedSites, ext, spiderJar,
spiderError, nativeSources, configLoaded, danmakuApi, authRequired, authSource, disabled,
disabledCount, degraded, unsupported, jars, jarFailedCount, jarEncrypted, dataDir, now,
uptime, heapMaxMB, heapUsedMB, heapCommittedMB, heapPeakMB, dalvikHeapLimitMB,
searchConcurrency, searchConcurrencyCapped, threads, poolActive, poolQueue, searchActive,
searchQueue, lastSearchMs, jsRuntimeBreaker, jsRuntimeFails, pyRuntimeAddr`。

`capabilities` 取值：`danmaku`、`search`、`proxy`、`webdav`、`dns`、`state`、`parse`，
配置了外部弹幕 API 时多一个 `danmakuExternal`。**刻意不含 `live` / `multiDepot`**
（代码注释写明「尚未实现 / 别虚报」），设计意图是让前端据此隐藏 UI。

`now` 不是装饰字段：一批源（Jpys / Gulu / AppRJ / Gz360 / AppDrama2 / MiSou）用
`System.currentTimeMillis()` 生成签名，服务端会拒掉偏差过大的请求，表现是
「搜索静默返回空、不报错」。设备时间不准时，`/api/health.now` 与前端时钟相减即可定位。

**前端消费现状**：Web 只用它判断 `/api/state/*` 是否可用（`hasStateCapability()`），
另在 AI 工具里透传能力列表；其余能力位没有驱动 UI——后端发、前端不全用，
不要按「已协商」写文档。

### 3.4 出口 C：`/api/state/*`（本机状态）

| 端点 | 存储文件 | 语义 |
|---|---|---|
| `GET/POST /api/state/progress` | `state-progress.json` | 每剧每集播放位置；上限 2000，pull 上限 500 |
| `GET/POST/PUT/DELETE /api/state/favorites` | `state-favorites.json` | 收藏；上限 5000 |
| `GET/POST/PUT /api/state/prefs` | `state-prefs.json` | account 级设置（白名单键） |

**没有 `/api/state/history`。** 观看历史由 `progress` 派生。

**两条容易改错的语义**（`StateRoutes`）：裁剪 progress 用 `ep_at`（最近观看），
不是 `at`（创建时间），用错会删掉「早收藏、最近在看」的进度；同步 prefs 时只写
`STATE_PREFS_SYNC` 白名单（19 个键），音量/倍速/画面比例、壁纸、WebDAV 凭据等
本机专属值不在内，`STATE_PREFS_SKIP` 目前只有声明、没有读取点。

**凭据是硬约束：WebDAV 地址/密码只存本机，绝不上传、不进备份。**
并发写用 `STATE_LOCK` 串行化；读文件失败/损坏一律当空列表——首次启动本来就没有文件，
断电写坏也不该让前端整片 500。

---

## 第四章 运行时与解析

### 4.1 Java jar（默认路径）

`core/Jars` 负责外部 jar：配置里的 `spider` / `spiderJvm` / 站点级 `jar` 会被下载、
校验、缓存（`data/jars/`），再由 `platform.Bridge.loadClass` 加载。

两种形态：**dex**（jar 内有 `classes.dex`，源包的标准形态）与
**class**（只有 `.class`）。JVM 端不需要两套 jar：

- **导入期** `Dex2Jvm` 把只有 `classes.dex` 的 jar 转成 class jar，写回
  `spiderJvm` / 站点 `jar`；**挂载前** `Dex2Jvm.convertLocal` 还会再转站点级 dex——
  直接改 `config.sites.json` 或用源服务下发的 dex 同样会转。
- 转换缓存键带 `-fix1`，因为转完会跑 `core.DexJvmFix`（见 §4.1.1）。
- 多包：`Jars.mountAllPacks()` 按 `_packs` / `_pack` 建 loader 组（包主 jar 为父、
  站点 ext jar 为子，`com.github.catvod.spider.*` child-first），站点按自己的包取类。

**★ JVM 端必须关 jar 内的字节码校验**：`-XX:+UnlockDiagnosticVMOptions
-XX:-BytecodeVerificationRemote`（桌面插件在 `server/plugin-manifests/apiserver.manifest.json`
的 `args` 里，加密壳 companion 在 `jvm.GuardShell` 的 `Companion.start` 里）。
外部源包的类多是 dex2jar 转出来的，stackmap 不完整，默认校验直接
`VerifyError: Expecting a stackmap frame at branch target`。只关「远程类」校验，
JDK 自带类仍校验。

**`installClassLoaderIfAbsent()` 名字里的 `IfAbsent` 是关键**：已经装过就不再覆盖，
换 jar 走 `Jars.reload()` 的代次机制，不要改成无条件重装。

### 4.1.1 `DexJvmFix`：dex2jar 的 `new-instance` 缺陷

`d2j-dex2jar 2.4` 的一个翻译缺陷：dex 里合法的 `new-instance C` +
`invoke-direct {v}, Object.<init>()V` 会被翻成 `new java/lang/Object`，
实例运行时类型错成 `Object`，之后调用 `C.f()` 或塞进 `C[]` 就抛
`ArrayStoreException: java.lang.Object`。

症状是**搜索、首页都正常，只有详情/播放报错**。修补用 ASM 做数据流：给每个
`new Object` 打标记，顺着栈/局部变量追到第一次把它当接收者的 `invokevirtual`，
owner 就是真实类；只改 `NEW` 的类型，保留原 `Object.<init>` super 调用。
**尽力而为**——任何异常都保留原产物，不让补丁把本来能用的 dex 源弄挂。
**改转换链时别把这步删掉。**

### 4.2 脚本运行时（drpy / pyrt 两个插件）

`api` 命中 `isScriptApi()` 时转发到本地脚本插件。桌面形态只有两个地址键：

| 源类型 | 目标 | 缺省行为 |
|---|---|---|
| `.js` / `.mjs` / `js:` / `node:` | `policy.jsRuntime`（或 `TV_JS_RUNTIME`）→ drpy 插件 | 无回落；没配就是这类源不参与 |
| `park:<key>` / `hgx:<id>` | 默认同 `jsRuntime`（drpy 进程内引擎）；可选 `policy.parkRuntimeAddr` / `hgxRuntimeAddr` | 未配回落 `jsRuntime` |
| `.py` / `py:` | `policy.pyRuntimeAddr`（或 `TV_PY_RUNTIME`）→ pyrt 插件 | 未配回落到 `jsRuntime` |

**键名是 `pyRuntimeAddr` 不是 `pyRuntime`**：地址与状态分键，不要合并。

请求协议（两个插件相同）：

```
POST {base}/{urlencode(site)}/{urlencode(action)}
X-DRPY-Api: urlencode(api)     X-DRPY-Ext: urlencode(ext)（有才带）     body: 原样的 action body
```

**drpy2 规则先走 drpy3（2026-12-18）**：`api` 命中 `/drpy2(\.min)?\.js/i` 时，
drpy 进程先用 `drpy3-engine.js` 的 `rt.load2x()` 直接求值 `ext` 里的 `var rule`，
不再加载 `drpy2.min.js`。旧引擎把 `drpy2.min.js` 当 ESM 执行，会因相对模块
（`./cheerio.min.js` 等）被宿主拒绝而整站起不来；drpy3 绕开这一层。
加载/调用抛错才回落 `host.loadSpider`，已用 3.5s 或超时错误不再回落（旧引擎必超 6s）。
普通 `var spider` / ESM 蜘蛛不走这条分流。细节见
[源运行时矩阵](./source-runtimes.md) §3.1。

**读超时按运行时健康度动态给（不写死）：**

| 状态 | 读超时 | 理由 |
|---|---|---|
| 正常 | 8s（`SCRIPT_RUNTIME_TIMEOUT_MS`） | 多数源 1–2s 返回，8s 不误杀 |
| 熔断期 / 该站慢 | 5s（`SCRIPT_RUNTIME_FAST_TIMEOUT_MS`） | 插件挂了时快速失败，让并发槽能扫完 200+ 源 |

连续失败打开熔断（`jsRuntimeBreaker`），`/api/health` 直接暴露开合状态；
单站慢进 `SCRIPT_SLOW_TTL_MS`（10 分钟）。探活 `/health` 结果缓存 15 秒；
探活通过会把熔断计数清零（否则熔断期 5 秒内几乎不可能成功，计数永远回不去）。

**为什么 drpy 必须开 worker**：drpy 的 `req()` 走同步 HTTP，会阻塞线程。
在主线程跑会把整个事件循环钉死，连 `/health` 都超时。每个源请求在
`worker_threads` 里跑，阻塞只影响那个 worker。

**当前吞吐瓶颈（`server/drpy/host.js`，未修）：** `fetchScript(api)` 与
`fetchText(ext)` 都没有磁盘缓存，每次重新拉引擎和规则文件（`fetchText` 另有
3 次重试 + 15s 超时）。国内直连 GitHub 单站冷启动可达 80 秒，远超 8s 读超时
→ 后端必然掐断。要真用 200+ 个 drpy 站，必须加带 TTL 的磁盘缓存并自托管常用引擎。

**两个中性现象：** drpy 的 `/health` 只报进程自身（`workers/queued/served/failed`），
**不代表任何源的健康**；站点按 `X-DRPY-Api` 惰性加载。改过 `server/drpy/` 后
不重新构建插件等于没改。

### 4.3 苹果CMS 直连

`api` 是 http 地址且不是脚本时走 `sources/CmsSource`，纯 HTTP + JSON，不需要任何插件。
**实际请求全部用 `ac=detail`，不是文档常写的 `ac=videolist`**：

```
列表：GET {api}?ac=detail&pg={pg}（带探测出的分类参数）
详情：GET {api}?ac=detail&ids={id}
搜索：GET {api}?ac=detail&wd={keyword}&pg={pg}
分类：GET {api}?ac=list&pg=1   ← 取 class；探测分类参数也用它
```

两个实测坑决定了这个形状：`ac=list` 的条目**没有 `vod_pic`**，卡片是空色块，
列表只能用 `ac=detail`；分类过滤参数**各站不统一**（`type_id`/`t` 认不认因站而异），
所以启动时先探一次「这个站认哪个参数」，结果缓存 10 分钟（失败只缓存 1 分钟），
认不了分类的站只给「最新更新」一个 tab。

探测（`CmsSource` 的 `probe()` / `scanParam()`）有三条非显然约束，改的时候别退回旧写法：

1. **候选不能只试第一个分类**。扁平站（`ac=list` 不返回 `type_pid`）头几个分类常是伞形父分类：
   实测牛牛点播 `t=1/2/3/4`（电影/电视剧/综艺/动漫）**全部回空**，真能出片的是 `t=30`。
   只试第一个就判定「不认分类」，首页只剩「最新更新」一个 tab（用户看到的就是源坏了）。
   顺序：有 `type_pid` 的站一级在前、叶子在后；扁平站先试**最新列表里出现过的 `type_id`**，
   候选总数 ≤ 6。
2. **探测用 `ac=list` 而不是 `ac=detail`**：同样带 `type_id`，响应 2~6KB；`ac=detail` 一次 50~300KB。
3. **回空 ≠ 参数不生效**：回空只说明这个分类没片（换下一个候选）；有片但 `type_id` 全是别的
   才说明这个参数被站方忽略（结束这一轮）。实测过的空分类会从首页 tab 里剔掉；
   扁平站额外并发探一次头 4 个分类（0.8s）来剔伞形父分类。

并发只用在「剔空 tab」那一步（4 个小请求）；分类参数探测一律串行，且源站对突发并发敏感。

`vod_play_url`（`线路$$$线路`、`集名$地址#集名$地址`）与 CatVod 天然同构，
不发协议转换，原样透传。这是覆盖率/成本比最高的一条路径。

### 4.4 解析器（type 0–4）

`/api/parse` 请求 `{url, flag?, name?}`，响应 `{ok, url, header, from, msg?, tried?}`。
`url` 先过严格档 SSRF 校验，不允许指向内网。

| type | 语义 | 服务端实现 |
|---|---|---|
| 0 | WebView 嗅探 | 服务端**近似**（`tryPageSniff`）：抓 HTML 按特征找地址；桌面端另有真浏览器路径（见下），纯 JS 计算的地址由它兜底 |
| 1 | JSON 直连 | `GET {entry.url}{webUrl}`，读顶层 `url` 或 `data.url`，带回 ua/referer/cookie |
| 2 | JSON 聚合 | 反射 jar 里的 `parser.JsonXxx` |
| 3 | JSON 混合 | 反射 jar 里的 `parser.MixXxx` |

**type 4（超级解析）不是服务端条目**：`serverSideParse()` 只收 0–3，配置里
type 4 的解析器不进候选池。服务端把 type 4 的「并行跑、先成功者胜」语义吃进了
候选池本身——所有候选一视同仁并发（独立小池，最多 4 线程，不占 `POOL` 的 12 线程，
否则一次解析就能把浏览请求挤住），总 deadline `PARSE_TIMEOUT_MS = 15s`。

**flag 过滤是「优先适配」不是白名单**：按 `ext.flag` 过滤后为空时退回全部可用解析器。
不加过滤会把腾讯的源送给爱奇艺解析器；过滤成硬白名单会让一条没配 flag 的线路全废。

**type 0 的边界**：拿到的可能只是播放器初始化参数（下一层播放页或 base64）。不校验就
`ok:true`，播放器会看到「manifest 解析失败」且**永远等不到换线**。所以只多跟一层
`resolveSniffedMedia`，再深就是拿别人的站当爬虫代理。

**type 0 的桌面端真浏览器路径（2026-12-18）**：服务端 `tryPageSniff` 只能抓 HTML 做正则，
纯 JS 拼出来的播放地址必然失败。桌面端本来就跑在 GTK 主循环里，前端在 `/api/parse` 失败后
用**原始播放页**再调一次 Tauri command `sniff_media(url, timeout_ms)`：

- 实现：`client/apps/desktop/src-tauri/src/browser_sniff.rs`。用 `run_on_main_thread` 把创建动作
  派回 GTK 主线程，在 `GtkOffscreenWindow` 里挂 `WebKitWebView`（离屏、不显示、不抢焦点）。
  命令线程只阻塞等回包，绝不在主线程等 future（与 `webkit_bridge.rs` 同一套线程模型）。
- 隔离：每次嗅探新建 `WebContext::new_ephemeral()`（独立 WebsiteDataManager / 网络进程），
  不读写主 WebView 的 cookie 与缓存，销毁 WebView 后释放、不落盘。
- 采集：`resource-load-started` 取请求 URI，`decide-policy` 的 Response 分支按响应 MIME 补
  无扩展名的地址（`application/vnd.apple.mpegurl` 等）；只收 http(s) 的
  m3u8/mpd/mp4/m4v/webm/flv/mkv/ts，候选去重后按 m3u8 > mpd > mp4 > … > ts 取最优。
- 收工：8–10 秒总超时（默认 10s，`2s–20s` 夹取）；成功、没有媒体、加载失败、超时四条路径
  都会 `stop_loading` + 销毁 WebView，不会留下窗口或页面进程。返回值
  `{ok,url,candidates,from:"webkit",ms,header}`，header 是 `{Referer: 播放页, User-Agent}`
  的 JSON 串，直接替换给播放器。
- 降级顺序（前端 `PlayView` + `composables/play/browserParse.ts`）：
  1. `POST /api/parse`（type 1–3 服务端解析；type 0 走页面正则近似）；
  2. 失败且响应带 `browser: true`（后端判定本轮有 type 0 候选或没有 parses 表）、
     `isDesktopShell()` 为真、播放页是 http(s)、`browser_sniff_available` 为真 →
     `sniff_media`，本轮 `load()` **只试一次**；type 1–3 的失败不置位，避免每条死线路多等 8s；
  3. 仍失败 → 原有的线路级失败 / 自动换线，错误文案不丢。
  非桌面端、旧桌面端（命令不存在）、非 http 加密串、可用性探测失败都**跳过第 2 步**，
  行为与接入前一致。页面地址先过 Rust 侧的**字面 IP / localhost** 内网、回环、link-local 拒绝
  （与后端 UrlSafety 同一底线）；域名仍交给 WebKit 自己的 DNS，避免把 DoH/代理域误杀。
- 不引入 Chromium/Playwright：WebKitGTK 是 Tauri 的既有依赖，零额外下载。引擎级实测
  （Python GI POC）423ms 抓到 JS `fetch` 的 m3u8，峰值约 306MB（UI 157 + Web 95 + Network 54）。
  Rust 侧同一代码路径用 `cargo test --ignored browser_sniff::linux` 跑本机 local mock server
  实测（`DISPLAY=:0` 与 `GDK_BACKEND=wayland` 各一次，结果一致）：**约 1.0s 命中**
  （含 0.7s 收敛窗），进程树峰值 RSS **338MB**，销毁后回落到 **119MB**
  （WebProcess / NetworkProcess 退出）。尚未在完整 Tauri 应用进程内跑（命令注册只做了
  `cargo check` 与单测）。

---

## 第五章 桌面装配

### 5.1 外壳、插件与启动链

```
deb 安装（/usr/bin 启动器 + WebKitGTK）
  ↓ Tauri 2 启动
resolve_app_data() → ~/.local/share/com.tv.player
  ↓
PluginManager::new(root={appData}/plugins)   ← 先清孤儿，再起插件
  ↓ 按 enabled.json / manifest.autostart 启动 sidecar
java -Xms64m -Xmx768m -XX:-BytecodeVerificationRemote -cp apiserver.jar … ApiServer --port=9979 --data-dir={appData}/data
  ↓ /api/health 通过 → inject 写 policy.json → 前端 boot_info 拿到 backend_base
Vue Web 开始请求 /api/*
```

**插件全部外置**：安装包不带 `plugins/`，首次打开是「后端未连接」，用户从插件源
安装 apiserver（必需）与 drpy/pyrt（按需）。插件的 manifest、端口协商、健康检查、
安装校验、回滚见 [插件系统](./plugin-system.md)。

| 插件 | 进程 | 端口（备用） | 作用 |
|---|---|---|---|
| apiserver | 系统 `java` | 9979（9980–9985） | JVM 宿主，`TV_BIND=127.0.0.1` |
| drpy | `node` | 9330（9331–9334） | `.js` / Park / HGhubX 源 |
| pyrt | Python | 19331（19332–19335） | `.py` 源；`.js` 转给 drpy |
| danmu-api | `node` | 9321（9322–9325） | 弹幕聚合，默认不自动启动 |

加密 Guard 源所需的 Guard 支持包不随公开仓库分发，因此上面没有对应插件行；
宿主保留 `jvm.GuardShell` 识别与适配，缺少支持包时该源优雅降级（不崩、提示不可用）。

**端口不是常量**：`pick_port` 从 manifest 的 `port` 起找空闲，被占就顺延；
前端必须用 `boot_info` 的协商结果，不能写死 9979（写死会在后端顺延后连到旧实例）。

### 5.2 前端地址解析

`client/apps/web/src/api/index.ts` 的 `resolveBase()`：

1. 桌面端：`localStorage['tv.api']`（必须带 `scope === 'desktop'`）；
   **手填的是回环地址且插件已协商出端口时，插件地址更权威**——9979 被占顺延到 9980，
   旧的手填值会把「后端已启动」误判成「未连接」。要连别的本机服务，先把插件关掉。
2. Tauri `boot_info` 的 `backend_base`（插件实际监听端口）。
3. `VITE_API_BASE`（构建期注入）。
4. 兜底同源空串（仅 Web 开发形态成立）。

**桌面端没有确定地址时必须报错，绝不退化成同源请求**（`backendUnavailable()`）。
踩过：开发模式下页面从 `localhost:5173` 加载，插件未就绪时 `fetch('' + '/api/sites')`
打到 Vite 代理，应用显示「已连接 · N 源」——那其实是另一个独立后端。
仍是单后端 + 手填覆盖，没有多后端列表。

### 5.3 桌面 MCP

壳内置一个 MCP 线程，`POST http://127.0.0.1:<9339–9346>/mcp`，工具名 `pc_*`
（eval / dom / click / navigate / plugins / console / network / wait…）：

- 端口从 9339 起找空闲，**实际端口不落盘**；客户端在 9339–9346 逐个探 `/health`，
  看谁自报 `server: "tv-player"`。
- `~/.zcode/tv-mcp.json` 只写 pid / version / app / 端口区间，**不含实际 MCP 端口**；pid 是上次运行的，不能据此判活。
- 只在应用运行时存在，没有独立进程可重启。
- 能力与用法见 [测试](./testing.md) 与 `smoke/tv_mcp.py`。

### 5.4 更新

- **应用**：应用内更新已移除。Linux 从 Releases 下载新版 `deb` 覆盖安装，
  数据目录保留，不在应用里检查或下载安装包。
- **插件**：按 manifest `version` 比较，只比前三段数字；每个插件是独立版本线，
  改了插件源码必须同时升 manifest 版本，否则客户端收不到。`packages.json` 只服务
  插件清单，不承担应用升级通道。

---

## 第六章 安全与运维

### 6.1 安全清单（以代码为准）

**前提：后端只在本机回环。** 桌面插件由 manifest 注入 `TV_BIND=127.0.0.1`；
裸 `java ApiServer` 默认绑 `0.0.0.0`，要暴露到局域网必须自己收紧。
官方**不提供公网部署方案**，S2–S4 都是「本机可信」前提下的纵深防御。

| # | 项 | 现状 |
|---|---|---|
| S1 | **SSRF 防护** | 两档校验，见 §6.2 |
| S2 | **写操作鉴权** | **可选** token：`TV_AUTH_TOKEN` 优先，其次 `policy.authToken`；未配 = 关闭。GET/HEAD 永不拦 |
| S3 | **CORS** | **默认 `*`，不拦截**。`TV_CORS` 设为逗号分隔白名单才收紧；`none` 只放行本机 |
| S4 | **CSRF / 跨源写** | 非 GET/HEAD/OPTIONS 校验 Origin；**但默认 `TV_CORS=*` 时 `originAllowed()` 直接放行**，即默认不生效，收紧 CORS 后才起作用 |
| S5 | **路径遍历** | 片库只访问配置声明的根，路径由服务端拼接、只接受相对路径；`normalize + toRealPath` 白名单 |
| S6 | **限流** | 固定窗口。`/api/parse` 默认 30 次/窗口，`/api/proxy/*` 默认 240 次，窗口默认 10s；`policy.rateLimit` 可调/可关 |
| S7 | **DNS rebinding** | 部分：连接前校验，校验与 connect 之间仍有窗口（刻意取舍，见下） |

**CORS 与鉴权的分工**：CORS 只防「浏览器里的第三方页面」；能直连端口的人本来就能用
curl 写，真正的访问控制是网络边界 + token。**但默认 CORS 为 `*` 时 S4 并不生效**：
`corsAllowList()` 返回 `null` 时 `originAllowed()` 直接 `return true`。

### 6.2 SSRF：两档，不是一档

`core/UrlSafety.java` 的 `isSafeMediaUrl`（宽松）与 `isSafeHttpUrl`（严格）：

| 档 | 允许 | 拒绝 | 用在哪 |
|---|---|---|---|
| 宽松 | 局域网 `10/8` `172.16/12` `192.168/16` | 回环 / 链路本地（含 `169.254.169.254`）/ `0.0.0.0` / 非 http(s) | `handleStream` / `handleImage` **入口** |
| 严格 | 仅公网 | 宽松档全部 + 私网 + CGNAT `100.64/10` + benchmark `198.18/15` + NAT64 `64:ff9b::/96` | **每一跳重定向目标**、`/api/parse` 目标、播放页抓取 |

**入口为什么宽松**：自建片源、本地 NAS、内网 Jellyfin 都是真实场景，封了就等于
「自己的片子看不了」。**重定向为什么严格**：公网主机没有任何理由 302 到内网——
SSRF 最经典的打点（`302 → 169.254.169.254` 读云凭据），容忍它换不来任何功能。

配套实现：`handleStream` 关自动重定向 + 手动循环，最多 `MAX_PROXY_REDIRECTS = 5` 跳，
每跳重校验；m3u8 分片基准改用**最终** URL（否则经过跳转的清单会把分片解析到错误的域）；
`handleImage` 单跳、不跟随。

**残留风险（刻意）**：校验完到 `connect()` 之间仍有 DNS rebinding 窗口。彻底封死要把 IP
钉进连接，但会毁掉依赖 SNI 的 CDN（实测 `421` 就是这个原因，`handleStream` 有 safeDns
退回逻辑）。**留窗口而不是留故障**，是这里的取舍。

**并发闸**：`/api/proxy/stream` 有 24 个信号量（`STREAM_SLOTS`）。一个慢分片能占住线程
最长 45 秒（connect 15s + read 30s）；超限直接 503，让播放器重试，而不是让整台后端排队。

### 6.3 源健康状态机

`routes/HealthRoutes` 维护每站的窗口计数与降档状态，`/api/sites` 与 `/api/health` 都从这里取状态：

- 连续 `HEALTH_DEGRADE_STREAK = 3` 次失败 → 降级；任意成功立即复亮；
- **超时跳过**：连续 2 次超时（`TIMEOUT_SKIP_STREAK`）→ 搜索跳过，TTL 10 分钟；
- **失败跳过**：累计失败 ≥ 5 且最近 30 分钟没有成功 → 跳过；
- 手动禁用（`disabled`）与「环境不支持」（`unsupported`）单独标记，不算源站故障。

**判据必须区分「慢且失败」和「成功但没内容」**：drpy 超时返回空 body，`emptyFallback`
会兜成 `{"list":[]}`，结构合法——用 `isErrorPayload` 判会把「慢且失败」记成成功，
永不降档、每轮照样烧满超时。所以用 `hasRealPayload(action, out)` 判「有没有真的拿到条目」。

**探活超时** `PROBE_SITE_TIMEOUT_MS = 8000`。`/api/health/reset` 清掉跳过/降档/降级标记，
排查时不用重启后端。

**完整源探测**（`routes/SourceProbeRoutes`，`/api/source-probe`）与上面的健康分是两件事：
它按「探活 → tab → 列表 → 剧集 → 应用内播放」逐层验：播放项回环调用应用自己的
`/api/proxy/stream`、`/api/proxy/image`、`/proxy/<do>.mpd`，验代理重写后的清单/首个分片/首个 BaseURL
（**未验证即失败**，不沿用 `/api/line/probe` 的 unknown 放行口径）；源站直链私网不算数，网盘分享页
即使链接有效也判“应用内不可播”。`checks`/`problems` 给出坏点。`/api/health/probe` 只调一次 home，
回答不了「有 tab 没列表」「详情有集但每集都是死链」。探针调用与生产链路隔离，不写健康分/慢源/熔断/运行时日志；
回环自检带进程内令牌，只跳过代理/解析限流，不放宽 SSRF/鉴权。
默认全量目标来自 `allImplementedSiteKeys()`（含锁定中的隐私源；未锁定标 `privacy:true`，锁定结果出口脱敏并带
`maskedKey`），对外站点表/health 仍继续隐藏隐私源。
全量任务按站并行（`parallelism` 1–16，默认 8；`-Dtv.probe.parallelism` 改默认），每个源内部仍是
探活→展示→播放的串行链路，单站预算独立计时；取消时中断站级线程池，排队源不再启动。
Guard 源另走低并行通道（默认 2，`-Dtv.probe.guardParallelism`）：companion 的 forward 并发 4 路时
会把调用互相拖住（实测 10 个 Guard 源全超时），普通源仍按 8 路跑。
原先单任务串行跑 900+ 源，实测 8/936 用了 85s（整轮 2 小时以上）；并行后主要受最慢一批源限制。

`scope` 区分 `full`/`sample`/`partial`/`alive`/`display`；只有未截断、多轮稳定且播放全过的 full 才
`verified:true`。`depth=sample` 是全量快速盘点模式：每站都覆盖，但只随机抽一个 tab、该 tab 下一部剧、
那部剧的一集做播放验证，`ok:true` 可计入后端 `normal` 兼容统计但 `verified:false`，前端标「抽检」。
结果写 `data/source-probe.json`。对外语义见 api-contract §2.11。

### 6.4 日志与诊断

`core.LogBuffer` 是 2000 条环形缓冲，`/api/logs` 可读，正文经 `scrub()` 对 query 里
`url`/`token`/`authToken`/`password`/`pwd`/`pass` 这几个参数打码。
另有 `data/logs/backend.log`（2MB 轮转、留两份）与 `data/logs/trace-YYYYMMDD.ndjson`
（5MB 轮转、留 7 天）；**网页面板不回填磁盘日志**，避免上次启动的旧错误混进本次排查。

`/api/health` 带堆与线程池诊断（`heapMaxMB` / `heapUsedMB` / `poolActive` /
`searchActive` / `lastSearchMs` 等），排查「越用越卡」时先看池子水位：
请求池只有 12 个线程，一次同步搜索能占 2–20 秒。

---

## 第七章 已知坑与约束

### 7.1 平台与协议

| # | 坑 | 依据 |
|---|---|---|
| 1 | **`HttpURLConnection` 不支持 PROPFIND/MKCOL**（抛 `ProtocolException`）；WebDAV 必须用支持自定义方法的客户端，当前是 OkHttp | `LibraryRoutes` |
| 2 | **m3u8 相对 URI**：以 `/` 开头要 `origin + uri`，不能 `base + uri` | `resolveUrl` |
| 3 | **ofetch 在 Tauri 下会挂**（`location[0]` 抛异常），用原生 fetch | `api/index.ts` |
| 4 | **Tauri 页面是 `http://tauri.localhost`**，不是 `tauri://`；判断桌面端用 `'__TAURI_INTERNALS__' in window` | `api/index.ts` |
| 5 | **`android-json` 的 `JSONObject.put` 抛受检异常**，新方法要 `throws Exception` | 宿主 + stub |
| 6 | **`com.sun.net.httpserver` 不能自带同名包**，共享代码只能经 `platform.*` 抽象 | `JvmHttpServer` |
| 7 | **`sun.net.http.allowRestrictedHeaders` 必须在 HttpURLConnection 首次初始化前设**，否则 safeDns 的 Host 头被静默丢弃（豆瓣 0 条） | `ApiServer.boot()` |
| 8 | **vue-router 会自动编码 query**，不要手动 `encodeURIComponent`（会变 `%253A`） | Web |

### 7.2 数据与协议

| # | 约束 |
|---|---|
| 9 | `config.sites.json` 是站点真源，`/config.json` 的 `sites` 也来自它；只改 `SITES.put` 不会出现在任何出口，没有配置文件时是空数组 |
| 10 | `type` 必须原样透传；`ext` 可能是对象，不能 `String.valueOf` 后写回配置 |
| 11 | 站点 class = key 去掉 `#N`。给多实例改 key 名会连带改到类名，站点直接加载失败 |
| 12 | `rules`/`ads` 默认关闭（`policy.filterAds`）。网上来的正则很容易删空整集，不要默认打开 |
| 13 | `hosts` 只对 http 生效；https 换 IP 会破坏 SNI，多数 CDN 直接 421/SSL 错误 |
| 14 | 所有 API JSON 响应 `no-store`；不要给 `/api/*` 加缓存头，踩过弹幕「只有 1 条」 |
| 15 | 请求线程池 12；同步搜索一次占 2–20 秒，12 个并发就能占满，前端优先用 `async:true` |
| 16 | 搜索线程上限 32，低内存设备按堆再压一层（`searchConcurrencyCapped`）；弹幕缓存 TTL 30 分钟，磁盘另有 TTL |
| 17 | 播放结果 `skips` / `subs` / `position` / `qualities` **单位是毫秒**；秒级换算只在 `api/playExtras.ts` 做 |

---

## 第八章 决策记录

### 8.1 已定决策（ADR）

| # | 决策 | 理由 | 日期 |
|---|---|---|---|
| D1 | **目标收窄为 Linux 桌面单端** | 多端维护成本高于收益；只保留一条交付线（Tauri 壳 + 本地插件） | 2026-12-13 |
| D2 | **前端自研 Vue，不 fork 现成客户端** | 必须摆脱 GPL/AGPL；UI 与播放器要能自己改 | 2026-10-20 |
| D3 | **不内置 jar，运行时由源包导入** | 合规要求；用户明确否决内置 | 2026-10-20 |
| D4 | **配置驱动而非硬编码** | 改源不发版；这是「能持续维护」的根本 | 2026-10-21 |
| D5 | **源是单位，不是类** | 一个适配器覆盖几十到上百个源 | 2026-10-21 |
| D6 | **`spider` 的 md5 写实际下发文件的** | 重打包产物与上游不同；不追求逐字节对齐 | 2026-10-19 |
| D7 | **设置分 account / device 两类** | 按数据语义分层：能同步的与只在本机的不能混 | 2026-10-21 |
| D8 | **后端做成可独立启停的本地插件，不内嵌进壳** | 进程隔离、可独立升级、可临时改连远端后端；壳不承担 JVM 生命周期 | 2026-10-20 |

### 8.2 不做清单

| 不做 | 理由 |
|---|---|
| **抄 LunaTV/MoonTV 代码** | CC BY-NC-SA，禁商用 |
| **支持 PNG 尾附加配置** | 技术上几行可解，但这是绕过平台审查，不适合进产品 |
| **追 Hex 自定义加密源** | 通用解法只覆盖 `2423` 一种；其余必须内嵌具体算法，收益极低 |
| **WebHome 的 DOM 注入体系** | 自有 Vue 前端无此场景；只可移植 `fm.stat()` 协议 |
| **自动片头尾识别** | 误判率高；用 spider 给的 `skips` |
| **自动弹幕/字幕识别** | 依赖人工词表，ROI 差 |
| **多用户/账号体系** | 单用户自用；多用户是更后面的阶段 |
| **内置 jar / 内置真实源配置** | 合规与体积；源包由用户导入 |

### 8.3 待确认

| # | 问题 | 影响 | 状态 |
|---|---|---|---|
| Q1 | drpy 脚本的最低兼容子集（多文件 ESM、XPath 家族） | 决定脚本运行时还要补多少 | 待确认，遇真实源再补 |
| Q2 | HGhubX v1 规范的稳定面 | 决定引擎能承诺多少字段 | 只实现 `schemaVersion/apiVersion` 稳定面，未知字段忽略 |

---

## 附录 A 关键数据结构

### A.1 Site（配置侧，按需字段）

```ts
// api: csp_Xxx | xxx.js | xxx.py | node:xxx | park:xxx | hgx:xxx | https://...api.php/provide/vod
interface Site {
  key: string; name: string; api: string; ext?: string | object; jar?: string
  type?: number; searchable?: 0|1|2; filterable?: 0|1; changeable?: 0|1|2
  playerType?: number; timeout?: number; style?: string
}
```

`/api/sites` 实际只回 `key` / `name` / `api` / `ext?` / `health?`，不要按完整 Site 字段写前端。

### A.2 PlayResult（`normalizePlay` 之后）

```ts
interface PlayResult {   // position / skips 单位：毫秒
  parse?: number; url?: string; header?: string; format?: string; position?: number
  danmaku?: string; msg?: string
  subs?: Array<{ url: string; name: string; lang?: string; format?: string }>
  skips?: Array<{ type?: string; start: number; end?: number | null }>
  qualities?: Array<{ name: string; url: string }>
}
```

`normalizePlay` 折三种 url 形状：`{values, position}` 对象、标签/地址成对数组、纯地址数组。
成对判定必须同时要求「奇数位是 http」且「偶数位不是 http」，否则
`["http://a","http://b"]` 会被误读成「标签=http://a，地址=http://b」。

---

## 附录 B 术语表

| 术语 | 含义 |
|---|---|
| **spider / jar** | 爬虫代码（猫影视/CatVod 规范）及其打包产物 `spider-latest.jar`（dex 或 class 形态） |
| **宿主** | 加载并运行 spider 的环境，本产品里是 JVM 插件 `apiserver` |
| **config** | 声明式配置 JSON（sites/parses/lives/rules/…），统一入口 `config.all.json` |
| **depot / 多仓** | 配置的列表容器（`{"urls":[...]}`），本质是收藏夹 + 切换器 |
| **parse=1** | spider 表示「这是播放页地址，需要解析出真实地址」 |
| **ext / ext.flag** | 站点参数（通常是域名或 `域名\|密钥`）/ 解析器优先适配的线路标识（qq/qiyi/…），不是白名单 |
| **Park** | drpy 进程内的 Park 引擎，`park:<key>` 前缀 |
| **HGhubX** | drpy 进程内的 HGhubX 引擎，`hgx:<manifest.id>` 前缀 |
| **drpy** | 声明式 JS 爬虫脚本，由 Node 插件执行 |
| **pyrt** | Python 源插件，`.py` 本地执行、`.js` 转发 drpy |
| **Guard** | 加密 Guard 源的支持包（unidbg 解密 + dex2jar + 字节码修复），不随公开构建分发；宿主保留 `GuardShell` 适配，缺少时该源不可用 |
| **account / device** | 设置分类：可同步 / 仅本机 |
| **capabilities** | 后端能力声明，前端据此降级 |

---

## 第九章 分层与依赖规则

> 本章是**可机检**的分层契约。规则由 `deploy/scripts/check-deps.mjs` 守护
> （纯 Node 零依赖，`bash deploy/scripts/verify.sh` 已包含），违例直接红。
> 存量违例在脚本 `WHITELIST` 数组里逐条放行并注明消除任务，**只许减少不许新增**。

每层的入职说明（四段固定：这层干什么 / 依赖谁 / 新增文件放哪 / 改需求触层表）在模块 README：
`server/host/src/shared/{routes,core,sources}/README.md`、
`client/apps/web/src/{api,stores,views,components/player}/README.md`。
拆出子目录后不另起 README，随父层维护：`components/settings/`（设置分区）与
`components/play/`（播放页界面块）归 `components` 层，`composables/play/`（播放域组合函数）
归 `composables` 层；`views/` 只留页面骨架。

### 9.1 后端：四层单向

```
ApiServer.java   组装根：站点表 + 分派 + 归一化 —— 唯一可以用全部层的文件
   ↑
routes           协议、鉴权入口、路由分发（不含领域逻辑）    sources   源实现（CmsSource / NativeSources）
   ↑                                                             ↑
core             领域逻辑与运行时状态（Transcode / VideoCache / Jars / Library …）
   ↑
platform         HTTP 抽象 / Headers / HttpExchange —— 最底层，谁都可以依赖

横切：android stub / com.github.catvod（兼容层，只被 sources/core 依赖）；jvm（HTTP / GuardShell 适配）
```

依赖只能**向上**（箭头从依赖方指向被依赖方）：core 依赖 platform；routes 依赖 core 与
platform（`platform.HttpExchange` 是它的入口类型）；sources 依赖 core（`sources/DoubanSource`
用 `core.Scrape`）；**只有 `ApiServer.java` 在组装根**，可以用全部层。**下层不知道上层**：
core 里出现 `routes.` 就是违规，routes 里出现 `ApiServer` 也是；sources 不得反向碰
routes/ApiServer，platform 不得依赖 routes/core/sources/ApiServer（都由机检拦）。`SITES / API / EXT`
站点注册表只允许 `ApiServer.java` 与 routes 经 `bind(Host)` 回调访问；routes 模块要拿宿主
能力一律走 `bind()` 注入（模式见 `routes/CacheRoutes.java`、`routes/DanmakuRoutes.java`
的 javadoc 与 `routes/README.md` 的「新增一个域 Routes 放哪」）。

### 9.2 前端：五层单向

```
compat（端/设备/输入四层判据——最底层，谁都可以依赖）
   ↑
utils（纯函数）
   ↑
api（后端协议封装）
   ↑
stores（全局状态）
   ↑
composables → components → views（视图组装；可依赖一切下层）

横切：actions（语义动作注册表）、ai/、trace/、dev/（观测与语义层，不进主链）
```

views 之间不得互相 import（公共部分下沉 composables 或 components）；
直接放在 `src/` 顶层的组装根（`main.ts` / `App.vue`）不判层。

### 9.3 机检规则表

| 层 | 检查方式 | 禁止方向 | 例外口径 |
|---|---|---|---|
| 前端 compat | 见下方「解析口径」 | → utils / api / stores / composables / components / views | `import type` 不计（运行期擦除，拦的是运行时循环依赖） |
| 前端 utils | 同上 | → api / stores / composables / views / components | 同上 |
| 前端 api | 同上 | → stores / composables / views / components | 同上 |
| 前端 stores | 同上 | → composables / components / views | 同上 |
| 前端 composables | 同上 | → components / views | 同上 |
| 前端 components | 同上 | → views | 同上 |
| 前端 views | 同上（含同层：views 里的页面不得互相 import） | → views（view 间互不 import） | 同上；`MeView.vue` 内嵌 `HistoryView` / `FavoritesView` 这 2 处属存量，在 `WHITELIST` 放行（embedded 复用，待架构裁定：改 props 或下沉 `components/`）|
| 后端 routes | grep 级（先剥注释与字符串字面量；扫 `routes/` 下全部 `.java`） | `routes/` 下 `.java` 不得出现 `ApiServer` 代码引用 | javadoc / 日志文案里提到 ApiServer 不算——剥注释后再匹配 |
| 后端 core | grep 级（同上；扫 `core/` 下全部 `.java`） | `core/` 下不得出现 `routes.` 引用 | 同上 |
| 后端 sources | 同上（扫 `sources/` 下全部 `.java`） | 不得出现 `routes.` / `ApiServer` 引用 | 同上；源实现只能依赖 core/platform |
| 后端 platform | 同上（扫 `platform/` 下全部 `.java`） | 不得出现 `routes.` / `core.` / `sources.` / `ApiServer` 引用 | 同上；platform 是最底层 |

**解析口径**：认静态 `import … from`、`export … from` / `export * from`、动态 `import()`
（含 `await import` 与 `defineAsyncComponent(() => import(…))`）、`import.meta.glob`（含
`globEager`），兼容 `@/` 别名与多行语句；先做词法遮罩，注释、字符串、模板字面量里的
`import` 不算依赖，`import type` / `export type` 运行期擦除、不计入；类型位置的动态
`import()`（`typeof import`、`Omit<import(...)>`、`Record<string, import(...)>`）同样不计入。**局限（如实）**：

- 只解析能落到 `src/` 内真实文件的说明符；npm 包、虚拟模块、`.css` 之类解析不到就跳过
  （宁漏不误报）。
- `import.meta.glob` 取通配符之前的静态目录归层；`@/**` 这种基址落在 `src/` 根、归不到
  单一层的模式跳过。
- `.vue` 只取 `<script>` 块参与解析（行号按 script 内偏移校准，不偏一行）；
  `<template>` / `<style>` 里的字符串不判。
- 后端是 grep 级（剥注释与字符串后匹配），不是完整 Java 解析。

以上规则**只拦新增**：存量违例只在 `WHITELIST` 逐条放行（见 §9.4），规则本身不放宽。

### 9.4 门禁怎么跑

```bash
node deploy/scripts/check-deps.mjs             # 单独跑；0=干净 1=有违规 2=脚本环境错误
node deploy/scripts/check-deps.mjs --strict    # 白名单里的 stale 条目也按失败（exit 1）
bash deploy/scripts/verify.sh --fast           # 部署自检；内部固定用 check-deps --strict
```

违规输出格式：`文件:行 → 违规 import 目标（层→层）`。api↔stores / utils→api 的 6 处
循环依赖已消除，白名单现存 **2 条**（2026-12-18 复核）：

1. `views/MeView.vue` → `views/HistoryView.vue`（内嵌子视图复用，待架构裁定）
2. `views/MeView.vue` → `views/FavoritesView.vue`（同上）

`playerEvents.ts` → `playError.ts` 已随 `playError` 下沉到 `utils/playError.ts` 而失效，
对应白名单条目已删除；`components/player/playError.ts` 只保留 re-export shim。

白名单按「文件 + 目标文件」双键定位、不锁行号；**只收存量，新代码撞规则 = 立即红**。
每条每轮都必须命中：一条都没命中的条目会打印「白名单条目已失效，可删除」，默认只警告
（exit 0），加 `--strict` 才 exit 1——修掉违规后要顺手删条目，否则会静默放行未来同类回退。

扫描到 0 个文件按脚本环境错误（exit 2）处理，不当「无违规」（防止规则空转的假绿；
踩过：后端一度永远扫 0 个 `.java`，两条后端规则从未执行）。2026-12-19 实测：前端 209 个
`.ts`/`.vue`（排除 `.d.ts`）+ 后端 55 个 `.java`（扫描范围
`shared/{routes,core,sources,platform}`）。
