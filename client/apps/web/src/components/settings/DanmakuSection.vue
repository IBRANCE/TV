<script setup lang="ts">
import { computed, ref } from 'vue'
import TileSelect from '@/components/common/TileSelect.vue'
import { getPrefs, setDanmakuDensity, setDanmakuTuning, type Prefs } from '@/stores/prefs'
import { prefs, update } from './prefsState'
import { onOff, fmtBytes } from './common'
import { danmakuApi, danmakuTencent, orderFirst, prefetchOn, prefetchLead, danmakuSaving, danmakuMsg, saveDanmakuApi } from './policyState'



/** 切密度档位：一次性写好时长 + 区域 */
function pickDensity(d: string | number) {
  if (d === 'custom') return // 自定义只作为状态显示，不可主动选择
  prefs.value = setDanmakuDensity(String(d) as Prefs['danmakuDensity'])
}

/** 手改速度/区域：档位自动降级为 custom，避免显示与实际不符 */
function tuneDanmaku(patch: { duration?: number; area?: number }) {
  prefs.value = setDanmakuTuning(patch)
}

const scaleOptions = [0.8, 1, 1.2, 1.4].map((v) => ({
  value: v,
  label: v === 1 ? '标准' : `${Math.round(v * 100)}%`,
}))
const opacityOptions = [1, 0.9, 0.75, 0.5].map((v) => ({
  value: v,
  label: v === 1 ? '不透明' : `${Math.round(v * 100)}%`,
}))
const durationOptions = [8, 10, 12, 15, 20].map((v) => ({ value: v, label: `${v} 秒` }))
const areaOptions = [0.4, 0.55, 0.7, 0.85, 1].map((v) => ({
  value: v,
  label: v === 1 ? '全屏' : `${Math.round(v * 100)}%`,
}))

/**
 * 弹幕密度档位。
 *
 * 这是「时长 + 区域」的预设组合——两者耦合，单看某一个数看不出
 * 结果，打包成档位用户才好选。数值是拿真实剧集数据反推的。
 * custom 表示用户手改过高级项，此时档位显示为"自定义"。
 */
const densityOptions = [
  { value: 'sparse', label: '稀疏', hint: '节奏舒缓，不挡画面' },
  { value: 'standard', label: '标准', hint: '默认，与以往一致' },
  { value: 'dense', label: '密集', hint: '尽量多显示，飞得更快' },
  { value: 'custom', label: '自定义', hint: '手动调过速度或区域' },
]

const dmOnOff = computed({
  get: () => (prefs.value.danmaku ? 'on' : 'off'),
  set: (v: string) => update('danmaku', v === 'on'),
})

// ---------------------------------------------------------------- 弹幕屏蔽词
const dmBlockInput = ref(getPrefs().danmakuBlock || '')
const dmBlockMsg = ref('')

/**
 * 保存屏蔽词。
 *
 * <p>写进 prefs 而不是只存组件里：屏蔽词是跨集生效的偏好，
 * 存组件里换一集就回默认了（用户会以为"设了没用"）。
 */
function saveDmBlock() {
  const v = dmBlockInput.value.trim()
  if (v === (getPrefs().danmakuBlock || '')) return
  update('danmakuBlock', v)
  dmBlockMsg.value = '已保存'
  window.setTimeout(() => (dmBlockMsg.value = ''), 2000)
}

// 本地弹幕（IndexedDB）：后端磁盘缓存在 Web 部署时够不着——窄屏断网连不上服务器。
// 这份落在浏览器里才是真离线。
const dmLocal = ref({ entries: 0, bytes: 0 })
const dmLocalMsg = ref('')

async function loadDmLocal() {
  const { localDanmakuStats } = await import('@/components/player/danmakuStore')
  dmLocal.value = await localDanmakuStats()
}

async function clearDmLocal() {
  const { clearLocalDanmaku } = await import('@/components/player/danmakuStore')
  const n = await clearLocalDanmaku()
  dmLocalMsg.value = `已清除 ${n} 集`
  await loadDmLocal()
}

void loadDmLocal()
</script>

