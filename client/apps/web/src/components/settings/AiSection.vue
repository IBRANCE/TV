<script setup lang="ts">
import { ref } from 'vue'
import ToggleSwitch from '@/components/common/ToggleSwitch.vue'
import { fetchPolicy, isDesktop, savePolicy } from '@/api'
import { LLM_PRESETS, chat, llmConfig, saveLlmConfig } from '@/ai/llm'
import { prefs, update } from './prefsState'

const desktop = isDesktop()

// ---------------------------------------------------------------- AI 助手
//
// docs/47 §4.3：配置存客户端 prefs（与 meow.api 同层），不进后端 policy.json。
// 这里是**唯一入口**——没有它用户只能改 localStorage，等于功能不存在。
//
// ★ 未配置时诊断功能照常工作（规则层零 LLM 依赖），只是少了人话解释。
//   所以本分区不做成必填，也不在未填时禁用任何东西。
const llm = ref({ ...llmConfig() })
const llmMsg = ref('')
const llmMsgOk = ref(true)
/** 正在测连通性 */
const llmBusy = ref(false)

/** 拉一个预设（省去手抄地址；model 仍可自改） */
function pickPreset(id: string) {
  const p = LLM_PRESETS.find((x) => x.id === id)
  if (!p) return
  llm.value.baseUrl = p.baseUrl
  llm.value.model = p.model
  if (!llm.value.apiKey) llm.value.apiKey = ''
  persistLlm()
}

function persistLlm() {
  saveLlmConfig({
    enabled: llm.value.enabled,
    baseUrl: llm.value.baseUrl.trim(),
    apiKey: llm.value.apiKey.trim(),
    model: llm.value.model.trim(),
    maxTokens: llm.value.maxTokens,
    historyRounds: Math.max(0, Math.min(10, Number(llm.value.historyRounds) || 0)),
  })
  // ★ 开关一开就把后端的模型转发也打开（见 syncRelaySwitch 的注释）
  void syncRelaySwitch()
}

function setLlmEnabled(v: boolean) {
  llm.value.enabled = v
  persistLlm()
}

/**
 * 把「启用」这个开关同步到后端的 `llmRelay.enabled`。
 *
 * <p><b>为什么需要</b>（2026-10-30 用户反馈"已经启用了，怎么还有开关控制"）：
 * 原来有**两个**开关——设置页这个只是前端偏好（localStorage 的 llmEnabled），
 * 而 Web/TV 调模型必须经后端 `/api/llm/relay`，后者由 policy.json 的
 * llmRelay.enabled 控制且**默认 false**。于是用户把开关打开、填好 Key，
 * 点测试仍然提示"后端没开模型中转"，而界面上没有任何地方能改那个 policy。
 *
 * <p>现在以一个开关为准：前端这个打开 → 顺手把后端也打开；关掉 → 一并关掉。
 * policy 里的字段保留（自建实例仍可在配置文件里强制关闭），
 * 但用户不需要知道它的存在。
 *
 * <p>同步失败不报错：PC 端走壳、根本用不到 relay，那种情况下写不进去也无所谓。
 */
async function syncRelaySwitch() {
  try {
    const cur = await fetchPolicy()
    const relay = (cur as Record<string, unknown>).llmRelay as
      | { enabled?: boolean }
      | undefined
    if (!!relay?.enabled === !!llm.value.enabled) return
    await savePolicy({ ...cur, llmRelay: { ...(relay || {}), enabled: !!llm.value.enabled } })
  } catch {
    /* 后端不可达 / 老版本没有这个字段：保持现状，不打扰用户 */
  }
}

/** 真发一次最小请求，比"保存成功"有用得多 */
async function testLlm() {
  persistLlm()
  llmBusy.value = true
  llmMsg.value = ''
  try {
    const r = await chat([
      { role: 'user', content: '只回复两个字：可用' },
    ])
    if (r.ok) {
      llmMsgOk.value = true
      llmMsg.value = `连通（模型回复：${r.text.slice(0, 20)}）`
    } else {
      llmMsgOk.value = false
      llmMsg.value = r.error
    }
  } finally {
    llmBusy.value = false
  }
}
</script>

