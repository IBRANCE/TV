<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import ToggleSwitch from '@/components/common/ToggleSwitch.vue'
import { apiBase } from '@/api'
import { getWebdav, saveWebdav, webdavPing, type WebdavConfig } from '@/stores/prefs'
import { createSnapshot, deleteSnapshot, fetchLibraryBackup, getSyncStatus, listSnapshots, getLastPullError, onSyncStatus, pruneSnapshotsTo, pullHistory, pullSearchHistory, pushHistory, pushLibraryConfig, pushSearchHistory, restoreSnapshot, upload, withSyncStatus, type LibraryBackupEntry, type Snapshot, type SyncStatus } from '@/stores/sync'
import { clearSearchHistory, listSearchHistory } from '@/stores/searchHistory'
import { confirmDialog } from '@/composables/useConfirm'
import { prefs, update } from './prefsState'

onMounted(() => {
  offSync = onSyncStatus((s) => (syncStatus.value = s))
  // 自动备份会产生新快照，同步完成后刷新列表
  window.addEventListener('meow:synced', onSynced)
  window.addEventListener('meow:search-history', onWordsChanged)
  window.addEventListener('meow:sync-pull-error', onPullErrorChanged)
  searchWordCount.value = listSearchHistory().length
  if (dav.value.url) void refreshSnapshots()
})

onBeforeUnmount(() => {
  offSync?.()
  window.removeEventListener('meow:synced', onSynced)
  window.removeEventListener('meow:search-history', onWordsChanged)
  window.removeEventListener('meow:sync-pull-error', onPullErrorChanged)
})

// ---------------------------------------------------------------- WebDAV

const dav = ref<WebdavConfig>(getWebdav())
const davBusy = ref(false)
const davMsg = ref<{ ok: boolean; text: string } | null>(null)

/**
 * 更新 WebDAV 配置。
 *
 * 必须基于内存里的 `dav.value` 合并后再整体落盘：
 * `saveWebdav` 内部是从 localStorage 读的，而输入框改的只是内存状态，
 * 直接用 patch 会被 localStorage 里的旧值覆盖（表现为输入框被清空）。
 */
function patchDav(patch: Partial<WebdavConfig>) {
  dav.value = { ...dav.value, ...patch }
  saveWebdav(dav.value)
}

async function testDav() {
  davBusy.value = true
  davMsg.value = null
  try {
    const r = await webdavPing(apiBase(), dav.value)
    // 直接用 webdavPing 的文案：成功时它数了目录里已有几个文件
    // （「连接成功（3 个文件）」），比裸的 HTTP 207 更有用；失败时的
    // 401/404/连不上也都是它区分好的。
    davMsg.value = { ok: r.ok, text: r.msg }
  } finally {
    davBusy.value = false
  }
}

/**
 * 切换自动同步。
 *
 * 开启时**先拉后推**：只拉的话，刚填好地址的用户要等下一次"历史/设置变更"
 * 才会第一次上传，远端一直是空的，看起来像没生效（2026-11-12 实测）。
 */
async function toggleSync() {
  const next = !dav.value.enabled
  patchDav({ enabled: next })
  davMsg.value = null
  if (!next || !dav.value.url) return
  davBusy.value = true
  try {
    const r = await pullHistory(apiBase())
    let uploaded = 0
    if (dav.value.syncHistory || dav.value.syncPrefs) {
      const u = await upload(apiBase())
      uploaded = u.files.length
    }
    const merged = r.added ? `合并 ${r.added} 条远端历史` : '历史已是最新'
    davMsg.value = {
      ok: true,
      text: `已开启，${merged}${uploaded ? `，已上传 ${uploaded} 项` : ''}`,
    }
  } catch (e: any) {
    davMsg.value = { ok: false, text: `已开启，但首次同步失败：${e?.message || e}` }
  } finally {
    davBusy.value = false
  }
}

