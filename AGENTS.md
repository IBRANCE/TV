# AGENTS.md

给在本仓库里改代码的 AI 代理 / 贡献者看的**操作手册**。
产品介绍与安装见 [README.md](README.md)；构建发版细节见 [deploy/README.md](deploy/README.md)。

> **本文件只写两种东西**：①不看就会做错的判据与禁区；②改完怎么验。
> 长解释、设计理由、历史沿革在 `site/docs/dev/`，这里只给指针。
> 判断标准：这一段删掉后，代理会不会踩坑？不会 → 删掉。
>
> 本仓库是公开库，只支持 Linux x86_64 桌面版；不要引入其它平台分支或私有源约定。

---

## 指令优先级

1. 维护者当次指令 > 本文件 > 仓库里的其他文档
2. 本文件与 `site/` 文档冲突 → **以 `site/` 文档为准**
3. 本文件与代码冲突 → **以代码为准**，然后顺手修正本文件

任何数字、行号、命令，三秒能验证的先验证再写。

---

## 〇、仓库长什么样

| 目录 | 是什么 | 能不能改 |
|---|---|---|
| `client/apps/web/` | Vue 3 + Vite 前端（被桌面壳内置） | ✅ 主战场 |
| `client/apps/desktop/` | Tauri 2 壳 + 插件管理 + 内置 MCP；出 Linux deb + Arch pacman 包 | ✅ |
| `server/host/` | JVM 宿主（`ApiServer.java` + `routes/` + `core/` + `sources/`）+ `android.*` stub | ✅ |
| `server/drpy/` | drpy 外挂 Node 运行时（打成插件用） | ✅ |
| `server/pyrt/` | Python 源运行时（打成插件用） | ✅ |
| `server/plugin-manifests/` | 本地插件 manifest **4 份**（apiserver/drpy/pyrt/danmu-api；node、ffmpeg 由构建脚本生成） | ✅ |
| `server/host/libs/` | 公开依赖 jar。`spider.jar` / 真实站点配置 **不入库**，由源包导入 | ⚠️ 只读 |
| `deploy/` | 构建单元 `units.json`、载荷契约 `payloads/`、发版与校验脚本 | ✅ |
| `docs/` | 公开文档索引（入口 `docs/00-目录索引.md`）；正文都在 `site/docs/` | ✅ |
| `site/` | 文档站（VitePress）；**技术文档正文在 `site/docs/dev/`** | ✅ |
| `smoke/` | 冒烟脚本（桌面 MCP / 桌面端 / 投屏） | ✅ |
| `.agents/skills/` | 仓库内置 AI 技能；索引见该目录 `README.md` | ✅ |
| `research/upstream/` | 上游参考源码（**gitignore**） | ❌ 只读对照 |
| `release/` `tmp/` | 发版产物 / 临时文件，**都 gitignore** | ✅ 可随时删 |

**当前目标平台只有 Linux x86_64 桌面版**。历史多端目录与发版链已删除；
`compat/` 只剩 `web` / `tauri` 两种壳身份与 `narrow` / `compact` / `desktop` 三种窗口档位，
不要据此扩写平台文档，也不要重新引入旧平台分支。

### 0.1 产物与临时文件放哪（★ 不要写到工作区外）

| 你要做什么 | 放哪 | git |
|---|---|---|
| 发版产物（deb、pacman 包、插件 zip、`packages.json`） | `release/vX.Y.Z/` | 忽略 |
| 中间产物、一次性脚本、抓包、调试截图 | `tmp/` | 忽略 |
| 有长期价值的分析结论 | 写进 `site/docs/` 现有文档，**不要新建** | 入库 |
| 某模块的长期说明 | 该模块目录下的 `README.md` | 入库 |

不要写 `../xxx`、不要写同级目录、不要用系统临时目录（`/tmp`）。
**判断标准：下次还要用它吗？** 要 → 归到对应目录并入库；不要 → `tmp/`。

`tmp/` 新增内容一律进当天主题子目录：`tmp/<YYYY-MM-DD>-<主题>/`。

### 0.2 分支 / worktree 卫生

**单会话默认不建 worktree；多会话并行必须一会话一分支一工作树**。
单会话没被要求时在主工作区直接干，不要自己建；同时有 ≥2 个会话改同一仓库时，开工就建
`.worktree/<主题>` + `feat/<主题>-<会话短id>`，prompt 里写死“只改这个 worktree/branch”。

用 wt 开的活，收尾三件事：合入 main 当天做完，不要留给“下次”：

