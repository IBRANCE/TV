/**
 * 错误页诊断域（docs/47 §2.7）：规则层出结论，模型补一句解释。
 *
 * 从 `views/PlayView.vue` 原样搬出（行为未改）。域内只依赖播放页已有的
 * 错误/线路状态，动作（换线/重试/转码/日志页）由调用方注入。
 */
import { ref } from 'vue'
import type { ComputedRef, Ref } from 'vue'
import type { Router } from 'vue-router'
import { explainDiagnosis } from '@/ai/llm'
import { meowDiagnose } from '@/ai/tools'
import type { Diagnosis } from '@/ai/diagnose'
import type { PlayErrorKind } from '@/utils/playError'
import type { PlayResult } from '@/api/types'

export interface DiagnosisDeps {
  router: Router
  flag: Ref<string>
  lines: Ref<Array<{ name: string }>>
  error: Ref<string>
  errorSource: Ref<"fetch" | "play">
  hopError: Ref<string>
  play: Ref<PlayResult | null>
  lastPlayKind: Ref<PlayErrorKind | "">
  switchToNextLine: () => void
  retryFromError: () => void
  tryTranscode: (src: string) => void
}

export function useDiagnosis(deps: DiagnosisDeps) {
  const { router, flag, lines, error, errorSource, hopError, play, lastPlayKind } = deps
  const { switchToNextLine, retryFromError, tryTranscode } = deps
// ---- 诊断（docs/47 §2.7：主入口就是这张错误页，不是悬浮按钮）----
//
// 规则层零 LLM 依赖、100ms 出结论、断网也能跑；explanation 由模型补，
// 拿不到就是 null，此时只显示 suggestion.text，UI 不做任何区分
// （§2.6：用户不该看到"你没配模型所以只有半套功能"）。
const diagnosis = ref<Diagnosis | null>(null)
const explainText = ref('')
const explainBusy = ref(false)

/**
 * 错误页出现后跑一次诊断。
 *
 * 为什么延后一拍：hls.js 的错误是异步到达的，错误页刚显示时
 * `__playerDebug.lastError` 可能还没写进去，立刻诊断会得到"未发现故障特征"。
 */
async function runDiagnosis() {
  diagnosis.value = null
  explainText.value = ''
  await new Promise((r) => setTimeout(r, 260))
  try {
    const r = await meowDiagnose({
      line: flag.value,
      lines: lines.value.map((l) => l.name),
      watchdogFired:
        !!error.value &&
        errorSource.value === 'play' &&
        (lastPlayKind.value === 'timeout' || lastPlayKind.value === 'stall'),
      parse: play.value?.parse,
      // 「我们这一跳」的原因：诊断靠它把"没有 ffmpeg"和"网络超时"分开
      hopError: hopError.value,
    })
    if (r.ok && r.data) {
      diagnosis.value = r.data
      // 有人话解释就补上；没有就保持空（不提示"未配置"）
      void (async () => {
        explainBusy.value = true
        try {
          const t = await explainDiagnosis(r.data!)
          if (t) explainText.value = t
        } finally {
          explainBusy.value = false
        }
      })()
    }
  } catch {
    // 诊断失败不能影响错误页本身——用户至少还能看到原始错误与换线按钮
  }
}

/**
 * 执行诊断建议。
 *
 * 只认契约里的 8 个 action（§2.8），未知值一律当 none 处理，不猜。
 */
function applySuggestion() {
  const a = diagnosis.value?.suggestion?.action
  switch (a) {
    case 'switch_line':
      switchToNextLine()
      break
    case 'switch_source':
      switchToNextLine()
      break
    case 'retry':
      retryFromError()
      break
    case 'transcode': {
      const raw = play.value?.url
      const u = typeof raw === 'string' ? raw : ''
      if (u) void tryTranscode(u)
      break
    }
    case 'open_logs':
      void router.push({ name: 'logs' })
      break
    default:
      // none / refresh_danmaku / disable_source：这里没有对应入口，只展示
      break
  }
}

  return { diagnosis, explainText, explainBusy, runDiagnosis, applySuggestion }
}
