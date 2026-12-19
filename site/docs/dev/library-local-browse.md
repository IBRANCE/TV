# 本地目录片库：目录树与系统文件选择器

> 状态：**已实现**（2026-11-20）。落地细节见文末 §七。
> 目标：把"添加本地目录片库"从**手打绝对路径**改成**点目录**，且只列后端真有权限读的目录。
> 当前产品只有 Linux 桌面版：后端与界面同机，所以"后端能读"等于"当前用户能读"。

相关：[片库与离线缓存](./library-cache.md)。

## 结论先行

| 接入方式 | 代码 | 说明 |
|---|---|---|
| 系统文件夹选择器 | `LibraryAddDialog.vue` 的 `pickNativeDir()` → Tauri `plugin:dialog\|open` | 只在 `onDesktop && localBackend` 时出现；选完回填 `base` |
| 应用内目录树 | `LibraryAddDialog.vue` 的 `openPicker()` / `lsHttp()` → `GET /api/library?action=roots&…` | 左栏根、右栏树、面包屑 + 上一级 |
| 手填绝对路径 | 表单 `base` 输入框 | 始终可用，不是被替换项 |

后端能列的根由 `server/host/src/shared/core/LibraryRoots.java` 的 `roots()` 决定；
Linux 桌面下没有授权目录这类外部来源，根就是 **`File.listRoots()` 的盘符 + 家目录**
（`user.home`），拿不到就返回空数组、**不猜路径**。

## 一、根、列目录与能力声明

三个端点都走 `server/host/src/shared/routes/LibraryRoutes.java` 的 `handleLibrary()`，
并且**排在 `lib` 分支之前**（否则会被"没指定库 → 返回配置"吃掉，弹窗只能拿到 `libs`）。

```
GET /api/library?action=roots
     → { ok, roots: [ { id, label, path, source, readOnly, canBrowse } ] }
       source: "drive"（桌面端）/ "share" / "authorized" / "mount"（历史来源，见 §六）

GET /api/library?action=ls&root=<id>&path=<相对路径>[&includeFiles=1]
     → { ok, dirs: [ { name, path, mtime, readable } ], files: [...], truncated }

GET /api/library?action=capabilities
     → { ok, canBrowse, canNativePicker, canTvBridge, roots, hints: { localPathNote } }
```

- `roots` 的 `id` 是服务端每次按固定顺序重新生成的短标识（`drive:0`、`drive:1`）；
  前端只回传 `id` + 相对路径，**路径当参数传回来等于开了任意目录读取**。
- `capabilities` 里还留着 `canTvBridge`（恒 true）这类历史字段，桌面端没有端内桥，
  前端只用 `canNativePicker` 与 `hints.localPathNote`。
- `ls` **默认只返回目录**：`includeFiles=1` 才给文件（目录树只关心目录）。
  单层上限 `LibraryRoots.MAX_ENTRIES`（2000），超了置 `truncated=true` 让前端提示"目录太大"。
  隐藏文件（`.` 开头）不列。
- 无权限目录**照样返回**，带 `readable=false`，前端显示一行灰字原因，不静默消失。

## 二、穿越防护与超时

- `LibraryRoots.resolve()` 两道校验，缺一不可：
  1. `root.resolve(rel).normalize()` 之后必须仍在根内——挡 `../../etc`；
  2. 再 `toRealPath()` 并复核仍在根的 realpath 内——挡"根里放个符号链接指向 `/etc`"
     （`normalize` 不会解开链接）。不是目录也拒。
- `LibraryRoutes.lsWithTimeout()` 给列目录加 **3 秒**上限（守护线程池 + `Future.get`）：
  根可能落在 rclone / 网盘这类 FUSE 挂载上，`listFiles()` 卡住时不设上限会把请求线程一起挂死，
  用户看到的是"永远转圈"。超时回一句「目录读取超时（网络盘/远程挂载可能较慢）」。

## 三、根去重（"一个目录只能添加一次"）

在 `server/host/src/shared/core/Library.java` 的 `saveConfigEx()` 里做，前端只负责展示结果。

| 情形 | 判定 | 处理 |
|---|---|---|
| 同一 `type` + 同一归一化根 | 重复 | **拒绝**：`{ok:false, code:"DUP_ROOT", msg:"已在库「电影」中"}` |
| A 的根是 B 的根的祖先/子孙 | 重叠 | **允许但警告**：`{warn:"与「动漫」重叠，会重复扫描"}` |
| 同一 base 下不同 root | 正常 | 允许（去重键含 root） |

