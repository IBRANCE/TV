# TV · 前端与 Linux 桌面壳

一份前端代码，被 Tauri 2 桌面壳内置；开发时也能在浏览器里跑：

- **Web 开发态**：Vue 3 + TypeScript + Vite + Tailwind v4
- **Linux 桌面端**：Tauri 2 套同一份前端，出 deb；本机插件由壳管理

后端不在这里，在 [`../server/host`](../server/host)（Java 宿主）。
架构与取舍见 [`../site/docs/dev/architecture.md`](../site/docs/dev/architecture.md)。

| 你想干什么 | 看 |
|---|---|
| 跑起来看效果 | [快速开始](#快速开始) |
| 改设置页 | [设置页结构](#设置页结构) |
| 出 deb | [打包 Linux 桌面端](#打包-linux-桌面端) |
| 查老 bug 别改回去 | [`../site/docs/dev/frontend.md`](../site/docs/dev/frontend.md) |

---

## 快速开始

### 先起后端

开发时用一次性实例，退出自动回收：

```bash
bash server/host/dev-serve.sh --data-dir tmp/<日期>-<主题>/inst
```

不经过收敛脚本时，也可以手工编译并启动：

```bash
cd server/host
mkdir -p classes
javac -encoding UTF-8 -XX:+UnlockDiagnosticVMOptions -XX:-BytecodeVerificationRemote \
  -cp 'libs/*' -d classes $(find src -name '*.java')
java -Dfile.encoding=UTF-8 -XX:+UnlockDiagnosticVMOptions -XX:-BytecodeVerificationRemote \
  -cp "classes:libs/*" ApiServer --port=9979 --data-dir=../../tmp/<日期>-<主题>/data
```

`classes/` 是 javac 产物、不入库；改过 Java 必须重编译，否则跑到的是旧版本。

### 再起前端

```bash
pnpm install
pnpm dev           # → http://localhost:5173
```

Vite 已把 `/api` 代理到 `127.0.0.1:9979`。连别的后端用
`VITE_API_TARGET=http://127.0.0.1:9980 pnpm dev`，或在设置页填地址。

### 起桌面壳（开发模式）

```bash
pnpm tauri:dev
```

桌面壳会自己拉起本机插件；插件没装时首页会提示「后端未连接」，这是设计如此。

---

## 目录

```
client/
├── apps/web/            Vue 前端（主战场）
│   ├── src/api/         后端调用、播放/片库/弹幕/插件源
│   ├── src/components/  通用组件与播放器
│   ├── src/views/       路由页面
│   ├── src/stores/      Pinia 状态
│   ├── src/compat/      端/形态/输入/方向四层判据
│   └── tests/           vitest
├── apps/desktop/
│   ├── src-tauri/       Rust：窗口、托盘、插件管理、MCP
│   └── build-linux.sh   出 deb
└── brand/               图标源（SVG）与生成脚本
```

---

## 页面与路由

hash 路由（Tauri 加载本地文件，history 模式会 404）：

| 路径 | 页面 |
|---|---|
| `/` | 首页 |
| `/category/:site` | 分类 |
| `/detail/:site/:id` | 详情 |
| `/play/:site` | 播放 |
| `/search` | 搜索 |
| `/me`、`/history`、`/favorites` | 我的 / 历史 / 收藏 |
| `/live` | 直播 |
| `/podcast` | 播客 |
| `/library`、`/offline` | 片库 / 离线缓存 |
| `/settings` | 设置 |
| `/diagnostics`、`/logs` | 诊断中心 / 运行日志 |
| `/ai` | AI 助手 |
| `/ext-play` | 投屏接收页 |

`/home` 与未知路径都重定向到首页，避免空白页。

---

## 设置页结构

分区按 `SettingsView.vue` 的 `NAV_ITEMS`：连接、本机插件、搜索与源、网盘账号、直播源、
播放、弹幕、外观、桌面端行为、存储、WebDAV、AI、网络与加速、维护、关于。
新增分区时同时补导航、锚点与窄屏折叠行为。

### 弹幕密度三档（易改错）

密度、字号、透明度、显示区域各有固定档位；改档位要同时改
`api/types.ts` 的默认值、`SettingsView.vue` 的选项与播放器读取处。

---

## 样式规范（改 UI 前必读）

### 设计 token

颜色、间距、字号、圆角一律走 `tokens.css` 的 CSS 变量；不要在组件里写死颜色。
播放器/主题相关改动先读 [`../site/docs/dev/frontend.md`](../site/docs/dev/frontend.md)
的三个 Chromium 坑（行内 CSS 变量换肤、`transition: background`、
`prefers-reduced-motion`）。

### 焦点环与可聚焦元素

焦点框统一三层（白边 + 主题色描边 + 外发光），走 token。只有
`data-input='key'`（键盘/遥控）才显示焦点环；竖屏触屏保持 `touch`。
端/形态判据见 [`../site/docs/dev/device-adaptive.md`](../site/docs/dev/device-adaptive.md)。

### 可聚焦元素与滚动容器

页面内容区真正的滚动容器是内部 div，不是 `window`。做「返回恢复位置」时两处都要处理：
`router` 的 `savedPosition` 只覆盖 window 滚动，页面自己用 `useReturnRestore`。

---

## 校验

```bash
npx vitest run          # 单测
npx vue-tsc --noEmit    # 类型检查，必须 exit 0
pnpm build              # vue-tsc + vite build
```

`vue-tsc` 不校验 SFC 标签配对；批量改模板后看 dev server 有没有 `Invalid end tag`。

---

## 打包 Linux 桌面端

```bash
# 仓库根
bash client/apps/desktop/build-linux.sh
# 产物：client/apps/desktop/src-tauri/target/x86_64-unknown-linux-gnu/release/bundle/deb/*.deb
```

依赖：Node 22+、pnpm 11、Rust stable、JDK 21+，以及 Tauri 的 WebKitGTK 构建依赖。
安装包只出 deb；运行时需要系统 Java 21+。完整参数见
[`../deploy/README.md`](../deploy/README.md)。

---

## 调试

### 内置 MCP（推荐）

```bash
python smoke/tv_mcp.py probe
python smoke/tv_mcp.py call pc_eval --target pc --args '{"expression":"location.hash"}'
```

端口在 9339–9346 探测 `/health`，看 `server == "tv-player"`；工具清单见
[`../.agents/skills/tv-control/SKILL.md`](../.agents/skills/tv-control/SKILL.md)。

### 前端自省钩子

- 弹幕状态：`window.__tvDm`
- 播放诊断：`window.__playerDebug`（播放页按 `D`）

### 冒烟脚本

`smoke/tv_mcp.py`（桌面 MCP）、`smoke/pc_smoke.py`（桌面端冒烟）、
`smoke/cast_smoke.py`（投屏链路）。

---

## 图标

`client/brand/` 是 SVG 单一源；生成脚本产出 `apps/desktop/src-tauri/icons/` 与站点 logo。
改图标后重新生成，不要手改各尺寸 png。

---

## 已知限制

- 不少源站播放地址绑定 IP，几分钟后过期。
- `type: 0` 源需要浏览器页面嗅探，桌面端只能近似处理。
- 多画质只在播放失败页提供「换个画质」。
- Linux 版不打包 JRE，目标机必须装 Java 21+。
