# 插件与安装

桌面版安装包（deb）只含外壳与内置 Web 前端，后端、源运行时、弹幕与转码工具
都是插件，第一次使用时按需下载。所以装完直接打开会看到「后端未连接」——
这不是故障，是分发方式。

## 为什么要插件化

| 方案 | 安装包 | 代价 |
|---|---|---|
| 后端与运行时打进安装包 | 大 | 所有用户都为用不到的功能付体积与更新流量 |
| 插件化（现状） | 只含壳与前端 | 首次使用多一步下载 |

## 有哪些插件

| 插件 id | `capability` | 作用 | 进程 / 端口 | 依赖 |
|---|---|---|---|---|
| `apiserver` | `backend` | 宿主后端：搜索 / 详情 / 播放 / 代理 | `java`，9979（备用 9980–9985） | 系统 `java`（JRE 21+） |
| `drpy` | `runtime` | JS（drpy）源运行时 | `node`，9330（9331–9334） | `node` 插件 |
| `pyrt` | `runtime` | `.py` 源运行时 | 依赖系统 `python3`，19331（19332–19335） | — |
| `danmu-api` | `danmaku` | 弹幕多源聚合（AGPL 可选件，不随公开构建分发） | `node`，9321（9322–9325） | `node` 插件 |
| `ffmpeg` | `tool` | 转码器（无进程），装后写 `ffmpegPath` | — | — |
| `node` | `tool` | Node 运行时，drpy / danmu-api 依赖它 | — | — |

依赖关系：`drpy` / `danmu-api` 在清单里声明 `requires: ["node"]`，装它们时自动级联
下载 node；`pyrt` 依赖系统 `python3`（插件只带 `pyrt.py` 与纯 Python 依赖）；`apiserver` 依赖系统
`java`（不打包 JRE，插件只带 jar）。

公开构建不包含 Guard 支持包：遇到加密 Guard 源会提示「该源在当前构建不可用」，
其它源不受影响。

`capability` 只决定应用怎么**识别**插件（`backend` → 后端地址，`danmaku` → 弹幕服务）；
**是否自动接线**看 manifest 的 `inject`（drpy 写 `jsRuntime`，pyrt 写 `pyRuntimeAddr`，
danmu-api 写 `danmakuApi`，ffmpeg 写 `ffmpegPath`）。

## 怎么装

1. 打开 设置 →「本机插件」。不会自动预置源；点「填入官方源」（随 Release 发布），
   或点「添加」填自己的 `packages.json`，或点「粘贴 JSON」导入清单。
2. 点对应插件的「下载」。要用 JS 源就加装 drpy；ffmpeg 按需装。
   弹幕增强（danmu-api）不随公开构建分发，不装时自动用内置直连（爱奇艺 / 腾讯）。
3. 装完自动解压、校验、启动，健康检查通过后首页恢复。清单拉不到时可以用
   「粘贴 JSON」或「导入本地包」（zip）离线安装。

详细操作见 [PC 桌面端](/guide/pc)。

::: details 内部机制：下载、校验、替换与目录布局（排障时看）

**安装流程**

```
读插件源 → 拉 packages.json → 选插件 → 下载 zip
  → 校验 SHA256 → 解压到 plugins.d/ → 原子 rename 到 plugins/
  → 启动进程 → 健康检查
```

几个关键设计：

- **SHA256 与清单不一致就删包报错**，不会留下半个插件
- **解压与替换都是同盘 rename**：升级时旧目录先移到 `plugins.d/<id>.bak`
- **装完自动启用并启动**，用健康检查验证；**起不来就把 `.bak` 挪回原位并报
  「新版本启动失败，已回滚」**，成功后 `.bak` 才删除
- **离线「导入本地包」不做启动验证**，起不来只能重装或手工把 `.bak` 挪回
- **端口自动协商**：首选端口被占用就按 manifest 的 `portFallback` 顺延
- **健康检查通过才算装好**：默认 45 秒超时、500 ms 轮询（manifest 可覆盖）
- 下载缓存在 `plugins.d/download-cache/`：zip 的 sha256 与清单一致就直接复用，
  失败会换线路重下（不做断点续传）

**目录布局**（Linux，`{appData}` = `~/.local/share/com.tv.player`）

```
~/.local/share/com.tv.player/
├── plugins/                 生效目录
│   ├── apiserver/
│   └── node/
├── plugins.d/               暂存与回滚
│   ├── <id>-<ver>.tmp/      解压中
│   ├── <id>.bak/            升级前的旧版本
│   └── installed.json       安装记录（版本 / sha256 / 时间）
├── data/                    数据目录（policy.json、config.sites.json 等）
├── plugin-sources.json      插件源列表
├── plugin-token.txt         插件源访问令牌（可选，一行纯文本）
└── enabled.json             启停状态
```

`data/` 与插件目录分离：升级或卸载插件不会动观看记录与站点配置。

:::

## 自动接线

带 `inject` 的插件启动成功后，应用把它的实际地址写进 `data/policy.json`：

```json
{
  "danmakuApi": "http://127.0.0.1:9321",
  "jsRuntime": "http://127.0.0.1:9330",
  "pyRuntimeAddr": "http://127.0.0.1:19331",
  "ffmpegPath": "/…/plugins/ffmpeg/ffmpeg"
}
```

规则：

- **不覆盖用户手填的值**。你把 `danmakuApi` 指到 NAS 上的服务，插件启动不会改回本机。
- manifest 声明 `force: true` 时，只允许覆盖**另一个本机插件**留下的地址
  （`127.0.0.1` / `localhost`）；局域网地址与域名永远不覆盖。
- **端口顺延不会改写已有值**：上次写的 9321 被占用、这次协商到 9322，字段仍是 9321。
  想让它跟随新端口，先清空该字段再重启插件。
- 写配置失败只记在插件状态里（「已启动，但写配置失败」），不算启动失败。

## 版本规则

应用与各插件**各自独立演进**：

- 应用与 `apiserver` 通常同版发布；`drpy`、`pyrt`、`danmu-api`、`node`、`ffmpeg`
  跟随各自上游，与应用版本无关。实际版本以插件列表和更新清单显示为准。
- 版本逐段比较，远端更高才显示「可升级」；不会自动降级。
- 条目级 `min_app_version` 不满足时拒绝安装，并提示需要更高版本的应用。
- **改了插件内容必须同时升 manifest 里的 `version`**：客户端只按版本号判断有没有更新，
  改了内容不升版本 = 用户永远收不到。

不要为了「看起来整齐」强行对齐版本——每次改前端都重发几十 MB 的后端包没有意义，
体积以清单里的 `size` 为准。

## 从哪拿插件

| 来源 | 说明 |
|---|---|
| 官方 Release 的 `packages.json` | 随 Release 发布；应用不自动预置，点「填入官方源」加入 |
| 自建静态托管 | 见 [自建插件源](/ecosystem/plugin-source) |
| 别人的源 | 只要清单格式与 SHA256 正确就能用 |

::: warning 第三方插件源有风险
插件是**本地可执行程序**，安装即在你机器上运行。只使用你信任的源，并确认清单里的
`sha256` 与下载内容一致。应用本身只做校验，不判断插件行为。
:::

## 写自己的插件

manifest 字段、占位符、可执行文件查找顺序与自动接线规则见
[插件 manifest 规范](/ecosystem/plugin-manifest)。

## 相关文档

- 插件系统设计与故障排查：[插件系统](/dev/plugin-system)
- 桌面端操作步骤：[PC 桌面端](/guide/pc)
- 自建插件源：[自建插件源](/ecosystem/plugin-source)