/**
 * WebDAV 请求**由谁发出**。
 *
 * 本页只保存连接信息，真正的 PROPFIND/PUT 是当前后端（PC 插件 jar / TV 本机
 * 网关 / 远程后端）用它自己的网络去连 WebDAV。所以同一个 WebDAV 地址
 * 在不同后端下可用性可能不同（比如窄屏能连、NAS 同网段的服务器却连不上）。
 * 用户问过「这个 WebDAV 对谁生效」，把出站方直接写在界面上，别让人猜。
 */
const davEgress = computed(() => {
  const b = apiBase()
  if (!b) return '本页同源的后端'
  try {
    return new URL(b).host || b
  } catch {
    return b
  }
})

// ---------------------------------------------------------------- 片库配置备份
//
// 片库地址/账号/子目录属于**后端**的配置（/api/library），换机最烦；
// 这里提供手动上传与读回核对。默认不进自动同步：片库连哪台 NAS 是本地决定，
// 跟着自动同步走会让「在公司打开」把家里的配置冲掉（见 WebdavConfig.syncLibrary）。

const davLibBusy = ref(false)
const davLibMsg = ref<{ ok: boolean; text: string } | null>(null)
const libBackup = ref<LibraryBackupEntry[]>([])

async function pushLibraryBackupNow() {
  davLibBusy.value = true
  davLibMsg.value = null
  try {
    const r = await pushLibraryConfig(apiBase())
    davLibMsg.value = { ok: true, text: `已上传 ${r.count} 个片库（不含密码）` }
  } catch (e: any) {
    davLibMsg.value = { ok: false, text: e?.message || String(e) }
  } finally {
    davLibBusy.value = false
  }
}

/** 读回远端片库配置：只核对，不覆盖本机（密码本来就没备份） */
async function viewLibraryBackup() {
  davLibBusy.value = true
  davLibMsg.value = null
  try {
    const list = await fetchLibraryBackup(apiBase())
    libBackup.value = list
    davLibMsg.value = list.length
      ? { ok: true, text: `远端有 ${list.length} 个片库，核对后到片库页手填密码` }
      : { ok: false, text: '远端没有片库配置（还没上传过）' }
  } catch (e: any) {
    davLibMsg.value = { ok: false, text: e?.message || String(e) }
  } finally {
    davLibBusy.value = false
  }
}

// ---------------------------------------------------------------- 历史（简单并集）

async function pushHistoryNow() {  davBusy.value = true
  davMsg.value = null
  try {
    const r = await withSyncStatus(
      () => pushHistory(apiBase()),
      (x) => `已上传 ${x.count} 条历史`,
    )
    davMsg.value = { ok: true, text: `已上传 ${r.count} 条历史` }
  } catch (e: any) {
    davMsg.value = { ok: false, text: e?.message || String(e) }
  } finally {
    davBusy.value = false
  }
}

async function pullHistoryNow() {
  davBusy.value = true
  davMsg.value = null
  try {
    const r = await withSyncStatus(
      () => pullHistory(apiBase()),
      (x) => (x.added ? `已合并 ${x.added} 条新记录（共 ${x.total} 条）` : '本地已是最新'),
    )
    davMsg.value = {
      ok: true,
      text: r.added ? `已合并 ${r.added} 条新记录（共 ${r.total} 条）` : '本地已是最新',
    }
  } catch (e: any) {
    davMsg.value = { ok: false, text: e?.message || String(e) }
  } finally {
    davBusy.value = false
  }
}

// ---------------------------------------------------------------- 搜索关键词

const searchWordCount = ref(listSearchHistory().length)

async function pushSearchWordsNow() {
  davBusy.value = true
  davMsg.value = null
  try {
    const r = await withSyncStatus(
      () => pushSearchHistory(apiBase()),
      (x) => `已上传 ${x.count} 个关键词`,
    )
    davMsg.value = { ok: true, text: `已上传 ${r.count} 个关键词` }
  } catch (e: any) {
    davMsg.value = { ok: false, text: e?.message || String(e) }
  } finally {
    davBusy.value = false
  }
}

