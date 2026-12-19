# 插件 manifest 规范

一个插件就是一个 zip：`manifest.json` + 可执行文件（或纯文件）。宿主读 manifest
决定怎么启动、怎么判活、怎么接线。

## 最小示例

```json
{
  "id": "my-plugin",
  "name": "我的插件",
  "version": "1.0.0",
  "exec": "server",
  "args": ["--port", "{port}"],
  "port": 9400,
  "health": "/health",
  "healthExpect": "ok"
}
```

目录结构：

```
my-plugin.zip
├── manifest.json
└── server
```

`manifest.json` 必须在 zip 根层级，或**恰好多包一层目录**（`my-plugin/manifest.json`
也可以）；再深安装器就找不到。包内 `id` 必须与插件源清单里的 key 一致。

## 完整字段

| 字段 | 必填 | 说明 |
|---|---|---|
| `id` | ✅ | 唯一标识，也是安装目录名 |
| `name` | ✅ | 展示名 |
| `version` | ✅ | 版本（语义化）；清单里的 `version` 以它为准 |
| `exec` | ✅ | 可执行文件，相对插件目录；无扩展名时依次补 `.exe` / `.bat` / `.cmd`；不能为空 |
| `execFallback` | | 备选可执行文件数组，如 `["../node/node", "node"]` |
| `args` | | 命令行参数，支持占位符 |
| `env` | | 环境变量，值也支持占位符 |
| `cwd` | | 工作目录，默认插件目录 |
| `port` | | 首选端口；`0` / 不写 = 不监听（工具型插件） |
| `portFallback` | | 端口被占用时的候选数组 |
| `health` | | 健康检查路径，如 `/api/health`；不写则固定暖机 1.5 秒视为就绪 |
| `healthExpect` | | 期望响应体里包含的字符串，如 `"ok":true`；留空只看 HTTP 是否可达 |
| `healthTimeoutMs` | | 启动超时，默认 45000 |
| `healthIntervalMs` | | 轮询间隔，默认 500（下限 100） |
| `dataDir` | | 数据目录，支持 `{appData}`；缺省 `{appData}/data` |
| `capability` | | `backend`（后端 API）/ `danmaku`（弹幕）/ `runtime`（源运行时）/ `tool`（工具型）；只决定应用怎么识别插件，是否接线看 `inject` |
| `tool` | | `true` = 工具型（只提供文件，不常驻） |
| `autostart` | | 默认是否随应用启动（用户可在设置页覆盖，存 `enabled.json`） |
| `required` | | `true` = 没有它就没有后端（apiserver）；不禁止停止，只在本应运行却没起来时算故障 |
| `fatal` | | 随插件状态透传给前端；**不参与**「本该跑却没起来」的判定（那里看 `required`） |
| `inject` | | 启动成功后自动写配置 |

`capability` 的实际取值以官方 manifest 为准：`apiserver` 用 `backend`，
`danmu-api` 用 `danmaku`，`drpy` / `pyrt` 用 `runtime`，`ffmpeg` / `node` 用 `tool`。
`required` / `fatal` 的行为见开发文档 [插件系统](/dev/plugin-system)。

官方端口分配（自定义插件别用这几个）：

| 插件 | 首选 | 备用 |
|---|---|---|
| `apiserver` | 9979 | 9980–9985 |
| `drpy` | 9330 | 9331–9334 |
| `pyrt` | 19331 | 19332–19335 |
| `danmu-api` | 9321 | 9322–9325 |

## 占位符

`args` 与 `env` 的值里可用：

| 占位 | 含义 |
|---|---|
| `{port}` | 端口协商后的实际端口 |
| `{dataDir}` | 数据目录绝对路径 |
| `{appData}` | 应用数据根目录（Linux 为 `~/.local/share/com.tv.player`） |
| `{pathSep}` | classpath 分隔符（Linux `:`），仅 `args` |
| `{pluginDir}` | 插件目录绝对路径，仅**工具型插件**的 `inject` |

`{script}` **不是**占位符，也不会被替换：它只是「这个运行时等别人指定脚本」的标记，
`args` 里出现它就按工具型处理。

