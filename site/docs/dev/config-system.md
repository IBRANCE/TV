# 配置系统

一份 `config.all.json` 从导入到「某个站点能被搜索」，中间经过四步：**解析 → 落盘 → 加载 jar → 分派站点**。
这一页把这条链路的每一段说清楚，改源类型或加载逻辑时按图索骥。

## 一、链路总览

```
用户导入（URL / 文件 / 粘贴）
      ↓  POST /api/config/import
解析 + 探测 + 预览
      ↓  确认后落盘
data/config.sites.json          ← 站点表、parses、lives、rules…
      ↓  启动 / 导入后触发
Jars.reload()（启动）/ Jars.prepareForImport()（导入期，配合 Dex2Jvm）
                                ← 读 spider / spiderJvm，下载 + md5 校验 + 缓存
                                ← 挂载前 Dex2Jvm.convertLocal() 把站点级 dex 转 class
      ↓
Bridge.installClassLoaderIfAbsent()   ← 装 URLClassLoader（JVM）
      ↓
站点分派（csp_ → jar / .js → drpy / .py → pyrt / http → CMS 直连）
```

## 二、导入：三种模式与三个开关

源包统一入口是 `config.all.json`（顶层 `sites` + `spider` / 可选 `spiderJvm` + `_packs` +
8 张 CatVod 表）。导入接口只解析内容，**文件名不影响识别**；`config.all.json` 是约定名，
前端导出也用它。

`POST /api/config/import` 的请求体：

| 字段 | 取值 | 默认 | 说明 |
|---|---|---|---|
| `mode` | `replace` / `merge` | **`replace`** | 整表替换，或追加 |
| `onConflict` | `keep` / `replace` / `both` | `keep` | merge 时同名 key 怎么处理 |
| `replaceSpider` | 布尔 | `false` | 用导入配置的顶层 `spider` 覆盖本地 |

::: warning 接口默认是 replace
前端下拉默认选的是「追加」，但**接口不传 `mode` 时按 `replace` 处理**。
脚本调用必须显式写 `mode`，否则会清空现有站点。
:::

`replaceSpider` 是迁移专用：旧安装的 `spider` 指向已失效的 jar，不勾选就继续用旧地址，
表现为「站点全红 + ClassNotFound」。

导入流程本身分两段：**探测**（拿配置、解析站点数、检测可用性）和**确认**（写入）。
预览阶段不落盘。

## 三、落盘：数据目录

Linux 桌面的数据目录是 `~/.local/share/com.meow.tv/data`（Tauri `app_data_dir()` +
`data`；identifier `com.meow.tv`）。

```
data/
  config.sites.json     站点表（核心）
  config.sites.json.bak 上一次导入前的备份
  policy.json           用户策略（运行时地址、弹幕 API、DNS、代理…，0600）
  state-progress.json   播放进度
  state-favorites.json  收藏
  state-prefs.json      可同步设置
  site-health.json      源健康（降档/跳过/禁用）
  cache/                离线缓存（cache/video）与转码（cache/transcode）、弹幕缓存
  jars/                 spider jar 缓存（jars/converted 放 Dex2Jvm 产物）
  posters/              刮削封面
  logs/                 backend.log 与 trace-*.ndjson
  park-sources/         Park 源脚本（导入期按 parkSources 下载）
  hgx-sources/          HGhubX 源包（导入期按 hgxSources 下载）
  hgx-state/            HGhubX 每源 KV
  guard/                Guard 解密产物（payload-r<N>-<md5>.jar；仅外部 Guard 支持包存在时产生）
```

配置顶层的两个"源脚本跟源链走"字段（与 `sites` 同级）：

```json
{ "parkSources": "https://example.com/packs/18no/park-sources",
  "hgxSources":  "https://example.com/packs/18no/hgx-sources" }
```

