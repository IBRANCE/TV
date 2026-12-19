# 播放与转码

播放链路的复杂度集中在两个判断上：**这次失败该换线还是转码**，以及**倍速下要不要降档**。
两者都抽成了纯函数（`playError.ts` / `playbackPolicy.ts`），可以用单测钉死边界。

> 代码引用按**符号名**找（函数名 + 文件）；行号会随改动漂移，引用前先 grep，不要按行号找。

## 一、错误分八类

`client/apps/web/src/utils/playError.ts`：

```ts
export type PlayErrorKind =
  | 'media'    // 解码/容器不支持（MEDIA_ERROR、video.error 3/4）
  | 'network'  // 清单/分片网络错误（重试耗尽、连接断开）
  | 'timeout'  // 起播看门狗超时（连清单/首帧都没拿到）
  | 'stall'    // 清单能开、分片全部失败（假死）
  | 'http'     // 源站返回 4xx（404/410/403 等）
  | 'fake'     // 源站把分片换成了图片（伪流）
  | 'src'      // 地址本身不是媒体（解析器给错）
  | 'unknown'
```

`VideoPlayer` 的分类：`video.error` 2→`network`、3→`media`、4→`src`
（`VideoPlayer.vue` 的 `MediaError` 映射）；hls.js 只给 detail 字符串，`classifyHlsDetail()`
按关键字猜：4xx→`http`、5xx→`network`，`bufferAppend/decode/remux`→`media`，`bufferStalled`→`stall`，
其余→`network`（`VideoPlayer.vue`）。**宁可归 network 去换线，也不要把抖动错归成 media 白等转码**。

## 二、播放结果字段与解析

- `PlayResult` 的时间字段（`skips[].start/end`、`position`）由后端 `normalizePlay` 产出，
  **单位是毫秒**（CatVod 契约原样透传）。换算成秒只在 `api/playExtras.ts` 做一次
  （`skipWindowFrom()` / `startAtFrom()`），组件里不要再各算一遍 —— 两处各算一次是这类字段
  最容易出错的地方。
- `parse` 要读：`PlayView.needsParse()` 判 `parse===1`，或 url 既不是 http(s) 也不是
  rtmp/rtsp（加密串）。命中先 `POST /api/parse`；成功要把 `url` 与 `header` **一起**替换
  （解析接口给的 Referer 常常是播放必需），失败按**线路级失败**处理，走自动换线。
- **rtmp/rtsp 不属于"需要解析"**：它们交给后端 ffmpeg 转 HLS（见下节），否则会先撞
  `/api/parse`，后端对 rtmp 做页面嗅探直接 `ConnectException`（2026-12-13 实测）。
- **type 0 解析失败后的桌面端兜底**：`/api/parse` 对 type 0 只抓 HTML 找地址，纯 JS 计算的
  地址拿不到。`PlayView.load()` 在解析失败、且后端响应带 `browser: true` 时用**原始播放页**调 `browserParsePage()`
  （`composables/play/browserParse.ts` → Tauri `sniff_media`），桌面端 WebKitGTK 离屏 WebView
  真跑一遍页面；成功同样**同时替换 url+header**，来源显示「内置浏览器」。非桌面端、旧桌面端
  （命令不存在）、非 http 加密串、8 秒超时都直接回落原有错误/换线，且每轮 `load()` 只试一次。
  实现与降级顺序见 [架构](./architecture.md) 第四章 §4.4。

## 三、转码只在三类失败时走

只有 `shouldTranscode()` 为真的 `media` / `src` / `fake` 值得转码——**同一集在不同源上的
编码基本一样**，换源大概率还是同一个编码：

| 错误 | 换线有用吗 | 转码有用吗 | 为什么 |
|---|---|---|---|
| `media` | ❌ | ✅ | 编码/容器问题，换源大概率还是同一个编码 |
| `src` | ❌ | ✅ | 地址给错了，转码不解决根因但能兜住 |
| `fake` | ❌ | ✅ | 分片是图片，只能靠转码后的代理路径绕 |
| `network` / `timeout` / `stall` / `http` | ✅ | ❌ | 源站或网络问题，换线立刻见效 |

