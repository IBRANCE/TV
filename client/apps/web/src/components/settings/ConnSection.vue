<script setup lang="ts">
// 连接分区（二期拆分）：模板整体搬自 SettingsView.vue，不改行为。
// 状态在 connState.ts；依赖 store 的 watch 留在组件 setup（有组件生命周期）。
import { watch } from 'vue'
import { isDesktop } from '@/api'
import { useAppStore } from '@/stores/app'
import { backendPlugin } from './pluginState'
import {
  apiBusy,
  apiDirty,
  apiManagedByPlugin,
  apiMsg,
  apiMsgOk,
  apiPlaceholder,
  apiUrl,
  authSaved,
  authToken,
  initConnState,
  manualApi,
  offlineHint,
  closeWebScanDialog,
  openWebScanDialog,
  pickWebFound,
  startWebScan,
  saveAndReconnect,
  saveAuthToken,
  saveWebScan,
  syncApiUrlFromRuntime,
  usePluginBackend,
  webScan,
} from './connState'
import { badCount, extCount, skippedCount, toggleSites, unsupportedCount } from './sourceState'

const store = useAppStore()
const desktop = isDesktop()
initConnState()

/**
 * 插件晚于页面就绪时，把真实地址填进输入框。
 *
 * 只在**用户没在编辑**时同步：store.online 翻转时可能正好有人刚敲了半截地址，
 * 无条件同步会把它冲掉。
 */
watch(
  () => store.online,
  (on) => {
    if (on && desktop && !manualApi.value && !apiDirty.value) syncApiUrlFromRuntime()
  },
)
</script>