```bash
git worktree remove .worktree/<主题>
git branch -d feat/<主题>
git worktree prune
```

- **备份用 tag，不用分支**：`git tag backup/<说明>`。
- **worktree 脏时不要 `-f`**：先把活提交到分支（WIP 提交也行）再删。
- **不要 `git add -A`**：共享工作区只用 `git add <明确路径>` 或 `git add -p`。
- **脏工作区先 WIP 提交，再谈合并**；不要用 `stash` 跨会话传递未提交状态。

---

## 一、开工前

### 1.1 必读的文档

| 文档 | 读它解决什么 |
|---|---|
| [site/docs/dev/architecture.md](site/docs/dev/architecture.md) | 单端桌面骨架、路由、数据目录、ADR |
| [site/docs/dev/frontend.md](site/docs/dev/frontend.md) | 前端不可回退决策（违反会退回已修 bug） |
| [site/docs/dev/device-adaptive.md](site/docs/dev/device-adaptive.md) | 四层判据与负面清单；改 `innerWidth`、`pointer`、布局显隐前必读 |
| [site/docs/dev/refactor-playbook.md](site/docs/dev/refactor-playbook.md) | 拆域 / 拆页判据、步骤清单与反例；从大文件搬逻辑前必读 |
| [site/docs/dev/index.md](site/docs/dev/index.md) | 技术文档总索引；用户向问题看站点 `guide/` |

冲突裁决：接口契约 > 架构 > 前端/渲染 > 部署 > 背景。

> ★ **端/设备判据**：四层已收口在 `compat/{shell,deviceProfile,inputModality,deviceForm}.ts`。
> 官方只支持 `tauri` / `web` 两种身份；不要新增 `innerWidth < N`、UA 判断、`platform === '...'`
> 这类临时判据。新增判据先看 device-adaptive.md 与 §4.14。

### 1.2 环境自检

```bash
node -v                  # 需要 22+
pnpm -v                  # 需要 11.x
rustc -V                 # stable
java -version            # 需要 21+
python3 --version        # pyrt 插件与校验工具
```

Tauri 2 的 Linux 构建依赖（Debian/Ubuntu）：
`libwebkit2gtk-4.1-dev libayatana-appindicator3-dev librsvg2-dev patchelf build-essential`。

---

## 二、改代码的约定

### 2.1 代码风格（沿用现状，不要引入新工具）

- **前端**：单引号、**不写分号**、2 空格缩进、`<script setup lang="ts">`、组合式 API
- **后端**：4 空格缩进、大括号同行、`private static` 工具方法、常量全大写
- **Python 工具**：4 空格、`snake_case`
- **命名**：Vue 组件 PascalCase（`PlayView.vue`），工具模块 camelCase（`danmaku.ts`）
- **仓库没有 ESLint / Prettier**。不要引入，也不要顺手格式化未改动的文件——会污染 diff

### 2.2 注释只写“为什么”

```java
// ✅ 解释非显然的约束
// 静态块早于 main()，此时 --data-dir 还没解析，会静默落到 cwd/data。
// 所以多实例展开必须放在 initAfterArgs() 里。

// ❌ 复述代码
// 遍历 sites 数组
```

实测踩过的坑写进注释并标 `实测` / `踩过`，让下一个人不敢乱改。
**不要写历史**（“原来是这样，后来改成那样”）——那属于 commit message。

### 2.3 写测试

放在 `client/apps/web/tests/**/*.test.ts`（含 `tests/views/` 的页面挂载冒烟），
`describe` 用中文描述行为，用真实形状的数据。2026-12-19 实测 **212 个 `*.test.ts`**
（`tests/` 根 203 + `tests/views/` 9），另有 3 个辅助文件。

```bash
cd client/apps/web
npx vitest run                      # 全部
npx vitest run tests/prefs.test.ts  # 单文件
npx vue-tsc --noEmit                # 类型检查（必须 exit 0）
pnpm build                          # = vue-tsc --noEmit && vite build
```

**`vue-tsc` 不校验 SFC 标签配对**——批量改模板后它可能 exit 0，但页面已白屏。
改完 `<template>` 一定看一眼 dev server 日志里的 `Invalid end tag`。

### 2.4 改了就跑最小验证

```bash
# 后端：classes 是 javac 产物、不入库，改完源码必须重编译
bash server/build-plugin-linux.sh

# 起临时实例（不占 9979）
bash server/host/dev-serve.sh --data-dir tmp/<日期>-<主题>/inst
curl -s http://127.0.0.1:<PORT>/api/health
```

