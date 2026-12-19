<script setup lang="ts">
import { onBeforeUnmount, onMounted, watch } from 'vue'
import { useRoute } from 'vitepress'

/**
 * 窄屏表格的「可横滑」提示。
 *
 * 640px 以下 .vp-doc table 变成 overflow-x:auto 的滚动容器（见 custom.css），
 * 但滚动条在触屏默认隐藏，右侧列被截断时用户不知道该横滑。
 * 这里给每张表包一层相对定位容器，右缘叠一条渐隐遮罩，
 * 滚到最右端时自动隐藏，表示"到头了"。
 *
 * 只在 ≤640px 显示；宽屏表格本来就完整展示，遮罩 display:none。
 */
const route = useRoute()
let cleanup: (() => void)[] = []

function setup() {
  cleanup.forEach((fn) => fn())
  cleanup = []
  const tables = Array.from(document.querySelectorAll('.vp-doc table'))
  for (const table of tables) {
    const parent = table.parentElement
    if (!parent || parent.classList.contains('mw-table-wrap')) continue

    const wrap = document.createElement('div')
    wrap.className = 'mw-table-wrap'
    parent.insertBefore(wrap, table)
    wrap.appendChild(table)

    const fade = document.createElement('span')
    fade.className = 'mw-table-fade'
    fade.setAttribute('aria-hidden', 'true')
    wrap.appendChild(fade)

    const sync = () => {
      const canScroll = table.scrollWidth - table.clientWidth > 4
      const atEnd = table.scrollLeft + table.clientWidth >= table.scrollWidth - 2
      fade.classList.toggle('is-on', canScroll && !atEnd)
    }
    sync()
    table.addEventListener('scroll', sync, { passive: true })
    const ro = new ResizeObserver(sync)
    ro.observe(table)
    cleanup.push(() => {
      table.removeEventListener('scroll', sync)
      ro.disconnect()
      wrap.parentElement?.insertBefore(table, wrap)
      wrap.remove()
    })
  }
}

let timer = 0
watch(
  () => route.path,
  () => {
    clearTimeout(timer)
    timer = window.setTimeout(setup, 260)
  },
)

onMounted(() => {
  timer = window.setTimeout(setup, 260)
})

onBeforeUnmount(() => {
  clearTimeout(timer)
  cleanup.forEach((fn) => fn())
})
</script>

<template>
  <!-- 无渲染：只做 DOM 增强 -->
</template>

<style>
.mw-table-wrap {
  position: relative;
}

/* 只在表格变横向滚动的窄屏区间出现 */
.mw-table-fade {
  display: none;
}

@media (max-width: 640px) {
  .mw-table-fade.is-on {
    display: block;
    position: absolute;
    top: 0;
    right: 0;
    bottom: 12px;
    width: 44px;
    pointer-events: none;
    background: linear-gradient(to right, transparent, var(--vp-c-bg) 88%);
  }
}
</style>
