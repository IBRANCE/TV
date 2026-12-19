# 脚本与 AI 操作TV（MCP）

TV的 **Linux 桌面客户端**内置了一个 **MCP 服务**（Model Context Protocol，JSON-RPC 2.0），
把「读页面状态、执行 JS、截图、点按输入、查网络与控制台、调用业务工具」暴露给
外部脚本或 AI 代理。它不是播放接口，也不参与日常使用，属于**验收与排障用的控制面**。

> 只想看片子不需要这一页。这里面向两类人：写自动化/冒烟的开发者，以及想让 AI
> 直接操作TV的用户。

## 能做什么

| 用途 | 具体能力 |
|---|---|
| 真机验收 | 截图、读 DOM/路由、点击/拖拽/输入、等待条件 |
| 排障复现 | 读 console 错误、网络请求记录、弹幕与播放器状态 |
| 自动化驱动 | 执行任意 JS、调用 12 个业务工具（搜索/播放/缓存/日志/诊断/链路…） |
| 健康检查 | 应用版本、页面 URL、后端地址、插件状态、调试桥是否就绪 |

## 安全边界

| 项 | 值 |
|---|---|
| 监听 | `127.0.0.1:9339–9346`，只本机，不对外网开放 |
| 鉴权 | 无（仅回环可访问） |
| 启停 | 随应用启动 / 退出，没有独立进程；设置 →「维护」→「调试」里能看到服务地址与探测区间（只读） |

应用同一时刻只允许一个实例（重复启动会唤到前台），所以不用担心里面有两个 MCP 服务在抢端口。

## 接入

1. 启动桌面应用（MCP 随应用生命周期，没有独立进程可重启）。
2. 找端口：**不要依赖应用写的进程信息文件里的端口**（该文件只存 pid、版本、app 与端口区间，
   而且 pid 可能是上次运行的）。正确做法是扫 9339–9346 的 `/health`，看谁自报
   `server: "tv-player"`：

   ```bash
   curl -s --max-time 5 http://127.0.0.1:9339/health
   ```

   关键字段：`server`（须为 `tv-player`）、`cdp_ready`（历史键名；false = 调试桥不可用，重启应用）、
   `plugins[].phase`（sidecar 状态）。

3. 调用工具（推荐用仓库里的统一客户端）：

   ```bash
   python smoke/meow_mcp.py probe                 # 自动发现本机桌面端的 MCP
   python smoke/meow_mcp.py tools --target pc     # 列出 18 个 pc_* 工具
   python smoke/meow_mcp.py call pc_eval --target pc \
     --args '{"expression":"location.hash"}'
   ```

最小 JSON-RPC 示例（不用客户端时）：

```bash
curl -s -X POST http://127.0.0.1:9339/mcp \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call",
       "params":{"name":"pc_eval","arguments":{"expression":"location.href"}}}'
```

## 工具一览

| 类 | 工具 |
|---|---|
| 状态 | `pc_eval` `pc_dom` `pc_console` `pc_network` `pc_perf` `pc_danmaku` `pc_plugins` `pc_backend` `pc_screenshot` |
| 动作 | `pc_click` `pc_type` `pc_key` `pc_hover` `pc_drag` `pc_wait` `pc_navigate` `pc_plugin_start` `pc_plugin_stop` |

`pc_dom` 取页面结构，`pc_eval` 执行 JS（页面状态也用它，没有单独的 `pc_state`）；
`pc_wait` 支持 selector / text / expression / video_ready 四种条件；
`pc_plugins` 看插件状态，`pc_plugin_start` / `pc_plugin_stop` 单独起停某个插件；
`pc_backend` 看后端地址与 health；`pc_console` 读页面 JS 报错，`pc_network` 读请求记录；
`pc_danmaku` 读弹幕画布状态（canvas 内容 DOM 读不到）；`pc_perf` 读导航与请求耗时统计（p50/p90/p99、最慢的几条）。

另有 13 个业务工具：`meow_state`、`meow_logs`、`meow_diagnose`、`meow_search`、
`meow_play`、`meow_sources`、`meow_library`、`meow_live`、`meow_danmaku`、`meow_cache`、`meow_doctor`、`meow_trace`、
`meow_source_probe`（源探测：探活 → tab/列表/剧集 → 播放；`depth=sample` 每站覆盖、随机抽检一集）。
建议任何任务先调 `meow_state` 建立上下文。

## 给 AI 安装 Skill

仓库里带了一份现成的控制技能：`.agents/skills/meow-control/SKILL.md`，客户端实现是
`.agents/skills/meow-control/scripts/meow_mcp.py`（纯标准库、无第三方依赖）；
`smoke/meow_mcp.py` 是同一实现的兼容入口，老命令不用改。

支持 `.agents/skills/` 的宿主会直接发现项目内技能，通常在仓库里打开就能用，不用另装。
仓库副本是唯一真源：仓库更新后如拷过别处，要重新拷一次；两处不一致时以仓库为准。
装好后对 AI 说「用 TV 的 skill 验一下 / 操作一下」即可触发。

## 注意

- 升级只走 Releases 的新版 `deb` 覆盖安装；应用内更新已移除，没有「更新」按钮可点。
- 端口会顺延（后端 9979→9980–9985，MCP 9339→9346），每次以 `/health` 为准。
- 调试桥是 Linux WebKitGTK 的 `webkit_bridge`（无 CDP、无端口）；`cdp_ready:false` 就重启应用。
- 改 `localStorage` / 设置项做实验后记得还原。

## 相关文档

- 桌面端安装、端口与数据目录：[Linux 桌面端](/guide/pc)
- 排障日志与健康接口：[诊断手册](/reference/diagnostics)
- 应用内 AI 助手（另一套工具集）：[AI 助手](/guide/ai)
