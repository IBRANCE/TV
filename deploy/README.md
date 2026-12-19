# 部署与发版（Linux 桌面版）

> **本文是构建、打包、发布的唯一操作入口。**
> 设计/实测细节见 `site/docs/dev/build-release.md`、`site/docs/dev/testing.md`。
> 本文与其它文档冲突时，**以本文的操作步骤为准**；与脚本冲突时，**以脚本为准**。

当前只发 **Linux x86_64 桌面版**：Tauri 2 壳 + 内置 Vue 前端 + 本地插件。其它平台与
容器形态不再提供安装包。源包（spider jar / 站点配置）不在仓库，也不进 Release。

---

## 零、发布路径

> ## 🚀 发版统一走 CI：Actions → `release` → **Run workflow**。
> ## 🧪 本地 `release-linux.sh` 只做离线构建与本机验收，产物不上传。
> ## 🚫 不要主动运行 `release.yml`：每次发版都要维护者明确同意。

| | 本地 `release-linux.sh` | GitHub Actions `release.yml` |
|---|---|---|
| 定位 | 离线构建、本机验收 | **唯一发布路径** |
| 产物 | `release/v<版本>/`（本地留档） | **draft** Release（tag `v<版本>`） |
| 触发 | 不受限制，随时可跑 | 维护者明确要求后手动 dispatch |
| 不建 Release | 是 | 勾选 `dry_run=true` 时是 |
| 单次耗时 | 视插件而定，几分钟 | 数十分钟，要盯 |

---

## 一、环境

| 依赖 | 版本 | 用途 |
|---|---|---|
| Node | 22+ | 前端、drpy 打包 |
| pnpm | 11.9.0（`packageManager`） | workspace 安装与构建 |
| Rust | stable | Tauri 壳 |
| JDK | 21+ | `javac --release 21` 编译 apiserver |
| 系统 `java` | JRE 21+ | **运行时**依赖，不打包 JRE |
| zip / sha256sum | 发行版自带 | 插件 zip 与清单 |

Debian/Ubuntu 的 Tauri 构建依赖：

```bash
sudo apt-get install -y libwebkit2gtk-4.1-dev libayatana-appindicator3-dev \
  librsvg2-dev patchelf build-essential zip
```

> 构建、插件打包、版本号、自检与开发实例脚本全部是 bash，不需要 PowerShell。

---

## 二、本地一键构建 / 验收（非发布路径）

> 本地产物只用于本机安装验证，不上传；正式发版见 §七。

```bash
# 全量：完整门禁 → web → 单测 → deb → Arch 包 → 插件 → packages.json → release/v<版本>/
bash deploy/scripts/release-linux.sh

# 只看会执行什么
bash deploy/scripts/release-linux.sh --plan

# 只出桌面包（deb + Arch 包，不构建插件）
bash deploy/scripts/release-linux.sh --skip-plugins

# 复用已有 web/dist（仍跑单测）
bash deploy/scripts/release-linux.sh --skip-web

# 工作区有未提交改动时显式放行（产物不对应 HEAD，不推荐）
bash deploy/scripts/release-linux.sh --allow-dirty

# 指定版本守卫的基线清单（默认自动找 release/v*/packages.json 里最新的）
bash deploy/scripts/release-linux.sh --baseline release/v0.0.3/packages.json
```

**默认要求工作区干净**：产物的 `SHA256SUMS.txt` 与 Release 说明都应对应一个确定的
commit；脚本会打印 HEAD，分支不是 `main` 时给出警告。

官方资产完整性：默认要求 `deploy/units.json` 里 `official: true` 的插件都在产物里
（当前 `apiserver,node,drpy,pyrt,ffmpeg`），缺了直接失败；`danmu-api` 是可选增强件
（AGPL 上游不入库），可以缺席。新增官方插件只改 units，不用再改脚本里的列表。
确需放宽用 `--allow-missing-plugins`，或用 `TV_RELEASE_REQUIRE=<ids>` 显式覆盖。

产物：

```
release/v<版本>/
├── TV_<版本>_amd64.deb
├── tv-<版本>-1-x86_64.pkg.tar.zst   # 仅 Arch 系构建机（有 makepkg）产出
├── apiserver-<版本>.zip
├── drpy-<版本>.zip
├── pyrt-<版本>.zip
├── ffmpeg-<版本>.zip
├── node-<版本>.zip
├── packages.json
└── SHA256SUMS.txt
```

