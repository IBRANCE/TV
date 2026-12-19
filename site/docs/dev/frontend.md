# Linux 桌面版前端手册

> 范围：`client/apps/web/src`，211 个 `.vue`/`.ts`（72 vue + 139 ts，含 `.d.ts`）、83,164 行
> （2026-12-19 复核）；测试在 `client/apps/web/tests`（212 个 `*.test.ts`）。
> 当前唯一交付形态是 **Tauri 2 桌面壳内嵌这同一份 Web 前端**；浏览器只是开发与验收态。
> 端身份只有 `web` / `tauri`，形态只有 `narrow` / `compact` / `desktop`（见
> [端与尺寸适配](./device-adaptive.md)）。
> 本文只写**当前状态与改动约束**：为什么这样做、动了会坏在哪、阈值是多少。
> 端点与字段见 [API 契约](./api-contract.md)，播放/转码策略见 [播放与转码](./playback.md)，
> 弹幕源与调度见 [弹幕](./danmaku.md)，AI 面板与意图编排见 [AI 助手](./ai-assistant.md)。

---

## 第零章 铁律（改之前必读）

### 0.1 不可回退的决策

| # | 决策 | 为什么 / 证据 |
|---|---|---|
| **R1** | 弹幕用 **Canvas + 文字位图缓存**，不用 DOM | 每条一个 DOM 节点 + `transform`，上百条同时在场时每帧要写上百次 style，卡成幻灯片；Canvas 每帧只重绘一次位图。`danmaku.ts` 头部注释 |
| **R2** | 弹幕位置**完全由视频时间现算**，不用 CSS 动画 | 暂停、倍速、拖动自动同步，不会出现"先飞一段"的错位。`danmaku.ts` 的 `sync()` |
| **R3** | **DPR 上限 1.5** | 画布每帧全量重绘文字，DPR=2 时像素量是 1 倍屏的 4 倍，实测掉到 45fps 以下。`danmaku.ts` 的 `resize()` |
| **R4** | 用**原生 fetch**，不用 ofetch | ofetch 在 Tauri 协议下访问 `location[0]` 抛 `Cannot read properties of undefined`。依赖仍在 `package.json`，源码无引用。`api/index.ts` 的 `request()` |
| **R5** | 倍速用自研 `RateSelect.vue`，不用原生 `<select>` | 原生下拉由浏览器绘制、**永远向下弹**，底部控制栏会被裁掉。`RateSelect.vue` 头部注释 |
| **R6** | **选项型设置用 `TileSelect.vue`（磁贴外形 + 弹层）；布尔开关用 `ToggleSwitch.vue`** | 选项多时"点一下切下一个"太繁琐；布尔开关统一成一个 `role=switch` 按钮，避免拨动开关/勾选框多种视觉。`SettingsView.vue` 的 WebDAV「启用」即后者 |
| **R7** | 路由用 **hash 模式** | 打包后加载的是本地页面，history 模式在非 HTTP 环境会 404。`router/index.ts` |
| **R8** | **不手动 `encodeURIComponent`** | vue-router 自己会编码，手动会变 `%253A` 双重编码；读取端用 `safeDecode()` 兜底。`PlayView.vue` |
| **R9** | 菜单类 **Teleport 不配 Vue `<Transition>`** | 过渡类不会被移除，菜单停在 `opacity:0`。改用 `@keyframes` + 非 scoped style。`TileSelect.vue` |
| **R10** | 判断桌面端用 `'__TAURI_INTERNALS__' in window \|\| '__TAURI__' in window`（`compat/shell.ts` 的 `isTauriRuntime()`） | Linux 桌面壳的页面是 `tauri://localhost` 自定义协议，按 protocol 判会漏；`__TAURI__` 是旧版 Tauri 的兜底 |
| **R11** | **WebDAV 必须走后端代理** | 浏览器直连被 CORS 挡；MKCOL/PUT 预检多数服务器不支持。`sync.ts` 打 `/api/webdav` |
| **R12** | **控件要么有真实行为，要么删掉** | 留开关却没逻辑读取会被一眼看穿。门禁 `tests/settings-controls-consistency.test.ts` |
| **R13** | 历史合并时**空字符串不能覆盖已有展示字段** | `{...prev, ...next}` 会让后一次的空 `vod_pic` 抹掉已存封面，表现为"播一次空一次"。`history.ts` 的 `mergeInto()` |
| **R14** | 窄视口**只加 `max-sm:` / `@media(max-width:639px)`**，不改写桌面默认值 | 桌面是主形态；用 `sm:` 反向覆盖会把宽屏默认值一起改掉。窄屏样式集中在 `tokens.css` 末尾 |

