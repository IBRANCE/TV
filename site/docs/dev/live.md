# 直播

直播页是**聚合视图**，不是逐站浏览。输入有两类：spider 的 `liveContent`（`POST /api/live`）与
IPTV 播放列表（`config.sites.json` 的 `lives` + 内置源）。后端只返回站点分组和播放列表清单，
不解析 m3u；播放列表由前端逐条交给 `/api/live/playlist` 解析，再由 `api/liveMerge.ts` 合并。
现有 jar 里没有类实现 `liveContent`，播放列表是实际来源。

## 一、两路输入

| 来源 | 从哪来 | 谁解析 | 现状 |
|---|---|---|---|
| 站点直播表 | spider 的 `liveContent` | 后端 `/api/live` 直接给 `groups` | jar 里 72 个类 0 个实现（`ApiServer.java` 的 `liveAll()` 注释与 `BUILTIN_LIVES` 段），通常为空 |
| IPTV 播放列表 | `config.sites.json` 的 `lives` + 内置源 | 前端逐条调 `/api/live/playlist` | 事实上的唯一来源 |

- 用户源**存在后端**（`/api/lives` → `saveLives()` → `config.sites.json`），不是前端本地；
  设置页「直播源」只动 `lives` 表，不碰 `sites`（`handleLives()`）。
- 内置源由 `livesWithBuiltin()` 注入，与用户源**并存**，不是二选一；同一个 URL 已在表里时
  不再补（保留用户起的名字）。
- 后端是本地插件进程（`server/plugin-manifests/apiserver.manifest.json`，默认 **9979**，
  被占顺延 9980–9985）。

### 1.1 内置的三条源

`BUILTIN_LIVES` 预置三条，顺序有意义（`liveMerge` 的分类归属由源顺序决定）：

| 名称 | 地址 | 量级（上游会变） |
|---|---|---|
| 直播源（每日更新·社区维护） | `https://gh-proxy.com/raw.githubusercontent.com/vbskycn/iptv/refs/heads/master/tv/iptv4.m3u` | 实测 335 频道，抽样 48 个唯一台 43% 可播 |
| 公共直播源（每日更新） | `https://guovin.github.io/iptv-api/result.m3u` | 约 836 条 → 332 个唯一台 |
| iptv-org 中文台 | `https://iptv-org.github.io/iptv/languages/zho.m3u` | 222 个唯一台 |

**为什么用语言包而不是国家包**：zho 有 222 个唯一台，cn 只有 152 且 145 个被 zho 覆盖；
zho 独有 78 个（港澳台、CCTV-4 各洲版、CGTN 等）。一条顶替 cn+hk+tw 三条，代价是解析
0.7s 而不是 0.15s。数量会变，判断源是否可用看 `/api/live/playlist` 的 `ok` / `channels`；
Guovin 条数在代码注释里一处 836、一处 837，都是抓取快照，不必互相"纠正"。

| 行为 | 说明 |
|---|---|
| 逐条删除 | `DELETE /api/lives {url}`；内置源不在表里时写 `builtinLiveOff` **URL 数组**（兼容旧 boolean，见 `disabledBuiltin()`） |
| 不会自动回来 | 未清标记前不再追加。注意不是「表空/首次启动才补」——每次读列表都追加未禁用的内置源（`livesWithBuiltin()`；`BUILTIN_LIVES` 上方的旧注释与实现不符） |
| 恢复默认 | `POST /api/lives {resetBuiltin:true}` 清标记（`handleLives()`） |

**三条风险**（设置页说明文字里也写了）：①第三方转播流，版权状况不明；②别人的服务器，
挂了就是挂了；③走 CDN/GitHub Pages，国内网络可能不稳。

> 设置页里「836 / 222」是写死文案，与现在的三条内置源（多一条 vbskycn）已经不同步；
> 改常量时顺手同步那段文字。

## 二、后端聚合：`/api/live`

