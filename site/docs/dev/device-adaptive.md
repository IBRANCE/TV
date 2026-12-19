# 端、设备与尺寸适配

> **产品只有 Linux 桌面版**：Tauri 2 壳内嵌同一份 Web 前端，浏览器是开发/验证态。
> 端身份只有两种：`tauri`（桌面壳）与 `web`（浏览器）。
>
> 这一篇是**适配判据的单一清单**。改任何"按端/按尺寸显示不同"的代码前先读
> 第 6 节规范与第 8 节红线；第 8.2 节是不要引入的判据。

## 0. 一句话现状

业务代码只读四维档案，判据实现在 `compat/`：

| 维度 | 唯一出口 | 取值 | 官方支持的值 |
|---|---|---|---|
| 壳身份 | `html[data-shell]` / `compat/shell.ts` | `web` / `tauri` | 两者 |
| 窗口档位 | `html[data-form]` / `compat/deviceProfile.ts` | `narrow` / `compact` / `desktop` | 三个档位，只按视口宽高算，不代表设备 |
| 输入 | `html[data-input]` / `compat/inputModality.ts` | `touch` / `key` | 两者 |
| 方向 | `html[data-orient]` / `compat/deviceProfile.ts` | `portrait` / `landscape` | 两者 |

业务代码不读 UA、不读裸视口、不直接读指针媒体查询；这些判据只允许出现在
`compat/` 内。当前没有单独的 `device-profile` 测试文件，改动后至少跑
`npx vue-tsc --noEmit` 与 `npx vitest run`（见第 9 节）。

```bash
# UA 是否只出现在 compat/
grep -rn "navigator.userAgent" client/apps/web/src --include=*.ts --include=*.vue | grep -v /compat/  # 期望空
```

## 1. 身份：你在哪个壳里

身份只有一个出口（`compat/shell.ts` 的 `currentShell()`），优先读 `html[data-shell]`，
读不到时按运行时对象现算：

| 出口 | 判据 | 定义位置 | 谁在用 |
|---|---|---|---|
| `data-shell='tauri'` | `__TAURI_INTERNALS__` / `__TAURI__` | `compat/shell.ts` 的 `isTauriRuntime()` / `isDesktopShell()` | base 解析、插件管理、托盘、桌面行为 |
| `data-shell='web'` | 其余 | `currentShell()` | 浏览器开发态、同源后端 |

约束：

- `currentShell()` 只返回 `web` / `tauri`；不要在组件里另写 `platform === ...`。
- `isWideLayout()` 固定内宽 ≥768，是**布局**判据，不是身份判据。
- `hasFinePointer()` 判主指针（鼠标 / 触控板），只用于"全屏空闲隐藏光标"这类输入能力。

## 2. 窗口档位：只影响布局密度

`compat/deviceProfile.ts` 的 `resolveForm(width, height, finePointer)` 是纯函数：

```text
竖屏且短边 < 640   → narrow
竖屏               → compact
横屏且短边 < 480   → compact
其余               → desktop
```

- `formOf()` 读 `data-form`，读不到时现算；`isShortViewport()` 用 `innerHeight < 520`，
  与 CSS `@media (max-height: 520px)` 同源。
- resize / 旋转只更新属性（debounce 100ms），不重建组件。
- `isWideLayout()` 固定内宽 ≥768：不能拿 `form !== 'narrow'` 推导，640–767 的竖屏
  `form=compact` 但 CSS 侧栏（`md:` = 768）还没出现，会把卡片算窄。
- **形态只影响布局密度**（列数、双栏/胶囊、按钮显隐）；托盘、系统音量、原生能力
  一律用**身份或能力**判断。

## 3. 输入方式

