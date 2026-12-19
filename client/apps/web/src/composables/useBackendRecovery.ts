/**
 * 后端恢复调度器（2026-11-30）。
 *
 * <p>唯一职责：在「连不上」时按**后端形态**决定下一步，而不是所有端都无脑
 * 每 5 秒 `store.boot()`。
 *
 * <p>两条硬约束：
 * 1. **静默**：周期重试只 probe，不通时不改 `phase/error`，否则离线卡片会闪；
 * 2. **不越权**：PC 插件不自动 start/stop，只刷新地址与安装状态后重探。
 */

import { onBeforeUnmount, onMounted } from 'vue'
import { listPlugins, probeBackend, refreshDesktopBase } from '@/api'
import { isDesktopShell } from '@/compat/shell'
import { logEvent } from '@/api/logs'
import { useAppStore } from '@/stores/app'
import { currentBackendProfile } from '@/api/backendProfile'

/** 周期 tick（离线时 5 秒；在线时只做低频探活，省电/省流量） */
export const RECOVERY_TICK_MS = 5000
/** 在线时的探活间隔：30 秒足够发现"后端悄悄死了"，又不至于一直打远端 */
export const ONLINE_PROBE_MS = 30_000

/** 退避取值：超出表尾就沿用最后一档 */
export function backoffDelay(table: number[], attempt: number): number {
  if (!table.length) return 0
  return table[Math.min(Math.max(0, attempt), table.length - 1)]
}

export interface BackendRecovery {
  /** 首屏启动：算形态 → 首次 boot */
  start(): Promise<void>
  stop(): void
  /** 手动重试（错误卡主按钮的通用分支） */
  retryNow(): Promise<void>
  /** 清空地址后由 App 调用 */
  onAddressCleared(): void
}

export function createBackendRecovery(store = useAppStore()): BackendRecovery {
  let started = false
  let tickTimer: number | undefined
  let graceTimer: number | undefined
  let tickBusy = false
  let lastProbeAt = 0
  /** 在线探活连续失败次数：一次超时可能只是线程池忙，别立刻判死 */
  let onlineFailStreak = 0

  async function refreshProfile() {
    const profile = currentBackendProfile()
    store.setBackendProfile({ provider: profile.provider, base: profile.base })
    return profile
  }

  /**
   * 宽限结束后立刻复检一次。
   *
   * 没有它，宽限期内失败要等下一个 5 秒 tick，再叠加 probe 2.5 秒超时，
   * 首页要 9~10 秒才看到错误卡（web 实测）。这里按剩余宽限精确补一发。
   */
  function scheduleGraceTick() {
    if (graceTimer !== undefined || !started) return
    const wait = Math.max(50, store.graceUntil - Date.now() + 60)
    graceTimer = window.setTimeout(() => {
      graceTimer = undefined
      void tick()
    }, wait)
  }

  async function refreshPluginInstalled() {
    if (!isDesktopShell()) return
    try {
      const list = await listPlugins()
      const backend = list.find((p) => p.required)
      store.pluginInstalled = !!backend?.installed
    } catch {
      /* 拿不到就按已安装处理，避免误导 */
    }
  }

  /** 一次完整判定：刷新形态 → 在线低频探活 / 离线按 provider 复检 */
  async function tick(): Promise<void> {
    if (!started || tickBusy) return
    tickBusy = true
    try {
      await refreshProfile()
      if (store.phase === 'online') {
        /*
         * 在线也要低频探活：后端在运行中悄悄死掉时，页面上的旧请求失败
         * 不会写 store.error（只有 net-unhealthy 横幅），首页会一直显示旧内容。
         * 30 秒一次 `_hb`，发现断了立刻切到离线卡；恢复仍走下面的 5 秒快路径。
         */
        const now = Date.now()
        if (now - lastProbeAt < ONLINE_PROBE_MS) return
        lastProbeAt = now
        const alive = await probeBackend()
        if (alive.ok) {
          onlineFailStreak = 0
          return
        }
        // 连两次不通才判死：搜索/转码占满线程池时，单次 `_hb`
        // 超时并不代表后端挂了（ApiServer 自己的看门狗也把 busy 与 dead 分开）
        onlineFailStreak += 1
        if (onlineFailStreak < 2) return
        onlineFailStreak = 0
        store.detail = alive.reason
        logEvent('warn', 'gateway', `在线探活连续失败，转离线（${alive.reason}）`)
        store.markOffline()
        return
      }
      if (Date.now() < store.graceUntil) {
        store.phase = 'starting'
        scheduleGraceTick()
        return
      }

      if (store.provider === 'desktop-plugin') {
        // 用户可能在设置页/外部把插件启停了：先刷新端口，否则一直 ping 旧地址
        await refreshDesktopBase()
        await refreshPluginInstalled()
        await refreshProfile()
        if (!store.backendBase) {
          store.markOffline()
          return
        }
      }

      const probe = await probeBackend()
      if (probe.ok) {
        onlineFailStreak = 0
        await store.boot({ silent: true })
        return
      }
      store.detail = probe.reason
      store.markOffline()
    } finally {
      tickBusy = false
    }
  }

  async function start(): Promise<void> {
    if (started) return
    started = true
    await refreshProfile()

    // 启动宽限：宽限内失败只显示「正在启动…」，不弹大红卡片
    store.beginGrace(isDesktopShell() ? 4000 : 3000)

    if (isDesktopShell()) {
      await refreshDesktopBase()
      await refreshPluginInstalled()
      await refreshProfile()
    }

    await store.boot()

    // 宽限期内失败：精确等到宽限结束再复检，别傻等下一个 5 秒 tick
    if (!store.online && store.phase === 'starting') scheduleGraceTick()

    startTimers()
  }

  function startTimers() {
    if (tickTimer === undefined && typeof window !== 'undefined') {
      tickTimer = window.setInterval(() => void tick(), RECOVERY_TICK_MS)
    }
    if (typeof document !== 'undefined') {
      document.addEventListener('visibilitychange', onVisible)
    }
    if (typeof window !== 'undefined') {
      window.addEventListener('meow:apibase', onAddressCleared)
      // 网络进程被回收 / 网关断开：App 会派这个事件，立刻探一次，不等 30 秒
      window.addEventListener('meow:net-unhealthy', onNetUnhealthy)
    }
  }

  function onNetUnhealthy() {
    lastProbeAt = 0
    void tick()
  }

  function stop(): void {
    started = false
    if (tickTimer !== undefined) window.clearInterval(tickTimer)
    tickTimer = undefined
    if (graceTimer !== undefined) window.clearTimeout(graceTimer)
    graceTimer = undefined
    if (typeof document !== 'undefined') document.removeEventListener('visibilitychange', onVisible)
    if (typeof window !== 'undefined') {
      window.removeEventListener('meow:apibase', onAddressCleared)
      window.removeEventListener('meow:net-unhealthy', onNetUnhealthy)
    }
  }

  function onVisible() {
    if (typeof document === 'undefined' || document.visibilityState !== 'visible') return
    void tick()
  }

  function onAddressCleared() {
    void (async () => {
      await refreshProfile()
      await tick()
    })()
  }

  async function retryNow(): Promise<void> {
    await refreshProfile()
    await store.boot()
  }

  return {
    start,
    stop,
    retryNow,
    onAddressCleared,
  }
}

/** 组件内使用：挂载/卸载自动管理 */
export function useBackendRecovery(): BackendRecovery {
  const recovery = createBackendRecovery()
  onMounted(() => void recovery.start())
  onBeforeUnmount(() => recovery.stop())
  return recovery
}