`/api/health` 的 `ok` = HTTP 活着 **且**（spider jar 或原生源）**且**站点表非空。
**单个源站失效不影响 `ok`**，别拿它判断“源挂了”。

---

## 三、绝对不要做

| 禁止 | 原因 |
|---|---|
| 代理不要自行 commit / tag / push | 提交与发版节奏由维护者控制；要提交/发版等明确指令 |
| **不要自行运行 `release.yml` 发版** | 发版由维护者明确触发（CI 构建）；普通 PR 只跑 `ci.yml` 校验 |
| 不要擅自上传安装包或发布产物 | 发版要维护者开口；上传前先说明产物与去向 |
| 不要杀端口上“看起来多余”的进程 | 可能是别人在测试。只停自己启动的，记 PID |
| 不要修改 `research/upstream/` | 只读对照 |
| 不要用 `reset --hard` 撤销 | 用 `git revert`——可能有他人未提交的改动 |
| 不要把 GraalVM native-image 当构建方案 | `Class.forName` 动态加载大量类，AOT 穷举不了反射入口 |
| 不要新增无入口的文档 | `docs/` 只留索引，正文进 `site/docs/` 并登记 |
| 不要把产物/临时文件写到工作区外 | 见 §0.1 |
| 不要使用旧产品名 | 产品名已统一 `TV`；包名 `com.tv.player` |
| **绝不把真实源包/配置/解密产物提交** | `spider.jar`、真实 `config.sites.json`、私钥与解密缓存都不进公开库 |

---

## 四、容易写错的硬事实

**改之前先验一遍。每条都给查法，不要凭记忆引用数字。**

### 4.1 版本号

**不要手动改，也不要逐个 grep 校验**（数字以 `bump-version.sh` 的清单为准）：

```bash
bash deploy/scripts/bump-version.sh --check          # 校验一致性
bash deploy/scripts/bump-version.sh --version x.y.z  # 一次改齐全部位置
```

当前覆盖 7 处：三个 `package.json`、`tauri.conf.json`、桌面 `Cargo.toml`、
`Cargo.lock` 的 tv-player 条目、`server/plugin-manifests/apiserver.manifest.json`。

`ApiServer.java` **不在清单里**：前后端版本号都已改成运行期读
`VERSION` 文件（见 [构建与发版](site/docs/dev/build-release.md)），这样按源码 hash 的构建缓存才能跨版本复用。

### 4.2 站点数：`grep -o` 不是 `grep -c`

```bash
grep -o 'SITES.put("' server/host/src/shared/ApiServer.java | wc -l   # 静态注册的站点
grep -o 'EXT.put("'   server/host/src/shared/ApiServer.java | wc -l   # 静态注册的 ext
curl -s localhost:9979/api/health                                     # 运行时真实值
```

`grep -c` 数的是**行数**，同一行写两个 `EXT.put` 会漏。
运行时真实数量看 `/api/health` 的 `sites`/`ext`——**它只从数据目录读配置**，
数据目录没有 `config.sites.json` 时退化成静态注册数；有配置时会多出一批
`Bili#2`…`Bili#6` 这类多实例站（`loadMultiInstances()` 动态补的）。

### 4.3 路由位置敏感（★ 顺序错了报错信息会误导人）

三层顺序不能动：

```
显式 equals(path) 路由          ← 在 handleInner()；新增固定端点必须写进这里
    ↓
保留前缀 404 / 前缀兜底          ← /api/state/、/api/transcode/、/api/proxy/ 等
    ↓
/api/{site}/{action} 站点分派   ← callInner()；不写进上面就会被当成站点名调类
```

- **路由表只在一处**：显式 equals 表在 `ApiServer.handleInner()`（约 1681 行起，
  覆盖到约 2644）；`call()` / `callInner()` 是 `/api/{site}/{action}` 的站点分派，
  **不是**路由表。
- **域逻辑搬、表项不搬**：处理逻辑在 `routes/*Routes.java`，显式 `equals(path)`
  表项仍留在主类 `ApiServer`；新域搬出后由表项调用该 Routes 类。

**两个必踩的坑**：

1. **`/proxy`（无 `/api` 前缀）必须排在 `/api/proxy/` 兜底之前**。它是 jar 内 `Proxy`
   类探测端口的握手点，正文恰为 `ok` 才把端口记成真实值；排错位置会让 Bili/Hxq
   永远拿到 `127.0.0.1:-1`。
