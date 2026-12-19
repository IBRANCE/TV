<script setup lang="ts">
import { computed, onMounted } from 'vue'
import { useReleaseInfo } from '../composables/useReleaseInfo'

/**
 * 安装指南「装好它」里的文件表：每行带一个直链。
 *
 * 直链形如 `releases/latest/download/<真实资产名>`——latest 指当前最新 release，
 * 名字必须精确命中（GitHub 不支持通配）。所以这里不拼「猜的版本」，而是拿模式
 * 去匹配 Release 里真实的资产名（见 useReleaseInfo）：命中就一定可下，
 * 清单晚同步也不会出现 404。
 */
const props = defineProps<{
  platform: 'linux' | 'pc'
}>()

const { ensureLoaded, resolve, resolveName } = useReleaseInfo()

type Spec = { pattern: RegExp; fallback: (v: string) => string; note: string }

const SPECS: Record<string, Spec[]> = {
  linux: [
    {
      pattern: /^(?:TV|meow)[-_].*\.deb$/i,
      fallback: (v) => `TV_${v}_amd64.deb`,
      note: 'x86_64 · 需要系统 Java 21+',
    },
  ],
  // pc 是旧页面沿用的别名，等同 Linux 桌面端
  pc: [
    {
      pattern: /^(?:TV|meow)[-_].*\.deb$/i,
      fallback: (v) => `TV_${v}_amd64.deb`,
      note: 'x86_64 · 需要系统 Java 21+',
    },
  ],
}

const rows = computed(() =>
  (SPECS[props.platform] || []).map((s) => ({
    name: resolveName(s.pattern, s.fallback) || '<版本>',
    href: resolve(s.pattern, s.fallback),
    note: s.note,
  })),
)

onMounted(ensureLoaded)
</script>

<template>
  <table class="mw-dlt">
    <thead>
      <tr>
        <th>文件</th>
        <th>说明</th>
        <th class="mw-dlt-dl">下载</th>
      </tr>
    </thead>
    <tbody>
      <tr v-for="r in rows" :key="r.name">
        <td>
          <code>{{ r.name }}</code>
        </td>
        <td>{{ r.note }}</td>
        <td class="mw-dlt-dl">
          <a class="mw-dlt-btn" :href="r.href" target="_blank" rel="noreferrer">
            下载
          </a>
        </td>
      </tr>
    </tbody>
  </table>
</template>

<style scoped>
.mw-dlt-dl {
  width: 82px;
  white-space: nowrap;
}

.mw-dlt-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 60px;
  padding: 3px 10px;
  border-radius: 6px;
  background: linear-gradient(135deg, #7ef8ea, #03dac5 48%, #00b9a8);
  color: #04120f;
  font-size: 12px;
  font-weight: 700;
  text-decoration: none;
}

.mw-dlt-btn:hover {
  filter: brightness(1.07);
}

html.dark .mw-dlt-btn {
  border: 1px solid rgba(3, 218, 197, 0.72);
  background: rgba(3, 218, 197, 0.2);
  color: var(--mw-cyan);
}

html.dark .mw-dlt-btn:hover {
  border-color: var(--mw-cyan);
  background: rgba(3, 218, 197, 0.3);
}
</style>
