<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import {
  clearFavorites,
  listFavorites,
  refreshFavoriteRemarks,
  removeFavorite,
  type FavoriteItem,
} from '@/stores/favorites'
import PosterImage from '@/components/common/PosterImage.vue'
import { colsStyle, useCardCols } from '@/composables/useCardCols'
import { confirmDialog } from '@/composables/useConfirm'
import { isScoreRemarks } from '@/utils/remarks'
import { fetchDetail } from '@/api'
import {
  isUpdated,
  lastCheckedAt,
  markAllSeen,
  markChecked,
  markSeen,
  pruneRemarks,
  resetUpdates,
  saveHits,
  savedHits,
  updateDelta,
} from '@/stores/favUpdates'
import { useReturnRestore } from '@/composables/useReturnRestore'
import { useSiteName } from '@/composables/useSiteName'
import { useAppStore } from '@/stores/app'

/** `embedded`：被「我的」页当成一个分区渲染（2026-11-12），见 HistoryView 同名字段 */
const props = defineProps<{ embedded?: boolean }>()

// 返回上一页时恢复滚动位置与焦点（TV 上从详情返回不该跳回顶部）
useReturnRestore(props.embedded ? 'me-favorites' : 'favorites')

const router = useRouter()
const items = ref<FavoriteItem[]>(listFavorites())
/** 站点 key → 展示名：收藏里存的是操作那刻的 siteName，老数据可能退化成 key */
const siteNameOf = useSiteName()
const appStore = useAppStore()
/** 与历史页同款：源已不在当前配置里时，副标题标虚线 + tooltip（见 HistoryView 同名函数） */
function siteMissing(key: string): boolean {
  if (!appStore.sites.length) return false
  const base = String(key).split('#')[0]
  return !appStore.sites.some((s) => s.key === base)
}

/**
 * 排序 + 批量管理（2026-11-30，竖屏 #B）。
 *
 * <p>收藏页原来只有"检查更新 + 逐张删除"：收藏几十部后想找最近加的那部、
 * 或清掉一批不看的，都只能滚 + 一张张点。大厂（爱奇艺/B站）收藏页都有
 * 排序和「管理」多选。
 *
 * <p>排序只在前端做（items 是 localStorage 的快照，量级几十~几百，不需要后端）。
 */
const sortBy = ref<'recent' | 'name'>('recent')
const selectMode = ref(false)
const selected = ref<Set<string>>(new Set())

const favKey = (it: FavoriteItem) => `${it.site}|${it.vod_id}`

const sortedItems = computed(() => {
  const arr = [...items.value]
  if (sortBy.value === 'name') {
    arr.sort((a, b) => String(a.vod_name || '').localeCompare(String(b.vod_name || ''), 'zh'))
  } else {
    // 最近添加：at 越大越前（老数据没有 at 的排最后，保持原顺序）
    arr.sort((a, b) => Number(b.at || 0) - Number(a.at || 0))
  }
  return arr
})

function toggleSelect(it: FavoriteItem) {
  const k = favKey(it)
  const next = new Set(selected.value)
  if (next.has(k)) next.delete(k)
  else next.add(k)
  selected.value = next
}

function selectAll() {
  if (selected.value.size === items.value.length) selected.value = new Set()
  else selected.value = new Set(items.value.map(favKey))
}

function exitSelect() {
  selectMode.value = false
  selected.value = new Set()
}

/**
 * TV 返回键：管理模式下先退管理模式，不要直接退出收藏页。
 *
 * <p>踩过同款（搜索页 2026-11-04）：页面内的"子状态"没有返回钩子时，
 * 壳的 BACK 直接 goBack() —— 用户想退出多选，结果整页被退掉，选中状态
 * 表示这次返回被页面吃掉。
 *
 * <p>非管理模式返回 false，交给壳走默认路径（退出页面）。
 */
function handleTvBackHere(): boolean {
  if (!selectMode.value) return false
  exitSelect()
  return true
}

async function removeSelected() {
  const n = selected.value.size
  if (!n) return
  if (!(await confirmDialog(`从收藏中移除选中的 ${n} 部？`, { danger: true }))) return
  for (const it of items.value) {
    if (selected.value.has(favKey(it))) removeFavorite(it.site, it.vod_id)
  }
  items.value = listFavorites()
  exitSelect()
}
const { cols } = useCardCols()