二者都是 `{base}/index.json` + 逐个文件下载，失败只跳过、不阻断导入；
`hgxSources` 额外做包结构校验（`schemaVersion` / `manifest.id` / `apiVersion` /
`runtime.kind` / `code` ≤2 MiB），不合格的包只记日志。

数据根目录的解析优先级（`server/host/src/shared/core/DataPaths.java`）：

```
-Dmeow.data  >  MEOW_DATA  >  --data-dir=...  >  ./data
```

插件启动时由 manifest 的 `--data-dir={dataDir}` 传入；裸 `java ApiServer` 不加参数会落到
当前工作目录的 `./data`，所以**新增读配置的代码一律走 `DataPaths`，不要写相对路径**。

## 四、jar 加载：`spider` 与 `spiderJvm`

配置里的两个字段：

```json
{
  "spider": "https://example.com/spider-dex.jar;md5;<hex>",
  "spiderJvm": "https://example.com/spider-class.jar;md5;<hex>"
}
```

读取顺序（`core/Jars.java` 的 `jvmSpec()`）：

1. `spiderJvm` 非空 → 用它（class 形态，省一次转换）
2. 否则回退 `spider`（dex 形态，转成 class 再用）

### 加载时做了什么

| 步骤 | 行为 |
|---|---|
| 下载 | 按 URL 拉取；已有同 md5 缓存则跳过 |
| 校验 | md5 不匹配 → 默认**仍挂载 + WARN**（`policy.jarStrictMd5=true` 才拒绝加载）；下载失败但本地已有缓存时沿用缓存；同 URL 失败后 10 分钟冷却 |
| 缓存 | 落在 `data/jars/`，转换产物在 `data/jars/converted/` |
| 转换 | 读 dex 时先 `Dex2Jvm` 转 class（导入期 + 挂载前各一次），缓存键带 `-fix1` |
| 装载 | `URLClassLoader`；多包按 `_packs` 分组挂载（见下） |

**★ 启动参数必须带 `-XX:+UnlockDiagnosticVMOptions -XX:-BytecodeVerificationRemote`**。
外部源包的类多是 dex2jar 转出来的，stackmap 不完整，默认校验直接
`VerifyError: Expecting a stackmap frame at branch target`。桌面包里这条在
`server/plugin-manifests/apiserver.manifest.json` 的 `args`，加密壳 companion 在
`jvm/GuardShell.java` 的 `Companion.start` 里，**删了 jar 站就全挂**。

### 转换后的字节码修补

`Dex2Jvm` 转完会跑一遍 `core.DexJvmFix`。原因是 `d2j-dex2jar 2.4` 的一个翻译缺陷：
dex 里合法的 `new-instance C` + `invoke-direct {v}, Object.<init>()V` 会被翻成
`new java/lang/Object`，实例运行时类型错成 `Object`，之后调用 `C.f()` 或塞进 `C[]`
就抛 `ArrayStoreException: java.lang.Object`。

症状是**搜索、首页都正常，只有详情/播放报错**。实测肥猫那版 jar 的 `AppDrama`
（干饭/一碗/再来/行动）就是这样：能搜不能播。

修补用 ASM 做数据流：给每个 `new Object` 打标记，顺着栈/局部变量追到第一次把它当
接收者的 `invokevirtual`，owner 就是真实类；只改 `NEW` 的类型，保留原
`Object.<init>` super 调用。**尽力而为** —— 任何异常都保留原产物，不让补丁把本来
能用的 dex 源弄挂。换 jar 后若怀疑还有残留，按 `deploy/source-pack/README.md`
§10.1 的 `javap` 命令核。

### ClassLoader 只装一次

`Bridge.installClassLoaderIfAbsent()` 名字里的 `IfAbsent` 是关键：**已经装过就不再覆盖**。
换 jar 走 `Jars.reload()` 的代次机制，不要改成无条件重装——重复安装会把已加载类的
解析链顶掉，jar 站会整批失效。

### 多包追加：`_packs` 与按站点路由

