# 构建与发版

只有一条交付链：**Linux x86_64 桌面版**（Tauri 2 壳 + 内置 Vue 前端 + 本地插件）。
完整命令与常见失败见仓库根的 `deploy/README.md`；这一页讲结构、机制与 CI 关系。

## 一、链路总览

| 步骤 | 命令 | 产物 |
|---|---|---|
| 桌面壳（含后端插件） | `bash client/apps/desktop/build-linux.sh` | `client/apps/desktop/src-tauri/target/x86_64-unknown-linux-gnu/release/bundle/deb/*.deb` |
| 本地插件 | `bash deploy/scripts/build-plugins-linux.sh` | `server/build/plugins/<id>/` |
| 插件 zip + 清单 | `bash server/build-release-linux.sh -o release/v<版本>` | `<id>-<版本>.zip` + `packages.json` |
| 本地一键构建（非发布路径） | `bash deploy/scripts/release-linux.sh` | `release/v<版本>/` |

- `build-linux.sh` 四步顺序固定：`pnpm --filter @tv/web build` → `server/build-plugin-linux.sh`
  （apiserver fat jar + `VERSION`）→ `pnpm tauri build --target x86_64-unknown-linux-gnu --bundles deb`
  → 断言 deb 存在。`SKIP_PLUGINS=1` 只出壳；`TV_SKIP_WEB_BUILD=1` 复用已有
  `client/apps/web/dist`（dist 不存在时直接失败，不会静默出一份旧前端）。
  tauri 命令带 `--config '{"build":{"beforeBuildCommand":null}}'`：`tauri.conf.json`
  的 `beforeBuildCommand` 会再跑一次 `pnpm build`，重复构建既慢又会让单测/发版测到不同产物。
- 打 zip 与写 `packages.json` 走 `server/build-release-linux.sh`，只依赖 `zip` + `node`。
  发版主链路与开发实例脚本全部是 bash，构建/发版不再依赖 PowerShell。
- `release-linux.sh` 默认要求 git 工作区干净（`--allow-dirty` 显式放行）、打印 HEAD，
  然后按「完整 `verify.sh` → 版本校验 → 插件版本守卫 → 构建 web → vitest → deb →
  Arch 包（有 `makepkg` 时，否则跳过）→ 插件 → 清单 → 载荷产物对账 → SHA256SUMS」执行。**单测在 web 构建之后**，
  保证 `legacy-compat` 读到的是本次 dist。
  其他开关：`--plan`、`--skip-plugins`（只出桌面包：deb + Arch 包）、`--skip-web`（复用 dist，仍跑单测）、
  `--baseline <packages.json>`、`--allow-missing-plugins`。
  它**不** commit / tag / 推送，也不上传 —— 发布节奏由维护者控制。
- **运行期依赖系统 Java 21+**（安装包不打包 JRE）。`javac --release 21` 只锁构建期字节码版本，
  免得构建机的 JDK 版本绑架运行时门槛。

## 二、唯一真源：`deploy/units.json`

加一个构建单元 = 只改这一个文件，脚本与 workflow 都读它。

| 段 | 内容 |
|---|---|
| `chains` | 只有 `pc_linux` 一条：`client/apps/desktop/build-linux.sh`，runner `ubuntu` |
| `plugins` | 六个插件单元，**数组顺序就是执行顺序**（`apiserver` 最慢，放最前） |
| `index` | `server/build-release-linux.sh`：打 zip + 生成 `packages.json` |
| `version` | `deploy/scripts/bump-version.sh` |

`plugins` 每个单元直接声明自己的 `.sh` 脚本，不再维护「id → 脚本」的第二份映射：

| id | 脚本 | 必需 | 说明 |
|---|---|---|---|
| `apiserver` | `server/build-plugin-linux.sh` | ✅ | fat jar + `VERSION` |
| `node` | `server/build-plugin-node-linux.sh` | ✅ | 把构建机 node 复制进包（tool 型） |
| `danmu` | `server/build-plugin-danmu-linux.sh` | ⭕ | AGPL 上游源码不入库，公开构建跳过；`units.json` 的 `note` 会打印原因 |
| `drpy` | `server/build-plugin-drpy-linux.sh` | ✅ | Node 运行时 + `node_modules` |
| `pyrt` | `server/build-plugin-pyrt-linux.sh` | ⭕ | 依赖系统 `python3` + vendor 纯 Python 依赖 |
| `ffmpeg` | `server/build-plugin-ffmpeg-linux.sh` | ⭕ | 联网下载 Linux 静态版 |

每个单元还声明**发布元数据**，`build-release-linux.sh` 与 `install-local.sh` 都从这里读，
不再在脚本里硬编码第二份：

