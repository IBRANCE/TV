<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { isDesktop } from '@/api'
import type { InstalledInfo, InstallProgress, PluginIndex, PluginInfo, RemotePlugin, SourceItem, SourceList } from '@/api'
import { addPluginSource, cancelInstall, fetchInstallProgress, fetchInstalledPlugins, fetchPluginIndex, fetchPluginSources, importPluginManifest, importPluginZip, installPlugin, refreshDesktopBase, removePluginSource, selectPluginSource, setPluginEnabled, startPlugin as callPluginStart, stopPlugin as callPluginStop, testPluginSource, uninstallPlugin, updatePluginSource } from '@/api'
import { useAppStore } from '@/stores/app'
import { APP_PACKAGE_ID, APP_PC_ID, APP_TV_ID, DEFAULT_PLUGIN_SOURCE } from '@/api/pluginSource'
import { invalidateTranscodeProbe } from '@/api/library'
import { alertDialog, confirmDialog } from '@/composables/useConfirm'
import { appVersion, localPlatform, plugins, refreshPlugins } from './pluginState'
import { clearManualApiForPlugin, syncApiUrlFromRuntime } from './connState'

const desktop = isDesktop()
const store = useAppStore()

onMounted(() => {
  if (!desktop) return
  // 不预置任何源：首启时最新 Release 可能还没有 packages.json 资产，
  // 预置只会让新用户第一次打开就看到红条。空源引导里给「填入官方源」一步。
  void loadIndex()
})

const busy = ref('')

// 远端索引与已安装记录
const remoteIndex = ref<PluginIndex | null>(null)
const installedMap = ref<Record<string, InstalledInfo>>({})
const indexError = ref('')
const indexLoading = ref(false)

// 插件源列表（多源可切换）
const sources = ref<SourceList>({ current: '', items: [] })
/** 是否正在编辑；editingId 为空串表示"新增" */
const sourceEditing = ref(false)
const editingId = ref('')
const sourceForm = ref({ name: '', url: '' })
const sourceTesting = ref(false)
const sourceTestMsg = ref('')
const sourceTestOk = ref(false)

// 粘贴清单
const showManifestPaste = ref(false)
const manifestPaste = ref('')
const manifestName = ref('')
const manifestMsg = ref('')
const manifestOk = ref(false)

// 下载进度
const progress = ref<InstallProgress | null>(null)
let progressTimer: number | undefined

function phaseText(p: PluginInfo['phase']) {
  return { stopped: '未运行', starting: '启动中', ready: '运行中', failed: '失败' }[p]
}
function phaseClass(p: PluginInfo['phase']) {
  if (p === 'ready') return 'bg-ok/15 text-ok'
  if (p === 'failed') return 'bg-hot/15 text-hot'
  if (p === 'starting') return 'bg-accent/15 text-accent'
  return 'bg-card text-ink-3'
}

/* ---------------------------------------------------------------- 插件列表排序与展示名
 *
 * ★ 为什么在前端排（2026-11-27）：Rust 侧 `state_of()` 按插件目录的 readdir 顺序
 *   输出，不同机器/不同安装顺序看到的行序都不一样。用户要求固定成
 *   「业务服务 → 工具 → 运行时」，所以在 UI 侧按 id 排序 —— 不动 Rust、不动 manifest，
 *   已装用户升级后立刻生效。
 *
 * ★ 为什么显示名在前端映射：Node 插件的 name 存在 zip 内的 manifest.json 里
 *   （由 server/build-release.ps1 生成）。改那里会让 node 插件包哈希变化、
 *   触发版本守卫要求升版本 —— 而 node 的版本号来自 node.exe（22.23.5），
 *   不能随意改。改显示层零风险。
 */
const PLUGIN_ORDER = ['apiserver', 'danmu-api', 'ffmpeg', 'node', 'drpy', 'pyrt']
/*
 * 显示名统一（2026-11-28 用户口径）：**引擎叫「X 运行时」，业务包叫「X 组件」**。
 * 同一件东西四端共用一个名字，别再出现 PC「弹幕聚合服务」/ TV「弹幕组件」
 * 或 PC「Python 脚本运行时」/ TV「Python 运行时」这种同物异名。
 */
const PLUGIN_LABELS: Record<string, string> = {
  'danmu-api': '弹幕组件',
  node: 'Node 运行时',
  drpy: 'drpy 运行时',
  pyrt: 'Python 运行时',
}
/** 运行时职责标识：谁服务 .js、谁服务 .py（2026-11-28 分层后两引擎各自直连） */
const RUNTIME_BADGES: Record<string, string> = { drpy: 'JS', pyrt: 'PY' }