- 可转码的三类**先转码、只试一次**（`transcodeTried`）；其余先换线，没有未试过的线路才停
  错误页。转码前 `transcodeAvailable()` 问后端 ffmpeg 插件（`GET /api/transcode` 的
  `available`，三态；`null` = 没问到，按可用处理），不可用时文案要给可执行建议。
  后端是本地插件进程（`server/plugin-manifests/apiserver.manifest.json`，默认 **9979**，
  被占顺延 9980–9985），手测直接 `curl -s 127.0.0.1:9979/api/health`。
- **首次响应只代表任务排上**（`state=running`、`playlist` 为空），必须每 2s 轮询 status
  等 `playlist` 出现。两路共用同一套等待：基线 120s，转出有进展每次续 60s，上限 600s
  （`api/library.ts` 的 `TRANSCODE_BASE_MS` / `TRANSCODE_EXTEND_MS` / `TRANSCODE_CAP_MS`）。
- **返回里带 `duration`**（源真实总时长）：转码未完成时 `video.duration` 只是已转出时长，
  进度条必须用 `duration`（`api/library.ts` 的 `TranscodeResult.duration`、`VideoPlayer.vue`
  按真实时长优先取值）。
- 产物是增量 HLS，前几个分片就绪即可起播，可边转边看；**源文件不动**。
- 片库没有"线路"概念：失败时传 `lib + path` 让后端自己读文件转码。不能把 `127.0.0.1`
  的流（被 SSRF 防线拒）或 SMB 地址交给 ffmpeg。

### 直播协议源（rtmp/rtsp）：先 HTTP-FLV 直通，失败再转码

`PlayView` 的 `streamProtocolSrc` 命中 `rtmp(s)` / `rtsp` 时，先把地址换成
`/api/live.flv?src=…&header=…`：后端 `-c copy` 转封装、一条长连接推到底，播放器用
mpegts.js 边收边解（延迟 1–3 秒，不用分片轮询）。**FLV 装不下的编码**（HEVC/AV1、
非 AAC 音轨）或源站拒绝时，`onPlayerError` 用 `flvFallbackSrc` 回落到 `/api/transcode`
的 HLS 转码，只回落一次（用完即清，避免转码成功后再报错无限循环）。

### 转码入口的两个硬约束（2026-11-23 咕噜4K 实报）

后端拉流的是**另一个进程**，前端能播不等于 ffmpeg 能拉。两件事必须随请求带上：

1. **源站请求头**：`/api/transcode?src=…&header=…`（`Transcode.ensure(src, false, headerJson)`）。
   点播线路常校验 UA/Referer；ffmpeg 侧转成 `-user_agent` / `-headers`。
   前端在 `PlayView.vue` 的 `tryTranscode()` 里从 `play.value.header` 透传。
2. **伪装扩展名的 HLS**：部分源把 TS 分片写成 `.png`（响应 `image/png`）。新版 hls 的
   `extension_picky` 默认 true，会以 `not in allowed_segment_extensions` 拒；老版（≤7.0）
   没有这个选项，只有 `allowed_extensions`。**两个参数名互不兼容，传错就是 `Unrecognized
   option` / `Option not found`，ffmpeg exit 8、整条转码起不来** —— 所以不能按 major 猜：
   自带 ffmpeg 正是 **7.0.2**（major 7 却没有 `extension_picky`，2026-12-18 实报）。
   `addHttpInputOptions` 先跑**该二进制**的 `-h demuxer=hls`，按输出里的选项名挑
   `-extension_picky 0` 或 `-allowed_extensions ALL`，都没有就一个都不传（`hlsExtMode`）。
   实测 9.x 上 `-allowed_extensions ALL` **不能**放行 `.png` 分片，只有 `-extension_picky 0` 有效。

实测（OECT RK3566）：4K HEVC 10-bit → 1080p H.264/AAC，`rkmpp` 硬解硬编 **1.6–1.8 倍速**，
首片约 15 秒，ffmpeg 单进程约 27% CPU / 66MB RSS。

### 播放中卡缓冲：先判"洞"，不要转码（2026-11-23 用户实报）

现象是「同一集某一段很顺、某一段直接不动」，面板里 `lastError=bufferStalledError`。
**不是网络抖动**：抖动是瞬时的，而这是播放点落进了缓冲区空洞或后续分片不再增长。

