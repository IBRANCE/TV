<script setup lang="ts">
/**
 * 隐私源对话框：设置/修改密码、解锁/锁定、查看与取消隐私标记。
 *
 * <p>为什么放在这里而不是站点明细里：密码入口必须是“随时可达”的，
 * 而站点明细在锁定时看不到那些源；解锁动作本身不能依赖它们先出现。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  changePrivacyPassword,
  getPrivacyStatus,
  lockPrivacy,
  setSitePrivacy,
  setupPrivacy,
  unlockPrivacy,
  type PrivacyStatus,
} from '@/api/privacy'
import type { Site } from '@/api/types'

const props = defineProps<{ open: boolean; sites: Site[] }>()
const emit = defineEmits<{ (e: 'close'): void; (e: 'changed'): void }>()

const status = ref<PrivacyStatus>({ configured: false, locked: false, count: 0 })
const busy = ref(false)
const error = ref('')
const msg = ref('')
const pwd = ref('')
const pwd2 = ref('')
const oldPwd = ref('')
const newPwd = ref('')
const showChange = ref(false)

/** 已解锁时 store.sites 里带 privacy 标记的源（后端锁着时根本不会下发） */
const privateSites = computed(() => props.sites.filter((s) => s.privacy === true))
function formatDuration(ms: number): string {
  const min = Math.max(1, Math.ceil(ms / 60000))
  return min >= 60 ? `${Math.floor(min / 60)} 小时${min % 60 ? ` ${min % 60} 分钟` : ''}` : `${min} 分钟`
}
/** 后端没带 ttlMs（老版本）时才退回旧值；正常路径文案随后端 TTL 走。 */
const ttlText = computed(() => formatDuration(status.value.ttlMs || 15 * 60 * 1000))
const remainText = computed(() => formatDuration(status.value.remainingMs || 0))

function errText(e: unknown): string {
  return String((e as { message?: unknown })?.message ?? e ?? '操作失败')
}

async function load() {
  error.value = ''
  msg.value = ''
  try {
    status.value = await getPrivacyStatus()
  } catch (e) {
    error.value = errText(e)
  }
}

watch(
  () => props.open,
  (open) => {
    if (!open) return
    pwd.value = ''
    pwd2.value = ''
    oldPwd.value = ''
    newPwd.value = ''
    showChange.value = false
    void load()
  },
  // 组件首次挂载时 open 可能已经是 true（测试 / 深链直达），也要拉状态。
  { immediate: true },
)

/** 所有动作的共同壳：统一 busy / 错误 / 成功提示，成功后刷新父级站点表。 */
async function run(fn: () => Promise<{ status?: PrivacyStatus }>, okText: string): Promise<boolean> {
  busy.value = true
  error.value = ''
  msg.value = ''
  try {
    const r = await fn()
    if (r.status) status.value = r.status
    msg.value = okText
    emit('changed')
    return true
  } catch (e) {
    error.value = errText(e)
    return false
  } finally {
    busy.value = false
  }
}

async function doSetup() {
  if (pwd.value.length < 4) {
    error.value = '密码至少 4 位'
    return
  }
  if (pwd.value !== pwd2.value) {
    error.value = '两次输入的密码不一致'
    return
  }
  const ok = await run(() => setupPrivacy(pwd.value), '隐私密码已设置，到「站点明细」给源点「设为隐私」')
  if (ok) {
    pwd.value = ''
    pwd2.value = ''
  }
}

async function doUnlock() {
  if (!pwd.value) {
    error.value = '请输入密码'
    return
  }
  const ok = await run(() => unlockPrivacy(pwd.value), '已解锁：隐私源已回到站点列表')
  if (ok) pwd.value = ''
}

async function doLock() {
  await run(() => lockPrivacy(), '已锁定：隐私源已从列表与搜索中隐藏')
}