### 0.2 三条工程约束

1. **不擅自打包桌面安装包**。日常验证一律走 Web（`pnpm --filter @tv/web dev`）。
   打 deb 走 `client/apps/desktop/build-linux.sh`，等维护者开口。
2. **不常驻 9979**。需要后端时临时启动，验完即停。
3. **不臆造后端能力**。后端 `/api/health` 的 `capabilities` 上报
   danmakuExternal/danmaku/search/proxy/webdav/dns/state/parse（`server/host/src/shared/ApiServer.java`
   的 `healthJson()`，grep `caps.put`），前端目前只对 `state` 做了协商
   （`api/index.ts` 的 `hasStateCapability()`，对应 `/api/state/*`），其余能力尚未接入协商层。

---

## 第一章 代码地图

### 1.1 目录与文件

```
src/
├── api/          21 个模块：index（请求封装 + 端点函数）、backendProfile、browserSniff、
│                 changelog、gitAccel、health、library、liveMerge、logs、mpv、
│                 nativeBridge、networkRetry、playExtras、playerEvents、pluginSource、
│                 podcast、privacy、remux、searchRank、sourceProbe、types
│                 （searchAffinity / githubToken 已下沉 stores/）
├── ai/           意图解析、编排、工具、摘要、诊断、桥接、斜杠命令
├── components/   54 个 .vue：settings 15、common 19、play 8、layout 5、player 4、
│                 library 2、ai 1
├── composables/  11 个通用钩子（useCardCols、useReturnRestore、useWindowDrag、
│                 useConfirm、useOverlayHost、useReducedMotion、useBackendRecovery …）
│                 + play/ 14 个播放域模块
├── stores/       22 个
├── views/        17 个路由视图
├── styles/       tokens.css（主题与断点的唯一运行时真源）
├── utils/        下集预取、弹幕候选标题清洗、历史分组、互斥播放、二维码、电源动作等
└── tests/        测试与 src/ 平级：client/apps/web/tests，212 个 *.test.ts
                  （tests/ 根 203 + tests/views/ 9，另有 3 个辅助文件）
```

**先认这几个大文件**（行数会漂，改前用 `wc -l` 复核）：

| 文件 | 约行数 | 职责 |
|---|---|---|
| `views/SettingsView.vue` | 1,082 | 设置页骨架，15 个导航项（分区在 `components/settings/`） |
| `components/player/VideoPlayer.vue` | 11,770 | 播放器核心：hls、看门狗、字幕、跳过、进度、电源定时 |
| `views/PlayView.vue` | 2,525 | 页面骨架：取地址/换线/转码/投屏的编排（策略在 `composables/play/`） |
| `views/LiveView.vue` | 3,839 | 直播，自带独立的最小 hls.js 播放器 |
| `api/index.ts` | 2,887 | `request()` 封装 + 大量端点函数 |
| `views/LibraryView.vue` | 1,795 | 本地 / NAS 片库 |
| `components/player/danmaku.ts` | 1,527 | 弹幕解析与 Canvas 渲染 |
| `stores/prefs.ts` | 972 | 近 50 个设置字段 |

`stores` 一览：`app`（站点与当前源）、`prefs`（**单一 `tv.prefs` JSON**，不是按语义分键）、
`history`、`favorites`、`favUpdates`、`sync`、`autoCache`、`theme`、`wallpapers`、
`watchStats`、`searchHistory`、`searchAffinity`、`skipMarks`、`linePref`、`lineHealth`、
`liveHealth`、`liveObserve`、`dmOffset`、`aiChat`、`githubToken`。

### 1.2 路由表

