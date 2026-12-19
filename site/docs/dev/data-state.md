# 数据与状态

收藏、进度、历史、偏好、站点配置与策略都在这台机器上。项目**没有账号体系**，也不向项目自己的服务器上传；
只有你启用的功能会向第三方发请求（WebDAV 备份、豆瓣刮削、弹幕上游、LLM 中转、GitHub 更新检查）。

## 一、数据根目录怎么定

桌面版的全部数据在 **`{appData}/data`**：Linux 的 appData 由 Tauri `app_data_dir()` 决定，
identifier 是 `com.meow.tv`，所以通常是 `~/.local/share/com.meow.tv/data`。

后端自己的解析顺序（`server/host/src/shared/core/DataPaths.java` 的 `resolveRoot()`）：

```
-Dmeow.data  >  MEOW_DATA  >  --data-dir=...  >  ./data
```

桌面壳通过插件清单 `server/plugin-manifests/apiserver.manifest.json` 传
`--data-dir={dataDir}`，其中 `dataDir` = `{appData}/data`。后端也能独立运行
（`java -cp ... ApiServer --port=19979 --data-dir=...`），此时 `--data-dir` 优先于 `./data`。

::: danger 相对路径是历史坑
早期 `new File("policy.json")` 跟着工作目录走，换个启动方式配置就丢。现在统一走
`DataPaths`：`write()` 是 `.tmp` + rename 原子写，`dir()` 自动建目录，读失败返回 `null`
（`DataPaths.java` 的 `write()` / `dir()` / `read()`）。**新增文件必须用它，不要自己拼路径。**
:::

## 二、目录里有什么

| 文件 / 目录 | 内容 | 丢了会怎样 | 能删吗 |
|---|---|---|---|
| `config.sites.json` | `sites` 表 + `parses` / `lives` / `rules` / `ads` / `proxy` / `hosts` / `doh` / `headers` / `flags` 表；每次导入前自动备份为 `config.sites.json.bak` | 要重新导入源包 | ❌ |
| `policy.json` | 运行时策略（见 §三） | 弹幕、DNS、缓存配额等设置丢失 | ❌ |
| `state-progress.json` / `state-favorites.json` / `state-prefs.json` | 进度 / 收藏 / 偏好白名单的**本机后端副本**（权威在 localStorage，见 §四） | 顶多丢一份副本 | ❌ |
| `site-health.json` | 站点探活 / 降级 / 停用标记（`server/host/src/shared/routes/HealthRoutes.java`） | 重新探测即可 | ✅ |
| `library.json` | 片库配置（**含密码**） | 重新配片库 | ❌ |
| `scrape-cache.json` | 刮削结果（命中永久、未命中 10 分钟） | 重新刮 | ✅ |
| `posters/` / `jars/` | 海报落盘（1GB 配额）与 spider jar 缓存 | 重新拉 / 下载 | ✅ |
| `cache/{video,transcode,danmaku}/` | 离线分片、转码产物、弹幕缓存（30 天 TTL） | 重新下载 / 转码 / 拉取 | ✅ |
| `cache/tasks.json` | 未完成任务 / 批次索引 | 丢「继续下载」入口，分片还在 | ⚠️ |

## 三、`policy.json` 的字段

键很多，按用途分组即可；写入走 `POST /api/policy`，后端**按 key 合并**，不是整份替换
（`ApiServer.java` 的 `handlePolicy()`）。

| 用途 | 字段 |
|---|---|
| 弹幕 | `danmakuApi`、`danmakuTencent`、`danmakuOrder`、`danmakuPrefetch`、`danmakuPrefetchLead` |
| DNS / 源 / 搜索 | `safeDns`、`dnsProvider`、`jsRuntime`、`pyRuntimeAddr`、`filterAds`、`searchNoise`、`searchNoiseMode` |
| 缓存 | `cacheDir`、`cacheQuotaGb`、`cacheEvictMode`、`danmakuCacheQuotaMb`、`danmakuCacheEvictMode`、`ffmpegPath` |
| 安全 / 网络 | `authToken`、`corsOrigins`、`rateLimit`（`parse`/`proxy`/`windowSec`）、`trustProxy` |
| 出站代理 | `proxy{url,connectTimeoutMs}`、`playViaProxy` |
| 模型转发 | `llmRelay.enabled`（`server/host/src/shared/routes/LlmRelay.java`） |

