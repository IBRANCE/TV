<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import TilePanel from '@/components/common/TilePanel.vue'
import ToggleSwitch from '@/components/common/ToggleSwitch.vue'
import type { TileAction } from '@/components/common/tile'
import { isDesktop } from '@/api'
import { listHistory } from '@/stores/history'
import { tauriInvoke } from '@/api'
import { backupMsg } from './common'
import {
  copyEgressPorts,
  egressBad,
  egressBusy,
  egressHint,
  egressKindLabel,
  egressMsg,
  egressObserved,
  egressPools,
  egressTargets,
  runEgressAudit,
  runEgressScan,
  scanBusy,
  scanDeep,
  scanMsg,
  scanPorts,
  scanResult,
} from './egressState'
import { listFavorites } from '@/stores/favorites'
import { DEFAULTS, applyBackup, makeBackup, savePrefs, type Backup } from '@/stores/prefs'
import { confirmDialog } from '@/composables/useConfirm'
import { prefs, update } from './prefsState'

const desktop = isDesktop()
const router = useRouter()
// 二期拆分：出站体检状态收口到 egressState、反馈条 backupMsg 收口到 common，
// 直接 import 取代原先 17 个 props + defineModel 的串线（scanDeep 也在模块里）。
const fileInput = ref<HTMLInputElement>()

function exportBackup() {
  const data = makeBackup(listHistory(), [], listFavorites())
  const blob = new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' })
  const a = document.createElement('a')
  a.href = URL.createObjectURL(blob)
  a.download = `meow-backup-${new Date().toISOString().slice(0, 10)}.json`
  a.click()
  URL.revokeObjectURL(a.href)
  backupMsg.value = `已导出（含 ${data.history.length} 条历史、${data.favorites?.length ?? 0} 条收藏）`
}

function pickImport() {
  fileInput.value?.click()
}

async function onImportFile(e: Event) {
  const f = (e.target as HTMLInputElement).files?.[0]
  if (!f) return
  try {
    const b = JSON.parse(await f.text()) as Backup
    if (!applyBackup(b)) throw new Error('文件格式不对')
    backupMsg.value = '导入成功，正在刷新…'
    setTimeout(() => location.reload(), 600)
  } catch (err: any) {
    backupMsg.value = `导入失败：${err?.message || err}`
  } finally {
    ;(e.target as HTMLInputElement).value = ''
  }
}

async function resetPrefs() {
  if (!(await confirmDialog('恢复默认设置？观看历史不会删除。', { danger: true }))) return
  prefs.value = savePrefs(DEFAULTS)
  backupMsg.value = '已恢复默认'
}

/** 「维护」区只保留重置/诊断，不再混入连接与存储动作；关于已单独成区 */
const maintTiles = computed<TileAction[]>(() => [
  {
    key: 'resetprefs',
    label: '恢复默认设置',
    hint: '所有设置回默认值，历史与源保留',
    arrow: false,
    onClick: resetPrefs,
  },
  {
    key: 'logs',
    label: '运行日志',
    hint: '客户端 + 服务端日志',
    value: '诊断',
    onClick: () => void router.push({ name: 'logs' }),
  },
])

// ---------------------------------------------------------------- 远程调试（PC）
//
// PC 的 MCP 随应用启动、与主进程同生命周期。**不能给开关**：关掉它等于把
// 自己被控制的能力切断，而打开它的唯一办法是重启应用；做成开关只会让用户
// 以为"关掉还能再打开"。所以 PC 端只读展示状态。
// Web 用不上：浏览器沙箱里起不了 TCP 监听，也没有可被控制的应用窗口。
const debugPlatform = computed<'pc' | null>(() => (desktop ? 'pc' : null))

const dbg = reactive({
  enabled: false,
  running: false,
  token: '',
  url: '',
  hint: '',
  /** PC 端的探测区间，客户端按它找端口 */
  portRange: '' as string,
  busy: false,
})

async function refreshPcDebug() {
  if (!desktop) return
  try {
    const s = await tauriInvoke<{ port: number; url: string; port_range: [number, number] }>(
      'mcp_status',
    )
    dbg.running = !!s.port
    dbg.enabled = true // PC 端 MCP 恒随应用启动，没有"开/关"概念
    dbg.url = s.url || ''
    dbg.portRange = s.port_range ? `${s.port_range[0]}–${s.port_range[1]}` : ''
    dbg.token = ''
    dbg.hint = s.port
      ? ''
      : 'MCP 未监听（端口区间被占满）。重启应用可恢复。'
  } catch {
    /* 老版本应用没有这个命令，静默降级成"未运行" */
    dbg.running = false
    dbg.hint = '当前应用版本不支持读取 MCP 状态，升级应用后可见。'
  }
}