async function pullSearchWordsNow() {
  davBusy.value = true
  davMsg.value = null
  try {
    const r = await withSyncStatus(
      () => pullSearchHistory(apiBase()),
      (x) => (x.added ? `已合并 ${x.added} 个新关键词（共 ${x.total} 个）` : '本机已是最新'),
    )
    searchWordCount.value = listSearchHistory().length
    davMsg.value = {
      ok: true,
      text: r.added ? `已合并 ${r.added} 个新关键词（共 ${r.total} 个）` : '本机已是最新',
    }
  } catch (e: any) {
    davMsg.value = { ok: false, text: e?.message || String(e) }
  } finally {
    davBusy.value = false
  }
}

async function clearWords() {
  if (!(await confirmDialog('清空本机的搜索关键词？（不影响云端）', { danger: true }))) return
  clearSearchHistory()
  searchWordCount.value = 0
  davMsg.value = { ok: true, text: '已清空本机关键词' }
}

// ---------------------------------------------------------------- 设置快照

const snapshots = ref<Snapshot[]>([])
const snapBusy = ref(false)
const snapMsg = ref<{ ok: boolean; text: string } | null>(null)

/**
 * 刷新快照列表。
 *
 * `clearMsg=false` 用于"刚备份完顺手刷新"：那里刚写了「已创建备份 xxx」，
 * 刷新时把消息清成 null 会让用户看不到任何成功反馈（列表在下方时才露馅）。
 */
async function refreshSnapshots(clearMsg = true) {
  if (!dav.value.url) return
  snapBusy.value = true
  try {
    snapshots.value = await listSnapshots(apiBase())
    if (clearMsg) {
      snapMsg.value = snapshots.value.length ? null : { ok: true, text: '还没有备份' }
    }
  } catch (e: any) {
    snapMsg.value = { ok: false, text: e?.message || String(e) }
  } finally {
    snapBusy.value = false
  }
}

/** 立即备份当前设置 */
async function backupNow() {
  snapBusy.value = true
  snapMsg.value = null
  try {
    const r = await withSyncStatus(
      () => createSnapshot(apiBase(), { force: true }),
      (x) => `已创建备份 ${x.name}`,
    )
    snapMsg.value = { ok: true, text: `已创建备份 ${r.name}` }
    await refreshSnapshots(false)
  } catch (e: any) {
    snapMsg.value = { ok: false, text: e?.message || String(e) }
  } finally {
    snapBusy.value = false
  }
}

/** 只保留最近 3 份设置备份 */
async function cleanOldSnapshots() {
  if (!(await confirmDialog('只保留最近 3 份设置备份，其余全部删除？删除后不可恢复。', { danger: true })))
    return
  snapBusy.value = true
  snapMsg.value = null
  try {
    const r = await withSyncStatus(
      () => pruneSnapshotsTo(apiBase(), 3),
      (x) => `已清理 ${x.deleted} 份旧备份`,
    )
    snapMsg.value = { ok: true, text: `已清理 ${r.deleted} 份，保留 ${r.kept} 份` }
    await refreshSnapshots()
  } catch (e: any) {
    snapMsg.value = { ok: false, text: e?.message || String(e) }
  } finally {
    snapBusy.value = false
  }
}

/** 还原到选中的时间点 */
async function restoreSnapshotAt(s: Snapshot) {
  // 优先服务器时间：文件名用的是客户端时钟，多端不齐时会显示成过去
  const when = new Date(s.mtime ?? s.at).toLocaleString()
  if (
    !(await confirmDialog(
      `会把这个时间点的设置覆盖到本地（历史不受影响）：\n\n${when}\n${s.name}\n\n确定？`,
    ))
  )
    return
  snapBusy.value = true
  snapMsg.value = null
  try {
    await restoreSnapshot(apiBase(), s.name)
    snapMsg.value = { ok: true, text: '已还原，正在刷新…' }
    setTimeout(() => location.reload(), 700)
  } catch (e: any) {
    snapMsg.value = { ok: false, text: e?.message || String(e) }
  } finally {
    snapBusy.value = false
  }
}

async function removeSnapshotAt(s: Snapshot) {
  if (!(await confirmDialog(`删除备份 ${s.name}？`, { danger: true }))) return
  snapBusy.value = true
  try {
    await deleteSnapshot(apiBase(), s.name)
    await refreshSnapshots()
  } catch (e: any) {
    snapMsg.value = { ok: false, text: e?.message || String(e) }
  } finally {
    snapBusy.value = false
  }
}

