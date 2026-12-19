# 投屏

> 改投屏先读两节：**§三 URL 可达性**（坏掉的原因几乎都在这里）与 **§十 红线**。
> 引用一律按符号名 grep，不按行号找。
>
> **现状**：官方只有 Linux 桌面版，所以**发送端与接收端都来自桌面/浏览器形态** ——
> Tauri 壳内置的页面，或同一个 Web 页在浏览器里打开。投到第三方电视走 DLNA；
> 投到另一台跑着 TV 的机器走应用内会话。

## 一、两类投屏，我们只做前两类

| 类别 | 业界叫法 | 接收端要什么 | 我们 |
|---|---|---|---|
| **A. 标准协议推流** | DLNA / UPnP AVTransport | 不用装我们，任何 DLNA 电视/盒子/投影 | ✅ 发送端（默认部署要配局域网地址，见 §3.3）|
| **B. 应用内会话投屏** | App-to-App / Remote Control（Spotify Connect、Jellyfin Play On）| 对方也跑着TV（Linux 桌面或浏览器页）| ✅ 发送端 + 接收端 |
| **C. 屏幕镜像** | Miracast / AirPlay 镜像 | 协议级镜像，不认内容 | ❌ 不做 |

**A 与 B 的本质差别不是"原生 vs 应用"，而是"投一个地址"还是"投一个会话"**：

- A 类：`SetAVTransportURI(url)` → 对方自己拉流 → 只能用标准命令控制，弹幕/跳片头/换源全丢
- B 类：推 `{媒体, 进度, 元数据}` → 接收端是我们的页面 → 弹幕、跳片头、换源、续播都保留

设备列表因此分区：`kind: 'meow'`（TV设备，B 类）排前，`kind: 'dlna'`（DLNA 电视）在后。
入口是播放器**右上角**的图标；`canCastCurrent` 为假（片库直连、需解析源）时整颗入口不渲染，
不给假按钮（`VideoPlayer` 的 `canCast` prop）。

## 二、代码地图

| 层 | 位置 | 职责 |
|---|---|---|
| DLNA 协议 | `server/host/src/shared/core/Cast.java` | 手写 SSDP 发现 + SOAP AVTransport + DIDL-Lite（`discover` / `play` / `resume` / `status` / `protocols`）|
| 局域网旁路 | `server/host/src/shared/core/CastLan.java` | 选地址、一次性令牌、白名单、回环地址改写（`rewriteLoopback` / `info` / `allowed`）|
| B 类接收端 | `server/host/src/shared/core/CastReceiver.java` | SSDP 回应 + 会话 API + 进度/遥控 + IP allowlist |
| 后端路由 | `ApiServer.java` 的 `handleCast` | `GET/POST /api/cast`；`/api/cast/base`、`/api/cast/receiver`、`/receiver/pending`、`/session`、`/command`、`/progress` 在显式 `equals(path)` 表里 |
| URL 校验 | `core/UrlSafety.isSafeMediaUrl` | 允许局域网，拒绝回环/链路本地 |
| 前端 API | `client/apps/web/src/api/library.ts` | `castDiscover` / `castControl` / `castStatus` / `castProtocols` / `castSessionPlay` / `castSessionStatus` / `castSessionCommand` / `setReceiver` / `receiverPending` |
| 前端基地址 | `client/apps/web/src/api/index.ts` | `resolveBase()` / `base()` / `proxyStream()` / `castBase()` |
| 发送端 UI | `client/apps/web/src/views/PlayView.vue` | `canCastCurrent` / `openCast` / `castTo` / `pushCast` / `closeCast` / `castSession` |
| 播放器入口 | `client/apps/web/src/components/player/VideoPlayer.vue` | `canCast` prop、`cast` 事件、右上角图标 |
| 接收页 | `client/apps/web/src/views/ExternalPlayView.vue` + 路由 `/ext-play` | 接收端页面：轮询会话、跟随遥控、每 2s 回报进度 |
| 接收端轮询 | `client/apps/web/src/App.vue` | `receiverPending()` 4s 一轮，有会话就进 `/ext-play` |
| 冒烟 | `smoke/cast_smoke.py` | 开接收端 → SSDP → 建会话 → 状态 → 遥控 → 进度 → 停止 → 令牌校验 |

