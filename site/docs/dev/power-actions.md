# 倒计时电源动作（休眠 / 退出应用 / 仅暂停）

> **状态（2026-12-14）：Linux 桌面版已接入倒计时菜单；可用「休眠 / 退出应用 / 仅暂停」，
> 「关机」未接线。Linux 休眠走 `systemctl suspend`，无 systemd 或权限不足时返回失败，
> 前端降级为只暂停并提示。**
>
> 以 `client/apps/web/src/utils/powerActions.ts`、`client/apps/web/src/api/nativeBridge.ts`、
> `VideoPlayer.vue` 与 `client/apps/desktop/src-tauri/src/lib.rs` 的实际代码为准。
> 改之前先读 [端与尺寸适配](./device-adaptive.md) 的身份/形态边界。

## 0. 一句话现状

播放页的「定时电源动作」到点先暂停播放，再按动作执行：桌面壳可选
**休眠 / 退出应用 / 仅暂停**；浏览器只有**仅暂停**。关机动作名还在枚举里，
但桌面端能力表恒为 `no`，菜单里不会出现。

## 1. 动作与语义

| 动作 | 桌面壳到点行为 | 当前状态 |
|---|---|---|
| `sleep` | 暂停播放 → invoke `system_sleep` | Linux 走 `systemctl suspend`；失败时只暂停并提示 |
| `quit` | 暂停播放 → invoke `desktop_quit`（`app.exit(0)`） | 可用 |
| `pause` | 只暂停播放 | 可用（浏览器唯一一项） |
| `shutdown` | 无命令 | **未接线**：`resolvePowerCaps()` 在桌面壳返回 `'no'`，菜单不渲染 |

命名与文案在 `utils/powerActions.ts` 的 `PowerAction` / `POWER_ACTION_LABEL`；
分钟档位是 `POWER_TIMER_MINUTES = [0, 1, 15, 30, 60, 90]`，`0` 表示关闭定时。

## 2. 能力解析（`utils/powerActions.ts`）

```ts
export type PowerAction = 'shutdown' | 'sleep' | 'quit' | 'pause'

export interface PowerCaps {
  shutdown: 'yes' | 'probe' | 'no'
  sleep: boolean
  quit: boolean
  pause: true
}
```

签名：`resolvePowerCaps(bridge: PowerBridgeCaps)`。`PowerBridgeCaps` 只有
`sleep` / `quit` 两个布尔——能力探测（`api/nativeBridge.ts` 的
`hasSystemSleep()` / `hasDesktopQuit()`）由调用方在 setup 期取好传入
（`VideoPlayer.vue`），utils 层不依赖 api。按壳返回：

| 壳 | `shutdown` | `sleep` | `quit` | `pause` |
|---|---|---|---|---|
| `tauri`（桌面） | `'no'` | `bridge.sleep` | `bridge.quit` | `true` |
| `web`（浏览器） | `'no'` | `false` | `false` | `true` |

`powerActionsFor()` 只返回"有真实行为"的项（`shutdown !== 'no'` 才加入）。
桌面端因此只看到 `sleep` / `quit` / `pause` 三项。

### 2.1 能力探测只能判运行时

`api/nativeBridge.ts` 的 `hasSystemSleep()` / `hasDesktopQuit()` 只检查
"是不是 Tauri 运行时 + `invoke` 在不在"，**判断不了具体命令是否注册、是否能执行**
（源码注释已写明）。老安装包缺命令时，`invoke` reject 会被 `systemSleep()` /
`desktopQuit()` 吞成 `false`，由调用方决定降级。

因此：

- 菜单按能力表显示，不等于到点一定成功；
- 不要为了让菜单"好看"把 `resolvePowerCaps()` 改成读形态或写死 `true`。

## 3. 默认预选（只影响预选，不影响可用性）

`defaultPowerAction(shell, form)`：

| 条件 | 默认动作 |
|---|---|
| `shell === 'tauri'` | `sleep` |
| `form === 'narrow' \| 'compact'` | `quit` |
| 其余 | `pause` |

两条约束：

1. **预选必须落在 `powerActionsFor()` 的结果里**。`VideoPlayer.vue` 初始化
   `powerAction` 时会检查，不在就回退 `pause`——否则会出现"浮层写将在 N 分钟后退出应用，
   到点却只暂停"的空操作。
2. **不要把形态当能力**。上面只有"默认选哪个"用 `formOf()`；能不能做必须走
   `resolvePowerCaps()`（红线见 [device-adaptive](./device-adaptive.md) §8.1）。

## 4. 计时与到点执行

### 4.1 桌面 / 浏览器：前端计时

`VideoPlayer.vue` 的 `setPower(action, minutes)`：

