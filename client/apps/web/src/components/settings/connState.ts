import { computed, reactive, ref } from 'vue'
import {
  apiBase,
  getLanSubnets,
  getServerScan,
  isDesktop,
  isLoopbackUrl,
  pluginBase,
  readManualApi,
  refreshDesktopBase,
  setRuntimeBase,
} from '@/api'
import { scanLanBackends, type LanHit } from '@/utils/lanScanWeb'
import { useAppStore } from '@/stores/app'
import { backendPlugin } from './pluginState'
import { loadCfgBackup } from './sourceState'

const desktop = isDesktop()

/**
 * 连接域共享状态（二期拆分）：后端地址 / 手填远端与插件托管切换 / Web 扫描弹框 /
 * 写操作令牌。conn 分区（ConnSection.vue）与本机插件区共用，状态不复制到多处。
 *
 * ★ store 延迟注入：本模块在 pinia 安装前就会被 import（挂载冒烟在 mountView
 *   里才装），所以 store 由 initConnState() 在组件挂载时注入。
 */
let _store: ReturnType<typeof useAppStore> | undefined
/** 惰性取 store（口径同 sourceState）：首次访问时 pinia 必已装好 */
function storeOf(): ReturnType<typeof useAppStore> {
  if (!_store) _store = useAppStore()
  return _store
}
/** ConnSection 挂载时调用（预热 store）；以下代码整体搬自 SettingsView.vue，不改行为 */
export function initConnState() {
  storeOf()
  // LAN 扫描弹框是模块级单例 + Teleport to body：离开设置页不会销毁，不复位就会
  // 再进来时自动重开（基线这些状态在父级 setup 里，卸载即销毁）。
  // 只关弹框：scanning / found / msg 是"正在跑的那次扫描"的真实进度，
  // 清掉会与后台请求脱节（startWebScan 靠 scanning 防重入）。
  webScan.open = false
}

// ======================================================================
// ---------------------------------------------------------------- 后端
/**
 * 桌面端的后端地址有两种来源，展示上必须区分开，否则用户会疑惑
 * "我明明装的是插件，为什么地址是空的 / 同源"：
 *   - 插件托管：地址由插件协商的端口决定（输入框显示实际值，可改）
 *   - 手填远端：用户显式保存过地址（scope=desktop）
 *
 * ★ 输入框**不能只读**（2026-11-20 修）。
 *   原来插件托管时设成 readonly 并隐藏「保存」，于是「关掉插件 → 扫描到局域网
 *   后端 → 点结果填入 → 没有保存按钮 → 重连仍用旧地址 → 无连接」整条路断掉。
 */
const manualApi = ref(readManualApi())
const apiUrl = ref(manualApi.value || apiBase() || '')
const apiPlaceholder = computed(() =>
  desktop && !manualApi.value ? '留空 = 由「影视后端」插件自动分配' : 'http://127.0.0.1:9979',
)
/** 桌面端没手填地址时是插件托管，改地址等于"改连远端"，需要明说 */
const apiManagedByPlugin = computed(() => desktop && !manualApi.value)
/** 保存/重连的结果提示（地址没变、不整页刷新时才有机会看到） */
const apiMsg = ref('')
const apiMsgOk = ref(true)
const apiBusy = ref(false)
/** 用户改过输入框但还没保存：此时不做自动同步，避免把正在敲的内容冲掉 */
const apiDirty = ref(false)
/** 把输入框同步成「当前真正在用的地址」：手填优先，否则插件协商值 */
function syncApiUrlFromRuntime() {
  manualApi.value = readManualApi()
  apiUrl.value = manualApi.value || apiBase() || ''
  apiDirty.value = false
}
/**
 * 后端插件启动/启用后调用：清掉手填的外部地址。
 *
 * 不清理的后果是"看着连本机、实际连远端"：resolveBase 里非回环手填地址的
 * 优先级高于插件地址，用户点了「启动」以为切回本机，请求却仍打到之前填的 NAS。
 */
function clearManualApiForPlugin() {
  if (!readManualApi()) return
  setRuntimeBase(null)
  manualApi.value = ''
}
/** 探一下目标后端的 /api/health（4s 超时），用于保存前拦掉死地址 */
async function probeBackendHealth(url: string): Promise<boolean> {
  const ctrl = new AbortController()
  const timer = window.setTimeout(() => ctrl.abort(), 4000)
  try {
    const r = await fetch(url.replace(/\/$/, '') + '/api/health', {
      signal: ctrl.signal,
      cache: 'no-store',
    })
    if (!r.ok) return false
    const j = (await r.json()) as { ok?: boolean }
    return j?.ok === true
  } catch {
    return false
  } finally {
    window.clearTimeout(timer)
  }
}
/**
 * 保存地址并重连 —— **保存与重连合成一个按钮**（2026-11-20）。
 *
 * 原来「保存」在输入框右边、重连按钮在下面一行，两者互不相干：用户填完
 * 地址直接点重连，用的仍是旧 base，报「无连接」。现在点这个按钮一定
 * 先把当前输入写进去，再连。
 *
 * 地址真的变了才整页刷新：后端级设置（policy/缓存配额等）是 onMounted 从
 * 上一个后端读的，不刷新会出现"显示 A、改的是 B"（见 switchToGateway）。
 * 地址没变就只重连，避免白白丢页面状态；死地址在刷新前先探活，免得用户
 * 连扫描结果都一起丢掉。
 */
