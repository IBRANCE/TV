# 重构拆分 playbook：从大文件里搬出一个域

> 四期真实搬移沉淀的纪律：`ApiServer.java` 的域逐个搬进 `routes/*Routes.java`
> （22,210 → 11,894 行，2026-12-19 实测）、`SettingsView.vue` → `components/settings/`
> （9,636 → 1,082 行，15 个分区组件 + 8 个共享状态模块）；播放页按同一判据把策略与
> 界面块下沉到 `composables/play/` + `components/play/`。
> 搬移的目标是「行为不变，文件变小」：搬移 diff 里出现逻辑改动，就算失败。

## 1. 搬出判据（动刀前先答四个问题）

对照 `routes/CacheRoutes.java` 与 `routes/DanmakuRoutes.java` 的 javadoc（判据原文就在那）：

1. **只依赖哪些公共设施？** 域代码只依赖 `core.*`（DataPaths / VideoCache / Trace …）、
   `platform.HttpExchange` 和无状态 HTTP 小工具（`routes/Api.java`）→ 可搬；
   还要碰站点注册表（SITES/API/EXT）或主类私有方法 → 先切依赖，切不动就别搬。
2. **状态跟不跟着走？** 域内自有的运行时状态（如弹幕域的内存 TtlCache、源/主机冷却表、
   in-flight 去重）**全部随域迁走**，不留一半在主类；多域共用的公共设施快照
   （policy、config.sites 表、DoH 出站、共享线程池）留在主类，经回调注入。
3. **鉴权在哪层？** 鉴权在 `ApiServer` 的 `handle()` 入口统一做过了，搬出的 Routes 类
   **不重复鉴权**；且 routes/ 不得 import `ApiServer`（机检规则，见 `deploy/scripts/check-deps.mjs`）。
4. **路由表项谁持有？** 显式 equals(path) 路由表项留在 `ApiServer.handleInner()`（AGENTS §4.3
   三层顺序不动），Routes 类只放处理逻辑；主类需要回调域外能力时用 `bind(Host)`
   回调解耦（照 `HealthRoutes` / `SourceProbeRoutes` 既有模式）。

前端同理：分区组件只吃「本域状态模块 + 无状态工具」——`components/settings/` 的
`prefsState.ts` / `policyState.ts` / `pluginState.ts` / `common.ts` 等 8 个状态模块，不反向 import
`views/SettingsView.vue`（依赖方向永远是子 → 父的拆出物）。

## 2. 步骤清单

1. **安全网先行**：搬前确认 `npx vitest run` / `npx vue-tsc --noEmit` 全绿；后端跑
   `bash server/build-plugin-linux.sh` 确认可编译。安全网红着不动刀。
2. **基线抓样**：搬前抓行为基线——后端把域内每个端点的真实响应存到
   `tmp/<日期>-<主题>/baseline/`；前端把涉及页面的挂载冒烟（`tests/views/`、
   `tests/sfc-template.test.ts`）跑一遍留记录。
3. **一域一批**：一批 diff 只搬一个域，搬移 diff 里**只有移动与 import 调整**，
   不做重命名、不做格式化、不收紧逻辑。
4. **编译/挂载测试 + 响应比对**：搬完立刻重跑安全网；后端逐端点重放并 diff 基线
   响应（方法、字段、错误码都要对上）；前端重跑挂载冒烟。
5. **测试锚点同步**：`tests/` 里 import 自被搬文件的路径跟着改；控件级 testid
   一个都不少（SettingsView 拆分后全部控件 testid 原样保留，靠冒烟测试对账）。
6. **文档同步**：指向旧位置的文档引用（architecture.md 触层表、各域文档）改到新位置。

## 3. 反例禁区

- **搬移 diff 混入逻辑改动**：「搬的时候顺手修一下」→ 禁止。修 bug 单独开一批，
  否则响应比对失败时分不清是搬坏了还是改坏了。
- **半耦合硬拆**：域和主类互相咬着（双向调用、共享可变字段）就硬搬 → 会产出
  需要回调七八个主类成员的畸形 Host。先解耦，或明确降级为「暂不搬」。
- **跨域状态硬搬**：把别域也在读写的状态搬进本域 → 另一个域就得 import 进来，
  依赖方向立刻倒置。公共状态留主类（或独立成 `core/` 模块），经 bind/参数注入。
- **routes 反向依赖**：`routes/*` 引用 `ApiServer` 会被 `check-deps.mjs` 机检拦下，
  需要注册表能力一律走 `bind(Host)`。

## 4. 真实案例

- 后端搬域：`server/host/src/shared/routes/DanmakuRoutes.java`（javadoc 写明
  为什么能干净搬出 + bind(Host) 注入清单）；接线在 `ApiServer.java` 的
  `routes.DanmakuRoutes.bind(...)` 与 `handleInner()` 的显式路由表；判据同源见
  `routes/CacheRoutes.java`。
- 前端拆页：`client/apps/web/src/components/settings/`（15 个分区组件 +
  `prefsState` / `policyState` / `pluginState` / `connState` / `sourceState` /
  `egressState` / `aboutState` / `common` 共 8 个共享模块），主文件
  `client/apps/web/src/views/SettingsView.vue`（1,082 行）。
- 前端拆页（播放）：`client/apps/web/src/composables/play/`（策略与副作用：`lineSwitch` /
  `transcode` / `audioRoute` / `castState` …）+ `components/play/`（界面块：`PlayErrorState` /
  `SilentHintBar` / `CastPanel` …），主文件 `client/apps/web/src/views/PlayView.vue`。

## 5. 相关文档

- 架构与触层：[architecture](./architecture.md)
- 测试与验收：[testing](./testing.md)