| 成因 | 判据 | 处理 |
|---|---|---|
| 分片时间戳不连续留下空洞 | `bufferStalledError` + 前后分片都正常 | hls.js 只处理 `maxBufferHole=0.5` 内的空隙；更大要自己跳 |
| 源站 token 中途过期 | 后续分片 403、`frags` 停在某一片 | 4xx 走换线（已有） |
| 转码任务被抢占/空闲取消 | 后端 job `cancelled`、清单停止增长 | 换线或重试；轮询状态能暴露 |
| 解码/性能跟不上 | `currentTime` 不走但 `bufferedAhead` 很大 | 降档/换线路，转码救不了 |

现在播放器有三层自愈：非致命 `bufferStalledError` 主动跳洞（≤10 秒，每源最多 3 次）→
播放进度看门狗（2 秒一次，5 秒不动就先跳洞、再重拉取流两次）→ 报 `stall` 交给换线。
**`bufferStalledError` 绝不能归成 `media`**：那会把已经能播的流送去做一次无意义的转码。

三处补充（2026-11-23）：

- **token 中途过期**：已播过分片后遇 403/401 → 播放器发 `stale-src`，父组件重新调
  `/api/{site}/play` 拿新地址，`seekAt` 回到原位置续播（每源一次，失败落回换线）。
- **事件上报**：`buffer_hole` / `buffer_stall` / `token_stale` 节流上报到
  `POST /api/state/player-events`（JSONL 落盘、2MB 轮转、只存 host 不存 URL）；
  `GET` 同一路径返回 `total / byKind / bySite / recent 20`，用来找"哪个源容易出洞"。
- **跳片尾**：不再把 `currentTime` 拉到 `duration-1`（用户看到的是"先跳最后一秒"），
  直接发 `ended`，最终进度用 `pos=duration` 上报 → 父组件清掉续播点。

### 两台设备抢 4K：拒绝而不是杀掉正在看的

`stopOtherJobs` 的硬件抢占加了保护：30 秒内有分片访问（播放器 5 秒一轮询）的任务
视为"真的在看"，新硬件任务不杀它，直接返回 `hw_busy`。软件任务仍按原规则（不打断
正在观看的旧任务）。

前端不把 `hw_busy` 丢成错误页（那等于逼用户换片），而是在播放页底部弹选择条：

- **排队重试**：每 15 秒重试一次、最多 20 次（5 分钟）；等对方退出/暂停后自动起播。
- **换线路**：自动挑一个名称不含 `4K/2160/UHD/原盘` 的线路，保持当前集。
- 两条都走真实逻辑：`startBusyQueue()` / `switchLine()`，没有假按钮；
  `busyRetrying` 必须是 `ref`（普通变量改值不会触发 Vue 重渲染，实测文案会停在
  「另一台设备正在转 4K」不动）。

### 能力优先：不按「10-bit」一刀切（2026-11-24）

旧逻辑只要 pixfmt 是 10-bit 就转码，把 HEVC Main10（4K HDR 的标准编码）也判死：
Chromium 系内核实测能解 `hvc1.2.4.L153.B0`（`MediaSource.isTypeSupported` = true），
却仍被砍成 1080p 8-bit —— 用户看到的就是"都被降画质了"。

现在 `utils/playRoute.ts` 的 `resolvePlaybackRoute()` 按**设备实测能力**决策，
`isHi10p()` 是唯一的硬性转码判据（H.264 10-bit —— 浏览器解码器只带 8-bit）：

- 端侧探测：`utils/codecCaps.ts` 的 `detectCodecCaps()` 用 `MediaSource.isTypeSupported`
  按 codec/profile/位深实测；探测不到（没有 `MediaSource`、老内核、单测）返回
  `probed=false`，退回硬编码表，行为与改动前一致。
- HEVC Main10 / AV1 10-bit：能解 → 直连；解不了才转码。探测不到时按"能解"处理，
  失败由运行时兜底。
- 探测结果只影响**片库**（点播没有 probe，仍走直连 + 运行时兜底）。
- `resolvePlaybackRoute()` 还留着 `hasNative` / `nativeCaps` 分支，但官方桌面壳没有
  原生播放器桥，`hasNative` 恒为 `false`；保留它只为兼容旧调用与单测，不是支持承诺。

### 原画转封装（remux）：视频 copy，只转音频

片库里 4K HEVC + AC3/DTS 的文件，旧逻辑整条重编码（4K→1080p）。现在 PC/网页侧
只要"视频能解、只有音频解不了"，就走 **remux**：后端 `-c:v copy` + 音频 AAC，
画面零损失。前端在 `PlayView` 的 `allowRemux`（仅片库）打开时才走这条路，
并带 `copy=1`；后端 `applyCopyPreference()` 只对 h264/hevc/av1 放宽 copy。

