# components/player/ — 播放器域

## 这层是干什么的

播放面与播放策略，**源文件 12 个（不含本 README）**（10 个 `.ts` + 2 个 `.vue`，2026-12-17 实测）：`VideoPlayer.vue`（主体，hls.js / FLV 懒加载）、弹幕渲染 `danmaku.ts`、弹幕本地缓存 `danmakuStore.ts`（IndexedDB）、弹幕补全 `dmUpgrade.ts` / 密度 `dmHeat.ts` / 质量 `dmQuality.ts`，以及 `bufferPolicy` / `playbackPolicy` / `playError` / `mediaKind` / `idleCursor` / `RateSelect.vue`。

## 依赖谁、禁止依赖谁

- **允许**：`@/api`（`playExtras` / `playerEvents` / `nativeBridge` / 门面）、`@/stores`（`prefs` / `dmOffset` / `skipMarks`）、`@/compat`、`@/utils`、`@/composables`、`@/trace`。
- **禁止**：import `views/`（components 不得依赖 views）。设备/形态判据走 `compat/`（§4.14），不自造宽度 / UA 判断。

## 新增一个播放相关模块放哪

- 纯策略/阈值（可单测）→ 本目录 `<名>.ts` 纯函数文件（照 `dmUpgrade.ts` 的样式：从 VideoPlayer 抽逻辑，换回归门禁）。
- UI 小控件 → 本目录 `<名>.vue`（照 `RateSelect.vue`）；不属播放域的通用组件放 `components/common/`。
- 后端交互 → 走 `@/api` 现有域文件，不在本层直接 `fetch`。

## 改典型需求触层表

| 需求 | 触层 |
|---|---|
| 改弹幕规则/渲染 | `danmaku.ts`（渲染）+ `dmUpgrade.ts`（补全/沿用）+ `stores/dmOffset.ts` + 后端 `server/host/src/shared/routes/DanmakuRoutes.java` |
| 改缓冲/起播策略 | `bufferPolicy.ts` / `playbackPolicy.ts`（阈值抽在纯函数里）|
| 改换线/播放错误处理 | `playError.ts` + `stores/linePref.ts` / `lineHealth.ts` + `PlayView.vue` |
| 改字幕/清晰度/跳过 | `api/playExtras.ts`（毫秒换算唯一入口，§4.5）+ `VideoPlayer.vue` |
| 改快捷键/焦点/弹层 | `VideoPlayer.vue` + `composables/`；新弹层 `Teleport to="body"`（§4.14）|
