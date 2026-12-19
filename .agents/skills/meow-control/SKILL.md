---
name: meow-control
description: 用TV应用自带的 MCP 操作/调试 Linux 桌面版TV。需要读页面状态、复现界面问题、截图、点按输入、查网络或控制台、跑业务工具（搜索/播放/缓存/日志/诊断）时使用。统一走仓库里的 smoke/meow_mcp.py。
metadata:
  type: skill
  version: "2.0.0"
---

# TV应用控制（Linux 桌面版，走应用内置 MCP）

驱动**真实运行中的TV**做验收与排障。工具由桌面壳自己暴露（`pc_*` + 业务工具 `meow_*`），
不需要外部浏览器、不需要手写调试协议。

## 这套东西在哪

| 东西 | 位置 |
|---|---|
| 本技能（仓库唯一真源） | `.agents/skills/meow-control/SKILL.md` |
| MCP 客户端（唯一实现） | `.agents/skills/meow-control/scripts/meow_mcp.py`（纯标准库）；`smoke/meow_mcp.py` 是兼容入口 |
| MCP 服务与 `pc_*` 工具 | `client/apps/desktop/src-tauri/src/mcp.rs` |
| `meow_*` 业务工具 | `client/apps/web/src/ai/tools.ts`（面板与外部桥同一批实现） |

**安装到本机**（ZCode 在项目内会自动发现 `.agents/skills/`，通常不需要装）：

```bash
# 仓库技能是唯一真源（含 scripts/meow_mcp.py）；装到用户级只是拷贝，改完仓库要重跑一次
cp -r .agents/skills/meow-control ~/.zcode/skills/
```

用户级同名技能会**遮蔽**仓库副本；两处不一致时以仓库为准。

## 何时用

- 装了新 deb / 新插件，要确认没坏
- 用户说“某功能不对/点了没反应/黑屏”，要复现并取现场
- 要确认后端、插件、弹幕、播放器状态
- 要查前端 JS 报错、某个请求为什么失败、性能哪一步慢
- 要让 AI/脚本替用户搜索、取播放地址、看缓存与日志

**不要**用它做：无窗口环境（纯后端/浏览器开发态没有 MCP）、文件上传下载、视频像素级截帧。

## 前置：先探活，再动手

```bash
python smoke/meow_mcp.py probe
```

MCP 端口**不写在** `~/.zcode/tv-mcp.json` 里（该文件只有 pid / version，
且 pid 可能是上次运行的）。真实判据是扫 **9339–9346** 的 `/health`，看谁自报
`server: "tv-player"`。

```bash
curl -s --max-time 5 http://127.0.0.1:9339/health
```

| 字段 | 含义 | 异常时 |
|---|---|---|
| `server` | 必须是 `tv-player` | 不是 → 这个端口不是TV，继续扫 |
| `cdp_ready` | 调试桥是否可用（历史键名） | `false` → 重启应用 |
| `plugins[].phase` | sidecar 状态 | 非 `ready` 看 `error` |
| `version` | 应用版本 | 与预期不符先查是不是旧包 |

## 客户端：`smoke/meow_mcp.py`（兼容入口，实现在本技能 `scripts/`）

```bash
python smoke/meow_mcp.py probe
python smoke/meow_mcp.py tools --target pc
python smoke/meow_mcp.py call pc_eval --target pc --args '{"expression":"location.hash"}'
```

没有仓库副本时，把 `smoke/meow_mcp.py` 拷出来单独用即可（纯标准库，无依赖）。
按站点说明独立安装 skill 时，客户端在 `~/.zcode/skills/meow-control/scripts/meow_mcp.py`，
参数与上面完全一样，只换脚本路径。安装方式见 `site/docs/guide/automation.md`。

## 工具清单

### 读状态（只读，可随便调）

| 工具 | 用途 |
|---|---|
| `pc_eval {expression}` | 页面内执行 JS；没有 `pc_state`，状态用 `pc_eval` 取 |
| `pc_dom` | DOM/可见文本摘要，用来定位按钮 |
| `pc_console` | JS 错误与堆栈（带路由） |
| `pc_network` | fetch/XHR：状态码、耗时、失败原因 |
| `pc_danmaku` | 弹幕渲染器状态（canvas/active/queue） |
| `pc_perf` | 导航时序与最慢资源 |
| `pc_screenshot` | 截图 |
| `pc_backend` | 后端基地址 / 应用与页面状态 |
| `pc_plugins` | 本地插件状态 |

### 做动作（会改状态，谨慎）

`pc_click` / `pc_type` / `pc_key` / `pc_hover` / `pc_drag` / `pc_wait` / `pc_navigate`。
用真实鼠标事件验证点击类问题；合成 `click` 常打不到正确 target。

### 业务工具（`meow_*`）

`meow_state`（任何任务开始前先调）、`meow_logs`、`meow_diagnose`、
`meow_search` → `meow_play`、`meow_sources`、`meow_library`、`meow_live`、
`meow_danmaku`、`meow_cache`（只读；`meow_cache_start` 是写操作，不进外部桥）。

## 常用配方

**播放失败**：`meow_diagnose` → 不够再 `meow_logs {minLevel:"warn", limit:50}` →
`pc_network {only_failed:true}` 看是哪一层失败。

**检查更新 UI**：`pc_eval` 切 `#/settings` → 点「更新」→ 读
`document.querySelector('[data-update-center]').innerText`；弹框读 `[role=dialog]`。

**搜索并播放**：`meow_search {keyword}` 取 `site` + `vod_id` → `meow_play`。

## 红线（踩过的，必须遵守）

1. **默认只读**。任何「更新 / 安装 / 卸载 / 删除 / 清空 / 重启 / 退出」动作，
   先向用户确认。**不要点更新弹框里的「更新」**——会真的下载安装包并拉起安装器
   （2026-11-16 事故：脚本误点，用户屏幕上弹出了安装向导）。
2. **同一台机器只跑一个 PC 实例**。要并行必须同时隔离：独立的应用数据目录
   （WebKit 数据目录）并**只调用该实例自己的 MCP**（端口从该进程的 netstat 取）。
   否则 `pc_eval` 会打到**别的实例**上——这是上面那次事故的根因。
3. 动手前核对 `~/.zcode/tv-mcp.json` 的 `pid` 与目标进程一致；这个文件会被
   每次启动重写，不能当“还活着”的证据。