2. **前缀兜底会把剩余段当路径参数**：`/api/health/` → 404、`/api/cache/` → 取本地文件。
   新端点不排在兜底前面就会得到 404 或“文件没缓存”。

行号每次改动都会漂，**引用前先 grep**。

### 4.4 端口与插件

| 插件 | 端口 | 备用 |
|---|---|---|
| apiserver | 9979 | 9980–9985 |
| drpy | 9330 | 9331–9334 |
| pyrt | 19331 | 19332–19335 |
| danmu-api | 9321 | 9322–9325 |

桌面 MCP：9339–9346，单端点 `POST /mcp`，工具名 `pc_*`。
进程信息文件只写 pid / version / app / 端口区间，**不含实际 MCP 端口**；
它由应用启动时覆盖，**pid 不能用来判断进程是否还活着**。

数据目录：`{appData}/data`；Linux 通常是 `~/.local/share/com.tv.player/data`。
**新增任何读配置的代码都走 `DataPaths`，不要写相对路径**。

公开壳与安装包**都不含** `spider.jar`；jar 由用户在应用内导入源包恢复。
**Guard 支持包与 guard-libs 不随公开库/发布物分发**：加密 Guard 源未装支持包时
必须优雅降级为「该源在当前构建不可用」，不能影响其它源。

### 4.5 播放结果字段：单位是毫秒

`PlayResult` 的 `skips / subs / position / qualities` 由后端 `normalizePlay` 产出，
**单位是毫秒**（CatVod 契约原样透传）。换算成秒必须在 `api/playExtras.ts` 集中做
（`skipWindowFrom` / `startAtFrom` / `subTracksFrom`），**组件里不要再各算一遍**。

`parse` 前端会读：`PlayView.needsParse()` 判 `parse===1` 或 url 不是 http，
命中先生调 `POST /api/parse`，失败按线路级失败处理（会走自动换线）。

### 4.6 后端地址不能写死端口

`resolveBase()`（`client/apps/web/src/api/index.ts`）：localStorage `tv.api`
（须带 `scope='desktop'`）→ Tauri `boot_info` → `VITE_API_BASE` → 同源空串。

桌面端 9979 被占会顺延 9980/9981。**Vite 的 `/api` 默认代理 9979，
旧后端在跑时会静默连错版本** → 靠 `/api/health` 的 `version` 比对才能发现。

### 4.7 静态块早于 main()

`ApiServer` 的静态块执行时 `--data-dir` 还没解析，依赖 `DataPaths` 的初始化
**必须放在 `initAfterArgs()` 里**，否则参数被静默忽略、落到 cwd。

### 4.8 换肤：三个 Chromium 坑（照直觉改会回退）

改主题前必读 [site/docs/dev/frontend.md](site/docs/dev/frontend.md)：**不要用 JS 写行内 CSS 变量换肤**
（已渲染元素背景不重算）、**`transition` 写 `background-color` 不写 `background`**、
**`prefers-reduced-motion: reduce` 下 CSS 动画时间轴不推进**。三条都是浏览器实测出来的，
`tokens.css` + `theme.ts` + `index.html` 首帧脚本三处必须一致。

### 4.9 片库 / 缓存 / 转码：改之前读 [library-cache.md](site/docs/dev/library-cache.md)

该文 §六共**九个**判据，最相关的六条是：片库与代理为什么分离、Range、批量队列、
断点续传判据、`cacheDir` 只解析一次、`degraded` vs `disabled`；另三条是弹幕预取
复用、转码轮询、缓存文件路径防线。

**只需记住一条**：这些端点都在显式路由表里，不写进表会被站点分派当成
`site=library` 去调类。**转码不能拿首次响应判成败**（`state=running` 时 playlist 还空，
必须轮询等分片就绪）。

### 4.10 更新说明（CHANGELOG）：编号 + 一句话

每版必须写成 `1. 2. 3.` 编号、每条一句话（**≤60 字、≤10 条**）。
发布流程会自动补序号，但**补不了长句**。维护者明确要求保持这个格式；
目前没有独立的格式门禁，人工 review 时按这条检查。

### 4.11 站点不一定来自 jar：原生源层与三个判据

`server/host/src/shared/sources/` 是宿主自己实现的源，**不需要 jar**。

- **路由优先级**：`call()` 里先查 `sources.NativeSources.get(site)`，**早于** js / jar
  两个分支。放后面 → 同名站点先撞 `csp_Xxx`（详情页永远空）。