<template>
      <div class="set-head">
        <slot name="title" />
        <span class="set-hint">用一句话解释播放失败的原因</span>
      </div>

      <div class="set-sub">
        <span class="font-medium text-ink-2">模型连接</span>
        <span>不填也能用：规则判断在本地完成，模型只负责把结论说成人话</span>
        <label class="ml-auto flex items-center gap-2 text-[11px] text-ink-3">
          <span>启用</span>
          <ToggleSwitch
            :model-value="llm.enabled" data-testid="settings-ai-enable"
            label="启用 AI 模型"
            @update:model-value="setLlmEnabled"
          />
        </label>
      </div>

      <p class="text-[11px] leading-relaxed text-ink-3">
        播放失败时，错误页会自动分析原因并给出下一步。
        <b>不填模型也能用</b>——规则判断在本地完成，模型只负责把结论说得更像人话。
      </p>

      <div class="mt-3 flex flex-wrap items-center gap-2">
        <span class="text-[11px] text-ink-3">快速填入</span>
        <button
          v-for="p in LLM_PRESETS"
          :key="p.id"
          class="set-chip"
          :title="p.note"
          @click="pickPreset(p.id)"
        >
          {{ p.label }}
        </button>
      </div>

      <div class="mt-3 space-y-2">
        <div class="flex flex-wrap items-center gap-2.5">
          <span class="w-16 shrink-0 text-xs text-ink-3">接口地址</span>
          <input
            v-model="llm.baseUrl" data-testid="settings-ai-base-url"
            placeholder="http://host:8788/v1 （OpenAI 兼容端点）"
            class="min-w-[18rem] max-sm:min-w-[10rem] flex-1 rounded-md border border-line bg-field px-2.5 py-1.5 font-mono text-xs outline-none transition focus:border-accent"
            @change="persistLlm"
          />
        </div>
        <div class="flex flex-wrap items-center gap-2.5">
          <span class="w-16 shrink-0 text-xs text-ink-3">模型</span>
          <input
            v-model="llm.model" data-testid="settings-ai-model"
            placeholder="deepseek-v4.1-flash"
            class="min-w-[12rem] max-sm:min-w-[10rem] flex-1 rounded-md border border-line bg-field px-2.5 py-1.5 font-mono text-xs outline-none transition focus:border-accent"
            @change="persistLlm"
          />
          <span class="text-[11px] text-ink-3">可自填，不限定厂商</span>
        </div>
        <div class="flex flex-wrap items-center gap-2.5">
          <span class="w-16 shrink-0 text-xs text-ink-3">API Key</span>
          <input
            v-model="llm.apiKey" data-testid="settings-ai-api-key"
            type="password"
            placeholder="sk-... 或自建网关的 key"
            class="min-w-[18rem] max-sm:min-w-[10rem] flex-1 rounded-md border border-line bg-field px-2.5 py-1.5 font-mono text-xs outline-none transition focus:border-accent"
            @change="persistLlm"
          />
        </div>
      </div>

      <div class="mt-3 flex flex-wrap items-center gap-2.5">
        <span class="w-16 shrink-0 text-xs text-ink-3">上下文</span>
        <input
          v-model.number="llm.historyRounds" data-testid="settings-ai-history-rounds"
          type="number"
          min="0"
          max="10"
          class="w-20 rounded-md border border-line bg-field px-2.5 py-1.5 text-xs outline-none transition focus:border-accent"
          @change="persistLlm"
        />
        <span class="text-[11px] text-ink-3">
          保留最近几轮问答（0–10，0 = 不带历史）。
          带上文后「庆余年怎么样」→「那就第二季第一集」这种追问才接得上。
        </span>
      </div>

      <div class="mt-2.5 flex flex-wrap items-center gap-2">
        <button
          class="rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover disabled:opacity-40"
          :disabled="llmBusy || !llm.baseUrl || !llm.apiKey"
          @click="testLlm" data-testid="settings-ai-test"
        >
          {{ llmBusy ? '测试中…' : '测试连接' }}
        </button>
        <span v-if="llmMsg" class="text-[11px]" :class="llmMsgOk ? 'text-ok' : 'text-hot'">
          {{ llmMsg }}
        </span>
      </div>

      <p class="mt-2 text-[11px] leading-relaxed text-ink-3">
        Key 只存本机，不进备份。推理模型会自动加大输出预算，避免思考过程挤掉回答。
      </p>
      <p v-if="!desktop" class="mt-1 text-[11px] leading-relaxed text-ink-3">
        Web / TV 通过后端转发；上面的「启用」是唯一开关。
      </p>

</template>
