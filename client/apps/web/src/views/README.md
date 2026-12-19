# views/ — 页面组装层（最高层）

## 这层是干什么的

路由页面组件，**17 个 `<域>View.vue`**（2026-12-19 实测）：`HomeView` / `SearchView` / `DetailView` / `PlayView` / `LiveView` / `PodcastView` / `LibraryView` / `SettingsView` / `FavoritesView` / `HistoryView` / `CategoryView` / `AiView` / `LogsView` / `DiagnosticsView` / `MeView` / `OfflineView` / `ExternalPlayView`。只做页面级组装与交互编排，业务封装在 api/stores，可复用 UI 在 `components/`（设置分区在 `components/settings/`，播放域界面在 `components/play/`）。

## 依赖谁、禁止依赖谁

- **允许**：一切下层——`@/api`、`@/stores`、`@/components`、`@/composables`、`@/compat`、`@/utils`、`@/trace`。路由表在 `src/router/`。
- **禁止**：views 之间互相 import（`check-deps.mjs` 连**同层**一起判）；页面公共部分下沉 `composables/`（组合逻辑）或 `components/`（UI），不要在别的 View 里本地复制一份。**存量例外 2 处**：`MeView.vue` 内嵌 `HistoryView` / `FavoritesView`（「我的」页把两个子页当 tab 用），已在 `WHITELIST` 放行、待架构裁定（改 props 或下沉 `components/`）；不要再新增。
- 端/设备判据不得自造 `innerWidth < N` / UA 判断，用 `formOf()` / `isWideLayout()` / `data-*` 选择器（AGENTS §4.14 红线）。

## 新增一个页面放哪

- 新页面 → `views/<名>View.vue`（PascalCase）+ `src/router/` 注册 + `App.vue` 导航挂点。
- 页面骨架复用 `composables/` 现有钩子（`useCardCols` / `useConfirm` / `useSwipeTabs` …）；新弹层 `Teleport to="body"`（否则被 sticky 顶栏压住，§4.14）。
- 页面里的大块（如设置里一个 section）→ 优先做成 `components/<域>/…` 子组件，View 只留骨架与编排。两个已完成的样板：`SettingsView.vue`（1,082 行）拆成 `components/settings/` 的 **15 个分区组件 + 8 个共享状态模块**（`prefsState` / `policyState` / `pluginState` / `connState` / `sourceState` / `egressState` / `aboutState` / `common`）；`PlayView.vue`（2,525 行）的策略与副作用下沉 `composables/play/` 的 **14 个模块**（`lineSwitch` / `transcode` / `audioRoute` / `castState` / `libraryPlay` …），界面块下沉 `components/play/` 的 **8 个组件**（`PlayErrorState` / `SilentHintBar` / `PlayToastBar` / `CastPanel` …）。

## 改典型需求触层表

| 需求 | 触层 |
|---|---|
| 新页面 | `views/<X>View.vue` + `src/router/` + `App.vue` 导航 |
| 改设置里某域选项 | `components/settings/<X>Section.vue` + `stores/prefs.ts` +（涉后端）`api/` 对应域 |
| 改搜索结果排序/聚合 | `api/searchRank.ts` / `stores/searchAffinity.ts` + `SearchView.vue` 展示层 |
| 改首页推荐/榜单 | `HomeView.vue` + `api/index.ts`（fetchHome/fetchCategory）+ 后端对应源 |
| 改播放页组装（不放策略） | `PlayView.vue` 骨架 + `composables/play/`（策略/副作用）+ `components/play/`（界面块），判据见 `site/docs/dev/refactor-playbook.md` |
