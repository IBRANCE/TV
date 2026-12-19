# stores/ — 全局状态层

## 这层是干什么的

跨页面共享的持久/运行时状态，**20 个模块**（2026-12-17 实测）：偏好（`prefs.ts`）、历史（`history.ts`）、收藏（`favorites.ts` / `favUpdates.ts`）、弹幕偏移（`dmOffset.ts`）、主题（`theme.ts`）、站点/app 状态（`app.ts`）、线路健康与偏好（`lineHealth.ts` / `linePref.ts` / `liveHealth.ts`）、自动缓存（`autoCache.ts`）、同步（`sync.ts`）、搜索使用偏好（`searchAffinity.ts`，从 `api/` 下沉）、令牌（`githubToken.ts`，从 `api/` 下沉）等。多数是**模块级单例**（导出函数 + 内部 state，如 `dmOffset.ts`），只有 `app.ts` 用 Pinia（`defineStore` 实测只此一处）。

## 依赖谁、禁止依赖谁

- **允许**：`@/api`、`@/compat`、`@/utils`，以及 store 之间互相引用（`prefs.ts` 是最常被依赖的中心）。
- **禁止**：import `views/`、`components/`；不要为了取状态把组件逻辑搬进来。
- 没有 `index.ts`，一律按文件引用（`@/stores/dmOffset`），不要建桶文件。

## 新增一个 store 放哪

- 新全局状态 → `stores/<域>.ts`；先问：只有单页用？→ 放该 view/composable，不进 stores。
- 持久化键名沿用现有前缀风格；读/写后端走 `@/api`，不要在本层直接 `fetch`。
- 偏好类状态统一挂 `prefs.ts`（DEFAULTS + 持久化都在那一处），不要另起持久化通道。

## 改典型需求触层表

| 需求 | 触层 |
|---|---|
| 改弹幕偏移/时间轴 | `stores/dmOffset.ts` + `components/player/danmaku.ts` + 后端 `server/host/src/shared/routes/DanmakuRoutes.java` |
| 加一个用户偏好 | `stores/prefs.ts`（DEFAULTS + 持久化）+ `SettingsView.vue` 对应 section + `tokens.css`（涉外观）|
| 换肤/主题 | `src/styles/tokens.css` + `stores/theme.ts` + `index.html` 首帧脚本，**三处必须一致**（AGENTS §4.8：不许 JS 行内写变量）|
| 改历史/收藏的合并与裁剪 | `stores/history.ts` / `favorites.ts` + 后端 `routes/StateRoutes.java` 的契约字段 |