- `authToken` / `corsOrigins` 都是**环境变量优先**（`MEOW_AUTH_TOKEN` / `MEOW_CORS`，
  `ApiServer.java` 的 `authTokenExpected()` / `corsAllowList()`）；`GET /api/policy`
  回包摘掉 `authToken`、只回 `authRequired`（`handlePolicy()` 里的 `p.remove("authToken")`）。
- **只有 `policy.json` 的 `proxy{url}` 是应用级出站代理**（HTTP/SOCKS5，一次管住后端所有出站）；
  `config.sites.json` 里的 `proxy` 是 CatVod 配置格式的按 host 代理表，宿主不读它。
  `hosts` / `doh` 属于站点配置表，也不读进 `policy.json`。
- `playViaProxy` 只影响原生播放器；桌面版没有原生播放器桥，它在桌面上是空开关
  （见[网络出口](./network-egress.md) §8）。

::: warning 插件 `inject` 不覆盖手填值
桌面插件宿主在插件就绪后把地址写进 `policy.json` 的指定 key（manifest 的
`inject.target` / `key` / `value` 带 `{appData}` / `{port}` 占位）。
默认**不覆盖已有的非空值**；manifest 声明 `force: true` 时只覆盖**另一个本机插件**
留下的地址（`127.0.0.1` / `localhost`），用户手填的局域网地址照样保留
（`client/apps/desktop/src-tauri/src/plugins.rs` 的 `inject_value()`）。
「装了插件却还在用旧地址」时先看 policy 里是不是被手填值占着。
:::

## 四、写入与落盘

| 数据 | 存在哪 | 写入时机 | 注意 |
|---|---|---|---|
| 播放进度 | localStorage 权威 + 后端 `state-progress.json` 副本 | 播放器每 5 秒心跳；切集 / 换线 / `pagehide` / 卸载各补一次 | 同集只前进；换线路 `ep_url` 变即允许写入 |
| 历史 | localStorage | 点封面就建条目；播放页首次有效进度（`pos >= 1`）时补进度与元信息 | 快看完（`pos > dur - 10`）清掉进度，避免下次直接跳片尾（`PlayView.vue`） |
| 收藏 | localStorage | 操作时立即写，再异步推后端副本 | 推失败不回滚 |
| 观看统计 | localStorage | 随心跳累加播放器给的 `watched` 墙钟增量 | **不能用 `pos` 差**：心跳 5 秒，差值恒为 5，会被当成 seek 丢掉 |
| 搜索词 | localStorage | 搜索时写入，最多 20 条（`searchHistory.ts` 的 `MAX` 常量） | — |
| 弹幕服务、DNS、源运行时等设置 | `policy.json` | 设置页改一项调一次 `POST /api/policy` | 按 key 合并 |

5 秒心跳在 `VideoPlayer.vue` 的 `onTimeUpdate`（`>= 5` 才发）；进度节流落盘时
`notify:false`，不触发 WebDAV 上传（`history.ts`），否则播放全程每 5 秒就 PUT 一次整份历史。

**偏好（prefs）只走 localStorage**（键 `meow.prefs`），后端 `state-prefs.json` 只同步
`StateRoutes.STATE_PREFS_SYNC` 白名单里的 19 个键；`STATE_PREFS_SKIP` 只有声明、全仓无读取点——
**不要拿它当防护网**，白名单才是。

### 4.1 迁移

老版本存在 localStorage 的散装键由 `prefs.ts` 的 `migrate()` 一次性搬进 `meow.prefs`
（`LEGACY` 表），`autoNext` / `timeBadgeMode` 两个改过语义的字段也在同一处归一，
并顺手删掉旧键。`migrateDanmakuDefaults()` 单独处理「停在旧默认值」的弹幕偏好。
迁移/判断必须读**原始对象**而不是合并过 `DEFAULTS` 的结果——合并后字段恒有值，
`if (out.x === undefined)` 会变成死代码。

### 4.2 清理

