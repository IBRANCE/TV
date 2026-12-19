<script setup lang="ts">
import { ref } from 'vue'
import TileSelect from '@/components/common/TileSelect.vue'
import ToggleSwitch from '@/components/common/ToggleSwitch.vue'
import { fetchPolicy, savePolicy } from '@/api'
import { controlCache, listCache } from '@/api/library'
import { confirmDialog } from '@/composables/useConfirm'
import { prefs, update } from './prefsState'
import { fmtBytes } from './common'
import { danmakuQuotaMb, danmakuEvictMode, dmQuotaMsg } from './policyState'



// cacheDays 已移除：全仓只有设置页读写它，没有任何代码消费（死控件）。
// prefs.ts 里仍保留字段，只为兼容老数据，不再暴露到界面。
const historyOptions = [10, 30, 50, 100].map((v) => ({ value: v, label: `${v} 条` }))

/** 「存储」区的本机缓存清理（HTTP 缓存 / sessionStorage，不动观看历史与设置） */
const localCacheMsg = ref('')
/**
 * 清掉**可再生的**那部分：Cache Storage（海报、脚本等 HTTP 缓存）
 * 与 sessionStorage（本标签页的临时状态）。
 *
 * ★ 绝不能碰 `meow.history.list` —— 那是观看历史，不是缓存。
 *   早先这行就在里面，于是「清空本地缓存」会静默删掉全部观看进度，
 *   而旁边「恢复默认设置」却写着"观看历史不会删除"，两个按钮的语义正好相反。
 *   （用户报「这些功能都有用吗」时查出来的。）
 */
function clearLocalCache() {
  try {
    sessionStorage.clear()
  } catch {
    /* 忽略 */
  }
  /*
   * ★ CacheStorage 只在安全上下文（https / localhost）存在。
   *   TV 壳里页面是 http://meow.local，`caches` 是 undefined ——
   *   原来写 `caches?.keys?.then(...)`，可选链让整行变成 undefined，
   *   但**提示照样说"已清空"**，用户以为清了其实什么都没动
   *   （点过的人会觉得这个按钮是假的）。
   *   这里区分两种情况，把真实结果告诉用户。
   */
  const hasCacheApi = typeof caches !== 'undefined' && typeof caches.keys === 'function'
  if (hasCacheApi) {
    void caches
      .keys()
      .then((ks) => Promise.all(ks.map((k) => caches.delete(k))))
      .catch(() => undefined)
      .then(() => {
        localCacheMsg.value = '本地缓存已清空（观看历史与设置都保留）'
      })
  } else {
    localCacheMsg.value = '已清空临时数据；HTTP 缓存由电视自己管理（此环境无 CacheStorage）'
  }
}

// ---------------------------------------------------------------- 离线缓存
//
// 目标是**断网可看**而不是省流量：分片与清单都落在后端数据目录，
// 清单里的引用改成同目录相对文件名（断网时没有服务端能拼前缀）。
const cacheBytes = ref(0)
const danmakuBytes = ref<number | null>(null)
const danmakuCount = ref(0)
/** 配额（GB）。0 = 不限制。后端 policy.json 的 cacheQuotaGb */
const cacheQuotaGb = ref(8)
/** lru = 超了自动删最久没看的；off = 只提示不删 */
const cacheEvictMode = ref<'lru' | 'off'>('lru')
/**
 * 淘汰策略选项（给 TileSelect 用，与其他设置项同一套磁贴视觉）。
 *
 * ★ 文案必须 ≤ 5 字（2026-11-02 实测）：存储区的磁贴是 4 列网格，
 *   TV 视口（1138 CSS）下每块只有 **193px**，去掉面板内边距和箭头后，
 *   「超限时」这个标题只剩 ~110px 给值。原来写「自动删最久没看的」（9 字，
 *   实测 148px）会把标题挤成 0 宽（磁贴上只剩值，看不出选的是什么）。
 *   含义由下面那段说明补全："超出后按「最久没看过」淘汰…"。
 */
const evictModeOptions = [
  { value: 'lru', label: '自动删最旧' },
  { value: 'off', label: '只提示不删' },
]

/** 缓存实际落盘目录，用于告诉用户"存在哪" */
const cacheDir = ref('')
/**
 * policy.json 里 cacheDir 的原始值。
 *
 * 与 `cacheDir`（**已解析**的绝对路径）是两个东西：用户要编辑的是 policy 值，
 * 展示"实际落在哪"的是解析后的路径。混用会让输入框里出现后端拼好的绝对路径，
 * 一保存就把相对路径写成了死路径。
 */