| 路径 | 视图 | 说明 |
|---|---|---|
| `/` | `HomeView` | 首屏 3 行；触底 900px 预加载（`HomeView.vue` 的 `PRELOAD_PX`） |
| `/category/:site` | `CategoryView` | 分页 + 筛选；页数硬上限 50（`CategoryView.vue` 的 `MAX_PAGE`） |
| `/detail/:site/:id` | `DetailView` | 多线路 + 剧集网格 + 收藏 + 缓存整季 |
| `/play/:site` | `PlayView` | query：`flag/id/name/ep/vod/list`；片库直链另有 `direct/library/file` |
| `/ext-play` | `ExternalPlayView` | 投屏接收页：别人把会话投到本机时由它播放（保留弹幕） |
| `/search` | `SearchView` | 聚合结果 + 按源筛选 + 最近搜索 |
| `/me` | `MeView` | 「我的」一级入口：历史 + 收藏内嵌，分区写进 `?tab=` |
| `/history` | `HistoryView` | 历史 + 观看统计 |
| `/live` | `LiveView` | 直播（分组 + 频道格 + hls.js） |
| `/podcast` | `PodcastView` | 播客资料库：RSS 订阅、单集列表、常驻播放器（`App.vue` 内，切页不中断）；订阅与进度存 localStorage，Feed 走 `/api/podcast/feed` |
| `/library` | `LibraryView` | 本地 / NAS 片库（根层级带「我的缓存」）；添加/编辑是页内弹框 `LibraryAddDialog`，不占路由 |
| `/offline` | `OfflineView` | 薄壳，挂载后 `router.replace` 到 `/library?tab=cache`，兼容旧深链 |
| `/favorites` | `FavoritesView` | 收藏 |
| `/settings` | `SettingsView` | `NAV_ITEMS` 共 15 项，按壳过滤；桌面壳 15 项全显示、纯 Web 13 项 |
| `/ai` | `AiView` | AI 独立页（复用 `AiPanel` 的 inline 模式） |
| `/logs` | `LogsView` | 运行日志；入口在设置页「维护」 |
| `/diagnostics` | `DiagnosticsView` | 诊断中心：链路 / 指标 / 体检 / 诊断包 |

另有两条重定向：`/home` → `/`、`/library/add` → `/library`；未知路径一律回首页
（`router/index.ts`，避免自动化脚本/旧书签打开空白页）。

深链必须写 `/#/xxx`。`scrollBehavior` 只在 `savedPosition` 存在时恢复，其余一律回顶；
页面内部的滚动容器由 `useReturnRestore` 单独记忆（见 `router/index.ts` 注释）。

### 1.3 后端地址解析

`api/index.ts` 的 `resolveBase()` 是唯一入口，优先级：

1. **桌面壳**：设置页保存的 `tv.api`（必须同时有 `tv.api.scope = 'desktop'`）→
   Tauri `boot_info` 返回的插件端口（`desktopBase`）。
2. **浏览器**：带 scope 的 `tv.api` → `VITE_API_BASE` → 同源（取当前文档目录前缀，
   兼容子路径部署）。

两条桌面端细节不能丢：

- **回环地址以插件协商为准**：手填 `127.0.0.1:9979` 而后端因端口占用顺延到 9980 时，
  继续优先手填值会把"已启动"误判成"未连接"（`resolveBase()` 的 `isLoopbackUrl` 分支）。
- **裸 `tv.api` 不可信**：开发期在浏览器写过的地址会被桌面 WebView 复用，
  必须靠 `tv.api.scope` 区分来源（`setRuntimeBase()` 同时写值与会话标记）。

开发态：`pnpm --filter @tv/web dev` 起 5173，`/api` 代理到 `http://127.0.0.1:9979`，
可用 `VITE_API_TARGET` 覆盖（`vite.config.ts`）。**旧后端仍在跑时，代理会静默连错版本**——
靠 `/api/health` 的 `version` 比对才能发现。

版本号显示读 `client/package.json`；不要写死"当前最新版"。

---

## 第二章 关键实现细节

### 2.1 播放页的失败兜底

`PlayView.load()` 的顺序是**固定的**，每一跳都有明确判据：

1. **片库直链**：query 里有 `direct` 就直接交给播放器，不走 spider。
2. **离线缓存优先**：后端 `state=done` 且给出 playlist 就播本地清单，不打源站。
   判据必须是 `done`——下载中的片子播到断点会停，看起来像"坏了"。
3. **下集预取**：命中 `takePlayPrefetch()` 省一次 `fetchPlay`（实测 0.4–1.9 秒），
   未命中照常请求，预取只加速、不影响正确性。
4. **`needsParse()`**：显式 `parse===1`，或返回的 url 不是 http(s)（加密串）都算需要解析。
   解析成功后**必须连 `header` 一起替换**——jx 接口给的 Referer 通常是播放必需的那个。
5. **取不到地址 / 抛异常 / 解析失败 → 自动换线**：记入 sessionStorage 的失败线路表，
   取 `nextLineCandidate`（未试过、且不是当前线路）。三条路径同一条规则。