返回 `{tried, failed, groups[], playlists[]}`：

| 字段 | 含义 |
|---|---|
| `tried` / `failed` | **站点数**，不是播放列表数；空返回、异常、解析失败都计入 `failed`（`liveAll()`） |
| `groups` | 只有 `liveContent` 有实现时才非空；`urls` 里的 `$备用名` 原样透传（CatVod 写法，前端按 `$` 拆成同台多线路） |
| `playlists` | `livesWithBuiltin()` 的 `{name,url}`，**没有 count** |

`tried == failed` 只说明所有站点的 `liveContent` 没给东西，播放列表仍可能完全可用——这正是默认状态。

- 总预算 **12 秒**（`LIVE_TOTAL_TIMEOUT_MS`）。`CompletionService` 谁先回谁先收，但响应在预算结束（或全部返回）时**一次发出**，不是流式。
- body 可带 `sites` 收窄目标；默认全量并跳过 `isSiteSkipped()`。
- 只有 `/api/live` 没给分组时才自动解析并合并播放列表；有分组就直接用站点分组（`LiveView.vue` 的 `load()`）。

### 2.1 播放列表解析 `/api/live/playlist`

- `POST {url}`。同时认 m3u（`group-title`）与 txt（`分组名,#genre#`）（`parsePlaylist()`）。
- 没有分组信息归「未分组」；非 http 地址丢弃。「更新时间 / 更新日期」这类元数据分组整组丢弃，它不是频道（`isMetadataGroup()`）。
- 走宽松档 SSRF：允许局域网（自建 IPTV hub 是真实场景），仍拒回环与链路本地；8s connect / 20s read（`livePlaylist()`）。
- 响应带 `updated`（取自 `Last-Modified`），前端据此显示「更新于 X 天前」（`livePlaylist()`）；前端单条请求超时 30s（`api/index.ts` 的 `fetchLivePlaylist`）。

## 三、前端合并：`api/liveMerge.ts`

七个纯函数：`normChannelName` / `cleanChannelName` / `zhGroupName` / `liveSourceKey` /
`mergeSources` / `sourceCountOf` / `describeSources`。`mergeSources` 是两遍式：

1. 逐源逐分类建结构，**分类内**同名台只建一行；同时把每条线路塞进「归一化台名 → 线路」全局池。
2. 回填：每个分类里的台从池里取全部线路。

- **分类之间不合并行**：CCTV-1 在「央视」和「4K 专区」各出现一次，用户看到两行。全局去重
  会让分类里的台被搬走甚至整类消失（反例见 `mergeSources()` 的注释）。
- **线路池是全局的**：同一个台在任意分类里点，都能切它全部线路——跨源提可播率正是
  合并的目的。规范名取首次出现的写法，清掉 `[Geo-blocked]` 这类噪音（`normChannelName()`）；
  分类归属由源顺序决定；`LiveView.vue` 的 `orderedLives()` 会按源健康得分重排：有成功记录时
  得分高的在前，没有记录时「上次用的 → 内置每日更新 → 其余」（`isBuiltinSource()` 目前只认
  Guovin 那条）。
- 归一化刻意不做两件事：不去 `4k` / `8k`——`CCTV-4K` 是独立频道；不做中英互译——`Anhui TV`
  与 `安徽卫视` 无法可靠关联，宁可并列两行。英文分组名按 `GROUP_ZH` 映射，未命中保留原文，
  不塞进「其他」。`preferUrl` 只重排线路池顺序，不改分类归属；同一 URL 在池内去重。
  设置页可关掉多源合并（`prefs.liveMerge`）：关掉就只打开上次用的那条源，退回单源行为。
- 实测两源归一化交集只有 14 个台（合并后约 471 个）：重复台不是主要矛盾，**分类名中文化**
  才是。

## 四、播放路径：HLS / FLV / 协议源

