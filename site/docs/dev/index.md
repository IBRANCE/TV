# 技术文档

> 面向二次开发与排障。只想把客户端装起来用，走 [快速开始](/guide/quick-start)。
>
> 这些文件就在仓库里，路径 `site/docs/dev/`，与文档站共用同一份正文。
> 当前只支持 **Linux x86_64 桌面版**（Tauri 2 壳 + 内置 Web 前端 + 本地插件）。

| 文档 | 解决什么 |
|---|---|
| [单端桌面架构](./architecture.md) | 四层骨架、核心组件、接口出口、ADR |
| [API 契约](./api-contract.md) | 前后端契约：响应、错误码、降级 |
| [前端手册](./frontend.md) | 前端不可回退决策与踩坑 |
| [端、设备与尺寸适配](./device-adaptive.md) | 四层判据、端×功能矩阵（只列 `tauri` / `web`）、红线与负面清单 |
| [播放与转码](./playback.md) | 八类播放错误、转码决策、ABR、看门狗 |
| [倒计时电源动作](./power-actions.md) | 休眠/退出应用/仅暂停、能力探测与降级 |
| [投屏](./casting.md) | A/B 两类投屏、URL 可达性、会话设计、DLNA 设备矩阵 |
| [弹幕](./danmaku.md) | 四源优先级、降级、缓存与调度 |
| [片库与离线缓存](./library-cache.md) | WebDAV/SMB/本地目录、Range、断点续传 |
| [本地目录片库与目录树](./library-local-browse.md) | 系统文件选择器、目录树、根去重与穿越防护 |
| [直播](./live.md) | 两源聚合、跨源合并、线路池 |
| [AI 助手](./ai-assistant.md) | 工具、编排、哑 REST 边界 |
| [配置系统](./config-system.md) | 导入、落盘、jar 加载、站点分派 |
| [插件系统](./plugin-system.md) | manifest、插件源、校验、安装与进程管理 |
| [源运行时矩阵与 HGhubX 接入](./source-runtimes.md) | jar/drpy/Park/pyrt 覆盖矩阵、`hgx:` 引擎设计与实现记录 |
| [数据与状态](./data-state.md) | 数据目录、`policy.json`、本地 state |
| [网络出口（代理 / 安全 DNS / GitHub 加速）](./network-egress.md) | 分层与优先级、桌面壳出站、诊断与安全红线 |
| [构建与发版](./build-release.md) | Linux 单链、units.json、载荷契约、清单命名与 CI |
| [测试与验收](./testing.md) | 单测、编译门禁、冒烟脚本、桌面验收清单 |
| [重构拆分 playbook](./refactor-playbook.md) | 大文件搬域判据（bind(Host)）、步骤清单、反例禁区 |

## 说明

- 源包（spider jar / 站点配置）不在本仓库，导入规则见 [导入源包](/guide/source-pack)。
- 构建、打包与发布的操作步骤见仓库根目录的 `deploy/README.md`。
- 各层「新增文件放哪 / 改一个需求要碰哪些层」的判据在模块 README（不在本站）：
  `server/host/src/shared/{routes,core,sources}/README.md`、
  `client/apps/web/src/{api,stores,views,components/player}/README.md`。
