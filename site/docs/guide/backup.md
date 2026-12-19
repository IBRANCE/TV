# 备份与恢复

桌面版没有账号体系，也不上传用户数据：**数据只在本机**。
备份就是拷贝目录；恢复就是把它放回去。

## 数据在哪

`~/.local/share/com.tv.player`（Tauri 的 appData，identifier 是 `com.tv.player`；
改过 `$XDG_DATA_HOME` 时跟随该变量）。

| 路径 | 内容 | 丢了会怎样 |
|---|---|---|
| `data/config.sites.json` | 导入后的站点表 | 要重新导入源包 |
| `data/policy.json` | 运行时策略：弹幕地址、解析偏好、DNS 等 | 偏好丢失 |
| `data/state-favorites.json`、`data/state-progress.json` | 收藏 / 进度的后端副本 | 本机存储里还有权威副本，通常能恢复 |
| `data/netdisk-cookie.json` | 网盘账号凭据 | 要重新登录 |
| `data/site-health.json` | 站点健康记录 | 可重新探测，不用备份 |
| `data/cache/`、`data/logs/`、`data/jars/` | 缓存、日志、jar / class 转换缓存 | 可重建，建议排除 |
| `data/park-sources/`、`data/hgx-sources/` | 导入源包时同步下来的源脚本 | 重新导入源包会再同步 |
| `data/hgx-state/` | HGhubX 源自己的状态目录 | 建议一起备份 |
| `data/py-scripts/` | `.py` 源脚本 | 重新导入源包会再同步 |
| `plugins/` | 本机插件 | 可重新下载 |
| `desktop-prefs.json` | 关闭窗口是否最小化到托盘等 | 重新设置 |
| WebView 本地存储 | 界面偏好、收藏、进度、历史等 | **不可恢复**，见下 |

::: warning 收藏与进度的权威不在 `data/`
收藏、进度、历史的权威是客户端 WebView 的本地存储（也在上面这个应用目录里）；
`data/state-*.json` 只是同步副本。只备份 `data/` 不备份整个应用目录，换机后收藏与进度可能回不来。
:::

## 怎么备份

1. **完全退出应用**：关闭窗口默认只是收进托盘，要用托盘右键菜单退出，保证文件不再被写。
2. 打包整个应用目录，排除可重建的缓存：

   ```bash
   cd ~/.local/share
   tar -czf ~/tv-backup-$(date +%Y%m%d).tar.gz \
     --exclude='com.tv.player/data/cache' \
     --exclude='com.tv.player/data/logs' \
     --exclude='com.tv.player/data/jars' \
     com.tv.player
   ```

   不想备份插件就再加 `--exclude='com.tv.player/plugins'`，恢复后重新下载即可。

3. **只要站点与策略**（体积最小）：退出应用后

   ```bash
   cp -a ~/.local/share/com.tv.player/data ~/tv-data-backup
   ```

   这种备份不含 WebView 本地存储，收藏与进度仍有丢失风险，别把它当唯一备份。

## 怎么恢复

1. 装**同版本或更高版本**的应用。
2. 完全退出应用。
3. 把备份解压回 `~/.local/share/`（只备份了 `data/` 就覆盖回 `~/.local/share/com.tv.player/data`）。
4. 打开应用，核对站点数、收藏与进度。

::: danger 不要跨大版本直接覆盖
旧版本的数据目录可能缺少新版本需要的字段。先升级应用再恢复，或恢复后让应用自己迁移；
跨大版本恢复前，先给当前目录再留一份备份。
:::

## 换机器迁移

1. 新机器装**同版本**应用，先启动一次再完全退出（让目录结构生成出来）。
2. 把旧机器的备份解压覆盖过去；旧机器能开就先按上面的步骤打包。
3. 打开应用核对：站点数、收藏、进度。
4. 后端端口可能从 9979 顺延到 9980 等，以「连接」里的后端地址为准，别写死端口。

## WebDAV 同步不是备份

设置 →「WebDAV」是**快照式同步**，不是整目录备份：

- 它同步**观看历史**（并集写入 `history.json`）和**设置快照**
  （`backups/prefs-<时间戳>.json`，自动保留最近 10 份；「清理旧备份」只留最近 3 份）。
- 快照文件里带偏好、搜索词、收藏、历史等数据，但**不带**插件、片库文件、离线缓存和 `data/` 目录。
- 点到某个快照的「还原」只覆盖设置与辅助数据，**历史不受影响**。
- 历史按并集合并，设置按快照写；多处同时改仍可能互相覆盖。同步失败不阻塞播放，也不会弹错。
- AI 的 API Key 不进设置备份，也不进导出的 JSON（它只在本机存储里）；
  整目录备份会把它一起拷走，别把这种备份随手发给别人。
- 设置 →「维护」→「导出备份」导出的是历史 + 收藏的 JSON，不含站点配置；
  「导入备份」会用它覆盖本机的历史与收藏。

所以：**重要数据额外留一份上面那种目录备份**，别把 WebDAV 当唯一保障。

## 什么时候必须备份

| 时机 | 原因 |
|---|---|
| 升级应用前 | 跨版本字段可能变化，回退需要旧数据 |
| 换源包前 | 旧配置会被覆盖（替换导入可撤回一次，但只保一次） |
| 换机器 / 重装系统 | 没有云端账号，数据只在本机 |
| 清理 `~/.local/share/com.tv.player` 前 | 删了就没了 |

## 相关

- 升级步骤：[升级与清理](/guide/upgrade)
- 片库与缓存位置：[片库与缓存](/guide/library)
- 数据目录与插件：[Linux 桌面端](/guide/pc)