「并入（追加）」不再要求两边顶层 jar 相同。写入形态：

```json
{
  "spider": "基础包 A 的 jar",
  "sites": [
    { "key": "A站", "api": "csp_A" },
    { "key": "B站", "api": "csp_B", "jar": "B 的 jar", "_pack": "pXXXX" }
  ],
  "_packs": {
    "pXXXX": {
      "url": "B 的配置地址", "order": 1,
      "spider": "B 的 dex jar", "spiderJvm": "B 的 class jar",
      "tables": { "parses": [], "doh": [], "hosts": [] },
      "lives": []
    }
  }
}
```

- 基础包仍是顶层字段；`_packs` 只存追加包，替换导入会清空它。
- 新站没有自带 `jar` 时，把包的顶层 `spider` 下放到站点 `jar`；自带 jar 的保留。
- 按 `_pack` 建 loader 组（包主 jar 为父、站点 ext jar 为子，
  `com.github.catvod.spider.*` child-first），站点按自己的包取类。
- 表**严格按包隔离**：站点属于包 P 时只看 `_packs[P].tables`，P 没带这张表就是空，
  不回退基础包——保证“单包能用 → 合并后仍一样”。基础站用顶层表。
- `/api/parse`、`/api/proxy/stream` 带 `site` 参数；jar 型解析器类也从该包 loader 取。
- 边界：jar 内部自己发起的网络请求（OkHttp/系统 DNS）不受宿主表控制，单包时也一样；
  多包导出只保证本宿主的按包取表，外部客户端只认一份全局表。

### 加密 Guard 壳与网盘播放（★ 2026-12-14）

> **公开构建不包含 Guard 支持包**（unidbg + dex2jar 组件不随仓库分发），所以加密 Guard 源
> 会直接提示“该源不可用”并优雅降级。以下是支持包存在时的架构，宿主侧的识别与适配逻辑
> 仍保留在 `jvm.GuardShell`。

`assets/*guard_v*.so` + 大载荷（`.guard`/`.grd`/`.bin` > 50 KB）的 jar 由 `jvm.GuardShell` 两段子进程处理：
`GuardShellMain`（unidbg 跑壳 so → dex2jar → 字节码修复，由 Guard 支持包提供）产出
`data/guard/payload-r<N>-<md5>.jar`，
再由 `GuardServeMain`（companion JVM，同样由支持包提供）装载明文 jar、暴露本地 HTTP 入口给宿主转发。**站点调用不在
ApiServer 的 JVM 里跑**：宿主的线程池会让壳的远程配置请求被中断（实测宿主里恒空、独立进程全通）。

改这块之前必须知道的两条：

| 事实 | 症状 | 处理 |
|---|---|---|
| 网盘凭据读 `SharedPreferences("NewWexFnw_preferences")`（quark→`Wex_quark_cookie`、uc→`Wex_ucpan_cookie`、115→`Wex_pan115_cookie`，另有 baidu/189/139），原版由 App 的配置中心写入 | JVM 端没有那个界面，播放报「还没有配置夸克 Cookie」 | `data/netdisk-cookie.json`（0600）落盘 → `ApiServer` 启动/写入后 seed 到 `android.content.Context` 的静态种子表；companion 是独立 JVM，用 `MEOW_GUARD_PREFS`（`key:<base64url>;...`）带过去 |
| 壳的「Go 多线程」代理是 Android NDK 产物（`libwexproxy.so`，bionic 链接） | `System.load` 报 `ELFCLASS32`，播放报「Go 多线程未在启动阶段初始化完成」 | 种子 `pan.thread_proxy_mode=java`，走壳自带的纯 Java 分片代理 |