async function saveAndReconnect() {
  apiMsg.value = ''
  const v = apiUrl.value.trim()
  const url = v && v !== '同源 /api' ? v : ''
  const unchanged = url === (manualApi.value || '')
  // 插件托管且没改：只重连，不把手填地址写进去（否则会变成"手连本机"）
  const keepPlugin = desktop && !manualApi.value && (!url || url === apiBase())
  if (!keepPlugin && !unchanged) {
    /*
     * 插件在跑时，回环地址会被插件协商的端口覆盖（resolveBase 的既有规则）。
     * 直接保存会让用户看到"地址换了、实际没换"，所以先说明并让他停插件。
     */
    if (desktop && url && isLoopbackUrl(url) && pluginBase() && pluginBase() !== url) {
      apiMsgOk.value = false
      apiMsg.value = `本机「影视后端」插件正在运行（${pluginBase()}），回环地址会被它接管；要连 ${url}，请先在「本机插件」里停止它`
      return
    }
    // 保存前先探活：死地址一旦刷新，用户刚扫描到的列表也一起没了
    if (url) {
      apiBusy.value = true
      try {
        if (!(await probeBackendHealth(url))) {
          apiMsgOk.value = false
          apiMsg.value = `连不上 ${url}：检查端口、防火墙，或确认那台机器上的 TV 后端已启动`
          return
        }
      } finally {
        apiBusy.value = false
      }
    }
    // 统一走 setRuntimeBase：它会顺带写 scope 标记，避免手填地址在
    // 桌面端/Web 端之间互相污染（实测被 30011 的残留劫持过）
    setRuntimeBase(url || null)
    manualApi.value = url
    apiDirty.value = false
    // 切后端必须整页刷新，让从旧后端读来的设置跟着换
    location.reload()
    return
  }
  // 地址没变：只重连（插件可能刚起来 / 刚重启过）
  apiBusy.value = true
  try {
    await refreshDesktopBase()
    await storeOf().boot()
    apiDirty.value = false
    // 插件托管时把输入框回填成实际地址（用户刚清空过也能看到在用哪个）
    if (desktop && !manualApi.value) syncApiUrlFromRuntime()
    apiMsgOk.value = storeOf().online
    apiMsg.value = storeOf().online ? '已连接' : storeOf().error || '未连接'
    /*
     * 备份状态跟着**当前连的后端**走（config.sites.json.bak 在各自数据目录）。
     * 没有整页刷新的重连也要重读一次，否则「可撤回」胶囊还是上一台后端的结论
     * （2026-12-07 用户报：两个客户端一个有点一个没有）。
     */
    void loadCfgBackup()
  } finally {
    apiBusy.value = false
  }
}
/** 恢复"由插件托管"：清掉手填地址，重启后重新问插件要端口 */
function usePluginBackend() {
  setRuntimeBase(null)
  manualApi.value = ''
  // 换后端要重读设置，整页刷新（理由同 saveAndReconnect）
  location.reload()
}
// ---------------------------------------------------------------- Web/PC 局域网扫描
//
// TV 的「局域网自动发现」走原生 LanScan（socket 探测）；Web / PC 没有那个
// 桥，这里用页面 fetch 探各 IP 的 /api/health（端口 30010 / 9979，与
// LanScan 的常扫端口对齐）。
//
// ★ PC 也做成**弹框**（2026-11-20 用户要求，对齐 TV 的连接弹层）：
//   原来的结果胶囊直接铺在设置页里，扫描期间用户滚走了就再也看不见结果；
//   弹框里"扫描 → 选中 → 保存并重连"是一条完整的动作链，不会和页面其它
//   控件互相挤。
const webScan = reactive({
  open: false,
  scanning: false,
  found: [] as LanHit[],
  msg: '',
  /** 弹框里的地址输入框（默认带出当前地址） */
  api: '',
})
/** 打开 PC/Web 扫描弹框：带出当前地址并立即开扫 */
function openWebScanDialog() {
  webScan.open = true
  webScan.found = []
  /*
   * ★ 关掉再打开时扫描可能还在跑（fetch 循环不随弹框关闭取消）：
   *   `startWebScan` 会因 `scanning` 直接 return，把 msg 清空的话
   *   弹框就成了"空白且没反应"。这里把进度补回去。
   */
  webScan.msg = webScan.scanning ? '正在扫描局域网（约 5–20 秒）…' : ''
  webScan.api = apiUrl.value || ''
  void startWebScan()
}
function closeWebScanDialog() {
  webScan.open = false
}
async function startWebScan() {
  if (webScan.scanning) return
  webScan.scanning = true
  webScan.found = []
  webScan.msg = '正在扫描局域网（约 5–20 秒）…'
  try {
    /*
     * 先问后端它自己看到的网段（`/api/net/lan`）。
     * 桌面端页面是 tauri.localhost、保存的地址常是回环，页面推不出真实网段；
     * 没有这一步，家里是 192.168.31.x / 10.x 的用户扫描永远零结果。
     */
    const extra = await getLanSubnets()
    // 服务端代扫优先（本机插件/新后端才有 /api/net/scan；老后端 404 自动退回浏览器扫）
    const serverHits = await getServerScan()
    const r = await scanLanBackends(extra, serverHits)
    if (r.httpsBlocked) {
      webScan.msg = '当前是 https 页面，浏览器会拦掉所有 http 探测；请用 http 地址打开后再扫'
    } else if (r.hits.length) {
      webScan.found = r.hits
      webScan.msg = `找到 ${r.hits.length} 个后端，点一下填入地址，再点「保存并重连」`
    } else {
      const where = r.subnets.length ? r.subnets.map((s) => s + '.x').join(' / ') : '常见网段'
      webScan.msg = `在 ${where} 没找到。可以手填 http://<IP>:30010`
    }
  } catch (e) {
    webScan.msg = '扫描失败：' + (e instanceof Error ? e.message : String(e))
  } finally {
    webScan.scanning = false
  }
}
/** 点扫描结果：只填弹框里的地址（不直接保存，避免误连） */
function pickWebFound(f: LanHit) {
  webScan.api = f.url
  webScan.msg = '已选中 ' + f.url + '，点下方「保存并重连」'
}
/**
 * 弹框里保存：把选中地址带到输入框并走统一的保存+重连。
 *
 * ★ 空地址/本机地址不能静默收场（2026-12-07 用户报障「点了没反应」）：
 *   扫描没结果时输入框里还是**当前本机后端**，直接走 saveAndReconnect 会命中
 *   `keepPlugin` 分支 → 只重连本机、弹框关掉，看起来就是"点了没发生任何事"。
 *   这里先拦下来，把"要选/要填哪台"说出来。
 */