- 去重键是 `type|归一化base|root`（`dupKey()`）；本地路径的 `base` 走 `canonical()` →
  `toRealPath()`，目录还不存在时退化成"父目录 realpath + 文件名"。
- 为什么必须做：同一目录加两次等于两个库扫同一批文件，首页出重复条目、刮削任务翻倍，
  而用户看不出问题出在自己加了两遍。

## 四、选择目录弹窗

`LibraryAddDialog.vue` 的 `openPicker()`：先问后端 roots，拿不到再退化到端内桥（历史分支），
都没有就给引导文案，**不做空白弹窗**。

1. 左栏是根列表（切根即重列），右栏是当前目录的子目录；
2. 面包屑 + 「上一级」用**路径栈**（`pickerStack`）而不是字符串截断；
3. 打开时若第一个根是空目录、且还有别的根，自动跳到第一个**有内容**的根
   （否则用户一打开就是"没有子目录"，会以为没识别到）；
4. 选中后回填 `base`，`root` 保持空（根路径另填，语义是"库根下的子目录"）；
5. 关掉弹窗把焦点还给触发按钮（`closeTvPicker()`）。

**系统选择器**（`pickNativeDir()`）是另一条路：直接调 Tauri `plugin:dialog|open`，
`directory: true`、`multiple: false`；环境里没有 Tauri invoke 时提示"这个环境没有系统文件选择器，
请手动填路径"。它在模板里由 `onDesktop && localBackend` 控制——远程后端读不到本机路径，
那时列的是服务器上的目录，文案也跟着变成「服务器目录」。

## 五、SMB / WebDAV 的保存前浏览

同一套弹窗的另一种模式：`POST /api/library?action=browse` 接收未保存的 `{lib}` + `path`，
后端复用 `Library.list()` 的 `smb` / `webdav` 两条实现，只把相对路径回填 `root`。
失败统一走 `Library.explain()` 翻成"找不到主机 / 端口不通 / 账号密码不对 / 共享名不存在 / 超时"。
细节见[片库与离线缓存](./library-cache.md) §1.6。

## 六、历史来源（不是支持承诺）

`LibraryRoots.roots()` 里还留着三条环境变量来源：`MEOW_SHARE_PATHS`、`MEOW_ALLOWED_PATHS`
（fnOS 授权目录/共享目录）和 `MEOW_LIBRARY_ROOTS`（旧部署形态的挂载点），
配套的 `mountLabel()` 也在。
这些是已下线平台的残留，桌面端**不需要设置任何变量**，也不会走到它们；不要据此写部署指南。
（容器探测 `inContainer()` 已随多容器部署一起删除。）

## 七、落地记录与验证

| 项 | 落点 |
|---|---|
| 三个端点 | `LibraryRoutes.handleLibrary()` 的 GET 分支：`action=roots` / `ls` / `capabilities` |
| 根来源 | `core/LibraryRoots.java` 的 `roots()`：盘符 + 家目录（空则不猜） |
| 穿越防护 | `LibraryRoots.resolve()`：`normalize` 后仍在根内，**再** `toRealPath` 复核 |
| 3 秒超时 | `LibraryRoutes.lsWithTimeout()` |
| 根去重 | `Library.saveConfigEx()`：`DUP_ROOT` 拒绝 / 父子重叠 `warn` |
| 统一弹窗 | `LibraryAddDialog.vue`：`openPicker()` / `pickNativeDir()` / `pickerStack` |

手动验收（桌面版）：

```text
GET  /api/library?action=roots        → drive:0 = /，drive:1 = 家目录
GET  /api/library?action=ls&root=drive:1&path=          → 200，只列目录
GET  /api/library?action=ls&root=drive:1&path=../../etc → 400 path escapes root
POST /api/library 同根两次                              → 400 {code:DUP_ROOT, msg:"已在库「电影A」中"}
POST /api/library 父目录+子目录                          → 200 {ok:true, warn:"与「根」重叠，会重复扫描"}
```

源码级门禁在 `client/apps/web/tests/library-picker.test.ts`：来源、两道穿越校验、
三端点排在 `lib` 分支之前、去重码，以及弹窗的焦点/Teleport 约定。

**已知限制**

1. **远程挂载（FUSE/网盘）可能极慢**：3 秒超时会回"目录读取超时"，但超时后后台线程可能仍在跑
   （`cancel(true)` 对阻塞的 `listFiles()` 无效）——守护线程池保证它最多占一个线程，不会堆积。
2. **不做"扫描整盘"**：只列单层，不做递归索引（那是扫描器的事）。