| 字段 | 作用 |
|---|---|
| `artifactId` | `packages.json` 的键 + `build/plugins/` 目录名（`danmu` → `danmu-api`） |
| `displayName` / `desc` | 进 `packages.json` |
| `hidden` | `true` 的条目不在「本机插件」可安装列表里（`node` / `ffmpeg`） |
| `requires` | 构建 id；写清单时自动映射成 `artifactId` |
| `official` | 官方 Release 必须带上该资产（缺了发版失败）；`required` 只表示构建失败是否阻断 |

加密 Guard 源所需的 Guard 支持包（unidbg + dex2jar）**不随公开仓库分发**，构建链也不产出；
宿主保留 `jvm.GuardShell` 识别与适配，缺少该支持包时 Guard 源优雅降级（不崩、提示不可用）。

**必需单元失败即中止**（`apiserver` / `drpy`）；非必需失败只警告，继续出其余插件，
并打印该单元在 `units.json` 里的 `note`（danmu 会说明“AGPL 不随公开构建 + 内置直连回退”）。
`requiresPlugins` 表达插件间依赖（如 danmu 依赖 `node` 运行时）。

改完跑自检（纯 bash）：`bash deploy/scripts/verify.sh`。它检查：
units.json 可读、单元脚本存在、所有 `.sh` 过 `bash -n`、载荷契约映射完整（`--fast` 跳过源目录审计）、
版本号 7 处一致、`CHANGELOG.md` 首节与 `history.json` 首条版本同步、文档里引用的脚本路径存在、
`docs/` 文章都在索引里、已移除的平台目录没有回流、`build/` 下没有新增一次性脚本（只警告）。
发版（`release.yml`）与本地 `release-linux.sh` 跑的都是**完整版**，不用 `--fast`。

## 三、载荷契约：`deploy/payloads/<id>.json`

契约回答一个问题：**某个插件的源码目录里，哪些文件应该进分发包？**
以前每个端各写一份「复制哪些文件」的清单，清单漂移就会静默漏文件；现在收敛成一份，
`units.json` 的 `payload` 指向它。没有契约的单元必须写 `payloadWhy` 说明原因
（apiserver 全量编译、ffmpeg 单文件这类）。

不变量：**源目录里的每个文件，要么被 `include` 命中，要么被 `exclude` 明确排除**；
两边都没命中的文件等于「谁都没管」，审计直接 FAIL。

```bash
bash deploy/scripts/verify-payloads.sh --audit-only            # 静态审计，verify.sh 每次都会跑
bash deploy/scripts/verify-payloads.sh --artifact-dir <dir>    # 产物对账：zip 里文件是否真在、内容是否与源码一致
```

## 四、版本号与插件版本线

```bash
bash deploy/scripts/bump-version.sh --check           # 校验一致性
bash deploy/scripts/bump-version.sh --version x.y.z  # 一次改齐
```

**纯 bash**，覆盖 7 处：三个 `package.json`（client / web / desktop）、
`tauri.conf.json`、桌面 `Cargo.toml`、`Cargo.lock` 的 `tv-player` 条目、
`server/plugin-manifests/apiserver.manifest.json`。硬规则：三段数字、**禁止倒退**、
写盘后脚本自己回读校验（`Cargo.lock` 没同步时会给出 `cargo update` 的修法）。

**`ApiServer.java` 不在清单里**：后端版本运行期读 `VERSION` 文件
（`server/build-plugin-linux.sh` 从 manifest 取值写出去）。版本一旦写进源码，
按源码 hash 的构建缓存每版都失效。

**插件版本是独立线**：`drpy` / `pyrt` / `danmu-api` 的版本在各自的
`server/plugin-manifests/*.manifest.json` 里，`ffmpeg` 的版本写在
`server/build-plugin-ffmpeg-linux.sh` 里，都和壳版本无关。
**改了插件源码必须同时升插件版本**——客户端只按版本号判断更新，改了内容不升版本 =
用户永远收不到。本地预检：

```bash
bash deploy/scripts/check-plugin-versions.sh --changed-ids drpy,pyrt \
  --version <壳版本> --baseline <上一版 packages.json>
```

`deploy/scripts/detect-changed-plugins.sh` 相对上一个已发布 tag（`v*`，
兼容历史的 `release-v*`）算出「源码有改动的单元集」（含源目录、打包脚本、
manifest 与载荷契约），输出 units 构建 id。
`release-linux.sh` 自动跑它，并从 `release/v*/packages.json` 里找最新一份作基线；
`release.yml` 则从上一个已发布 Release 下载 `packages.json`。
`--version` 缺省读 `client/package.json`，`danmu` / `danmu-api` 两种 id 都会归一。

## 五、清单与命名

- 插件源清单叫 **`packages.json`**，`index.json` 只是兼容别名——寻址顺序见
  `installer.rs` 的清单解析与设置页 `SettingsView.vue`。**资产名不能改**：客户端按常量
  `MANIFEST_ASSET_NAME` 找它，改名等于让所有客户端看不到更新。
