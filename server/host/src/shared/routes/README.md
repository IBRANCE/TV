# routes/ — 协议与路由分发层

## 这层是干什么的

按域拆出的 HTTP 端点 + 共用协议工具，**源文件 14 个（不含本 README）**（2026-12-17 实测）：`Api.java`（读 body / 解析 query / 发 JSON / 补 CORS 的无状态小工具，与 ApiServer 同名方法迁移期保持一致）、12 个域类 `CacheRoutes` / `ConfigRoutes` / `DanmakuRoutes` / `HealthRoutes` / `ImageRoutes` / `JarProxyRoutes` / `LibraryRoutes` / `LogRoutes` / `SearchRoutes` / `SourceProbeRoutes` / `StateRoutes` / `TraceRoutes`，以及 `LlmRelay.java`。不含站点注册表（`SITES` / `API` / `EXT` 和显式 equals 路由表仍在 `ApiServer.java`）。

## 依赖谁、禁止依赖谁

- **允许**：`platform.HttpExchange` / `platform.Headers`、`core.*`（DataPaths / Transcode / VideoCache / LogBuffer …；实测 15 处 `import core`）、`org.json`。
- **禁止**：import `ApiServer`（机检规则 `deploy/scripts/check-deps.mjs`；实测 **0 处代码引用**——11 个文件的 javadoc/注释里提到它，剥注释后不算）；需要站点数/调源等注册表能力时用 `bind(Host)` 回调解耦（照 `CacheRoutes.java` / `HealthRoutes.java` 的既有模式）。

## 新增一个端点放哪

- 固定端点必须写进 `ApiServer.handleInner()` 的**显式 equals(path) 路由表**（新域搬出后进该 Routes 类），排在 `/api/{site}/{action}` 站点分派**之前**，否则会被当成站点名去调类（AGENTS §4.3）。
- `/proxy`（无 `/api` 前缀）必须排在 `/api/proxy/` 兜底之前——jar 内 Proxy 类的握手点，顺序错了会拿到 `127.0.0.1:-1`（§4.3 实测坑）。
- 新路由模块 → 见下节「新增一个域 Routes 放哪」；域逻辑与状态自洽才拆，只有协议胶水别拆。
- CORS / 响应头规则改动 → `ApiServer.java` 的 `sendText` / `applyCors`（**唯一一份**：applyCors + no-store + >1KB gzip）。`routes/Api.sendJson/sendText` 经 `bindSender(Sender)` 委托主类，**不要在这里再写第二套响应语义**——2026-12-17 实测回归就是两套实现漂移导致的（弹幕域响应头丢 Cache-Control、4MB XML 不压缩）。

## 新增一个域 Routes 放哪（照 DanmakuRoutes / SearchRoutes 的 bind 模式）

- 新建 `routes/<域>Routes.java`：只放该域的处理逻辑与**域内状态**。显式 `equals(path)` 路由表项仍留在 `ApiServer.handleInner()`（三层顺序不动，AGENTS §4.3），Routes 类只被路由表调用。
- 注入固定三段式：`public interface Host { … }` 只声明本域真需要的主类能力 → `public static void bind(Host h)` 存静态字段 → 主类在 `initAfterArgs()` 里 `routes.XxxRoutes.bind(new routes.XxxRoutes.Host() { … })` 注入一次。
  - 出站连接 / 线程池 → 注入（照 `DanmakuRoutes.Host` 的 `openStream` / `pool` / `burst`；**池不能复刻**，复审刻会在后端顺延端口后各跑一份）。
  - 调源 / 站点表 → 注入（照 `SearchRoutes.Host` 的 `call(site, action, body)` 与 `siteKeys()` / `apiOf()` / `siteName()`）；不要在 routes 里自己加载 jar 或建实例。
  - 配置 / policy 快照 → 注入只读快照（`policy()` / `configTables()`），不要在 routes 里重读盘。
- 域内自有的内存状态（TtlCache、源/主机冷却表、in-flight 去重）**随域迁走**；多域共用的（policy 快照、站点表、共享池）留在主类。逐条判据见 `site/docs/dev/refactor-playbook.md`。

## 改典型需求触层表

| 需求 | 触层 |
|---|---|
| 新增站点端点 | `ApiServer.java` 显式路由表（或对应 Routes 类）+ 前端 `api/<域>.ts` |
| 新增片库/缓存端点 | `routes/CacheRoutes.java` + `core/VideoCache.java` / `Library.java` |
| 改源健康降级规则 | `routes/HealthRoutes.java`（30 分钟窗口判定都在这）|
| 改跨端进度/收藏同步 | `routes/StateRoutes.java` + 前端 `stores/history.ts` / `favorites.ts` |
| 改搜索聚合/异步任务/结果缓存 | `routes/SearchRoutes.java` + `core/SearchCache.java`（池/任务表/epoch 都在这）|
| 改 CatVod 配置出口/导入/多仓/多包 | `routes/ConfigRoutes.java` + `core/ConfigFetch.java`（抓取/表快照/jar 发现都在这）|
| 改弹幕协议/缓存 | `routes/DanmakuRoutes.java` |
| 改图片代理 | `routes/ImageRoutes.java` + `core/PosterStore.java`（按 IP 直连的 SNI 工厂在 `core/Doh.java`）|
| 改 `/proxy` 握手或 DASH 重写 | `routes/JarProxyRoutes.java` |
| 改源探测三层判据（探活→tab→列表→剧集→逐集播放） | `routes/SourceProbeRoutes.java`（判据说明见 architecture §6.3）|
| 改请求头透传白名单 | 本层只调用；名单与解析在 `core/HeaderPass.java` |