const sortedPlugins = computed(() => {
  const rank = (id: string) => {
    const i = PLUGIN_ORDER.indexOf(id)
    return i < 0 ? PLUGIN_ORDER.length : i
  }
  return [...plugins.value].sort((a, b) => rank(a.id) - rank(b.id))
})
function pluginLabel(p: PluginInfo): string {
  return PLUGIN_LABELS[p.id] || p.name
}
function runtimeBadge(id: string): string {
  return RUNTIME_BADGES[id] || ''
}

/**
 * danmu-api 不随公开构建分发（AGPL + 体积），清单里没有它时用户会以为漏装。
 * 未安装时顺手说明“已降级为内置直连”，避免“缺资产但无提示”。
 */
const danmuInstalled = computed(() =>
  plugins.value.some((p) => p.id === 'danmu-api' && p.installed),
)

// ---------------------------------------------------------------- 索引 / 安装

/** 把 { id: pkg } 摊平成数组，并补上 label */
const remoteList = computed<RemotePlugin[]>(() => {
  const idx = remoteIndex.value
  if (!idx?.packages) return []
  return Object.entries(idx.packages).map(([id, p]) => ({
    ...p,
    id,
    label: p.display_name || id,
  }))
})

/** 远端可装的插件（排除 hidden，比如 node 运行时只作为依赖） */
const availablePlugins = computed(() => {
  const have = new Set(plugins.value.filter((p) => p.installed).map((p) => p.id))
  return remoteList.value.filter(
    (e) =>
      !e.hidden &&
      !have.has(e.id) &&
      // 只列能在本机装的包：tv-node-* 是 Android 运行模块（platform=android-*），
      // 出现在 PC「本机插件」里点安装只会解压失败；清单是外部输入，这里挡一层。
      Array.isArray(e.platform) &&
      // 本机平台（Windows → windows-x64；macOS 壳 → darwin-arm64/x64）
      e.platform.includes(localPlatform.value) &&

      // 应用自身的安装包条目（meow-pc / meow-tv 及旧 id app-pc / app-tv / app）
      // 不是插件：走了插件安装器会解压找不到 manifest.json 而失败。
      // 清单里已经写了 hidden:true，这里再挡一层——清单可能是别人手写的，
      // 也可能是 0.9.29 那版遗留的 app-pc 条目（改名桥）。
      e.id !== APP_PC_ID &&
      e.id !== APP_TV_ID &&
      e.id !== APP_PACKAGE_ID,
  )
})

/** 已装插件是否有新版 */
function updateFor(id: string): RemotePlugin | null {
  const remote = remoteList.value.find((e) => e.id === id)
  /*
   * 本地版本优先取磁盘 manifest，安装记录只作兜底。
   *
   * 记录（plugins.d/installed.json）只在走安装器时写入；手工换包、卸载后
   * 拷回目录、dev 实例与正式版同时跑（整份覆盖写）都会让记录缺失或过期。
   * 原来只认记录，结果「目录在、记录不在」的插件永远不提示更新（实测：
   * 手工维护过的 apiserver 一直卡在旧版本且没有任何升级入口）。
   * manifest 每次 discover 都从磁盘读，能反映实际装的是什么。
   */
  const localVer =
    plugins.value.find((p) => p.id === id && p.installed)?.version ||
    installedMap.value[id]?.version
  if (!remote || !localVer) return null
  return compareVer(remote.version, localVer) > 0 ? remote : null
}

function compareVer(a: string, b: string): number {
  const pa = a.split('-')[0].split('.').map((x) => parseInt(x, 10) || 0)
  const pb = b.split('-')[0].split('.').map((x) => parseInt(x, 10) || 0)
  for (let i = 0; i < 3; i++) {
    const d = (pa[i] || 0) - (pb[i] || 0)
    if (d !== 0) return d
  }
  return 0
}