6. **播放中失败**：只有 `media` / `src` / `fake` 三类走转码（`playError.ts` 的
   `shouldTranscode`）；网络、超时、4xx 换线才有用。片库播放没有"线路"概念，
   按 `lib + path` 让后端自己读文件转码。

改这里之前必须知道的四条：

- **先 `ensurePlaylist()` 再 `load()`**。换线依赖 `lines`，线路表还空着时
  失败就只能停在错误页——AppGet 首线路空 url、Jianpian 首线路 SSL 失败都踩过。
- **换集要清空失败线路记录**（`FAILED_KEY`）。这份记录是 sessionStorage、跨集不清；
  不清的后果是第 1 集试遍全片线路，第 2 集自动换源直接失效。
- **两级错误**：`playError` 是播放器/源站的原始原因，`hopError` 是我们这一跳
  （转码、代理）的原因。转码失败不能覆盖播放器给的原因，否则用户看到
  "找不到 ffmpeg"而真实原因只是一次网络抖动。
- **手动换线路要清 `FAILED_KEY`**，自动换线不清（`switchLine` 的 `auto` 参数）。

### 2.2 播放器（VideoPlayer.vue）

**hls.js 配置**（`playbackPolicy.ts` 按设备内存/壳分三档）：

| 档 | `maxBufferLength` / `maxMaxBufferLength` | `maxBufferSize` | `backBufferLength` |
|---|---|---|---|
| 低内存（≤2GB） | 60 / 120 | 48MB | 30s |
| ≤4GB | 90 / 150 | 64MB | 30s |
| 桌面高内存 | 120 / 180 | 80MB | 30s |

hls.js 实际上限是 `min(max(8×maxBufferSize/码率, maxBufferLength), maxMaxBufferLength)`；
不做全片预缓冲（会把 MediaSource 撑爆）。旧版的 `*LoadingMaxRetry` /
`*LoadingRetryDelay`（清单 / 档位 / 分片）已无代码读取，改用 `fragLoadPolicy` /
`manifestLoadPolicy` / `playlistLoadPolicy`（分片首字节 15s、清单错误重试 3 次、
分片错误重试 6 次，见 `VideoPlayer.vue`）。
`MAX_RECOVER_ATTEMPTS` 3：`startLoad()` / `recoverMediaError()` 必须计次，否则持续 5xx 会无限重连。

**错误分档**（判据在 `playError.ts`，转码决策见 [播放与转码](./playback.md)）：
`media / network / timeout / stall / http / fake / src / unknown`。
4xx 且非 403 直接判死，不重试——"清单 200 + 分片全 404"原本要白等 20 秒；
403 例外，换一轮有机会带上新 header。

**起播看门狗**：起播预算 20s，`MANIFEST_PARSED` 后放宽到 35s，总上限 45s；
有分片进来则把"假死"窗口续 12s。清单能开、分片全失败（`duration` 有值但
`readyState` 一直是 0）也归到这里。

**跳过片头/片尾**：

- 优先级：手动标记（`skipMarks`，按 `site+vod_id`）> 源站 `skips` > 设置页全局秒数。
  片尾三种来源口径不同（绝对秒 / 距结尾秒），统一换算成 `outroAt` 再比较。
- `skipCountdown === 0` 表示点了直接跳；`>0` 时提示条转圈，暂停时停表、恢复重新计时。
- **跳片尾先 seek 到 `duration-1`，再立即发 `ended`**：这次 seek 只为让画面和进度条停在末尾；
  紧接着 `endedSent = true` 并 `emit('ended')`，**不等待自然 `ended`**。约 1 秒后自然触发的那次
  由 `endedSent` 吞掉，否则会连跳两集。最后一个分片与 `duration` 有几十毫秒偏差时，
  指望"再等 1 秒自然结束"经常等不到。
- 中插广告段默认不跳（`prefs.skipMiddle`）：区间标错会吞剧情，必须用户显式打开。

**外挂字幕**：只取第一份**能渲染**的（vtt 原样、srt/ass 转 VTT），图形字幕直接跳过。
VTT 用 `blob:` URL 喂 `<track>`，**不要**把代理地址直接当 `src`——跨源 track 要求
`<video crossorigin>`，一旦打开，所有分片/密钥/Range 都会变 CORS 模式，少一个头整片播不了。

#### 2.2.1 播放结果字段：单位是毫秒

`PlayResult` 的 `skips` / `subs` / `position` / `qualities` 由后端 `normalizePlay`
原样透传，**单位是毫秒**（CatVod 契约，`api/types.ts` 的 `PlayResult` 有注释）。