```bash
# 可以删，会自动重建（建议先退出应用，避免任务跑到一半）
rm -rf ~/.local/share/com.meow.tv/data/{cache,posters,jars}
rm -f  ~/.local/share/com.meow.tv/data/{site-health.json,scrape-cache.json}
# 不能删
# config.sites.json  policy.json  library.json
# state-progress.json  state-favorites.json  state-prefs.json
```

`cache/tasks.json` 删了不会丢分片，但「未下完」列表会空；想保留续传入口就别删。

设置页没有「一键清 `cache/video`」：离线缓存在「我的缓存」逐条删；「存储 → 清空本地缓存」
只清浏览器 Cache Storage 与 sessionStorage，**不碰** `data/posters` 与 `data/cache`
（`SettingsView.vue` 的 `clearLocalCache()`）。后端有 `DELETE /api/posters`（统计/清空），
设置页未接入；弹幕缓存走「存储」区的清过期 / 全清（`clearDanmakuCache()`）。

## 五、备份与恢复

**手动备份**：退出应用后整份拷走 `{appData}/data`，不可再生成的状态都在里面
（`config.sites.json`、`policy.json`、`state-*.json`、`library.json`）。
前端 localStorage 里的东西（收藏、观看进度、AI Key、WebDAV 凭据、更新令牌）**不在 `data/`**，
换机或重装要重填。

**设置页 → WebDAV**（你自己的 WebDAV，与项目服务器无关，`stores/sync.ts`）：

| 内容 | 远端路径 | 语义 |
|---|---|---|
| 历史 | `history.json` | 并集合并，不覆盖 |
| 搜索词 | `search-history.json` | 并集合并 |
| 设置快照 | `backups/prefs-<ts>.json` | 时间点快照，保留最近 `MAX_SNAPSHOTS`=10 份；内容相同则跳过 |
| 片库配置（可选） | `library.json` | 只带 name/type/base/user/root/domain，**明确不含密码** |

- 快照里的 prefs 已经剥掉敏感字段（`prefs.ts` 的 `SECRET_PREF_KEYS`：`llmApiKey` / `updateToken`），
  导出 JSON 与上传走同一个 `redactPrefs()`。
- 还原设置用 `restoreSnapshot()`（`prefsOnly`），只还原设置，不动历史/收藏/源；
  历史由 `restoreHistoryFrom()` 按字段合并。
- 离线缓存与片库**文件**不在任何备份通道里。

## 六、片库没有 VOD 的 `site/vod_id`

片库用固定键让同一套 `saveProgress/applyResume` 直接复用：

| 字段 | 片库取值 | 例 |
|---|---|---|
| `site` / 历史 `siteName` | `__library__` / 「片库」 | — |
| `vod_id` | `<库id>\|<剧目录>`（`LibraryView.play()` 写） | `libmwpo31pz\|武林外传` |
| `ep_url` | 相对库根的**文件**路径 | `武林外传/01.mp4` |
| 续播入口 | `HistoryView.open()` 按 `site==='__library__'` 特判，重建 `#/play/__library__?library=…&file=…` | — |

切集时 `vod/id` 必须带进 query（`PlayView.switchEpisode` 的片库分支），否则换集后进度落到
另一条 key 上；历史卡片的「详情」则跳回片库目录 `#/library?lib=…&path=<剧目录>`。

## 七、改这块之前

| 要改什么 | 先看 |
|---|---|
| 新增一个状态文件 | `DataPaths`（勿自拼路径）+ 备份页 + 是否需要进 WebDAV 备份 |
| 改进度写入频率 | 播放器心跳、`saveProgress` 节流、后端 `ep_at` 合并三处；顺带检查观看统计的 `watched` 口径 |
| 改 `policy.json` 键名 | 后端读取、设置页、插件 manifest 的 `inject.key` 三方同步 |
| 加可删缓存 | 维护清理入口 + 文档；别让「清缓存」碰到历史与收藏 |

## 相关

- 备份与恢复（用户向）：[备份与恢复](/guide/backup)
- 数据目录结构（代码）：`server/host/src/shared/core/DataPaths.java`
- 片库与离线缓存：[片库与离线缓存](./library-cache.md)
