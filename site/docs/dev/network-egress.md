# 网络出口（代理 / 安全 DNS / GitHub 加速）

> **状态：已实现**。只覆盖当前交付形态：Tauri 桌面壳 + 本机 apiserver + 本机插件（drpy / pyrt / danmu-api）。
> 不覆盖整机 TUN / VPN / DNS 分流——那是用户环境的职责。

## 0. 一句话

**代理属于后端，GitHub 加速属于前端，safeDns 只属于后端解析层；三者按链路各管一段，只有代理与 safeDns 互斥。**

## 1. 谁走哪条出口

| # | 链路 | 执行端 | 控制机制 |
|---|---|---|---|
| 1 | 源站搜索/详情/解析、原生源、jar 请求 | 后端 | 代理 > safeDns > 直连 |
| 2 | 刮削（豆瓣）、海报 | 后端 | 同上 |
| 3 | jar / 源包下载（`Jars`） | 后端 | 同上 |
| 4 | 转码探活、直播探活 | 后端 | 同上 |
| 5 | 弹幕抓取、`/api/proxy/stream`、`/api/proxy/image` | 后端 | 同上（SSRF 判定在选出口**之前**） |
| 6 | 缓存回源（`VideoCache`） | 后端 | 同上 |
| 7 | LLM 中转（`LlmRelay`） | 后端 | 同上（HTTP 目标时代理可见明文，UI 提示） |
| 8 | 网页播放（`<video>` / hls.js） | 后端中转 | 一律经 `/api/proxy/stream`，因此自动受后端代理影响 |
| 9 | 插件 / 源包清单 / 更新日志（候选 URL 由前端算） | 前端 | GitHub 加速候选 > 直连；**`policy.proxy` 不代 WebView 的 `fetch`** |
| 10 | 上述下载的实际执行（桌面壳 Rust `curl`） | 桌面壳 | `egress.rs` 的 `--proxy`（候选 URL 先由加速生成） |
| 11 | 后端拉起的子进程（ffmpeg 等） | 后端 | `Outbound.applyEnv()` 注入环境变量 |
| 12 | 本地插件进程（drpy / pyrt / danmu-api） | 桌面壳 | **不注入代理**：`plugins.rs` 的 `start()` 只写 `manifest.env` 并替换占位符，没有 `HTTP_PROXY` |
| 13 | 投屏 SOAP（`Cast`）、局域网扫描 / 设备访问 | 后端 / 前端 | **永远直连** |

第 12 条是桌面版的实际边界：插件进程是壳拉起的独立进程，代理只写在后端 `policy.json`，
壳不会把它翻译成 `HTTP_PROXY`。要让 drpy/pyrt 自己出站也走代理，只能由用户在自己启动
它们时设环境变量；**不要写成"配一次代理就全链路生效"**。

## 2. 后端出站顺序（唯一一份）

```
① 局域网 / 本机 / 链路本地 → 直连（硬白名单）
② 显式代理（policy.proxy）→ HTTP / SOCKS5
③ safeDns → DoH 解析 + 直连 IP（仅 https）
④ 直连
```

代码在 `server/host/src/shared/core/Outbound.java` 与 `ApiServer.openStream()`：

- **配置**：`policy.json` 的 `proxy{url,connectTimeoutMs}`，`url` 支持 `http://` 与 `socks5://`
  （`socks://` 等价），可带 `user:pass@`；默认端口 8080（HTTP）/ 1080（SOCKS），
  连接超时默认 8000ms、最小 1000ms（`Outbound.parse()`）。
- **SOCKS 用 `createUnresolved`**：域名交给代理解析（`socks5h` 语义），否则本地先解析一遍，
  代理的解析优势就没了。
- **② 与 ③ 互斥**：`openStream()` 里 `safeDns = !Outbound.enabled() && (forceDoh || policy.safeDns)`，
  代理启用时 DoH 分支整体跳过（DoH 会直连解析出的 IP，等于绕过代理）。
- **hosts 表先于 DoH**：`config.sites.json` 的 `hosts` 只覆盖 **http** 目标
  （`ApiServer.tableHostOverride()`），https 不走它——否则 SNI 与证书校验会对不上。
- **② 失败不自动降级直连**：代理失败直接报错（`Outbound.ProxySelector.connectFailed` 不重试），
  需要直连由用户显式关掉代理，避免真实 IP 泄露。
