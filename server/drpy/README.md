# drpy 运行时插件

把 `.js`（drpy）源接到 Node 里执行。后端不内置 JS 引擎，而是把请求转给这个进程。

## 为什么独立进程

- CatVod 上游自己就是外挂 Node 服务（`NodeRuntimeApi.SERVICE_CLASS = ...NodeService`）；
- drpy 脚本按 Node/QuickJS 的全局（`req` / `pdfh` / `pdfa`）编写，Node 下行为最一致；
- PC 发布包里本来就有 `node.exe`（danmu 插件带），单独起一个进程即可。

## 协议

后端发 `POST /{site}/{action}`，body 与 `/api/{site}/{action}` 完全一致，
另外两个头告诉运行时加载什么：

| 头 | 含义 |
|---|---|
| `X-DRPY-Api` | 脚本地址（绝对 http/https，或本地绝对路径） |
| `X-DRPY-Ext` | 站点 ext（URL 编码，避免中文乱码） |

运行时用 HTTP 状态 + JSON body 回应；脚本出错也返回 `200` + `{"code":-1,"msg":...}`，
这样后端只记一次"源失败"，不会当成运行时崩了。

## 远程模块策略（重要）

生态里 `drpy2.min.js` 是 ES 模块，除了 `assets://js/lib/*` 还会**纯副作用地**
`import` 三个混淆命名的远程脚本（实测为 `https://down.nigx.cn/qu.ax/{cLFE,kOUW,ucoN,XUKQ}.js`）。
默认策略：

| 环境变量 | 行为 |
|---|---|
| （默认） | 遇到远程 import 直接报错，说明缺哪个 |
| `DRPY_STRIP_REMOTE=1` | 当作空模块跳过（**不执行**远程代码） |
| `DRPY_ALLOW_REMOTE=1` | 真拉取并执行（有供应链风险，仅在明确信任时用） |

打包清单默认写 `DRPY_STRIP_REMOTE=1`。

## drpy2 规则：优先走 drpy3（2026-12-18）

`api` 命中 `/drpy2(\.min)?\.js/i` 时，worker 先走 `drpy3-engine.js`：

1. 取 `ext` 规则文本（http(s) URL / 绝对路径 / 相对 `server/drpy` 或 cwd 的路径）；
2. `rt.load2x(rule)` 直接求值 `var rule`，绕开旧引擎「相对 ESM 模块被拒」（G1）；
3. 按 action 调 drpy3 的 `home/category/detail/search/play/proxy/action`，
   返回值形状与旧 `dispatch` 一致（对象由 worker 序列化）；
4. 加载/调用抛错才回落 `host.loadSpider`。已经用掉 3.5s 预算或超时错误不再回落，
   否则旧引擎再拉一次 `drpy2.min.js` 必然超过 worker 的 6s。

引擎产物在 `lib/drpy3/`：drpy3 **0.1.0**（`hjdhnx/drpy3` @ `0d6ca01`，2026-12-17），
MIT，来源与升级步骤见该目录 `NOTICE` 与 `LICENSE`：
`drpy3.esm.min.js` + `drpy3-peer.js` + `drpy3-globals-capture.js` + `drpy-core-lite.min.js`。
四个文件缺一不可，`lib/drpy3/package.json` 的 `"type":"module"` 也不能删。

时间预算：后端读超时 8s → worker 单任务 6s → 适配层整体 5s；单次 HTTP 3s。
环境变量：`DRPY3_DEADLINE_MS` / `DRPY3_REQ_TIMEOUT_MS` / `DRPY3_ACTION_TIMEOUT_MS`。

**边界**：drpy3 只接 drpy2 `var rule` 方言。普通 `var spider`、ESM `export default`、
vbox/Fongmi 短名蜘蛛仍是旧签名，继续走 `host.js`，不要往这里搬。
规则里的同步 CPU 死循环无法抢占（JS 单线程），仍由 `server.js` 的 6s 终止 worker 兜底；
网络等待与整体 5s 截止时间由适配层先返回可读错误。

**信任边界（必读）**：drpy3 在 worker 主 realm 求值规则，规则能拿到 `process`/`require`，
等价于 jar/pyrt 的“任意代码”能力，**不再有旧 host 的 vm 弱隔离**。源包与 ext 规则 URL
必须按可信代码对待；不要把不可信第三方规则直接交给 drpy3。要跑不可信源需把引擎放进
受限子进程（Node permission model / bwrap）。

## 已支持 / 未支持

已支持：`req`（同步 HTTP，含 `returnObj`）、`pdfh`/`pdfa`/`pd`（`a&&href`、`&&Text`、`:eq(n)` 这类链式选择器）、`joinUrl`、`md5`、`base64Encode/Decode`、`local`、`log`、`sleep`、`json2str`、`pick`。
模块：`assets://js/lib/x.js`（优先读插件 `lib/`，缺失时退到 npm 同名包）、npm 裸名、远程（受上表控制）。

已支持（2026-10-23 补齐）：**drpy2 按站规则文件**（`ext: "./js/xxx.js"` 或绝对 URL）。

规则文件的取值方式是「我们自己预取源码，再走 init 的字符串分支」，不交给引擎自己取——
引擎的 `request()` 会把结果吞成空串，表现为 `init` 成功但 `home` 永远空。

为对齐 CatVod 的 JS 宿主，运行时还做了几处契约修补（都有注释说明原因）：
`req()` 返回 `{code,headers,content}`（可字符串化）、vm 上下文内注入 `String.prototype.rstrip`、
`cheerio.jinja2` 模板渲染、`CryptoJS` 全局、`import` 默认导入兼容 CJS、
剥离远程模块时给递归桩、以及把引擎里的 `let d=[]` 改成 `var`（QuickJS 允许、V8 不允许的 var/let 冲突）。

未支持：`aes/rsa/jsp/xbpq` 等扩展算法（`CryptoJS` 已可用）、`openWeb`（需要浏览器）。

## 本地跑

```bash
cd server/plugins/drpy
npm install
DRPY_PORT=9330 node server.js
```

健康检查：`curl http://127.0.0.1:9330/health`