<template>
      <div class="set-head">
        <slot name="title" />
        <span class="set-hint">显示效果本地生效 · 源地址由后端使用</span>
      </div>

      <div class="set-sub">
        <span class="font-medium text-ink-2">弹幕显示</span>
        <span>只在播放页生效，不改源站数据</span>
      </div>
      <div class="set-grid">
        <TileSelect v-model="dmOnOff" data-testid="settings-danmaku-toggle" label="弹幕" :options="onOff" />
        <TileSelect
          :model-value="prefs.danmakuScale"
          label="弹幕字号"
          :options="scaleOptions"
          @update:model-value="(v) => update('danmakuScale', Number(v))"
        />
        <TileSelect
          :model-value="prefs.danmakuOpacity"
          label="弹幕透明度"
          :options="opacityOptions"
          @update:model-value="(v) => update('danmakuOpacity', Number(v))"
        />
        <TileSelect
          :model-value="prefs.danmakuDensity"
          label="弹幕密度"
          :options="densityOptions"
          @update:model-value="pickDensity"
        />
        <TileSelect
          :model-value="prefs.danmakuDuration"
          label="弹幕速度"
          :options="durationOptions"
          @update:model-value="(v) => tuneDanmaku({ duration: Number(v) })"
        />
        <TileSelect
          :model-value="prefs.danmakuArea"
          label="弹幕区域"
          :options="areaOptions"
          @update:model-value="(v) => tuneDanmaku({ area: Number(v) })"
        />
      </div>
      <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
        密度是一组预设（滚动时长 + 显示区域），改下面两项任一项会自动变成「自定义」。
      </p>

      <!-- 屏蔽词：弹幕里最常见的是引战和刷屏，给用户一个自救手段 -->
      <div class="mt-3 border-t border-line pt-3">
        <div class="set-sub">
          <span class="font-medium text-ink-2">屏蔽词</span>
          <span>逗号或换行分隔，命中即不显示</span>
        </div>
        <textarea
          v-model="dmBlockInput" data-testid="settings-danmaku-block-input"
          rows="2"
          placeholder="例如：引战词, 剧透, 广告"
          class="w-full resize-y rounded-md border border-line bg-field px-3 py-2 text-sm text-ink outline-none focus:border-accent/60"
          @blur="saveDmBlock"
        />
        <div class="mt-1.5 flex items-center gap-2">
          <button
            class="rounded-md bg-card px-3 py-1 text-xs transition hover:bg-card-hover"
            @click="saveDmBlock" data-testid="settings-danmaku-block-save"
          >
            保存
          </button>
          <span class="text-[11px] text-ink-3">
            另外自动过滤纯符号和 1.5 秒内重复刷屏的弹幕
          </span>
          <span v-if="dmBlockMsg" class="text-[11px] text-ok">{{ dmBlockMsg }}</span>
        </div>
      </div>

      <!-- 源：这才是真正决定「弹幕从哪来」的配置，放在显示项之后 -->
      <div class="mt-3 border-t border-line pt-3">
        <div class="set-sub">
          <span class="font-medium text-ink-2">来源</span>
          <span>留空 = 内置直连（爱奇艺 + 腾讯）→ 兜底公共站</span>
        </div>
        <!-- 单行：输入框吃掉剩余宽度，右侧固定「腾讯」勾选 + 保存。
             地址是单行值，用 textarea 两行纯属浪费竖向空间，
             也让保存按钮与勾选飘到下一行、和别处按钮不在一条基线上。 -->
        <div class="flex flex-wrap items-center gap-2.5">
          <span class="w-16 shrink-0 text-xs text-ink-3">弹幕 API</span>
          <input
            v-model="danmakuApi" data-testid="settings-danmaku-api-input"
            type="text"
            placeholder="留空则用内置源；装 danmu_api（本地插件/自建）后会自动填入"
            class="min-w-[16rem] max-sm:min-w-[10rem] flex-1 rounded-md border border-line bg-field px-2.5 py-1.5 font-mono text-xs text-ink outline-none transition placeholder:text-ink-3 focus:border-accent"
          />
          <label class="flex shrink-0 cursor-pointer items-center gap-1.5 text-xs text-ink-2">
            <input v-model="danmakuTencent" data-testid="settings-danmaku-tencent" type="checkbox" class="accent-accent" />
            腾讯自动抓取
          </label>
          <button
            class="shrink-0 rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover focus-visible:outline focus-visible:outline-2 focus-visible:outline-accent/60 disabled:opacity-40"
            :disabled="danmakuSaving"
            @click="saveDanmakuApi" data-testid="settings-danmaku-api-save"
          >
            {{ danmakuSaving ? '保存中…' : '保存' }}
          </button>
          <span v-if="danmakuMsg" class="shrink-0 text-[11px] text-ok">{{ danmakuMsg }}</span>
        </div>

        <!--
          自动播放的降级顺序（policy.json 的 danmakuOrder）。
          用户原话：「danmu_api 出的爱奇艺、腾讯等弹幕更准确」——
          它覆盖 20+ 平台、分集映射更全；而内置直连是官方原始数据、
          但只覆盖两个平台。谁先谁后不该写死。
        -->
        <div class="mt-2 flex flex-wrap items-center gap-2">
          <span class="w-16 shrink-0 text-xs text-ink-3">自动抓取</span>
          <div class="flex shrink-0 gap-1.5">
            <button
              class="rounded-md px-2.5 py-1 text-xs transition"
              :class="
                orderFirst === 'builtin'
                  ? 'bg-accent font-medium text-on-accent'
                  : 'bg-white/8 text-ink-2 hover:bg-white/14'
              "
              @click="orderFirst = 'builtin'"
            >
              内置直连优先
            </button>
            <button
              class="rounded-md px-2.5 py-1 text-xs transition"
              :class="
                orderFirst === 'aggregator'
                  ? 'bg-accent font-medium text-on-accent'
                  : 'bg-white/8 text-ink-2 hover:bg-white/14'
              "
              @click="orderFirst = 'aggregator'"
            >
              弹幕 API 优先
            </button>
          </div>
        </div>

        <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
          「弹幕 API 优先」适合装了 danmu_api：覆盖 20+ 平台，分集更准；连不上会自动回落到内置源。
          关闭「腾讯自动抓取」后，腾讯只在手动搜索里出现。
        </p>
        <p
          v-if="danmakuApi.trim() && orderFirst === 'builtin'"
          class="mt-1.5 text-[11px] leading-relaxed text-warn"
        >
          已填 API，但当前是「内置直连优先」：首播仍先用内置源。想优先用 API 请切到「弹幕 API 优先」。
        </p>

        <!--
          下集弹幕预取（policy.json 的 danmakuPrefetch / danmakuPrefetchLead）。
          触发公式：min(片尾标记, 时长) - 提前量。
          用户原话：「下集预取可以在当前集片尾或标记片尾的前几分钟抓取」。
        -->
        <div class="mt-2.5 flex flex-wrap items-center gap-2">
          <span class="w-16 shrink-0 text-xs text-ink-3">下集预取</span>
          <label class="flex shrink-0 cursor-pointer items-center gap-1.5 text-xs text-ink-2">
            <input v-model="prefetchOn" type="checkbox" class="accent-accent" />
            片尾前预抓
          </label>
          <label
            class="flex shrink-0 items-center gap-1.5 text-xs"
            :class="prefetchOn ? 'text-ink-2' : 'text-ink-3/50'"
          >
            提前
            <input
              v-model.number="prefetchLead"
              type="number"
              min="10"
              max="3600"
              step="10"
              :disabled="!prefetchOn"
              class="w-16 rounded-md border border-line bg-field px-2 py-1 text-center font-mono text-xs text-ink outline-none transition focus:border-accent disabled:opacity-40"
            />
            秒
          </label>
        </div>
        <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
          片尾前提前抓下一集，切集不用等。内置源 60 秒够用；danmu_api 首次较慢，建议 180 秒。
        </p>
      </div>
      <!-- 本地弹幕：后端那份在 Web 部署时够不着，浏览器这份才是真离线 -->
      <div class="mt-3 rounded-md bg-field px-3 py-2.5">
        <div class="flex items-center gap-2">
          <span class="flex-1 text-xs text-ink-2">浏览器弹幕缓存</span>
          <span class="text-[11px] text-ink-3">
            {{ dmLocal.entries }} 集 · {{ fmtBytes(dmLocal.bytes) }}
          </span>
          <button
            class="rounded-md bg-card px-2.5 py-1 text-[11px] transition hover:bg-card-hover disabled:opacity-40"
            :disabled="!dmLocal.entries"
            @click="clearDmLocal" data-testid="settings-danmaku-local-clear"
          >
            清除
          </button>
        </div>
        <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
          播放过的弹幕会存在浏览器里，断网后仍能显示。后端那份（下面的「存储 → 后端弹幕缓存」）
          在 Web 部署时窄屏够不着，所以这份是断网看片的关键。
        </p>
        <p v-if="dmLocalMsg" class="mt-1 text-[11px] text-ok">{{ dmLocalMsg }}</p>
      </div>


</template>