插件是否齐全取决于构建机：danmu 需要不入库的 AGPL 上游源码（公开构建按设计不产出），
pyrt 需要 Python，ffmpeg 需要联网下载（可用 `FFMPEG_SHA256` 或 `${BIN_URL}.sha256`
校验；两者都没有时会明确警告）。未安装 danmu 时应用用内置爱奇艺/腾讯直连，播放不受影响。
非必需插件失败只警告，不阻断 release；`units.json` 里 `required: true` 的单元
（当前 `apiserver` / `node` / `drpy`）失败会中止。

打包完成后会跑 `verify-payloads.sh --artifact-dir` 做产物对账：zip 里文件是否真在、
内容是否与源码一致。这一步失败说明载荷契约或构建脚本漂了，不要上传。

---

## 三、分步构建

### 3.1 桌面 deb

```bash
bash client/apps/desktop/build-linux.sh
```

内部顺序：

1. `pnpm --filter @tv/web build`
2. `server/build-plugin-linux.sh`：`javac --release 21` → fat jar + `VERSION`
3. `pnpm tauri build --target x86_64-unknown-linux-gnu --bundles deb`
4. 断言 deb 存在

可用环境变量跳过阶段：

```bash
SKIP_PLUGINS=1 bash client/apps/desktop/build-linux.sh        # 只出壳
TV_SKIP_WEB_BUILD=1 bash client/apps/desktop/build-linux.sh # 复用 web/dist
```

产物：`client/apps/desktop/src-tauri/target/x86_64-unknown-linux-gnu/release/bundle/deb/*.deb`。

### 3.2 Arch / Omarchy pacman 包

```bash
bash deploy/scripts/build-arch-pkg.sh                     # 产物写到 release/v<版本>/
bash deploy/scripts/build-arch-pkg.sh --out /path/to/out  # 指定输出目录
bash deploy/scripts/build-arch-pkg.sh --pkgrel 2          # 同版本重打包
```

- 只能在 **Arch 系（Omarchy）** 上跑：依赖 `makepkg` + `fakeroot`，只支持 x86_64。
  Debian/Ubuntu 构建机没有这些工具时，`release-linux.sh` 会自动跳过，不影响 deb 发版。
- 打包内容与 deb 一致：`/usr/bin/tv-player`、`/usr/share/applications/TV.desktop`、
  hicolor 图标；元数据由 `deploy/arch/PKGBUILD.in` 生成（依赖名已映射为 Arch 包名，
  Java 用虚拟包 `java-runtime>=21`）。
- 安装：`sudo pacman -U release/v<版本>/tv-<版本>-1-x86_64.pkg.tar.zst`。
  这是系统级安装；只想装到用户目录时仍可用 `install-local.sh`（见 §十）。

### 3.3 本地插件

```bash
bash deploy/scripts/build-plugins-linux.sh
bash deploy/scripts/build-plugins-linux.sh --only apiserver,drpy
SKIP=danmu,ffmpeg bash deploy/scripts/build-plugins-linux.sh
```

顺序与脚本都来自 `deploy/units.json` 的 `plugins` 数组（唯一真源），不再维护第二份映射。
产物在 `server/build/plugins/<id>/`。

| id | 脚本 | 必需 | 说明 |
|---|---|---|---|
| `apiserver` | `server/build-plugin-linux.sh` | ✅ | fat jar + `VERSION` |
| `node` | `server/build-plugin-node-linux.sh` | ✅ | 把构建机 node 复制进包（tool 型），drpy / 弹幕依赖 |
| `danmu` | `server/build-plugin-danmu-linux.sh` | ⭕ | AGPL 上游源码不入库，公开构建跳过；未装时内置直连兜底 |
| `drpy` | `server/build-plugin-drpy-linux.sh` | ✅ | Node 运行时 + `node_modules` |
| `pyrt` | `server/build-plugin-pyrt-linux.sh` | ⭕ | 依赖系统 `python3` + vendor 纯 Python 依赖 |
| `ffmpeg` | `server/build-plugin-ffmpeg-linux.sh` | ⭕ | 联网下载 Linux 静态版 |

加密 Guard 源所需的 Guard 支持包（unidbg + dex2jar）不随公开仓库分发，构建链也不产出；
宿主保留 `jvm.GuardShell` 识别与适配，找不到该支持包时对 Guard 源优雅降级（不崩、提示不可用）。

### 3.4 插件 zip 与清单