- **① 永远优先**：`localhost` / `127.*` / `::1` / `0.0.0.0` / `10.*` / `192.168.*` /
  `172.16-31.*` / `169.254.*` / `*.local` / `*.lan`，再加代理自身地址（防"代理的代理"死循环），
  见 `Outbound.isLocal()` / `proxyFor()`。白名单是硬编码，`policy` 改不了。
- **热生效**：配置缓存用 `policy.json` 的 `mtime*31+size` 做版本号，改完下一次请求生效，不用重启
  （`Outbound.version()`）。
- **凭据**：`Authenticator` 只在 `RequestorType.PROXY` 时给用户名密码，不影响目标站点的 401；
  OkHttp 走 `Outbound.okAuthenticator()`。

## 3. 安全 DNS（safeDns）

- 开关与 provider：`policy.safeDns` + `policy.dnsProvider`；provider 可以是内置名，
  也可以是 `config.sites.json` 的 `doh` 表里给的完整 URL；都没配时默认 `ali`。
- **只对 https 生效**：http 目标直接按原样连接（`openStream()` 的
  `if (!safeDns || !"https".equalsIgnoreCase(u.getProtocol()))`）。
- **解析出 IP 但保留域名做 SNI 与证书校验**（`SniSocketFactory` + `verifierFor()`）：
  把 URL 换成纯 IP 会给前置 CDN 一个 IP 形式的 SNI，直接握手失败——这条踩过
  （代理/加速域名拉取永远失败，本机 curl 正常）。
- DoH 请求本身也走 `Outbound`？**不走**：代理启用时 DoH 分支不执行（见 §2 的互斥）。
- 弹幕抓取那条 `openStream(..., forceDoh=true)` 在代理启用时同样让位。

## 4. 前端：GitHub 加速（不是代理）

- 落点：`client/apps/web/src/api/gitAccel.ts` 的 `gitAccelCandidates()`，开关是偏好
  `getPrefs().gitAccel`；只对 GitHub 宿主生效，覆盖 `pluginSource`（插件与源包下载）、
  `changelog`（版本历史）与 `configImport`（源包 URL）三类。
- 桌面安装器不重复实现：设置页把 `pluginSource` 的前缀通过 `git_proxies_set` 传给 Rust
  （落到 `{appData}/git-proxies.json`，含 `directFirst`），`installer.rs` 的
  `expand_public_candidates()` 按它展开候选。
- 候选顺序、冷却、竞速与"赢家记忆"全在 `gitAccel.ts`：先按配置生成候选，失败的进冷却，
  赢过的排前面；**不是代理**，不用于源站、不用于播放，与后端代理是叠加关系。
- 浏览器侧的 `fetch` 与桌面壳的 `curl` 是两条路：前者只受加速候选影响，
  后者在候选 URL 之上再叠 `policy.proxy`（见 §5）。

## 5. 桌面壳的 curl 代理（`egress.rs`）

- 启动时 `egress::init(appData/data/policy.json)`；每次发请求前 `crate::egress::apply(&mut cmd, url)`
  读同一份 policy（`installer.rs` 两处调用：插件下载与清单获取）。
- `socks5://` / `socks://` 改写成 `socks5h://`（`curl_proxy()`），域名交给代理解析。
- **目标是局域网/本机时不加 `--proxy`**，代理地址与目标同 host 时也不加（防自环）。
- curl 不是唯一路径：WebView 里的 `fetch` 不受这里影响（见 §1 第 9 条）。

## 6. 诊断与验收

| 端点 / 手段 | 作用 |
|---|---|
| `POST /api/proxy/test` | 用当前配置请求一个公网目标，回 `proxyEnabled/proxyType/proxyHost/proxyPort/target/code/ms`；**不回响应体**，只回状态码与错误 |
| `GET /api/egress` | 运行时出站失败画像（`host:port` + 分类），来自真实连接观测（`EgressObserver` / `EgressStats`） |
| `POST /api/egress/audit` | 从当前配置提取目标端口并 TCP 探活（秒级，只看"配置里写了什么"） |
| `POST /api/egress/scan` | 逐站触发 home（可选 detail），观测本进程真实出站连接；慢（每站最多 8s），**只能手动触发** |
| trace `via` | `direct` / `doh` / `http-proxy` / `socks5`（`Outbound.trace()`）；诊断包可导出 |

