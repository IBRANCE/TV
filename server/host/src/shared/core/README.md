# core/ — 领域逻辑与运行时状态层

## 这层是干什么的

不掺 HTTP 协议的领域实现与运行时状态，**源文件 30 个（不含本 README）**（2026-12-17 实测）：转码 `Transcode.java`、片库缓存 `VideoCache.java` / `Library.java` / `LibraryRoots.java`、jar 挂载 `Jars.java` + `Dex2Jvm.java` / `DexJvmFix.java`、抓取 `Scrape.java`、配置抓取与源包定位 `ConfigFetch.java` / `ConfigText.java`、搜索缓存 `SearchCache.java`（按源缓存，有结果 2 小时 / 空结果 3 分钟两档 TTL）、投屏 `Cast*.java`、观测 `LogBuffer` / `TraceStore` / `MetricStore` / `Trace`、安全 `Privacy.java` / `UrlSafety.java`、封面 `PosterStore`，以及配置路径真源 `DataPaths.java`。三个域设施各管一段，别混：

- **`Doh.java`（DNS 出口）**：DoH 解析 + provider 表（内置名 ali/dnspub/360/google/cloudflare 或完整 URL）+ 拿到 IP 之后的按 IP 直连配套（SNI 工厂、主机名校验、`dialHttps`）。`policy.safeDns` 统一开关；调用方是 `core/UrlSafety`、`core/Scrape`、`routes/ImageRoutes` 与 `ApiServer`（`/api/dns/resolve`）。**只给视频代理用是错的**——系统 DNS 坏了时，图片代理与刮削会一起挂。
- **`Outbound.java`（出站代理）**：`policy.json` 的 `proxy`（socks5/http + connectTimeoutMs）统一进出，`Jars` / `Scrape` / `VideoCache` / `Transcode` 共用；与 DoH 是两件事，不要合并。
- **`HeaderPass.java`（请求头透传）**：无状态纯函数，`FORBIDDEN_HEADERS`（host / range / connection … 代理自己定的头不给覆盖）+ `parseHeaderMap`。调用方只有 `ApiServer` 的分片预取与分片代理两个 handler。**Range 绝不能透传**：分片请求的 Range 由播放器每一跳各自给，透传旧的会 416。

## 依赖谁、禁止依赖谁

- **允许**：`platform/`（实测 3 个文件：`CastReceiver` / `Jars` / `MemoryExchange` 用了 HttpServer / Bridge / Headers）、`org.json`、JDK。
- **禁止**：import `routes.`（机检规则 `deploy/scripts/check-deps.mjs`；实测 **0 处代码引用**——`ConfigFetch.java` 的 javadoc 里提到 `routes.ConfigRoutes`，剥注释后不算）；不要在本层发 HTTP 响应/拼路由——那是 routes 层的事。

## 新增一个领域类放哪

- 与站点实现有关 → 先看是不是该进 `sources/`（原生源判据见 `sources/README.md`）。
- 一般领域逻辑/状态 → `core/<域>.java`，4 空格缩进、大括号同行、`private static` 工具方法、常量全大写（AGENTS §2.1）。
- 三种现成样式照抄，别自创第四种：
  - **无状态纯函数** → 照 `HeaderPass.java`：`final class` + private 构造 + 全 static，可单测。
  - **有状态 + policy 可调** → 照 `SearchCache.java`：默认值只放类加载期，policy 真值在 `initAfterArgs()` 后由 `reloadTtl()` 之类载入（静态块早于 `--data-dir` 解析，AGENTS §4.7）。
  - **需要 HTTP 栈 / 出站设施** → 照 `ConfigFetch.java` 的 `interface Host { Out fetch(…); String resolveUrl(…); }`，由主类注入；**不新增第二份 fetchText**。
- **凡是读配置/写文件的代码必须走 `DataPaths`**，不要写相对路径（AGENTS §4.4）。
- 搬出 `ApiServer.java` 的域照 `CacheRoutes` 的模式：状态随域迁走，站点注册表（SITES/API/EXT）不迁；处理逻辑进 `routes/<域>Routes.java`，纯领域实现与本层状态留在 `core/`。

## 改典型需求触层表

| 需求 | 触层 |
|---|---|
| 改转码/分片判据 | `core/Transcode.java` + `routes/CacheRoutes.java`（转码不能拿首次响应判成败，须轮询等分片，AGENTS §4.9）|
| 改片库下载/Range/续传 | `core/VideoCache.java` + `routes/CacheRoutes.java`（判据见 site/docs/dev/library-cache.md）|
| 改 dex→jvm 转换链 | `core/Dex2Jvm.java` + `DexJvmFix.java`（new-instance 修补不能删，AGENTS §4.12）|
| 改 DoH 解析 / provider 表 / 按 IP 直连 | `core/Doh.java`（开关 `policy.safeDns`；调用方 `core/UrlSafety` / `core/Scrape` / `routes/ImageRoutes` / `/api/dns/resolve`）|
| 改出站代理（socks5 / http） | `core/Outbound.java`（`policy.proxy`）+ `core/Jars` / `core/Scrape` / `core/VideoCache` / `core/Transcode` 调用方 |
| 改请求头透传名单 | `core/HeaderPass.java` + `ApiServer` 的分片预取/分片代理 handler（Range 不许透传）|
| 改搜索缓存 TTL/容量 | `core/SearchCache.java`（policy 注入见 `reloadTtl` / `initCapacity`）|
| 改配置抓取/GitHub 加速/配置表快照 | `core/ConfigFetch.java`（HTTP 栈经 `bind(Host)` 注入，不新增 fetchText）|
| 加读配置的新代码 | `core/DataPaths.java` 为唯一路径入口（§4.4）|