换算成秒**只在 `api/playExtras.ts` 做一次**：

| 函数 | 输入 | 输出 |
|---|---|---|
| `skipWindowFrom()` | `skips` | `openingEnd` / `endingStart` / `middles`（绝对秒） |
| `startAtFrom()` | `position` | 起播秒数 |
| `subTracksFrom()` | `subs` | 可渲染的字幕轨道 |

组件里不要再各除一次 1000——两处各算一次是这类字段最容易出错的地方。
`parse` 的判定在 `PlayView.needsParse()`：`parse===1` 或 url 不是 http 时先调
`POST /api/parse`，失败按线路级失败处理（会走自动换线）。

### 2.3 弹幕引擎（不要改的部分）

| 项 | 值 | 位置 |
|---|---|---|
| 在场上限 | `MAX_ACTIVE = 120`，超出丢弃新弹幕 | `danmaku.ts` |
| 位图缓存上限 | 600 条，另有 6M 像素预算 | `danmaku.ts` 的 `SPRITE_CACHE_MAX` / `SPRITE_PIXEL_BUDGET` |
| 缓存键 | `${fontSize}\|${color}\|${text}` | `makeSprite()` |
| sprite 宽度 | 必须含左右 padding，否则 `drawImage` 拉伸文字 | — |
| DPR | `Math.min(1.5, devicePixelRatio)` | `resize()` |
| 位置 | `x = W - p * (W + width)`，`p = (time - born) / dur` | `sync()` |
| 跳转判定 | 首次 / 后退 >0.75s / 前进 >1.5s；跳转只补最近 3 秒 | `sync()` |
| rAF 插值 | 最后权威时间 + 真实流逝 × rate，最多超前 0.4s | `sync()` 注释 |
| jsdom 降级 | `getContext('2d') || nullCtx()` | 让单测能跑 |

`0.75 > 0.4` 不是随手取的：缓冲恢复时第一个 `sync` 的 `time` 比插值前的位置
最多小 0.4，阈值必须大于它，否则每次缓冲恢复都被误判成 seek、弹幕被清空。
测试查 `debugActive()` 而不是 DOM 节点。改完跑 `npx vitest run`。

### 2.4 设置页（SettingsView.vue）

`NAV_ITEMS` 定义 **15 个导航项**，按壳过滤：

- 通用：连接、搜索与源、网盘账号、直播源、播放、弹幕、外观、存储、WebDAV、AI、
  网络与加速、维护、关于
- `desktopOnly`：本机插件、桌面端行为（浏览器开发态隐藏，桌面壳 15 项全显示）

**分区顺序不是装饰**：`NAV_ITEMS` 的顺序必须与模板 `<section data-sec>` 顺序一致，
`label` 与 `<h2 class="set-title">` 一字不差。`onScrollSpy()` 按表顺序判断高亮，
错了会"滚到 A 区亮 B 区"。门禁 `tests/settings-nav-sync.test.ts`。

设置页**禁用原生 `<select>`**（深色主题下弹白底，高度圆角也与磁贴不一致），
统一 `TileSelect`；归属已定的控件不许挪（缓存三档/搜索参数在「搜索与源」、
DNS 在「维护」、列数在「外观」、历史条数在「存储」、本地弹幕在「弹幕」）。
门禁 `tests/settings-controls-consistency.test.ts`。

### 2.5 代理与图片

- **封面统一走 `PosterImage.vue`**，默认 `proxied = true`，即所有 `vod_pic` 都经
  `/api/proxy/image`。源站把 `@Referer=...@User-Agent=...` 挂在 URL 后缀，后端负责解析。
  组件自己处理加载中/失败占位，不要在页面里裸写 `<img :src="vod_pic">`。
- **视频统一走 `proxyStream(url, header)`**：`Referer`/`User-Agent` 拆成独立参数，
  其余鉴权头（Cookie、Origin、自定义 token）序列化进 `headers`，后端按白名单过滤。
  只转 Referer/UA 会让"原生能播、Web 永久 403"。
- 前端**不拼 m3u8 相对地址**、不改写分片，后端已经处理。

### 2.6 桌面壳（Tauri）

窗口装饰全部由前端自绘（`tauri.conf.json` 里 `decorations:false` / `shadow:false`）：

- `WindowControls.vue`：左上角红黄绿（红=关闭，走既有 `CloseRequested` → 托盘/退出；
  黄=最小化；绿=最大化/还原），只在 Tauri 壳挂载。
