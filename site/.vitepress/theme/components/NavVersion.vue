<script setup lang="ts">
// 导航栏右侧的版本徽标：点它直达最新 Release。
// 版本在构建时注入（见 config.mts 的 vite.define），与应用版本同源。
const version = __MEOW_VERSION__
</script>

<template>
  <a
    class="mw-nav-version"
    :href="`https://github.com/IBRANCE/TV/releases`"
    target="_blank"
    rel="noreferrer"
    :title="`当前源码版本 v${version}，点击查看 Releases`"
    >v{{ version }}</a
  >
</template>

<style scoped>
.mw-nav-version {
  display: inline-flex;
  align-items: center;
  margin-left: 8px;
  height: 24px;
  padding: 0 9px;
  border: 1px solid var(--mw-line-strong);
  border-radius: 999px;
  color: var(--mw-text-2);
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 11.5px;
  font-weight: 600;
  letter-spacing: 0.01em;
  text-decoration: none;
  transition: color 0.2s ease, border-color 0.2s ease;
}

.mw-nav-version:hover {
  color: var(--mw-cyan);
  border-color: var(--mw-cyan);
}

/* 小于 1024 时右联让位给星标（窄屏没有胶囊，星标在抽屉里），版本徽标一并收起 */
@media (max-width: 1023px) {
  .mw-nav-version {
    display: none;
  }
}
</style>
