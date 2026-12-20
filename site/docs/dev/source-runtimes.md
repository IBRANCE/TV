# 源运行时矩阵

> 结论先行：**桌面版只有一套宿主 + 两个常驻脚本插件。**
> 原生源、jar、Guard、CMS 直连、Park、HGhubX 都在宿主或 drpy 进程内完成，
> 只有 `.js`（drpy）与 `.py`（pyrt）各占一个 sidecar；pyrt 是可选的，
> 未安装时 `.py` 源应给出明确原因，而不是静默失败。
> 相关：[桌面架构](./architecture.md)、[配置系统](./config-system.md)、
> [插件系统](./plugin-system.md)、[播放](./playback.md)。

---

## 一、桌面运行时矩阵

站点 `api` 的形态决定走哪条路。**这是唯一判据**，`type` 不参与（`type` 只影响 `/config.json` 透传）。

| 源类型 | `api` 形态 | 执行体 | 地址 / 配置键 | 状态 |
|---|---|---|---|---|
| 原生源 | 站点名命中 `NativeSources`（如豆瓣） | 宿主进程内 | — | ✅ 不需要 jar |
| jar / spider | `csp_Xxx` | 宿主进程内 `URLClassLoader` | `spider` / `spiderJvm` / 站点 `jar` | ✅ dex 会经 `Dex2Jvm` 转 class |
| Guard 加密源 | `csp_Xxx` 且 jar 带 Guard 壳 | `jvm.GuardShell` companion 子进程 | Guard 支持包（公开构建不分发） | ⚠️ 缺少支持包时优雅降级、该源不可用 |
| CMS 直连 | `http(s)://…` 且不是脚本 | 宿主进程内 `CmsSource` | 站点 `api` 即接口地址 | ✅ 不需运行时 |
| drpy 规则 | `.js` / `.mjs` / `js:` / `node:` | `drpy` 插件（Node） | `policy.jsRuntime`（9330） | ✅ |
| Python 源 | `.py` / `py:` | `pyrt` 插件 | `policy.pyRuntimeAddr`（19331） | ✅ |
| Park | `park:<key>` | drpy 进程内 `park-engine.js` | 默认 `jsRuntime`；可选 `parkRuntimeAddr` | ✅ |
| HGhubX | `hgx:<manifest.id>` | drpy 进程内 `hgx-engine.js` | 默认 `jsRuntime`；可选 `hgxRuntimeAddr` | ✅ |

**常驻进程只有 drpy 与 pyrt 两套**；Park / HGhubX 不新开运行时、不新开端口，
跟着 drpy 一起发版。Guard 源在 Guard 支持包存在时由 `GuardShell` 起短生命周期
companion，公开构建缺少该支持包，直接按源不可用处理。

---

## 二、分派链（顺序即正确性）

`ApiServer.call()` → `callInner()` 的判定顺序：

| 顺序 | 判据 | 执行体 | 放错位置的后果 |
|---|---|---|---|
| 1 | 站点名命中 `NativeSources` | 宿主内置源（豆瓣等） | 被 `csp_Douban` 抢走，详情页永远空 |
| 2 | Guard 加密源 | `Jars.forwardGuard` → companion | —（必须在原生源之后） |
| 3 | `api` 是 http 且 **不是脚本** | `CmsSource`（苹果 CMS 直连） | `drpy2.min.js` 被当采集接口 GET，整类源空 |
| 4 | `isScriptApi(api)` | drpy / pyrt | 落到第 5 步撞 `ClassNotFoundException` |
| 5 | 其余（`csp_XXX`） | jar 反射 `crawler.Spider` | — |

`isScriptApi()` 认这些前缀/后缀（大小写不敏感，忽略 `?`/`#` 之后的参数）：
`.js`、`.mjs`、`js:`、`node:`、`.py`、`py:`、`park:`、`hgx:`。
**新增源类型必须加在这里**，否则会被当成站点名反射。