不是所有程序都支持命令行传端口。`danmu-api` 读的是环境变量：

```json
"env": { "DANMU_API_PORT": "{port}", "DANMU_API_BIND": "127.0.0.1" }
```

## 可执行文件查找顺序

```
1. <插件目录>/<exec>                   无扩展名时补 .exe / .bat / .cmd
2. <插件目录>/<execFallback 每一项>     支持 ../ 跨插件引用
3. PATH 里的裸命令名                   只对 "java" 这类无路径命令生效
```

第 3 步对 `java` 还会额外探一遍 `JAVA_HOME`、`/usr/bin/java`、mise、sdkman
（从桌面图标启动时 PATH 常常不含这些 shim）。

::: warning 顺序是有原因的
`danmu-api` 的 `exec` 写 `node`。如果先查 PATH，会命中用户系统装的 Node，
随插件下载的 `plugins/node/node` 永远用不上：没装 Node 的机器直接失败，
装了的机器「看起来正常」但走了错误的解释器。
:::

跨插件引用的写法：

```json
"exec": "node",
"execFallback": ["../node/node", "node"]
```

## 自动接线（inject）

插件启动成功、健康检查通过后，把实际地址写进指定配置文件：

```json
"inject": {
  "target": "{appData}/data/policy.json",
  "key": "danmakuApi",
  "value": "http://127.0.0.1:{port}"
}
```

规则：

- 目标字段**已有非空值且不等于本次值**时跳过写入（尊重用户手填）
- 例外：声明了 `force: true`，且旧值指向另一个**本机插件**（`127.0.0.1` / `localhost`）
  时覆盖；用户手填的局域网地址（`192.168.x` / 域名）永远不覆盖
- 目标文件不存在时创建；读-改-写保留其他字段，先写 `.tmp` 再 rename
- `key` 是顶层键，当前使用 `danmakuApi`、`jsRuntime`、`pyRuntimeAddr`、`ffmpegPath`

## 工具型插件

只提供文件、不需要常驻进程的。判据两个，满足其一即可：`"tool": true`，或
`args` 里带 `{script}`。

```json
{
  "id": "node",
  "name": "Node 运行时",
  "version": "x.y.z",
  "tool": true,
  "exec": "node",
  "args": [],
  "autostart": false
}
```

- 启动时不 spawn 进程，状态保持 Stopped、端口为 0，UI 显示「已就绪」而不是「运行中」
- 声明了 `inject` 的工具型插件在「启动」时顺手接线：`value` 里 `{pluginDir}` 展开为
  插件目录、`{port}` 展开为 `0`。ffmpeg 就是靠这条把 `{pluginDir}/ffmpeg` 写进
  `policy.json` 的 `ffmpegPath`（没有这条，装好了后端也不知道路径）
- 清单里没有 `manifest.json` 的 zip 装不上；工具型插件同样要有 `exec` 字段（不能为空）

## 打包检查清单

- [ ] `manifest.json` 在 zip 根层级（或只多包一层）
- [ ] `id` 与插件源清单里的 key 一致，`version` 与清单一致
- [ ] 所有可执行文件与依赖都在 zip 里（别依赖用户机器已装运行时）
- [ ] 端口用 `{port}`，不要写死；避开 9979 / 9330 / 19331 / 9321
- [ ] 提供 `/health` 或等价探针，`healthExpect` 填实际会出现的字符串
- [ ] 数据写 `{dataDir}`，不要写插件目录（升级会替换整个目录）
- [ ] 不需要常驻的用 `tool: true`
- [ ] 需要热更新且改了内容的，记得升 `version`

## 发布

manifest 写好之后，把 zip 的 SHA256 填进插件源清单：

```json
"my-plugin": {
  "version": "1.0.0",
  "platform": ["linux-x64"],
  "url": "my-plugin-1.0.0.zip",
  "sha256": "……",
  "size": 1234567
}
```

清单的完整格式与托管方式见 [自建插件源](/ecosystem/plugin-source)。