- **`spiderJarPresent()` 是真实类探测，不是“装没装 jar”的绝对判据**：
  现实现是 `spiderClassPresent("Proxy") || spiderClassPresent("Bili")`；只含其它站点的
  jar 会报 false。恒 true 的是给 JVM 编译用的 `com.github.catvod.crawler.Spider` 空实现桩，
  不要拿它判加载状态。判“某站点有没有实现”用 `spiderClassPresent(site)`
  （按 `com.github.catvod.spider.<site>` 加载，多实例 key 先去掉 `#n`）。
- **原生源可以“只实现一部分”**：`NativeSource.search` 返回 `null` 表示不实现 →
  有 jar 回退给 jar，没 jar 回空结构，**不能抛 500**。

新增一个原生源：实现 `NativeSource` → 在 `NativeSources.MAP` 注册 → 站点名**必须**
与 `SITES` 里的 key 一致。别在 `healthJson()` 里把 `ok` 写回“必须有 jar”。

### 4.12 纯壳与源包

安装包**不含** `spider.jar` / dex jar / 真实 `config.sites.json`；构建和首启用
`config.sites.example.json`，jar 站由用户导入源包恢复。规则：

- **统一入口 `config.all.json`**：顶层 `spider` 指向 **dex** jar（URL 带 `;md5;`）；
  可选 `spiderJvm` 存 class 形态，只给 JVM 做优化/旧版兼容。
- **JVM（桌面）**：导入期 `Dex2Jvm` 自动把 dex 转 class 并缓存，不需要两套 jar。
  **站点级 dex jar 在挂载阶段也会自动转**（`Dex2Jvm.convertLocal`）——不只是导入流程：
  直接改 `config.sites.json` 或用源服务下发的 dex 同样会转，不转就是 `URLClassLoader`
  加载 dex 失败 →「该源在当前构建不可用」。
- **★ JVM 端必须关 jar 内的字节码校验**（启动参数，**删了就全挂**）：
  `-XX:+UnlockDiagnosticVMOptions -XX:-BytecodeVerificationRemote`
  - 桌面插件：`server/plugin-manifests/apiserver.manifest.json` 的 `args`
  - 本地调试：`server/host/dev-serve.sh`

  原因：外部源包的类多是 dex2jar 转出来的，stackmap 不完整，默认校验直接
  `VerifyError: Expecting a stackmap frame at branch target`。只关“远程类”校验，
  JDK 自带类仍校验。
- **★ Spider 基类 ABI 与 android stub 是 JVM 加载外部 jar 的前提**：
  `crawler/Spider` 必须有 `static Dns safeDns()`（返回非 null，用 `Dns.SYSTEM`）、
  `getActivity()`、`getProxyUrl()`×2、`proxy(Map)`、`siteKey` 字段；
  `android.content.Context` 必须有 `getFilesDir/getCacheDir/getExternalFilesDir`。
  缺任一项会 `IncompatibleClassChangeError` / `NoSuchMethodError` / 静默不可用。
  `Init.context()` 还要在**实例化之前** seed（`ApiServer.seedSpiderInit`）。
- **★ dex2jar 的 `new-instance` 翻译缺陷由 `core.DexJvmFix` 自动修补**：
  d2j 2.4 把 dex 里 `new-instance C` + `invoke-direct {v}, Object.<init>()V` 翻成
  `new java/lang/Object` → JVM 端实例类型错成 Object，调用 `C.f()`/塞进 `C[]` 抛
  `ArrayStoreException: java.lang.Object`。症状是**能搜不能播、且只在 JVM 端**。
  `Dex2Jvm` 转完会调它，缓存键带 `-fix1`；**改转换链时别把这步删掉**。
- **Guard 支持包不随公开构建分发**：公开库与发布物都不含 `guard-libs`
  （unidbg + dex2jar + 修复库）。依赖它的加密 Guard 源必须走优雅降级：
  提示「该源在当前构建不可用」，不能影响其它源或让启动失败。
  **不要重新引入 guard 插件、guard-libs 目录或 Guard 支持包下载入口。**
- 判“某站有没有实现”用 `spiderClassPresent(site)`；`spiderJarPresent()` 只看 Proxy/Bili
  两个类，不是“任意 jar 已装”的判据（§4.11）。
- 源包文件已进 `.gitignore`；不要用 `git add -f` 把它们塞回公开库。

### 4.13 插件源清单名：`packages.json`

