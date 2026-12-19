# 文档站

仓库门面的静态站点，VitePress 构建，部署在 GitHub Pages。

## 内容从哪来

| 内容 | 位置 | 维护方式 |
|---|---|---|
| 首页、指南、生态、参考 | `site/docs/**` | 手写 |
| 技术文档 | `site/docs/dev/**` | 手写，与 GitHub 共用同一份文件 |
| 更新日志（`docs/reference/changelog.md`） | 由 `site/scripts/sync-docs.mjs` 生成 | 不提交，构建前从 `CHANGELOG.md` 重建 |
| Logo | `client/brand/`（源） | 构建前由 `sync-docs.mjs` 复制到 `docs/public/` |

当前产品只有 **Linux 桌面版**；历史多端页面已删除。
技术文档正文都在 `site/docs/dev/`；仓库的 `docs/` 只放索引与阶段性快照。

## 改功能时要同步哪些页

更新日志是自动生成的，不要手改；其余页面都是手写的。

| 改了什么 | 要同步的页面 |
|---|---|
| 安装包 / 系统要求 / 插件下载 | `guide/pc.md`、`guide/quick-start.md`、`reference/downloads.md`、`reference/compatibility.md` |
| 本地插件、端口回退、插件清单 | `ecosystem/plugins.md`、`ecosystem/plugin-manifest.md`、`ecosystem/plugin-source.md`、`dev/plugin-system.md` |
| 源包格式（`spider` / `sites` / `parses` / `lives` …） | `ecosystem/source-format.md`、`guide/source-pack.md`、`dev/config-system.md` |
| 导入选项（`mode` / `onConflict` / `replaceSpider`） | `guide/source-pack.md` |
| 播放 / 转码 / 投屏 / 弹幕 | `guide/playback.md`、`dev/playback.md`、`dev/casting.md`、`dev/danmaku.md` |
| 片库 / 离线缓存 | `guide/library.md`、`dev/library-cache.md`、`dev/library-local-browse.md` |
| 直播 | `guide/vod-live.md`、`dev/live.md` |
| AI 助手 / MCP | `guide/ai.md`、`guide/automation.md`、`dev/ai-assistant.md` |
| 数据目录 / 备份 / 升级 | `guide/backup.md`、`guide/upgrade.md`、`dev/data-state.md` |
| 版本号 / 构建 / 发版 / CI | `deploy/README.md`、`dev/build-release.md`、`reference/downloads.md` |
| 已知缺陷新增或修复 | `reference/limits.md`、`guide/faq.md` |
| 能力状态 / 排期变更 | `reference/roadmap.md`、`reference/compatibility.md` |
| 端 / 设备 / 尺寸判据 | `dev/device-adaptive.md`（唯一真源）、`dev/frontend.md` |
| 重构 / 搬域拆分 | `dev/refactor-playbook.md`（判据与步骤唯一真源）+ 对应层 `README.md`（文件清单、bind 模式与触层表） |
| 新增或移除用户可见能力 | 首页 `FeatureGrid.vue`、`guide/what-is-tv.md` 的 `CapabilityGrid.vue` |

未列出的 `dev/*.md` 按主题就近挂到上面某一行，不要让它谁都不挂。

## 硬事实去哪核对

手写页里的数字必须能对上代码，不要凭印象。

| 事实 | 核对位置 |
|---|---|
| 插件端口与回退 | `server/plugin-manifests/*.manifest.json` |
| 后端默认端口 | `server/plugin-manifests/apiserver.manifest.json`、`server/host/src/shared/ApiServer.java` |
| 显式路由 | `server/host/src/shared/ApiServer.java` 的 `handleInner()`（`call()` / `callInner()` 是站点动作分派，不是路由表） |
| 前端路由 | `client/apps/web/src/router/index.ts` |
| 弹幕默认优先级 | `server/host/src/shared/ApiServer.java` 的 `DANMAKU_PRIORITY` |
| 插件清单字段 | `client/apps/desktop/src-tauri/src/installer.rs`、`site/docs/ecosystem/plugin-manifest.md` |
| 构建单元与产物 | `deploy/units.json`、`deploy/scripts/release-linux.sh` |
| 版本号位置 | `deploy/scripts/bump-version.sh` |
| 分层依赖门禁 | `deploy/scripts/check-deps.mjs`（规则见 `dev/architecture.md` 第九章；0=干净 1=违规 2=环境错，`verify.sh` 已含） |
| 符号索引 | `deploy/scripts/code-map.mjs` → `tmp/code-map.json`（gitignore，不入库） |
| 子目录 README 归属 | `components/settings/`、`components/play/` 归 `components` 层，`composables/play/` 归 `composables` 层，**不另起 README**（随父层维护） |
| 数据目录 | `server/host/src/shared/core/DataPaths.java`、桌面 `lib.rs` 的 `resolve_app_data()` |
| 各层文件放哪 / 触层表 | 各层 `README.md`：后端 `server/host/src/shared/{routes,core,sources}/`；前端 `client/apps/web/src/{api,stores,views,components/player}/` |

## 引用代码的写法

技术文档引用代码一律写「文件路径 + 符号名」（如 `ApiServer.java` 的 `call()`、
`dmUpgrade.ts` 的 `isSafeDanmakuSwap`），行号最多放在括号里当辅助提示。

**不要新增裸行号引用**：行号是绝对坐标，代码一改就漂。需要定位时给一条 `grep` 命令。

技术文档里引用其他技术文档用站内相对路径（`./api-contract.md`）；引用仓库里的其他文件
（如 `deploy/README.md`）要写 GitHub 地址——迁移后不再有自动改写。
删掉页面时，必须同时清掉导航（`site/.vitepress/config.mts`）和正文里的交叉链接。

## 本地开发

```bash
cd site
pnpm install
pnpm run dev        # 会先跑一次 sync，再起 dev server
# http://localhost:5173/TV/
```

`base` 是 `/TV/`，本地访问也要带这个前缀。

## 构建

```bash
cd site
pnpm run build      # 产物在 site/.vitepress/dist
pnpm run preview    # 本地预览产物
```

构建会检查死链：指向不存在页面的相对链接会直接失败。
构建末尾还会跑 `scripts/check-anchors.mjs` 校验站内 `#片段`（VitePress 自己不查）。
坏一个锚点即 exit 1；单独跑用 `pnpm run check:anchors`。

## 部署

`.github/workflows/pages.yml`：

- 触发：**push 到 `main`**（`site/**` 合并即重建），也可在 Actions 页面手动 dispatch。
  发布与站点部署已解耦，**tag 不触发**。
- 构建 → `upload-pages-artifact` → `deploy-pages`
- 更新日志页只列「已有发版资产」的版本；未发布版本由页面自身过滤，
  不需要靠 tag 控制构建时机。