`LiveView.vue` 的 `switchUrl()` 先统一走 `proxyStream()`（源站普遍校验 Referer，且不允许跨源拉流），
再按地址形状选解码器：

| 地址 | 解复用 | 备注 |
|---|---|---|
| `.m3u8` | hls.js；内核没有 MSE 时交原生 `v.src` | `Hls.isSupported()` 才走 MSE |
| `.flv` | mpegts.js（MSE） | FLV 是 MSE 直吃的流，延迟 1–3 秒 |
| 无扩展名 | 先 `sniffLiveType()` 经同源代理看 `Content-Type` | `x-flv` → mpegts，`mpegurl` → hls.js，其余原生；嗅探失败按原生 |
| rtmp / rtsp（播放页）| 后端 `/api/live.flv` 转封装 → mpegts.js | 见下 |

- `mpegts.js` 懒加载（模块级单例，放普通 `<script>` 才跨挂载复用），只有真播 FLV 时才拉这个 chunk。
- **HTTP-FLV 直通**：后端 `/api/live.flv` 把 rtmp/rtsp 源 `-c copy` 成 FLV 长连接推过来，
  mpegts.js 边收边解——国内直播平台的标准低延迟做法，不用分片轮询 + 定期 reload 清单。
- **HLS 转码兜底**：FLV 装不下的编码（HEVC/AV1、非 AAC 音轨）或源站拒绝时，播放页
  `onPlayerError` 用 `flvFallbackSrc` 回落到 `/api/transcode` 的 HLS 转码（只回落一次）。
  详见 [播放与转码](./playback.md) 的「直播协议源」小节。
- FLV 也不支持时给可操作提示（`startMpegtsFlv()`：该频道是 FLV 直播流，当前内核不支持）。
- 换台/卸载必须拆掉 mpegts 实例（`destroyHls()` 里 `detachMediaElement()` + `destroy()`），
  否则旧流还在后台拉。
- **音量**：直播有自己的一对偏好 `prefs.liveVolume` / `liveMuted`（与点播 `volume` / `muted` 分开）。
  底栏有音量条 + 静音按钮，触屏在右侧 1/3 竖滑、鼠标滚轮也可调。共用一份时点播把
  音量拖到 0 会让直播也无声（2026-12-16 用户实报）。

## 五、坏台与坏线

```
起播 4.5 秒没画面（readyState < 3 且 currentTime == 0）
  ├─ 同台还有线路 → 换线路（lineTryCount++，上限 urls.length-1）
  └─ 线路试完     → 换下一个台（autoSkipCount++，到 5 就停）
```

同一个出口 `markBadAndAdvance()` 被四个入口触发：起播看门狗超时、hls.js
`fatal`、`<video>` 的 `@error`、以及"自动播放被策略拒绝 8 秒"（缓冲看门狗）。
每次判定都会 `noteLiveFail(频道名)` 落盘。

- 起播窗口 `BAD_CHANNEL_MS = 4500`。原来 3 秒会把「慢但能播」的 HLS 台判成坏台
  （实测首屏 5–8 秒），整组跳完还报「全都放不出来」。
- **成功判据是 `readyState >= 3`（CAN_FUTURE_DATA）或 `currentTime > 0`**。
  旧代码用 `>= 2`：常见"分片拉到了、解码不出画面"（`canplay` 是 3，
  `playing` 没来）会被误判成"这个台好的"，永远不跳台也不报错。
- 两个计数器**必须分开**。混用会让「试试下一条线路」被算成「跳了 N 个台」，
  整组很快被误判成全坏，用户看到的是「换台了但没播」。
- `MAX_AUTO_SKIP = 5`，超过就停下提示。换台/换线定位用对象引用或下标，不能用台名：
  同名频道很多（CCTV1 × 200），按名字 `findIndex` 会「换到自己」。
- `<video>` 必须挂 `@error`：走 `v.src = src` 的原生 HLS 分支（内核没有 MSE、
  混合内容被拦）失败时没有任何事件，只有 `buffering` 永远 true。
