<script setup lang="ts">
/**
 * 播放失败页（错误页）：两级错误文案 + 本轮线路清单 + 诊断卡 + 出口按钮。
 *
 * 从 `views/PlayView.vue` 原样搬出（行为未改）：文案由播放页算好（含「本端没有
 * 转码能力」的降级），这里只负责渲染与把点击发回去 —— 错误页是诊断主入口，
 * 不是悬浮按钮（docs/47 §2.7）。
 */
import { CAUSE_LABEL, type Diagnosis } from '@/ai/diagnose'

defineProps<{
  /** 首行主文案（已按转码能力降级） */
  mainText: string
  /** 第二行：我们这一跳失败的原因，或转码缺失时的可执行下一步 */
  subText: string
  /** 是否显示「播放与转码」指南入口（命中本端没有转码能力时） */
  showGuide: boolean
  /** 「拿不到地址」与「拿到了但播不出来」的提示不同 */
  fetchError: boolean
  lineAttempts: Array<{ name: string; human: string }>
  allLinesFailed: boolean
  diagnosis: Diagnosis | null
  explainText: string
  explainBusy: boolean
  /** 下一条候选线路（空 = 没有可换的，按钮退回「重试全部」） */
  nextLineName: string
}>()

const emit = defineEmits<{
  retry: []
  nextLine: []
  back: []
  guide: []
  applySuggestion: []
}>()
</script>

<template>
  <div data-testid="play-error" class="grid h-full place-items-center px-6">
    <div class="max-w-md text-center">
      <div class="text-4xl opacity-40">🎬</div>
      <p class="mt-4 text-sm text-ink-2">{{ mainText }}</p>
      <p v-if="subText" data-testid="play-error-sub" class="mt-1.5 text-xs text-ink-3">（{{ subText }}）</p>
      <button
        v-if="showGuide"
        data-testid="play-error-guide"
        type="button"
        class="mt-2.5 rounded-full border border-line bg-card px-3 py-1.5 text-xs text-ink-2 transition hover:bg-card-hover"
        @click="emit('guide')"
      >
        看《播放与转码》说明
      </button>
      <p v-if="fetchError" class="mt-2 text-xs text-ink-3">
        提示：这条线路没能取到播放地址（源站可能临时不可用），换个线路或换个源试试
      </p>
      <ul
        v-if="lineAttempts.length"
        data-testid="play-error-lines"
        class="mx-auto mt-3 max-w-md space-y-1 text-left text-xs"
      >
        <li v-for="a in lineAttempts" :key="a.name" class="flex gap-2">
          <span class="text-warn">❌</span>
          <span class="shrink-0 text-ink-2">{{ a.name }}</span>
          <span class="text-ink-3">{{ a.human }}</span>
        </li>
      </ul>
      <p v-if="allLinesFailed" class="mt-2 text-xs text-ink-3">
        {{ lineAttempts.length }} 条线路都失败了：稍后再试，或换个源
      </p>
      <div
        v-if="diagnosis && (diagnosis.cause || diagnosis.suggestion.action !== 'none')"
        data-testid="play-error-diagnosis"
        class="mt-4 rounded-lg border border-white/10 bg-white/[0.04] px-3.5 py-3 text-left"
      >
        <div class="flex flex-wrap items-center gap-2 text-[11px] text-ink-3">
          <span class="rounded bg-accent/15 px-1.5 py-0.5 font-medium text-accent">
            {{ diagnosis.cause ? CAUSE_LABEL[diagnosis.cause.code] || diagnosis.cause.code : '未发现故障特征' }}
          </span>
          <span v-if="diagnosis.cause">置信度 {{ diagnosis.cause.confidence }}</span>
          <span v-if="explainBusy" class="opacity-60">AI 正在解释…</span>
        </div>
        <p class="mt-1.5 text-xs leading-relaxed text-ink-2">
          {{ explainText || diagnosis.suggestion.text }}
        </p>
        <button
          v-if="diagnosis.suggestion.action !== 'none' && diagnosis.suggestion.action !== 'refresh_danmaku'"
          data-testid="play-error-apply"
          class="mt-2 rounded bg-white/10 px-2.5 py-1 text-[11px] text-ink-2 transition hover:bg-white/16 hover:text-ink"
          @click="emit('applySuggestion')"
        >
          按建议处理
        </button>
      </div>
      <div class="mt-5 flex flex-wrap items-center justify-center gap-2">
        <button
          v-if="nextLineName"
          data-testid="play-error-next-line"
          class="rounded-md bg-accent px-4 py-2 text-sm font-medium text-on-accent hover:bg-accent-dim"
          @click="emit('nextLine')"
        >
          切换到「{{ nextLineName }}」
        </button>
        <button
          data-testid="play-error-retry"
          class="rounded-md bg-white/10 px-4 py-2 text-sm transition hover:bg-white/16"
          @click="emit('retry')"
        >
          {{ nextLineName ? '重试' : '重试全部' }}
        </button>
        <button
          data-testid="play-error-back"
          class="rounded-md bg-white/8 px-4 py-2 text-sm text-ink-2 transition hover:bg-white/14"
          @click="emit('back')"
        >
          返回
        </button>
      </div>
    </div>
  </div>
</template>