```bash
bash server/build-release-linux.sh -o release/v<版本>
```

`packages.json` 是插件源清单（`index.json` 是兼容别名）。每个条目含
`version / display_name / platform / desc / size / sha256 / url / requires / hidden / lasttime`。

---

## 四、版本号

```bash
bash deploy/scripts/bump-version.sh --check
bash deploy/scripts/bump-version.sh --version x.y.z
```

覆盖 7 处：

- `client/package.json`
- `client/apps/web/package.json`
- `client/apps/desktop/package.json`
- `client/apps/desktop/src-tauri/tauri.conf.json`
- `client/apps/desktop/src-tauri/Cargo.toml`
- `client/apps/desktop/src-tauri/Cargo.lock` 的 `tv-player` 条目
- `server/plugin-manifests/apiserver.manifest.json`

`ApiServer.java` **不在清单里**：后端版本运行期读 `VERSION` 文件。
必须三段数字；禁止倒退。`Cargo.lock` 没同步时，脚本会给出 `cargo update` 的修法。

---

## 五、载荷契约

`deploy/payloads/<id>.json` 定义“某个插件的源码目录里哪些文件进包”。
`deploy/units.json` 的 `payload` 指向它；没有契约必须写 `payloadWhy`。

```bash
bash deploy/scripts/verify-payloads.sh --audit-only            # 静态审计
bash deploy/scripts/verify-payloads.sh --artifact-dir <dir>    # 产物对账
```

不变量：源目录里的每个文件必须被 `include` 命中，或被 `exclude` 明确排除。
两边都没命中的文件 = “谁都没管”，审计直接 FAIL。发版前必须对账，不能靠“我记得加了”。

新增文件时：

1. 普通运行期文件放在源目录，`include` 是整棵树时会自动进包。
2. 测试/私有源/缓存写进 `exclude`。
3. 跑 `verify.sh`（完整版；`--fast` 会跳过源目录审计），再跑对应构建脚本。

版本号照旧：契约看内容，不要求每次为载荷升版本；只有源码相对上一版有改动时才要求升版本。

---

## 六、自检

```bash
bash deploy/scripts/verify.sh          # 全检
bash deploy/scripts/verify.sh --fast    # 跳过源目录审计等耗时项
```

检查项：

1. `units.json` 可读
2. `units.json` 引用的构建单元脚本存在
3. 所有 `.sh` 与 `deploy/arch/PKGBUILD.in` 通过 `bash -n`
4. 载荷契约映射完整，源目录无未归属文件
5. 依赖方向门禁（`check-deps.mjs --strict`，前端/后端单向依赖）
6. 版本号 7 处一致
7. `AGENTS.md` / `README` / `docs/` / `site/docs/` 里的脚本路径存在
8. `docs/` 活跃文档都在 `00-目录索引.md` 登记
9. 已移除平台目录与容器化部署文件（`client/apps/{tv,ios,fnos}`、`deploy/docker`、`.dockerignore`）没有回流
10. `CHANGELOG.md` 首节与 `history.json` 首条版本号 = 当前版本
11. `build/` 下没有新增一次性脚本（只警告）

纯 bash 最小验证：

```bash
bash -n client/apps/desktop/build-linux.sh
bash -n deploy/scripts/build-plugins-linux.sh
bash -n server/build-release-linux.sh
cd client/apps/web && npx vue-tsc --noEmit && npx vitest run
```

---

## 七、发布（CI）

1. 确认版本号已提升（`bump-version.sh`）、`CHANGELOG.md` / `history.json` 已同步，
   改动已提交并 push 到 `main`（产物必须对应一个确定的 commit）。
2. Actions → `release` → **Run workflow**（ref 固定 `main`）。
   手动输入的版本号留空或与 `client/package.json` 一致，不一致直接失败。
   先验链路但不建 Release：勾选 **dry_run=true**。
3. 工作流依次执行：完整 `verify.sh` → 版本一致性 → 插件版本守卫（基线取上一个
   已发布 Release 的 `packages.json`）→ web 构建 → vitest → deb → 插件 + `packages.json`
   → 载荷对账 → Arch 包（`archlinux:base-devel` 容器里 `makepkg`）→ 汇总
   `SHA256SUMS.txt` 并上传 `tv-release` artifact。
