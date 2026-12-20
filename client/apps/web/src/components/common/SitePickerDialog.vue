<script setup lang="ts">
/**
 * 站点选择弹窗：6 列 × 6 行平铺卡片，一页 36 个。
 *
 * 代替原来的 256px 站点下拉：215 个站点 = 7901px 的长列表，要滚 10.3 屏；
 * 平铺后一页 36 个、共 6 页（末页 35），一眼能看全。
 *
 * 三条硬约定：
 *  1. `Teleport to="body"` —— 顶栏 sticky z-30 在 App.vue 的 main(z-10)
 *     层叠上下文之外，不跳出去会被顶栏压住（同站点明细弹框的注释）。
 *  2. 打开落「当前源」所在页 + 焦点落它（原 dropdownFocus 做的事）。
 *  3. 纯 Linux 桌面：没有 tv-nav，键盘用原生 DOM focus + 本组件的 keydown。
 *     左右方向键 / 鼠标滚轮 = 翻页（用户 2026-12-16 口径）；上下键 = 同列上下移。
 *  4. 顶部搜索框 + 排序胶囊：按站点名模糊过滤，排序不改 props.sites（default
 *     就是 AppHeader 传进来的 store.sortedSites 顺序）。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { Site } from '@/api/types'
import type { PrivacyStatus } from '@/api/privacy'
import {
  fetchSourceProbeState,
  probeStatusOf,
  probeStatusDetail,
  probeResultKey,
  PROBE_STATUS_META,
  type SourceProbeResult,
} from '@/api/sourceProbe'
import {
  SITE_PICKER_PAGE_SIZE,
  sitePickerMove,
  sitePickerPageCount,
  sitePickerPageOfIndex,
  sitePickerPageSlice,
} from '@/utils/sitePickerPage'
import {
  filterSitesByQuery,
  isSitePickerSort,
  sortSites,
  SITE_PICKER_SORTS,
  type SitePickerSort,
} from '@/utils/sitePickerFilter'

const props = defineProps<{
  open: boolean
  sites: Site[]
  current: string
  privacy?: PrivacyStatus
}>()

const emit = defineEmits<{
  (e: 'pick', key: string): void
  (e: 'close'): void
  (e: 'privacy'): void
}>()

const page = ref(0)
const gridEl = ref<HTMLElement | null>(null)
const searchEl = ref<HTMLInputElement | null>(null)

/** 搜索词与排序都只影响弹层内的展示，不写回站点表。排序 / 最近使用跨打开保留。 */
const SORT_KEY = 'tv.sitePicker.sort'
const RECENT_KEY = 'tv.sitePicker.recent'
const RECENT_MAX = 12

function readLocal(key: string, fallback: unknown): unknown {
  try {
    const raw = localStorage.getItem(key)
    return raw == null ? fallback : JSON.parse(raw)
  } catch {
    return fallback
  }
}

function writeLocal(key: string, value: unknown): void {
  try {
    localStorage.setItem(key, JSON.stringify(value))
  } catch {
    /* 隐私模式 / 存储被禁时忽略，不影响弹层可用 */
  }
}

function readSort(): SitePickerSort {
  const v = readLocal(SORT_KEY, 'default')
  return isSitePickerSort(v) ? v : 'default'
}

function readRecent(): string[] {
  const v = readLocal(RECENT_KEY, [])
  return Array.isArray(v) ? v.filter((k): k is string => typeof k === 'string') : []
}

const query = ref('')
const sort = ref<SitePickerSort>(readSort())
const recentKeys = ref<string[]>(readRecent())

watch(sort, (v) => writeLocal(SORT_KEY, v))

/** 选过的源记到 localStorage，供「最近使用」排序用；只记 key，不存整条站点。 */
function rememberRecent(key: string): void {
  if (!key) return
  const next = [key, ...recentKeys.value.filter((k) => k !== key)].slice(0, RECENT_MAX)
  recentKeys.value = next
  writeLocal(RECENT_KEY, next)
}
watch(() => props.current, rememberRecent)

