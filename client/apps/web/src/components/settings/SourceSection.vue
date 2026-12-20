<script setup lang="ts">
// 搜索与源分区（二期拆分）：约 900 行模板 + 站点明细/隐私/源配置历史弹层
// 整体搬自 SettingsView.vue，不改行为。状态在 sourceState.ts（跨域：连接区摘要、
// 父级 Escape 监听也从那里取）。跨区锚点跳转 gotoSelector 与帮助弹框 openHelp
// 仍由父级传入（nav/滚动与 helpOpen 都活在父级）。
import { useRouter } from 'vue-router'
import TileSelect from '@/components/common/TileSelect.vue'
import ToggleSwitch from '@/components/common/ToggleSwitch.vue'
import SourceConfigDialog from '@/components/common/SourceConfigDialog.vue'
import PrivacyDialog from '@/components/common/PrivacyDialog.vue'
import { apiBase } from '@/api'
import type { ImportConflict } from '@/api'
import type { Prefs } from '@/stores/prefs'
import { useAppStore } from '@/stores/app'
import { prefs, update } from './prefsState'
import { onOff } from './common'
import { cfgEgressHint } from './egressState'
import { sourceAutoCheck } from './policyState'
import {
  allVisibleSelected,
  advBusy,
  advMsg,
  backupFresh,
  batchSetDisabled,
  cacheTtlFields,
  cfgBackup,
  cfgBusy,
  cfgDiff,
  cfgHint,
  cfgJars,
  cfgMsg,
  cfgMsgOk,
  cfgPending,
  cfgPlanStale,
  cfgPreview,
  cfgReadPhase,
  cfgSummary,
  cfgUrl,
  clearNoise,
  clearSearchCacheNow,
  clearSel,
  closeSites,
  conflictOptions,
  conflictHint,
  cfgApplyLabel,
  depotActive,
  depotAgo,
  depotBusy,
  depotDlgEntries,
  depotElapsed,
  depotEntries,
  depotIndex,
  depotMsg,
  depotProbedAt,
  depotStale,
  depotDetached,
  depthLabel,
  disableAllVisible,
  doExport,
  doImportConfig,
  applySourceUpdate,
  doPreviewImport,
  exportBusy,
  exportMsg,
  exportOptions,
  exportPack,
  failedSkipCount,
  fillNoisePreset,
  filterAds,
  healthBusy,
  healthDetail,
  healthClass,
  healthLabel,
  healthMsg,
  healthMsgOk,
  diagBadge,
  diagClass,
  detailTip,
  probeBadge,
  probeBadgeTip,
  historyBusy,
  historyRemoving,
  importConflict,
  importDepotEntry,
  importMode,
  initSourceState,
  jsRuntime,
  cfgSkipped,
  showSites,
  sourceDlgOpen,
  sourceDlgTab,
  historyEntries,
  pickImportHistory,
  removeHistoryEntry,
  loadHealthDetail,
  loadSearchCacheStats,
  mergeBlocked,
  noiseCount,
  noiseInput,
  noiseMode,
  noiseModeOptions,
  noiseMsg,
  onCfgUrlInput,
  onPolicyCacheChange,
  onPrivacyChanged,
  openPrivacyDialog,
  openSourcePanel,
  openSourceProbe,
  packBusy,
  packList,
  packMsg,
  pendingRepoName,
  pendingFiltered,
  policyCacheSec,
  probeSelected,
  probing,
  privacyBusy,
  privacyOpen,
  probeDepot,
  removePack,
  removeSite,
  removeSiteBusy,
  resetSourceHealth,
  restoreBusy,
  restoreLastConfig,
  discardCfgBackup,
  sameRepoUrl,
  saveAdvanced,
  saveNoise,
  searchCacheMsg,
  searchCacheStats,
  selCount,
  setSourceAutoCheck,
  siteFilter,
  siteFilterTabs,
  siteKeyword,
  siteSel,
  runSourceCheck,
  runRefreshSource,
  refreshBusy,
  sourceBusy,
  sourceHealthMsg,
  sourceMsg,
  sourceProbeDepth,
  sourceProbeTask,
  sourceProbing,
  loadSourceProbeState,
  sourceUpdate,
  startSourceProbeTask,
  cancelSourceProbeTask,
  toggleSel,
  toggleSelAll,
  toggleSiteDisabled,
  toggleSitePrivacy,
  toggleSites,
  visibleSites,
} from './sourceState'

const props = defineProps<{
  /** 父级的跨区滚动定位（「出站体检」等锚点跳转用）：nav/滚动逻辑活在父级 */
  gotoSelector: (sel: string) => Promise<void> | void
  /** 帮助弹框（helpOpen 在父级：设置搜索行的「? 指南」也用它） */
  openHelp: (topic?: string) => void
}>()

const store = useAppStore()
const router = useRouter()
initSourceState()
// ---------------------------------------------------------------- 选项
// 10 列只在电视/宽屏能落地：窄屏竖屏按可用宽度只放得下 3 列
const layoutOptions = [
  { value: 'grid', label: '缩略图' },
  { value: 'list', label: '列表' },
]
const threadOptions = [4, 8, 12, 16, 24].map((v) => ({ value: v, label: `${v} 线程` }))
</script>