> `spiderJarPresent()` 现实现是 `spiderClassPresent("Proxy") || spiderClassPresent("Bili")`
> （真实类探测；恒 true 的是 `crawler.Spider` 的 JVM 编译桩）。判「某站有没有实现」用
> `spiderClassPresent(site)`。原生源返回 `null` 表示不实现，要回退 jar 或空结构，不能 500。

---

## 三、drpy：规则引擎（Node 插件）

drpy 是一个 Node 进程承载多套**引擎**（协议适配层）：

```
drpy 运行时（node server.js，默认 9330）
├── 规则引擎（server.js + worker.js + host.js）   .js/.mjs/js:/node:
│   └── drpy3-engine.js：drpy2.min.js 站点先走 load2x
├── Park 引擎（park-engine.js）                   park:<key>
└── HGhubX 引擎（hgx-engine.js）                  hgx:<manifest.id>
```

**协议**（与 pyrt 同形）：

```
POST {jsRuntime}/{urlencode(site)}/{urlencode(action)}
X-DRPY-Api: urlencode(api)     X-DRPY-Ext: urlencode(ext)（有才带）     body: 原样 action body
```

**必须开 worker**：drpy 的 `req()` 走同步 HTTP，会阻塞线程。在主线程跑会把整个
事件循环钉死，连 `/health` 都超时。每个源请求在 `worker_threads` 里跑，
阻塞只影响那个 worker。

**超时与熔断**（宿主侧）：正常 8s（`SCRIPT_RUNTIME_TIMEOUT_MS`）、熔断期/慢站 5s
（`SCRIPT_RUNTIME_FAST_TIMEOUT_MS`）；连续失败打开 `jsRuntimeBreaker`，
单站慢进 `SCRIPT_SLOW_TTL_MS`（10 分钟）。探活 `/health` 缓存 15 秒，
通过即清零熔断计数。

**远程模块三档策略**（`server/drpy/host.js`）：`DRPY_STRIP_REMOTE=1` 时把空模块跳过
（打包清单默认）；`DRPY_ALLOW_REMOTE=1` 才真正拉取执行（供应链风险）；
两者都不设则抛错拒绝执行。实测 `drpy2.min.js` 会纯副作用 import 三个第三方 CDN
上的混淆脚本，所以默认跳过。

**相对导入与命名导出**（2026-12-20）：`./` `../` 按发起 import 的模块地址解析
（远程 URL 或本地文件），与主脚本同一信任级；`export function/const/class`
会转成 `module.exports`，`import {x}` 可用。远程模块源码落盘缓存 1 小时
（`os.tmpdir()/tv-drpy-modules`，最多 200 个）：qist 系一次加载串行拉 4~5 个 lib，
冷启动 7~19s 会撞 6s 任务超时，落盘后重试降到 2~3s，源才真正可用。

**性能瓶颈（未修）**：`fetchScript(api)` 与 `fetchText(ext)` 仍没有磁盘缓存，
每次重新拉主脚本和规则文件（`fetchText` 另有 3 次重试 + 15s 超时）。国内直连 GitHub
单站冷启动可达 80 秒，远超 8s 读超时，后端必然掐断。要跑 200+ 个 drpy 站，
还需给这两处加带 TTL 的磁盘缓存并自托管常用引擎。

### 3.1 drpy2 规则：优先走 drpy3（2026-12-18）

`api` 命中 `/drpy2(\.min)?\.js/i` 时，worker 先走 `drpy3-engine.js`，不再先加载
`drpy2.min.js`。原因：配置里 36 个 `drpy2.min.js` 站 36/36 加载失败，其中 15 个是
`drpy2.min.js` 作为 ESM 去 `import './cheerio.min.js'` 被宿主拒绝（G1）——规则本身没坏。
drpy3 的 `load2x(rule)` 在本地求值 `var rule`，绕开模块加载；抽样 5/6 条线上规则可装载。

