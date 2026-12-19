<p align="center">
  <img src="client/brand/logo.svg" width="96" height="96" alt="TV" />
</p>

<p align="center">
  <strong>简体中文</strong> · <a href="README.en.md">English</a>
</p>

<p align="center">
  <a href="docs/00-目录索引.md">技术文档</a>
  ·
  <a href="https://github.com/IBRANCE/TV/releases">下载</a>
</p>

# TV

> **⚠️ AI 全链路开发声明**
> 本项目的代码、文档、测试与发版流程均有 AI 全链路参与，可能存在未经人工逐行复核的改动。升级前请先备份数据，在测试环境验证后再用于生产。

**Linux 桌面影视客户端**：Tauri 2 外壳 + 内置 Vue 前端 + 一组本地插件进程。后端加载第三方内容源、聚合搜索、代理播放与转码；仓库不附带任何站点配置、spider jar 或第三方令牌。

> 本项目不提供任何内容源，用户自行承担合规责任。影视内容、站点配置与弹幕数据均来自第三方，由用户自行导入。

```
Tauri 壳（WebView）
   └─ 内置 Vue 前端
        ├─ apiserver（JVM 宿主，127.0.0.1:9979）
        ├─ drpy / pyrt（JS / Python 源运行时）
        ├─ danmu-api（弹幕聚合，可选）
        └─ ffmpeg（转码，可选）
```

版本号见 [`client/package.json`](client/package.json)。

---

## 能做什么

| 模块 | 能力 |
|---|---|
| 浏览与搜索 | 首页推荐、分类、详情、聚合搜索、搜索历史、收藏与追剧更新 |
| 播放 | HLS/DASH、解析播放、自动/手动换线、续播、倍速、片头尾跳过、字幕、画中画、DLNA / 应用内投屏 |
| 弹幕 | 多源降级（爱奇艺 / 腾讯 / danmu_api / 聚合），屏蔽、密度、透明度可调 |
| 直播 | 站点直播表 + IPTV m3u/txt；HTTP-FLV 直通，HLS 转码兜底；坏台自动跳过 |
| 片库与缓存 | WebDAV / SMB / 本地目录片库，海报刮削；单集 / 整季离线缓存、断点续传 |
| 源与配置 | CatVod / Fongmi spider jar、drpy `.js`、`.py`、苹果 CMS、多仓索引、`/config.json`；站点健康与停用 |
| 网盘 | 夸克 / UC 账号登录（粘贴 Cookie 或扫码），播放走 Java 分片代理 |
| 设置与 AI | 外观 / 网络 / 弹幕 / 播放 / 搜索 / 数据维护；AI 助手与桌面 MCP（`pc_*` 工具） |
| 诊断 | 站点失败归因、链路 / 指标、日志、一键诊断包 |

已知限制：

- **源站时效**：不少源的播放地址绑定客户端 IP，几分钟后过期。
- **线路存活**：上游源经常整条失效，需要手动换线。
- **type 0 源**：需要浏览器页面嗅探，桌面端只能近似处理。
- **多画质**：只在播放失败页提供「换个画质」，没有常驻选择器。
- **系统 Java**：Linux 版不打包 JRE，运行 apiserver 需要系统安装 Java 21+。
- **加密 Guard 源**：公开构建不包含 Guard 支持包，遇到这类源会提示「该源在当前构建不可用」，不影响其它源。

---

## 安装

要求：**Linux x86_64**、**Java 21+**（`java -version` 可验证）。