**硬门槛**：请求了 copy 就必须 `copyVideo=true` 且输出高度不低于源画面，
否则取消任务、保持原样播放 —— 宁可不自愈，也不静默降画质。

### 高丢帧自愈：原分辨率显卡重编（repair，2026-11-24 定案）

实测某 4K 源：整段 GOP 全是 B 帧（一集 125 帧里 124 个 B、`has_b_frames=5`），
Chromium 系内核 **解得出但渲染器稳定丢 28% 帧**（25fps 只出 17fps）；同一画面
用 NVENC 重编一遍（仍是 4K HEVC）丢帧 0。对照实验：换容器（TS→MP4）、去音轨、
`avoid_negative_ts`、`copy` 全部无效；换 H.264 4K 或干净的 HEVC 4K 都不丢。

所以自愈**不能再走原画转封装（copy）**——copy 保留码流结构，重封装后照样丢。
现在 `VideoPlayer` 每 3 秒采样 `getVideoPlaybackQuality()`，起播 15 秒内不判、缓冲垫 <4s 不判，
连续两窗丢帧率 >15% 才发 `high-drop`，父组件请求 **repair**：

- 后端 `hlsCommand` 的 repair 分支：**保持源分辨率**（不加任何 `-vf scale`），
  用显卡编码（NVENC → QSV → AMF，HEVC 优先），按源高度给码率
  （4K 16M / 1440p 10M / 1080p 6M）；NVENC 还要 `-forced-idr 1`，
  否则关键帧 10 秒一个、分片全是 10 秒，起播多等 10 秒。
- 没有硬件编码器时**直接失败**（`no_repair_encoder`），前端恢复原样播放并说明原因——
  绝不偷偷缩到 1080p（那是用户明确拒绝的降级），也不做软件 4K 重编（追不上实时）。
- **模式参与幂等键**：`idFor(src, copy, repair)`，copy / repair 的产物不能与普通转码
  互相复用；status / DELETE / start 必须带同一模式，否则会查到别的任务、停错进程。
- 前端硬门槛：repair 输出高度低于源画面就取消并保持原样播放。
- 用**播放器当前选中的那一档变体地址**（`hls.levels[i].url`）而不是母清单：
  母清单会让 ffmpeg 选到第一个变体（常见 1080p）。代理后的 level url
  （`/api/proxy/stream?url=…`）要先还原成源站地址，否则 SSRF 防线会拒。
- 后端 `action=caps` 增加 `encoders` / `hwEnc`，前端据此判断能不能原分辨率修丢帧。

片库同样走这条路（`ensureLocal` 的 repair 分支是同一套命令）。

### 中途修复：`-ss` 快进 + 黑场填充（2026-11-24 二轮）

用户往往看到第 10 分钟才丢帧。如果 repair 从 0 起转，要等转码追上播放点
（4K 实测约 4 倍速，10 分钟内容要 2-3 分钟），期间播放器 seek 到当前位置会卡住。
现在 repair 支持 `start=N`：

- 后端在 `-i` **之前**加 `-ss N`（输入快进，实测远程 4K HLS `-ss 390` 再编 6 秒只要 5 秒）。
- 用 2 秒生成 `0..N` 的 **640×360 黑场填充**（lavfi，700 秒约 2 秒/4MB），
  `#EXT-X-DISCONTINUITY` 之后接真实内容；`index.m3u8` 由 `composeMerged()` 动态合并。
- 这样清单总时长、进度条、弹幕、字幕全是**绝对时间**，前端不需要任何偏移换算；
  代价是往回拖到修复点之前是黑屏。
- 前端切换后 seek 到 `start+2`（转码刚起步，seek 回当前点会落在未转出的分片）；
  起点取**播放器实时位置**而不是 `lastTickPos`（进度回调 5 秒一次，刚拖动过会取到旧值）。
- 幂等键仍是 `(src, repair)`，不包含 start：同一集只修一次，后续复用产物。

失败分两类：`probe_failed`（上游超时/限流，可以重试）与 `no_repair_encoder`
（没有硬件编码器，重试无意义）。前端对前者最多重试 3 次、间隔 15 秒；
`no_repair_encoder` 不重试，恢复原样播放并说明原因。

