# api/ — 后端协议封装层

## 这层是干什么的

前端唯一与后端 HTTP 说话的地方，**19 个模块**（2026-12-18 实测）：`index.ts` 是门面（后端地址解析、`request`、站点/搜索/详情等通用端点，2,882 行），其余按域分文件（`library` / `health` / `liveMerge` / `logs` / `privacy` / `sourceProbe` / `playExtras` / `gitAccel` / `networkRetry` / `pluginSource` / `searchRank` / `changelog` / `backendProfile` / `nativeBridge` / `playerEvents` / `browserSniff` / `mpv`），契约类型集中在 `types.ts`。`browserSniff` / `mpv` 不走后端 HTTP，而是封装桌面端 Tauri 命令（真浏览器解析 / 原画外置窗口），放这里是因为播放页只允许经 `@/api` 接触原生能力。

## 依赖谁、禁止依赖谁

- **允许**：`@/compat`、`@/utils`、`@/trace`（横切观测）。
- **禁止**：import `stores/`、`views/`、`components/`（目标分层规则，见 `site/docs/dev/architecture.md`）。
- 唯一保留的类型例外：`index.ts` 里 `import type { HistoryItem } from "../stores/history"`（只借类型，运行期擦除，门禁不计）。
- 运行期引用已清零（#4）：需要 prefs/历史的地方一律**调用方传参**（如 `importConfig` 的 `gitAccel`、`fetchChangelogHistory` 的 `accel`）；`searchAffinity` / `githubToken` 已整体下沉 `stores/`。

## 新增一个 API 封装放哪

- 新后端端点 → 语义属某域就写进对应域文件（如片库相关 → `library.ts`），不属现有域 → 新建 `api/<域>.ts`，**不要**再往 `index.ts` 塞（它已 2,800+ 行）。
- 后端返回结构 → 类型先补进 `types.ts`（跨域共享）或域文件内（仅本域用）。
- 播放结果字段换算（毫秒→秒）**只许**在 `playExtras.ts` 做（`skipWindowFrom` / `startAtFrom` / `subTracksFrom`，AGENTS §4.5），组件里不要再各算一遍。

## 改典型需求触层表

| 需求 | 触层 |
|---|---|
| 后端加了新端点 | 后端显式路由表（`server/host/src/shared/` 的 routes 或 `ApiServer.java`）+ `api/<域>.ts` 加封装 + 类型 |
| 改播放结果字段（skips/subs/position） | 后端 `normalizePlay`（毫秒）+ `playExtras.ts` 换算 + 消费组件 |
| 改后端地址来源 / 端口协商 | `index.ts` 的 base 解析链（localStorage `meow.api` → boot_info → VITE_API_BASE → 同源，AGENTS §4.6）|
| 改 GitHub 加速 / 令牌 | `gitAccel.ts` + `stores/githubToken.ts`（调用方在插件源 / 插件面板）|