function fmtSize(bytes: number): string {
  if (!bytes) return ''
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(0)}KB`
  return `${(bytes / 1024 / 1024).toFixed(1)}MB`
}

/**
 * 拉远端插件索引。
 *
 * @param force 用户主动点击/切换源时为 true，忽略"没配源就不拉"的跳过
 *
 * ★ 为什么要这个守卫（用户反馈："一进设置页都检查更新，导致命令行窗口
 *   弹出好几次检查，容易卡死"）：
 *   进设置页会无条件走这里，而拉索引在 PC 上是**起子进程**（curl.exe），
 *   一次失败的最坏路径是「2 个候选地址 × 每个重试 3 次」= 6 个进程。
 *   没配插件源的用户（大多数人）完全不需要这次请求 —— Rust 侧的
 *   `fetch_index` 虽然会直接 Err，但走到那里之前已经没有成本了，
 *   而 `fetchPluginIndex` 本身是一次 IPC 往返，纯浪费。
 */
async function loadIndex(force = false) {
  if (!desktop) return
  // 先读源列表：没配源就不发请求（省掉一次 IPC + 潜在的子进程）
  await reloadSources()
  if (!force && !sources.value.current) {
    remoteIndex.value = null
    indexError.value = ''
    return
  }
  // 已经开始拉了就不要再叠一次（用户连点导航项时会出现）
  if (indexLoading.value) return
  indexLoading.value = true
  indexError.value = ''
  try {
    remoteIndex.value = await fetchPluginIndex()
    installedMap.value = await fetchInstalledPlugins()
  } catch (e: any) {
    indexError.value = e?.message || String(e)
    remoteIndex.value = null
  } finally {
    indexLoading.value = false
  }
}

// ---------------------------------------------------------------- 插件源管理

async function reloadSources() {
  try {
    const list = await fetchPluginSources()
    if (list) sources.value = list
  } catch {
    /* 忽略 */
  }
}

/** 新增（传 undefined）或编辑某个源 */
function openSourceEditor(item?: SourceItem) {
  sourceEditing.value = true
  editingId.value = item?.id || ''
  sourceForm.value = { name: item?.name || '', url: item?.url || '' }
  sourceTestMsg.value = ''
}

async function selectSource(id: string) {
  try {
    sources.value = await selectPluginSource(id)
    // 用户刚切换源：必须真去拉（force 跳过"没配源"的守卫）
    await loadIndex(true)
  } catch (e: any) {
    await alertDialog(e?.message || String(e))
  }
}

async function deleteSource(id: string) {
  if (!(await confirmDialog('确定删除这个插件源？', { danger: true }))) return
  try {
    sources.value = await removePluginSource(id)
    // 删到没有当前源时不要 force：否则会弹「还没有配置插件源」当错误显示。
    // 非 force 路径会在 current 为空时静默清空列表。
    await loadIndex()
  } catch (e: any) {
    await alertDialog(e?.message || String(e))
  }
}

async function saveSourceForm() {
  const url = sourceForm.value.url.trim()
  if (!url) {
    await alertDialog('请填写地址')
    return
  }
  try {
    if (editingId.value) {
      sources.value = await updatePluginSource(editingId.value, url, sourceForm.value.name)
    } else {
      sources.value = await addPluginSource(url, sourceForm.value.name)
    }
    sourceEditing.value = false
    await loadIndex(true)
  } catch (e: any) {
    await alertDialog(e?.message || String(e))
  }
}

/** 空源引导里的一步操作：填本机文件服务器的测试源 */
const TEST_SOURCE_URL = 'http://127.0.0.1:9000/packages.json'

async function quickAddSource() {
  try {
    sources.value = await addPluginSource(TEST_SOURCE_URL, '本机测试源')
    await loadIndex(true)
  } catch (e: any) {
    // 填不进去时退回手动编辑器，并把地址预填好，用户只改端口即可
    sourceForm.value = { name: '本机测试源', url: TEST_SOURCE_URL }
    editingId.value = ''
    sourceEditing.value = true
    await alertDialog(e?.message || String(e))
  }
}

/** 填入仓库 Release 的官方源（地址固定，发新版只换资产）。 */
async function quickAddOfficialSource() {
  try {
    sources.value = await addPluginSource(DEFAULT_PLUGIN_SOURCE, '官方源')
    await loadIndex(true)
  } catch (e: any) {
    sourceForm.value = { name: '官方源', url: DEFAULT_PLUGIN_SOURCE }
    editingId.value = ''
    sourceEditing.value = true
    await alertDialog(e?.message || String(e))
  }
}

async function testSource() {
  const url = sourceForm.value.url.trim()
  if (!url) return
  sourceTesting.value = true
  sourceTestMsg.value = ''
  try {
    sourceTestMsg.value = await testPluginSource(url)
    sourceTestOk.value = true
  } catch (e: any) {
    sourceTestMsg.value = e?.message || String(e)
    sourceTestOk.value = false
  } finally {
    sourceTesting.value = false
  }
}

async function importManifest() {
  const text = manifestPaste.value.trim()
  if (!text) return
  manifestMsg.value = ''
  try {
    sources.value = await importPluginManifest(text, manifestName.value)
    manifestOk.value = true
    manifestMsg.value = '导入成功，已设为当前源'
    manifestPaste.value = ''
    showManifestPaste.value = false
    await loadIndex(true)
  } catch (e: any) {
    manifestOk.value = false
    manifestMsg.value = e?.message || String(e)
  }
}

/**
 * 下载并安装。这是耗时操作（最大 37MB），
 * 用轮询进度而不是等 Promise，用户能看到百分比也能取消。
 */
async function install(id: string) {
  busy.value = id
  progress.value = { id, stage: 'downloading', percent: 0, received: 0, total: 0, message: '准备中…' }
  // 每 400ms 问一次进度
  progressTimer = window.setInterval(async () => {
    try {
      const p = await fetchInstallProgress()
      if (p && p.stage !== 'idle') progress.value = p
    } catch {
      /* ignore */
    }
  }, 400)
  try {
    await installPlugin(id, appVersion.value)
    await refreshPlugins()
    await loadIndex(true)
    // 装完会自动启动；如果装的是后端插件，「启用」同样要清掉手填的外部地址
    const justInstalled = plugins.value.find((p) => p.id === id)
    if (justInstalled?.required && justInstalled.phase === 'ready') clearManualApiForPlugin()
    // ★ 启动时 initBackend 可能已经"提前放弃"（插件没装/没启动），
    //   desktopBase 还是空串。这里不重新取一次，装完照样 Failed to fetch。
    await refreshDesktopBase()
    syncApiUrlFromRuntime()
    await store.boot()
    /*
     * 装的是 ffmpeg 插件时要让转码能力缓存立刻失效（2026-11-27）。
     * 否则播放页在装插件前探到的 available=false 会被 30 秒 TTL 沿用，
     * 用户装完回到播放页仍然看到"本端不支持转码"——明明已经装好了。
     */
    invalidateTranscodeProbe()
  } catch (e: any) {
    const msg = e?.message || String(e)
    // 取消不算错误
    if (!/取消/.test(msg)) await alertDialog(`安装失败：${msg}`)
  } finally {
    if (progressTimer) window.clearInterval(progressTimer)
    progressTimer = undefined
    progress.value = null
    busy.value = ''
  }
}

async function cancelDownload() {
  try {
    await cancelInstall()
  } catch {
    /* ignore */
  }
}

/** 离线导入：交给 Tauri 的原生文件选择器 */
async function pickAndImport() {
  try {
    const picked = await tauriPickFile()
    if (!picked) return
    busy.value = '__import__'
    const id = await importPluginZip(picked)
    await refreshPlugins()
    await loadIndex(true)
    const imported = plugins.value.find((p) => p.id === id)
    if (imported?.required && imported.phase === 'ready') clearManualApiForPlugin()
    await refreshDesktopBase()
    syncApiUrlFromRuntime()
    await store.boot()
    console.info('[plugin] imported', id)
  } catch (e: any) {
    await alertDialog(`导入失败：${e?.message || String(e)}`)
  } finally {
    busy.value = ''
  }
}

/** 用 Tauri 的对话框插件选文件；没装插件时退回手输 */
async function tauriPickFile(): Promise<string | null> {
  const w = window as unknown as {
    __TAURI_INTERNALS__?: { invoke?: (c: string, a?: unknown) => Promise<unknown> }
  }
  const invoke = w.__TAURI_INTERNALS__?.invoke
  if (!invoke) return null
  try {
    const r = (await invoke('plugin:dialog|open', {
      options: {
        multiple: false,
        title: '选择插件包（.zip）',
        filters: [{ name: '插件包', extensions: ['zip'] }],
      },
    })) as string | string[] | null
    if (!r) return null
    return Array.isArray(r) ? r[0] : r
  } catch {
    // 对话框插件不可用时让用户手填路径
    return prompt('输入插件包（.zip）的完整路径：')
  }
}

async function removePlugin(id: string) {
  if (!(await confirmDialog(`确定卸载「${id}」？只删除本机文件，不影响远端。`, { danger: true })))
    return
  busy.value = id
  try {
    await uninstallPlugin(id)
    await refreshPlugins()
    await loadIndex(true)
  } catch (e: any) {
    await alertDialog(e?.message || String(e))
  } finally {
    busy.value = ''
  }
}

async function startPlugin(p: PluginInfo) {
  busy.value = p.id
  try {
    /*
     * 「启动」=「启用」（2026-11-20）。
     *
     * Rust 的 state_of() 对运行中的插件恒返回 enabled=true，但那份标记只活在
     * 当前进程里：不写 enabled.json 的话，页面开关显示"开"、下次启动却不会
     * 自启，用户看到的就是"点了启动，重启又没了"。这里启动前先把开关落盘。
     */
    await setPluginEnabled(p.id, true)
    await callPluginStart(p.id)
    // 启用本机后端 = 用户要连本机：清掉之前手填的外部地址，否则仍连远端
    if (p.required) clearManualApiForPlugin()
    await refreshPlugins()
    // 启动时插件可能没起来（desktopBase 空），先取一次地址再重连
    await refreshDesktopBase()
    syncApiUrlFromRuntime()
    // 后端刚起来时站点表可能还是空的，重连一次
    await store.boot()
  } catch (e: any) {
    await alertDialog(e?.message || String(e))
  } finally {
    busy.value = ''
  }
}

async function stopPlugin(p: PluginInfo) {
  busy.value = p.id
  try {
    await callPluginStop(p.id)
    await refreshPlugins()
    // 停掉后 backend_base 变 null，refreshDesktopBase 会把陈旧端口清掉
    await refreshDesktopBase()
    syncApiUrlFromRuntime()
    await store.boot()
  } catch (e: any) {
    await alertDialog(e?.message || String(e))
  } finally {
    busy.value = ''
  }
}

/**
 * 切换"随应用启动"。
 *
 * 只改配置，同时把当前进程状态同步过去——用户点开关的直觉是"现在就要生效"，
 * 如果只存配置不改进程，会以为没反应。
 */
async function toggleEnabled(p: PluginInfo) {
  busy.value = p.id
  const next = !p.enabled
  try {
    await setPluginEnabled(p.id, next)
    if (next && p.phase !== 'ready' && p.installed) {
      await callPluginStart(p.id)
      // 开着开关就等于启用本机后端：清掉手填的外部地址（同 startPlugin）
      if (p.required) clearManualApiForPlugin()
    } else if (!next && p.phase === 'ready') {
      await callPluginStop(p.id)
    }
    await refreshPlugins()
    await refreshDesktopBase()
    syncApiUrlFromRuntime()
    await store.boot()
  } catch (e: any) {
    await alertDialog(e?.message || String(e))
  } finally {
    busy.value = ''
  }
}
</script>

<template>
      <div class="set-head">
        <slot name="title" />
        <span class="text-[11px] text-ink-3">
          按需下载 · 开关 = 是否随应用启动 · <span class="text-ink-2">JS</span> 跑 .js 源 ·
          <span class="text-ink-2">PY</span> 跑 .py 源
        </span>
        <span class="flex-1" />
        <button
          class="rounded-md bg-card px-2.5 py-1 text-[11px] hover:bg-card-hover"
          :disabled="indexLoading"
          @click="loadIndex()" data-testid="settings-plugin-refresh-index"
        >
          {{ indexLoading ? '检查中…' : '检查更新' }}
        </button>
        <button
          class="rounded-md bg-card px-2.5 py-1 text-[11px] hover:bg-card-hover"
          :disabled="busy === '__import__'"
          @click="pickAndImport()" data-testid="settings-plugin-import-local"
        >
          导入本地包
        </button>
      </div>

      <!-- 运行时状态不再单开一块（2026-11-27）：drpy / pyrt 就在下面的插件列表里，
           状态胶囊右侧直接标 JS / PY，用户看一行就知道谁跑哪种源。 -->

      <!-- 插件源管理 -->
      <div class="mb-2 rounded-lg bg-white/[0.04] px-3 py-2" data-plugin-source>
        <div class="mb-1.5 flex items-center gap-2">
          <span class="text-[11px] font-medium text-ink-2">插件源</span>
          <span class="text-[11px] text-ink-3">可添加多个，切换即生效</span>
          <span class="flex-1" />
          <button
            class="rounded-md bg-card px-2 py-0.5 text-[11px] hover:bg-card-hover"
            @click="openSourceEditor()"
          >
            添加
          </button>
          <button
            class="rounded-md bg-card px-2 py-0.5 text-[11px] hover:bg-card-hover"
            @click="showManifestPaste = !showManifestPaste"
          >
            粘贴 JSON
          </button>
        </div>
        <p class="mb-1 text-[11px] text-ink-3">
          加速与访问令牌同「网络与加速 → GitHub 加速」。可直接用官方源，也可添加自建 packages.json。
        </p>

        <div
          v-for="s in sources.items"
          :key="s.id"
          class="flex flex-wrap items-center gap-2 border-t border-line py-1 first:border-0"
        >
          <input
            type="radio"
            :checked="s.id === sources.current"
            class="h-3 w-3"
            @change="selectSource(s.id)"
          />
          <span class="w-16 shrink-0 truncate text-[11px]" :title="s.name">{{ s.name }}</span>
          <span class="min-w-0 flex-1 truncate font-mono text-[11px] text-ink-3" :title="s.url">
            {{ s.url }}
          </span>
          <span v-if="s.id === sources.current" class="text-[10px] text-accent">当前</span>
          <button
            class="rounded px-1.5 py-0.5 text-[11px] text-ink-3 hover:bg-card-hover hover:text-ink"
            @click="openSourceEditor(s)"
          >
            编辑
          </button>
          <button
            class="rounded px-1.5 py-0.5 text-[11px] text-ink-3 hover:bg-hot/20 hover:text-hot disabled:opacity-40"
            @click="deleteSource(s.id)"
          >
            删除
          </button>
        </div>

        <div
          v-if="sourceEditing"
          class="mt-2 flex flex-wrap items-center gap-2 border-t border-line pt-2"
        >
          <span class="w-16 shrink-0 text-[11px] text-ink-3">名称</span>
          <input
            v-model="sourceForm.name"
            class="w-28 rounded-md border border-line bg-field px-2 py-1 text-[11px] outline-none focus:border-accent"
            placeholder="可选"
          />
          <span class="shrink-0 text-[11px] text-ink-3">地址</span>
          <input
            v-model="sourceForm.url"
            class="min-w-[14rem] max-sm:min-w-[10rem] flex-1 rounded-md border border-line bg-field px-2 py-1 font-mono text-[11px] outline-none focus:border-accent"
            placeholder="http://127.0.0.1:8099/packages.json"
          />
          <button
            class="rounded-md bg-card px-2 py-1 text-[11px] hover:bg-card-hover disabled:opacity-40"
            :disabled="sourceTesting"
            @click="testSource()" data-testid="settings-plugin-source-test"
          >
            {{ sourceTesting ? '测试中…' : '测试' }}
          </button>
          <button
            class="rounded-md bg-accent px-2.5 py-1 text-[11px] text-on-accent"
            @click="saveSourceForm()" data-testid="settings-plugin-source-save"
          >
            保存
          </button>
          <button
            class="rounded-md bg-card px-2.5 py-1 text-[11px] hover:bg-card-hover"
            @click="sourceEditing = false"
          >
            取消
          </button>
          <div
            v-if="sourceTestMsg"
            class="w-full text-[11px]"
            :class="sourceTestOk ? 'text-ok' : 'text-hot'"
          >
            {{ sourceTestMsg }}
          </div>
        </div>

        <div v-if="showManifestPaste" class="mt-2 border-t border-line pt-2">
          <div class="mb-1 text-[11px] text-ink-3">
            直接粘贴 packages 清单内容。适用于没有服务器、或想手动固定一份清单的场景。
            注意：清单里的 url 要用绝对地址（本地清单没有服务器可拼相对路径）。
          </div>
          <textarea
            v-model="manifestPaste"
            rows="5"
            class="w-full rounded-md border border-line bg-field px-2 py-1 font-mono text-[11px] outline-none focus:border-accent"
            placeholder='{"schema_version":1,"packages":{...}}'
          />
          <div class="mt-1 flex flex-wrap items-center gap-2">
            <input
              v-model="manifestName"
              class="w-32 rounded-md border border-line bg-field px-2 py-1 text-[11px] outline-none focus:border-accent"
              placeholder="源名称（可选）"
            />
            <button
              class="rounded-md bg-accent px-2.5 py-1 text-[11px] text-on-accent"
              @click="importManifest()" data-testid="settings-plugin-manifest-import"
            >
              导入为插件源
            </button>
            <span
              v-if="manifestMsg"
              class="text-[11px]"
              :class="manifestOk ? 'text-ok' : 'text-hot'"
            >
              {{ manifestMsg }}
            </span>
          </div>
        </div>
      </div>

      <!--
        空源引导：这是首次使用最容易卡住的地方，所以给可点击的一步，
        而不是只说"点添加"。不预置任何源（最新 Release 可能还没发资产，
        预置一个空地址会报 404，看起来像应用坏了）。
      -->
      <div v-if="!sources.items.length" class="mb-2 rounded-lg border border-line bg-card px-3 py-2">
        <p class="text-[11px] font-medium text-ink-2">第一步：配置插件源</p>
        <p class="mt-1 text-[11px] leading-relaxed text-ink-3">
          插件源是一份 JSON 清单，列出可下载的插件（id、版本、下载地址、校验值）。
          应用本身不含任何插件，必须先从插件源拉到清单才能下载安装。
        </p>
        <p class="mt-1 text-[11px] leading-relaxed text-ink-3">
          官方源随 Release 发布；没有网络 / 没有服务器也能测，可自建源或粘贴 JSON 离线安装。
        </p>
        <div class="mt-1.5 flex flex-wrap items-center gap-2">
          <button
            class="rounded-md bg-accent px-2.5 py-1 text-[11px] font-medium text-on-accent hover:bg-accent-dim"
            @click="quickAddOfficialSource()" data-testid="settings-plugin-source-quick-official"
          >
            填入官方源
          </button>
          <button
            class="rounded-md bg-card px-2.5 py-1 text-[11px] hover:bg-card-hover"
            @click="quickAddSource()" data-testid="settings-plugin-source-quick-add"
          >
            填入本机测试源
          </button>
          <span class="font-mono text-[11px] text-ink-3">http://127.0.0.1:9000/packages.json</span>
          <span class="text-[11px] text-ink-3">或点「添加」填你自己的地址</span>
        </div>
        <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
          没有网络 / 没有服务器也能测：点「粘贴 JSON」把清单内容贴进来，
          再点「导入本地包」选 zip 安装。
        </p>
      </div>
      <p v-else-if="indexError" class="mb-2 text-[11px] text-hot">
        拉取插件列表失败：{{ indexError }}
      </p>

      <!-- 下载/安装进度 -->
      <div v-if="progress" class="mb-2 rounded-lg bg-card px-3 py-2">
        <div class="flex items-center gap-2 text-[11px]">
          <span class="text-ink-2">{{ progress.message }}</span>
          <span v-if="progress.total > 0" class="text-ink-3">
            {{ fmtSize(progress.received) }} / {{ fmtSize(progress.total) }}
          </span>
          <span class="flex-1" />
          <button class="text-ink-3 hover:text-ink" @click="cancelDownload()" data-testid="settings-plugin-download-cancel">取消</button>
        </div>
        <div class="mt-1.5 h-1 overflow-hidden rounded-full bg-card-hover">
          <div
            class="h-full bg-accent transition-all"
            :style="{ width: `${Math.max(2, Math.min(100, progress.percent))}%` }"
          />
        </div>
      </div>

      <!-- 未安装任何插件：区分「还没配源」和「源已就绪只等下载」两种处境 -->
      <div v-if="!plugins.length && !availablePlugins.length" class="text-[11px] text-ink-3">
        <template v-if="!sources.items.length">
          第二步：上方配好插件源后，这里会出现可下载的插件。
        </template>
        <template v-else-if="indexLoading">正在读取插件清单…</template>
        <template v-else-if="indexError">
          清单拉取失败，可用「导入本地包」离线安装。
        </template>
        <template v-else>
          第二步：点下方插件的「下载」按钮安装，装完会自动启动。
        </template>
      </div>

      <div
        v-for="p in sortedPlugins"
        :key="p.id"
        class="flex flex-wrap items-center gap-2 border-b border-line py-1.5 last:border-0"
      >
        <button
          class="relative h-4 w-7 shrink-0 rounded-full transition"
          :class="p.enabled ? 'bg-accent' : 'bg-card-hover'"
          :disabled="!p.installed || busy === p.id || !!progress || p.tool"
          :title="
            p.tool
              ? '工具型插件由依赖它的插件自动使用'
              : p.installed
                ? p.enabled
                  ? '随应用启动：开（点击关闭）'
                  : '随应用启动：关（点击开启）'
                : '未安装'
          "
          @click="toggleEnabled(p)"
        >
          <span
            class="absolute top-0.5 h-3 w-3 rounded-full bg-surface ring-1 ring-black/10 transition-all"
            :class="p.enabled ? 'left-3.5' : 'left-0.5'"
          />
        </button>

        <span class="w-20 shrink-0 text-xs">{{ pluginLabel(p) }}</span>
        <span
          v-if="p.tool"
          class="rounded-full bg-card px-2 py-0.5 text-[11px] text-ink-3"
          title="工具型插件：只提供文件，不作为进程运行"
        >
          已就绪
        </span>
        <span v-else class="rounded-full px-2 py-0.5 text-[11px]" :class="phaseClass(p.phase)">
          {{ phaseText(p.phase) }}
        </span>
        <!-- 运行时职责标识（2026-11-28 分层后）：drpy 跑 .js、pyrt 跑 .py，
             两个引擎各自直连，不再互相转发。以前这块信息在列表上方另开一段，
             现在贴在状态胶囊右侧，一行看完。 -->
        <span
          v-if="runtimeBadge(p.id)"
          class="rounded px-1.5 py-0.5 text-[10px] font-medium"
          :class="p.phase === 'ready' || p.tool ? 'bg-ok/15 text-ok' : 'bg-card text-ink-3'"
          :title="
            runtimeBadge(p.id) === 'JS'
              ? '执行 .js（drpy 方言）源'
              : '执行 .py 源'
          "
        >
          {{ runtimeBadge(p.id) }}
        </span>
        <span class="font-mono text-[11px] text-ink-3">
          {{ p.phase === 'ready' && p.port ? `127.0.0.1:${p.port}` : '—' }}
        </span>
        <span class="text-[11px] text-ink-3">v{{ p.version || '?' }}</span>
        <span
          v-if="updateFor(p.id)"
          class="rounded bg-accent/20 px-1.5 py-0.5 text-[10px] text-accent"
        >
          可升级 v{{ updateFor(p.id)!.version }}
        </span>
        <span v-if="p.error && p.installed" class="text-[11px] text-hot">{{ p.error }}</span>
        <span class="flex-1" />

        <button
          v-if="updateFor(p.id)"
          class="rounded-md bg-accent px-2.5 py-1 text-[11px] text-on-accent disabled:opacity-40"
          :disabled="!!progress"
          @click="install(p.id)" data-testid="settings-plugin-install"
        >
          升级 {{ fmtSize(updateFor(p.id)!.size) }}
        </button>
        <!-- 工具型插件（如 node 运行时）不跑进程，只提供文件，所以没有启停按钮 -->
        <template v-if="!p.tool">
          <button
            v-if="p.phase === 'ready'"
            class="set-btn"
            :disabled="busy === p.id || !!progress"
            @click="stopPlugin(p)" data-testid="settings-plugin-stop"
          >
            停止
          </button>
          <button
            v-else
            class="set-btn"
            :disabled="!p.installed || busy === p.id || !!progress"
            @click="startPlugin(p)" data-testid="settings-plugin-start"
          >
            {{ busy === p.id ? '启动中…' : '启动' }}
          </button>
        </template>
        <button
          class="rounded-md bg-card px-2 py-1 text-[11px] text-ink-3 hover:bg-hot/20 hover:text-hot disabled:opacity-40"
          :disabled="busy === p.id || !!progress"
          @click="removePlugin(p.id)"
        >
          卸载
        </button>
        <!-- 模块元数据（任务 #4）：单独一行、w-full 自然换行，不挤占窄屏的启停按钮。
             只展示清单里真实存在或 /health 真报了的字段；旧插件没有这些字段就不渲染。 -->
        <p
          v-if="p.compat_id || (p.capabilities && p.capabilities.length) || p.health"
          class="w-full pl-9 text-[10px] leading-relaxed text-ink-3 max-sm:pl-0"
        >
          <span v-if="p.plugin_api !== undefined" class="mr-2">API v{{ p.plugin_api }}</span>
          <span v-if="p.compat_id" class="mr-2">
            兼容 ID <span class="font-mono">{{ p.compat_id }}</span>
          </span>
          <span v-if="p.capabilities && p.capabilities.length" class="mr-2">
            能力 {{ p.capabilities.join(' / ') }}
          </span>
          <span
            v-if="p.health && p.health.version && p.health.version !== p.version"
            class="mr-2 text-warn"
          >
            运行时自报 v{{ p.health.version }}
          </span>
          <span v-if="p.health && p.health.compat_mismatch" class="text-warn">
            运行时兼容 ID 与清单不一致
          </span>
        </p>
      </div>

      <!-- 可下载 -->
      <div
        v-for="e in availablePlugins"
        :key="e.id"
        class="flex flex-wrap items-center gap-2 border-b border-line py-1.5 last:border-0"
      >
        <span class="h-4 w-7 shrink-0" />
        <span class="w-20 shrink-0 text-xs text-ink-2">{{ e.label }}</span>
        <span class="rounded-full bg-card px-2 py-0.5 text-[11px] text-ink-3">未安装</span>
        <span class="text-[11px] text-ink-3">v{{ e.version }}</span>
        <span class="text-[11px] text-ink-3">{{ fmtSize(e.size) }}</span>
        <span v-if="e.desc" class="text-[11px] text-ink-3">{{ e.desc }}</span>
        <span class="flex-1" />
        <button
          class="rounded-md bg-accent px-3 py-1 text-[11px] font-medium text-on-accent disabled:opacity-40"
          :disabled="!!progress"
          @click="install(e.id)"
        >
          下载 {{ fmtSize(e.size) }}
        </button>
      </div>

      <p class="mt-2 text-[11px] text-ink-3">
        后端插件关掉后，可改用上方「后端地址」连远端服务。
        插件源可改成自建镜像地址。
      </p>
      <p v-if="!danmuInstalled" class="mt-1 text-[11px] leading-relaxed text-ink-3">
        弹幕增强（danmu-api）是 AGPL 可选件，不随公开构建分发；未安装时自动用内置直连
        （爱奇艺 / 腾讯），播放不受影响。
      </p>

</template>
