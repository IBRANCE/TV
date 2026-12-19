<script setup lang="ts">
/**
 * 「帮助与指南」弹框（2026-12-10）。
 *
 * 设置页搜索框左侧「? 指南」打开；首页空态、转码错误等场景也复用同一个弹框。
 * 正文不在这里维护：主题表见 `help/guideTopics.ts`，文档正文在站点
 * `site/docs/guide/`，这里只给「一句话 + 深链」。
 *
 * TV 三条硬约定（与 AboutDialog 一致，缺一条就会"遥控器失灵"）：
 *     不 Teleport 会被顶栏盖住；scope 让方向键收窄在弹框内。
 *     重渲染会写 className，早调用会被抹掉）。
 *  3. 列表项本身就是可聚焦 button：tv-nav 的 `scrollIntoViewWithin` 会跟着
 *     多出一个无意义的停靠点，还把正常的按钮遍历打断）。
 */
import { nextTick, onMounted, ref, watch } from 'vue'
import { GUIDE_BASE, GUIDE_TOPICS, guideTopicById } from '@/help/guideTopics'

const props = defineProps<{
  open: boolean
  /** 从 `?help=1&topic=playback` 这类深链进来时，优先聚焦该主题 */
  initialTopic?: string
}>()

const emit = defineEmits<{
  (e: 'close'): void
  /** 打开文档站的具体页面（由设置页按端分流：桌面走系统浏览器 / TV 复制链接） */
  (e: 'open-doc', url: string): void
}>()

const closeBtn = ref<HTMLElement>()
const scroller = ref<HTMLElement>()

/** 把焦点交给 tv-nav（TV 壳）或原生 focus —— 与 AboutDialog 同一套判据。 */
function focusEl(el: HTMLElement | undefined | null, _pin = true): void {
  el?.focus()
}

function onOpen(): void {
  void nextTick(() => {
    const want = props.initialTopic ? guideTopicById(props.initialTopic) : null
    const list = scroller.value?.querySelectorAll<HTMLElement>('[data-guide-topic]')
    if (want && list?.length) {
      const hit = Array.from(list).find((el) => el.dataset.guideTopic === want.id)
      if (hit) {
        focusEl(hit)
        return
      }
    }
    // 没有指定主题 / 指定 id 不存在：落到第一项；再退到「关闭」保底
    focusEl(list?.[0] ?? closeBtn.value)
  })
}

watch(
  () => props.open,
  (v) => {
    if (v) onOpen()
  },
)

onMounted(() => {
  if (props.open) onOpen()
})

function openDoc(path: string): void {
  emit('open-doc', `${GUIDE_BASE}${path}`)
}
</script>

<template>
  <Teleport to="body">
    <div
      v-if="open"
      class="fixed inset-0 z-[120] flex items-center justify-center bg-black/70 p-4 sm:p-6"
      @click.self="emit('close')"
      @keydown.esc="emit('close')"
    >
      <div
        class="glass-dialog flex max-h-[85vh] w-full max-w-lg flex-col overflow-hidden rounded-xl border border-line-hover"
        role="dialog"
        aria-modal="true"
        aria-labelledby="help-title"
      >
        <div class="flex shrink-0 items-center gap-2.5 border-b border-line px-4 py-3">
          <span
            class="grid h-8 w-8 shrink-0 place-items-center rounded-full bg-accent/15 text-lg font-semibold text-accent"
            aria-hidden="true"
          >
            ?
          </span>
          <div class="min-w-0 flex-1">
            <h2 id="help-title" class="text-sm font-medium text-ink">帮助与指南</h2>
            <p class="mt-0.5 text-[11px] text-ink-3">选一项打开对应文档；TV 可用方向键选择</p>
          </div>
          <button
            type="button"
            class="shrink-0 rounded-md bg-card px-2.5 py-1.5 text-[11px] text-ink-2 transition hover:bg-card-hover hover:text-ink"
            title="打开完整文档站"
            @click="emit('open-doc', GUIDE_BASE)"
          >
            完整文档
          </button>
          <button
            ref="closeBtn"
            type="button"
            class="shrink-0 rounded-md bg-accent px-2.5 py-1.5 text-[11px] font-medium text-on-accent transition hover:bg-accent-dim"
            @click="emit('close')"
          >
            关闭
          </button>
        </div>

        <!--
          列表项就是滚动锚点：焦点移动时 tv-nav 会把它滚进视口。
        -->
        <div ref="scroller" class="min-h-0 flex-1 overflow-y-auto overscroll-contain p-2.5">
          <button
            v-for="(t, i) in GUIDE_TOPICS"
            :key="t.id"
            type="button"
            :data-guide-topic="t.id"
            class="flex w-full items-center gap-3 rounded-lg border border-line/60 bg-field/40 px-3 py-2.5 text-left transition hover:border-accent/40 hover:bg-card-hover"
            @click="openDoc(t.path)"
          >
            <span class="min-w-0 flex-1">
              <span class="block text-[13px] font-medium text-ink">{{ t.title }}</span>
              <span class="mt-0.5 block text-[11px] leading-relaxed text-ink-3">{{ t.desc }}</span>
            </span>
            <svg
              class="h-4 w-4 shrink-0 text-ink-3"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              stroke-width="2"
              aria-hidden="true"
            >
              <path d="m9 18 6-6-6-6" />
            </svg>
          </button>
        </div>

        <p class="shrink-0 border-t border-line px-4 py-2 text-[10px] leading-relaxed text-ink-3">
          TV 上「打开」会把文档链接复制到剪贴板；完整内容在文档站
          <span class="text-ink-2">{{ GUIDE_BASE }}</span>
        </p>
      </div>
    </div>
  </Teleport>
</template>