1. 从 [Releases](https://github.com/IBRANCE/TV/releases) 下载 `TV_<版本>_amd64.deb`。
2. 安装并启动：

   ```bash
   sudo apt install ./TV_<版本>_amd64.deb
   tv-player   # 或从应用菜单打开「TV」
   ```

3. 首次打开只有壳，进入 **设置 → 本机插件**，点「填入官方源」（随 Release 发布）后下载「影视后端」及需要的运行时。
   也可以填自建 `packages.json`；没有服务器时用「粘贴 JSON」+「导入本地包」离线安装。
4. 进入 **设置 → 搜索与源**，导入你自己的源包，见 [导入源包](site/docs/guide/source-pack.md)。

升级：应用内更新已移除。下载新版 deb 覆盖安装即可，数据目录保留；插件在「本机插件」里单独更新。

---

## 从源码构建

要求：

- Node 22+、pnpm 11（仓库 `packageManager` 为 `pnpm@11.9.0`）
- Rust stable
- JDK 21+（`server/build-plugin-linux.sh` 用 `javac --release 21`）
- Python 3（pyrt 插件与校验工具需要系统 `python3`，不打包解释器）
- Tauri 2 的 Linux 构建依赖（Debian/Ubuntu：`libwebkit2gtk-4.1-dev`、`libayatana-appindicator3-dev`、`librsvg2-dev`、`patchelf`、`build-essential`）

```bash
# 1. 前端依赖
cd client && pnpm install

# 2. 出 deb（内部依次构建 web、apiserver 插件、Tauri 壳）
bash client/apps/desktop/build-linux.sh

# 3. 可选：构建其余本地插件
bash deploy/scripts/build-plugins-linux.sh
```

产物：

- 安装包：`client/apps/desktop/src-tauri/target/x86_64-unknown-linux-gnu/release/bundle/deb/*.deb`
- 插件：`server/build/plugins/<id>/`
- 插件清单：`bash server/build-release-linux.sh -o release/v<版本>`

版本号统一由 `deploy/scripts/bump-version.sh` 维护；构建前可跑 `bash deploy/scripts/verify.sh --fast` 自检。详见 [构建与发版](site/docs/dev/build-release.md)。

---

## 插件

安装包只有壳，后端与运行时按需下载到 `~/.local/share/com.tv.player/plugins/`：

| 插件 | 作用 | 端口 |
|---|---|---|
| `apiserver` | JVM 宿主：站点分派、搜索、播放、代理、片库、弹幕 | 9979（备用 9980–9985） |
| `drpy` | Node 运行时，跑 `.js` / drpy 源 | 9330（备用 9331–9334） |
| `pyrt` | Python 源运行时（依赖系统 `python3`），`.js` 转发给 drpy | 19331（备用 19332–19335） |
| `danmu-api` | 弹幕聚合，可选；**AGPL 上游不随公开构建分发**，未装时用内置直连 | 9321（备用 9322–9325） |
| `node` | drpy / 弹幕所需的 Node 运行时（工具型） | 无 |
| `ffmpeg` | 片库 / 播放转码 | 无 |

清单是 `packages.json`（`index.json` 是兼容别名）。插件版本各自独立，`apiserver` 与应用版本一致。

---

## 源包

源包由用户自行准备，仓库不附带任何站点配置、spider jar 或第三方令牌。支持 CatVod / TVBox / Fongmi 系 spider jar、drpy `.js`、`.py`、苹果 CMS 直连、多仓索引和 `/config.json`。

- [导入源包](site/docs/guide/source-pack.md)
- [源包与配置格式](site/docs/ecosystem/source-format.md)
- 校验工具：[`deploy/source-pack/`](deploy/source-pack/README.md)

JVM 端导入 dex 形态的 spider jar 时会自动 `Dex2Jvm` 转 class 并缓存；站点级 dex jar 在挂载阶段也会转换。

---

## 仓库结构

```
TV/
├── client/
│   ├── apps/web/       Vue 3 + TypeScript + Vite + Tailwind v4
│   ├── apps/desktop/   Tauri 2 壳（deb）
│   └── brand/          图标单一源（SVG）+ 生成脚本
├── server/
│   ├── host/           JVM 宿主（ApiServer.java + routes/ + core/ + sources/）
│   ├── drpy/           drpy Node 运行时（打成插件）
│   ├── pyrt/           Python 源运行时（打成插件）
│   └── plugin-manifests/  本地插件 manifest
├── deploy/             构建单元、载荷契约、发版与校验脚本
├── site/               文档站（VitePress），技术文档正文在 site/docs/
├── docs/               公开文档索引（正文都在 site/docs/）
├── smoke/              冒烟与调试脚本
└── data/               本地运行时数据（默认不入库）
```

`node_modules/`、`build/`、`data/`、`release/` 等本地产物不入库。

---

## 参考项目

以下项目只作协议、契约与交互参考，不作为运行时依赖：

| 项目 | 参考了什么 |
|---|---|
| [Fongmi/TV](https://github.com/Fongmi/TV) | `/config.json` 九字段、`spider;md5` 语义 |
| [Fongmi/CatVodSpider](https://github.com/Fongmi/CatVodSpider) | spider jar 的 class 结构与动态加载模型 |
| [huangxd-/danmu_api](https://github.com/huangxd-/danmu_api) | 弹幕聚合协议与两段式取弹幕 |
| [LibreSpark/LibreTV](https://github.com/LibreSpark/LibreTV) | 选线规则与季数感知过滤思路 |
| [MoonTechLab/LunaTV](https://github.com/MoonTechLab/LunaTV) | 用户态存储接口化思路 |

> 这些项目只作只读参考，本仓库不包含其源码。

---

## 许可

本项目采用 [GNU General Public License v3.0](LICENSE)（GPL-3.0-only）：

- 可以自由使用、修改、分发，也可以商用。
- 分发时必须提供对应源码、保留版权与许可声明，并以相同许可授权衍生作品。
- 「TV」名称与图标不随 GPL 授权，修改版本请使用不同名称与图标。
- 本项目不提供任何内容源，用户自行承担合规责任。