const isEmpty = computed(() => items.value.length === 0)

// ---------------------------------------------------------------- 追剧更新
//
// 收藏项本地只有收藏那一刻的 remarks，判断"有没有更新"必须去源站拿最新的。
// 用 detail（不是 home/category）：只有 detail 能按 id 精确取到同一部片，
// 列表接口要靠片名重新匹配，同名剧会认错。
/**
 * 有更新的收藏：`${site}|${vod_id}` → 源站最新的 remarks。
 *
 * <p>值要留着 —— 点进详情页时用**最新值**当已读基线。原来用收藏时存的旧
 * remarks 去 markSeen，等于没更新，角标永远清不掉（2026-11-05 修）。
 * 初始值来自 localStorage：离开收藏页再回来，角标还在。
 */
const updated = ref<Map<string, string>>(new Map(Object.entries(savedHits())))
const checking = ref(false)
/** 上次全量检查的时间（0 = 没查过），用来显示"x 分钟前检查" */
const lastAt = ref(lastCheckedAt())

/** 相对时间：刚刚 / x 分钟前 / x 小时前 / x 天前 */
function fmtAgo(ts: number): string {
  const d = Date.now() - ts
  if (d < 60_000) return '刚刚'
  if (d < 3600_000) return `${Math.floor(d / 60_000)} 分钟前`
  if (d < 86400_000) return `${Math.floor(d / 3600_000)} 小时前`
  return `${Math.floor(d / 86400_000)} 天前`
}

/**
 * 更新检查的状态文案。
 *
 * <p>以前只算了 checkMsg 却**从没渲染**（2026-11-05 用户问"能不能加更新标记"，
 * 其实检查一直在跑，只是页面上一个字都不显示）。现在把"查过没有 / 几部有更新"
 * 摆出来，并给一个手动检查按钮。
 */
const statusText = computed(() => {
  if (checking.value) return '正在检查更新…'
  if (updated.value.size) {
    // 汇总新增集数：remarks 抠不出集数的那几部不计入
    let total = 0
    for (const [k, latest] of updated.value) {
      const [site, vodId] = k.split('|')
      const d = updateDelta(site, vodId, latest)
      if (d !== null && d > 0) total += d
    }
    return total > 0
      ? `${updated.value.size} 部有更新 · 共 +${total} 集`
      : `${updated.value.size} 部有更新`
  }
  if (!lastAt.value) return '还没检查过更新'
  return `都是最新的 · ${fmtAgo(lastAt.value)}检查`
})

/** 逐部查最新 remarks，比出哪些更新了。 */
async function checkUpdates() {
  if (checking.value || !items.value.length) return
  checking.value = true
  const hits = new Map<string, string>()
  // 串行 + 少量并发：并发太高容易被源站限流（这些源普遍没做鉴权但有频率限制）
  const queue = [...items.value]
  const CONCURRENCY = 3
  let i = 0
  /** 成功取到 detail 的条数：全失败时不能把上一轮的角标抹掉 */
  let ok = 0
  async function worker() {
    while (i < queue.length) {
      const it = queue[i++]
      try {
        const r = await fetchDetail(it.site, it.vod_id)
        // detail 的形状是 { list: VodItem[] }，remarks 在第一条上
        const latest = r?.list?.[0]?.vod_remarks || ''
        ok++
        if (latest && isUpdated(it.site, it.vod_id, latest)) {
          hits.set(`${it.site}|${it.vod_id}`, latest)
        }
      } catch {
        /* 单片失败跳过，不影响其它片 */
      }
    }
  }
  try {
    await Promise.all(Array.from({ length: CONCURRENCY }, worker))
    // 一条都没查成功（源站全挂/断网）就保持上一轮的结果，别把角标清空
    if (ok) {
      updated.value = hits
      saveHits(Object.fromEntries(hits))
      // 卡片上的「全N集」角签同步成最新值，否则它还挂着收藏那天的旧话，
      // 和「有更新」角标并排看起来自相矛盾
      for (const [k, latest] of hits) {
        const [site, vodId] = k.split('|')
        refreshFavoriteRemarks(site, vodId, latest)
      }
      items.value = listFavorites()
      markChecked()
      lastAt.value = lastCheckedAt()
      // 清理已取消收藏的记录，避免这个 key 无限增长
      pruneRemarks(items.value.map((x) => `${x.site}|${x.vod_id}`))
    }
  } finally {
    checking.value = false
  }
}