| 项 | 做法 |
|---|---|
| 规则来源 | `X-DRPY-Ext`：http(s) URL、绝对路径、相对 `server/drpy` 或 cwd 的路径 |
| 动作 | `home/category/detail/search/play/proxy/action` → drpy3 Source 同名方法 |
| 返回形状 | 与旧 `worker.dispatch` 一致（对象由 worker 统一序列化） |
| 超时 | 后端 8s → worker 6s → 适配层整体 5s；单次 HTTP 3s |
| 回落 | 加载/调用抛错 → `host.loadSpider`；已用 3.5s 或超时错误不再回落（旧引擎必超 6s） |
| 熔断 | 加载失败禁用 5 分钟；连续 3 次动作失败禁用 10 分钟，避免每单都付两次代价 |

引擎产物在 `server/drpy/lib/drpy3/`（MIT；来源、版本、提交与升级步骤见该目录
`NOTICE`）：`drpy3.esm.min.js` + `drpy3-peer.js` + `drpy3-globals-capture.js` +
`drpy-core-lite.min.js`，四个文件缺一不可；同目录 `package.json` 的
`"type":"module"` 让 Node 按 ESM 解析，删了会报 `Unexpected token 'export'`。

**边界**：只接 drpy2 `var rule` 方言。普通 `var spider`、ESM `export default`、
vbox/Fongmi 短名蜘蛛仍是旧签名，继续走 `host.js`；不要把这几类搬进 drpy3 分流，
否则会从"能跑"退回"空结果"。规则内的同步 CPU 死循环无法抢占，仍由 worker 的 6s
终止兜底；网络等待与整体 5s 截止时间由适配层先返回可读错误。

**信任边界（必读）**：drpy3 在 Node worker 主 realm 求值规则，规则代码可以拿到
`process` / `require`，等价于 jar / pyrt 的"任意代码"能力；它**不再有旧 host 的 `vm`
弱隔离**。因此源包、`ext` 规则 URL 必须按"可信代码"对待，和用户导入 spider.jar 同级；
不要把不可信的第三方 ext 直接交给 drpy3。若后续要跑不可信源，需把 drpy3 放进受限子进程
（Node permission model / bwrap），不能只在 JS 层加判断。


---

## 四、pyrt：Python 源（Python 插件）

- `.py` 在 pyrt 本地用 CPython 执行；`.js` 原样转发给 drpy。
- 协议与 drpy 同形（`POST /{site}/{action}` + `X-DRPY-Api`），所以宿主
  `callScriptRuntime()` 一行都不用改。
- 地址键是 **`pyRuntimeAddr`**（不是 `pyRuntime`）；解释器用系统 `python3`（`execFallback` 再试 `python`）；脚本目录 `PYRT_SCRIPTS={appData}/py-scripts`。
- `.js` 转发目标**不写死端口**：pyrt 启动时探 9330–9334 找 `service=tv-drpy`，
  转发失败再探一次（drpy 端口是协商出来的，写死就会 `Connection refused`）。
- `/health` 带 `py` 能力标记；宿主据此判断「这个运行时能不能跑 .py」，
  不能跑时直接给准确原因，而不是把 `.py` 丢给 drpy 报语法错误。
- 缺依赖（lxml / pyquery 等未打进载荷）时给 `ImportError` 提示，不静默返空。

---

## 五、Park：drpy 内的共享引擎

- 源记录形如 `{"api":"park:<key>"}`，脚本是 `park-sources/<key>.js`。
- 脚本目录由 drpy manifest 的环境变量 `PARKRT_SOURCES` 指向 `{dataDir}/park-sources`；
  导入源包时 `ApiServer.syncParkSources()` 按配置顶层的 `parkSources` 下载到该目录。
- 执行在 drpy 进程内（`park-engine.js`，async）；DOM 用 `linkedom`，
  网络优先 `globalThis.fetch`，不可用时退回 `sync-fetch`；
  播放走 detail 预取 + playCache。
- 默认不需要配地址；`policy.parkRuntimeAddr` 只是「把 Park 拆到独立引擎」的出口。

---

## 六、HGhubX v1：drpy 内的第三个引擎