- `minutes <= 0`：清 `setInterval`、`sleepAt = 0`，提示「已取消定时」。
- 否则记 `sleepAt = Date.now() + minutes * 60_000`，起 `window.setInterval(..., 10_000)`
  刷新 `sleepLeft`；到点清定时器并调 `firePowerLocally(action)`。
- `firePowerLocally()` 的顺序：先 `v.pause()`，再执行动作——
  `sleep` → `systemSleep()`；`quit` → `desktopQuit()`；其余 → 提示「已暂停播放」。

### 4.2 失败处理

| 失败 | 当前行为 |
|---|---|
| `sleep` 不可用/失败 | `systemSleep()` 返回 `false` → 提示「已暂停播放（系统睡眠不可用）」 |
| `quit` 失败 | `desktopQuit()` 返回 `false`，**当前不提示**（已知缺口） |
| `shutdown` | 桌面端不提供，不会走到这里 |

### 4.3 已知边界

- **桌面计时是前端 `setInterval`**：精度 10 秒级；窗口最小化/后台节流的影响未实测，
  按分钟级误差对待。
- **`system_sleep` 按平台分支**：Linux 调 `systemctl suspend`，Windows 调
  `rundll32.exe powrprof.dll,SetSuspendState`。Linux 上无 systemd 会话或权限不足时
  命令返回失败，前端降级为「已暂停播放」并提示；不能在文档里承诺所有桌面环境都能休眠。
- 跨页面不保留倒计时：`sleepAt` 是播放器组件内状态，离开播放页即丢；桌面端没有
  原生层恢复入口。

## 5. 菜单

播放页「更多」面板里的「定时电源动作」：

- 动作列表来自 `powerOptions = powerActionsFor(resolvePowerCaps({ sleep: hasSystemSleep(), quit: hasDesktopQuit() }))`
  （`VideoPlayer.vue` setup 期，探测值来自 `api/nativeBridge.ts`）；
- 分钟列表来自 `POWER_TIMER_MINUTES`，选中项高亮当前剩余分钟；
- 已设定时显示「定时{动作}·剩 N 分」。

`shutdown` 在桌面端 `caps.shutdown === 'no'`，这一项不会渲染。

## 6. 安全边界

| 风险 | 约束 |
|---|---|
| 页面被注入执行任意系统命令 | 只暴露固定动作（`system_sleep` / `desktop_quit`），不提供任意 shell/root 接口 |
| 误触关机丢工作 | 关机未接线；桌面端不提供关机命令 |
| 能力判断写死 | 新增动作必须同时补 Rust 命令、`nativeBridge` 探测、`PowerCaps` 与 `powerActionsFor`，缺一处就只是"看起来有" |
| 老安装包缺命令 | 只判运行时判不出命令缺失；调用失败返回 `false`，不 crash |

## 7. 验收

目前**没有** `tests/power-actions.test.ts`；改这四个函数后手工验证两种环境：

1. **浏览器**：`resolvePowerCaps({ sleep: false, quit: false })` 应为
   `{ shutdown: 'no', sleep: false, quit: false, pause: true }`，菜单只有「仅暂停」。
2. **桌面壳**：能力表为 `shutdown: 'no'`、`sleep: true`、`quit: true`；
   菜单出现休眠/退出应用/仅暂停。
3. **默认项**：`defaultPowerAction('tauri', 'desktop') === 'sleep'`；
   `defaultPowerAction('web', 'desktop') === 'pause'`。
4. **降级**：桌面壳选「休眠」设 1 分钟，到点应尝试 `systemctl suspend`；无 systemd
   或权限不足时暂停并提示「已暂停播放（系统睡眠不可用）」。
5. **退出应用**：选「退出应用」设 1 分钟，到点进程退出。
6. **回归**：`cd client/apps/web && npx vue-tsc --noEmit && npx vitest run`。

## 8. 未做 / 待定

- **关机（`system_shutdown`）**：Rust 命令不存在，`resolvePowerCaps()` 桌面分支恒为
  `'no'`。要做必须先实现 Linux 关机方式（如 `systemctl poweroff`）、注册命令、
  补能力探测与二次确认，再改本文件。
- **Linux 休眠**：已换成 `systemctl suspend`；若目标桌面不是 systemd（如部分 Wayland
  合成器），需要再补 D-Bus `org.freedesktop.login1.Manager.Suspend` 兜底。
  系统调用/命令后才算真正可用。
- **退出失败提示**：`firePowerLocally()` 丢弃了 `desktopQuit()` 的返回值，失败时没有反馈。

## 9. 相关文档

- 端/设备判据与红线：[device-adaptive](./device-adaptive.md)
- 播放器与转码：[playback](./playback.md)
- 测试与验收：[testing](./testing.md)