const syncStatus = ref<SyncStatus>(getSyncStatus())
let offSync: (() => void) | undefined

/** 同步状态文案 */
/** 上次启动拉取失败的原因；成功或下一次拉取后清空 */
const pullErr = ref(getLastPullError())

const syncText = computed(() => {
  const s = syncStatus.value
  if (!dav.value.enabled) return '自动同步已关闭'
  switch (s.state) {
    case 'syncing':
      return '同步中…'
    case 'ok':
      return s.message || '已同步'
    case 'error':
      return `同步失败：${s.message || '未知错误'}`
    case 'off':
      return '自动同步已关闭'
    default:
      if (pullErr.value) return `上次拉取失败：${pullErr.value.message}`
      return dav.value.lastSyncAt
        ? `等待变更（上次 ${new Date(dav.value.lastSyncAt).toLocaleString()}）`
        : '等待变更'
  }
})

function onPullErrorChanged() {
  pullErr.value = getLastPullError()
}

function onSynced() {
  // 同步完成会写 lastSyncAt，但 dav 是组件挂载时的快照——不重读就会一直
  // 显示"上次"的旧时间（实测：刚上传完仍显示几小时前）。
  dav.value = getWebdav()
  // 后台刷新不动提示文案：它是「立即备份」刚写的成功消息，清掉会让用户
  // 点了按钮却看不到任何反馈（实测：列表在屏幕外时完全无感）。
  if (dav.value.url) void refreshSnapshots(false)
}

function onWordsChanged() {
  searchWordCount.value = listSearchHistory().length
}
</script>