function clearQuery(): void {
  query.value = ''
  searchEl.value?.focus()
}

/** 搜到结果后直接回车选第一个，少一次鼠标移动。 */
function pickFirst(): void {
  const first = pageSites.value[0]
  if (first) emit('pick', first.key)
}

/** 最近一次源探测盘点，按 site 建索引；弹窗打开时取一次，不逐卡片请求。 */
const probeResults = ref<Record<string, SourceProbeResult>>({})
const probeLoaded = ref(false)
/** 弹层里最后聚焦的卡片 key：探测状态异步到达会重建弹层子树，用它把焦点还回去。 */
let lastFocusedCard: string | null = null

function rememberCardFocus(e: FocusEvent): void {
  const key = (e.target as HTMLElement | null)?.dataset?.siteCard
  if (key) lastFocusedCard = key
}

async function loadProbeState(restoreFocus = true): Promise<void> {
  try {
    const state = await fetchSourceProbeState()
    const map: Record<string, SourceProbeResult> = {}
    ;(state.results || []).forEach((item, i) => {
      const key = probeResultKey(item, i)
      if (key) map[key] = item
    })
    probeResults.value = map
  } catch {
    probeResults.value = {}
  } finally {
    probeLoaded.value = true
    if (!restoreFocus) return
    // 状态更新可能重建弹层子树（teleport 内容 patch），焦点会掉到 body；
    // 焦点还在网格里就不动，丢了才还回同一张卡（实测 2026-12-17）。
    const want = lastFocusedCard
    if (!want) return
    void nextTick(() => {
      if (!props.open) return
      if (gridEl.value?.contains(document.activeElement)) return
      for (const el of gridEl.value?.querySelectorAll<HTMLElement>('[data-site-card]') ?? []) {
        if (el.dataset.siteCard === want) {
          el.focus()
          return
        }
      }
    })
  }
}

const filteredSites = computed(() =>
  sortSites(filterSitesByQuery(props.sites, query.value), sort.value, recentKeys.value),
)
const pageCount = computed(() => sitePickerPageCount(filteredSites.value.length))
const pageSites = computed(() => sitePickerPageSlice(filteredSites.value, page.value))
const rangeStart = computed(() => (filteredSites.value.length ? page.value * SITE_PICKER_PAGE_SIZE + 1 : 0))
const rangeEnd = computed(() =>
  Math.min((page.value + 1) * SITE_PICKER_PAGE_SIZE, filteredSites.value.length),
)

function focusAt(slot: number): void {
  const list = pageSites.value
  if (!list.length) return
  const i = Math.max(0, Math.min(slot, list.length - 1))
  gridEl.value?.querySelector<HTMLElement>(`[data-slot="${i}"]`)?.focus()
}

function openDialog(): void {
  query.value = ''
  const idx = filteredSites.value.findIndex((s) => s.key === props.current)
  page.value = Math.min(sitePickerPageOfIndex(idx), pageCount.value - 1)
  wheelAcc = 0
  wheelLockUntil = 0
  void nextTick(() => focusAt(idx >= 0 ? idx % SITE_PICKER_PAGE_SIZE : 0))
}

watch(
  () => props.open,
  (v) => {
    if (v) {
      openDialog()
      void loadProbeState()
      startProbePoll()
    } else {
      stopProbePoll()
      // 关闭时清词：否则下次 openDialog() 清词会异步触发页码重置，
      // 把「落当前源所在页」覆盖回第 1 页（实测踩过）
      query.value = ''
    }
  },
)

/** 探测是异步任务：弹层开着时每 2s 拉一次盘点，局部复测完其它卡片也会跟着变。 */
let probeTimer: number | undefined
function stopProbePoll(): void {
  if (probeTimer !== undefined) {
    window.clearInterval(probeTimer)
    probeTimer = undefined
  }
}
function startProbePoll(): void {
  stopProbePoll()
  probeTimer = window.setInterval(() => void loadProbeState(false), 2000)
}