- `useWindowDrag.ts`：自绘标题栏拖动 + 双击最大化。**不要改回 `data-tauri-drag-region`**：
  `core:window:allow-start-dragging` 没授，实测拖不动（2026-11-18）。
- `ResizeHandles.vue`：8 向缩放手柄（边 1.5px、角 3px）。`decorations:false` 会同时去掉
  原生缩放边框，不放手柄窗口就调不了大小。
- `DesktopTopChrome.vue`：播放/直播页不渲染 `AppHeader`，用顶部 1.5px 拖拽条 +
  右上角 hover 才浮出的红黄绿（放右侧是为了避开播放器左上角的返回键）。

**快捷键**（`App.vue`，只在 Tauri 壳生效）：Ctrl/Cmd+F 去搜索页（输入框内不拦；
浏览器开发态这是页内查找，不能劫）、F11 窗口全屏、Ctrl/Cmd+0 缩放复位、
Esc 返回上一页（输入框 / 弹框 / 播放或直播页 / 首页不处理）。

**关闭到托盘**：`lib.rs` 的 `CloseRequested` + `tray.rs`，开关由设置页经
`desktop_set_close_to_tray` 递进来。**窗口状态记忆**只存 SIZE / POSITION / MAXIMIZED——
不能含 `VISIBLE`（关闭=隐藏，退出时窗口是 hidden，下次启动会看不见窗口），
也不存 FULLSCREEN / DECORATIONS。

> 代码里仍有 Windows 专属的无边框/圆角分支（`apply_undecorated_frame` 等，`#[cfg(windows)]`），
> 这是历史兼容残留，Linux 构建不会执行，不要据此写 Windows 行为。

### 2.7 后端连接状态与离线界面

「连不上后端」不是一个布尔状态：同一个失败在桌面插件托管、同源浏览器、手填远端里
修法完全不同。前端把判定收敛为 `provider × phase`，**界面只保留一个错误出口**。

**状态**

- `phase`：`boot` / `starting` / `online` / `degraded` / `offline`
- `provider`（`utils/backendProfile.ts` 的 `resolveBackendProvider()`）：
  - 官方两种：`desktop-plugin`（Tauri 插件托管）、`same-origin`（浏览器开发态）
  - 手填远端：`remote`

| 环境 | provider | 谁能恢复 | 前端允许的自动动作 |
|---|---|---|---|
| 桌面壳（插件托管） | `desktop-plugin` | Rust 插件管理器 / 用户 | 只刷新端口与安装态，**不自动 start/stop** |
| 浏览器（同源） | `same-origin` | 后端进程 / 用户 | 只 probe，通了再 boot |
| 手填远端地址 | `remote` | 用户 / 远端 | 只 probe，**绝不切回本机** |

**四条硬规则**

1. `probeBackend()` 走 `GET /api/_hb` 且**校验响应体 === `ok`**；不能只看 `res.ok`
   （SPA 兜底返回 200 HTML、反向代理登录页都会假阳性）。
2. 周期重试用 `boot({ silent: true })`：**不清 `error/phase`**，否则离线卡每 5 秒闪一次。
3. 恢复成功后派发 `tv:backend-online`，HomeView 自己重拉 `/home`（不能只 watch
   `store.current`，掉线期间它没变）。
4. **在线也低频探活**：默认 30 秒；收到 `tv:net-unhealthy` 立刻探一次。
   否则后端运行中悄悄死掉时页面会一直显示旧内容。

离线时首页只渲染 `BackendOfflineCard`：横幅与之互斥；HomeView 不再渲染自己的
EmptyState，续播 hero 也不显示。

代码：`stores/app.ts`、`composables/useBackendRecovery.ts`、
`utils/backendError.ts`、`components/common/BackendOfflineCard.vue`。
测试：`backend-profile` / `backend-recovery` / `backend-offline-ux` / `backend-boot-race`。

---

## 第三章 常见坑（前端专项）

### 3.1 换源后"旧片声音 + 新片画面"

三条路径同一个根因：**媒体元素没有真正停掉就被丢下了**。切集（`loading` 卸载）、
切线路（同一 `<video>` 换源）、返回重播（旧页面销毁）都会触发。

Chromium 对带 MediaSource 的元素，从文档摘掉后不一定立刻停播；`hls.destroy()`
只是解绑 MSE，已缓冲的那段会继续播到末尾。统一解法 `stopMedia()`
（`VideoPlayer.vue`），三步缺一不可：