4. 成功后创建 **draft** Release：tag `v<版本>`，`target_commitish` 绑定实际构建的
   commit，资产含 deb、pacman 包、插件 zip、`packages.json`、`SHA256SUMS.txt`。
   同一版本/tag 已存在时工作流会硬失败——要重发先 bump 版本号。
5. 下载 draft 资产核对 `SHA256SUMS.txt`；在干净机/新用户目录安装 deb 或 pacman 包，
   导入源包，确认 `/api/health` 与一条播放链路。
6. 核对后由维护者手动 **Publish**。`packages.json` 必须留在**公开** Release，
   客户端按固定名查找；缺失时官方插件源 404，设置页不会自动预置。

tag push 不触发发布，打 tag 也不发版；只想跑校验不建 Release，用 `ci.yml` 的
**Run workflow**。

> Linux 安装包不承诺应用内自动升级：新版 deb / pacman 包覆盖安装即可，数据目录保留。
> 应用内更新已移除，「本机插件」里的检查只服务插件清单。

---

## 八、常见失败

| 症状 | 原因 / 处理 |
|---|---|
| `缺少 javac` | 装 JDK 21+，不要只装 JRE |
| `java: not found` / 启动即失败 | 运行期需要系统 `java`；装 JRE 21+ |
| `javac --release 21` 报无效 | JDK 低于 21 |
| deb 没生成 | 看 `build-linux.sh` 的输出；`bundle.targets` 只配了 `deb` |
| Arch 包没生成 | 构建机不是 Arch 系，或缺 `makepkg` / `fakeroot`；在 Omarchy 上重跑 `build-arch-pkg.sh` |
| `drpy 插件缺 xxx.js` | 源目录文件缺失或被打包脚本排除；查 `deploy/payloads/drpy.json` |
| 插件列表为空 | 该版本 Release 还没上传 `packages.json`，或插件源地址错误；设置页不自动预置，点「填入官方源」或自备源 / 用「粘贴 JSON」 |
| `Cannot find module` | 前端依赖没装：`cd client && pnpm install` |
| `pwsh: command not found` | 当前构建、发版与开发脚本都不依赖 pwsh；检查是否还在调用旧 `.ps1` |

---

## 九、清理

```bash
# 开发用后端实例（只清自己启动的，默认保留 9979/9981）
bash server/host/dev-clean.sh
bash server/host/dev-clean.sh --apply --include-unregistered

# 构建缓存（可重建）
rm -rf server/build/.tmp server/build/plugins
rm -rf client/apps/web/dist
rm -rf client/apps/desktop/src-tauri/target
```

`release/`、`tmp/`、`server/build/`、`node_modules/`、`target/` 都不入库。
临时文件按 `tmp/<YYYY-MM-DD>-<主题>/` 归集，不要写到工作区外。

---

## 十、本机安装（Omarchy / Arch）

Omarchy 是 Arch 系，不能直接 `apt install` deb。有两种装法：

**系统级（推荐，进 pacman 数据库）**：用发布产物里的 pacman 包，依赖由 pacman 解析：

```bash
sudo pacman -U release/v<版本>/tv-<版本>-1-x86_64.pkg.tar.zst
```

**用户级（不改系统、不需要 sudo）**：用本地安装脚本把 deb 解包到 `~/.local`：

```bash
# 用已有 deb 安装（默认找 release/v<版本>/TV_*_amd64.deb 或 target/bundle/deb）
bash deploy/scripts/install-local.sh

# 全量重编译（web + deb + 所有本地插件）再安装
bash deploy/scripts/install-local.sh --build

# 只安装，不启动应用
bash deploy/scripts/install-local.sh --no-restart

# 指定 deb
bash deploy/scripts/install-local.sh --deb release/v<版本>/TV_<版本>_amd64.deb
```

`--build` 会依次跑 `build-linux.sh`（web + deb）、`build-plugins-linux.sh`（按 units.json 构建全部插件）、
`build-release-linux.sh`（zip + packages.json），然后安装。默认不带 `--build` 时只安装已有产物。

安装位置：

- `~/.local/bin/tv-player`
- `~/.local/share/applications/TV.desktop`
- `~/.local/share/icons/hicolor/*/apps/tv-player.png`
- 数据目录：`~/.local/share/com.tv.player`（首次从换品牌前的旧 identifier 目录 `com.*.tv` / `com.*.player` 复制迁移，旧目录保留）

脚本会停止正在运行的 `tv-player`（含换品牌前的 `*-player` 进程）及其插件进程，安装后默认重启应用并等 `/api/health`。