> **新增任何 `/api/cast/*` 子路径都要写进 `ApiServer` 的显式 `equals(path)` 路由表**，
> 否则会被 `/api/{site}/{action}` 分派当成 `site="cast"`（见 §十 红线 7）。

## 三、★ 最致命的坑：投出去的 URL 必须是"接收端可达的绝对地址"

### 3.1 数据流

```
用户点「投屏」
  → GET  /api/cast?timeout=3000        后端 SSDP 发现，返回设备列表（含 controlUrl / base）
  → 前端把 play.url 包成 proxyStream()   变成"我们后端代理地址"
  → POST /api/cast {action:'play', device, url, title}
  → 后端 CastLan.rewriteLoopback() + UrlSafety.isSafeMediaUrl()
  → SetAVTransportURI + Play
  → 接收端自己去拉 url 播放
```

**关键在最后一步**：接收端要能访问那个 URL。所以 URL 必须是：

1. **绝对地址**（带 scheme 和 host）
2. **Host 不是回环**（电视访问不到 `127.0.0.1`）
3. **与接收端同网段可达**（受 AP 隔离影响）

### 3.2 默认部署恰好违规

`proxyStream()` 产出 `${base()}/api/proxy/stream?...`，桌面壳的 `base()` 是
`http://127.0.0.1:9979`（后端由插件拉起，绑 `MEOW_BIND=127.0.0.1`）：

| 形态 | `resolveBase()` | `proxyStream` 产出 | 结果 |
|---|---|---|---|
| 桌面壳（默认）| `http://127.0.0.1:9979` | 回环 | ❌ 电视访问不到 |
| 浏览器打开 Web 页（Vite 代理 / 同源）| `''` | `/api/proxy/stream?...` | ❌ 无 host |
| 手填局域网后端（`meow.api`）| 如 `http://192.168.1.2:9979` | 局域网绝对 | ✅ |

**实测（本机活实例 9979，`POST /api/cast`）**：

| 投的 URL | 返回 |
|---|---|
| `/api/proxy/stream?...`（同源形态）| `403 {"msg":"url not allowed"}` |
| `http://127.0.0.1:9979/api/proxy/...` | `403 {"msg":"url not allowed"}` |
| `http://192.168.1.2:9979/api/proxy/...`（局域网绝对）| ✅ 过校验，进入 SOAP（假设备 → "设备没有响应 SetAVTransportURI"）|

**根因**：`UrlSafety.isSafeMediaUrl()` 明确拒绝 `isLoopbackAddress()` / `isLinkLocalAddress()`
（允许 `192.168/10.x`，因为自建采集站/NAS 是真实场景）。规则本身是正确的 SSRF 防线，
**错的是喂给它的 URL 形态**。

### 3.3 修复口径（已实施）

三件事必须一起成立，少一件仍然不通：

1. **前端**：`base()` 为空时用 `location.origin`；子路径部署时用 `new URL(base, location.origin).href`。
2. **后端改写**：`handleCast` 收到回环 URL 时调 `CastLan.rewriteLoopback(url, peer)`，
   换成本机局域网地址并附 `ct` 令牌；`peer` 取设备的 `host`，多网卡时优先同 /24 那张。
3. **监听地址**：主 API 仍绑 `127.0.0.1`（不放开配置/导入/写端点），另开
   **局域网旁路**：`GET /api/cast/base` 第一次被调用时才起监听，端口由系统分配
   （`CastLan.info()` 回 `base` / `token` / `ips`）。白名单只放
   `/api/proxy/stream`、`/api/proxy/danmaku`、`/api/transcode`、`/api/cache/`、
   `/api/cast/{session,command,progress,transfer}` 与 `/api/cast/health`，其余一律 404。

Linux 上如果开了 ufw/firewalld，需要放行这个随机端口：投屏面板底部只有一句提示，
**没有自动改防火墙**。

### 3.4 两个容易忽略的边界

1. **HTTPS 自签证书**：DLNA 电视多数不信任自签证书，投出去的 `https://...` 会直接失败。
   A 类要求 **http** 或**受信任证书**。