// ★ 自动检查已删（2026-11-06 用户定调）：
//   "播放完就去历史继续看去了，收藏的更新功能也就没必要" ——
//   检查的触发和消费都在收藏页，而追剧用户根本不进收藏页 → 死代码，
//   还让收藏多的人每次进页白等几十秒。
//   提醒的真正落点在详情页/播放页（打开详情时零成本对比快照，
//   见 favUpdates.consumeNewEpisodes），这里的检查只保留手动按钮。

/** 点开某部片就视为"看到了最新集数"，之后不再提醒同一件事。 */
function seeIt(it: FavoriteItem) {
  const k = `${it.site}|${it.vod_id}`
  if (updated.value.has(k)) {
    // 已读基线要用源站的最新值（不是收藏时那份旧的），否则下次检查还会报更新
    const latest = updated.value.get(k) || ''
    const next = new Map(updated.value)
    next.delete(k)
    updated.value = next
    markSeen(it.site, it.vod_id, latest)
  }
}

/**
 * 角标旁显示"新增了几集"。
 *
 * <p>用户口径（2026-11-05）："更新集数是否需要显示"。
 * 显示 `+3` 比显示"有更新"信息量大得多 —— 用户知道该去看哪几集。
 *
 * <p>★ 差值必须用 `updateDelta()`（拿 `seen` 里的**收藏时**集数做减数），
 * 不能用收藏条目上的 `vod_remarks`：后者在检查命中后已被
 * `refreshFavoriteRemarks` 覆盖成最新值，拿它当旧值永远差 0。
 *
 * <p>remarks 抠不出集数时（`蓝光` / `02:06:00` 这种）返回 null → 不显示。
 */
function deltaText(it: FavoriteItem): string {
  const latest = updated.value.get(`${it.site}|${it.vod_id}`)
  if (!latest) return ''
  const d = updateDelta(it.site, it.vod_id, latest)
  if (d === null || d <= 0) return ''
  return `+${d}`
}

/** 角标 tooltip：带上源站最新的集数说明，一眼能看出"更新到哪了" */
function updateTitle(it: FavoriteItem): string {
  const v = updated.value.get(`${it.site}|${it.vod_id}`)
  const d = v ? updateDelta(it.site, it.vod_id, v) : null
  if (v && d !== null && d > 0) return `更新了 ${d} 集 · 最新：${v}`
  return v ? `最新：${v}` : '这部有更新'
}

/**
 * 全部标记已读（用户口径："增加已读，重置更新态"）。
 *
 * <p>点进详情已经会自动清一条，但收藏几十部时逐个点开不现实。
 * 这里把基线全部推到最新值 → 下轮检查不会重复报。
 */
async function markAllRead() {
  if (!updated.value.size) return
  const n = updated.value.size
  if (!(await confirmDialog(`把 ${n} 部标记为已读？下次检查不会再提醒这些（直到它们又有新集数）。`)))
    return
  markAllSeen()
  updated.value = new Map()
  items.value = listFavorites()
}

/**
 * 重置更新态：清角标但不动基线。
 *
 * <p>与"全部已读"的区别：这个只是"别再显示红点"，但下次有新集数
 * 还会提醒。适合"这几部我追完了/不想看了但还想留着收藏"的场合。
 */
async function resetUpdateState() {
  if (!updated.value.size) return
  const n = updated.value.size
  if (
    !(await confirmDialog(
      `清掉 ${n} 部的更新标记？\n（基线不变 —— 这几部下次有新集数仍会提醒）`,
    ))
  )
    return
  resetUpdates()
  updated.value = new Map()
}

