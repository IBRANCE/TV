<script setup lang="ts">
import { onBeforeUnmount, onMounted } from 'vue'
import { withBase } from 'vitepress'

/**
 * 搜索无结果时的快捷入口。
 *
 * VitePress 的本地搜索弹层是 Teleport 到 body 的独立组件，没有暴露插槽，
 * 所以用 MutationObserver 监听 `.no-results` 出现，在它后面补三个常用页链接。
 * 命中结果时不影响原样；弹层关闭后 DOM 移除，下次打开重新注入。
 */
const links = [
  { href: withBase('/guide/quick-start.html'), label: '快速开始' },
  { href: withBase('/guide/source-pack.html'), label: '导入源包' },
  { href: withBase('/reference/downloads.html'), label: '下载与版本' },
]

let observer: MutationObserver | null = null

function inject() {
  const noResults = document.querySelector('.VPLocalSearchBox .no-results')
  if (!noResults) return
  if (noResults.querySelector('.mw-search-tips')) return

  const wrap = document.createElement('div')
  wrap.className = 'mw-search-tips'

  const hint = document.createElement('span')
  hint.className = 'mw-search-tips-hint'
  hint.textContent = '换个词试试，或直接去：'
  wrap.appendChild(hint)

  for (const l of links) {
    const a = document.createElement('a')
    a.href = l.href
    a.textContent = l.label
    a.addEventListener('click', () => {
      // 导航前关掉弹层，避免挡住目标页
      const dialog = document.querySelector('.VPLocalSearchBox')
      const backdrop = dialog?.querySelector('.backdrop') as HTMLElement | null
      backdrop?.click()
    })
    wrap.appendChild(a)
  }

  noResults.appendChild(wrap)
}

onMounted(() => {
  observer = new MutationObserver(inject)
  observer.observe(document.body, { childList: true, subtree: true })
})

onBeforeUnmount(() => observer?.disconnect())
</script>

<template>
  <!-- 无渲染：只做 DOM 增强 -->
</template>

<style>
/* 全局：目标节点在 VitePress 自己的 Teleport 弹层里，scoped 够不到 */
.mw-search-tips {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-top: 14px;
  color: var(--vp-c-text-3);
  font-size: 12.5px;
}

.mw-search-tips-hint {
  color: var(--vp-c-text-3);
}

.mw-search-tips a {
  padding: 3px 10px;
  border: 1px solid var(--vp-c-divider);
  border-radius: 999px;
  color: var(--vp-c-text-2);
  text-decoration: none;
}

.mw-search-tips a:hover {
  border-color: var(--vp-c-brand-1);
  color: var(--vp-c-brand-1);
}
</style>