ABI 细节：`merge.c0.f.g()` 只在「getprop=x86_64 且 `Build.CPU_ABI`=arm64-v8a」时返回 `x86_64`，
纯 x86_64 设备反而落到 32 位 `x86`。**不要靠改 `Build.CPU_ABI` 绕**——就算 ABI 选对，Android 的
`.so` 在 glibc 上也加载不了。`pan.thread_proxy_mode` 是壳自己支持的等价路径（同样 `thread`/`chunk`
并发），默认 `java`；`MEOW_GUARD_THREAD_PROXY=go` 是逃生口（将来真有可加载的 so 时用）。

桌面端「设置 → 网盘账号」支持夸克 / UC / 115 扫码登录（Tauri 内嵌 WebView 窗，`netdisk_login_*` 命令）。
登录态判据在 `lib.rs` 的 `netdisk_ready_cookies`：夸克/UC 看 `__puus`，115 看 `UID` + `CID` + `SEID`
三者齐全（与 115 网页 QR SDK 的判据一致）。115 的登录页是主页 `https://115.com/`（`?ct=login` 已返回错误页）。

已知噪音：`startBlockingForInit` 不判断模式，新机器首装会下载 13 MB 用不上的 so 并打一条
`ELFCLASS32` 日志（一次，之后命中缓存），不影响功能。

**播放链路还有两处必须一起改，少一处就播不了**（2026-12-14 实测，症状是「这条线路已被源站拒绝（403）」
或「起播超时：清单/首帧一直没就绪」）：

| 位置 | 为什么 |
|---|---|
| `ApiServer` 的 `handleStreamInner`（`isOwnLocalProxy`） | 分片地址是 `http://127.0.0.1:19979/chunk?...`（壳里 Java 代理的端口**写死在 19979–19989**）。播放器给 `<video crossorigin>` 打开时，这类地址必须经 `/api/proxy/stream` 转一次才有 CORS 头（那个代理不会回 ACAO），而 SSRF 防线按"回环地址"直接 403。只放行**回环 host + 我们自己监听的端口**，别放开整个回环 |
| `mediaKind.ts` 的 `looksLikeHls` | `/chunk` 地址没有扩展名，按"无扩展名当清单试"会被误判成 HLS → hls.js 拿 mp4 当 m3u8 解析，MediaSource 永远 `readyState=0`，播放器报起播超时。`/chunk[?%]` 与 `%2fchunk%3f` 两种形态都要认 |

## 五、站点分派：四条路，顺序即正确性

配置里每个站点的 `api` 决定走哪条路：

| `api` 形态 | 走哪 | 实现位置 |
|---|---|---|
| 站点名在 `NativeSources` | 内置实现（如豆瓣） | `NativeSources` |
| Guard 加密源 | 独立 companion 进程（需 Guard 支持包；公开构建不可用） | `Jars.forwardGuard` |
| `http(s)://...` 开头且不是脚本 | 苹果 CMS 直连（**不看 `type`**） | `CmsSource` |
| 以 `.js`/`.mjs` 结尾、`js:`/`node:` 开头 | 脚本运行时（JS） | `policy.jsRuntime` → drpy 插件 |
| `park:<key>` | drpy 内置 Park 引擎 | 默认 `jsRuntime`；可选 `parkRuntimeAddr` |
| `hgx:<manifest.id>` | drpy 内置 HGhubX 引擎 | 默认 `jsRuntime`；可选 `hgxRuntimeAddr` |
| 以 `.py` 结尾、`py:` 开头 | 脚本运行时（PY） | 优先 `policy.pyRuntimeAddr`（pyrt），未配才回落 `jsRuntime` |
| 其余（`csp_XXX`） | spider jar（反射 `crawler.Spider`） | `call()` 的 jar 分支 |

分派顺序是**原生源 → Guard → CMS → 脚本 → jar**，前一个能处理就不看后面的（`call()`，
grep `private static String call(`；分支分别搜 `NativeSources.get(site)` /
`Jars.forwardGuard` / `CmsSource.invoke` / `isScriptApi(jsApi)`）。