上游规范见 HGhubX 仓库 `docs/source-plugins/host.md` 与 `sdk/source-plugin/v1/index.d.ts`。

### 6.1 为什么不单开运行时

Park 最早是独立容器（`parkrt`），后来被推翻并进 drpy，只剩 `park:` 前缀。
再开一个 `hgxrt` 等于把踩过的坑重走一遍：宿主原语（同步 fetch / DOM / 哈希与
对称加密）要再实现一遍，发布面还要多一条「下载 / 校验 / 启停 / 端口探测」。
所以 HGhubX 作为 drpy 的第三个引擎接入，和 Park 同构。

`hgx:` 前缀不与 `hpp:` 混用——`HPP` 在本仓库已指 Hentai-Park 插件。

### 6.2 包与清单

| 项 | 约束 |
|---|---|
| 形态 | `{schemaVersion:1, manifest:{…}, code:"…"}`，**一个包 = 一个源** |
| `manifest.id` | 反向域名式，稳定；站点 `api` 就是 `hgx:<id>` |
| `manifest.apiVersion` | 字符串 `"1"`，与 `schemaVersion` 分开校验 |
| `manifest.version` | semver，用于同 id 覆盖判断 |
| `runtime` | 目前只有 `{kind:"quickjs", entry:"inline"}`（这里指包内代码形态，不是端上引擎） |
| `code` | 内联源码，≤2 MiB |
| `network` | `origins` / `mediaOrigins` / `publishOrigins`；`mode:"browser"` 为浏览器取页 |
| `capabilities` | 声明式能力位，宿主可据此提前判「不支持」 |
| 签名 | 可选 Ed25519 自签；v1 不验签，只记 `keyId` |

**导入**：配置顶层 `hgxSources`（与 `parkSources` 平级）指向 `{base}/hgx-sources`；
`ApiServer.syncHgxSources()` 读 `index.json`，逐个下载到 `{dataDir}/hgx-sources/`，
校验 `schemaVersion/apiVersion/id/code` 后落盘，失败只跳过该包。
同 id 比 `version`，高版本覆盖。站点记录 `{"key":显示名,"api":"hgx:<id>"}`。

### 6.3 宿主接口

| 接口 | 语义 | 实现 |
|---|---|---|
| `host.info` | 包元信息、版本、运行模式 | 由 manifest 生成 |
| `host.fetch(url, opts)` | **同步** HTTP；可带 cookie、重定向、base64 | `sync-http` + 白名单 |
| `host.browserFetch` | 隔离 WebView 取页 | v1 **不实现**，导入期静态扫描标不支持 |
| `host.htmlQuery` | CSS 选择器查询，返回受限节点 | `linkedom` + 上限裁剪 |
| `host.crypto` | sha256 / randomBytes / base64 / AES-GCM / HMAC / ECDH | Node `crypto` |
| `host.storage` | 每源 KV，64 键 / 单值 32 KiB | `{dataDir}/hgx-state/<id>.json` + 配额 |
| `host.auth` | 登录态存取 | v1 不实现（无账号 UI） |

### 6.4 限额

| 项 | 值 | 宿主怎么做 |
|---|---|---|
| 单次调用 | 7s（`HGXRT_TIMEOUT_MS`；init 最多 6s） | `vm` 同步段超时 + 可读错误 |
| 单请求 fetch | 6s（`FETCH_TIMEOUT_MAX`） | 同步 HTTP 阻塞在 C 层，只能先于动作超时 |
| 包代码 | 2 MiB（`MAX_CODE_BYTES`） | 导入期校验，超限拒绝 |
| fetch 响应 | 2 MiB（`MAX_RESPONSE_BYTES`） | 超限报错，不静默截断 |
| HTML 查询 | 200 节点 / 单节点文本 8 KiB | 超出裁剪 |
| 存储 | 64 键 / 单值 32 KiB | 写入前校验，原子 rename |

### 6.5 与 CatVod 的三处语义差

