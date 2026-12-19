<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { fetchNetdiskCookieStatus, netdiskScanLoginClose, netdiskScanLoginCookies, netdiskScanLoginOpen, saveNetdiskCookie, isDesktop } from '@/api'

const desktop = isDesktop()
onMounted(() => {
  // 网盘 Cookie 状态（老后端没有端点时静默失败）
  void loadNetdiskStatus()
})

/**
 * 网盘 Cookie（2026-12-14）。
 *
 * Guard 系网盘源（AiNew*Guard）从 Android SharedPreferences 读
 * `Wex_quark_cookie` / `Wex_ucpan_cookie` / `Wex_pan115_cookie`，原本只有
 * 原版 App 的「配置中心」能写。现在由后端落盘 `data/netdisk-cookie.json`
 * + 注入 spider 上下文。
 *
 * GET 只回「配没配」（不回明文）；输入框留空提交 = 清除。
 */
interface NetdiskProvider {
  id: 'quark' | 'uc' | '115'
  label: string
  placeholder: string
}

const PROVIDERS: NetdiskProvider[] = [
  // 登录态判据与 Tauri 侧 netdisk_ready_cookies 一致：夸克/UC 看 __puus，
  // 115 要 UID + CID + SEID 三者齐全。
  { id: 'quark', label: '夸克', placeholder: '粘贴夸克 Cookie（需含 __puus）' },
  { id: 'uc', label: 'UC', placeholder: '粘贴 UC Cookie（需含 __puus）' },
  { id: '115', label: '115', placeholder: '粘贴 115 Cookie（需含 UID / CID / SEID）' },
]

const netdiskStatus = ref<Record<string, boolean>>({})
const netdiskInputs = ref<Record<string, string>>({ quark: '', uc: '', '115': '' })
const netdiskSaving = ref('')
const netdiskMsg = ref('')

async function loadNetdiskStatus() {
  try {
    netdiskStatus.value = (await fetchNetdiskCookieStatus()) as Record<string, boolean>
  } catch {
    /* 老后端没有这个端点：静默，不影响其它设置 */
  }
}

function providerLabel(provider: string): string {
  return PROVIDERS.find((p) => p.id === provider)?.label || provider
}

async function saveNetdisk(provider: NetdiskProvider['id']) {
  netdiskSaving.value = provider
  netdiskMsg.value = ''
  try {
    const cookie = (netdiskInputs.value[provider] || '').trim()
    const r = await saveNetdiskCookie(provider, cookie)
    netdiskStatus.value = { ...netdiskStatus.value, [provider]: r.configured }
    netdiskInputs.value[provider] = ''
    netdiskMsg.value =
      providerLabel(provider) +
      (r.configured ? ' Cookie 已保存，网盘源可直接用了' : ' Cookie 已清除')
  } catch (e: any) {
    netdiskMsg.value = e?.message || String(e)
  } finally {
    netdiskSaving.value = ''
  }
}

const netdiskScanning = ref('')

/**
 * 扫码登录（仅桌面端）：打开内嵌 WebView 登录窗，用户扫码后轮询 cookie，
 * 拿到登录态自动保存并关窗。最多等 5 分钟。
 */
async function scanNetdisk(provider: NetdiskProvider['id']) {
  if (!desktop) return
  const label = providerLabel(provider)
  netdiskScanning.value = provider
  netdiskMsg.value = ''
  try {
    await netdiskScanLoginOpen(provider)
    netdiskMsg.value = provider === '115'
      ? '请在弹出的窗口里点右上角「登录」，再用 115 App 扫码…'
      : `请在弹出的窗口里扫码登录${label}…`
    const deadline = Date.now() + 5 * 60_000
    while (Date.now() < deadline) {
      await new Promise((r) => window.setTimeout(r, 1500))
      let st
      try {
        st = await netdiskScanLoginCookies(provider)
      } catch {
        netdiskMsg.value = '登录窗口已关闭'
        break
      }
      if (st.ready && st.cookie) {
        await saveNetdiskCookie(provider, st.cookie)
        netdiskStatus.value = { ...netdiskStatus.value, [provider]: true }
        netdiskMsg.value = `${label} 扫码登录成功`
        await netdiskScanLoginClose(provider)
        break
      }
    }
  } catch (e: any) {
    netdiskMsg.value = e?.message || String(e)
  } finally {
    netdiskScanning.value = ''
  }
}
</script>

<template>
      <div class="set-head">
        <slot name="title" />
        <span class="set-hint">夸克 / UC / 115 Cookie · Guard 网盘源用</span>
      </div>
      <p class="text-[11px] leading-relaxed text-ink-3">
        AiNew*Guard 这类网盘源要登录后才能出片。在浏览器登录对应网盘，复制整段 Cookie
        粘贴到这里即可；只保存在本机（data/netdisk-cookie.json），不上传。
      </p>
      <p
        class="mt-1.5 rounded-md bg-field px-2.5 py-2 text-[length:var(--fs-mini)] leading-relaxed text-ink-2"
      >
        容量提醒：网盘源播放前会先把片源转存到你的网盘，需要 ≥ 文件大小的空闲容量
        （夸克免费账号约 10 GB，播完自动删）。13 GB 这类超大盘会提示「空间不足」，
        不是登录失效——清空间、换线路或换更大容量的账号。
      </p>

      <div
        v-for="(p, idx) in PROVIDERS" :key="p.id"
        :class="idx === 0 ? 'mt-2.5' : 'mt-2'"
        class="flex flex-wrap items-center gap-2"
      >
        <span class="w-14 shrink-0 text-xs text-ink-3">{{ p.label }}</span>
        <span
          class="shrink-0 rounded px-1.5 py-0.5 text-[10px]"
          :class="netdiskStatus[p.id] ? 'bg-ok/15 text-ok' : 'bg-field text-ink-3'"
        >{{ netdiskStatus[p.id] ? '已配置' : '未配置' }}</span>
        <input
          v-model="netdiskInputs[p.id]" :data-testid="`settings-netdisk-cookie-${p.id}`"
          type="password"
          :placeholder="p.placeholder"
          class="min-w-[16rem] max-sm:min-w-[10rem] flex-1 rounded-md border border-line bg-field px-2.5 py-1.5 font-mono text-xs text-ink outline-none transition placeholder:text-ink-3 focus:border-accent"
        />
        <button
          v-if="desktop"
          class="set-btn set-btn--ghost shrink-0"
          :disabled="!!netdiskSaving || !!netdiskScanning"
          @click="scanNetdisk(p.id)" :data-testid="`settings-netdisk-scan-${p.id}`"
        >{{ netdiskScanning === p.id ? '等待扫码…' : '扫码登录' }}</button>
        <button
          class="set-btn set-btn--primary shrink-0"
          :disabled="!!netdiskSaving"
          @click="saveNetdisk(p.id)" :data-testid="`settings-netdisk-save-${p.id}`"
        >{{ netdiskSaving === p.id ? '保存中…' : '保存' }}</button>
      </div>

      <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
        桌面端点「扫码登录」会弹登录窗，扫码后自动保存；也可以手动复制：
        浏览器登录 pan.quark.cn / drive.uc.cn / 115.com → F12 → Network → 任一请求 → 复制整个 Cookie 头。
        115 网页登录需要 115 手机 App 扫码，登录成功后 Cookie 里会有 UID / CID / SEID。
        输入框留空再保存 = 清除该网盘 Cookie。
      </p>
      <p v-if="netdiskMsg" class="mt-1 text-[11px] text-ink-2">{{ netdiskMsg }}</p>
</template>