复用磁盘上已完成的产物时（应用重启后）也必须补齐 `probeSnap` / `copyVideo` /
`outHeight` / `startOffset`，否则 copy/repair 的前端硬门槛会拿到空值。

### 低端设备收敛（2026-11-24 二轮）

三个上限，避免"在弱设备上修一次反而更糟"：

1. **码率跟随源**：`min(按高度 cap, max(floor, 源码率×1.5))`；探不到源码率（HLS 常见）
   用 cap 的 75%。4K cap 16M、H.264 4K 封 12M；峰值为目标的 1.25 倍（NVENC 的 VBV 在 2 秒分片里会贴近 maxrate）。
   原来固定 4K=16M，会把 3~4M 的在线源放大 4~5 倍（一集 5GB、弱 Wi-Fi 直接缓冲）。
2. **同编码优先 + 客户端能力门禁**：H.264 源先出 H.264；HEVC/AV1 源在客户端能解 HEVC
   时出 HEVC，否则出 H.264。前端按 `codecCaps` 传 `hev=0/1`（旧客户端不传，按 1
   保持原行为）。这样弱设备不会收到自己解不了的 HEVC 修复流。
3. **丢帧判定收紧**：起播 15 秒内不判；3 秒一窗，**连续两窗**都 >15% 才报；
   缓冲垫 <4 秒归为网络/缓冲问题不报（避免弱设备起播抖动/网络抖动白转一次 4K）。

低端设备没有 NVENC/QSV/AMF → `no_repair_encoder`，根本不启动 repair，只多几次 ffprobe。


### 线路预检 + 健康排序 + 看门狗分档（#16）

死线路的实际成本原来是 12–45 秒（起播 20s / 假死 12s / 总窗口 45s）。
现在三件事一起收敛：

1. **起播前预检**：`GET /api/line/probe?url=…&header=…`，后端
   `Range: bytes=0-1` + 2 秒超时。2xx/3xx → ok；4xx/5xx/连接失败 → dead，
   前端立刻换下一条，不再进播放器看门狗。`parse>0` 的线路不预检
   （解析器给的地址不是最终流）；`unknown`（超时/老后端/私网）继续正常播放。
2. **健康记忆**（`stores/lineHealth.ts`，`meow.line.health.v1`，按站 × 线路名）：
   progress 真的推进 >3s 记成功；起播失败/预检 dead/取地址失败记失败。
   成功一次把失败折半；30 天 TTL。
3. **排序 + 分档**：`sortLinesByHealth()` 把稳定成功的排前、全失败的排后
   （未验证居中，同分保持源站顺序）；`lineBudget()` 给"连续失败 ≥2 且从未成功"
   的线路 8s/10s 短预算，"成功过但失败占多数"给 12s/10s，其余用播放器默认 20s/12s
   （未验证线路不缩短 —— 4K 冷启动实测 10–14s，短阈值会误杀慢源）。

### 离开播放页撤销转码（#15，2026-11-24）

`pendingTranscode` 只覆盖"等首片"；拿到 playlist 后它被清掉，ffmpeg 仍在把整部片
转完 —— 用户退出播放页后 CPU 继续 100%。现在：

- `activeTranscode` 记住"已经在边转边看"的坐标（src 或 lib+path，含 copy/repair 模式）。
- `load()` 开头（换集/换线/重试）先 `dropActiveTranscode()`；`pagehide` /
  组件卸载用 `cancelTranscodeOnLeave()`（`fetch keepalive`）发 DELETE。
- 暂停不会误杀：`Transcode.status()` 的轮询本身刷新 `lastAccess`（播完时播放器
  每 5 秒还在拉分片/清单）；退出后轮询停止，120 秒空闲看门狗仍是最后兜底。

### 分片代理：24 槽 + 失败留痕

`STREAM_SLOTS` 现为 24（8→12→24）；503 带 `Retry-After: 1` 并每 10 秒记一条日志；
代理 IOException 记 `stream` 日志（URL 先 scrub）。12 槽时实测并发 14 个**不同**分片
10 成功 + 4 个 503（是闸门而不是源站问题）；对**同一个**分片反复并发才会被源站
掐 TLS —— 正常播放不会那样请求。