2. **敏感 header 泄露**：`proxyStream` 把除 `Referer` / `User-Agent` 之外的 header 塞进 URL
   query（`headers=`）。投给**第三方设备**等于把 Cookie / Authorization 交给电视和沿途日志。
   投屏专用代理应剔除敏感头，或改成短时效签名 URL。

## 四、A 类：发现层

### 4.1 SSDP 现状（`Cast.discover`）

| 项 | 现状 | 备注 |
|---|---|---|
| 搜索目标 | `MediaRenderer:1` + **`urn:meow:device:Cast:1`** | 两个 ST 各发一次；后者是TV设备（走会话 API）|
| 报文 | `M-SEARCH`，`MX: 2`，每张网卡两轮、间隔 600ms | 单轮会漏掉刚唤醒的电视 |
| 收包 | 每张 IPv4 网卡各开一个 `MulticastSocket`，300ms 超时循环到 deadline | deadline 由路由钳制在 800~8000ms，默认 2500 |
| 去重 | 按 `LOCATION`；`meow` 设备另有 `dedupeMeow()` 按 UDN 合并 | `controlUrl` 跨重启会变，UDN 不会 |
| 设备描述 | `fillDescriptions()` 并发抓（每台 4s 超时、最多 6 并发）| 设备多时不再把发现预算吃光 |
| 缓存 | 故意不缓存 | 电视刚开机时也能发现 |

### 4.2 环境坑（比协议更容易翻车）

1. **多网卡选错出口**：开发机常有虚拟机/容器网桥等一堆虚拟网卡。不绑网卡时 SSDP 只从默认
   路由出去，可能一台设备都发现不了。修法：按网卡各发一次（已实现），`CastLan.pickIp()`
   再按 peer 同 /24 选投出去的地址。
2. **AP 隔离 / 访客 WiFi**：设备之间互相不可见。表现为"发现得到但拉不到流"或"根本发现不到"。
3. **IPv4 only**：SSDP 走 IPv4 多播；纯 IPv6 局域网发现不到，属已知边界。

## 五、A 类：控制层

### 5.1 已实现的 SOAP 动作

| 动作 | 用途 | 前端是否调用 |
|---|---|---|
| `SetAVTransportURI` | 设置媒体（带 DIDL 元数据）| ✅ 投屏时 |
| `Play` | 开始播放（**必须在 Set 之后单独发**）| ✅ |
| `Pause` | 暂停 | ✅ 遥控条 |
| `Stop` | 停止 | ✅ 遥控条 |
| `Seek` | 拖进度（`REL_TIME` + `HH:MM:SS`）| ✅ 遥控条 |
| `GetTransportInfo` / `GetPositionInfo` | 读状态与位置（`Cast.status`）| ✅ 每 1.5s 轮询 |
| `ConnectionManager.GetProtocolInfo` | 设备支持的 MIME（`Cast.protocols`）| ✅ 投屏前预判 |

> 遥控条在播放页左上（`castSession` 非空时出现，文案「正在「设备名」上播放」+ 暂停/进度/停止，
> `castToggle` / `onCastSeek` / `stopCast`）。进度来自 `castPollTimer` 的 **1.5s** `status` 轮询
> （`pollCast()` 回填 `castPosition` / `castDuration`），不依赖 GENA 事件订阅。

- **暂停后继续**走 `Cast.resume()`（只发 `Play`）。带 url 重新 `SetAVTransportURI` 会让
  部分设备回到 0 重新缓冲（乐播实测）；后端 `handleCast` 按 url 是否为空分流。
- **纯音频渲染器**（小爱音箱这类）在 `castProtocols` 里没有任何 `video/*` 时直接拒绝，
  提示「这台设备只支持音频，不能投视频」；设备没实现 `GetProtocolInfo`（空列表）则放行。

### 5.2 DIDL 与 `protocolInfo`

DIDL-Lite 里 `<res protocolInfo="http-get:*:video/*:*">` 用的是**通配符**。
`SetAVTransportURI` 不带 DIDL 时部分渲染器直接拒绝；但**通配符同样可能被严格实现拒绝**。
改造时按实际 MIME 填（`application/vnd.apple.mpegurl` / `video/mp4`），并保留通配符作为兼容重试。

### 5.3 错误码要透出