- 每个条目含 `version / display_name / platform / desc / size / sha256 / url / requires / hidden / lasttime`；
  `display_name` / `desc` / `hidden` 来自 `deploy/units.json`（**不**从 CHANGELOG 取），
  `platform` 按构建机架构映射为 `linux-x64` / `linux-arm64`；
  下载侧要求 `sha256` 非空并校验，不匹配不落盘，只接受 `http(s)`。
- 一键编排会在 `release/v<版本>/` 里生成 `SHA256SUMS.txt`；`hidden: true` 的条目
  （如 `ffmpeg` / `node`）不出现在「本机插件」的可安装列表里。
- 官方插件源指向「最新 Release 的 `packages.json` 资产」（前端
  `client/apps/web/src/api/pluginSource.ts` 的 `DEFAULT_PLUGIN_SOURCE`）。**不自动预置**：
  最新 Release 可能还没上传该资产，预置只会让首开看到 404；设置页改为空源引导，
  由「填入官方源」按钮显式加入。
  它只服务插件清单；**应用内更新已移除**，Linux 安装包不承诺自动升级——新版 deb
  覆盖安装即可，数据目录保留。
- 构建缓存按源码 hash，这正是「版本号不进源码、运行期读 `VERSION`」的原因；
  dex2jar 转换缓存另有自己的版本后缀（`Dex2Jvm` 产出带 `-fix1`，改转换链时才递增），
  细节见 [源运行时矩阵](./source-runtimes.md)。

## 六、CI 与本地

| workflow | 触发 | 做什么 |
|---|---|---|
| `pages.yml` | push 到 `main`，或手动 dispatch | 构建 VitePress 文档站并部署 GitHub Pages |
| `release.yml` | **仅手动 dispatch** | Linux 单链：deb + Arch 包 + 插件 zip + `packages.json`，并建 **draft** Release |
| `ci.yml` | PR 到 `main`，或手动 dispatch（不监听 push） | 版本 / 前端 / 部署自检 / 桌面壳 / 后端 / dex2jar / drpy |

**发版只走 `release.yml`**：本地 `release-linux.sh` 保留用于离线构建与本机验收，
产物不上传。`release.yml` 的步骤：从 `main` checkout 并记录 commit → 解析版本
（手动输入的 `version` 必须与 `client/package.json` 一致，留空读文件）→
`bump-version.sh --check` → **完整** `verify.sh` → 下载上一版 `packages.json` 作基线 →
插件版本守卫 → `pnpm --filter @tv/web build`（`legacy-compat` 测试要读 `dist`）→
`npx vitest run` → `build-linux.sh`（`SKIP_PLUGINS=1` + `TV_SKIP_WEB_BUILD=1`）→
`build-plugins-linux.sh`（`SKIP=danmu`：上游源码不入库）→
`build-release-linux.sh --require <units 里 official:true 的插件，当前 apiserver,node,drpy,pyrt,ffmpeg>` →
`verify-payloads.sh --artifact-dir` → 收 deb / zip / 清单 → Arch 容器
（`archlinux:base-devel` + `makepkg`）打 pacman 包 → 汇总 `SHA256SUMS.txt` 并上传
`tv-release` artifact → 建 **draft** Release（tag `v<版本>`，`target_commitish`
绑定实际构建的 commit）。**draft 不会自动发布**，维护者核对资产后手动 Publish。
同一版本/tag 已存在时发布会硬失败，重发需先 bump 版本号。

不要写成「打 tag 即发版」——tag push 不触发任何发布流程。只想验 CI 链路、
不产生 Release：dispatch 时勾选 `dry_run=true`；只想跑校验用 `ci.yml` 的
**Run workflow**。

## 七、硬约束

- **不要在 `units.json` 之外加构建单元**（脚本数组、workflow 步骤、文档枚举都别再抄一份）。
- **公开 Release 不允许出现源包**：`spider*.jar`、真实 `config.sites.json`、解密产物。
- **dex2jar 只带 13 个 jar**（白名单在 `deploy/scripts/fetch-dex2jar.sh` 的 `KEEP_JARS`）。
  裁剪判据是「`Dex2jarCmd` 可达性」的静态判断，所以另有 `deploy/scripts/smoke-dex2jar.sh`
  用真实夹具跑一遍转换兜底——少一个 jar 的症状是 `ClassNotFoundException`，只在用户导入源包时炸。
- **Guard 支持包不随公开仓库分发**：加密 Guard 源所需的 unidbg + dex2jar 组件不在构建链里，
  公开构建不产出对应插件。宿主保留 `jvm.GuardShell` 识别与适配，缺少支持包时优雅降级
  （不崩、提示该源不可用）。不要再把它塞回 apiserver 插件。
- 产物落 `release/v<版本>/`，中间文件落 `tmp/<日期>-<主题>/`，两者都不入库。

## 八、相关

- 完整命令、产物结构与常见失败：仓库根 `deploy/README.md`
- 验收与测试：[测试与验收](./testing.md)
- 版本兼容门槛：[版本兼容矩阵](/reference/compatibility)
- 源包导入规则：[导入源包](/guide/source-pack)