另外：`-extension_picky` / `-allowed_extensions` **都是 HLS demuxer 的选项**，只对 `.m3u8`
输入加（`addHttpInputOptions`）。对 MKV/MP4 这类普通 http 输入，ffmpeg 直接
`Option extension_picky not found` / `Option allowed_extensions not found` 并 exit 8
（7.0.2 与 9.1 都实测过；ffprobe 反而接受，所以 probe 能过、转码必挂）——
片库 SMB 流（MKV）会全部打不开。

### 慢源分片预取：窗口 3–8 片、线程 2–8 条（2026-12-19）

- **为什么在服务端**：hls.js 每个 level 串行加载，客户端没有并发口子；源站常见按连接限速，
  只能靠服务端多连接抬聚合吞吐。客户端把后续分片地址拼成 `url/url2…url8` 递给
  `/api/proxy/prefetch`，命中后 `/api/proxy/stream` 直接吐缓存。
- **实测**（DoubaoGuard 回放，2 s/片、2.0–2.4 MB/片）：单连接只有 1.0–1.6 Mbps，
  实际码率 8.3–9.6 Mbps；4 路聚合约 3.6 Mbps 仍会连续欠载，固定 6 片在快源上又白占连接。
- **窗口自适应**（`bufferPolicy.nextPrefetchDepth`）：3–8 片，初始 5；最近 1 分钟欠载或
  亏空 ≥90 s 直接拉满，亏空 ≥30 s 逐档 +1，亏空 <10 s 且最近 3 片加载 <120 ms 逐档 −1；
  10 s 最多调一档。seek 提交前按上限突发 8 片，不等水位。
- **线程池自适应**：`PREFETCH_POOL` 为 `ThreadPoolExecutor(2, 8, SynchronousQueue)`，
  有活就 handoff 新建，最多 8 条，空闲 30 s 连常驻线程一起回收（实机 `jcmd` 采样 8 → 0）。
  超限任务拒绝并清掉 `PREFETCH_PENDING`/`PREFETCH_WAIT`，stream 不会白等 8 s。
- **同一片只拉一次**：`PREFETCH_PENDING` 防重复入队；stream 撞上"正在预取"时最多等 8 s
  吃缓存，超时或失败照常回源。预取只在慢模式或退出后 3 分钟内开（`PREFETCH_HOLD_MS`），
  缓冲到目标水位就停。缓存上限 128 MB，单片 >8 MB 不缓存。

## 四、两级错误展示

失败页的**主文案**是播放器/源站原因（没有才用兜底文案），**括号**里是兜底这一跳失败的原因
（转码没起来、代理 502……）。转码失败**不能覆盖主文案**，否则用户看到"找不到 ffmpeg"而
不是真实原因（`PlayView.vue` 的转码兜底）；只有主文案说明还没走到兜底。

## 五、倍速与 ABR

`client/apps/web/src/components/player/playbackPolicy.ts` 里的四个数值：

```ts
export const ABR_HEADROOM = 0.8              // 码率×倍速 超过带宽 80% 就降档
export const UNDERRUN_BUFFER_SEC = 1.5       // 缓冲垫低于 1.5 s 算见底
export const RATE_RESTORE_OBSERVE_MS = 8_000 // 降速后至少观察 8 s 才恢复
export const RATE_RESTORE_BUFFER_SEC = 20    // 缓冲到 20 s 才恢复倍速
```

`capLevelForRate()` 按 `码率 × 当前倍速 ≤ 带宽 × 0.8` 选最高可用档。1x 或没有带宽数据时
返回 `-1`（不限制）；一档都不满足时**落到最低档 0**，而不是保持 `-1`——否则会在高码率档上
反复欠载。hls.js 的 ABR 不知道 `playbackRate`，所以必须手动设 `autoLevelCapping`。
留 20% 余量是因为代理跳一次、CDN 抖一下都会吃掉带宽；按 100% 估算会在临界点反复横跳。

欠载降速：`waiting` 在 20s 窗口内累计 2 次且缓冲垫 ≤1.5s → **临时降到 1x**，HUD 明示
"网络跟不上，已临时恢复 1x"；观察满 8s 且缓冲 ≥20s 后自动回到用户选的倍速，不静默改掉。

## 六、起播与假死看门狗

两只计时器判据完全不同（`armWatchdogs()`，`VideoPlayer.vue`）：