<template>
      <div class="set-head">
        <slot name="title" />
        <span class="set-hint">多端同步观看记录与设置快照</span>
        <label class="set-actions flex items-center gap-2 text-[11px] text-ink-3">
          <span>启用</span>
          <ToggleSwitch
            :model-value="dav.enabled"
            label="启用 WebDAV 同步"
            @update:model-value="toggleSync"
          />
        </label>
      </div>

      <div class="mt-2 flex flex-wrap items-center gap-2.5">
        <span class="w-20 shrink-0 text-xs text-ink-3">服务地址</span>
        <input
          v-model="dav.url" data-testid="settings-sync-url"
          class="min-w-[16rem] max-sm:min-w-[10rem] flex-1 rounded-md border border-line bg-field px-2.5 py-1.5 font-mono text-xs outline-none transition focus:border-accent"
          placeholder="http://192.168.1.10:5005/meow"
          @input="patchDav({ url: dav.url })"
        />
      </div>
      <p class="mt-1 text-[11px] leading-relaxed text-ink-3">
        真正连 WebDAV 的是后端（当前：<span class="font-mono text-ink-2">{{ davEgress }}</span>），
        这台机器要能访问上面的地址；连接信息只保存在本机。
      </p>
      <div class="mt-2 grid grid-cols-1 gap-2.5 sm:grid-cols-3">
        <label class="flex items-center gap-2">
          <span class="w-12 shrink-0 text-xs text-ink-3">目录</span>
          <input
            v-model="dav.dir" data-testid="settings-sync-dir"
            class="min-w-0 flex-1 rounded-md border border-line bg-field px-2.5 py-1.5 font-mono text-xs outline-none transition focus:border-accent"
            placeholder="meow"
            @input="patchDav({ dir: dav.dir })"
          />
        </label>
        <label class="flex items-center gap-2">
          <span class="w-14 shrink-0 text-xs text-ink-3">用户名</span>
          <input
            v-model="dav.user" data-testid="settings-sync-user"
            class="min-w-0 flex-1 rounded-md border border-line bg-field px-2.5 py-1.5 text-xs outline-none transition focus:border-accent"
            placeholder="可选"
            @input="patchDav({ user: dav.user })"
          />
        </label>
        <label class="flex items-center gap-2">
          <span class="w-12 shrink-0 text-xs text-ink-3">密码</span>
          <input
            v-model="dav.pass"
            type="password"
            class="min-w-0 flex-1 rounded-md border border-line bg-field px-2.5 py-1.5 text-xs outline-none transition focus:border-accent"
            placeholder="可选"
            @input="patchDav({ pass: dav.pass })"
          />
        </label>
      </div>

      <div class="mt-2 flex flex-wrap items-center gap-2">
        <button
          class="rounded-md bg-card px-2.5 py-1 text-[11px] hover:bg-card-hover disabled:opacity-40"
          :disabled="davBusy || !dav.url"
          @click="testDav" data-testid="settings-sync-test"
        >
          测试连接
        </button>
        <span
          class="text-[11px]"
          :class="
            syncStatus.state === 'error'
              ? 'text-warn'
              : syncStatus.state === 'ok'
                ? 'text-ok'
                : 'text-ink-3'
          "
        >
          {{ davMsg ? davMsg.text : syncText }}
        </span>
      </div>

      <!-- 历史：各端都写，并集读取 -->
      <div class="mt-3 rounded-lg border border-line bg-field p-2.5">
        <div class="mb-1.5 flex flex-wrap items-center gap-2">
          <span class="text-[11px] font-medium text-ink-2">观看历史</span>
          <span class="text-[10px] text-ink-3">各端都可写入，读取时按时间合并</span>
          <label class="ml-auto flex items-center gap-1.5 text-[11px] text-ink-3">
            <input
              type="checkbox"
              :checked="dav.syncHistory"
              @change="patchDav({ syncHistory: ($event.target as HTMLInputElement).checked })"
            />
            自动同步
          </label>
        </div>
        <div class="flex flex-wrap items-center gap-2">
          <button
            class="set-btn"
            :disabled="davBusy || !dav.url"
            @click="pushHistoryNow" data-testid="settings-sync-push-history"
          >
            上传历史
          </button>
          <button
            class="set-btn"
            :disabled="davBusy || !dav.url"
            @click="pullHistoryNow" data-testid="settings-sync-pull-history"
          >
            拉取合并
          </button>
        </div>
      </div>

      <!-- 搜索关键词：同样并集，独立文件 -->
      <div class="mt-2 rounded-lg border border-line bg-field p-2.5">
        <div class="mb-1.5 flex flex-wrap items-center gap-2">
          <span class="text-[11px] font-medium text-ink-2">搜索关键词</span>
          <span class="text-[10px] text-ink-3">最近 {{ searchWordCount }} 个，各端合并去重</span>
          <label class="ml-auto flex items-center gap-1.5 text-[11px] text-ink-3">
            <input
              type="checkbox"
              :checked="dav.syncSearchHistory"
              @change="patchDav({ syncSearchHistory: ($event.target as HTMLInputElement).checked })"
            />
            自动同步
          </label>
        </div>
        <div class="flex flex-wrap items-center gap-2">
          <button
            class="set-btn"
            :disabled="davBusy || !dav.url"
            @click="pushSearchWordsNow" data-testid="settings-sync-push-words"
          >
            上传关键词
          </button>
          <button
            class="set-btn"
            :disabled="davBusy || !dav.url"
            @click="pullSearchWordsNow" data-testid="settings-sync-pull-words"
          >
            拉取合并
          </button>
          <button
            class="set-btn set-btn--ghost set-btn--danger ml-auto"
            :disabled="!searchWordCount"
            @click="clearWords" data-testid="settings-sync-clear-words"
          >
            清空本机
          </button>
        </div>
      </div>

      <!-- 设置备份：多时间点快照 -->
      <div class="mt-2 rounded-lg border border-line bg-field p-2.5">
        <div class="mb-1.5 flex flex-wrap items-center gap-2">
          <span class="text-[11px] font-medium text-ink-2">设置备份</span>
          <span class="text-[10px] text-ink-3">每次一份快照，可回到任意时间点</span>
          <label class="ml-auto flex items-center gap-1.5 text-[11px] text-ink-3">
            <input
              type="checkbox"
              :checked="dav.syncPrefs"
              @change="patchDav({ syncPrefs: ($event.target as HTMLInputElement).checked })"
            />
            自动备份
          </label>
        </div>
        <div class="flex flex-wrap items-center gap-2">
          <button
            class="set-btn set-btn--primary"
            :disabled="snapBusy || !dav.url"
            @click="backupNow" data-testid="settings-sync-backup-now"
          >
            立即备份
          </button>
          <button
            class="set-btn"
            :disabled="snapBusy || !dav.url"
            @click="refreshSnapshots()" data-testid="settings-sync-snapshot-refresh"
          >
            刷新列表
          </button>
          <button
            class="set-btn"
            :disabled="snapBusy || !snapshots.length"
            title="只保留最近 3 份，其余删除"
            @click="cleanOldSnapshots" data-testid="settings-sync-snapshot-clean"
          >
            清理旧备份
          </button>
          <span v-if="snapBusy" class="h-3 w-3 animate-spin rounded-full border-2 border-line-hover border-t-accent" />
          <span
            v-if="snapMsg"
            class="text-[11px]"
            :class="snapMsg.ok ? 'text-ink-3' : 'text-warn'"
          >
            {{ snapMsg.text }}
          </span>
        </div>

        <!-- 时间点列表 -->
        <ul v-if="snapshots.length" class="mt-2 max-h-[9.5rem] divide-y divide-line overflow-y-auto rounded bg-field">
          <li
            v-for="s in snapshots"
            :key="s.name"
            class="flex items-center gap-2 px-2 py-1.5 text-[11px]"
          >
            <span class="min-w-0 flex-1 truncate text-ink-2">
              {{ new Date(s.mtime ?? s.at).toLocaleString() }}
            </span>
            <button
              class="shrink-0 rounded px-1.5 py-0.5 text-ink-3 transition hover:bg-accent/15 hover:text-accent"
              :disabled="snapBusy"
              @click="restoreSnapshotAt(s)"
            >
              还原
            </button>
            <button
              class="shrink-0 rounded px-1.5 py-0.5 text-ink-3 transition hover:bg-hot/15 hover:text-hot"
              :disabled="snapBusy"
              @click="removeSnapshotAt(s)"
            >
              删除
            </button>
          </li>
        </ul>
        <p v-else-if="!snapBusy && dav.url" class="mt-2 text-[11px] text-ink-3">
          还没有备份，点「立即备份」创建第一份
        </p>
      </div>

      <!-- 片库配置（后端侧）：地址/账号/子目录，不含密码 -->
      <div class="mt-2 rounded-lg border border-line bg-field p-2.5">
        <div class="mb-1.5 flex flex-wrap items-center gap-2">
          <span class="text-[11px] font-medium text-ink-2">片库配置</span>
          <span class="text-[10px] text-ink-3">当前后端的库地址/账号/子目录，不含密码</span>
        </div>
        <div class="flex flex-wrap items-center gap-2">
          <button
            class="set-btn"
            :disabled="davLibBusy || !dav.url"
            @click="pushLibraryBackupNow" data-testid="settings-sync-library-push"
          >
            上传片库配置
          </button>
          <button
            class="set-btn"
            :disabled="davLibBusy || !dav.url"
            @click="viewLibraryBackup"
          >
            读回核对
          </button>
          <span
            v-if="davLibMsg"
            class="text-[11px]"
            :class="davLibMsg.ok ? 'text-ink-3' : 'text-warn'"
          >
            {{ davLibMsg.text }}
          </span>
        </div>
        <ul v-if="libBackup.length" class="mt-1.5 space-y-0.5">
          <li
            v-for="l in libBackup"
            :key="l.name + l.base"
            class="truncate text-[11px] text-ink-3"
          >
            {{ l.name }}
            <span class="ml-1 font-mono opacity-70">
              {{ l.type }} · {{ l.base }}{{ l.root ? '/' + l.root : '' }}
            </span>
          </li>
        </ul>
      </div>

      <p class="mt-2 text-[11px] leading-relaxed text-ink-3">
        启用后自动上传历史，设置变更时建快照（保留最近 10 份）。启动只合并历史，不改设置；
        片库配置默认不自动上传；地址密码只存本机。
      </p>

</template>
