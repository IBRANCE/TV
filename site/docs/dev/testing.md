# 测试与验收

三档验证：**单测**（改逻辑时）、**编译/构建门禁**（每次改动）、**桌面冒烟 + 手测**（改端上行为时）。
桌面端没有可靠的端到端自动化（需要真实源站 + WebKitGTK 运行态），行为验收仍靠清单。

## 一、前端：单测 + 类型检查

`client/apps/web/package.json` 没有 `test` script，直接调 vitest：

```bash
cd client/apps/web
npx vitest run                       # 全部
npx vitest run tests/prefs.test.ts   # 单文件
npx vue-tsc --noEmit                 # 类型检查，必须 exit 0
pnpm build                           # = vue-tsc --noEmit && vite build
```

`vitest.config.ts`：`environment: 'jsdom'`，只收 `tests/**/*.test.ts`，别名 `@` 指向 `src`。
`tests/` 下以**纯函数与数值判据**为主，少数用 `@vue/test-utils` 挂组件：

| 测试对象 | 为什么值得测 |
|---|---|
| `components/player/playbackPolicy.ts` | ABR 档位、欠载判定、倍速恢复的边界 |
| `api/liveMerge.ts` | 台名归一化、跨源合并、线路池 |
| `danmaku` 调度（`danmaku-*.test.ts`） | 同步容差、缓冲暂停、密度与轨道预算 |
| `styles/tokens.css` + `stores/theme.ts`（`theme-tokens.test.ts`） | 每套主题的变量是否齐全（少一个就有元素拿 `:root`） |
| `api/gitAccel.ts` + `api/changelog.ts`（`git-accel-contract.test.ts` / `changelog-history.test.ts`） | GitHub 加速候选、版本历史解析 |

::: tip 抽纯函数的判据
「在组件里只能靠真机 + 慢源才能验证」的逻辑，就抽成纯函数进单测。
抽不出来的（依赖 WebView、依赖真实播放器事件）留给冒烟与手测。
:::

**`vue-tsc` 不校验 SFC 标签配对**——批量改模板后它可能 exit 0，但页面已经白屏。
改完 `<template>` 一定看一眼 dev server 日志里的 `Invalid end tag`。

## 二、后端：编译门禁与临时实例

本地改完 Java 源码必须重编译（`classes` 是 javac 产物、不入库）：

```bash
bash server/build-plugin-linux.sh    # javac --release 21 → fat jar + VERSION
```

分层依赖方向也是编译门禁的一部分（规则见 [架构](./architecture.md) 第九章）：

```bash
node deploy/scripts/check-deps.mjs          # 0=干净 1=有违规 2=脚本环境错误
node deploy/scripts/check-deps.mjs --strict # stale 白名单也按失败；verify.sh 已固定用它
```

白名单只减不增（现存 2 条：`MeView.vue` 内嵌 `HistoryView` / `FavoritesView`，待架构裁定）。
`playerEvents.ts` → `playError.ts` 已随 `playError` 下沉到 `utils/playError.ts` 而失效，
对应条目已删除。新代码撞规则不许加白名单绕过；条目未命中会提示「已失效，可删除」，
用 `--strict` 让它变红。

CI 的 `backend` job 是等价的裸编译 + 空壳门禁：

```bash
cd server/host
mkdir -p classes
javac -encoding UTF-8 -cp 'libs/*' -d classes $(find src -name '*.java')
python3 test_empty_shell_sites.py
```

`test_empty_shell_sites.py` 用**空数据目录 + 无 `spider.jar`** 起后端，断言
`/api/sites`、`/api/config`、`/api/health` 的站点表一致且没有幽灵站点——
公开壳删掉了 jar 与 `config.sites.json`，源码里仍留着历史默认站点名，
这道门禁防的是「空壳显示 44 个点进去全失败的站」。

`server/host` 没有 Java 单测框架（单文件大仓库 + 大量静态方法，改造成本高于收益）。
回归靠三样：**编译通过**、**空壳站点表门禁**、**冒烟 + 真实源手测**。

开发用的后端实例**一次性、不复用**，统一走脚本，不要手写 `java ... &`：

```bash
# 前台跑（配 run_in_background）；端口从 19800-19899 挑空闲的，data-dir 强制在 tmp/ 下
bash server/host/dev-serve.sh --data-dir tmp/<日期>-<主题>/inst

# 盘点（默认只报告，不动手）
bash server/host/dev-clean.sh
bash server/host/dev-clean.sh --apply --include-unregistered
```

- **不复用别人的实例**：多会话并行时，别人的实例跑的是别人的代码和 data-dir。
- 判活看「PID + 命令行里的 `--port=`」，只 PID 存在不够（PID 会被系统复用）。
- `/api/health` 的 `ok` = HTTP 活着 **且**（spider jar 或原生源）**且**站点表非空。
  单个源站失效不影响 `ok`，别拿它判断「源挂了」。