插件源清单**叫 `packages.json`**（`index.json` 是兼容别名）。
内置地址在 `client/apps/web/src/api/pluginSource.ts` 的 `DEFAULT_PLUGIN_SOURCE`
（`SettingsView.vue` 已不含该字面量）；桌面安装侧的寻址顺序看 `installer.rs`。
清单是发布产物，不是源码。

### 4.14 端/设备/尺寸：四层判据

**唯一真源**：[site/docs/dev/device-adaptive.md](site/docs/dev/device-adaptive.md)。

| 层 | 落点 | 取值 | 代码 |
|---|---|---|---|
| 身份 | `html[data-shell]` | `web` / `tauri` | `compat/shell.ts` |
| 窗口档位 | `html[data-form]` | `narrow` / `compact` / `desktop` | `compat/deviceProfile.ts` `resolveForm` |
| 输入 | `html[data-input]` | `touch` / `key` | `compat/inputModality.ts` |
| 方向 | `html[data-orient]` | `portrait` / `landscape` | `compat/deviceProfile.ts` |

**三条红线**（违反会退回已修 bug）：

1. **形态只影响布局密度**（列数、双栏/胶囊、按钮显隐）；托盘、系统音量、原生能力
   一律用**身份或能力**判断（`currentShell()` / 桥方法存在性）。
2. **不要在组件里自造 `window.innerWidth < N` / `platform === '...'` / UA 判断**；
   先用 `formOf()` / `isWideLayout()` / `isLandscapeViewport()`，样式用 `data-*`
   选择器或 `wide:` 变体。
3. **焦点环跟输入方式走**：只有 `data-input='key'` 才画环；竖屏触屏保持 `touch`。
   新弹层要 `Teleport to="body"`，否则被 `sticky z-30` 顶栏压住。

新增判据/改这四层后必须跑：`npx vue-tsc --noEmit`、`npx vitest run`，
并手动看一遍 `tests/narrow-layout.test.ts`、`tests/narrow-lists-filters.test.ts`、
`tests/legacy-compat.test.ts` 覆盖的窄屏与老内核行为。

### 4.15 分层与依赖门禁（机检，违规当场红）

后端：**`routes/` 不得 import `ApiServer`**（要主类能力走 `bind(Host)` 注入），
**`core/` 不得 import `routes.`**，**`sources/` 不得反向依赖 routes/ApiServer**，
**`platform/` 不得依赖 routes/core/sources/ApiServer**；
前端：`compat/` 不得碰 utils/api/stores/composables/components/views，
`utils/` 不得碰 api/stores/composables/components/views，
`api/` 不得 import stores/composables/views/components，`stores/`、`composables/` 不得 import components/views，
`views/` 之间不得互相 import。完整规则、例外口径与 ASCII 图见
[architecture.md 第九章](site/docs/dev/architecture.md)（`grep -n '^## 第九章' site/docs/dev/architecture.md`）。

```bash
node deploy/scripts/check-deps.mjs          # 0=干净 1=有违规 2=脚本环境错误
node deploy/scripts/check-deps.mjs --strict # 白名单失效（stale）也按失败
bash deploy/scripts/verify.sh --fast        # 已含这一项
```

- **白名单只减不增**：现存 2 条——`MeView.vue` 内嵌 `HistoryView` / `FavoritesView`
  （待架构裁定）；`playerEvents.ts` → `playError.ts` 已随 `playError` 下沉到 `utils/` 而失效，
  对应白名单条目已删除。新代码撞规则不许加白名单绕过。
- **stale 条目要删**：白名单条目本轮一条都没命中会打印「已失效，可删除」，默认只警告；
  需要严格时加 `--strict`（exit 1）。`verify.sh --fast` 与 CI/release 路径已固定 `--strict`。
  清掉违规后顺手删条目，否则会静默放行同类回退。
- 前端搬页 / 拆组件后跑一次，`views/` 的**同层**互相 import 也会被拦。

---

## 五、验收流程

### 5.0 发版：CI 构建，维护者触发（★ 红线）

- **发版统一走 GitHub Actions 的 `release.yml`**：Actions → release → **Run workflow**。
  它从 `main` 构建 deb + Arch 包 + 插件，只建 **draft** Release（tag `v<版本>`），
  核对资产后由维护者手动 Publish。tag push 不触发发布。
- **本地不再作为发布路径**：`bash deploy/scripts/release-linux.sh` 只用于离线构建与
  本机验收（完整门禁 → web → 单测 → deb → Arch 包 → 插件 → 清单 → 载荷对账），
  产物留在 `release/v<版本>/`、不上传；单跑 `build-linux.sh` + `build-plugins-linux.sh`
  时没有这些门禁。