<template>
      <div class="set-head">
        <slot name="title" />
        <span class="set-hint">后端地址 · 站点概览</span>
        <span class="set-actions flex flex-wrap items-center gap-2">
          <span
            class="inline-flex items-center gap-1.5 rounded-full px-2 py-0.5 text-[11px]"
            :class="store.online ? 'bg-ok/15 text-ok' : 'bg-hot/15 text-hot'"
          >
            <span
              class="h-1.5 w-1.5 rounded-full"
              :class="store.online ? 'bg-ok' : 'bg-hot'"
            />
            {{ store.online ? '已连接' : '未连接' }}
          </span>
          <!--
            A3（2026-12-04）：摘要直接点开站点明细。
            同一组数字原来在摘要和「站点明细（N）」按钮各说一遍，
            用户不知道该点哪个；现在摘要就是入口，按钮只留标题。
          -->
          <button
            v-if="store.online"
            class="text-left text-[11px] text-ink-3 underline decoration-dotted underline-offset-2 transition hover:text-ink"
            title="打开站点明细：逐个看/停用源"
            data-testid="settings-conn-summary"
            @click="toggleSites"
          >
            {{ store.sites.length }} 源 · {{ extCount }} 个扩展<template v-if="badCount">
              · {{ badCount }} 不可用</template><template v-if="unsupportedCount">
              · {{ unsupportedCount }} 待配置</template><template v-if="skippedCount">
              · {{ skippedCount }} 搜索时跳过</template>
          </button>
          <span v-else class="text-[11px] text-ink-3">{{ offlineHint }}</span>
        </span>
      </div>
      <div class="flex flex-wrap items-center gap-2.5">
        <span class="w-20 shrink-0 text-xs text-ink-3">后端地址</span>
        <!--
          输入框始终可编辑：插件托管时也允许改（改完点右边按钮就切到远端）。
          原来这里 readonly + 隐藏保存，扫描到的地址填进来却没法保存（2026-11-20 修）。
        -->
        <input
          v-model="apiUrl" data-testid="settings-conn-api-url"
          :placeholder="apiPlaceholder"
          class="min-w-[16rem] max-sm:min-w-[10rem] flex-1 rounded-md border border-line bg-field px-2.5 py-1.5 font-mono text-xs outline-none transition focus:border-accent"
          :title="
            apiManagedByPlugin
              ? '当前由「TV 后端」插件自动分配；填入别的地址即切到远端'
              : '手填的后端地址；点右侧「用插件」可恢复自动'
          "
          @input="apiDirty = true"
          @keyup.enter="saveAndReconnect"
        />
        <!-- 保存与重连合成一个动作：只点「重连」不会用上新填的地址（旧行为） -->
        <button
          class="rounded-md bg-accent px-3 py-1.5 text-xs font-medium text-on-accent transition hover:bg-accent-dim disabled:opacity-40"
          :disabled="apiBusy"
          @click="saveAndReconnect"
        >
          {{ apiBusy ? '连接中…' : '保存并重连' }}
        </button>
        <button
          v-if="desktop && manualApi"
          class="rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover focus-visible:outline focus-visible:outline-2 focus-visible:outline-accent/60"
          title="清掉手填地址，改回由本机插件提供后端"
          data-testid="settings-conn-use-plugin"
          @click="usePluginBackend"
        >
          用插件
        </button>
      </div>
      <p
        v-if="apiMsg"
        class="mt-1.5 text-[11px]"
        :class="apiMsgOk ? 'text-ok' : 'text-hot'"
      >
        {{ apiMsg }}
      </p>
      <!--
        同时存在「本机插件在跑」与「手填远端」时，resolveBase 用手填值。
        这本身是合法形态（临时连 NAS 调试），但不说清楚用户会以为用的是插件。
      -->
      <p
        v-if="desktop && manualApi && backendPlugin && backendPlugin.phase === 'ready'"
        class="mt-1.5 text-[11px] text-ink-2"
      >
        手填地址优先：本机插件虽然在运行（{{ backendPlugin.base }}），请求仍走
        {{ manualApi }}。要改用本机，点「用插件」。
      </p>
      <div class="mt-2 flex flex-wrap items-center gap-2.5">
        <span class="w-20 shrink-0 text-xs text-ink-3">写操作令牌</span>
        <input
          v-model="authToken" data-testid="settings-conn-auth-token"
          type="password"
          autocomplete="off"
          placeholder="后端 policy.json 未设 authToken 时留空"
          class="min-w-[16rem] max-sm:min-w-[10rem] flex-1 rounded-md border border-line bg-field px-2.5 py-1.5 font-mono text-xs outline-none transition focus:border-accent"
          title="对应后端数据目录 policy.json 的 authToken；只存本机，不参与跨端同步与备份"
          @keyup.enter="saveAuthToken"
        />
        <button
          class="rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover focus-visible:outline focus-visible:outline-2 focus-visible:outline-accent/60"
          @click="saveAuthToken"
        >
          {{ authSaved ? '已保存' : '保存' }}
        </button>
      </div>
      <!-- Web 端：没有插件，必须填地址 —— 这条不能只靠 placeholder 暗示 -->
      <p v-if="!desktop" class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
        没有本机插件，需要填可访问的后端地址（NAS / 自建 / 远程后端）；留空则用同源
        <code class="rounded bg-field px-1">/api</code>。
      </p>
      <!-- PC 端：地址由插件决定，强调不要写死 -->
      <p v-else-if="apiManagedByPlugin" class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
        留空时地址由「TV 后端」插件自动分配，端口冲突会顺延；要连别的机器（NAS /
        自建远程后端），扫描或直接填上面的地址再点「保存并重连」。
      </p>
      <!--
        Web / PC：没有原生 LanScan，用页面 fetch 探 /api/health。https 页面拦
        http 探测，工具里会给出对应提示。
        ★ 改成弹框（2026-11-20）：结果不再铺在设置页里，避免"扫完滚走了就找不到"；
          弹框内是「扫描 → 选中 → 保存并重连」的完整动作链。
      -->
      <div class="mt-3 flex flex-wrap items-center gap-2">
        <button
          class="rounded-md bg-card px-3 py-1.5 text-xs font-medium transition hover:bg-card-hover focus-visible:outline focus-visible:outline-2 focus-visible:outline-accent/60"
          data-testid="settings-conn-scan"
          @click="openWebScanDialog()"
        >
          扫描局域网
        </button>
        <span class="text-[11px] text-ink-3">
          扫同网段 30010 / 9979 端口的后端，弹框里选中后一键保存并重连
        </span>
      </div>
    <!-- ══════════ PC / Web 扫描局域网弹框 ══════════
      ★ 必须 Teleport 到 body：本弹层在 App.vue 的 `<main class="relative z-10">`
        内部，顶栏是 `sticky z-30` 且在外面，不跳出去会被顶栏压住
        （扫码弹层踩过，见下方注释）。
      ★ 与 TV 连接弹层同构：扫描列表 → 选中填入 → 「保存并重连」。
        区别只在探测通道（这里是页面 fetch，TV 是原生 socket）。
    -->
    <Teleport to="body">
      <div
        v-if="webScan.open"
        class="fixed inset-0 z-[120] flex items-center justify-center bg-black/70 p-6"
        @click.self="closeWebScanDialog()"
      >
        <div
          class="flex max-h-full w-full max-w-xl flex-col overflow-hidden rounded-xl border border-line bg-base p-1.5"
          style="box-shadow: 0 24px 60px -12px rgba(0, 0, 0, 0.75)"
        >
          <div class="set-head shrink-0 px-2.5 pt-2.5">
            <h2 class="set-title">连接后端</h2>
            <span class="set-hint">扫描局域网 · 手填地址</span>
            <span class="flex-1" />
            <button
              class="rounded-md bg-card px-2.5 py-1 text-[11px] hover:bg-card-hover"
              @click="closeWebScanDialog()"
            >
              关闭
            </button>
          </div>
          <div
            class="min-h-0 flex-1 overflow-y-auto px-2.5 pb-2.5"
            style="max-height: calc(100vh - 9rem)"
          >
            <div class="flex items-center justify-between">
              <span class="text-xs text-ink-2">局域网里的 TV 服务</span>
              <button
                class="rounded-md bg-card px-2.5 py-1 text-[11px] hover:bg-card-hover disabled:opacity-40"
                :disabled="webScan.scanning"
                data-testid="settings-conn-scan-refresh"
                @click="startWebScan()"
              >
                {{ webScan.scanning ? '扫描中…' : '重新扫描' }}
              </button>
            </div>
            <div class="mt-1.5 flex flex-col gap-1">
              <button
                v-for="f in webScan.found"
                :key="f.url"
                class="w-full rounded-md border border-line bg-card px-3 py-2 text-left text-xs transition hover:border-accent/50 hover:bg-card-hover focus-visible:outline focus-visible:outline-2 focus-visible:outline-accent"
                :title="`版本 ${f.version} · ${f.sites} 个站点，点击填入地址`"
                @click="pickWebFound(f)"
              >
                <span class="font-mono">{{ f.url }}</span>
                <span class="ml-2 text-[11px] text-ink-3">
                  v{{ f.version }} · {{ f.sites }} 站点
                </span>
              </button>
              <p v-if="webScan.scanning" class="text-[11px] text-ink-3">扫描中，请稍候…</p>
              <p v-else-if="webScan.msg" class="text-[11px] text-ink-3">{{ webScan.msg }}</p>
            </div>
            <div class="mt-4">
              <span class="mb-1 block text-[11px] text-ink-3">后端地址</span>
              <input
                v-model="webScan.api"
                class="w-full rounded-md border border-line bg-field px-2.5 py-1.5 font-mono text-xs outline-none transition focus:border-accent"
                placeholder="http://192.168.1.10:30010"
                @keyup.enter="saveWebScan()"
              />
              <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
                {{
                  desktop
                    ? '留空表示由「TV 后端」插件自动分配；填了就切到那台后端。'
                    : '留空 = 同源 /api；填了就切到那台后端。'
                }}
              </p>
            </div>
          </div>
          <div class="shrink-0 border-t border-line px-4 py-3">
            <button
              class="w-full rounded-md bg-accent px-3 py-2 text-sm font-medium text-on-accent hover:bg-accent-dim disabled:opacity-40"
              :disabled="apiBusy"
              data-testid="settings-conn-scan-save"
              @click="saveWebScan()"
            >
              {{ apiBusy ? '连接中…' : '保存并重连' }}
            </button>
          </div>
        </div>
      </div>
    </Teleport>
</template>