| 判据 | 规则 | 位置 |
|---|---|---|
| `html[data-input='touch'\|'key']` | 横屏默认 `key`；竖屏**主指针 coarse** 默认 `touch`；按键/触摸事件覆盖 | `compat/inputModality.ts` |
| 导航键 | Arrow / Enter / Escape / Tab / Space / Backspace 切 `key`；`pointerdown` / `touchstart` 切 `touch` | 同上 |
| `(pointer: coarse)` / `(pointer: fine)` / `(any-pointer: fine)` | 手势可用性、光标隐藏、形态判定 | `compat/shell.ts` 的 `hasFinePointer()`、`compat/deviceProfile.ts` 的 `hasAnyFinePointer()` |
| `isTouch` | 双击/长按的默认分流；**鼠标事件优先按 `pointerType`** | `VideoPlayer.vue` |

历史教训：

- `navigator.maxTouchPoints` **不能**当触屏判据：桌面 Chromium 无触摸也报 **10**，
  PC 竖窗口的焦点环会永久失效（2026-11-17 实测）。
- `(hover: none)` **不能**当输入方式判据：模拟器/带鼠标的设备会翻转，
  曾出现"同一点法有时弹框有时直接删"。
- 双击按**事件来源**分流：沿用最近一次 `pointerdown` 的 `pointerType`（800ms 内），
  鼠标 → 全屏、手指/触控笔 → 分区；合成事件无 `pointerdown` 时回退设备判据。

## 4. 方向

方向只有一个出口 `html[data-orient]`（`compat/deviceProfile.ts` 的 `orientOf()`）；
CSS 的 `wide` 是样式变体，不是 JS 判据。不要再用 `orientation` / `innerWidth >= innerHeight`
/ `>=768` 三套写法各判一次。

## 5. 尺寸与断点

| 阈值 | 用途 | 位置 |
|---|---|---|
| 短边 **480** | 横屏形态分界（`resolveForm()` 单次计算里） | `compat/deviceProfile.ts` |
| **640**（`sm`） | 窄屏 / 非窄屏分界，也决定 `narrow` 形态 | Tailwind；`tokens.css` 的窄屏块 |
| **768**（`md`） | 顶栏导航档位；`isWideLayout()` 的固定阈值 | Tailwind；`compat/shell.ts` |
| **1000** | 卡片目标宽 104 / 112 分档 | `useCardCols.ts` |
| **1024** | 顶栏导航文字图标化（宽度 ≤1024）；触屏 ≤1024 另收底栏重播/刷新 | `tokens.css`（`max-width: 1024px` / `pointer: coarse`） |
| **1280**（`xl`） | 顶栏同步徽标文字 | `AppHeader.vue` |
| **520**（`max-height`） | 矮屏压缩档；CSS 与 JS `isShortViewport()` **同源** | `tokens.css` / `compat/deviceProfile.ts` |
| **≥1024** 或 **(`pointer: coarse` + 横屏)** | 自定义变体 `wide`（设置页双栏） | `tokens.css` 的 `@custom-variant` |
| 卡宽 76 / 104 / 112 + 矮屏加列 | 海报列数算法 | `resolveCardCols()` |
| `prefs.homeCols` | 列数上限（用户设置） | 设置页「外观」 |
| `--header-h` | 默认 4rem；窄屏另有压缩档 | `tokens.css` |

**Tauri 壳不要设 `minWidth` / `minHeight`**（2026-12-19 实测）：Hyprland tiling 能把窗口压到比 min 更小，WebKit 只把内容**视觉缩小**（实测 900/1024 = 0.879），指针坐标却仍按 CSS px 1:1 上报 —— 看到的是第 2 个 tab，命中的是前一个（片库→播客、收藏→片库、历史→收藏）。narrow / compact / desktop 三档已经接住任意尺寸，不需要 min 兜底。

`prefs` 里与端相关的字段：`homeCols`（列数上限，默认 6）、`closeToTray`（桌面壳专属，
默认开）。其余偏好不做端差异。

## 6. 全局开关与规范

### 6.1 `html[data-*]`