onMounted(() => {
  if (props.open) {
    openDialog()
    void loadProbeState()
    startProbePoll()
  }
})
watch(pageCount, (n) => {
  if (page.value >= n) page.value = n - 1
})
/** 改词 / 换排序都从第一页看起，避免停在已经不存在的页码上。 */
watch([query, sort], () => {
  page.value = 0
})

/** 当前焦点所在的 0 起格位；不在卡片上时 -1。 */
function activeSlot(): number {
  const raw = (document.activeElement as HTMLElement | null)?.dataset?.slot
  return raw == null ? -1 : Number(raw)
}

function goPage(target: number): void {
  const next = Math.max(0, Math.min(target, pageCount.value - 1))
  if (next === page.value) return
  const slot = activeSlot() >= 0 ? activeSlot() % SITE_PICKER_PAGE_SIZE : 0
  page.value = next
  void nextTick(() => focusAt(slot))
}

/** 滚轮换页：累积 deltaY 过阈值才翻，180ms 冷却防触控板连环触发。 */
let wheelAcc = 0
let wheelLockUntil = 0
function onWheel(e: WheelEvent): void {
  if (!props.open) return
  e.preventDefault()
  const now = Date.now()
  if (now < wheelLockUntil) return
  const d = Math.abs(e.deltaY) >= Math.abs(e.deltaX) ? e.deltaY : e.deltaX
  if (!d) return
  if (wheelAcc !== 0 && Math.sign(d) !== Math.sign(wheelAcc)) wheelAcc = 0
  wheelAcc += d
  if (Math.abs(wheelAcc) < 30) return
  const dir = wheelAcc > 0 ? 1 : -1
  wheelAcc = 0
  wheelLockUntil = now + 180
  goPage(page.value + dir)
}

function onKeydown(e: KeyboardEvent): void {
  if (!props.open) return
  if (e.key === 'Escape') {
    e.preventDefault()
    e.stopPropagation()
    emit('close')
    return
  }
  // 搜索框里打字 / 按方向键是编辑文本，不能拿去翻页、移焦点（Esc 仍关弹层）
  const target = e.target as HTMLElement | null
  const tag = target?.tagName
  if (tag === 'INPUT' || tag === 'TEXTAREA' || target?.isContentEditable) return
  if (e.key === 'PageDown') {
    e.preventDefault()
    goPage(page.value + 1)
    return
  }
  if (e.key === 'PageUp') {
    e.preventDefault()
    goPage(page.value - 1)
    return
  }
  if (e.key === 'ArrowLeft') {
    e.preventDefault()
    goPage(page.value - 1)
    return
  }
  if (e.key === 'ArrowRight') {
    e.preventDefault()
    goPage(page.value + 1)
    return
  }
  const slot = activeSlot()
  if (slot < 0) return
  if (e.key === 'ArrowUp' || e.key === 'ArrowDown') {
    e.preventDefault()
    const dir = ({ ArrowLeft: 'left', ArrowRight: 'right', ArrowUp: 'up', ArrowDown: 'down' } as const)[e.key]
    const next = sitePickerMove(slot, dir, pageSites.value.length)
    if (next !== slot) focusAt(next)
    return
  }
  if (e.key === 'Home') {
    e.preventDefault()
    focusAt(0)
  } else if (e.key === 'End') {
    e.preventDefault()
    focusAt(pageSites.value.length - 1)
  }
}

onMounted(() => window.addEventListener('keydown', onKeydown, true))
onMounted(() => document.addEventListener('focusin', rememberCardFocus))
onBeforeUnmount(() => {
  stopProbePoll()
  window.removeEventListener('keydown', onKeydown, true)
  document.removeEventListener('focusin', rememberCardFocus)
})

function statusOf(s: Site) {
  return probeStatusOf(probeResults.value[s.key])
}

function statusMeta(s: Site) {
  return PROBE_STATUS_META[statusOf(s)]
}

function statusDetail(s: Site): string {
  return probeStatusDetail(probeResults.value[s.key])
}

function cardTitle(s: Site): string {
  return s.name + '\n' + statusDetail(s)
}
</script>