| 计时器 | 预算 | 判据 | 失败类型 |
|---|---|---|---|
| 起播 | 20s；`MANIFEST_PARSED` 后放宽到 35s | `readyState ≥ 2` 或 `currentTime > 0` 视为已起播，不判死 | 有 `lastHlsError` 按它分类，否则 `timeout` |
| 假死 | 12s；每来一个分片续 12s，总时长不超过 `loadStartedAt + 45s` | HLS 看 `fragLoadedCount > 0`；原生 HLS（`v.src` 直挂）看 `readyState ≥ 1` | `stall`（或按 `lastHlsError` 分类） |

- **4xx 快速判死写在 `if (!data.fatal) return` 之前**，且要求 `fragLoadedCount === 0`：
  hls.js 的 404 会退避重试 20 多秒才 fatal；播过片段后的个别 404 可能只是空洞，交给它跳过。
  **403 例外**（Referer/token 过期，换一轮有机会带上新头）。
- `manifestParsingError` 允许**回退一次**原生 `v.src`（可能把单文件猜成了清单），不能反复重建 MediaSource。
- 看门狗只负责"第一帧之前"；播放中的卡顿交给 `waiting` → 降速，接进看门狗会误杀正常缓冲。
- `failPlay()` 必须先撤看门狗再报错，否则 3 秒报错换线后 20 秒定时器到点会再报一次，
  父组件重复换线/转码。

## 七、续播

- 进度存在**历史记录**里（localStorage），按 `site + vod_id` 一条，带 `ep_url`/`ep`；换线路时
  url 变、集名相同仍认作同一集，进度保留（`stores/history.ts`）。
- 本地门禁：`pos > 5`，且已知时长时不在结尾 10 秒内（`PlayView.vue` 的 `applyResume`）。源站 `position`
  也参与，和本地进度取**较大者**（提示"继续播放"/"开始播放"）；提示条 8 秒，可清进度重看。
- 后端状态通道：`capabilities` 含 `state` 时才推 `/api/state/progress`，且必须带 `ep_at`（缺省会被
  后端按当前时间打戳，压掉更新的进度；`api/index.ts` 的 `pushStateProgress`）；WebDAV 另走
  `{dir}/history.json`（`stores/sync.ts`）。同步已收窄为**本机数据**，不要再当跨端同步宣传。
- **刷新/重试续播**（1.2.16 起）：顶部 ⟳ 刷新与错误页「重试」都走 `reloadSrc()`，它记住刷新前
  位置（`resumeAfterReload`），第二次 loaded 时自行 seek 回位（父组件的 `applyResume` 有一次性
  守卫，只覆盖首次 loaded）；只有「重播」才从头。
- 下集地址在本集播放 30 秒后预取，取走即删、TTL 10 分钟（源站直链带时效签名）。

## 八、代理与请求头

- 外部 `http(s)` 地址在 `playableSrc` 里统一包 `/api/proxy/stream`（`PlayView.vue` 的 `playableSrc`）。
- `proxyStream()` 把 `Referer`/`User-Agent` 拆成独立参数，其余头（Cookie、Origin、token）
  序列化进 `headers`，后端按白名单过滤。**只透传 Referer/UA 会让"原生能播、Web 永久 403"**。
- 自家的 `/api/...`（缓存清单、转码产物）和片库直链**不能再包一层代理**：相对分片会按
  代理地址解析，必然 404。前端没有"按 host 决定是否代理"的逻辑，是否真代理由后端决定。
- 跨源 `<track>` 不能直接吃代理地址（会要求 `<video crossorigin>`），字幕须转成 VTT 后用
  `blob:` URL 喂给播放器。

## 九、mpv 原画路径（桌面端，外置窗口）

目标不是替换 hls.js，而是给桌面端一条「WebKit 解不了时仍能看原画」的可选路径：
HEVC/AV1/10-bit、AC3/DTS 这类编码 Chromium 内核缺解码器，转码又必然降画质。

### 怎么用

- 只在 Tauri 桌面端、且 `mpv_available` 为真时，播放器「更多」菜单出现「原画（mpv）」。
- 点击后把当前地址、`play.header`、当前进度交给 Rust（`api/mpv.ts` → `mpv_open`）。
  源站直链优先（mpv 自己带 header，不挤 `/api/proxy/stream` 的并发槽）；
  `proxy://`、缓存 / 转码产物等才退回网页当前地址。
- mpv 以**独立窗口**播放；网页播放器同时暂停，关闭 mpv 窗口后 seek 回 mpv
  最后的位置：打开前在播的继续，原本暂停的保持暂停。