1. **分类是静态的**：HGhubX 的分类来自 `manifest.capabilities.catalog.channels`，
   CatVod 来自 `home` 响应里的 `class[]`。引擎把 channels 生成 `class[]`；
   没有 channels 时退化成一个「最新」。
2. **详情不含播放地址**：`detail()` 只给 `episodes:[{ep_num,title,…}]`，
   地址要 `playback({id, ep})` 现取；CatVod 要求 `detail` 一次给全 `vod_play_url`。
3. **ID 是数字、分页是对象**：`pagination:{page,pages,size,total}`，
   CatVod 是 `{page,pagecount,limit,total,list}`、字符串 ID。

字段映射（`SourceVideoCard` → `vod_*`）：`id`→`vod_id`（`String()`）、`title`→`vod_name`、
`cover`→`vod_pic`、`tags[]`→`vod_class`/`vod_tag`、`score`→`vod_score`、
`episode_count`/`is_finished`→`vod_remarks`、`description`→`vod_content`。

### 6.6 播放地址的懒解析

前端 `PlayView.needsParse()` 的判据是 `parse===1 || url 不是 http`，
所以**占位地址必须是 http(s)**，否则会被误送去 `/api/parse`：

- `detail` 里每集写成 `第N集$https://hgx.invalid/<packId>/<videoId>/<ep>`；
  `.invalid` 是保留 TLD，永远解析不到，保证不会被真播。
- `play` 收到 `id` 后解析 path：`packId` 必须等于本站 `api` 的 id（防跨包），
  再调 `playback({id:videoId, ep})` 返回真实地址。
- `playCache` 以 `<packId>|<videoId>|<ep>` 为键，TTL 90s（低于常见 HLS 令牌 2 分钟）。
- 详情页**不预取**全部集地址：12 集就是 12 次上游请求，会把详情页拖到十几秒。

### 6.7 与设计稿的偏差（实测驱动，别再按设计稿改回去）

1. **动作超时 7s，不是 12s**。后端 `SCRIPT_RUNTIME_TIMEOUT_MS = 8s`，引擎必须先超时
   才能回可读原因。
2. **重定向终点不要求落在 `network.origins`**。实测某短剧站把旧域 301 到新域，
   按「每跳白名单」整包不可用；现在起点严格（origins + https），终点只要求
   https / 非私网 / 无凭据。但 301 到根路径会丢 query，`search/detail` 仍会坏，
   必须由源包更新 `BASE`——引擎不能替它猜域名。
3. **不自动调用 `init()`**。每次动作新建上下文，`init()` 里写 `this` 的状态跨调用不存在；
   需要跨调用状态的包必须走 `host.storage`。
4. **没有独立 worker 池**。`host.fetch` 是同步的，`vm.runInContext` 的 timeout
   在同步段有效；异步包才需要 worker 看门狗，等上游出现再加。
5. **`vm` 不是安全沙箱**。语法上看不到 `require/process/Buffer`，但仍能通过宿主对象
   的构造器摸回宿主 realm。v1 的信任前提是「源包可信度 = 源镜像可信度」（不验签），
   不可信包需要子进程隔离，单独立项。

### 6.8 错误、健康与安全边界

- 源脚本抛错 → `{"code":-1,"msg":"<可读原因>"}`；`HealthRoutes.classify()` 把
  「接口不支持 / 浏览器取页」归到 `unsupported`，不累计源站失败。
- 导入期静态扫描：`network.mode === "browser"` 或源码含 `browserFetch` →
  站点标记「需要浏览器取页，当前不可用」，宁可提前说清楚，不要每次调用超时。
- 慢源沿用宿主的 `markScriptSiteSlow()`（撞满 5s 快超时才降档）；引擎自己的 7s
  动作超时会先回可读错误，两者的用途不同。
- **白名单**：fetch 起点只允许 `manifest.network.origins` 中的 https 源。
- **不验签**：v1 只记录 `keyId`，包的可信度等于源镜像的可信度。
- **存储隔离**：一个包一个 JSON，路径由 `manifest.id` 白名单字符校验后拼接，防目录穿越。

### 6.9 测试

