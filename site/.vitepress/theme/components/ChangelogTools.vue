<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vitepress'

/**
 * 更新日志页的工具条：跳到最新 + 按大版本筛选。
 *
 * 页面是构建期从 CHANGELOG.md 生成的静态 markdown，没有交互能力。
 * 这里在 changelog 路由下把每个 `h2`（版本号）之后的兄弟节点视为一个分组，
 * 按版本前缀（1.3 / 1.2 / 1.1 …）显隐。只在 changelog 页生效，其他页面不渲染。
 */
const route = useRoute()
const isChangelog = computed(() => /\/reference\/changelog(\.html)?$/.test(route.path))

const series = ref<string[]>([])
const active = ref('all')

type Group = { version: string; nodes: HTMLElement[] }
let groups: Group[] = []

function collect() {
  const doc = document.querySelector('.vp-doc')
  if (!doc) return
  groups = []
  const heads = Array.from(doc.querySelectorAll('h2')).filter((h) =>
    /^\d+\.\d+\.\d+/.test((h.textContent || '').trim()),
  )
  for (const h of heads) {
    const version = (h.textContent || '').trim().match(/^\d+\.\d+\.\d+/)![0]
    const nodes: HTMLElement[] = [h as HTMLElement]
    let sib = h.nextElementSibling as HTMLElement | null
    while (sib && sib.tagName !== 'H2') {
      nodes.push(sib)
      sib = sib.nextElementSibling as HTMLElement | null
    }
    groups.push({ version, nodes })
  }
  const set = new Set(groups.map((g) => g.version.split('.').slice(0, 2).join('.')))
  series.value = Array.from(set).sort().reverse()
}

function apply() {
  for (const g of groups) {
    const hit = active.value === 'all' || g.version.startsWith(active.value + '.')
    for (const n of g.nodes) n.style.display = hit ? '' : 'none'
  }
}

function jumpLatest() {
  const first = groups[0]?.nodes[0]
  first?.scrollIntoView({ behavior: 'smooth', block: 'start' })
}

let timer = 0

function schedule() {
  if (!isChangelog.value) return
  clearTimeout(timer)
  timer = window.setTimeout(() => {
    collect()
    active.value = 'all'
    apply()
  }, 240)
}

watch(
  () => route.path,
  async () => {
    if (!isChangelog.value) return
    await nextTick()
    schedule()
  },
)

// SSR 阶段没有 window，首次收集放到挂载后
onMounted(async () => {
  if (!isChangelog.value) return
  await nextTick()
  schedule()
})

watch(active, apply)

onBeforeUnmount(() => {
  clearTimeout(timer)
  for (const g of groups) for (const n of g.nodes) n.style.display = ''
})
</script>

<template>
  <div v-if="isChangelog && series.length" class="mw-cltools">
    <button class="mw-cltools-latest" type="button" @click="jumpLatest">↑ 最新版本</button>
    <div class="mw-cltools-series" role="group" aria-label="按版本系列筛选">
      <button
        type="button"
        :class="['mw-cltools-chip', active === 'all' ? 'is-on' : '']"
        @click="active = 'all'"
      >
        全部
      </button>
      <button
        v-for="s in series"
        :key="s"
        type="button"
        :class="['mw-cltools-chip', active === s ? 'is-on' : '']"
        @click="active = s"
      >
        {{ s }}.x
      </button>
    </div>
  </div>
</template>

<style scoped>
.mw-cltools {
  position: sticky;
  top: calc(var(--vp-nav-height) + 10px);
  z-index: 12;
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin: 0 0 22px;
  padding: 8px 10px;
  border: 1px solid var(--mw-line);
  border-radius: 12px;
  background: var(--vp-c-bg-elv);
  backdrop-filter: blur(12px);
  -webkit-backdrop-filter: blur(12px);
  box-shadow: 0 10px 30px -22px rgba(0, 0, 0, 0.6);
}

.mw-cltools-latest {
  flex: none;
  padding: 4px 10px;
  border: 1px solid var(--mw-line-strong);
  border-radius: 999px;
  background: transparent;
  color: var(--mw-cyan);
  font-size: 12px;
  font-weight: 650;
  cursor: pointer;
}

.mw-cltools-latest:hover {
  border-color: var(--mw-cyan);
}

.mw-cltools-series {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.mw-cltools-chip {
  padding: 3px 10px;
  border: 1px solid var(--mw-line);
  border-radius: 999px;
  background: transparent;
  color: var(--mw-text-2);
  font-size: 11.5px;
  cursor: pointer;
  transition: color 0.2s ease, border-color 0.2s ease, background 0.2s ease;
}

.mw-cltools-chip:hover {
  color: var(--mw-text);
  border-color: var(--mw-line-strong);
}

.mw-cltools-chip.is-on {
  color: var(--mw-cyan);
  border-color: var(--mw-cyan);
  background: rgba(242, 169, 59, 0.1);
}
</style>
