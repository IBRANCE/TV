<script setup lang="ts">
/**
 * 「源配置历史」：把三种"回到旧配置"收进一个面板（2026-12-04）。
 *
 *  1. 导入历史 —— 我用过哪些配置地址（可读回/切回）；
 *  2. 多仓 —— 当前索引里有哪些仓、当前是哪个、切到别的；
 *  3. 上一次配置 —— 最近一次导入前自动留的整份备份，可撤回。
 *
 * 之前这三件事分在三个地方（历史图标 / 内联备份条 / 内联仓列表），
 * 用户改坏配置时不知道该点哪个。现在统一成一个入口、三个页签，
 * 页签标题直接回答"我要找的是哪一种"。
 *
 * 硬约定沿用原 SourceHistoryDialog：Teleport to body（躲 sticky 顶栏）、
 * 打开后焦点落到第一个可操作项。
 */
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { ConfigBackupInfo, ConfigHistoryEntry, DepotEntry } from '@/api'

type SourcePanelTab = 'history' | 'depot' | 'backup'

const props = defineProps<{
  open: boolean
  tab: SourcePanelTab
  history: ConfigHistoryEntry[]
  /** 地址框当前值：同一条打「已填」标记 */
  currentUrl?: string
  backup: ConfigBackupInfo
  depot: {
    index: string
    active: string
    entries: Array<DepotEntry & { current?: boolean }>
    probedAt: number
    stale: boolean
  }
  historyBusy?: boolean
  /** 正在删除的那条 url（按钮禁用/文案用） */
  historyRemoving?: string
  depotBusy?: boolean
  restoreBusy?: boolean
}>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'update:tab', tab: SourcePanelTab): void
  (e: 'pick', url: string): void
  (e: 'remove-history', url: string): void
  (e: 'switch-repo', entry: DepotEntry): void
  (e: 'probe'): void
  (e: 'restore-backup'): void
  (e: 'discard-backup'): void
}>()

const closeBtn = ref<HTMLElement>()
const firstItem = ref<HTMLElement>()
const tabBar = ref<HTMLElement>()

function setFirst(el: unknown): void {
  if (el instanceof HTMLElement) firstItem.value = el
}

function focusEl(el: HTMLElement | undefined | null, _pin = true): void {
  el?.focus()
}

function when(at?: number): string {
  if (!at) return ''
  const d = new Date(at)
  const p = (n: number) => String(n).padStart(2, '0')
  const sameYear = d.getFullYear() === new Date().getFullYear()
  return `${sameYear ? '' : d.getFullYear() + '-'}${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(
    d.getHours(),
  )}:${p(d.getMinutes())}`
}

function shortUrl(u: string): string {
  if (!u) return ''
  if (u.length <= 64) return u
  return `${u.slice(0, 34)}…${u.slice(-24)}`
}

function onKey(e: KeyboardEvent) {
  if (!props.open) return
  if (e.key === 'Escape' || e.key === 'Backspace') {
    e.preventDefault()
    e.stopPropagation()
    emit('close')
  }
}

watch(
  () => [props.open, props.tab] as const,
  async ([open]) => {
    if (!open) return
    firstItem.value = undefined
    await nextTick()
    // 当前页签第一项 → 没有就落第一个页签按钮 → 再没有就落关闭
    focusEl(firstItem.value || tabBar.value?.querySelector<HTMLElement>('button') || closeBtn.value)
  },
)

onMounted(() => window.addEventListener('keydown', onKey, true))
onBeforeUnmount(() => window.removeEventListener('keydown', onKey, true))
</script>