- `server/drpy/tests/hgx.test.mjs`：离线金标，覆盖五个动作、字段映射、占位 URL、
  playCache、storage 持久化与错误面；`tests/fixtures/hgx/` 提供虚构包。
- 真实包验证：把用户提供的包放进 `tests/fixtures/hgx-real/`（不入库），
  测试只断言 **manifest 校验通过**，不依赖网络。
- 端到端：`dev-serve` 起临时实例，导入带 `hgxSources` 的配置，
  逐条打 `/api/<site>/home|search|detail|play`。

---

## 七、JS 源可用的宿主全局

兼容层只有一份：`server/drpy/lib/compat.js`（方言归一：vbox/Fongmi 短名
`home/category/detail/search/play/proxy` → CatVod `*Content`；12 个常用全局的
名字/别名/参数处理；`req` 的 String 包装与 `buffer` 语义）。

| 全局 | drpy（Node） | 说明 |
|---|---|---|
| `req` / `joinUrl` / `getProxy` / `CryptoJS` | ✅ | `CryptoJS` 由 crypto-js 挂成全局 |
| `pdfh` / `pdfa` / `pd` | ✅ | cheerio / linkedom 查询 |
| `md5` | ✅ | |
| `md5X` / `aesX` / `rsaX` / `desX` | ✅ | `desX` 只做 3DES，与 Fongmi 一致 |
| `req` 取二进制（`buffer`） | ✅ | `buffer=1` Uint8Array / `3` ArrayBuffer |

**Java 里不再写任何 JS 逻辑**：同一套判据在宿主与运行时各写一遍必然漂移。

---

## 八、缺口清单

> 按当前桌面基线列；「暂缓」= 遇到真实源再补，不预先造实现。

| 编号 | 缺口 | 证据 | 处理 |
|---|---|---|---|
| G1 | CatVod 多文件 ESM（`import './lib/…'`） | 相对路径多文件已支持（含远程 URL、命名导出，2026-12-20）；绝对 http import 仍受 `DRPY_ALLOW_REMOTE` 管控。**drpy2.min.js 站点已由 drpy3 的 load2x 绕过**（§3.1） | 已支持，保留绝对 import 的安全闸 |
| G2 | XPath / XPathMac / XYQHiker 家族 | jar 缺类 | 暂缓（当前源包 0 命中） |
| G3 | XBPQ 未启用 / 未实测 | jar 有 `csp_XBPQ`，配置 0 启用 | 暂缓（遇到启用 XBPQ 的配置再实测） |
| G4 | GM userscript（WebView + jQuery） | 无驱动层 | 不做 |
| G5 | 按源媒体处理（封面 AES-CBC、HLS PNG chunk） | 只有通用图片代理 | 随源补 |
| G6 | 账号 / 评论 / 榜单 / 图文类方法 | 前端无对应入口 | 不做 |

---

## 九、代码锚点

- 分派与导入：`ApiServer.java` 的 `call()` / `callInner()` / `isScriptApi()` /
  `callScriptRuntime()` / `syncParkSources()` / `syncHgxSources()` /
  `parkRuntimeAddr()` / `hgxRuntimeAddr()` / `pyRuntimeAddr()`。
- drpy 侧：`server/drpy/server.js` 的 `park:` / `hgx:` 分支，`worker.js`、`host.js`、
  `drpy3-engine.js`（drpy2 规则分流）、`lib/drpy3/`（MIT 引擎产物）、
  `park-engine.js`、`park-host.js`、`hgx-engine.js`、`hgx-host.js`、`sync-http.js`。
- 打包：`deploy/payloads/{drpy,park}.json`（文件集契约）、
  `deploy/scripts/build-plugins-linux.sh`（按 `deploy/units.json` 构建）、
  `server/build-release-linux.sh`（zip + `packages.json`）。
- 健康分类：`server/host/src/shared/routes/HealthRoutes.java` 的 `classify()`。
- 前端契约：`PlayView.needsParse()`、`api/playExtras.ts`。