- **不要主动运行 `release.yml`**：只有维护者明确要求时才发版，发布前先说明产物与去向。
- 想验 CI 链路但不建 Release：dispatch 时勾选 `dry_run=true`，只构建并汇总
  `tv-release` artifact。只想跑校验用 `ci.yml` 的 **Run workflow**。
- 改了插件源码必须同时升插件版本（`server/drpy` → `drpy.manifest.json`；
  danmu-api 同名 manifest；ffmpeg 用 `server/build-plugin-ffmpeg-linux.sh` 里的 version）；
  客户端只按版本号判断更新，**改了内容不升版本 = 用户永远收不到**。
  `release-linux.sh` / `release.yml` 会自动跑 `detect-changed-plugins.sh` +
  `check-plugin-versions.sh`；手查时 `--changed-ids` / `--version` / `--baseline` 都要给。

完整契约见 [deploy/README.md](deploy/README.md)；构建/打包脚本见该文 §二–§三。

### 5.1 桌面构建

```bash
bash client/apps/desktop/build-linux.sh
# 产物：client/apps/desktop/src-tauri/target/x86_64-unknown-linux-gnu/release/bundle/deb/*.deb

# Arch / Omarchy 可直接 pacman -U 的包（仅 x86_64 + makepkg）
bash deploy/scripts/build-arch-pkg.sh
# 产物：release/v<版本>/tv-<版本>-1-x86_64.pkg.tar.zst
```

**必须自己跑过再汇报。** 不要把“代码改好了”当结论；实测过的和没实测的分开说。

### 5.2 浏览器实测（涉及播放/弹幕时必做）

```bash
cd client/apps/web && npx vite --port 5181 --strictPort
```

- **不要杀 5173/5174 上的进程**——别的会话可能在用
- 大截图会撑爆上下文，改用 DOM 文本/类名读取，或压成 JPEG
- 用真实鼠标事件验证点击类问题；合成 `click` 常打不到正确 target
- 验证“按住键”类 bug：合成 `KeyboardEvent` 设 `repeat:true`，每 50ms 一次
- 弹幕状态读 `window.__tvDm`；播放诊断 `window.__playerDebug`（播放页按 `D`）
- **起了浏览器必须能收尾**：`--user-data-dir` 指到 `tmp/` 空目录，加
  `--disable-extensions --disable-component-extensions-with-background-pages`，
  收尾用 `kill` / `pkill -P` 结束自己启动的进程。
  **不要往系统里注册计划任务/服务**——收尾责任在启动浏览器的那个脚本。

### 5.3 桌面 MCP 冒烟

```bash
python smoke/tv_mcp.py probe
python smoke/tv_mcp.py call pc_eval --target pc --args '{"expression":"location.hash"}'
```

- 桌面 MCP 是应用内线程：**打开应用才有，没有独立进程可重启**。
- 端口在 9339–9346 探测 `/health`，看 `server == "tv-player"`。
- 应用会写一份进程信息文件（pid / version / app / 端口区间），**pid 是上次运行的，
  不能据此判断“还活着”**；以 `/health` 探测结果为准。
- 调试桥是 Linux WebKitGTK 的 `webkit_bridge`；`cdp_ready:false`（历史键名）就重启应用。
- `readyState: 0` 是“刚创建”**不等于失败**，`≥3` 才就绪。

汇报分三档：✅ 正常 / ⚠️ 源问题 / ❌ 应用问题。

### 5.4 开发用后端实例（一次性，禁止复用）

**不要**在会话里手写 `(java ... &)` 起 ApiServer ——
父 shell 一死它就可能变孤儿。统一走：

```bash
# 前台跑（配 run_in_background），Ctrl+C / 超时 / 异常都会回收
bash server/host/dev-serve.sh --data-dir tmp/<日期>-<主题>/inst

# 盘点（默认只报告）
bash server/host/dev-clean.sh
# 清理：登记残留 + 未登记实例（默认保留 9979/9981）
bash server/host/dev-clean.sh --apply --include-unregistered
```

- **不复用**：多人/多任务并行时，别人的实例跑的是别人的代码和 data-dir。
- 登记表在 `tmp/dev-instances/<pid>.json`；判活看「PID + 命令行 `--port=` + supervisor 进程」。
- 构建缓存与插件目录的清理见 `deploy/README.md` §九。

### 5.5 常用脚本速查

