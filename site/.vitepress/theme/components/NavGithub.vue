<script setup lang="ts">
// 顶栏右侧的 GitHub 入口：图标 + 「星标 N」合成一枚胶囊（对齐参考站样式）。
// 构建/启动时由 config.mts 取一份 Star 快照注入（__MEOW_STARS__），运行时再刷新：
// 运行时 api.github.com 常被网关拦截或限流，只靠 fetch 会导致整块消失。
import { computed, onMounted, ref } from 'vue'

// menu=true 时渲染成移动菜单里的一整行（竖屏没有顶栏胶囊，星标数不能只在桌面可见）
const props = withDefaults(defineProps<{ menu?: boolean }>(), { menu: false })

declare const __MEOW_STARS__: number | null

const REPO_URL = 'https://github.com/IBRANCE/TV'
const CACHE_KEY = 'mw-gh-stars'
const TTL = 60 * 60 * 1000

const stars = ref<number | null>(__MEOW_STARS__ ?? null)

const text = computed(() => {
  const n = stars.value
  if (n === null) return ''
  return n >= 1000 ? `${(n / 1000).toFixed(1)}k` : String(n)
})

const label = computed(() => (text.value ? '星标' : 'GitHub'))

async function fromGithub(): Promise<number | null> {
  const res = await fetch('https://api.github.com/repos/IBRANCE/TV', {
    headers: { Accept: 'application/vnd.github+json' },
  })
  if (!res.ok) return null
  const n = (await res.json()).stargazers_count
  return typeof n === 'number' ? n : null
}

// 兜底：shields 走另一条线路，GitHub API 被限流时仍能拿到（精度到 0.1k）
async function fromShields(): Promise<number | null> {
  const res = await fetch('https://img.shields.io/github/stars/IBRANCE/TV.json')
  if (!res.ok) return null
  const raw = String((await res.json())?.message ?? '')
  const m = raw.match(/^([\d.]+)(k?)$/i)
  if (!m) return null
  const n = Number(m[1]) * (m[2] ? 1000 : 1)
  return Number.isFinite(n) ? Math.round(n) : null
}

onMounted(async () => {
  try {
    const cached = JSON.parse(localStorage.getItem(CACHE_KEY) || 'null')
    if (cached && Date.now() - cached.at < TTL) {
      stars.value = cached.n
      return
    }
  } catch {
    // 缓存损坏时按未命中处理
  }
  for (const load of [fromGithub, fromShields]) {
    try {
      const n = await load()
      if (n === null) continue
      stars.value = n
      try {
        localStorage.setItem(CACHE_KEY, JSON.stringify({ n, at: Date.now() }))
      } catch {
        // 隐私模式下写不进去就算了
      }
      return
    } catch {
      // 换下一个来源
    }
  }
})
</script>

<template>
  <a
    class="mw-nav-github"
    :class="{ 'is-menu': props.menu }"
    :href="REPO_URL"
    target="_blank"
    rel="noreferrer"
    :title="text ? `GitHub 仓库 · Star ${stars}` : 'GitHub 仓库'"
    :aria-label="text ? `GitHub 仓库，星标 ${stars}` : 'GitHub 仓库'"
  >
    <svg viewBox="0 0 16 16" aria-hidden="true">
      <path
        d="M8 0C3.58 0 0 3.58 0 8c0 3.54 2.29 6.53 5.47 7.59.4.07.55-.17.55-.38 0-.19-.01-.82-.01-1.49-2.01.37-2.53-.49-2.69-.94-.09-.23-.48-.94-.82-1.13-.28-.15-.68-.52-.01-.53.63-.01 1.08.58 1.23.82.72 1.21 1.87.87 2.33.66.07-.52.28-.87.51-1.07-1.78-.2-3.64-.89-3.64-3.95 0-.87.31-1.59.82-2.15-.08-.2-.36-1.02.08-2.12 0 0 .67-.21 2.2.82a7.6 7.6 0 0 1 4 0c1.53-1.04 2.2-.82 2.2-.82.44 1.1.16 1.92.08 2.12.51.56.82 1.27.82 2.15 0 3.07-1.87 3.75-3.65 3.95.29.25.54.73.54 1.48 0 1.07-.01 1.93-.01 2.2 0 .21.15.46.55.38A8.01 8.01 0 0 0 16 8c0-4.42-3.58-8-8-8Z"
      />
    </svg>
    <template v-if="!props.menu">
      <span class="mw-nav-github-label">{{ label }}</span>
      <b v-if="text" class="mw-nav-github-count">{{ text }}</b>
    </template>
    <template v-else>
      <span class="mw-nav-github-label">GitHub 仓库</span>
      <span class="mw-nav-github-spacer"></span>
      <b class="mw-nav-github-count">{{ text ? `星标 ${text}` : '去星标' }}</b>
      <span class="mw-nav-github-arrow" aria-hidden="true">→</span>
    </template>
  </a>
</template>

<style scoped>
.mw-nav-github {
  display: none;
  align-items: center;
  gap: 7px;
  margin-left: 12px;
  height: 30px;
  padding: 0 12px 0 10px;
  border: 1px solid var(--vp-c-divider);
  border-radius: 999px;
  color: var(--vp-c-text-2);
  font-size: 12.5px;
  font-weight: 500;
  line-height: 1;
  text-decoration: none;
  white-space: nowrap;
  transition:
    color 0.2s ease,
    border-color 0.2s ease,
    background-color 0.2s ease;
}

/* 1024–1279：保留紧凑胶囊（图标 + 数字），文字标签让位；更窄交给抽屉里的整行 */
@media (min-width: 1024px) and (max-width: 1279px) {
  .mw-nav-github:not(.is-menu) {
    display: inline-flex;
    padding: 0 10px;
  }

  .mw-nav-github:not(.is-menu) .mw-nav-github-label {
    display: none;
  }
}

/* 与参考站一致：1280 起完整胶囊（文字 + 数字） */
@media (min-width: 1280px) {
  .mw-nav-github {
    display: inline-flex;
  }
}

/* 移动菜单底部的一整行：替代默认 GitHub 社交图标，星标数不再单独占首行 */
.mw-nav-github.is-menu {
  display: flex;
  width: 100%;
  height: 44px;
  margin: 16px 0 0;
  padding: 0 14px;
  border-radius: 10px;
  background-color: var(--mw-panel);
  font-size: 13.5px;
}

.mw-nav-github-spacer {
  flex: 1;
}

.mw-nav-github-arrow {
  color: var(--mw-text-3);
  transition: transform 0.2s ease;
}

.mw-nav-github.is-menu:hover .mw-nav-github-arrow {
  transform: translateX(3px);
}

.mw-nav-github:hover {
  color: var(--vp-c-text-1);
  border-color: var(--mw-line-strong);
  background-color: var(--mw-panel);
}

.mw-nav-github svg {
  flex: none;
  width: 16px;
  height: 16px;
  fill: currentColor;
}

.mw-nav-github-count {
  color: var(--vp-c-text-1);
  font-weight: 700;
  font-variant-numeric: tabular-nums;
}

.mw-nav-github:hover .mw-nav-github-count {
  color: var(--mw-cyan);
}
</style>