`Cast.soap()` 对任何非 200 都会记录 `UPnPError.errorCode`（`LAST_ERROR`），
`play` 失败时响应带 `code`，前端 `CAST_HINT` 映射成人话。不同码处置完全不同：

| 错误码 | 含义 | 处置 |
|---|---|---|
| `701` | Transition not available（状态机不允许）| 等 300~500ms 重试一次；仍失败→"电视忙/状态不对" |
| `402` | Invalid Args（DIDL / URI 不合法）| 查 `protocolInfo` 与 URL 转义 |
| `710` / `711` | Seek 模式不支持 / 目标非法 | 不 Seek（新集从 0）；目标 clamp 到 `[0, duration)` |
| `602` | Optional Action Not Implemented | 记入设备能力，别重复尝试 |
| 超时 / 非 200 | — | "设备没有响应"，错误里带设备名 |

## 六、进度与单位

- **不需要 GENA 事件订阅**：轮询 `status` 就够（A 类 1.5s、B 类 1.5s），
  与仓库"不用 WebSocket/SSE"的取向一致。
- DLNA 的 `Seek` / `RelTime` 都是 `HH:MM:SS`（秒）；B 类会话的 `position` 也是**秒**。
- `PlayResult` 的 `skips` / `position` 是**毫秒**，换算只在 `api/playExtras.ts` 做一次
  （`skipWindowFrom()` / `startAtFrom()`）。**投屏链路上不要混用**这两个单位。

## 七、格式与转码

| 内容 | A 类能不能投 | 说明 |
|---|---|---|
| MP4 / H.264 | ✅ 基本都行 | 最稳 |
| HLS（m3u8）| ⚠️ 看设备 | **DLNA 规范不强制支持 HLS**；国产电视多有私有扩展，廉价盒子常不认 |
| MKV / HEVC | ⚠️ 大多不行 | 需要 `/api/transcode` 先转 HLS |
| 直播（m3u8 live）| ⚠️ 看设备 | B 类无此限制（接收端自己的播放器）|
| 需解析的源 | ❌ 不该投 | 解析地址常带时效；`canCastCurrent` 已排除 `needsParser` / `needsParse`，结论仍是"不该投" |
| 片库 / 本地文件 | ⚠️ 当前被排除 | `canCastCurrent` 里 `isLibraryPlay → false`；放开前要先确认 Range 与鉴权 |

投屏前先看 `castProtocols()` 的结果再决定：直接投 / 转码投 / 提示不支持。

## 八、B 类：应用内会话（已实现）

### 8.1 端到端链路

```
发送端 PlayView.castTo()
  → POST {receiver base}/api/cast/session   {media, sender:{kind,name,model,host}}
  → 接收端记会话（state=pending，等页面接手）
  → 接收端 App.vue 每 4s 轮询 GET /api/cast/receiver/pending → 进 /ext-play
  → 接收页轮询 GET /api/cast/session?id=… （1.2s）、回报 POST /api/cast/progress（2s）
发送端 castPollTimer 1.5s 轮询 GET /api/cast/session?id=… 显示进度；遥控走 POST /api/cast/command
```

- **接收端持有权威状态**，发送端只轮询；不用 WebSocket/SSE。
- **`sessionId` 由接收端生成**；发送端把会话持久化到 localStorage（`CAST_STORE_KEY`），
  刷新播放页后还能认回"正在 XX 上播放"。
- **会话端点打在接收端**（`device.base` + `ct` 令牌），不经过发送端后端；
  只有 DLNA 发现（`GET /api/cast`）和 A 类控制走发送端后端。
- **首投不弹确认**：`CastReceiver.Player.confirm()` 默认 `true`，桌面形态没有确认 UI；
  已放行的来源 IP 记在数据目录 `cast.allow`（`allowHost()`），后续免确认。
  **不要对用户承诺"投屏要确认"**。

### 8.2 接收端开关与页面

- 打开投屏面板即开接收端：`openCast()` 里 `localStorage['meow.cast.receiver']='1'` +
  `setReceiver(true)`；后端 `CastReceiver.start()` 在 `0.0.0.0:0` 起独立端口（系统分配）。
- `App.vue` 只在 `meow.cast.receiver==='1'` 且不在 `/ext-play` 时轮询 `pending`，
  每 **4s** 一次；有 `sessionId + media.url` 就 `router.push({name:'extPlay', query})`。
