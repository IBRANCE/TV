# pyrt · Python 源侧车

给 meow 后端当 `jsRuntime` 用的 Python 运行时。**一个地址同时服务两种源**：

| 源类型 | 处理 |
|---|---|
| `.js` / `.mjs` / `js:<内联>` | 原样转发给 drpy（`PYRT_DRPY`） |
| `.py` | 本地 CPython 执行 |

协议与 drpy 完全同形，所以后端、前端、配置都不用改分派逻辑：

```
POST /{site}/{action}
X-DRPY-Api: <脚本地址，URL 编码>
X-DRPY-Ext: <站点 ext，URL 编码，可选>
Body:       {"wd": "...", "quick": false, "pg": "1"} 等
```

## 为什么是"路由器"而不是新增一个 policy 键

后端只认 `policy.json` 的 `jsRuntime` 一个地址。让 pyrt 接管这个地址、
内部再按 api 后缀分流，Java 侧一行都不用改；反过来新增 `pyRuntime` 键
要动 shared 源码（JVM 侧），且要维护两套健康检查与熔断。

## 部署形态

### 桌面插件

`server/plugin-manifests/pyrt.manifest.json`，与 drpy 并列，由桌面壳安装与启动。

**不需要用户预装 Python 依赖**：`bash server/build-plugin-pyrt-linux.sh` 把 `pyrt.py`、
`scripts/base` 与 `vendor/`（纯 Python 依赖 + abi3 的 pycryptodome）打进插件；
解释器用系统 `python3`，manifest 的 `exec` 指向它。与 node 插件自带 `node` 是两种做法：
Python 侧不想捆一个上百 MB 的解释器。

插件启动时把 `pyRuntimeAddr` 写进 policy.json（`.js` 仍归 drpy）。

环境变量见下表。

| 变量 | 默认 | 说明 |
|---|---|---|
| `PYRT_PORT` | `19331` | 监听端口 |
| `PYRT_BIND` | `127.0.0.1` | 桌面插件只绑回环；自己起独立进程跨机访问时才改 `0.0.0.0` |
| `PYRT_DRPY` | `http://127.0.0.1:19330` | `.js` 转发目标 |
| `PYRT_SCRIPTS` | `<pyrt.py>/scripts` | 脚本根目录，其下需有 `py/` 与 `base/` |

## 目录结构

```
server/pyrt/
├── pyrt.py              # 侧车主程序（入库）
├── requirements.txt     # 依赖（入库）
├── scripts/
│   ├── base/spider.py   # vbox 基类契约（入库）
│   └── py/*.py          # 各站点实现（.gitignore，由源包导入）
```

`scripts/py/` 是私有内容，与 `spider.jar` / `config.sites.json` 同性质，
不入公开库。

## 实测记录（2026-11-25）

```
1) .py 本地执行
   list: 40 first: 小少婦背著老公出來掙外快,叫聲淫蕩口活一
2) .js 转发 drpy（内联脚本）
   {"list":[{"vod_id":"f1","vod_name":"forward-ok:hello"}]}
```

两个真 bug 是这一轮修掉的：
- `forward_drpy(handler, body)` 里写成 `handler.get(...)`，Handler 没有这个方法
  （应为 `handler.headers.get`）→ 所有 `.js` 转发报
  `'Handler' object has no attribute 'get'`
- `.js` 判据只看 `endswith(".js")`，漏了带 query 的 `a.js?v=3` 和 `js:` 内联形式
  → 这些 api 被判成 py 路径去 import，报 `py script not found`