- 自动播放：`autoPlayPending` 标记"已发起 play() 但还没 playing"；缓冲看门狗据此
  区分"用户暂停"和"策略拒绝"，后者 8 秒后按坏台处理。

### 5.1 频道级健康（`meow.live.health.v1`）

`/api/live` 的 `tried/failed` 是**源级**统计（多少站点返回了频道），完全不碰频道 URL；
原来界面写「已试 N 源 · 无直播 M」，用户以为"源健康 = 每个台都能播"。

`stores/liveHealth.ts` 把运行时判定落盘：

- 连续失败 ≥2 且之后没成功过 → 列表灰显 + 「上次不可播」+ 排到同组末尾
- 任意一次真的出画面（`playing`）→ 失败计数清零
- TTL 24h：直播源时好时坏，不许永久判死
- 只按**频道名**记（URL 每天变）；同组排序用稳定排序，其余保持 m3u 原顺序

## 六、缓存

- **模块级会话缓存**必须写在普通 `<script>` 而不是 `<script setup>`：后者每个组件实例一份，
  退出再进就重新初始化，缓存永远命不中（`LiveView.vue` 顶部注释）。
- 磁盘缓存 `meow.live.disk.v1`（localStorage），**无硬过期**（原 `DISK_TTL` 6 小时整份丢弃已删；
  旧数据也先起播，后台刷新覆盖），只存「拿到分组」的结果。
- stale-while-revalidate：命中缓存先起播，后台再拉 `/api/live` 与 m3u，新数据回来才替换，
  正在播的流不受影响。写盘防抖 **800ms**（`saveDiskCache()`）：渐进合并时每条源回来
  都会触发快照。
- 冷启动无缓存时**不再等 `/api/live`（12 秒预算）**：先用 `/api/lives`（本地读表，毫秒级）
  拿源表 → `kickPlaylist()` 立刻 `refreshMerged()` / `openPlaylist()`，`/api/live` 只当后台刷新。
- m3u 解析结果按 URL 缓存（`PARSE_TTL` = 10 分钟）；手动刷新会先清掉它（`load(true)` 里 `parsedCache.clear()`）。
- 源表指纹（`liveSourceKey()`）变了整份缓存作废——否则删/改源后旧分组还留在菜单里。
- 初次 `loading` 是 `false`：有缓存时不能再用全屏转圈盖住已起播的画面。

## 七、EPG

不做节目单。全仓没有 EPG / XMLTV 解析代码，频道数据只有名字与线路。

## 八、改这块之前

| 要改什么 | 先看 |
|---|---|
| 加 / 改内置源 | `BUILTIN_LIVES` + `builtinLiveOff`（`disabledBuiltin()` / `builtinLiveUrls()`）；设置页文案里的条数要同步 |
| 改去重 / 合并规则 | `api/liveMerge.ts` + `tests/live-merge.test.ts`；在 `client/apps/web` 下跑 `npx vitest run tests/live-merge.test.ts` |
| 改换台策略 | 两个计数器 + `MAX_AUTO_SKIP` / `BAD_CHANNEL_MS`，见 §五 |
| 改缓存 / 首屏 | `DISK_KEY` / `PARSE_TTL` / `kickPlaylist()`，注意模块级 `cache` 的位置 |
| 改播放列表格式 | `parsePlaylist()` + `isMetadataGroup()`；txt 的 `#genre#` 是行业写法，不能删 |
| 改解码路由 | `switchUrl()` + `sniffLiveType()` + `startMpegtsFlv()`；门禁 `tests/live-flv-and-builtin-2026-12-03.test.ts` |

## 相关

- 用户操作：[点播与直播](/guide/vod-live)
- 源包 `lives` 字段：[源包与配置格式](/ecosystem/source-format)
- 直播协议源与转码：[播放与转码](./playback.md)
- 前端整体结构：[前端手册](./frontend.md)