- **没有内嵌画面**：真全屏、弹幕、网页字幕、倍速都只属于网页播放器；mpv 窗口里只有片。

### 实现边界

- Rust `client/apps/desktop/src-tauri/src/mpv.rs`：spawn
  `mpv --no-config --no-terminal --really-quiet --hwdec=auto-safe --idle=yes --force-window=yes --input-ipc-server=<唯一 socket>`，
  URL 通过 JSON IPC `loadfile` 传入（**不拼 shell**，防注入）；header 逐条用
  `--http-header-fields-append`（值里的逗号不会被拆成两条），start 用 `--start=`。
- 读线程维护 `time-pos/duration/pause/volume/media-title` 状态；`mpv_control` 支持
  pause/resume/seek/volume；`mpv_close` 发 `quit`，应用退出 / 主窗口关闭时统一
  `shutdown()` 并删 socket。
- 地址只接受 http(s)：相对 `/api/...` 由 `absoluteMediaUrl()` 用 `apiBase()` 补成
  绝对地址；加密串 / rtmp / file 不显示入口或给出可读原因。
- 不引入 libmpv 编译依赖：播放在 mpv 自己的进程里完成，Tauri 只负责启动、IPC 与回收。

### 失败回落

- 未安装 mpv：入口不显示（探测原因在 `mpv_available.reason`，不打扰正在播放的用户）。
- 启动失败 / 连接 IPC 超时 / 播放错误：底部 toast 显示原因，网页播放器保持原状；
  如果已经暂停，会先恢复网页播放再报错。
- mpv 不支持 DRM（受保护流）、HDR 色调映射、网页弹幕 / 字幕；这些仍走网页路径或转码。

本机实测（mpv 0.42，2026-12-18）：spawn → IPC 连接 54ms、file-loaded 59ms；
10-bit HEVC 用 `--vo=null` 完整解码，RSS 85MB；二进制 3.3MB、ldd 依赖 47MB。

### Linux 桌面 MSE 定位：解码器排序是前提（2026-12-19）

桌面壳的 `<video>` 走 hls.js + MSE，默认把 H.264 交给 gst-libav 的 `avdec_h264`
（rank 256）。这个解码器在 seek 后报 `Failed to send data for decoding`，整条
GStreamer 管线作废、MediaSource `sourceclose`，后续 append 全是 `InvalidStateError`
——表现就是「一拖进度条整集报废」。**不是 MSE 本身坏了**：把 `openh264dec`
（rank 64）提到 libav 之前，seek 立刻恢复。

- 修法在桌面壳 `lib.rs` 的 `prefer_openh264_decoder()`：建 webview 前设置
  `GST_PLUGIN_FEATURE_RANK`，VA-API 硬解仍排最前，用户已有值保留在前。
- `compat/mediaEngine.ts` 的 `mseSeekSupported()` 默认返回 true；
  `SHELL_MSE_SEEK_BROKEN` 是回滚开关，内核/解码器回归时改回 true 一处即可让
  播放器与 UI 全部降级。
- 边界：首片不从 0 开始（跳过第一个分片）在两种解码器下都失败，这是另一处 MSE
  限制；播放器走「从 0 追加再 seek」，不依赖非零起点。
- 依赖：`openh264dec` 由 `gst-plugins-bad` 提供；deb 的
  `bundle.linux.deb.depends` 已声明 `gstreamer1.0-plugins-bad`，Arch 上由该包直接提供。
- 最小复现与实测数据：`tmp/2026-12-19-webkit-kernel-research/`。

## 十、改这块之前

- 加错误类型：`playError.ts` union + `VideoPlayer` 的错误映射 + `PlayView` 兜底顺序；
  边界钉在 `player-error-kind.test.ts`。
- 调 ABR/降速：`playbackPolicy.ts` 常量，边界钉在 `playback-policy.test.ts`。
- 改看门狗：`armWatchdogs()` / `extend*()`；别把播放中的缓冲算进去
  （`player-stall-watchdog.test.ts`、`player-watchdog-and-line-hint.test.ts`）。
- 改代理头：`proxyStream()`、后端白名单、`hopError` 文案要一起看。
  以上改完在 `client/apps/web` 下跑 `npx vitest run`。

## 相关

- 弹幕同步：[弹幕](./danmaku.md)
- 片库直连与转 HLS：[片库与离线缓存](./library-cache.md)
- 用户侧排障：[播放与弹幕](/guide/playback)
