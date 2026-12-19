# 许可与免责

## 许可类型

本项目采用 **GNU General Public License version 3**（GPL-3.0-only）开源，
是 OSI 认可的开源许可证。

完整条款以仓库根目录的 [LICENSE](https://github.com/IBRANCE/TV/blob/main/LICENSE) 为准，
本页只是摘要。

## 允许

1. 自由使用、复制、修改本软件
2. 分发本软件及其修改版本，**包括商业分发**
3. 收取分发费用或提供付费支持（不改变接收者获得的 GPL 权利）

## 义务

1. 分发二进制时，向接收者提供完整对应源码（含构建脚本）
2. 保留版权声明与许可声明，并附上 GPL-3.0 全文
3. 修改版本必须以 GPL-3.0 授权，并注明修改内容
4. 不得对接收者施加 GPL 之外的额外限制

## 商标

「TV」名称与图标仅用于标识本项目官方版本。GPL-3.0 不授予商标使用权，
分发修改版本时请使用不同名称与图标，避免用户混淆。

## 免责声明

本软件按「现状」提供，不提供任何明示或暗示的担保，包括但不限于适销性、
特定用途适用性和不侵权担保。作者不对使用本软件产生的任何直接或间接损失负责。

## 内容源责任

::: danger 这一段最重要
- 本仓库与公开 Release **不提供任何内容源**：没有 spider jar、没有站点配置、
  没有影视内容、没有弹幕数据。
- 所有内容都来自用户自行导入的第三方源。**导入什么、看什么、是否合规，由用户负责。**
- 项目只提供「加载与播放」的技术能力，不对源站的内容、可用性与合法性做任何担保。
- 请遵守你所在地区的法律法规与内容平台的服务条款。
:::

## 第三方组件

仓库包含以下第三方代码或协议实现，版权与许可归原作者，各自许可优先适用于对应部分：

| 组件 | 位置 | 许可 |
|---|---|---|
| CatVod / Fongmi 契约兼容层与 `android.*` stub | `server/host/src/com/github/catvod/`、`server/host/src/android/` | 本项目独立实现；接口契约参考上游，上游代码许可见其项目 |
| 依赖 jar | `server/host/libs/` | 各自 `META-INF` 或上游项目 |
| Node.js / ffmpeg / drpy 运行时 | 插件分发物 | 见各自上游许可 |
| Python 运行时 | 使用系统 `python3`，不打包解释器 | Python 软件基金会许可 |
| danmu_api | 公开构建不包含；仅用户自行构建/外接时 | AGPL-3.0（以其 LICENSE 为准） |

完整说明见 [NOTICE](https://github.com/IBRANCE/TV/blob/main/NOTICE)。

**Guard 支持包与 `guard-libs` 不随公开库分发，也不包含在本项目的发布物中。**
公开构建遇到依赖 Guard 支持包的加密源时，会提示「该源在当前构建不可用」，
不影响其它源；相关第三方组件许可见其上游。

## 参考项目

以下项目只作协议、契约与交互参考，不作为运行时依赖；除上表已列出的契约兼容层外，
公开库不包含其源码：

| 项目 | 参考了什么 |
|---|---|
| [Fongmi/TV](https://github.com/Fongmi/TV) | `/config.json` 九字段、`spider;md5` 语义、`ParseJob` 五种解析、`Site` 三态开关 |
| [Fongmi/CatVodSpider](https://github.com/Fongmi/CatVodSpider) | spider jar 的 class 结构与 `Class.forName` 动态加载模型 |
| [huangxd-/danmu_api](https://github.com/huangxd-/danmu_api) | 弹幕聚合协议、`SOURCE_ORDER`、两段式候选 |
| [LibreSpark/LibreTV](https://github.com/LibreSpark/LibreTV) | 选线规则、季数感知相关性过滤、SSRF 归一化思路（重写） |
| [MoonTechLab/LunaTV](https://github.com/MoonTechLab/LunaTV) | 用户态存储接口化思路（重写） |
| [xyoye/DanDanPlayForAndroid](https://github.com/xyoye/DanDanPlayForAndroid) | 弹幕轨道调度与密度控制 |

## 贡献

提交代码即表示你同意以本项目许可（GPL-3.0）分发你的贡献。
如果你不同意，请不要提交。