::: tip JS 脚本的方言边界
`.js` 源的兼容层只有一份：`server/drpy/lib/compat.js`。它负责
方言归一（vbox/Fongmi 短名 `home/category/detail/search/play/proxy` →
CatVod `*Content`）、12 个常用 Fongmi 全局的名字/别名/参数处理
（`pdfh/pdfa/pd`、`md5X/aesX/desX/rsaX`、`base64`、`joinUrl/getProxy`），
以及 `req` 的 String 包装与 `buffer` 语义。宿主只提供原语：
cheerio（DOM）、node:crypto、`sync-http`。**Java 里不再写任何 JS 逻辑**，
避免同一套判据两处各写一遍后漂移。

需要模块系统（带绑定的 ESM import、`require()`、`node:`、cheerio/drpy2/npm）的源
必须走 drpy（Node）；`server/drpy/host.js` 已支持单文件 ESM 与裸 npm 名，
相对路径多文件仍在补（见 [源运行时矩阵](./source-runtimes.md) 的缺口表）。
:::

::: tip 为什么原生源排最前
公开壳没有内置 jar，如果原生源排在 jar 后面，没有 jar 时整个后端会被判成「不可用」。
原生源存在的意义就是「没 jar 也能出内容」。
:::

## 六、站点级 `jar`（多包场景）

`csp_` 站点不写 `jar` 时用顶层 `spider` / `spiderJvm`；写了就为该站单独挂一个
`URLClassLoader`。`Jars.collect()` 同时收顶层字段与**每个站点的 `jar` 字段**，
各有就挂、没有就跳过（`Jars.java`，grep `collect()`）。

多包（`_packs`）场景里，站点按 `_pack` 路由到自己的 loader；
顶层 `spiderJvm`（class）优先，没有才用顶层 `spider`（dex，挂载前转换）。
单包配置通常不需要写站点级 `jar`。

## 七、多仓与探测

多仓索引（`{"urls": [...]}`）与单仓地址走同一个入口，两段行为不同：

- **探测**（`POST /api/config/depot`）：**并发**探测每个子仓，逐仓回
  `{name,url,ok,sites,csp,inJar,direct,hint}`；单个仓失败不阻断其他仓。
- **导入**（`POST /api/config/import`）：多仓索引**只取第一个子仓**，其余子仓作为
  可选列表回给前端（`depot` 字段），用户挑中哪个再以该地址重新导入。
  实际导入的那个仓拉取失败 → `502`，原配置不动。
- **仓库列表落盘**（`config.depot.json`）：探测或导入索引时写
  `{index, probedAt, active, entries}`；`GET /api/config/depot` 不传 url 直接回缓存
  （超 24h 标 `stale`，不自动删）。导入成功时把导入的仓记成 `active`。
  设置页启动即读这份缓存，所以重启后仍能一键切仓（对齐 Fongmi 把每个仓存成
  Config 行的做法；我们不合并多仓，同一时刻只有一个仓生效）。

探测**不写** `site-health.json`：健康分来自真实调用（`HealthRoutes.record`），
探测只判断"结构上能不能加载"，不代表今天搜得到。

## 八、改这块之前

| 要改什么 | 先看 |
|---|---|
| 加一种源类型 | `call()` 的分派顺序 + `CmsSource` / drpy 转发 + 前端站点形态判断 |
| 改导入语义 | `ApiServer` 的 import 处理 + 前端设置页三处文案（模式/冲突/jar 覆盖） |
| 改 jar 加载 | `Jars.java` + `Bridge.installClassLoaderIfAbsent`（别改成无条件覆盖） |
| 改数据目录 | `DataPaths` 的优先级链，桌面插件的 `--data-dir` 与本地调试实例都要跟着改 |

## 相关

- 字段逐个说明：[源包与配置格式](/ecosystem/source-format)
- 导入操作：[导入源包](/guide/source-pack)
- 插件与 jar 的关系：[插件系统](./plugin-system.md)
- 各运行时覆盖与缺口、新增协议怎么接：[源运行时矩阵](./source-runtimes.md)