- 接收页 `/ext-play` 是**无状态页**：换会话时 query 整组换掉，所以 `RouterView` 的 key
  用 `route.fullPath`（只按 path 复用会一直播旧片，实测）。
- 接收页读本机后端（`apiBase()`），不需要额外令牌；TV 时代的 `castApi`/`ct` query 仍兼容。

### 8.3 弹幕随投屏（B 类的核心差异化）

- 弹幕地址随会话下发（`media.danmakuUrl`），接收页直接喂给同一个 `VideoPlayer`；
  接收端不重新按片名匹配，两边看到的是同一份后端缓存。
- 弹幕地址只依赖 `title + episode`（发送端 `proxyDanmaku(title, ep)`），所以外部投屏
  只要能提供 `title + ep` 也能复用整条链路（抓取 / 缓存 / 升级）。
- **弹幕偏好不随投屏走**（有意如此）：`danmakuBlock` / 透明度 / 速度 / 字号都是本地
  `meow.prefs`，接收端用自己的设置。
- **A 类没有弹幕**：渲染器是对方的播放器，没有我们的弹幕层。UI 上直接说明，不要做
  "弹幕留在发送端"的同步补偿（成本高、收益低）。

### 8.4 投屏后的控制面与失败回退

- 剧集表 / 线路表 / URL 解析都在**发送端**；`buildCastEpisodes()` 只把当前集和接下来两集
  算成可直链/代理链随会话下发，接收端不查站点、不调解析器。
- 切集 / 切线路走 `pushCast()`：A 类重推 + 1.2s 后 `Seek`（`SetAVTransportURI` 会把位置
  归零），B 类更新会话 media + position；本地播放器用 `:auto-play="!castSession"` 防止双播。
- **切集/切线路不要先 `Stop` 再 `Set`**：先停会黑屏，部分电视回不到播放态。
- 推送失败 → **不停本地也不停电视**，提示"投屏更新失败，电视仍在播上一集"。
- 起播确认：`waitCastPlaying()` 最多等 **12s**，接收端 12s 内没有回报
  （`START_TIMEOUT_MS`）就判 `failed`，前端停会话并提示，避免发送端一直以为在播。
- 投屏期间**不要把本机进度写进历史**：写的是电视/接收端位置
  （`flushToHistory` 用 `castPosition`）。

## 九、A 类设备支持矩阵

### 9.1 大概率能投

国产智能电视（小米/海信/TCL/创维/长虹/康佳）、合资电视（索尼/三星/LG）、
国产电视盒子（小米/当贝/天猫魔盒）、国产智能投影（极米/坚果/当贝）。

> 入口常叫「多屏互动 / 无线投屏 / 媒体共享 / DLNA」，**默认可能关闭**，需要用户手动打开。

### 9.2 明确投不了（协议决定，不是 bug）

| 设备 | 原因 |
|---|---|
| **Apple TV** | 只支持 AirPlay，不支持 DLNA |
| **Chromecast / Google TV 棒** | 只支持 Google Cast |
| **Fire TV** | 无系统级 DLNA 渲染器 |
| HomePod / AirPlay-only 音箱 | 只有 AirPlay |
| 只支持 Miracast 的廉价投影 | 只能镜像，不能接 URL |
| 没装TV的电脑 | 没有 DLNA 渲染器、也没有 B 类接收端 → 收不到 |

### 9.3 现场验证三步

1. 用第三方 DLNA 发送端（BubbleUPnP 等）试投同一台电视 → 能否发现
2. 看我们的投屏面板是否出现设备 → 过了"发现 + AVTransport"两关
3. 先投 MP4 直链、再投 m3u8 → 区分"链路问题"与"HLS 兼容问题"

## 十、改这块之前的红线