async function saveWebScan() {
  const addr = webScan.api.trim()
  if (!addr) {
    webScan.msg = '还没填地址：点上面的扫描结果，或手填 http://<IP>:30010'
    return
  }
  if (isLoopbackUrl(addr) && !webScan.found.length) {
    webScan.msg = '这还是本机地址。要连 NAS / 电视盒子请填 http://<IP>:30010'
    return
  }
  apiUrl.value = addr
  await saveAndReconnect()
  // 地址变了会整页刷新（弹框自然消失）；没变时才走到这里
  if (apiMsg.value && apiMsgOk.value) webScan.open = false
  else if (apiMsg.value) webScan.msg = apiMsg.value
}
/**
 * 写操作令牌（后端 policy.json 里设了 authToken 才需要）。
 *
 * 存在本设备 localStorage，**不进备份也不跨端同步**——它是凭据，跟着
 * WebDAV 同步等于把钥匙放进备份文件里。
 */
const authToken = ref(localStorage.getItem('meow.authToken') || '')
const authSaved = ref(false)
let authSavedTimer: number | undefined
function saveAuthToken() {
  const v = authToken.value.trim()
  if (v) localStorage.setItem('meow.authToken', v)
  else localStorage.removeItem('meow.authToken')
  authSaved.value = true
  clearTimeout(authSavedTimer)
  authSavedTimer = window.setTimeout(() => (authSaved.value = false), 2000)
}
/** 顶栏「未连接」时到底在等什么：插件没装 / 被停 / 在启动 / 手填地址无响应 */
const offlineHint = computed(() => {
  if (!desktop) return '请填写后端地址'
  if (manualApi.value) return `手填地址无响应 · ${manualApi.value}`
  const p = backendPlugin.value
  if (!p || !p.installed) return '未安装「影视后端」插件'
  if (p.phase === 'stopped') return '本机后端已停止'
  if (p.phase === 'failed') return '本机后端启动失败'
  return '等待插件启动'
})

export {
  manualApi,
  apiUrl,
  apiPlaceholder,
  apiManagedByPlugin,
  apiMsg,
  apiMsgOk,
  apiBusy,
  apiDirty,
  syncApiUrlFromRuntime,
  clearManualApiForPlugin,
  probeBackendHealth,
  saveAndReconnect,
  usePluginBackend,
  webScan,
  openWebScanDialog,
  closeWebScanDialog,
  startWebScan,
  pickWebFound,
  saveWebScan,
  authToken,
  authSaved,
  saveAuthToken,
  offlineHint,
}