async function doChange() {
  if (oldPwd.value.length < 1) {
    error.value = '请输入原密码'
    return
  }
  if (newPwd.value.length < 4) {
    error.value = '新密码至少 4 位'
    return
  }
  const ok = await run(() => changePrivacyPassword(oldPwd.value, newPwd.value), '密码已修改')
  if (ok) {
    oldPwd.value = ''
    newPwd.value = ''
    showChange.value = false
  }
}

async function removeSite(s: Site) {
  await run(() => setSitePrivacy(s.key, false), `已取消「${s.name}」的隐私标记`)
}

function close() {
  if (busy.value) return
  emit('close')
}

function onKey(e: KeyboardEvent) {
  if (!props.open) return
  if (e.key === 'Escape') close()
}
onMounted(() => window.addEventListener('keydown', onKey, true))
onBeforeUnmount(() => window.removeEventListener('keydown', onKey, true))
</script>

<template>
  <Teleport to="body">
    <div
      v-if="open"
      class="fixed inset-0 z-[130] flex items-center justify-center bg-black/70 p-6"
      @click.self="close"
    >
      <div
        class="flex max-h-full w-full max-w-md flex-col overflow-hidden rounded-xl border border-line bg-base"
        role="dialog"
        aria-modal="true"
        style="box-shadow: 0 24px 60px -12px rgba(0, 0, 0, 0.75)"
      >
        <div class="set-head shrink-0 px-4 pt-3">
          <h2 class="set-title">隐私源</h2>
          <span class="set-hint">
            {{
              !status.configured
                ? '未启用'
                : status.locked
                  ? `已锁定 · ${status.count} 个源已隐藏`
                  : `已解锁 · ${status.count} 个隐私源`
            }}
          </span>
          <span class="flex-1" />
          <button
            class="rounded-md bg-card px-2.5 py-1 text-[11px] hover:bg-card-hover disabled:opacity-40"
            :disabled="busy"
            @click="close"
          >
            关闭
          </button>
        </div>

        <div class="min-h-0 flex-1 overflow-y-auto px-4 pb-4">
          <p class="mt-1 text-[11px] leading-relaxed text-ink-3">
            隐私源默认不出现在站点下拉、聚合搜索、站点明细与观看历史里；锁定时后端对所有接口都当作
            “站点不存在”。解锁 {{ ttlText }}后自动回到锁定，重启后端也会重新锁定。
          </p>

          <p v-if="error" class="mt-2 rounded-md bg-hot/15 px-2.5 py-1.5 text-[11px] text-hot">
            {{ error }}
          </p>
          <p v-else-if="msg" class="mt-2 rounded-md bg-ok/15 px-2.5 py-1.5 text-[11px] text-ok">
            {{ msg }}
          </p>

          <!-- 未启用：先设密码。设完立刻处于解锁态，用户可以直接去勾源。 -->
          <template v-if="!status.configured">
            <div class="mt-3 flex flex-col gap-2">
              <input
                v-model="pwd"
                type="password"
                autocomplete="new-password"
                placeholder="设置隐私密码（至少 4 位）"
                class="w-full rounded-md border border-line bg-field px-2.5 py-1.5 text-xs text-ink outline-none transition focus:border-accent"
                @keyup.enter="doSetup"
              />
              <input
                v-model="pwd2"
                type="password"
                autocomplete="new-password"
                placeholder="再输一次"
                class="w-full rounded-md border border-line bg-field px-2.5 py-1.5 text-xs text-ink outline-none transition focus:border-accent"
                @keyup.enter="doSetup"
              />
              <button
                class="mt-1 w-full rounded-md bg-accent px-3 py-2 text-sm font-medium text-on-accent transition hover:bg-accent-dim disabled:opacity-40"
                :disabled="busy"
                @click="doSetup"
              >
                {{ busy ? '设置中…' : '设置密码并启用' }}
              </button>
            </div>
            <p class="mt-2 text-[11px] leading-relaxed text-ink-3">
              密码只保存摘要（含随机盐的 PBKDF2），忘记后无法找回；只能在数据目录里删除
              <code class="rounded bg-field px-1">privacy.json</code>
              并重启后端来重置（站点与配置不受影响）。
            </p>
          </template>

          <!-- 已锁定：输密码解锁 -->
          <template v-else-if="status.locked">
            <div class="mt-3 flex flex-col gap-2">
              <input
                v-model="pwd"
                type="password"
                autocomplete="current-password"
                placeholder="输入隐私密码"
                class="w-full rounded-md border border-line bg-field px-2.5 py-1.5 text-xs text-ink outline-none transition focus:border-accent"
                @keyup.enter="doUnlock"
              />
              <button
                class="mt-1 w-full rounded-md bg-accent px-3 py-2 text-sm font-medium text-on-accent transition hover:bg-accent-dim disabled:opacity-40"
                :disabled="busy"
                @click="doUnlock"
              >
                {{ busy ? '验证中…' : '解锁' }}
              </button>
            </div>
            <p class="mt-2 text-[11px] leading-relaxed text-ink-3">
              连错 5 次会暂停 30 秒。忘记密码只能删除数据目录里的
              <code class="rounded bg-field px-1">privacy.json</code> 并重启后端重置。
            </p>
          </template>

          <!-- 已解锁：列出隐私源 / 锁定 / 改密码 -->
          <template v-else>
            <div class="mt-3 flex flex-wrap items-center gap-2">
              <span class="text-xs text-ink-2">
                {{ privateSites.length }} 个隐私源当前可见
                <span class="text-ink-3">（{{ remainText }}后自动锁定）</span>
              </span>
              <span class="flex-1" />
              <button
                class="rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover disabled:opacity-40"
                :disabled="busy"
                @click="doLock"
              >
                立即锁定
              </button>
            </div>

            <ul class="mt-2 divide-y divide-line rounded-md bg-field/60 px-2.5">
              <li
                v-for="s in privateSites"
                :key="s.key"
                class="flex items-center gap-2 py-1.5 text-xs"
              >
                <svg
                  class="h-3.5 w-3.5 shrink-0 text-warn"
                  viewBox="0 0 24 24"
                  fill="none"
                  stroke="currentColor"
                  stroke-width="2"
                >
                  <rect x="4" y="10" width="16" height="11" rx="2" />
                  <path d="M8 10V7a4 4 0 0 1 8 0v3" />
                </svg>
                <span class="min-w-0 flex-1 truncate text-ink">{{ s.name }}</span>
                <code class="max-w-[8rem] truncate text-[10px] text-ink-3" :title="s.key">{{ s.key }}</code>
                <button
                  class="shrink-0 rounded px-2 py-0.5 text-[11px] text-ink-3 transition hover:bg-hot/15 hover:text-hot disabled:opacity-40"
                  :disabled="busy"
                  @click="removeSite(s)"
                >
                  取消隐私
                </button>
              </li>
              <li v-if="!privateSites.length" class="py-3 text-center text-[11px] text-ink-3">
                还没有隐私源：到「站点明细」里给任意源点「设为隐私」
              </li>
            </ul>

            <button
              class="mt-3 text-[11px] text-accent transition hover:underline"
              @click="showChange = !showChange"
            >
              {{ showChange ? '收起修改密码' : '修改密码' }}
            </button>
            <div v-if="showChange" class="mt-1.5 flex flex-col gap-2">
              <input
                v-model="oldPwd"
                type="password"
                autocomplete="current-password"
                placeholder="原密码"
                class="w-full rounded-md border border-line bg-field px-2.5 py-1.5 text-xs text-ink outline-none transition focus:border-accent"
              />
              <input
                v-model="newPwd"
                type="password"
                autocomplete="new-password"
                placeholder="新密码（至少 4 位）"
                class="w-full rounded-md border border-line bg-field px-2.5 py-1.5 text-xs text-ink outline-none transition focus:border-accent"
                @keyup.enter="doChange"
              />
              <button
                class="rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover disabled:opacity-40"
                :disabled="busy"
                @click="doChange"
              >
                {{ busy ? '保存中…' : '保存新密码' }}
              </button>
            </div>
          </template>
        </div>
      </div>
    </div>
  </Teleport>
</template>
