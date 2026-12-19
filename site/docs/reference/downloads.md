# 下载与版本

<DownloadsPanel />

官方只发布 **Linux x86_64 桌面版**：一个 deb 安装包，加上按需安装的本地插件。
其它平台与容器形态都不再发布官方包。

## 装哪个

<DownloadTable platform="linux" />

| 资产 | 用途 |
|---|---|
| `TV_<版本>_amd64.deb` | 桌面安装包：Tauri 2 壳 + 内置前端，**不含后端与运行时插件** |
| `packages.json` | 插件源清单；官方源随 Release 发布，也可自备地址或粘贴内容 |
| `<插件id>-<版本>.zip` | 本地插件（`apiserver` / `drpy` / `pyrt` / `danmu-api` / `ffmpeg`），只有离线安装才手动下 |
| `SHA256SUMS.txt` | 所有资产的校验和 |

deb 文件名里的版本号随发布变化（上文的 `<版本>` 就是它），以 Releases 页实际资产为准。

```bash
sudo apt install ./TV_<版本>_amd64.deb
tv-player        # 或从应用菜单打开「TV」
```

装完只有壳：进 **设置 → 本机插件**（点「填入官方源」，或自备 `packages.json` / 粘贴 JSON 清单），下载「影视后端」和用得到的运行时，
再导入你自己的源包。步骤见 [PC 桌面端](/guide/pc)、[导入源包](/guide/source-pack)。

## 系统要求

| 项 | 要求 |
|---|---|
| 系统 | Linux x86_64，deb 用 `apt` 安装（Debian / Ubuntu 系） |
| Java | **系统装好 Java 21+**（`java -version` 能跑）。桌面版不打包 JRE，`apiserver` 插件直接拉起系统 `java` |
| 图形库 | Tauri 2 需要 WebKitGTK 等系统库，deb 里声明了依赖，`apt` 安装时补齐 |
| 内存 | 2 GB 可用；4K 转码另算，机器弱时会卡 |

## 去哪里下

- **最新发布**（一般点这个）：<https://github.com/IBRANCE/TV/releases/latest>
- 全部版本与历史资产：<https://github.com/IBRANCE/TV/releases>

打不开 GitHub 时换网络或代理再试；deb 与插件都只有这一个官方下载点。
官方插件源地址是 `https://github.com/IBRANCE/TV/releases/latest/download/packages.json`，
随每次 Release 发布；应用**不自动预置**，首次进「本机插件」点「填入官方源」即可。
该版本还没有资产时会 404，可改用自建源或粘贴 JSON 清单。

## 插件包

插件是**按需下载的本机程序**，跟安装包分开：

| 插件 | 作用 | 端口 |
|---|---|---|
| `apiserver` | 后端宿主：站点分派、搜索、播放、代理、片库、弹幕 | 9979（备用 9980–9985） |
| `drpy` | Node 运行时，跑 `.js` / drpy 源 | 9330（备用 9331–9334） |
| `pyrt` | Python 源运行时（依赖系统 `python3`），`.js` 转给 drpy | 19331（备用 19332–19335） |
| `danmu-api` | 弹幕聚合，可选；AGPL 上游不随公开构建分发，未装时用内置直连 | 9321（备用 9322–9325） |
| `ffmpeg` | 片库 / 播放转码 | 无 |

- 正常路径是**应用内装**：设置 → 本机插件 → 点「下载」，装完自动校验、启用、启动。
- 只有网络不通时才手动下 `<插件id>-<版本>.zip`，回插件页点「导入本地包」离线安装。
- 文件名里的版本号是**各自的版本线**，和应用版本对不上是正常的；`apiserver` 跟应用版本一致。
- 清单里还有隐藏的 `node` 运行时条目，作为 `drpy` / `danmu-api` 的依赖自动先装，不在列表里显示。
- 清单里 `min_app_version` 不满足时，下载按钮会直接禁用并说明原因。

::: tip Guard 支持包不随公开构建分发
公开库与发布物都不包含 Guard 支持包；遇到依赖它的加密源会提示「该源在当前构建不可用」，
不影响其它源。
:::

::: warning 公开 Release 不含源包
没有 spider jar、没有站点配置、没有真实令牌。装完是空壳，需要自己导入源包，
见 [导入源包](/guide/source-pack)。
:::

## 校验

发布目录与 Release 都带 `SHA256SUMS.txt`，和安装包放同一目录后：

```bash
sha256sum -c SHA256SUMS.txt
```

只校验单个文件：

```bash
sha256sum ./TV_<版本>_amd64.deb
```

值与 `SHA256SUMS.txt` 里对应行一致即可。

## 版本号怎么读

- 设置页底部的版本号是**应用版本**（壳 + 前端）；装上插件后各插件有自己的版本。
- 文档站显示的 <VersionBadge /> 是**源码版本**：站点按源码构建，可能领先于最近一次发布；
  以 `client/package.json` 或 Releases 为准。
- 插件、源包格式各有版本线，完整对照见 [版本兼容矩阵](/reference/compatibility#三个版本号)。

## 升级

- **升级安装包**：下载新版 deb 覆盖安装，数据目录保留：

  ```bash
  sudo apt install ./TV_<新版本>_amd64.deb
  ```

- **应用内更新已移除**：设置页只在「本机插件」里检查插件清单，不再检查/下载应用安装包。
  升级安装包请下载新版 deb 覆盖安装。

## 历史版本

Releases 页可以展开旧版本。应用内也能看：设置 →「关于」→ 版本历史
（数据源为仓库根目录的 `history.json`，与 `CHANGELOG.md` 同步维护）。
跨大版本升级前建议先备份数据目录：

```bash
cp -a ~/.local/share/com.tv.player/data ~/tv-data-backup
```

细节见 [备份与恢复](/guide/backup)。

## 相关

- 每版改了什么：[更新日志](/reference/changelog)
- 我的版本支持哪些能力：[版本兼容矩阵](/reference/compatibility)
- 装不上、起不来：[诊断手册](/reference/diagnostics)
- 装完下一步：[导入源包](/guide/source-pack)