function fmt(at: number): string {
  if (!at) return ''
  const d = new Date(at)
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`
}

function open(it: FavoriteItem) {
  seeIt(it)
  router.push({
    name: 'detail',
    params: { site: it.site, id: it.vod_id },
    query: it.vod_name ? { name: it.vod_name } : undefined,
  })
}

async function drop(it: FavoriteItem, ev: Event) {
  ev.stopPropagation()
  // 取消收藏一律确认：和历史的"移除"同因（见 HistoryView.drop 的注释，
  // `(hover: none)` 不能当输入方式判据）。收藏重新加回来的成本比误删高。
  if (!(await confirmDialog(`取消收藏《${it.vod_name || '这部片'}》？`, { danger: true })))
    return
  removeFavorite(it.site, it.vod_id)
  items.value = listFavorites()
  forgetUpdate(it.site, it.vod_id)
}

/** 取消收藏后这条提醒也该立刻消失，别留在 localStorage 里等下次检查才清 */
function forgetUpdate(site: string, vodId: string) {
  const k = `${site}|${vodId}`
  if (!updated.value.has(k)) return
  const next = new Map(updated.value)
  next.delete(k)
  updated.value = next
  saveHits(Object.fromEntries(next))
}

/** 远端收藏晚到 → 刷新（冷启动竞态，与历史页同因；见 history.ts 的同类注释） */
function onRemoteSynced() {
  items.value = listFavorites()
}

async function clearAll() {
  if (!(await confirmDialog('清空全部收藏？', { danger: true }))) return
  clearFavorites()
  items.value = []
  updated.value = new Map()
  saveHits({})
}

onMounted(() => window.addEventListener('meow:favorites-synced', onRemoteSynced))
onMounted(() => {
  /*
   * 注册页面级返回钩子（管理模式下吃返回）。App 的 watch(route.path) 早于
   * 本组件 onMounted，必须回头通知它重算接管者（与 SearchView 同一约定）。
   */
    handleTvBackHere
  window.dispatchEvent(new Event('meow:tv-pageback'))
})
onBeforeUnmount(() => {
  window.removeEventListener('meow:favorites-synced', onRemoteSynced)
  window.dispatchEvent(new Event('meow:tv-pageback'))
})
</script>

<template>
  <div :class="props.embedded ? '' : 'mx-auto max-w-[1600px] px-6 py-8 max-sm:px-3 max-sm:py-5'">
    <div class="flex items-center justify-between">
      <div v-if="!props.embedded">
        <h1 class="text-xl font-semibold max-sm:text-lg">我的收藏</h1>
        <p class="mt-1 text-xs text-ink-3 max-sm:mt-0.5 max-sm:text-[11px]">
          共 {{ items.length }} 部 · 点封面进详情页 · 右上角可取消收藏
        </p>
      </div>
      <div v-if="!isEmpty" class="ml-auto flex shrink-0 items-center gap-1.5">
        <!--
          排序（2026-11-30）：最近添加 / 名称，纯前端排序。
          与管理/清空放同一行 —— 竖屏 390px 一行放得下（排序 118 + 管理 52 +
          清空 52），比原来独占一行省 44px，首屏能多露出半排海报。
        -->
        <button
          v-for="o in [
            { v: 'recent', t: '最近添加' },
            { v: 'name', t: '名称' },
          ]"
          :key="o.v"
          type="button"
          class="whitespace-nowrap rounded-full border px-2.5 py-1 text-[11px] transition"
          :class="
            sortBy === o.v
              ? 'border-accent bg-accent/15 font-medium text-accent'
              : 'border-line text-ink-2 hover:border-accent/40 hover:text-ink'
          "
          @click="sortBy = o.v as 'recent' | 'name'"
        >
          {{ o.t }}
        </button>
        <span aria-hidden="true" class="mx-0.5 h-4 w-px shrink-0 bg-line/80" />
        <button
          class="whitespace-nowrap rounded-md bg-card px-3 py-1.5 text-xs text-ink-2 transition hover:bg-card-hover hover:text-ink max-sm:px-3.5 max-sm:py-2"
          @click="selectMode ? exitSelect() : (selectMode = true)"
        >
          {{ selectMode ? '完成' : '管理' }}
        </button>
        <button
          v-if="!selectMode"
          class="whitespace-nowrap rounded-md bg-card px-3 py-1.5 text-xs text-ink-2 transition hover:bg-hot/15 hover:text-hot max-sm:px-3.5 max-sm:py-2"
          @click="clearAll"
        >
          清空
        </button>
      </div>
    </div>

    <!--
      更新检查状态 + 手动检查按钮。
      窄屏上是"状态药丸 + 右侧按钮"一行；桌面同样一行，只是间距大一点。
    -->
    <div v-if="!isEmpty" class="mt-3 flex flex-wrap items-center gap-2">
      <span
        class="inline-flex items-center gap-1.5 rounded-full px-2.5 py-1 text-[11px]"
        :class="updated.size ? 'bg-hot/12 text-hot' : 'bg-card text-ink-3'"
      >
        <span
          v-if="checking"
          class="h-2.5 w-2.5 animate-spin rounded-full border border-current border-t-transparent"
        />
        <span v-else-if="updated.size" class="h-1.5 w-1.5 rounded-full bg-hot" />
        {{ statusText }}
      </span>
      <!--
        全部已读 / 重置更新态（2026-11-05 用户要"增加已读，重置更新态"）。
        只在有更新时出现；两者差别在 tooltip 里说清楚，别让用户猜。
      -->
      <button
        v-if="updated.size"
        class="rounded-md bg-card px-3 py-1.5 text-[11px] text-ink-2 transition hover:bg-card-hover hover:text-ink max-sm:px-3.5 max-sm:py-2"
        title="把基线推到最新：这些部下次有新集数时仍会提醒"
        @click="markAllRead()"
      >
        全部已读
      </button>
      <button
        v-if="updated.size"
        class="rounded-md bg-card px-3 py-1.5 text-[11px] text-ink-2 transition hover:bg-card-hover hover:text-ink max-sm:px-3.5 max-sm:py-2"
        title="只清掉红点，基线不变：这些部下次有新集数仍会提醒"
        @click="resetUpdateState()"
      >
        重置更新态
      </button>
      <button
        class="ml-auto rounded-md bg-card px-3 py-1.5 text-[11px] text-ink-2 transition hover:bg-card-hover hover:text-ink disabled:opacity-40 max-sm:px-3.5 max-sm:py-2"
        :disabled="checking"
        @click="checkUpdates()"
      >
        {{ checking ? '检查中…' : '检查更新' }}
      </button>
    </div>

    <div v-if="isEmpty" class="py-24 text-center max-sm:py-16">
      <div class="text-3xl opacity-40">⭐</div>
      <p class="mt-3 text-sm text-ink-2">还没有收藏</p>
      <p class="mt-1 text-xs text-ink-3">在详情页点「收藏」，就会记在这里</p>
      <RouterLink
        to="/"
        class="mt-5 inline-block rounded-md bg-card px-4 py-2 text-sm hover:bg-card-hover"
      >
        回首页
      </RouterLink>
    </div>

    <ul v-else class="poster-grid mt-6" :class="selectMode ? 'pb-24' : ''" :style="colsStyle(cols)">
      <li
        v-for="it in sortedItems"
        :key="`${it.site}|${it.vod_id}`"
        :data-fav-key="`${it.site}|${it.vod_id}`"
        class="group cursor-pointer rounded-lg"
        tabindex="0"
        role="button"
        :aria-label="it.vod_name"
        @click="selectMode ? toggleSelect(it) : open(it)"
      >
        <div class="relative overflow-hidden rounded-lg bg-elevated aspect-[2/3]">
          <PosterImage
            :src="it.vod_pic || ''"
            :alt="it.vod_name"
            img-class="zoom-media"
          />
          <div
            class="pointer-events-none absolute inset-0 bg-gradient-to-t from-black/70 via-transparent to-transparent zoom-fade"
          />
          <!--
            有更新：收藏之后源站的 remarks 变了。点进去即视为已读。
            ★ 角标保持窄（只有「有更新」四个字）：右上角是「取消收藏」按钮
              （触屏常显，28–32px），角标一旦加宽就会压住它（实测截图）。
            ★ 新增集数 `+N` 放**右下角**（那里空着），与左下的集数角签分开。
          -->
          <span
            v-if="updated.has(`${it.site}|${it.vod_id}`)"
            class="absolute left-1.5 top-1.5 rounded bg-hot px-1.5 py-0.5 text-[10px] font-medium text-on-hot shadow"
            :title="updateTitle(it)"
          >
            有更新
          </span>
          <!-- 封面上压的是海报画面，文字固定白色系（浅色主题的 text-ink 是深灰） -->
          <!-- 选中模式：右上角换成勾选圈（删除按钮先藏，避免两个按钮叠在同一个角） -->
          <span
            v-if="selectMode"
            class="absolute right-1.5 top-1.5 grid h-7 w-7 place-items-center rounded-full border-2 text-[13px] font-bold max-sm:h-8 max-sm:w-8"
            :class="
              selected.has(`${it.site}|${it.vod_id}`)
                ? 'border-accent bg-accent text-on-accent'
                : 'border-white/70 bg-black/40 text-transparent'
            "
          >
            ✓
          </span>
          <button
            v-if="!selectMode"
            class="absolute right-1.5 top-1.5 grid h-7 w-7 place-items-center rounded-full bg-black/60 text-white/80 opacity-0 transition hover:bg-hot/80 hover:text-on-hot group-hover:opacity-100 max-sm:h-10 max-sm:w-10 max-sm:bg-black/55 max-sm:opacity-100"
            title="取消收藏"
            @click="drop(it, $event)"
          >
            <svg
              class="h-3.5 w-3.5"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              stroke-width="2.5"
            >
              <path d="M18 6 6 18M6 6l12 12" />
            </svg>
          </button>
          <span
            v-if="it.vod_remarks"
            class="poster-badge"
            :class="isScoreRemarks(it.vod_remarks) ? 'poster-badge--score poster-badge--after-action' : ''"
          >
            {{ it.vod_remarks }}
          </span>
          <!-- 新增集数：右下角（那里空着，不与取消收藏按钮/集数角签打架） -->
          <span
            v-if="deltaText(it)"
            class="absolute bottom-1.5 right-1.5 rounded bg-hot px-1.5 py-0.5 text-[10px] font-medium text-on-hot shadow"
            :title="updateTitle(it)"
          >
            {{ deltaText(it) }}
          </span>
        </div>
        <p class="poster-title mt-2 truncate text-ink">{{ it.vod_name }}</p>
        <p
          class="mt-0.5 truncate text-[11px] text-ink-3"
          :class="siteMissing(it.site) ? 'italic opacity-70' : ''"
          :title="siteMissing(it.site) ? '该源不在当前配置里（收藏记录仍保留）' : it.site"
        >
          {{ siteNameOf(it.site, it.siteName) }}<template v-if="it.at"> · {{ fmtAgo(it.at) }}</template>
        </p>
      </li>
    </ul>

    <!--
      批量操作条（2026-11-30）：选中模式才出现，贴底但避开底部标签栏。
      全选 / 删除(N) / 退出 三个动作，与相册类的多选一致。
    -->
    <div
      v-if="selectMode"
      class="fixed inset-x-0 bottom-0 z-40 flex items-center gap-2 border-t border-line bg-card/95 px-4 py-3 backdrop-blur-xl"
      :style="{
        paddingBottom: 'calc(0.75rem + env(safe-area-inset-bottom))',
        marginBottom: 'var(--tabbar-clear, 0px)',
      }"
    >
      <button
        type="button"
        class="rounded-md bg-card px-3 py-2 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink"
        @click="selectAll"
      >
        {{ selected.size === items.length ? '取消全选' : '全选' }}
      </button>
      <span class="text-xs text-ink-3">已选 {{ selected.size }} 部</span>
      <button
        type="button"
        class="ml-auto rounded-md bg-hot/90 px-4 py-2 text-sm font-medium text-on-hot transition hover:bg-hot disabled:opacity-40"
        :disabled="!selected.size"
        @click="removeSelected"
      >
        删除{{ selected.size ? `(${selected.size})` : '' }}
      </button>
    </div>
  </div>
</template>