| 你要干什么 | 命令 |
|---|---|
| **重新安装到本地**（全量：web + deb + 插件 → `~/.local`，并重启） | `bash deploy/scripts/install-local.sh --build` |
| 只重装已有 deb（不编译） | `bash deploy/scripts/install-local.sh` |
| 只重编 web + deb、不重编插件 | `SKIP_PLUGINS=1 bash client/apps/desktop/build-linux.sh && bash deploy/scripts/install-local.sh --no-plugins` |
| 本地全量构建（非发布路径）→ `release/v<版本>/` | `bash deploy/scripts/release-linux.sh` |
| 只出桌面 deb | `bash client/apps/desktop/build-linux.sh` |
| Arch / Omarchy pacman 包（仅 Arch 系构建机） | `bash deploy/scripts/build-arch-pkg.sh` |
| 构建本地插件（按 `deploy/units.json`） | `bash deploy/scripts/build-plugins-linux.sh [--only drpy,ffmpeg]` |
| 部署自检 | `bash deploy/scripts/verify.sh --fast` |
| 版本号校验 / 一次改齐 | `bash deploy/scripts/bump-version.sh --check` / `--version x.y.z` |
| 载荷契约审计 | `bash deploy/scripts/verify-payloads.sh --audit-only` |
| 插件版本守卫 | `bash deploy/scripts/check-plugin-versions.sh --changed-ids <ids> --version <壳版本> --baseline <packages.json>` |
| 分层依赖门禁（routes/core/sources/platform 单向依赖） | `node deploy/scripts/check-deps.mjs --strict`（0 干净 / 1 违规 / 2 环境错；`verify.sh` 已含） |
| 符号索引（组件 props/emits、导出符号、引用边、后端方法/路由） | `node deploy/scripts/code-map.mjs` → `tmp/code-map.json`（不入库） |

`install-local.sh` 常用开关：`--deb <path>` 指定 deb、`--no-plugins` 不动插件、`--no-restart` 不重启。
用法写在脚本头部注释（`sed -n '2,20p' <脚本>`）；完整说明见 `deploy/README.md`。

---

## 六、文档地图（单一真源 = 站点 `site/`）

技术文档正文在 [site/docs/dev/](site/docs/dev/)，用户操作在 `site/docs/guide|ecosystem|reference/`；
`docs/00-目录索引.md` 只是公开入口索引。**改文档只改 `site/` 一处**，不要另抄一份。

> **引用代码的写法**：一律写「文件 + 符号名」（如 `ApiServer.java` 的 `handleInner()`），
> 行号最多作括号内的辅助提示；**新增或修改引用不要写裸行号**。
> 需要定位时给 `grep` 命令。

| 想干什么 | 看哪份 |
|---|---|
| 技术文档总索引 | [site/docs/dev/index.md](site/docs/dev/index.md) |
| **端/设备/尺寸判据（四层）** | [site/docs/dev/device-adaptive.md](site/docs/dev/device-adaptive.md) |
| **拆域 / 拆页（重构）** | [site/docs/dev/refactor-playbook.md](site/docs/dev/refactor-playbook.md)：判据、步骤、反例 |
| 理解架构 / 改接口 / 改前端 | `site/docs/dev/{architecture,api-contract,frontend}.md` |
| 配置/源包格式 / 插件系统 | `site/docs/dev/{config-system,plugin-system,source-runtimes}.md` |
| 播放 / 弹幕 / 直播 / 片库 / AI | `site/docs/dev/{playback,danmaku,live,library-cache,ai-assistant}.md` |
| **部署与发版** | [deploy/README.md](deploy/README.md) |
| 构建与验收 | `site/docs/dev/{build-release,testing}.md` |
| 各层文件放哪 / 触层表 | 各层 `README.md`（四段式：这层干什么 / 依赖谁 / 新增放哪 / 触层表）：后端 `server/host/src/shared/{routes,core,sources}/`，前端 `client/apps/web/src/{api,stores,views,components/player}/` |
| 查符号在哪 / 谁在用 | `node deploy/scripts/code-map.mjs` → `tmp/code-map.json`（不入库） |
| 改功能要同步哪些站点页 | [site/README.md](site/README.md) 的两张表 |

> 维护口径：操作层单一真源 = 站点 `guide/`；设计/实测层 = `site/docs/dev/`；
> 技术文档**不写死「当前最新版本号」**（要写版本就写兼容性门槛），默认值指向
> `client/package.json` / `deploy/units.json` 真源。
