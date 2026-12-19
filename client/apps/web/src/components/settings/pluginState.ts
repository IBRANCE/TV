import { computed, ref } from 'vue'
import { bootInfo, isDesktop } from '@/api'
import type { PluginInfo } from '@/api'

/** 插件域共享状态：连接区（backendPlugin/offlineHint）与本机插件区共用（任务 #3 搬出）。 */
/**
 * 应用版本号。maintTiles（更上面）会读它，所以必须在这里先声明。
 *
 * 桌面端用 Rust 的 boot_info.app_version（唯一权威来源），
 * Web 端没有 boot_info，退到构建期注入的 __APP_VERSION__。
 * 两者是不同版本线，绝不能拿 __APP_VERSION__ 做插件 min_app_version 校验。
 */
// ★ 懒守卫而非直接读：模块导入期早于 setup，vitest 的 stubGlobal(__APP_VERSION__)
// 还没执行；真实构建里 vite define 会把判断折叠成常量，行为不变（任务 #3）。
const appVersion = ref<string>(typeof __APP_VERSION__ === 'undefined' ? '' : __APP_VERSION__)
/** 本机平台身份（插件清单的 `platform` 过滤用）；refreshPlugins 从 boot_info 对齐 */
const localPlatform = ref('linux-x64')

const plugins = ref<PluginInfo[]>([])

/**
 * 本机后端插件（manifest 里 required=true 的那个）。
 *
 * 没有它就无法区分「没装插件」「装了但用户停了」「正在启动」三种状态，
 * 顶栏只能一律显示"等待插件启动"——用户关掉后端后仍以为在等它启动。
 */
const backendPlugin = computed(() => plugins.value.find((p) => p.required))

/**
 * 刷新插件状态（首刷 + 每 3s 轮询）。
 *
 * ★ 为什么合并成一次 IPC：`listPlugins()` 和 `bootInfo()` 内部**都**调
 *   `boot_info` 命令（前者只是取 `info.plugins`）。两次往返拿同一份数据，
 *   3 秒一次纯浪费。
 *
 * ★ 为什么版本号只取一次：`boot_info.app_version` 是 `env!("CARGO_PKG_VERSION")`
 *   —— **编译期常量**，运行期永不变化。原来每次轮询都赋值一遍，没有意义。
 */
let versionFromNative = false
async function refreshPlugins() {
  if (!isDesktop()) return
  try {
    const info = await bootInfo()
    plugins.value = info?.plugins || []
    if (!versionFromNative && info?.app_version) {
      appVersion.value = info.app_version
      versionFromNative = true
    }
    if (info?.platform) localPlatform.value = info.platform
  } catch {
    /* 插件接口不可用时不打扰用户 */
  }
}

export { plugins, backendPlugin, refreshPlugins, appVersion, localPlatform }