<template>
      <div class="set-head">
        <slot name="title" />
        <span class="set-hint">站点源 · 站点管理 · 搜索怎么跑</span>
      </div>
      <!-- ── 源配置 ── -->
      <div class="set-sub">
        <span class="font-medium text-ink-2">换源</span>
        <span>读取 → 看清会换成什么 → 确认导入；多仓索引先选一个仓</span>
      </div>
      <div class="flex flex-wrap items-center gap-2.5">
        <span class="w-16 shrink-0 text-xs text-ink-3">配置地址</span>
        <input
          v-model="cfgUrl" data-testid="settings-source-cfg-url"
          placeholder="https://example.com/config.json（多仓索引也行）"
          class="min-w-[16rem] max-sm:min-w-[10rem] flex-1 rounded-md border border-line bg-field px-2.5 py-1.5 font-mono text-xs outline-none transition focus:border-accent"
          title="CatVod 形状的 JSON 配置地址；也接受多仓（含 urls 数组）"
          @input="onCfgUrlInput"
          @keyup.enter="doPreviewImport()"
        />
        <!--
          源配置历史：三种"回到旧配置"（导入历史 / 多仓 / 上一次配置）的统一入口。
          放在地址框与「读取」之间，是"地址"这个字段自己的附属动作。
          有可撤回的备份时旁边出现「可撤回」胶囊（替代 2026-12-07 之前的裸黄点：
          裸点会被读成"有更新"，胶囊自带文字并直达「上一次配置」页）。
        -->
        <button
          class="flex shrink-0 items-center gap-1 rounded-md border border-line bg-field px-2 py-1.5 text-xs text-ink-3 transition hover:bg-card-hover hover:text-ink"
          :title="cfgBackup.exists ? '源配置历史：用过的配置地址 / 多仓切回 / 撤回上一次导入' : '源配置历史：用过的配置地址 / 多仓切回'"
          :aria-label="cfgBackup.exists ? '源配置历史（有可撤回的上一次配置）' : '源配置历史'"
          :disabled="historyBusy"
          data-testid="settings-source-history"
          @click="openSourcePanel('history')"
        >
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" class="h-3.5 w-3.5">
            <circle cx="12" cy="12" r="9" />
            <path d="M12 7v5l3 2" />
          </svg>
          <span class="max-sm:hidden">源配置历史</span>
        </button>
        <!--
          顺序（2026-12-10 用户口径）：读取紧贴地址框，可撤回退到最右。
          可撤回胶囊：备份存在时才有。点是直达「上一次配置」页，
          不是另一个"更新提醒"——这就是它和裸黄点的本质区别。
          undo-pop 只在备份刚产生的那一次播放（见 backupFresh），
          平时是静止胶囊，不当告警徽标用。
        -->
        <button
          class="rounded-md bg-accent px-3 py-1.5 text-xs font-medium text-on-accent transition hover:bg-accent-dim disabled:opacity-40"
          :disabled="cfgBusy"
          data-testid="settings-source-read"
          @click="doPreviewImport()"
        >
          {{ cfgBusy ? '读取中…' : '读取' }}
        </button>
        <button
          v-if="cfgBackup.exists"
          :class="backupFresh ? 'undo-pop' : ''"
          class="shrink-0 rounded-full bg-warn/15 px-2.5 py-1.5 text-xs text-warn transition hover:bg-warn/25"
          title="有可撤回的上一次配置：点这里查看"
          aria-label="上一次导入可撤回，点此查看"
          data-testid="settings-source-undo"
          @click="openSourcePanel('backup')"
        >
          可撤回
        </button>
        <!-- 读取是后台任务：慢源下几十秒，光"读取中…"看不出在干活还是卡死 -->
        <span v-if="cfgBusy && cfgReadPhase" class="text-[11px] text-ink-3">
          {{ cfgReadPhase }}
        </span>
      </div>
      <div class="mt-1 flex flex-wrap items-center gap-x-3 gap-y-1 text-[11px] text-ink-3">
        <span>GitHub 地址会自动尝试「网络与加速 → GitHub 加速」里的代理；其它站点直连。</span>
        <!--
          2026-12-07 统一入口：不再单列「多仓探测」链接。
          单仓/多仓都由「读取」自动识别；多仓会先列仓、再自动探测各仓可用站数。
        -->
        <span>多仓索引也直接点「读取」：自动列出仓并探测各仓能用几站，再挑一个仓切换。</span>
        <button
          type="button"
          class="text-accent transition hover:underline"
          @click="openHelp('source-pack')"
        >
          看《源包》说明
        </button>
      </div>
      <!--
        源生命周期：检查上游更新 / 刷新实例缓存。
        与「读取」的区别：读取是重新导入（会替换站点表）；这里只检查 diff，
        或只清 Spider 实例缓存让下次请求重新 init（重拉 ext 指向的域名池）。
        定时检查默认关闭：只提示、不自动应用，避免冲掉本地多实例。
      -->
      <div class="set-sub mt-3 border-t border-line pt-3">
        <span class="font-medium text-ink-2">源更新</span>
        <span>只对比或清缓存，不重新导入；确认要更新再用上面的「读取」</span>
      </div>
      <div class="flex flex-wrap items-center gap-2 text-xs">
        <button
          class="rounded-md border border-line bg-field px-2.5 py-1.5 text-xs text-ink-2 transition hover:bg-card-hover disabled:opacity-40"
          :disabled="sourceBusy || refreshBusy"
          title="用导入来源地址重新拉一次配置，只对比 ext/jar/站点，不覆盖本地"
          data-testid="settings-source-check-update"
          @click="runSourceCheck"
        >
          {{ sourceBusy ? '检查中…' : '检查更新' }}
        </button>
        <button
          class="rounded-md border border-line bg-field px-2.5 py-1.5 text-xs text-ink-2 transition hover:bg-card-hover disabled:opacity-40"
          :disabled="refreshBusy || sourceBusy"
          title="清空 Spider 实例缓存；下次请求会重新 init 并重拉 ext 指向的域名池（不重新导入）"
          data-testid="settings-source-refresh"
          @click="runRefreshSource"
        >
          {{ refreshBusy ? '刷新中…' : '刷新源地址' }}
        </button>
        <label class="flex items-center gap-2 text-[11px] text-ink-3">
          每天检查
          <ToggleSwitch
            :model-value="sourceAutoCheck"
            label="每天检查源更新"
            @update:model-value="setSourceAutoCheck"
          />
        </label>
      </div>
      <p v-if="sourceMsg" class="mt-1.5 text-[11px] text-ink-3">{{ sourceMsg }}</p>
      <div
        v-if="sourceUpdate?.updateAvailable"
        class="mt-1.5 rounded-md bg-field/50 px-2.5 py-1.5 text-[11px] text-ink-3"
      >
        <div class="flex flex-wrap gap-x-3 gap-y-0.5">
          <span>站点 +{{ sourceUpdate.added || 0 }} / -{{ sourceUpdate.removed || 0 }}</span>
          <span>ext 变化 {{ sourceUpdate.extChanges?.length || 0 }}</span>
          <span>jar 变化 {{ sourceUpdate.jarChanges?.length || 0 }}</span>
          <span v-if="sourceUpdate.spiderChanged">顶层 spider 有变化</span>
        </div>
        <div v-if="sourceUpdate.extChanges?.length" class="mt-0.5 truncate" :title="sourceUpdate.extChanges.map((x) => x.key).join('、')">
          ext：{{ sourceUpdate.extChanges.slice(0, 5).map((x) => x.key).join('、') }}
        </div>
        <div class="mt-0.5 flex flex-wrap items-center gap-2">
          <span>确认要更新时，用上面的「读取」按原地址重新导入（会先备份，可在维护区恢复）。</span>
          <button
            class="rounded border border-line bg-field px-2 py-0.5 text-[11px] text-ink-2 transition hover:bg-card-hover"
            data-testid="settings-source-apply-update"
            @click="applySourceUpdate"
          >
            读取更新
          </button>
        </div>
      </div>
      <p v-if="depotMsg && !depotDetached" class="mt-1.5 text-[11px] text-ink-3">{{ depotMsg }}</p>
      <!--
        已保存的多仓列表（后端 config.depot.json）：重启后仍在这里，
        不用重新粘贴索引地址。「刷新探测」只刷新数据，不动配置。
        depotDetached = 当前配置已经换成别的源：整块不渲染（用户口径：覆盖
        导入新源之后不该继续显示之前的多仓内容）。数据仍在后端，重新探测即回来。
      -->
      <div
        v-if="!depotDetached && depotEntries.length && depotIndex"
        class="mt-2 rounded-md bg-field/50 px-2.5 py-1.5 text-[11px] text-ink-3"
      >
        <div class="flex flex-wrap items-center gap-x-2 gap-y-0.5">
          <span class="shrink-0">多仓索引</span>
          <span class="min-w-0 flex-1 truncate font-mono opacity-80" :title="depotIndex">
            {{ depotIndex }}
          </span>
          <span v-if="depotAgo" class="shrink-0">探测于 {{ depotAgo }}</span>
          <span class="shrink-0 text-ink-3">· 来自 {{ apiBase() || '本机插件后端' }}</span>
          <!--
            探测入口：原来只是顶部一行 11px 下划线链接，用户找不到（2026-12-04）。
            探测才是"看每个仓能用几站"的唯一入口，放在仓列表自己的头上最直观。
          -->
          <button
            class="shrink-0 rounded-md bg-card px-2.5 py-1 text-[11px] text-ink-2 transition hover:bg-accent/20 hover:text-accent disabled:opacity-40"
            :disabled="depotBusy || cfgBusy"
            title="逐个探活每个仓，统计导入后真正能加载几站（要十几秒）"
            data-testid="settings-source-depot-probe"
            @click="probeDepot"
          >
            {{ depotBusy ? `探测中 ${depotElapsed}s` : depotEntries.some((e) => e.ok !== undefined) ? '重新探测' : '探测全部仓' }}
          </button>
        </div>
        <div class="mt-0.5">
          当前仓：
          <span class="text-ink-2">
            {{ depotEntries.find((x) => sameRepoUrl(x.url, depotActive))?.name || (depotActive || '未导入') }}
          </span>
          <span v-if="depotStale" class="ml-1 text-warn">列表超过 24 小时，建议刷新</span>
        </div>
      </div>
      <!--
        预览卡片：按用户此刻的问题排成三段，而不是把所有信息平铺。
          ⓵ 读到什么   ← 事实，不依赖任何策略
          ⓶ 这次怎么并 ← 决定（追加/替换、同名、jar）
          ⓷ 这样并会   ← 上面决定的后果，随选择实时变
        顺序不能倒：原来的「导入方式」摆在读取按钮上方，等于让用户在看结果之前
        先承诺怎么并。现在策略只在读完之后出现（见 cfgDiff：四套 diff 后端一次算齐，
        切换不重新联网）。
      -->
      <div
        v-if="cfgPreview"
        data-cfg-preview
        class="mt-2 rounded-lg border border-accent/30 bg-accent/5 p-3"
      >
        <!-- ⓵ 读到什么 -->
        <div class="flex flex-wrap items-baseline gap-x-3 gap-y-1 text-xs">
          <span class="font-medium text-ink">读到</span>
          <span class="text-ok">{{ cfgPreview.sites }} 个可用站</span>
          <span class="text-ink-3">本地已有 {{ cfgPreview.existing }} 个</span>
          <span v-if="cfgPreview.builtin" class="text-ink-3">
            内置 {{ cfgPreview.builtin }} 个（不在配置里，导入删不掉）
          </span>
        </div>
        <p class="mt-0.5 break-all text-[11px] text-ink-3">{{ cfgPreview.url }}</p>
        <!-- 切仓来源：输入框里是索引地址，这里说清"这一份是索引里的哪个仓" -->
        <p v-if="pendingRepoName" class="mt-0.5 text-[11px] text-ink-3">
          来自仓：<span class="text-ink-2">{{ pendingRepoName }}</span>
          <span class="ml-1 opacity-70">（索引里的一个仓；索引地址不变，随时可切回）</span>
        </p>
        <!-- 站点实现包（jar）/ 站点构成：并入是否安全、还缺什么运行时，先摊开说 -->
        <p class="mt-1 text-[11px] leading-relaxed text-ink-3">
          <template v-if="cfgPreview.importedSpider">
            这个源自带的程序包：
            <span :class="cfgPreview.spiderSame ? 'text-ok' : 'text-warn'">
              {{
                cfgPreview.spiderSame
                  ? '和当前一样'
                  : importMode === 'merge'
                    ? '和当前不同 —— 并入时只作用于新站，不替换当前包'
                    : '和当前不同 —— 切换会一起换过去'
              }}
            </span>
          </template>
          <template v-else>这个源没带程序包（继续用现在的）</template>
          <template v-if="cfgPreview.pySites || cfgPreview.jsSites">
            ；其中 <span class="text-ink-2">{{ cfgPreview.pySites + cfgPreview.jsSites }} 个站</span>
            需要先装对应的「Python / Node 运行时」组件
          </template>
        </p>
        <!-- ⓶ 这次怎么并 -->
        <div class="mt-2 border-t border-line pt-2">
          <!-- 默认「切换（替换）」：与 CatVod / Fongmi / 影视仓 的换源语义一致。
               「并入」是高级用法，只在想保留当前站点时选。 -->
          <div class="flex flex-wrap items-center gap-2.5 text-xs">
            <span class="w-16 shrink-0 text-ink-3">怎么导入</span>
            <div class="seg-group flex rounded-md border border-line">
              <button
                class="px-3 py-1 transition"
                :class="importMode === 'replace' ? 'bg-accent text-on-accent' : 'bg-field text-ink-2 hover:bg-card-hover'"
                @click="importMode = 'replace'"
              >
                切换（替换）
              </button>
              <button
                class="px-3 py-1 transition disabled:cursor-not-allowed disabled:opacity-40"
                :class="importMode === 'merge' ? 'bg-accent text-on-accent' : 'bg-field text-ink-2 hover:bg-card-hover'"
                :disabled="mergeBlocked"
                :title="mergeBlocked ? '' : '保留现有站点，只把新站点加进来；新站会使用它自己的程序包和表'"
                @click="importMode = 'merge'"
              >
                {{ mergeBlocked ? '并入（程序包不同，部分站会失效）' : '并入（追加）' }}
              </button>
            </div>
            <span class="text-[11px] text-ink-3">
              {{
                importMode === 'merge'
                  ? '保留现有站点，把新站点加进来'
                  : '整份换掉；旧配置自动备份，可撤回一次'
              }}
            </span>
          </div>
          <!-- 多包追加：说明新包自己的程序包/表只作用于它的站点 -->
          <p
            v-if="importMode === 'merge' && cfgPreview"
            class="mt-1 pl-[4.75rem] text-[11px] leading-relaxed text-ink-3"
          >
            新站会使用它自己的程序包和表（{{ cfgPreview.stampCount || 0 }} 站用包内默认 jar，{{
              cfgPreview.ownJarCount || 0
            }}
            站自带 jar）<template v-if="cfgPreview.packJvmOnly"
              >；该包只有 class 形态，TV 上这些站会未生效</template
            ><template v-if="cfgPreview.packTables?.length"
              >；包内表：{{ cfgPreview.packTables.join(' / ') }}（只对其站点生效）</template
            >
          </p>
          <div
            v-if="importMode === 'merge'"
            class="mt-2 flex flex-wrap items-center gap-2.5 text-xs"
          >
            <span class="w-16 shrink-0 text-ink-3">同名站点</span>
            <div class="seg-group flex rounded-md border border-line">
              <button
                v-for="o in conflictOptions"
                :key="o.value"
                class="px-3 py-1 transition"
                :class="
                  importConflict === o.value
                    ? 'bg-accent text-on-accent'
                    : 'bg-field text-ink-2 hover:bg-card-hover'
                "
                :title="o.hint"
                @click="importConflict = o.value as ImportConflict"
              >
                {{ o.label }}
              </button>
            </div>
          </div>
          <p
            v-if="importMode === 'merge'"
            class="mt-1.5 pl-[4.75rem] text-[11px] leading-relaxed text-ink-3"
          >
            同一个 key 但 api 不同时：{{ conflictHint }}
          </p>
          <!--
            2026-12-04 收敛：不再提供「换不换 jar / 换不换全局表」的选项。
            配置是配套出厂的（站点靠它自己的 jar 实现、靠 parses/rules 解析），
            只换一半会得到作者没测过的组合；界面也没有编辑 jar/表的入口，
            不存在需要保护的"手改"。误操作由「撤回上一次配置」兜底。
          -->
          <p v-if="importMode === 'replace'" class="mt-2 text-[11px] leading-relaxed text-ink-3">
            整份换：站点和全局设置（解析、规则、hosts 等）都跟随这个源，
            它自带的程序包也一起换过来；旧配置自动备份，可撤回一次。
          </p>
          <p v-else class="mt-2 text-[11px] leading-relaxed text-ink-3">
            只追加站点：现有 jar 与全局表都不动。
          </p>
        </div>
        <!-- ⓷ 这样替换 / 这样并会 -->
        <div class="mt-2 border-t border-line pt-2">
          <div class="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs">
            <span class="font-medium text-ink">{{
              importMode === 'replace' ? '这样替换会' : '这样并会'
            }}</span>
            <template v-if="importMode === 'replace'">
              <span class="text-ink-2">写入 {{ cfgDiff.total }} 条</span>
              <span v-if="cfgDiff.toUpdate.length" class="text-ink-2">
                更新 {{ cfgDiff.toUpdate.length }}
              </span>
              <span v-if="cfgDiff.conflicts.length" class="text-warn">
                同名覆盖 {{ cfgDiff.conflicts.length }}
              </span>
              <span v-if="cfgDiff.removed.length" class="text-hot">
                会消失 {{ cfgDiff.removed.length }}
              </span>
              <span class="text-ink-3">不变 {{ cfgDiff.unchanged }}</span>
            </template>
            <template v-else>
              <span class="text-ok">新增 {{ cfgDiff.toAdd.length }}</span>
              <span class="text-ink-2">更新 {{ cfgDiff.toUpdate.length }}</span>
              <span v-if="cfgDiff.conflicts.length" class="text-warn">
                同名冲突 {{ cfgDiff.conflicts.length }}
              </span>
              <span class="text-ink-3">不变 {{ cfgDiff.unchanged }}</span>
              <span v-if="cfgDiff.removed.length" class="text-hot">
                会消失 {{ cfgDiff.removed.length }}
              </span>
            </template>
          </div>
          <p class="mt-1 text-[11px] leading-relaxed text-ink-3">
            {{ importMode === 'replace' ? '替换后' : '写入后' }}站点表共
            {{ cfgDiff.total }} 条。
          </p>
          <!--
            消失 / 健康失效清单只给前 3 个 + 悬停看全量。
            原来两张各 6 个 key 的长列表会把卡片撑到一屏，用户反而抓不到重点
            （2026-12-04：「内容过于繁杂」）。
          -->
          <p
            v-if="cfgDiff.removed.length || cfgDiff.healthLost.length"
            class="mt-1 break-all text-[11px] leading-relaxed"
          >
            <span
              v-if="cfgDiff.removed.length"
              class="text-hot"
              :title="cfgDiff.removed.join('、')"
            >
              会消失 {{ cfgDiff.removed.length }} 个（{{ cfgDiff.removed.slice(0, 3).join('、') }}<template v-if="cfgDiff.removed.length > 3">…</template>）
            </span>
            <span
              v-if="cfgDiff.healthLost.length"
              class="ml-2 text-warn"
              :title="cfgDiff.healthLost.join('、')"
            >
              有使用记录的 {{ cfgDiff.healthLost.length }} 个站会重置
            </span>
          </p>
          <p
            v-if="cfgDiff.conflicts.length"
            class="mt-1 break-all text-[11px] leading-relaxed text-ink-3"
          >
            {{ importMode === 'replace' ? '同名站' : '同名冲突' }}
            {{ cfgDiff.conflicts.length }} 个，例：{{ cfgDiff.conflicts[0].key }}
            （现有 {{ cfgDiff.conflicts[0].existing.api }} / 导入
            {{ cfgDiff.conflicts[0].incoming.api }}<template
              v-if="importMode === 'replace'"
              >，按导入覆盖</template
            >）
          </p>
          <!--
            只有旧后端才可能出现：它只回读取时那一份 diff，用户切了策略后数字
            就对不上了。这时宁可要求重新读取，也不能让「看着 A 的数字执行 B」。
          -->
          <p v-if="cfgPlanStale" class="mt-1.5 text-[11px] leading-relaxed text-hot">
            后端版本较旧，切换策略后数字没有重算。请再点一次「读取」。
          </p>
        </div>
        <!--
          写入过程/结果提示（2026-12-05 用户要求）：放在「写入中…」按钮**正上方**。
          原来它渲染在整张卡片下方，用户点完按钮视线在按钮上，提示隔着一屏
          仓列表，等于看不到。
        -->
        <p
          v-if="cfgMsg"
          class="mt-2 text-[11px] leading-relaxed"
          :class="cfgMsgOk ? 'text-ok' : 'text-hot'"
        >
          {{ cfgMsg }}
        </p>
        <div class="mt-2 flex flex-wrap items-center gap-2 border-t border-line pt-2">
          <button
            class="rounded-md bg-accent px-3 py-1.5 text-xs font-medium text-on-accent transition hover:bg-accent-dim disabled:opacity-40"
            :disabled="cfgBusy || cfgPlanStale"
            data-testid="settings-source-import-confirm"
            @click="doImportConfig"
          >
            {{ cfgBusy ? '写入中…' : '确认导入' }}
            <span v-if="!cfgBusy" class="opacity-75">（{{ cfgApplyLabel }}）</span>
          </button>
          <button
            class="rounded-md bg-card px-3 py-1.5 text-xs text-ink-2 transition hover:bg-card-hover"
            data-testid="settings-source-import-cancel"
            @click="cfgPreview = null"
          >
            取消
          </button>
        </div>
      </div>
      <!--
        读取失败的兜底提示（2026-12-09 真机报障「点读取完全没反应」）。
        预览卡是 `v-if="cfgPreview"`，读取失败时 cfgPreview 一直是 null，
        卡内那份 cfgMsg 就永远不渲染 —— 地址校验失败、后端 502、连接被掐，
        用户全都看不到，按钮又已经恢复成「读取」，看起来就是点了没反应。
        这一份只兜「没有预览卡 + 非成功态」的消息；成功/导入中的提示仍留在
        卡内紧贴「写入中…」按钮（2026-12-05 的位置要求不动）。
      -->
      <p
        v-if="cfgMsg && !cfgPreview && !cfgMsgOk"
        class="mt-2 text-[11px] leading-relaxed text-hot"
      >
        {{ cfgMsg }}
      </p>
      <!-- 导入后的出站体检结论（后台异步跑完才出现）：飞牛防火墙拦出站时
           这一条比"导入成功但源都搜不到"有用得多。 -->
      <p v-if="cfgEgressHint" class="mt-1.5 text-[11px] leading-relaxed text-amber-400">
        {{ cfgEgressHint }}
        <button
          class="ml-1 underline decoration-dotted underline-offset-2"
          data-testid="settings-source-egress-link"
          @click="gotoSelector('[data-egress]')"
        >查看出站体检</button>
      </p>
      <p v-else-if="cfgSummary" class="mt-1.5 text-[11px] text-ink-3">
        上次导入：<template v-if="cfgSummary.repoName">来自「{{ cfgSummary.repoName }}」·
        </template>{{ cfgSummary.sites }}/{{ cfgSummary.total }} 站
        <span v-if="cfgSummary.url" class="ml-1 break-all font-mono opacity-70">
          {{ cfgSummary.url }}
        </span>
      </p>
      <!--
        「导入成功但一个站都用不了」（issue #9）：后端给一句可行动的结论，
        不能只靠 sites/totalSites 两个数字让用户猜。
      -->
      <p
        v-if="cfgHint"
        class="mt-1.5 rounded-md bg-warn/10 px-2.5 py-1.5 text-[11px] leading-relaxed text-warn"
      >
        {{ cfgHint }}
      </p>
      <!-- 外部 jar 的状态（md5 不匹配 / 加密壳 / 下载失败，issue #14 / #10） -->
      <!--
        只在本次「读取/导入」结果在场时显示：cfgJars 是那次动作的产物，
        预览卡和导入摘要都收起后它若继续挂着，会像多仓列表的尾巴（2026-12-07 用户报）。
      -->
      <div v-if="cfgJars.length && (cfgPreview || cfgSummary)" class="mt-1.5 rounded-md bg-field px-2.5 py-1.5">
        <div class="text-[11px] text-ink-3">源 jar 状态</div>
        <ul class="mt-1 space-y-0.5">
          <li
            v-for="(j, i) in cfgJars.slice(0, 4)"
            :key="'jar-' + i"
            class="text-[11px] leading-relaxed"
            :class="j.ok && j.md5Ok ? 'text-ink-3' : 'text-warn'"
          >
            {{ j.name || j.spec }}
            <template v-if="j.encrypted">— {{ j.encryptedReason || '加密源包（本构建不支持解密）' }}</template>
            <template v-else-if="!j.ok">— 未装载：{{ j.error || '下载/加载失败' }}</template>
            <template v-else-if="!j.md5Ok">— md5 不匹配（已按宽松模式挂载；policy.json 设 jarStrictMd5=true 可恢复严格）</template>
            <template v-else>— 已装载</template>
          </li>
        </ul>
      </div>
      <!-- 配置里有、但本构建加载不了的站点（加密壳 / jar 未装载 / 缺类） -->
      <div v-if="cfgPending.length" class="mt-1.5 rounded-md bg-field px-2.5 py-1.5">
        <div class="text-[11px] text-ink-3">
          未生效 {{ cfgPending.length }} 站（站点明细里可看全量）
        </div>
        <ul class="mt-1 space-y-0.5">
          <li
            v-for="(p, i) in cfgPending.slice(0, 5)"
            :key="'pend-' + i"
            class="truncate text-[11px] text-ink-2"
            :title="p.api + ' — ' + p.reason"
          >
            {{ p.name || p.key }} — {{ p.reason }}
          </li>
        </ul>
      </div>
      <div v-if="cfgSkipped.length" class="mt-1.5 rounded-md bg-field px-2.5 py-1.5">
        <div class="text-[11px] text-ink-3">跳过 {{ cfgSkipped.length }} 站（原因前 5 条）</div>
        <ul class="mt-1 space-y-0.5">
          <li
            v-for="(s, i) in cfgSkipped.slice(0, 5)"
            :key="i"
            class="truncate font-mono text-[11px] text-ink-2"
          >
            {{ s.key || s.api }} — {{ s.reason }}
          </li>
        </ul>
      </div>
      <!-- 多仓候选：按"能用几站"排序，可用的排前面 -->
      <div v-if="!depotDetached && depotEntries.length" class="mt-2 space-y-1">
        <div
          v-for="(e, i) in depotEntries"
          :key="e.url + '#' + i"
          class="flex flex-wrap items-center gap-2 rounded-md px-2.5 py-1.5"
          :class="e.ok === false ? 'bg-field/50' : 'bg-field'"
        >
          <!--
            竖屏不截断仓名（2026-12-10 用户报「多仓源显示看不全名字」）：
            原来 truncate + flex-1，窄屏上仓名/地址会被省略号吃掉，窄屏上又
            没有 hover 看不到 title。改成可换行，整行高度让给完整名字。
          -->
          <span
            class="min-w-0 flex-1 break-words text-xs"
            :class="e.ok === false ? 'text-ink-3' : 'text-ink'"
            :title="e.url"
          >
            {{ e.name }}
          </span>
          <!-- 当前生效的仓（导入成功时后端记录，重启后仍在）。
               归一化比较：导入会把根地址补成 /tv，索引里存的是原地址。 -->
          <span
            v-if="sameRepoUrl(depotActive, e.url)"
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
            :title="
              e.hintDetail ||
              (e.jarKnown === false
                ? `总 ${e.sites} 站，其中带类的 ${e.csp} 个；本机没有内置 jar，无法判断能加载几站`
                : `总 ${e.sites} 站，其中带类的 ${e.csp} 个、本机当前 jar 里有 ${e.inJar} 个、直连 ${e.direct} 个`)
            "
          >
            {{ sameRepoUrl(depotActive, e.url) ? '当前使用中（数字为上次探测口径）' : e.hint }}
          </span>
          <span
            v-else-if="e.ok === false"
            class="shrink-0 text-[10px]"
            :class="e.timeout ? 'text-warn' : 'text-ink-3'"
            :title="e.url"
          >{{ e.timeout ? '探测超时（仓可能只是慢）' : e.error || '不可用' }}</span>
          <!-- 缓存里"直接导入索引"生成的条目还没探测过：允许先切，数字等刷新探测 -->
          <span v-else class="shrink-0 text-[10px] text-ink-3">未探测</span>
          <button
            v-if="e.ok !== false && !sameRepoUrl(depotActive, e.url)"
            class="shrink-0 rounded-md bg-card-hover px-2.5 py-1 text-[11px] transition hover:bg-accent/20 hover:text-accent disabled:opacity-40"
            :disabled="cfgBusy"
            @click="importDepotEntry(e)"
          >
            切到这个仓
          </button>
        </div>
        <p class="text-[11px] leading-relaxed text-ink-3">
          探测数的是「按现在的源包能带起来多少站」，不代表今天一定能搜到片。
          仓自带源包时数字会偏低——切仓会整包替换并换成
          <span class="text-ink-2">它自己的</span>源包，换完以实际为准。
          加密源包应用会自动解密。旧配置自动备份。
        </p>
      </div>
      <!--
        导入前的配置快照：有备份时给一句提示 + 跳进统一面板的「上一次配置」页。
        具体恢复/丢弃动作只在面板里做，避免又变成一个独立入口。
      -->
      <p v-if="cfgBackup.exists" class="mt-1.5 text-[11px] text-ink-3">
        导入前的配置已备份（{{ cfgBackup.sites ?? '?' }} 站）。
        <button
          class="underline decoration-dotted underline-offset-2 transition hover:text-ink"
          @click="openSourcePanel('backup')"
        >
          撤回上一次导入
        </button>
      </p>
      <!-- ── 已并入的源包 / 导出 ── -->
      <div class="set-sub mt-3 border-t border-line pt-3">
        <span class="font-medium text-ink-2">源包与导出</span>
        <span>追加包各自使用自己的程序包和表；导出单包可给 Fongmi/TVBox 等外部壳</span>
      </div>
      <div v-if="packList.length" class="space-y-1.5">
        <div
          v-for="p in packList"
          :key="p.id"
          class="flex flex-wrap items-center gap-2 rounded-md border border-line bg-field px-2.5 py-2 text-xs"
        >
          <span class="min-w-0 break-words font-medium text-ink">{{ p.name }}</span>
          <span class="text-ink-3">{{ p.sites }} 站 · 第 {{ p.order }} 个追加</span>
          <span v-if="p.jvmOnly" class="text-warn">仅 JVM</span>
          <!--
            地址不再 truncate（2026-12-10 用户报「看不全名字」）。
            窄屏/竖屏没有 hover，title 看不到；原来 flex-1 + truncate 只能看到
            `http://192.168.1.2...`，两台主机的区别恰好被吃掉。现在窄屏由
            flex-wrap 把它挤到下一行、flex-1 占满整行，再长就用 break-all 折行。
          -->
          <span
            class="min-w-[12rem] flex-1 break-all font-mono text-[10px] leading-snug text-ink-3"
            :title="p.url"
          >
            {{ p.url }}
          </span>
          <button
            class="rounded-md bg-card px-2.5 py-1 text-xs text-hot transition hover:bg-card-hover disabled:opacity-40"
            :disabled="!!packBusy"
            data-testid="settings-source-pack-remove"
            @click="removePack(p)"
          >
            {{ packBusy === p.id ? '卸载中…' : '卸载' }}
          </button>
        </div>
        <p v-if="packMsg" class="text-[11px] text-ink-3">{{ packMsg }}</p>
      </div>
      <div class="mt-2 flex flex-wrap items-center gap-2">
        <TileSelect v-model="exportPack" data-testid="settings-source-export-scope" label="导出范围" :options="exportOptions" />
        <button
          class="rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover disabled:opacity-40"
          :disabled="exportBusy"
          data-testid="settings-source-export"
          @click="doExport"
        >
          {{ exportBusy ? '导出中…' : '导出配置' }}
        </button>
        <span class="text-[11px] text-ink-3">
          完整多包只有 TV 自家端能按包取表；外部壳请导出单包。
        </span>
      </div>
      <p v-if="exportMsg" class="mt-1 text-[11px] text-ink-3">{{ exportMsg }}</p>
      <!-- ── 站点明细与源健康 ── -->
      <div class="set-sub mt-3 border-t border-line pt-3">
        <span class="font-medium text-ink-2">站点明细与源健康</span>
        <span>搜不到 / 一直空时先看这里：停掉坏源，或用右侧「出站体检」查端口</span>
      </div>
      <div class="flex flex-wrap items-center gap-2">
        <!--
          鼠标点开弹框时 tv-nav 记不到"是谁打开的"（不经过 enter()），
          关闭后只能靠这个选择器把焦点送回来（见 closeSites）。
        -->
        <button
          class="rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover"
          data-testid="settings-source-sites"
          @click="toggleSites"
        >
          {{ showSites ? '收起站点' : '站点明细' }}
        </button>
        <!--
          源探测入口（2026-12-17）：手动触发逐源完整链路探测（探活 → 展示 → 抽一集播放）。
          复用站点明细弹层选源：勾选后「源探测选中」只测勾的；不勾 + 筛选「全部」= 全量。
        -->
        <button
          class="rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover"
          title="源探测：逐源验「探活 → 展示 → 抽一集播放」；弹层里可勾选部分源，也可全量"
          data-testid="settings-source-probe"
          @click="openSourceProbe()"
        >
          源探测
        </button>
        <!--
          隐私源入口（2026-12-14）：默认隐藏的源只有输密码才出现。
          放在「站点明细」旁边：用户找“有哪些源”时一眼能看到它，
          锁着时也能从这里解锁。
        -->
        <button
          class="flex items-center gap-1 rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover"
          :class="store.privacy.locked && store.privacy.count ? 'text-warn' : ''"
          :title="
            !store.privacy.configured
              ? '设置隐私密码：把部分源默认隐藏，输密码才能访问'
              : store.privacy.locked
                ? `已锁定：${store.privacy.count} 个隐私源已隐藏，点此解锁`
                : `已解锁：${store.privacy.count} 个隐私源可见，点此锁定 / 改密码`
          "
          data-testid="settings-source-privacy"
          @click="openPrivacyDialog"
        >
          <svg class="h-3.5 w-3.5" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
            <rect x="4" y="10" width="16" height="11" rx="2" />
            <path d="M8 10V7a4 4 0 0 1 8 0v3" />
          </svg>
          <span>
            隐私源{{
              store.privacy.configured
                ? store.privacy.locked
                  ? `（已锁 ${store.privacy.count}）`
                  : `（已解锁 ${store.privacy.count}）`
                : ''
            }}
          </span>
        </button>
        <!--
          出站体检面板本来在「维护 → 出站端口」。从"源搜不到"出发的用户
          不会去维护区找，所以这里给一个直接跳转（面板不重复实现）。
        -->
        <button
          class="rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover"
          title="检测源站 / 直播端口从部署机是否可达（飞牛防火墙常见拦出站）"
          data-testid="settings-source-egress-jump"
          @click="gotoSelector('[data-egress]')"
        >
          出站体检
        </button>
        <span class="text-[11px] text-ink-3">
          逐个看/停用源、批量处理失效源。<span class="text-ink-2">只能停用，不能删除</span>；
          要彻底去掉某个站，请在源配置里删掉后重新导入（选「切换」）
        </span>
        <span v-if="sourceProbing" class="text-[11px] text-accent">
          源探测中 {{ sourceProbeTask?.finished || 0 }}/{{ sourceProbeTask?.total || 0 }}
        </span>
      </div>
      <div class="mt-2 flex flex-wrap items-center gap-2">
        <button
          class="rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover"
          data-testid="settings-source-reset-health"
          @click="resetSourceHealth"
        >
          重置源健康
        </button>
        <span v-if="failedSkipCount" class="text-[11px] text-ink-3">
          {{ failedSkipCount }} 个已失效
        </span>
      </div>
      <p
        v-if="sourceHealthMsg"
        class="mt-1.5 text-[11px]"
        :class="sourceHealthMsg.startsWith('已') ? 'text-ok' : 'text-hot'"
      >
        {{ sourceHealthMsg }}
      </p>
      <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
        清掉跳过/降档标记，下次搜索全部源重新参与（更慢但更全）。
        「清空搜索缓存」在下面的「结果缓存」分组。
      </p>
      <!-- 运行时：drpy / pyrt 地址；广告过滤是可选的后端策略 -->
      <div class="set-sub mt-3">
        <span class="font-medium text-ink-2">运行时与过滤</span>
        <span>drpy / pyrt 地址（.js、.py 源都走它）；广告过滤是可选的后端策略</span>
      </div>
      <div data-jsruntime class="flex min-w-0 flex-wrap items-center gap-2.5">
        <span class="w-16 shrink-0 text-xs text-ink-3">JS 运行时</span>
        <input
          v-model="jsRuntime"
          data-testid="settings-source-jsruntime"
          placeholder="http://127.0.0.1:9330（留空 = 未装 drpy 插件）"
          class="min-w-[16rem] max-sm:min-w-[10rem] flex-1 rounded-md border border-line bg-field px-2.5 py-1.5 font-mono text-xs outline-none transition focus:border-accent"
          title="drpy / pyrt 的地址；PC 插件启动时会自动写入，手动部署时填它的地址"
        />
        <button
          class="rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover disabled:opacity-40"
          :disabled="advBusy"
          data-testid="settings-source-adv-save"
          @click="saveAdvanced"
        >
          保存
        </button>
      </div>
      <div class="set-grid mt-2">
        <!--
          ★ 必须自己保存（2026-10-30 审计）：原来只改本地 ref，
          落盘要靠同一行组里属于「JS 运行时」的那个「保存」按钮。
          用户拨完开关就走 = 白拨，且看不出为什么没生效。
        -->
        <TileSelect
          :model-value="filterAds ? 'on' : 'off'"
          data-testid="settings-source-filter-ads"
          label="广告分片过滤"
          :options="onOff"
          @update:model-value="(v) => { filterAds = v === 'on'; saveAdvanced() }"
        />
      </div>
      <!-- 原三段解释压成一句：技术细节（上游只用于嗅探器防跳转、整条 CDN 会误杀）
           是维护者判断，不该占用户三行 -->
      <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
        按 <code class="rounded bg-field px-1">ads</code> 表丢弃 m3u8 分片；配错会误杀整条 CDN，默认关闭。
      </p>
      <p v-if="advMsg" class="mt-1 text-[11px]" :class="advMsg.startsWith('已') ? 'text-ok' : 'text-hot'">
        {{ advMsg }}
      </p>
      <!-- 运行时状态已收口到独立「运行时」分区（运行时是执行环境，不是源）。
           这里只留「JS 运行时」地址本身，它决定 .js/.py 请求发到哪台机器。 -->
      <!-- ── 搜索行为 ──
           从原「浏览与搜索」区搬来。这些是"搜索怎么跑"的参数，
           与"有哪些源"是同一个问题的两面，所以同区。 -->
      <div class="set-sub">
        <span class="font-medium text-ink-2">搜索行为</span>
        <span>线程与展示、噪音过滤、结果缓存 —— 都只影响"搜得多快、结果怎么排"</span>
      </div>
      <div class="set-grid">
        <TileSelect
          :model-value="prefs.searchLayout"
          data-testid="settings-source-search-layout"
          label="搜索展示"
          :options="layoutOptions"
          @update:model-value="(v) => update('searchLayout', v as Prefs['searchLayout'])"
        />
        <TileSelect
          :model-value="prefs.searchThreads"
          data-testid="settings-source-search-threads"
          label="搜索线程"
          :options="threadOptions"
          @update:model-value="(v) => update('searchThreads', Number(v))"
        />
      </div>
      <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
        「搜索线程」是本机同时向多少个源发请求；源多、网快可以调大，反过来调小。
        结果按源站返回顺序边到边显示。
      </p>
      <!-- ── 噪音过滤 ──
           用户自行维护的词表，命中片名或备注就从聚合结果里剔除。
           ★ 为什么与 searchRank.ts 的 UGC_RE 并存：
             那套正则在前端**只降权**（"解说"排后面但仍可见），因为有人
             就是找解说合集；这里是**用户主动开启**的硬过滤。目的不同。
           ★ 为什么是"填词表"而不是"开关 + 固定词表"：
             该滤掉的词因剧而异（看国产剧要滤"解说"，看番要滤"AMV/MAD"），
             固定词表必然一边漏一边误伤。空表 = 不过滤，只有一个开关。 -->
      <!-- 子标题：从属于上面的「搜索行为」，不占平级分节的视觉权重 -->
      <div class="mt-3 flex flex-wrap items-baseline gap-x-2 gap-y-0.5 text-[11px] text-ink-3">
        <span class="font-medium">噪音过滤</span>
        <span class="opacity-80">命中片名或备注就隐藏，避免搜剧时冒出解说/花絮</span>
      </div>
      <div class="rounded-md bg-field px-3 py-2.5">
        <!-- 模式放最前：它决定"填了词表之后到底发生什么"，
             先选力度再填词比反过来更符合直觉 -->
        <div class="set-grid mb-2">
          <TileSelect
            :model-value="noiseMode"
            data-testid="settings-source-noise-mode"
            label="命中后"
            :options="noiseModeOptions"
            @update:model-value="(v) => (noiseMode = v as 'filter' | 'rank')"
          />
        </div>
        <textarea
          v-model="noiseInput"
          data-testid="settings-source-noise-input"
          rows="3"
          placeholder="留空 = 不过滤。例：解说, 混剪, 预告, 花絮, 影评, 片段, reaction"
          class="w-full resize-y rounded-md border border-line bg-card-sunken px-2.5 py-1.5 font-mono text-xs leading-relaxed text-ink outline-none transition placeholder:text-ink-3 focus:border-accent"
          title="逗号 / 分号 / 换行分隔，大小写不敏感；单字会被忽略（太容易误伤）"
          @keyup.ctrl.enter="saveNoise"
        />
        <div class="mt-2 flex flex-wrap items-center gap-2">
          <button
            class="rounded-md bg-card px-3 py-1 text-xs transition hover:bg-card-hover"
            data-testid="settings-source-noise-save"
            @click="saveNoise"
          >
            保存
          </button>
          <button
            class="rounded-md bg-card px-3 py-1 text-xs transition hover:bg-card-hover"
            data-testid="settings-source-noise-preset"
            @click="fillNoisePreset"
          >
            填入推荐词
          </button>
          <button
            v-if="noiseInput.trim()"
            class="rounded-md px-2 py-1 text-xs text-ink-3 transition hover:bg-card-hover hover:text-hot"
            data-testid="settings-source-noise-clear"
            @click="clearNoise"
          >
            清空
          </button>
          <span v-if="noiseCount" class="text-[11px] text-ink-3">
            当前 {{ noiseCount }} 个词生效
          </span>
          <span v-if="noiseMsg" class="text-[11px] text-ok">{{ noiseMsg }}</span>
        </div>
        <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
          命中词不显示；「降级」只排到后面。逗号/换行分隔，不区分大小写，匹配片名与备注；
          单字忽略。仅影响聚合搜索。
        </p>
      </div>
      <!-- ── 结果缓存 ──
           写的是**后端** policy.json 的 searchCache*Sec，不是前端 prefs ——
           所以文案里点明「后端」，避免误以为只影响本机。
           用 TileSelect 而不是原生 select：本区其他项都是磁贴，
           混一个原生下拉会在高度、圆角、点击反馈上都不一致。 -->
      <!-- 子标题：从属于上面的「搜索行为」 -->
      <div class="mt-3 flex flex-wrap items-baseline gap-x-2 gap-y-0.5 text-[11px] text-ink-3">
        <span class="font-medium">结果缓存</span>
        <span class="opacity-80">同一关键词再次搜索时直接用这份，不等重跑</span>
      </div>
      <div class="set-grid">
        <TileSelect
          v-for="f in cacheTtlFields"
          :key="f.key"
          :model-value="policyCacheSec(f.key)"
          :label="f.label"
          :options="f.options"
          @update:model-value="(v) => onPolicyCacheChange(f.key, Number(v))"
        />
      </div>
      <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
        缓存时长改完立即生效，当前 {{ searchCacheStats?.size ?? 0 }} 条；
        「失败」别调大，否则修好的源会迟迟不回来。
      </p>
      <div class="mt-2 flex flex-wrap items-center gap-2">
        <button
          class="rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover"
          data-testid="settings-source-cache-clear"
          @click="clearSearchCacheNow"
        >
          清空搜索缓存
        </button>
        <span class="text-[11px] text-ink-3">立刻丢掉已缓存的结果，下次搜索重新跑</span>
      </div>
      <p
        v-if="searchCacheMsg"
        class="mt-1.5 text-[11px]"
        :class="searchCacheMsg.startsWith('已') ? 'text-ok' : 'text-hot'"
      >
        {{ searchCacheMsg }}
      </p>
    <!-- 源配置历史（导入历史 / 多仓 / 上一次配置）。Teleport 在组件内部 -->
    <SourceConfigDialog
      :open="sourceDlgOpen"
      :tab="sourceDlgTab"
      :history="historyEntries"
      :current-url="cfgUrl.trim()"
      :backup="cfgBackup"
      :depot="{
        index: depotIndex,
        active: depotActive,
        entries: depotDlgEntries,
        probedAt: depotProbedAt,
        stale: depotStale,
      }"
      :history-busy="historyBusy"
      :history-removing="historyRemoving"
      :depot-busy="depotBusy"
      :restore-busy="restoreBusy"
      @update:tab="sourceDlgTab = $event"
      @close="sourceDlgOpen = false"
      @pick="pickImportHistory"
      @remove-history="removeHistoryEntry"
      @switch-repo="importDepotEntry"
      @probe="probeDepot"
      @restore-backup="restoreLastConfig"
      @discard-backup="discardCfgBackup"
    />
    <!-- 隐私源：密码 / 解锁 / 锁定 / 勾选列表（默认隐藏的源只有解锁后才出现在站点表里） -->
    <PrivacyDialog
      :open="privacyOpen"
      :sites="store.sites"
      @close="privacyOpen = false"
      @changed="onPrivacyChanged"
    />
    <!-- ══════════ 站点明细弹层 ══════════
      ★ 为什么用弹框而不是原地展开。
     用户原话（2026-10-30）：「要不使用弹框形式展示？」
     原地展开时 270 个站点把「数据与维护」这张卡撑到 4577px 高，
     整页被顶走，而且用户只是想"看一眼/停用某个源"，看完还要再收起。
     弹框是"临时查看"的正确形态：开→看/改→返回，页面布局不受影响。
     ★ 为什么要 Teleport 到 body（否则会被顶栏盖住）。
     用户反馈原话：「弹框会被顶栏遮挡啊。其他弹框也这样吗？」
     **其他弹框确实也有这个隐患**，只是它们的中央内容恰好没压到顶栏上，
     所以一直没人发现。机理是层叠上下文，不是 z-index 数字大小：
       · App.vue 里 `<main class="relative z-10 flex-1">` —— **position:relative
         + z-index:10 创建了一个层叠上下文**；
       · 弹框写在不 Teleport 的组件内 → 它是 main 的后代 →
         它的 `z-40` 只在 main 内部比较，对外 main 仍然是 z-10；
       · 顶栏是 `sticky z-30`，且**不在 main 里**（App.vue 里是 main 的兄弟）→
         30 > 10，顶栏整体压在弹框之上。实测顶栏 0–72px 完全盖住弹框标题行。
     所以"把 z 调大"永远修不好 —— 必须是 `z-10000` 也还在 main 内部。
     唯一解法是跳出这个上下文：`Teleport to="body"`。
     ★ 为什么这里 Teleport 是安全的（和 RateSelect 的约束不冲突）：
     `RateSelect` 不 Teleport 是因为**真全屏**（requestFullscreen）时浏览器
     只渲染全屏元素的后代，body 下的浮层会消失。而设置页永远不是全屏元素
     （全屏只在播放页/直播页发生），所以这里没有那个风险。
     将来若要把这套弹框复用到播放页，必须改回不 Teleport。
    -->
    <Teleport to="body">
    <div
      v-if="showSites"
      class="fixed inset-0 z-[120] flex items-center justify-center bg-black/70 p-6"
      @click.self="closeSites()"
    >
      <div
        class="flex max-h-full w-full max-w-3xl flex-col overflow-hidden rounded-xl border border-line bg-base p-1.5"
        style="box-shadow: 0 24px 60px -12px rgba(0, 0, 0, 0.75)"
      >
        <div class="set-head shrink-0 px-2.5 pt-2.5">
          <h2 class="set-title">站点明细</h2>
          <span class="set-hint">{{ store.sites.length }} 个源</span>
          <span v-if="sourceProbing" class="set-hint text-accent">
            源探测中（{{ depthLabel(sourceProbeTask?.depth || sourceProbeDepth) }}）{{ sourceProbeTask?.finished || 0 }}/{{ sourceProbeTask?.total || 0 }}…
          </span>
          <span class="flex-1" />
          <!--
            源探测（手动触发）：勾选 = 只测勾的；没勾 + 筛选「全部」= 全量（后端 all，
            含锁定的隐私源）；其它筛选 = 只测当前筛选里的源。深度默认抽检。
          -->
          <!-- 深度分段选择：原生下拉控件违反 settings-controls-consistency 门禁 -->
          <div
            class="flex items-center gap-0.5 rounded-md bg-card p-0.5"
            title="探测深度：抽检=每源随机抽一集（推荐）；完整=逐集验播放（每站最多 50 集）；探活=只调 home"
          >
            <button
              v-for="d in (['sample', 'full', 'alive'] as const)"
              :key="d"
              class="rounded px-1.5 py-0.5 text-[11px] transition"
              :class="sourceProbeDepth === d ? 'bg-accent text-on-accent' : 'text-ink-3 hover:text-ink'"
              @click="sourceProbeDepth = d"
            >
              {{ depthLabel(d) }}
            </button>
          </div>
          <button
            class="rounded-md bg-accent px-2.5 py-1 text-[11px] text-on-accent hover:bg-accent/85 disabled:opacity-40"
            :title="sourceProbing ? '停止当前源探测（当前站点结束后生效）' : siteSel.size ? `源探测选中的 ${siteSel.size} 个源（探活 → 展示 → 抽一集播放）` : '源探测全部源：探活 → 展示 → 抽一集播放，逐源完整链路'"
            data-testid="settings-source-probe-action"
            @click="sourceProbing ? cancelSourceProbeTask() : startSourceProbeTask(siteSel.size ? [...siteSel] : undefined)"
          >
            {{ sourceProbing ? '取消探测' : siteSel.size ? `源探测选中(${siteSel.size})` : siteFilter === 'all' ? '源探测全部' : '源探测当前' }}
          </button>
          <button
            class="rounded-md bg-card px-2.5 py-1 text-[11px] hover:bg-card-hover"
            @click="probeSelected()"
            :disabled="probing"
            :title="siteSel.size ? `探活选中的 ${siteSel.size} 个源（秒级，只调 home）` : '探活当前筛选里的全部源（秒级）'"
          >
            {{ probing ? '探活中…' : siteSel.size ? `探活选中(${siteSel.size})` : siteFilter === 'all' ? '探活全部' : '探活当前' }}
          </button>
          <button
            class="rounded-md bg-card px-2.5 py-1 text-[11px] hover:bg-card-hover"
            title="完整源探测：探活 → tab/列表/剧集 → 逐集播放（诊断中心 → 源探测）"
            @click="closeSites(); router.push('/diagnostics?tab=probe')"
          >
            完整源探测
          </button>
          <button
            class="rounded-md bg-card px-2.5 py-1 text-[11px] hover:bg-card-hover"
            @click="closeSites()"
          >
            返回
          </button>
        </div>
        <!-- 筛选页签：按状态找源。270 个源靠滚动找不到的。 -->
        <div class="flex shrink-0 flex-wrap items-center gap-1 px-2.5 pt-2">
          <button
            v-for="t in siteFilterTabs"
            :key="t.id"
            class="rounded-md px-2 py-1 text-[11px] transition"
            :class="
              siteFilter === t.id
                ? 'bg-accent/20 text-accent'
                : 'text-ink-3 hover:bg-card-hover hover:text-ink'
            "
            @click="siteFilter = t.id; clearSel()"
          >
            {{ t.label }}<span class="ml-1 tabular-nums opacity-70">{{ t.n }}</span>
          </button>
          <input
            v-model="siteKeyword"
            placeholder="搜索名称 / api"
            class="ml-auto w-36 rounded-md border border-line bg-card-sunken px-2 py-1 text-[11px] text-ink-2 outline-none placeholder:text-ink-3/70"
          />
        </div>
        <!-- 批量操作条：只在有选中时出现，避免平时占一行 -->
        <div
          v-if="siteSel.size"
          class="mt-1.5 flex shrink-0 flex-wrap items-center gap-2 rounded-md bg-accent/10 px-2.5 py-1.5"
        >
          <span class="text-[11px] text-ink-2">已选 {{ selCount }} 个</span>
          <button
            class="rounded bg-hot/15 px-2 py-0.5 text-[11px] text-hot hover:bg-hot/25 disabled:opacity-40"
            :disabled="healthBusy === '__batch__'"
            @click="batchSetDisabled(true)"
          >
            批量停用
          </button>
          <button
            class="rounded bg-accent/15 px-2 py-0.5 text-[11px] text-accent hover:bg-accent/25 disabled:opacity-40"
            :disabled="healthBusy === '__batch__'"
            @click="batchSetDisabled(false)"
          >
            批量恢复
          </button>
          <button class="rounded px-2 py-0.5 text-[11px] text-ink-3 hover:bg-card-hover" @click="clearSel()">
            取消选择
          </button>
          <span class="flex-1" />
        </div>
        <!-- 一键处理当前筛选：这是最常用的入口 -->
        <div class="mt-1 flex shrink-0 flex-wrap items-center gap-2 px-2.5">
          <label class="flex cursor-pointer items-center gap-1.5 text-[11px] text-ink-3">
            <input
              type="checkbox"
              class="h-3 w-3 accent-accent"
              :checked="allVisibleSelected"
              @change="toggleSelAll()"
            />
            全选当前 {{ visibleSites.length }} 个
          </label>
          <button
            v-if="visibleSites.length"
            class="rounded px-2 py-0.5 text-[11px] text-hot hover:bg-hot/15"
            :disabled="healthBusy === '__batch__'"
            @click="disableAllVisible()"
          >
            停用当前全部
          </button>
          <span class="flex-1" />
          <button
            class="rounded px-2 py-0.5 text-[11px] text-ink-3 hover:bg-card-hover"
            @click="loadSearchCacheStats(); store.refreshSites(); loadHealthDetail(); loadSourceProbeState()"
          >
            刷新状态
          </button>
        </div>
        <p class="shrink-0 px-2.5 pt-1.5 text-[11px] text-ink-3">
          停用后搜索 / 直播 / 探活都会跳过该源；恢复会同时清掉自动降级状态。
          「已跳过」是临时拉黑（10 分钟后自动重试），「已停用」才是永久生效。
        </p>
        <p
          v-if="healthMsg"
          class="shrink-0 px-2.5 pt-1 text-[11px] leading-relaxed"
          :class="healthMsgOk ? 'text-ok' : 'text-warn'"
        >
          {{ healthMsg }}
        </p>
        <p v-if="sourceProbing" class="shrink-0 px-2.5 pt-1 text-[11px] text-accent">
          源探测中（{{ depthLabel(sourceProbeTask?.depth || sourceProbeDepth) }}）：已完成 {{ sourceProbeTask?.finished || 0 }}/{{ sourceProbeTask?.total || 0 }}，其中 {{ sourceProbeTask?.normal || 0 }} 通过…
        </p>
        <div
          tabindex="0"
          class="mt-1.5 min-h-0 flex-1 overflow-y-auto rounded-lg bg-field px-3 outline-none"
        >