<template>
  <Teleport to="body">
    <div
      v-if="open"
      class="fixed inset-0 z-[120] flex items-center justify-center bg-black/70 p-4"
      @click.self="emit('close')"
      @wheel.prevent="onWheel"
    >
      <div
        class="glass-dialog flex max-h-[92vh] w-full max-w-5xl flex-col overflow-hidden rounded-xl border border-line-hover"
        role="dialog"
        aria-modal="true"
        aria-labelledby="site-picker-title"
      >
        <div class="shrink-0 border-b border-line px-5 py-4">
          <div class="flex items-center gap-3">
            <div class="min-w-0 flex-1">
              <h2 id="site-picker-title" class="text-[15px] font-semibold text-ink">选择站点</h2>
              <p class="mt-0.5 text-[11px] text-ink-3">
                共 {{ sites.length }} 个源<span v-if="query"> · 命中 {{ filteredSites.length }} 个</span> · 第 {{ page + 1 }} / {{ pageCount }} 页
              </p>
            </div>
            <button
              type="button"
              class="rounded-md bg-card px-2.5 py-1 text-[11px] text-ink-2 transition hover:bg-card-hover hover:text-ink"
              @click="emit('close')"
            >
              关闭
            </button>
          </div>

          <!-- 搜索框独占一行居中；排序另起一行。同排时它会随排序胶囊宽度偏移（实测宽窗偏左 177px） -->
          <div class="mt-3 flex flex-col items-center gap-2">
            <div class="relative w-full max-w-sm">
              <svg
                class="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-ink-3"
                viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"
                aria-hidden="true"
              >
                <circle cx="11" cy="11" r="7" />
                <path d="m20 20-3.5-3.5" />
              </svg>
              <input
                ref="searchEl"
                v-model="query"
                type="text"
                data-site-search
                aria-label="搜索站点名"
                :placeholder="`搜索站点名（共 ${sites.length} 个）`"
                class="w-full rounded-lg border border-line bg-card py-1.5 pl-8 pr-8 text-[12px] text-ink outline-none transition placeholder:text-ink-3 focus:border-accent/70"
                @keydown.enter.prevent="pickFirst"
              />
              <button
                v-if="query"
                type="button"
                data-clear-search
                aria-label="清空搜索"
                class="absolute right-1.5 top-1/2 flex h-5 w-5 -translate-y-1/2 items-center justify-center rounded text-[14px] leading-none text-ink-3 transition hover:bg-card-hover hover:text-ink"
                @click="clearQuery"
              >
                ×
              </button>
            </div>
            <div class="flex flex-wrap items-center justify-center gap-1" role="group" aria-label="排序方式">
              <span class="text-[11px] text-ink-3">排序</span>
              <button
                v-for="o in SITE_PICKER_SORTS"
                :key="o.value"
                type="button"
                :data-sort="o.value"
                :title="o.title"
                :aria-pressed="sort === o.value ? 'true' : undefined"
                class="whitespace-nowrap rounded-full border px-2 py-1 text-[11px] transition"
                :class="sort === o.value
                  ? 'border-accent bg-accent/15 font-medium text-accent'
                  : 'border-line text-ink-2 hover:border-accent/40 hover:text-ink'"
                @click="sort = o.value"
              >
                {{ o.label }}
              </button>
            </div>
          </div>
        </div>

        <div ref="gridEl" class="grid min-h-0 flex-1 grid-cols-6 gap-2 overflow-y-auto p-4">
          <button
            v-for="(s, i) in pageSites"
            :key="s.key"
            type="button"
            :data-slot="i"
            :data-site-card="s.key"
            :aria-selected="s.key === current ? 'true' : undefined"
            :title="cardTitle(s)"
            class="relative flex min-h-16 min-w-0 flex-col justify-between gap-1 rounded-xl border px-2.5 py-2 text-left transition"
            :class="[
              s.key === current
                ? 'border-accent bg-accent/15 text-ink'
                : 'border-line bg-card text-ink-2 hover:border-accent/60 hover:bg-card-hover hover:text-ink',
              s.health?.disabled ? 'opacity-60' : '',
            ]"
            @click="emit('pick', s.key)"
          >
            <span class="flex min-w-0 items-center gap-1">
              <span v-if="s.key === current" class="shrink-0 text-[11px] text-accent">✓</span>
              <span class="min-w-0 truncate text-[13px] font-medium leading-tight">{{ s.name }}</span>
            </span>
            <span class="flex min-w-0 items-center gap-1.5 text-[10px] text-ink-3">
              <span class="h-1.5 w-1.5 shrink-0 rounded-full" :class="statusMeta(s).dot" />
              <span>{{ statusMeta(s).label }}</span>
              <span v-if="s.health?.disabled" class="shrink-0 text-hot">停</span>
              <span v-if="s.ext" class="ml-auto shrink-0">ext</span>
            </span>
            <span class="absolute right-1.5 top-1.5 text-[10px] tabular-nums text-ink-3">
              {{ page * SITE_PICKER_PAGE_SIZE + i + 1 }}
            </span>
          </button>
          <p v-if="!pageSites.length" class="col-span-6 py-10 text-center text-xs text-ink-3">
            {{ query ? '没有匹配的站点，换个词试试' : '没有可选的源' }}
          </p>
        </div>

        <div class="flex shrink-0 flex-wrap items-center gap-2 border-t border-line px-5 py-3">
          <span class="text-[11px] text-ink-3">
            第 {{ rangeStart }}–{{ rangeEnd }} 个 / 共 {{ filteredSites.length }} 个
          </span>
          <span class="text-[11px] text-ink-3">← → / 滚轮 换页</span>
          <!-- 隐私源：锁着时这是唯一随时可达的解锁入口（原在站点下拉底部，不能丢） -->
          <button
            v-if="privacy?.configured"
            type="button"
            class="flex items-center gap-1.5 rounded-md border border-line px-2.5 py-1.5 text-[11px] transition"
            :class="privacy.locked ? 'text-warn hover:bg-card-hover' : 'text-ink-2 hover:bg-card-hover hover:text-ink'"
            :title="privacy.locked ? '隐私源已锁定：点此输入密码解锁' : '隐私源已解锁：点此锁定或修改密码'"
            @click="emit('privacy')"
          >
            <svg class="h-3.5 w-3.5 shrink-0" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
              <rect x="4" y="10" width="16" height="11" rx="2" />
              <path d="M8 10V7a4 4 0 0 1 8 0v3" />
            </svg>
            <span>{{ privacy.locked ? '隐私源（已锁）' : '隐私源（已解锁）' }}</span>
            <span
              v-if="privacy.count"
              class="shrink-0 rounded-full bg-card-hover px-1.5 text-[10px] leading-4 text-ink-2"
            >
              {{ privacy.count }}
            </span>
          </button>

          <span class="flex-1" />

          <button
            type="button"
            class="rounded-md bg-card px-2.5 py-1 text-[11px] text-ink-2 transition hover:bg-card-hover hover:text-ink disabled:opacity-40"
            :disabled="page <= 0"
            @click="goPage(page - 1)"
          >
            ‹ 上一页
          </button>
          <button
            v-for="n in pageCount"
            :key="n"
            type="button"
            class="min-w-6 rounded-md px-1.5 py-1 text-[11px] tabular-nums transition"
            :class="n === page + 1 ? 'bg-accent font-medium text-on-accent' : 'text-ink-3 hover:bg-card-hover hover:text-ink'"
            :aria-current="n === page + 1 ? 'page' : undefined"
            @click="goPage(n - 1)"
          >
            {{ n }}
          </button>
          <button
            type="button"
            class="rounded-md bg-card px-2.5 py-1 text-[11px] text-ink-2 transition hover:bg-card-hover hover:text-ink disabled:opacity-40"
            :disabled="page >= pageCount - 1"
            @click="goPage(page + 1)"
          >
            下一页 ›
          </button>
        </div>
      </div>
    </div>
  </Teleport>
</template>
