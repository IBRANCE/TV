/**
 * AI 一级入口（顶栏 / 窄屏底栏）的显隐。
 *
 * ★ 判据与 `ai/llm.ts` 的 `llmReady()` 同口径：开关 + 密钥。
 *   `baseUrl` 有默认值，永远非空，所以不必在这里重复判它。
 * ★ **不要 import `ai/llm`**：入口组件在首屏，AI 编排代码必须保持 lazy
 *   （未配模型的用户不该为 AI 下载 JS）。这里只读 `stores/prefs`，
 *   不把 AI 模块拉进首屏 chunk。
 * ★ 跟随 `meow:prefs`：设置页保存模型配置后入口要立刻出现/消失，
 *   不能等刷新页面。
 */
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { getPrefs, type Prefs } from '@/stores/prefs'

/** 纯判据，单测直接验它；与 llmReady() 保持一致 */
export function aiEntryEnabled(p: Prefs): boolean {
  return p.llmEnabled === true && !!p.llmApiKey
}

export function useAiEntry() {
  const visible = ref(aiEntryEnabled(getPrefs()))

  function onPrefsChanged(e: Event) {
    const detail = (e as CustomEvent<Prefs>).detail
    visible.value = aiEntryEnabled(detail && typeof detail === 'object' ? detail : getPrefs())
  }

  onMounted(() => window.addEventListener('meow:prefs', onPrefsChanged))
  onBeforeUnmount(() => window.removeEventListener('meow:prefs', onPrefsChanged))

  return visible
}