| 属性 | 含义 | 设置者 | 影响面 |
|---|---|---|---|
| `data-shell` | 壳身份 | `compat/deviceProfile.ts` | 端专属入口 |
| `data-form` | 形态 | 同上 | 布局密度 |
| `data-input` | 当前输入方式 | `compat/inputModality.ts` | 焦点环 |
| `data-orient` | 方向 | `compat/deviceProfile.ts` | 布局 |
| `data-ui-scale` | 手工界面缩放倍率（`0.9`/`1.1`/`1.25`；`1` 不写属性） | `stores/uiScale.ts`（首帧由 `index.html` 预写） | 根字号（rem 基准，恒从 16px 起） |
| `data-legacy-css='1'` | 老内核 CSS 降级 | `styles/legacyCss.ts` 的探测结果 | `legacy-generated.css` |
| `data-style` / `data-mode` | 主题风格 / 明暗 | `stores/theme.ts` | 全站配色 |
| `data-wallpaper` / `data-wp` | 壁纸 / 可见度四档 | 壁纸设置 | 背景 |

界面缩放**没有自动阶梯**：根字号在 1080p@100% 也是 16px，不按视口高度抬档
（旧的两档 min-height 阶梯会让 rem 间距变大而模板里的 px 字号不跟随，
且分数缩放下与 dpr 同向叠加）。手工倍率由 `prefs.uiScale` 提供，档位白名单
唯一真源是 `prefs.ts` 的 `UI_SCALES`。

调试入口：`?legacycss=0|1`（强制关闭/开启降级）、`?nocolormix=1`（按缺 color-mix 处理）、
`?cssdiag=1`（右下角显示探测结果）。业务代码**禁止读 query**。

### 6.2 规范

- `compat/deviceProfile.ts` 模块评估即安装（`main.ts` 第一行 import），同步写
  `data-shell` / `data-form` / `data-orient`；`data-input` 由 `inputModality` 维护。
- `compat/shell.ts` 是身份唯一实现；`api/index.ts` 的 `isDesktop()` 是
  `isDesktopShell()` 的别名。
- UA 只允许出现在 `compat/ua.ts`（`uaText` / `isFirefox` / `isAndroid` /
  `isAppleWebkit` / `chromeMajor`）。
- 能力只认桥方法：休眠/退出看 `api/nativeBridge.ts` 的 `hasSystemSleep()` /
  `hasDesktopQuit()`；不要用形态推能力。
- 新增"某端隐藏"先加 `data-*` 选择器，不允许到处 `matchMedia`。
- 新弹层用 `Teleport to="body"`，否则被 `sticky z-30` 顶栏压住。
- 焦点环只在 `data-input='key'` 时显示；`tokens.css` 末尾只留一条
  `html[data-input='touch'] .meow-tv-focus { … }` 统一收环。
- 缩放档位变化只当"重算信号"：Tauri 壳用常量 `SCALE_CHANGED_EVENT` 派发
  `CustomEvent`，前端 `compat/deviceProfile.ts` 监听；`devicePixelRatio` 只用于
  重武装 `resolution` 监听并补派 `resize`，不作为布局或字号判据。

## 7. 端 × 功能矩阵

| 功能 | Linux 桌面壳（`tauri`） | 浏览器开发态（`web`） |
|---|---|---|
| 顶栏导航文字 | 内宽 ≤1024 图标化，>1024 显示 | 同左 |
| 设置页布局 | ≥1024 双栏，<1024 胶囊 | 同左 |
| 海报列数 | 卡宽算法 + `homeCols` | 同左 |
| 焦点环 | 横屏 `key`；竖屏桌面（无触摸）`key` | 同左 |
| 双击画面 | 鼠标 → 全屏；触摸 → 分区 | 同左 |
| 竖滑亮度/音量 | 无（鼠标/键盘形态） | 无 |
| 系统音量/亮度 | 无桥，不调系统 | 无 |
| 投屏 | 有（后端 `/api/cast`） | 有 |
| 托盘 / 关闭行为 | 有（关闭到托盘可配） | — |
| 窗口外框 | 无边框 + 前端自绘标题栏/缩放手柄 | 浏览器原生 |

应用更新已移除；Linux 安装包只能从 Releases 下载新版 deb 覆盖安装，不在应用内检查。

## 8. 红线与负面清单

### 8.1 三条红线

1. **形态只影响布局密度**：列数、双栏/胶囊、按钮显隐可以按 `data-form`；
   托盘、系统音量、原生能力必须用身份或能力。
