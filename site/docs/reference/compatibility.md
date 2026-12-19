# 版本兼容矩阵

三样东西各自独立演进：**应用**、**插件**、**源包格式**。版本号对不上是正常的，别按「数字应该一致」判断装没装好。

## 三个版本号

| 版本 | 看哪 | 谁决定 |
|---|---|---|
| 应用 | 设置页底部（`vX.Y.Z`） | 壳与前端一起发布，由 `deploy/scripts/bump-version.sh` 统一改 |
| 插件 | 设置 → 本机插件 | `apiserver` 与应用同版；`drpy` / `pyrt` / `danmu-api` / `ffmpeg` 各走各的版本线 |
| 源包格式 | 不在界面显示 | 由配置字段决定，见下 |

## 应用 × 源包字段

当前桌面版内建支持下面所有字段；它们只决定「源包怎么写」，不需要对照旧版本号。

| 字段 / 能力 | 现状 | 不满足会怎样 |
|---|---|---|
| 顶层 `spider`（dex jar，URL 常带 `;md5;`） | 支持，统一入口是 `config.all.json` | 缺了且没有原生源时，`/api/health` 的 `ok` 为 `false` |
| 站点级 `jar` | 可选 | 不写时回退顶层 `spider` |
| `spiderJvm`（class 形态，JVM 优化/旧 jar 兼容） | 可选 | 不写时 JVM 端用顶层 `spider`，按需转成 class |
| JVM 的 dex→class 转换（`Dex2Jvm`） | 内建 | 导入期转一次并缓存；站点级 dex jar 在挂载阶段也会转 |
| 导入模式 `mode` / `onConflict` | 内建 | `mode` = `replace`（默认，整表换）/ `merge`（并进来）；`onConflict` 只对 `merge` 生效：`keep` / `replace` / `both` |
| `replaceSpider` | 内建 | 默认 `false`（保护用户手改的 jar 地址）；安装源包时传 `true`，否则本地旧 `spider` 优先、jar 站继续 `ClassNotFoundException` |
| `replaceTables` | 内建 | 默认 `false`：`replace` 模式下仍保留本地手改的 `parses` / `rules` / `hosts` 等表 |
| `dryRun` | 内建 | `true` 只回 diff 不写盘，设置页「预览」用它 |

判据在代码里：`Jars.java` 的 `jvmSpec()`（`spiderJvm` 优先，回退 `spider`）、
`Dex2Jvm.rewrite()`（导入期转换）与 `Dex2Jvm.convertLocal()`（站点 jar 挂载期转换）、
`ApiServer.java` 的导入处理与 `planSites()`（两种导入模式与冲突处理）。

::: warning 源包只需要 dex
`config.all.json` 里 `spider` 指 dex 即可，JVM 端导入时自己转 class，不需要两套 jar。
`spiderJvm` 只在你有现成 class jar、想跳过转换时用。
只给 dex 却跑在不做转换的旧 JVM 上，会拿 dex 去 `Class.forName` 并报 `NoClassDefFoundError`。
:::

## 应用 × 插件

| 插件 | 版本约束 | 其他约束 |
|---|---|---|
| `apiserver` | 与应用版本一致 | 启动依赖**系统 Java 21+**；随应用一起更新 |
| `drpy` | 独立版本线 | 依赖 `node` 运行时（清单里的隐藏条目，安装时按 `requires` 先装） |
| `pyrt` | 独立版本线 | 依赖系统 `python3`，构建机与运行机都要有 |
| `danmu-api` | 独立版本线 | 同样依赖 `node`；默认不自动启动；AGPL 上游不随公开构建分发 |
| `ffmpeg` | 独立版本线 | 片库 / 播放转码才需要 |

公开构建不包含 Guard 支持包；依赖它的加密源会提示「该源在当前构建不可用」，不影响其它插件与源。

- 清单（`packages.json`）里 `min_app_version` 不满足时，界面直接禁用下载按钮并说明原因，
  不会装上去再崩（判据 `installer.rs` 的 `version_ge()`）。
- zip 里没有 `manifest.json` 会被拒绝安装——`server/build-release-linux.sh` 打包时就会拦。

## 端支持

| 端 | 形态 | 状态 |
|---|---|---|
| Linux x86_64 | 桌面端：Tauri 2 壳 + 内置 Web 前端 + 本地插件进程 | ✅ 官方 deb |
| 其它平台 | — | ❌ 不发官方包 |

纯浏览器打开内置前端也不在支持范围内：没有插件进程就没有后端。

## 怎么判断自己能不能用

1. **看版本**：设置页底部
2. **看拦截提示**：插件下载按钮被禁用时，提示会写要求的最低应用版本
3. **看清单**：`packages.json` 里每个条目的 `min_app_version`
4. **试最小的**：先导入配置，能搜索就说明源包与当前版本匹配；`/api/health` 的
   `configuredSites` 与 `implementedSites` 能看出「配置里有几条、真正加载了几条」

## 升级路径

| 场景 | 建议 |
|---|---|
| 桌面版内升级 | 下载新版 deb 覆盖安装，数据目录保留；见 [升级与迁移](/guide/upgrade) |
| 从旧版配置迁到 `config.all.json` | 重新导入一次，让 JVM 在导入期完成 dex→class 转换 |
| 降级 | 装回旧 deb；降级前先备份数据目录（新版本可能写过新字段，见 [备份与恢复](/guide/backup)） |

::: tip 版本号不齐不用管
「应用 0.0.x + drpy 0.1.x」这种组合是正常的。
强行对齐会让每次改前端都要重发几十 MB 的后端包（以 `packages.json` 的 `size` 为准）。
:::

## 相关

- 下载安装包：[下载与版本](/reference/downloads)
- 升级步骤与迁移：[升级与迁移](/guide/upgrade)
- 导入选项与字段：[导入源包](/guide/source-pack)、[源包与配置格式](/ecosystem/source-format)
- 实际版本记录：[更新日志](/reference/changelog)