## 三、drpy 运行时：`npm test`

```bash
cd server/drpy
npm ci
npm test
```

`npm test` 串四个离线检查：`tests/smoke.mjs`、`tests/smoke.mjs --worker`、
`tests/compat.test.mjs`、`tests/hgx.test.mjs`（宿主契约、worker 模式、兼容层、HGhubX 引擎），
不碰真实站点。

## 四、dex2jar 冒烟

```bash
bash deploy/scripts/smoke-dex2jar.sh
```

用 `server/host/test-fixtures/dex/` 下的真实夹具跑一遍 `Dex2jarCmd`，确认裁到 13 个 jar
的 lib 还能转换。裁剪判据是「可达性」的静态判断；少一个真正需要的 jar，症状是
`ClassNotFoundException` / `NoClassDefFoundError`，而且只在用户导入源包时才炸。
加夹具：把任意含 `classes.dex` 的小 jar 放进那个目录，脚本按 `*.jar` 全跑。

## 五、桌面 MCP 冒烟

桌面 MCP 是**应用内线程**：打开应用才有，没有独立进程可重启。

```bash
python smoke/meow_mcp.py probe
python smoke/meow_mcp.py tools --target pc
python smoke/meow_mcp.py call pc_eval --target pc --args '{"expression":"location.hash"}'
```

- 端口在 9339–9346 探测 `/health`，看 `server == "tv-player"`。
- `~/.zcode/tv-mcp.json` 只留 pid / version / app / 端口区间，**不含实际 MCP 端口**，且 **pid 是上次运行的**，
  不能据此判断「还活着」。
- 调试桥是 Linux WebKitGTK 的 `webkit_bridge`（已无 CDP）；`cdp_ready:false`（历史键名）就重启应用；`readyState: 0` 是「刚创建」**不等于失败**，
  `≥3` 才就绪。
- 汇报分三档：✅ 正常 / ⚠️ 源问题 / ❌ 应用问题。

`smoke/` 下还有几条只服务桌面/浏览器的脚本（需要真实浏览器或应用，不属于 CI）：

| 脚本 | 用途 |
|---|---|
| `pc_smoke.py` | 桌面端冒烟，走应用内 MCP 的 HTTP JSON-RPC，复用应用自己的调试桥（webkit_bridge） |
| `cast_smoke.py` | 投屏链路端到端：开接收端 → SSDP → 会话 → 遥控 → 进度 → 停止 → 令牌校验 |

硬约束：Python 只用标准库，不 pip 装依赖；起了浏览器必须能收尾——`--user-data-dir`
指到 `tmp/` 空目录，收尾时 `kill` / `taskkill /T` 连进程树一起结束（缺 `/T` 正是当初
残留进程顶满内存的根因）。

## 六、手动验收（桌面）

| 场景 | 怎么验 |
|---|---|
| 播放 | `readyState` 到 3/4、时间推进、有画面、无 `playError` |
| 弹幕 | 屏幕上有弹幕、暂停时跟着停、恢复后不清屏 |
| 切换线路 | 死线导致换线，而不是误走转码 |
| 直播 | 换台正常；坏线先换线再换台 |
| 片库 | Range 直连、按需转码要轮询到分片就绪（首次响应 `state=running` 不算成功） |
| 投屏 | `cast_smoke.py` 全绿后，再用真实接收设备过一遍 |
| 本机插件 | 设置 → 本机插件：按 `packages.json` 的版本安装/升级，装完进程能起来 |

## 七、什么时候跑什么

| 你改了什么 | 跑什么 |
|---|---|
| 前端纯逻辑（策略、合并、格式化） | `cd client/apps/web && npx vitest run` |
| 前端组件/样式 | `pnpm build`（含 `vue-tsc`）+ 浏览器手看 |
| 后端 Java | `bash server/build-plugin-linux.sh` + 起临时实例调 `/api/health` |
| drpy / 源运行时 | `cd server/drpy && npm test` + 空壳实例导入源包手测 |
| 插件 / jar 加载 | `bash deploy/scripts/smoke-dex2jar.sh` + 空壳实例 + 桌面 MCP 冒烟 |
| 版本号 / 构建脚本 | `bash deploy/scripts/bump-version.sh --check` + `bash deploy/scripts/verify.sh --fast` |
| 文档站 | `cd site && pnpm run build`（VitePress 死链会让构建失败） |

## 八、相关

- 排障用的日志与健康接口：[诊断手册](/reference/diagnostics)
- 构建、发版与自检项：[构建与发版](./build-release.md)