1. **不要给接收端投相对地址或回环地址**——`isSafeMediaUrl` 会拒，接收端本来也访问不到。
2. **不要为了"能投"去掉 `isSafeMediaUrl`**——它挡的是"让内网设备访问任意地址"的 SSRF 变种。
3. **不要把 `position` 的毫秒/秒混用**——`PlayResult` 是毫秒，DLNA/会话是秒、`HH:MM:SS`。
4. **不要用 `controlUrl` 当设备唯一标识**——跨重启会变；要有 UDN。
5. **不要假设 `/api/cast` 有鉴权**：`writeRequiresAuth` 只在配置了 `MEOW_AUTH_TOKEN` 时才拦。
6. **不要相信 `X-Forwarded-For`**：`clientIp()` 默认只认 socket 地址，`trustProxy` 才取最后一跳。
7. **新增 `/api/cast/*` 子路径必须写进显式 `equals(path)` 路由表**——不写会被
   `/api/{site}/{action}` 分派当成 `site="cast"`，得到 404 或调错类。
8. **接收端必须复用 `isSafeMediaUrl` 校验被推的 URL**——否则我们成了"让电视去访问任意地址"的跳板。
9. **投屏期间不要让本地播放器自动开播**——靠 `:auto-play="!castSession"` 与 `watch(src)` 的
   `pushCast()` 重推兜住；改 `switchEpisode` / `switchLine` 时别把这两处拆掉，否则两边同时出声。
10. **投给第三方设备的 URL 不要带 Cookie / Authorization**——见 §3.4。
11. **局域网旁路不要扩大白名单**（`CastLan.ALLOW_PREFIX`）：加一个写端点就等于把主 API 放开到
    `0.0.0.0`，那正是这条旁路要避免的事。

## 十一、踩过并修掉的坑（仍然有效）

1. **SOAPACTION 带上了 XML 属性**：`actionName()` 原来取到 `GetTransportInfo xmlns:u="..."`，
   设备回 **412 Precondition Failed**。修法：动作名停在空白/`>`。
2. **HTTP 响应等 EOF**：GUPnP 设备忽略 `Connection: close`，等 EOF 会撞读超时并把已读内容丢掉。
   修法：按 `Content-Length` / chunked 读（`readHttpResponse()`）。
3. **只 join 默认网卡**：多网卡机器上 SSDP 响应端只 join 了默认网卡，真实以太网那侧收不到
   M-SEARCH。修法：每张 IPv4 网卡都 join（`Cast.discover()`）。
4. **相对 controlURL 被当成非法 scheme**：描述里写 `_urn:schemas-upnp-org:service:AVTransport_control`
   时 `URI.create()` 抛异常，SOAP 打到没有 host 的字符串上。修法：`absUrl()` 里 `./` 按相对
   路径解析、`/` 开头按 base 的 scheme+authority 拼。
5. **A 类暂停后无法继续**：遥控条继续发的是不带 url 的 `action=play`，旧后端只认"带 url 重推"
   → 400。修法：新增 `Cast.resume()` 只发 `Play`，后端按 url 是否为空分流。
6. **命令/回报反馈环**：遥控 seek 后接收页每 2s 的进度回报把位置盖回旧值；遥控 play 也会被
   回报的 paused 盖掉。修法：`CastReceiver` 的命令后 2.5~3s 是"命令优先窗口"
   （`commandUntil` / `seekUntil`），窗口内忽略回报里的 state/position（`ended` 除外）；
   接收页 `everPlayed` 之前不回报 `paused`。
7. **连投被旧页抢回首页**：接收页被新会话接管时，旧页轮询到 `ok:false` 就 `replace('/')`，
   会盖掉新 hash；且 `RouterView` 按 `route.path` 不重建，页面继续播旧片。修法：旧页发现
   `st.sessionId && st.media.url` 时 `replace` 到新会话；`/ext-play` 的 key 改成 `route.fullPath`。
8. **静音起播 1 秒后被暂停**：浏览器拒绝有声自动播放，静音兜底刚起播，第一条回报就发
   `paused`。修法：`everPlayed` 之前不回报 `paused`；页面收到 `autoplay-muted` 显示「开启声音」。

## 相关

- [播放与转码](./playback.md)：错误分类、转码决策、代理与请求头
- [接口契约](./api-contract.md)：响应与错误码约定
- [数据与状态](./data-state.md)：`/api/state/progress` 与本地状态
- [测试与验收](./testing.md)：门禁与冒烟脚本的组织方式
- [用户指南 · 播放与弹幕](../guide/playback.md)：面向用户的投屏操作与限制