function refreshDebug() {
  if (debugPlatform.value === 'pc') void refreshPcDebug()
}
refreshDebug()

const EGRESS_SHOW_MAX = 8
</script>

<template>
      <div class="set-head">
        <slot name="title" />
        <span class="set-hint">备份 · 日志 · 重置 · 调试</span>
      </div>

      <!-- ── 远程调试（PC）：原独立分区，归到维护 ── -->
      <template v-if="debugPlatform">
        <div class="set-sub mt-3">
          <span class="font-medium text-ink-2">调试</span>
          <span>内置 MCP 服务，供外部工具读取状态 / 截图 / 派发按键</span>
          <span class="flex-1" />
          <span
            class="text-[11px]"
            :class="dbg.running ? 'text-accent' : 'text-ink-3'"
          >
            {{ dbg.running ? '运行中' : '待生效' }}
          </span>
        </div>

        <div class="mt-2 space-y-1.5">
          <div>
            <span class="mb-1 block text-[11px] text-ink-3">服务地址</span>
            <code class="select-all rounded bg-field px-2 py-1 text-xs text-accent">
              {{ dbg.url || '未监听' }}
            </code>
          </div>
          <p v-if="dbg.portRange" class="text-[11px] text-ink-3">
            端口可能顺延，客户端在 {{ dbg.portRange }} 区间探测
            <code class="rounded bg-field px-1">/health</code>
          </p>
        </div>
        <p v-if="dbg.hint" class="mt-2 text-[11px] text-accent">{{ dbg.hint }}</p>
        <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
          只监听 127.0.0.1，不对外网开放。
        </p>
      </template>

      <!-- ── 数据与维护 ──
        ★ 展开站点明细时**不要**加 `min-h-0`。

        踩过（2026-10-30：「站点明细 3端看不见」）：当时写的是
        `showSites ? 'min-h-0 flex-1' : 'shrink-0'`。`min-h-0` 的用途是
        "让 flex 子项能被压到 0 以下"，加在这里的后果相反 ——
        父容器是 `flex flex-col`，`min-h-0` 会让它放弃内容撑高，
        在父级（右栏滚动容器，普通流）里被压成 30px，
        里面的列表容器算出来 clientHeight=0，整块不可见。
        展开时只需要"别被 shrink 掉"，用 `shrink-0` 就够；
        高度由列表的 min-h/max-h 自己决定。 -->
      <!-- ── 出站体检 ──
        飞牛论坛 2026-12-03：源"返回空 / 直播黑屏"的一个常见根因是部署机
        （fnOS）防火墙拦了**出站**端口——用户放行几个端口后同一批源立刻可用。
        这里给两个可行动信息：探活结果（哪个端口连不上）+ 运行时失败画像。
        放在「维护」而不是「连接」：它回答的是"为什么源不可用"，不是"后端在哪"。 -->
      <!-- data-egress：跨区跳转锚点（「搜索与源」里的「出站体检」按钮定位到这里） -->
      <div data-egress class="set-sub mt-3 border-t border-line pt-3">
        <span class="font-medium text-ink-2">出站端口</span>
        <span>检测源站/直播端口从部署机是否可达</span>
        <span class="flex-1" />
        <button
          class="rounded-md px-3 py-1.5 text-xs font-medium"
          :class="egressBusy ? 'bg-card' : 'bg-accent text-on-accent hover:bg-accent-dim'"
          :disabled="egressBusy"
          @click="runEgressAudit()" data-testid="settings-maint-egress-audit"
        >
          {{ egressBusy ? '检测中…' : '开始检测' }}
        </button>
      </div>
      <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
        源「返回空 / 直播黑屏」但源站本身没坏时，常见原因是部署机（飞牛）防火墙拦了出站。
        检测会读配置里的站点 api、ext 指向的域名池、直播源与 jar 内明文地址；
        ext/池子解析可能需要几秒。只探这些目标，不访问其它地址。
      </p>
      <div class="mt-1.5 flex flex-wrap items-center gap-2 text-[11px]">
        <button
          class="rounded-md border border-line bg-field px-2 py-1 text-ink-2 transition hover:bg-card-hover disabled:opacity-40"
          :disabled="!egressBad.length && !scanPorts.length"
          title="把需要放行的 TCP 端口复制成一行，方便贴到防火墙"
          @click="copyEgressPorts" data-testid="settings-maint-egress-copy-ports"
        >
          复制端口
        </button>
        <label class="flex items-center gap-2 text-ink-3">
          含 detail
          <ToggleSwitch v-model="scanDeep" label="深度扫描包含详情" />
        </label>
        <button
          class="rounded-md border border-line bg-field px-2 py-1 text-ink-2 transition hover:bg-card-hover disabled:opacity-40"
          :disabled="scanBusy"
          title="逐站触发 home（勾选后加 detail），同时观测进程真实出站端口；慢，只承诺端口并集"
          @click="runEgressScan" data-testid="settings-maint-egress-scan"
        >
          {{ scanBusy ? '扫描中…' : '深度扫描' }}
        </button>
      </div>
      <p v-if="scanMsg" class="mt-1.5 text-[11px] text-accent">{{ scanMsg }}</p>
      <div v-if="scanPorts.length" class="mt-1 text-[11px] text-ink-3">
        本次观察到端口：
        <span class="font-mono text-ink-2">{{ scanPorts.join('、') }}</span>
        <span v-if="scanResult?.observeAvailable === false" class="ml-1 text-warn">
          （当前平台不支持 /proc 观测）
        </span>
      </div>
      <div v-if="egressPools.some((p) => p.changed)" class="mt-1 text-[11px] text-amber-400">
        域名池地址已变化：
        <span
          v-for="p in egressPools.filter((x) => x.changed).slice(0, 3)"
          :key="p.url"
          class="mr-2 font-mono"
        >{{ p.site || p.host }} → {{ p.host }}:{{ p.port }}</span>
        <span class="block text-ink-3">
          运行中的实例可能仍用旧地址；点「刷新源地址」后下次请求生效。
        </span>
      </div>
      <p v-if="egressMsg" class="mt-1.5 text-[11px] text-accent">{{ egressMsg }}</p>
      <p v-if="egressHint" class="mt-1.5 text-[11px] leading-relaxed text-amber-400">
        {{ egressHint }}
      </p>
      <div v-if="egressTargets.length" class="mt-2 space-y-1">
        <div
          v-for="t in egressBad.slice(0, EGRESS_SHOW_MAX)"
          :key="t.host + ':' + t.port"
          class="flex items-center gap-2 text-xs"
        >
          <span class="font-mono text-accent">{{ t.host }}:{{ t.port }}</span>
          <span class="text-amber-400">{{ egressKindLabel(t.kind, t.port) }}</span>
          <span class="min-w-0 flex-1 truncate text-[11px] text-ink-3">
            {{ (t.refs || []).join('、') }}
          </span>
        </div>
        <p v-if="egressBad.length > EGRESS_SHOW_MAX" class="text-[11px] text-ink-3">
          共 {{ egressBad.length }} 个不可达，只显示前 {{ EGRESS_SHOW_MAX }} 个
        </p>
      </div>
      <div v-if="egressObserved.length" class="mt-2">
        <span class="block text-[11px] text-ink-3">最近出站失败（运行时记录）</span>
        <div class="mt-1 space-y-1">
          <div
            v-for="o in egressObserved.slice(0, EGRESS_SHOW_MAX)"
            :key="o.host + ':' + o.port"
            class="flex items-center gap-2 text-xs"
          >
            <span class="font-mono text-accent">{{ o.host }}:{{ o.port }}</span>
            <span class="text-amber-400">{{ egressKindLabel(o.kind) }} × {{ o.count }}</span>
            <span class="min-w-0 flex-1 truncate text-[11px] text-ink-3">
              {{ (o.refs || []).join('、') }}
            </span>
          </div>
        </div>
      </div>
      <div class="set-sub mt-3 border-t border-line pt-3">
        <span class="font-medium text-ink-2">备份与诊断</span>
        <span>备份可搬走；日志与重置用来排障</span>
        <span class="flex-1" />
        <div class="flex items-center gap-1">
          <button
            class="rounded-md px-2 py-1 text-[11px] text-ink-3 transition hover:bg-card-hover hover:text-ink"
            @click="exportBackup" data-testid="settings-maint-export"
          >
            导出备份
          </button>
          <button
            class="rounded-md px-2 py-1 text-[11px] text-ink-3 transition hover:bg-card-hover hover:text-ink"
            @click="pickImport" data-testid="settings-maint-import"
          >
            导入备份
          </button>
          <!-- 「站点明细」按钮已移到「搜索与源」区：它是"看/停用源"，
               和源配置是同一件事，留在维护区会让用户在两处找 -->
          <input ref="fileInput" type="file" accept=".json,application/json" class="hidden" @change="onImportFile" />
        </div>
      </div>

      <TilePanel :items="maintTiles" data-testid="settings-maint-tiles" :cols="3" class="mt-2 shrink-0" />

      <p v-if="backupMsg" class="mt-2 text-[11px] text-ink-3">{{ backupMsg }}</p>


</template>