<!-- 「未生效」：配置里写了，但本构建加载不了（加密壳 / jar 未装载 / 缺类） -->
<ul v-if="siteFilter === 'pending'" class="divide-y divide-line text-[13px]">
          <li v-if="!pendingFiltered.length" class="py-6 text-center text-xs text-ink-3">
            没有未生效的源
          </li>
          <li
            v-for="p in pendingFiltered"
            :key="'pending-' + p.key"
            class="flex items-start gap-3 py-2"
          >
            <div class="flex min-w-0 flex-1 flex-col gap-0.5">
              <div class="flex min-w-0 items-center gap-2">
                <span class="shrink-0 text-ink">{{ p.name || p.key }}</span>
                <span class="shrink-0 rounded bg-warn/15 px-1.5 py-0.5 text-[10px] text-warn">
                  未生效
                </span>
                <span class="min-w-0 truncate text-[11px] text-ink-3" :title="p.reason">
                  {{ p.reason }}
                </span>
              </div>
              <div class="flex min-w-0 items-center gap-2 text-[10px] text-ink-3">
                <code class="min-w-0 max-w-[22rem] shrink truncate rounded bg-field px-1.5 py-0.5" :title="p.api">
                  {{ p.api }}
                </code>
              </div>
            </div>
          </li>
        </ul>
        <ul v-else class="divide-y divide-line text-[13px]">
          <li v-if="!visibleSites.length" class="py-6 text-center text-xs text-ink-3">
            没有符合条件的源
          </li>
          <li
            v-for="s in visibleSites"
            :key="s.key"
            class="flex items-center gap-3 py-2"
            :class="s.health?.degraded || s.health?.disabled ? 'opacity-70' : ''"
          >
            <!-- 复选框：批量操作的入口 -->
            <input
              type="checkbox"
              class="h-3.5 w-3.5 shrink-0 accent-accent"
              :checked="siteSel.has(s.key)"
              :title="'选择 ' + s.name"
              @change="toggleSel(s.key)"
            />
            <!--
              ★ 两行布局，不要挤成一行。
              踩过（2026-10-30 截图）：原来全塞在一行里（名称 / api / 状态 /
              计数 / ext），总宽超过弹框 → 出现横向滚动条，而且 api 被压成
              `https://raw.gl…` 完全看不出是哪个源。
              改成：第一行「名称 + 状态 + 计数」，第二行「api + ext」，
              每行都能各自截断，不再互相挤压。
            -->
            <div class="flex min-w-0 flex-1 flex-col gap-0.5">
              <div class="flex min-w-0 items-center gap-2">
                <span class="shrink-0 text-ink">{{ s.name }}</span>
                <span
                  v-if="s.privacy"
                  class="shrink-0 rounded bg-warn/15 px-1.5 py-0.5 text-[10px] text-warn"
                  title="隐私源：锁定后从站点列表与搜索中隐藏"
                >
                  隐私
                </span>
                <span
                  class="shrink-0 rounded px-1.5 py-0.5 text-[10px]"
                  :class="healthClass(s)"
                >
                  {{ healthLabel(s) }}
                </span>
                <!-- 归因徽标：只对「源失效 / 解析异常 / 需配置」出现，正常源不占位 -->
                <span
                  v-if="diagBadge(s)"
                  class="shrink-0 rounded px-1.5 py-0.5 text-[10px]"
                  :class="diagClass(s)"
                  :title="s.health?.diagnosisText || ''"
                >
                  {{ diagBadge(s) }}
                </span>
                <span
                  class="min-w-0 truncate text-[11px] text-ink-3"
                  :title="healthDetail(s) + detailTip(s)"
                >
                  {{ healthDetail(s) }}
                </span>
              </div>
              <div class="flex min-w-0 items-center gap-2 text-[10px] text-ink-3">
                <!-- api 可收缩 + 截断；title 保留全文 -->
                <code class="min-w-0 max-w-[22rem] shrink truncate rounded bg-field px-1.5 py-0.5" :title="s.api">
                  {{ s.api }}
                </code>
                <!-- 源探测角标：浅层通过 / 失败 / 隐藏 / 未测（与站点选择弹窗同口径） -->
                <span
                  class="flex shrink-0 items-center gap-1"
                  :title="probeBadgeTip(s)"
                >
                  <span class="h-1.5 w-1.5 rounded-full" :class="probeBadge(s).dot" />
                  {{ probeBadge(s).label }}
                </span>
                <span v-if="s.ext" class="min-w-0 shrink truncate" :title="s.ext">{{ s.ext }}</span>
              </div>
            </div>
            <button
              class="shrink-0 rounded px-2 py-0.5 text-[11px] transition disabled:opacity-40"
              :class="
                s.health?.disabled
                  ? 'text-accent hover:bg-accent/15'
                  : 'text-ink-3 hover:bg-hot/15 hover:text-hot'
              "
              :disabled="healthBusy === s.key"
              :title="'调用 POST /api/health/degrade'"
              @click="toggleSiteDisabled(s)"
            >
              {{ healthBusy === s.key ? '…' : s.health?.disabled ? '恢复' : '停用' }}
            </button>
            <!--
              隐私标记：只有启用了隐私密码才出现，避免 270 行每行都多一个按钮。
              未解锁时点它 → 直接打开隐私对话框，而不是给一句“没权限”。
            -->
            <button
              v-if="store.privacy.configured"
              class="shrink-0 rounded px-2 py-0.5 text-[11px] transition disabled:opacity-40"
              :class="s.privacy ? 'text-warn hover:bg-warn/15' : 'text-ink-3 hover:bg-card-hover hover:text-ink'"
              :disabled="privacyBusy === s.key"
              :title="s.privacy ? '取消隐私标记：锁定后不再隐藏' : '设为隐私源：锁定后从列表与搜索中隐藏'"
              @click="toggleSitePrivacy(s)"
            >
              {{ privacyBusy === s.key ? '…' : s.privacy ? '取消隐私' : '设为隐私' }}
            </button>
            <button
              class="shrink-0 rounded px-2 py-0.5 text-[11px] text-ink-3 transition hover:bg-hot/15 hover:text-hot disabled:opacity-40"
              :disabled="removeSiteBusy === s.key"
              title="从当前配置里移除这个站（会先备份，可用「恢复上一次配置」撤回；内置站不能删）"
              @click="removeSite(s)"
            >
              {{ removeSiteBusy === s.key ? '…' : '移除' }}
            </button>
          </li>
        </ul>
        </div>
      </div>
    </div>
    </Teleport>
</template>