```ts
v.muted = true            // 立刻听不到
v.pause()
v.removeAttribute('src')  // 丢弃 MSE 引用
v.load()                  // 让解码管线收尾；只摘 src 不 load 仍可能出声
```

调用点：`setupSource()` 开头、`onBeforeUnmount`。
★ 换源后要按用户偏好恢复音量，否则 `stopMedia` 的静音会把新源也弄哑。

★ `load()` 会派发一次 `durationchange`（`duration=NaN`）。`onLoaded` 必须挡掉
`Number.isNaN(v.duration)`，否则时长被清零、续播点丢失。判据只能用
duration——hls.js 的 `src` 属性始终为空、`currentSrc` 是 `blob:`，按 src 判会把
正常起播也挡掉。

### 3.2 观看时长不能用 `pos` 差值

进度心跳本来就是 5 秒一次，`pos` 差恒为 5.0~5.3；用 `delta <= 5` 当"非 seek"门禁，
几乎每条都会被丢掉，统计永远是 0。

现在播放器自己按**墙钟**累计 `watchedSec`，随 `progress` 发 `watched`：

```ts
// 三条判据缺一不可
if (!v.paused && !v.seeking && watchedTickAt) {
  const dt = (performance.now() - watchedTickAt) / 1000
  if (dt > 0 && dt < 2) watchedSec += dt   // <2s：切后台/挂起回来那段不算
}
```

父组件只做增量入账（门禁 `delta <= 90`），数值回落视为换集、基准重置。
★ 去重也要放行：源卡顿时位置长时间不动、墙钟却一直在走，必须加
`watchedAdvanced`（`watchedSec - lastSentWatched >= 1`）才能把这段送出去；
心跳条件同理（`>= 5`）。门禁 `tests/player-runtime-fixes.test.ts`。

### 3.3 历史记录：空值覆盖、顺序与补图

**① 合并**：展示字段只在非空时覆盖（`history.ts` 的 `mergeInto()`）；进度字段按
"有没有传"判断（`pos: 0` 是合法值，不能用真假判）。通用判据：`{...prev, ...next}`
只在"next 一定是更完整的新值"时才对。

**② 写历史前先补 detail**：播放页 `ensurePlaylist()` 本来就要拉 detail，
响应里的 `vod_pic`/`vod_name`/`vod_remarks` 要存下来写历史，不能只取
`vod_play_from`/`vod_play_url` 就丢。

**③ 历史页回补**：只补缺图且非 `__` 开头的假站点，**并发 3 + 间隔 260ms**
（`HistoryView.vue` 的 `POSTER_GAP`）。齐发会拖慢首屏，且同一个源站连发容易 429。
补到就写回，下次进页面不再查。

**④ 顺序**：`pushHistory` 会把命中的那条移到最前，而历史页补封面会逐条回写——
一次进页面就能把"最新在前"重排成"最旧在前"。`listHistory()` 统一按 `at` 倒序返回，
`groupByDay` 的"输入已倒序"假设才成立。

### 3.4 换肤：三个 Chromium 实测坑

`styles/tokens.css` + `stores/theme.ts` + `index.html` 首帧脚本，三处必须一致。

1. **不要用 JS 写行内 CSS 变量换肤**。Chromium 只改根元素自定义属性时，已渲染元素的
   `background-color` 不重算——变量读出来是新值，背景还是旧色（新建的克隆元素却是对的）。
   正确做法：切 `html[data-style][data-mode]`，靠选择器匹配触发样式失效。
2. **`transition` 写 `background-color`，不能写 `background` 简写**。简写会让浏览器
   持有整条 background 的过渡状态，切主题时值被吞掉（加 `!important` 也没用）。
3. **`prefers-reduced-motion: reduce` 下 CSS 动画时间轴不推进**。系统常默认打开，
   表现为 `playState=running` 但 `currentTime` 恒为 0。需要闪烁反馈时用 JS 定时切 class。
   另外 `color-mix(..., transparent)` 用在 `outline-color` 上实测解析成 alpha=0，直接给不透明色。

结构：9 套风格 × 浅/深 = **18 个变量块，每块 28 个变量**；壁纸再叠
`data-wallpaper` + `data-wp` 四档覆盖。新增主题只改 `tokens.css`（运行时唯一真源）+
`prefs.ts` 的联合类型与白名单 + `index.html` 首帧白名单；`theme.ts` 的 `THEMES` 只留
`base`/`accent`。门禁 `tests/theme-tokens.test.ts`。

### 3.5 工具链上的坑