`/api/proxy/test` 的破坏面限制（`ApiServer.handleProxyTest()`）：只接受 http(s)；
先按字面 host 拒回环/私网/链路本地/`0.0.0.0`，再用系统 DNS 复核；DNS 不可用时放行
（配代理的常见原因正是本机 DNS 不通）；带 3 位状态码与耗时，不带 body。

验收清单（桌面版，逐条可复现）：

1. **不配代理、不开 safeDns**：所有请求与改动前一致；`/api/proxy/test` 回 `proxyEnabled:false`。
2. **只配 HTTP 代理**：`/api/proxy/test` 回 `proxyType:"http"` 且 `code:200`；后端日志里目标域名经代理。
3. **只配 SOCKS5**：同上 `proxyType:"socks5"`；代理侧看到的是域名而非本地解析后的 IP。
4. **代理 + safeDns 同开**：仍走代理（DoH 分支被跳过），不出现"配了代理还不通"。
5. **局域网白名单**：配代理后访问 `192.168.*` / `127.0.0.1` 的设备与后端仍然直连。
6. **改完即生效**：设置页保存代理后不重启，下一次请求就走新配置。
7. **凭据**：`GET /api/policy` 回 `http://user:***@host:port` + `passwordSet:true`；
   把脱敏值原样 POST 回去不会把 `***` 存成密码。
8. **桌面 curl**：插件下载与清单获取在配了代理后走代理；局域网目标不加 `--proxy`。
9. **失败文案**：代理不可用时提示"代理不可用"，不静默直连。

## 7. 安全红线

1. **SSRF 不被代理绕过**：`/api/proxy/stream`、`/api/proxy/image`、缓存回源的 `UrlSafety`
   内网拦截在选出口**之前**判断；代理只改变"怎么连"，不改变"能不能连内网"。
2. **写门禁复用**：代理配置写在 `policy.json`，`/api/policy` 已在 `writeRequiresAuth` 与
   `originAllowed()`（跨源写拦截）覆盖内，不新增匿名写入口。
3. **凭据不落日志**：代理 URL 的 `user:pass@` 不进日志/trace/诊断包；前端只回脱敏值，
   密码不持久化到前端（`Outbound.maskUrl()` / `scrub()`）。
4. **TLS 不降级**：代理不改变现有证书/主机名校验；safeDns 的 SNI 逻辑也不动。
5. **LLM 提示**：`LlmRelay` 目标是 HTTP 时代理可见明文；HTTPS 是 CONNECT 隧道，不可见。
   设置页按"代理类型 + 目标协议"给一行提示，不夸大。
6. **认证作用域**：HTTP 代理 Basic 与 SOCKS 用户名密码统一走 `Authenticator`，
   只在 `RequestorType.PROXY` 返回凭据，不得影响目标站点的 401。

## 8. 已知限制

1. **`playViaProxy` 在桌面版是空开关**：它只决定"原生播放器是否加入后端中转"
   （`PlayView.vue` 的 `playViaProxy`），而桌面版没有原生播放器桥；网页播放器本来就经
   `/api/proxy/stream`，无需开关。
2. **本地插件进程的出站不经过应用代理**（§1 第 12 条）：drpy/pyrt 拉源脚本时按它们自己的
   环境变量走网络；能配代理的只有后端与壳的 curl。
3. **浏览器 `fetch` 不经过后端代理**：纯浏览器开发态里由 `fetch` 直接发的请求（GitHub 清单等），
   只有 GitHub 加速候选一层；桌面态这些下载走 Rust curl，才会叠 `policy.proxy`。
4. **safeDns 只覆盖 https**：http 目标（含 hosts 覆盖后的地址）按原样连接。

## 附：按符号名定位

```bash
grep -n "proxyFor\|isLocal\|applyEnv\|parse(\|version()" \
  server/host/src/shared/core/Outbound.java
grep -n "openStream\|handleProxyTest\|egressAuditJson\|egressReportJson" \
  server/host/src/shared/ApiServer.java
grep -n "fn apply\|curl_proxy\|is_local_url" \
  client/apps/desktop/src-tauri/src/egress.rs
grep -n "gitAccelCandidates\|enabledProxyPrefixes" \
  client/apps/web/src/api/gitAccel.ts
```