const cacheDirPolicy = ref('')
/** policy 的 cacheDir 与进程内已解析根不一致 → 改了还没重启 */
const cacheDirReloadRequired = ref(false)
const cacheCfgMsg = ref('')
/** 缓存位置的保存结果单独一条：复用 cacheCfgMsg 会把它显示在配额那一行，用户找不到 */
const cacheDirMsg = ref('')

async function loadCache() {
  const r = await listCache()
  cacheBytes.value = r.totalBytes || 0
  danmakuBytes.value = typeof r.danmakuBytes === 'number' ? r.danmakuBytes : null
  danmakuCount.value = r.danmakuCount || 0
  if (typeof r.quotaBytes === 'number') {
    cacheQuotaGb.value = Math.round((r.quotaBytes / 1024 ** 3) * 10) / 10
  }
  if (r.evictMode === 'off' || r.evictMode === 'lru') cacheEvictMode.value = r.evictMode
  if (typeof r.cacheDir === 'string') cacheDir.value = r.cacheDir
  if (typeof r.cacheDirPolicy === 'string') cacheDirPolicy.value = r.cacheDirPolicy
  cacheDirReloadRequired.value = !!r.cacheDirReloadRequired
}

/**
 * 保存配额与淘汰模式。
 *
 * 写进 policy.json（后端 VideoCache.quotaBytes() / evictMode() 每次读它），
 * 所以要连同现有 policy 一起提交，不能只发这两个字段——会把别的设置冲掉。
 */
async function saveCacheConfig() {
  cacheCfgMsg.value = ''
  try {
    const cur = await fetchPolicy()
    await savePolicy({
      ...cur,
      cacheQuotaGb: Number(cacheQuotaGb.value) || 0,
      cacheEvictMode: cacheEvictMode.value,
    })
    cacheCfgMsg.value = '已保存'
    await loadCache()
  } catch (e) {
    cacheCfgMsg.value = e instanceof Error ? e.message : '保存失败'
  }
}

/**
 * 保存弹幕配额与淘汰模式（policy.json 的 danmakuCacheQuotaMb /
 * danmakuCacheEvictMode）。
 *
 * 与 saveCacheConfig 同样必须先读现有 policy 再合并写回 —— 只发这两个
 * 字段会把 danmakuApi / danmakuOrder / 搜索缓存时长等一起冲掉。
 */
async function saveDanmakuQuota() {
  dmQuotaMsg.value = ''
  try {
    const cur = await fetchPolicy()
    await savePolicy({
      ...cur,
      danmakuCacheQuotaMb: Number(danmakuQuotaMb.value) || 0,
      danmakuCacheEvictMode: danmakuEvictMode.value,
    })
    dmQuotaMsg.value = '已保存'
    await loadCache()
  } catch (e) {
    dmQuotaMsg.value = e instanceof Error ? e.message : '保存失败'
  }
}

/**
 * 保存缓存目录。
 *
 * 相对路径按**数据目录**解析（不是进程 cwd），所以填 `mnt/cache` 是可移植的写法；
 * 绝对路径（`D:\\meow-cache`）也能用，PC 端 C 盘小的时候是唯一出路。
 * 后端只在启动时解析一次根目录，保存后必须重启才生效——所以保存成功要
 * 明确告诉用户，并在 reloadRequired 为真时持续显示提示。
 */
async function saveCacheDir() {
  cacheDirMsg.value = ''
  try {
    const cur = await fetchPolicy()
    await savePolicy({ ...cur, cacheDir: cacheDirPolicy.value.trim() })
    cacheDirMsg.value = '已保存（需重启后端才生效）'
    // 重新拉一次：让 reloadRequired / policy 值都来自后端，而不是本地猜
    await loadCache()
  } catch (e) {
    cacheDirMsg.value = e instanceof Error ? e.message : '保存失败'
  }
}

/** 存储区的清理结果提示。不能叫 danmakuMsg：那一个属于「弹幕源」小节 */
const dmCacheMsg = ref('')

/**
 * 清弹幕缓存。
 *
 * <p>为什么要给入口：弹幕缓存原来只做"读过期不命中"，文件本身永不删除。
 * OECT 上实测攒到 23 个文件 / 22MB，用户既看不到也清不掉。
 *
 * <p>两个档位：过期（默认，30 天）与全部。默认给"只清过期"——
 * 清全部会把昨天刚缓存、今晚火车上要看的弹幕一起删掉。
 */