<template>
  <Teleport to="body">
    <div
      v-if="open"
      class="fixed inset-0 z-[130] flex items-center justify-center bg-black/70 p-4 sm:p-6"
      @click.self="emit('close')"
    >
      <div
        class="glass-dialog flex max-h-full w-full max-w-lg flex-col overflow-hidden rounded-xl border border-line-hover"
        style="box-shadow: 0 24px 60px -12px rgba(0, 0, 0, 0.75)"
        role="dialog"
        aria-modal="true"
        aria-label="源配置历史"
      >
        <div class="flex shrink-0 items-center gap-3 border-b border-line px-4 py-3">
          <div class="min-w-0 flex-1">
            <div class="text-sm font-medium text-ink">源配置历史</div>
            <div class="mt-0.5 text-[11px] text-ink-3">
              改坏了来这里：从用过的地址读回 / 切回某个仓 / 撤回上一次导入
            </div>
          </div>
          <button
            ref="closeBtn"
            type="button"
            class="rounded-md bg-card px-2.5 py-1 text-[11px] text-ink transition hover:bg-card-hover"
            @click="emit('close')"
          >
            关闭
          </button>
        </div>

        <div ref="tabBar" class="flex shrink-0 gap-1 border-b border-line px-2 py-1.5">
          <button
            type="button"
            class="rounded-md px-2.5 py-1 text-[11px] transition"
            :class="tab === 'history' ? 'bg-accent text-on-accent' : 'text-ink-2 hover:bg-card-hover'"
            @click="emit('update:tab', 'history')"
          >
            导入历史
          </button>
          <button
            type="button"
            class="rounded-md px-2.5 py-1 text-[11px] transition"
            :class="tab === 'depot' ? 'bg-accent text-on-accent' : 'text-ink-2 hover:bg-card-hover'"
            :disabled="!depot.entries.length"
            @click="emit('update:tab', 'depot')"
          >
            多仓{{ depot.entries.length ? '（' + depot.entries.length + '）' : '' }}
          </button>
          <button
            type="button"
            class="rounded-md px-2.5 py-1 text-[11px] transition"
            :class="tab === 'backup' ? 'bg-accent text-on-accent' : 'text-ink-2 hover:bg-card-hover'"
            @click="emit('update:tab', 'backup')"
          >
            上一次配置
          </button>
        </div>

        <div
          tabindex="0"
          class="min-h-0 flex-1 overflow-y-auto px-2 py-2 outline-none"
        >
          <!-- ① 导入历史 -->
          <template v-if="tab === 'history'">
            <div data-cfg-history>
              <p v-if="!history.length" class="py-10 text-center text-xs text-ink-3">
                还没有导入记录。导入一次配置后，地址会留在这里。
              </p>
              <!--
                行 = 主按钮（读回/切回）+ 行尾「删除」按钮（2026-12-07 用户反馈）。
                不能把删除塞进整行 button 里（button 不能嵌套 button），
                所以行改成 div + 两个平级按钮；TV 焦点仍从主按钮起。
              -->
              <div
                v-for="(e, i) in history"
                :key="e.url"
                class="flex items-center gap-1.5"
              >
                <button
                  :ref="i === 0 ? setFirst : undefined"
                  type="button"
                  class="flex min-w-0 flex-1 flex-col gap-0.5 rounded-md px-3 py-2 text-left transition hover:bg-card-hover"
                  :class="e.url === currentUrl ? 'bg-accent/10' : ''"
                  :title="e.url"
                  @click="emit('pick', e.url)"
                >
                  <span class="flex items-center gap-2">
                    <span class="min-w-0 flex-1 truncate font-mono text-[12px] text-ink">
                      {{ shortUrl(e.url) }}
                    </span>
                    <span
                      v-if="e.active"
                      class="shrink-0 rounded-full bg-accent/20 px-1.5 py-0.5 text-[10px] text-accent"
                    >
                      使用中
                    </span>
                    <span
                      v-else-if="e.url === currentUrl"
                      class="shrink-0 rounded-full bg-accent/20 px-1.5 py-0.5 text-[10px] text-accent"
                    >
                      已填
                    </span>
                  </span>
                  <span class="flex flex-wrap items-center gap-x-2 text-[11px] text-ink-3">
                    <span v-if="when(e.at)" class="tabular-nums">{{ when(e.at) }}</span>
                    <span v-if="e.sites != null">可用 {{ e.sites }} 站</span>
                    <span v-if="e.total != null && e.total > (e.sites || 0)">共 {{ e.total }}</span>
                    <span v-if="e.mode">{{ e.mode === 'replace' ? '切换' : '并入' }}</span>
                  </span>
                </button>
                <button
                  type="button"
                  class="grid h-7 w-7 shrink-0 place-items-center self-center rounded-md text-ink-3 transition hover:bg-warn/15 hover:text-warn disabled:opacity-40"
                  :disabled="historyRemoving === e.url"
                  title="删除这条历史记录（不影响当前配置）"
                  aria-label="删除这条历史记录"
                  @click.stop="emit('remove-history', e.url)"
                >
                  <svg
                    v-if="historyRemoving !== e.url"
                    viewBox="0 0 24 24"
                    fill="none"
                    stroke="currentColor"
                    stroke-width="1.8"
                    stroke-linecap="round"
                    stroke-linejoin="round"
                    class="h-3.5 w-3.5"
                  >
                    <path d="M4 7h16M10 11v6M14 11v6" />
                    <path d="M6 7l1 12a2 2 0 0 0 2 2h6a2 2 0 0 0 2-2l1-12" />
                    <path d="M9 7V5a2 2 0 0 1 2-2h2a2 2 0 0 1 2 2v2" />
                  </svg>
                  <span v-else class="text-[10px] leading-none">…</span>
                </button>
              </div>
            </div>
          </template>

          <!-- ② 多仓 -->
          <template v-else-if="tab === 'depot'">
            <div class="mb-1.5 flex flex-wrap items-center gap-2 px-1 text-[11px] text-ink-3">
              <span class="min-w-0 flex-1 truncate font-mono" :title="depot.index">
                索引：{{ shortUrl(depot.index) }}
              </span>
              <button
                type="button"
                class="shrink-0 rounded-md bg-card px-2 py-0.5 transition hover:bg-card-hover disabled:opacity-40"
                :disabled="depotBusy"
                @click="emit('probe')"
              >
                {{ depotBusy ? '探测中…' : '重新探测' }}
              </button>
            </div>
            <p v-if="!depot.entries.length" class="py-10 text-center text-xs text-ink-3">
              还没有仓列表。在源配置区点「多仓探测」后，仓会出现在这里。
            </p>
            <div
              v-for="(e, i) in depot.entries"
              :key="e.url + '#' + i"
              :ref="i === 0 ? setFirst : undefined"
              class="flex flex-wrap items-center gap-2 rounded-md px-3 py-2"
              :class="e.ok === false ? 'bg-field/50' : 'bg-field'"
            >
              <span
                class="min-w-0 flex-1 truncate text-xs"
                :class="e.ok === false ? 'text-ink-3' : 'text-ink'"
                :title="e.url"
              >
                {{ e.name }}
              </span>
              <span
                v-if="e.current"
                class="shrink-0 rounded-full bg-accent/20 px-2 py-0.5 text-[10px] text-accent"
              >
                当前
              </span>
              <span
                v-if="e.ok"
                class="shrink-0 rounded-full px-2 py-0.5 text-[10px]"
                :class="
                  e.jarKnown === false
                    ? 'bg-field text-ink-3'
                    : (e.inJar || 0) + (e.direct || 0) >= 5
                      ? 'bg-ok/15 text-ok'
                      : 'bg-warn/15 text-warn'
                "
                :title="e.hintDetail || '本机当前源包能加载的站数；仓自带源包时切过去会换'"
              >
                {{ e.jarKnown === false ? 'jar 未知' : (e.inJar || 0) + (e.direct || 0) + ' 站' }}
              </span>
              <button
                v-if="!e.current && e.ok !== false"
                type="button"
                class="shrink-0 rounded-md bg-card px-2.5 py-1 text-[11px] transition hover:bg-accent/20 hover:text-accent"
                :title="'切到这个仓：整份替换（jar 与全局表一起跟随）'"
                @click="emit('switch-repo', e)"
              >
                切到这个仓
              </button>
              <span v-else-if="e.ok === false" class="text-[10px] text-ink-3">探测不可用</span>
            </div>
            <p v-if="depot.stale" class="mt-2 px-1 text-[11px] text-warn">
              列表超过 24 小时，建议重新探测后再切。
            </p>
          </template>

          <!-- ③ 上一次配置 -->
          <template v-else>
            <div
              v-if="backup.exists"
              class="rounded-md bg-field p-3"
            >
              <div class="text-xs text-ink">
                导入前的配置已备份：{{ backup.sites ?? '?' }} 站
                <span v-if="backup.at" class="ml-1 text-ink-3 tabular-nums">
                  · {{ when(backup.at) }}
                </span>
              </div>
              <p class="mt-1 text-[11px] leading-relaxed text-ink-3">
                每次导入前都会留一份整份配置（站点 / jar / 全局表）。恢复会替换当前配置；
                确认新配置没问题后可以丢弃。
              </p>
              <div class="mt-2 flex flex-wrap items-center gap-2">
                <button
                  :ref="setFirst"
                  type="button"
                  class="rounded-md bg-accent px-3 py-1.5 text-xs font-medium text-on-accent transition hover:bg-accent-dim disabled:opacity-40"
                  :disabled="restoreBusy"
                  @click="emit('restore-backup')"
                >
                  {{ restoreBusy ? '恢复中…' : '恢复上一次配置' }}
                </button>
                <button
                  type="button"
                  class="rounded-md px-2.5 py-1 text-[11px] text-ink-3 transition hover:bg-card-hover hover:text-ink"
                  @click="emit('discard-backup')"
                >
                  丢弃备份
                </button>
              </div>
            </div>
            <p v-else class="py-10 text-center text-xs text-ink-3">
              没有可撤回的备份。每次导入前会自动留一份，导入之后才出现。
            </p>
          </template>
        </div>
      </div>
    </div>
  </Teleport>
</template>