2. **不要在组件里自造** `window.innerWidth < N` / `platform === '...'` / UA 判断；
   先用 `formOf()` / `isWideLayout()` / `isLandscapeViewport()`，样式用 `data-*`
   选择器或 `wide:` 变体。
3. **焦点环跟输入方式走**：只有 `data-input='key'` 才画环；竖屏触屏必须保持
   `touch`，否则 PC 竖窗口与触屏窄窗都会出现"环糊在屏幕上"。

### 8.2 不要引入的判据

- `navigator.userAgent`（除 `compat/ua.ts` 与诊断日志）
- `navigator.maxTouchPoints`（桌面 Chromium 报 10）
- `(hover: none)`（带鼠标的设备会翻转）
- `devicePixelRatio` / 物理分辨率**作为布局或字号判据**（CSS 视口与物理分辨率不是一回事）；
  唯一例外是 `compat/deviceProfile.ts` 把它当缩放档位的**变化信号**（重武装
  `resolution` 监听、补派 `resize`），真正判据仍全部来自视口
- 新增窗口宽度魔法数（先问"这是身份、形态还是布局测量"）

### 8.3 判据精度

- **身份可精准识别**：Tauri 全局对象存在即 `tauri`，否则 `web`。
- **形态只能近似**：`narrow/compact/desktop` 是布局档位，不是设备型号；
  768 边界存在歧义设备，`any-pointer: fine` 在部分 WebView 上不可信。
- **能力必须探测**：解码、HLS、系统休眠/退出等桥能力。

## 9. 验收

```bash
# 1) UA 单一来源
grep -rn "navigator.userAgent" client/apps/web/src --include=*.ts --include=*.vue | grep -v /compat/  # 期望空

# 2) 阈值收口
grep -rn "max-width: 899\|max-width: 1023\|innerHeight < 560" client/apps/web/src  # 期望空
grep -rn "innerWidth >= 768" client/apps/web/src --include=*.vue                   # 期望空

# 3) 海报列表统一
grep -rn "grid-cols-3 gap-x-4\|md:grid-cols-4 lg:grid-cols-6" client/apps/web/src/views  # 期望空

# 4) 类型检查 + 前端回归
cd client/apps/web && npx vue-tsc --noEmit && npx vitest run
```

`tests/narrow-layout.test.ts`、`tests/narrow-lists-filters.test.ts`、
`tests/legacy-compat.test.ts` 覆盖窄屏布局、老内核降级与兼容层；改四层判据时一起跑，
不要顺手删门禁。

## 10. 相关文档

- 前端不可回退决策：[frontend](./frontend.md)
- 播放器端差异（HLS/手势）：[playback](./playback.md)
- 投屏的设备矩阵与可达性：[casting](./casting.md)
- 测试与验收清单：[testing](./testing.md)

## 11. 硬事实去哪核对

| 事实 | 核对位置 |
|---|---|
| 壳身份 | `compat/shell.ts` `currentShell` / `isTauriRuntime` / `isDesktopShell` / `isWideLayout` |
| 四维档案写入 | `compat/deviceProfile.ts` `installDeviceProfile` / `resolveForm` / `formOf` / `orientOf` |
| UA 字面量（唯一出口） | `compat/ua.ts` |
| 形态便捷判据 | `compat/deviceForm.ts` `isNarrowForm` / `isLandscapeViewport` |
| 输入方式 | `compat/inputModality.ts`（`data-input`） |
| 界面缩放 | `stores/uiScale.ts` 的 `applyUiScale` / `prefs.ts` 的 `UI_SCALES`；首帧 `index.html` |
| 老内核降级阈值 | `styles/legacyCss.ts` 的 `detectLegacyCss()` |
| 断点与阈值 | `styles/tokens.css`（`@custom-variant wide`、`@media` 块） |
| 列数算法 | `composables/useCardCols.ts` `resolveCardCols` |
| 系统能力探测 | `api/nativeBridge.ts` `hasSystemSleep` / `hasDesktopQuit` |
| 顶栏高度 | `styles/tokens.css` `--header-h` |