async function clearDanmakuCache(all: boolean) {
  if (all && !(await confirmDialog('清空全部弹幕缓存？离线播放时会重新联网抓取，断网则没有弹幕。', { danger: true })))
    return
  dmCacheMsg.value = ''
  try {
    const r = await controlCache('clearDanmaku', [], all ? 'all' : 'expired')
    dmCacheMsg.value = r.removed
      ? `已清除 ${r.removed} 个（剩 ${fmtBytes(r.bytes || 0)}）`
      : '没有可清理的弹幕'
    await loadCache()
  } catch (e) {
    dmCacheMsg.value = e instanceof Error ? e.message : '清理失败'
  }
}

void loadCache()
</script>

<template>
      <div class="set-head">
        <slot name="title" />
        <span class="set-hint">离线缓存 · 观看记录</span>
        <div class="set-actions flex items-center gap-2 text-[11px] text-ink-3">
          <span>共 {{ fmtBytes(cacheBytes) }}</span>
          <button
            class="rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover"
            @click="loadCache" data-testid="settings-storage-refresh"
          >
            刷新
          </button>
        </div>
      </div>
      <div class="set-sub">
        <span class="font-medium text-ink-2">离线缓存</span>
        <span>断网也能看完一集；分片落在后端数据目录</span>
      </div>
      <p class="text-[11px] leading-relaxed text-ink-3">
        断网也能看完一集：分片与清单都在后端数据目录，地址改成同目录相对路径。
      </p>


      <!-- 配额与淘汰：后端早支持（policy.json 的 cacheQuotaGb / cacheEvictMode），
           但界面上一直没入口，用户被静默删片时完全不知道原因 -->
      <div class="mt-3 rounded-md bg-field px-3 py-2.5">
        <div class="set-grid max-sm:grid-cols-1">
          <!--
            配额用磁贴包裹：原来是"裸 input + GB 字样"挤在行内，
            与设置页其他控件（都是整块磁贴）在高度和点击区上都不一致。
          -->
          <div class="tile">
            <span class="truncate text-[15px] text-ink">缓存配额</span>
            <span class="ml-auto flex shrink-0 items-center gap-1.5">
              <input
                v-model.number="cacheQuotaGb" data-testid="settings-storage-video-quota"
                type="number"
                min="0"
                step="1"
                class="num-field w-14 rounded border border-line bg-card-sunken px-1.5 py-0.5 text-right text-[13px] text-ink outline-none focus:border-accent/60"
                title="0 表示不限制"
              />
              <span class="text-[13px] text-ink-2">GB</span>
            </span>
          </div>
          <TileSelect
            :model-value="cacheEvictMode"
            label="超限时"
            :options="evictModeOptions"
            @update:model-value="(v) => (cacheEvictMode = v as 'lru' | 'off')"
          />
        </div>
        <div class="mt-2 flex flex-wrap items-center gap-2">
          <button
            class="rounded-md bg-card px-3 py-1 text-xs transition hover:bg-card-hover"
            @click="saveCacheConfig"
          >
            保存
          </button>
          <span v-if="cacheCfgMsg" class="text-[11px] text-ok">{{ cacheCfgMsg }}</span>
        </div>
        <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
          配额填 <code class="rounded bg-card px-1">0</code> 表示不限制；超限时删最久没播放的，
          正在看的不会被删。
          <template v-if="cacheDir"><br />实际目录：<code class="text-ink-2 break-all">{{ cacheDir }}</code></template>
        </p>
      </div>

      <!-- 追剧自动下载（2026-12-14）：应用开着时，对勾选了自动的收藏剧自动下"收藏后新增"的集。
           能力走前端定时，没有后台常驻，彻底退出后不下载 —— 这里写清楚，别让用户误解。 -->
      <div class="mt-2 rounded-md bg-field px-3 py-2.5">
        <div class="set-sub">
          <span class="font-medium text-ink-2">追剧自动下载</span>
          <span>应用开着时，自动下载收藏剧新增的集</span>
          <label class="ml-auto flex items-center gap-2 text-[11px] text-ink-3">
            <span>{{ prefs.autoCacheNewEps ? '开' : '关' }}</span>
            <ToggleSwitch
              :model-value="prefs.autoCacheNewEps"
              label="追剧自动下载"
              @update:model-value="(v) => update('autoCacheNewEps', v)"
            />
          </label>
        </div>
        <div class="mt-2 flex flex-wrap items-center gap-2">
          <span class="text-xs text-ink-3">每天最多</span>
          <input
            :value="prefs.autoCacheDailyCap"
            type="number"
            min="1"
            max="50"
            step="1"
            class="num-field w-14 rounded border border-line bg-card-sunken px-1.5 py-0.5 text-right text-[13px] text-ink outline-none focus:border-accent/60"
            @change="update('autoCacheDailyCap', Math.min(50, Math.max(1, Math.round(Number(($event.target as HTMLInputElement).value) || 5))))"
          />
          <span class="text-xs text-ink-3">集</span>
          <span v-if="!prefs.autoCacheNewEps" class="text-[11px] text-ink-3">（开启后生效）</span>
        </div>
        <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
          只在应用开着（含托盘）时检查；彻底退出应用后不会下载。只下"收藏之后新增"的集，已缓存和需解析器的集会跳过。
        </p>
      </div>

      <!-- 缓存位置：policy.json 的 cacheDir。
           后端只在启动时解析一次（允许中途换盘会让一集的分片散落两个目录），
           所以这里的保存按钮只写配置，「改后需重启后端生效」必须写在界面上 -->
      <div class="mt-2 rounded-md bg-field px-3 py-2.5">
        <div class="flex flex-wrap items-center gap-2">
          <span class="w-16 shrink-0 text-xs text-ink-3">缓存位置</span>
          <!--
            这里刻意**不**套磁贴：磁贴是"标签 + 值"的双栏结构，
            留给路径的宽度不够（实测同类磁贴值区约 45% 宽），
            而路径通常 20+ 字符，塞进去只能看到 `D:\meow-ca…`。
            统一的是配色与圆角，不是结构。
          -->
          <input
            v-model="cacheDirPolicy"
            placeholder="留空 = 数据目录下 cache/video"
            class="min-w-[16rem] max-sm:min-w-[10rem] flex-1 rounded-md border border-line bg-card-sunken px-2.5 py-1.5 font-mono text-xs text-ink outline-none transition placeholder:text-ink-3 focus:border-accent"
            title="相对路径按后端数据目录解析（如 mnt/cache）；也可以填绝对路径（如 D:\meow-cache）"
            @keyup.enter="saveCacheDir"
          />
          <button
            class="rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover"
            @click="saveCacheDir" data-testid="settings-storage-cache-dir-save"
          >
            保存
          </button>
          <!-- 后端明确告知"改了但没生效"，这一刻必须可见，否则用户会对着"改了没变"猜 -->
          <span v-if="cacheDirReloadRequired" class="text-[11px] text-warn">需重启后端生效</span>
          <span v-if="cacheDirMsg" class="text-[11px] text-ok">{{ cacheDirMsg }}</span>
        </div>
        <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
          相对路径按后端数据目录解析，也可填绝对路径。改后需重启后端生效。
        </p>
      </div>

      <!--
        ★ 原来这里是逐集的缓存清单（「我不是大师 1 / 已就绪 / 366 MB / 删除」）。
        2026-10-30 用户要求删掉：「不应该显示清单明细吧，显示当前占用就行了吧」。
        理由成立——管理的入口已经在「我的缓存」页（海报墙 → 详情 → 选集），
        设置页再列一份是两套界面管一件事，而且一部长剧能把这一屏铺满。
        这里只保留**汇总**：视频缓存、弹幕缓存各占多少。
      -->
      <div class="mt-2 grid grid-cols-1 gap-2 sm:grid-cols-2">
        <div class="tile">
          <span class="truncate text-[15px] text-ink">视频缓存</span>
          <span class="ml-auto shrink-0 text-[13px] tabular-nums text-ink-2">
            {{ fmtBytes(cacheBytes) }}
            <template v-if="cacheQuotaGb > 0" class="text-ink-3">
              / {{ cacheQuotaGb }} GB
            </template>
          </span>
        </div>
        <div class="tile">
          <span class="shrink-0 text-[15px] text-ink">后端弹幕缓存</span>
          <span class="ml-auto shrink-0 text-[13px] tabular-nums text-ink-2">
            {{ fmtBytes(danmakuBytes) }}<template v-if="danmakuCount" class="text-ink-3"> · {{ danmakuCount }} 集</template>
          </span>
          <template v-if="danmakuBytes !== null">
            <button
              class="ml-2 shrink-0 rounded px-1.5 py-0.5 text-[11px] text-ink-3 transition hover:bg-card-hover hover:text-ink"
              title="只删超过 30 天没动过的"
              @click="clearDanmakuCache(false)" data-testid="settings-storage-danmaku-clear-expired"
            >
              清过期
            </button>
            <button
              class="shrink-0 rounded px-1.5 py-0.5 text-[11px] text-ink-3 transition hover:bg-card-hover hover:text-hot"
              @click="clearDanmakuCache(true)" data-testid="settings-storage-danmaku-clear-all"
            >
              全清
            </button>
          </template>
        </div>
      </div>

      <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
        <template v-if="danmakuBytes === null">
          当前后端版本还不汇报弹幕缓存占用（升级后端插件后可见）。
        </template>
        <template v-else>
          缓存一集会顺带存弹幕，断网也能看；弹幕缓存不占配额，30 天没播放会被清理。
        </template>
        <span v-if="dmCacheMsg" class="ml-1 text-ink-2">{{ dmCacheMsg }}</span>
      </p>

      <!--
        弹幕配额与淘汰：照搬上面视频缓存的那套（policy.json 的
        danmakuCacheQuotaMb / danmakuCacheEvictMode）。
        之前弹幕缓存只有 30 天 TTL，而 TTL 只在**读**时判断、文件永不删
        ——一季 30 集约 42MB，攒几个月没人清理。

        ★ 必须放在上面那个汇总网格**外面**（2026-11-02 踩过）：原来它被写在
          `grid sm:grid-cols-2` 内部，先占掉一列、再按自身的 4 列切分，
          每个磁贴只剩 ~95px —— 200MB 的数字被输入框裁掉、下拉框的
          "自动删最久没看的"直接溢出，看着像样式坏了。
      -->
      <div class="set-grid mt-2 max-sm:grid-cols-1">
        <div class="tile">
          <span class="truncate text-[15px] text-ink">弹幕配额</span>
          <span class="ml-auto flex shrink-0 items-center gap-1.5">
            <input
              v-model.number="danmakuQuotaMb" data-testid="settings-storage-danmaku-quota"
              type="number"
              min="0"
              step="50"
              class="num-field w-14 rounded border border-line bg-card-sunken px-1.5 py-0.5 text-right text-[13px] text-ink outline-none focus:border-accent/60"
              title="0 表示不限制"
            />
            <span class="text-[13px] text-ink-2">MB</span>
          </span>
        </div>
        <TileSelect
          :model-value="danmakuEvictMode"
          label="超限时"
          :options="evictModeOptions"
          @update:model-value="(v) => (danmakuEvictMode = v as 'lru' | 'off')"
        />
      </div>
      <div class="mt-2 flex flex-wrap items-center gap-2">
        <button
          class="rounded-md bg-card px-3 py-1 text-xs transition hover:bg-card-hover"
          @click="saveDanmakuQuota"
        >
          保存
        </button>
        <span v-if="dmQuotaMsg" class="text-[11px] text-ok">{{ dmQuotaMsg }}</span>
      </div>
      <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
        弹幕配额填 <code class="rounded bg-card px-1">0</code> 表示不限制。
        超出后按「最久没看过」淘汰——每次命中缓存都会刷新访问时间，
        <b>正在播放的那一集永远不会被删</b>。
      </p>

      <!-- ── 本机缓存 ──
           海报/脚本等 HTTP 缓存与 sessionStorage，可再生；不动观看历史与设置。 -->
      <div class="set-sub mt-3 border-t border-line pt-3">
        <span class="font-medium text-ink-2">本机缓存</span>
        <span>海报/脚本等可再生数据；观看历史与设置都保留</span>
      </div>
      <div class="mt-2 flex flex-wrap items-center gap-2">
        <button
          class="rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover"
          @click="clearLocalCache" data-testid="settings-storage-clear-local"
        >
          清空本地缓存
        </button>
        <span class="text-[11px] text-ink-3">只清海报/脚本缓存，历史和设置都保留</span>
      </div>
      <p
        v-if="localCacheMsg"
        class="mt-1.5 text-[11px] text-ink-2"
      >
        {{ localCacheMsg }}
      </p>

      <!-- ── 观看记录 ──
           从原「浏览与搜索」搬来：这是"留多久"，属于存储不属搜索 -->
      <div class="set-sub mt-3">
        <span class="font-medium text-ink-2">观看记录</span>
        <span>保留多久、超了怎么裁</span>
      </div>
      <div class="set-grid">
        <TileSelect
          :model-value="prefs.historyLimit"
          label="历史记录条数"
          :options="historyOptions"
          @update:model-value="(v) => update('historyLimit', Number(v))"
        />
      </div>
      <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
        超出后最旧的记录会被丢弃；「片头片尾标记」单独存放，不受这个上限影响。
      </p>


</template>