| 坑 | 解法 |
|---|---|
| `location.hash` 里的 `#/detail/...` 被 Git Bash 当路径转换 | 用 `location.hash = '#/...'` 赋值，不要拼进命令行 |
| CDP 截图与 DOM 不一致 | 先 `getComputedStyle` 核对；不一致时承认局限，不要按截图改代码 |
| 浏览器扩展挤掉 CDP target | 独立 `--user-data-dir` + `--disable-extensions --no-first-run` |
| Tauri 图标不跟随 `web/public` | `npx tauri icon "<绝对路径>"`（相对路径报 os error 3），并更新 `bundle.icon` |

### 3.6 首页续播卡

首页首屏只放**续播**，不再放"列表第一条"（那既与网格重复、又与用户无关）。三条不可回退的判据：

1. **时间窗**：只认 24 小时内（`ep_at`）的观看；`pos > 30s` 且离结尾 `> 60s`，否则整块不渲染
2. **占位条目必须补全**：后端 `/api/state/progress` 只存 8 个字段（无片名/封面），别处看过、本机没有的片会被补成 `vod_name = vod_id`。拿到后要拉一次 detail，补名/补图并写回历史（只补元信息，进度字段别动）
3. **右栏内容位置**：集名/站点 + 年份/地区/状态放左栏一行（`hero-facts`），右栏只放简介 + 导演/主演；短屏（≤600 高）只隐藏右栏与进度文本，元数据那行永远保留

---

## 第四章 测试与验证

### 4.1 单测

```bash
cd client/apps/web && npx vitest run
```

改动弹幕、播放器、历史、设置页、AI 相关逻辑后必须全量跑；失败时以
`npx vitest run` 的具体用例为准，不要拿旧数字当"全绿"前提。

重点门禁（前端测试在 `tests/`，最后一行是仓库级分层门禁脚本）：

| 文件 | 钉住什么 |
|---|---|
| `danmaku*.test.ts`（多个） | 解析、缓存 LRU、像素预算、跳转阈值 |
| `player-*.test.ts` | 错误分类、看门狗、返回键、停播、进度 |
| `settings-nav-sync.test.ts` | `NAV_ITEMS` 与模板顺序/标题一致 |
| `settings-controls-consistency.test.ts` | 控件真实行为、分区归属 |
| `settings-section-wiring.test.ts` | 设置分区接线方向：子组件只吃共享状态模块，不得反向 import 视图 / 用 props 倒灌 |
| `play-silent-hint.test.ts` / `play-toast-bar.test.ts` | 播放页「零音频提示」与轻提示的组件 + `PlayView` 渲染点（搬移时最容易静默丢失） |
| `tests/views/*.test.ts` | 重页面挂载冒烟：挂载不抛错、分区/骨架渲染出来、`onMounted` 异步链走完 |
| `deploy/scripts/check-deps.mjs` | 分层依赖方向（含 views 同层；0 干净 / 1 违规 / 2 环境错，`verify.sh` 已含） |
| `theme-tokens.test.ts` | 每套风格浅/深两块 × 28 变量、对比度、hex 格式 |
| `ai-commands.test.ts` | 斜杠命令解析/拒绝路径；`TOOL_LABEL` 覆盖全部 `TOOL_DEFS` |

### 4.2 Web 验证

```bash
# 1. 前端（浏览器开发态）
pnpm --filter @tv/web dev

# 2. 需要后端时起一次性实例（不要常驻 9979）
#    构建与启动方式见 testing.md；验完即停

# 3. 截图（CDP，可选）
CDP_URL_FILTER="localhost:5173" node client/apps/desktop/cdp.mjs shot
```

一律 Web 场景验证，**不擅自打包桌面安装包**。打包必须等用户开口。

---

## 第五章 与后端的分工边界

| 谁做 | 什么 |
|---|---|
| **后端** | spider 调用、`parse=1`、代理（含 SSRF 防线）、m3u8 重写、封面 header 解析、状态持久化、转码 |
| **前端** | UI、播放器、弹幕渲染、换线编排、进度节流、错误分档与展示 |
| **交叉点** | 契约以 [API 契约](./api-contract.md) 为准；前端不得假设后端有未声明的能力 |

**三条禁止**：

1. 前端**不直连源站**（CORS + 防盗链）。
2. 前端**不解析 m3u8**（后端已重写，前端只喂给 hls.js）。
3. 前端**不探测"哪个源能播"**（后端健康状态机负责，见 `api/health.ts` 注释）。
