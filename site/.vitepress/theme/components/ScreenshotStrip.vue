<script setup lang="ts">
import { withBase } from 'vitepress'

/**
 * 首页「实际界面」区。
 * 公开版不再放含第三方影视海报的截图，先用 Logo 占位；
 * 组件名与 HomePage.vue 的引用保持不变，后续有自制截图只改这里。
 */
const logoSrc = withBase('/logo.svg')
</script>

<template>
  <div class="mw-shot-stage">
    <div class="mw-shot-ghost is-left" aria-hidden="true"></div>
    <div class="mw-shot-ghost is-right" aria-hidden="true"></div>

    <div class="mw-shot-card">
      <img
        class="mw-shot-logo"
        :src="logoSrc"
        alt=""
        width="64"
        height="64"
        loading="lazy"
        decoding="async"
      />
      <strong class="mw-shot-title">界面预览整理中</strong>
      <p class="mw-shot-desc">公开版暂不展示含第三方影视海报的截图，后续替换为自制截图</p>
    </div>
  </div>
</template>

<style scoped>
.mw-shot-stage {
  position: relative;
  padding: 0 56px;
}

/* 两侧露出的卡片边缘，保住原来横向轮播的版面密度 */
.mw-shot-ghost {
  position: absolute;
  top: 24px;
  bottom: 24px;
  width: 38%;
  border: 1px solid var(--mw-line);
  border-radius: 16px;
  background: var(--mw-panel);
  opacity: 0.55;
}

.mw-shot-ghost.is-left {
  left: 8px;
  transform: translateX(-10%);
}

.mw-shot-ghost.is-right {
  right: 8px;
  transform: translateX(10%);
}

.mw-shot-card {
  position: relative;
  z-index: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 14px;
  min-height: clamp(300px, 38vw, 440px);
  padding: 40px 32px;
  border: 1px solid var(--mw-line);
  border-radius: 16px;
  background-color: var(--mw-panel);
  background-image:
    radial-gradient(circle at 50% 0%, var(--mw-glow-a), transparent 62%),
    linear-gradient(var(--mw-grid-line) 1px, transparent 1px),
    linear-gradient(90deg, var(--mw-grid-line) 1px, transparent 1px);
  background-size: auto, 32px 32px, 32px 32px;
  text-align: center;
}

.mw-shot-logo {
  width: 64px;
  height: 64px;
  margin-bottom: 4px;
}

.mw-shot-title {
  color: var(--mw-text);
  font-size: 18px;
  font-weight: 650;
  letter-spacing: 0.01em;
}

.mw-shot-desc {
  max-width: 34em;
  margin: 0;
  color: var(--mw-text-2);
  font-size: 13px;
  line-height: 1.7;
}

@media (max-width: 900px) {
  .mw-shot-stage {
    padding: 0 44px;
  }
}

@media (max-width: 640px) {
  .mw-shot-stage {
    padding: 0;
  }

  .mw-shot-ghost {
    display: none;
  }

  .mw-shot-card {
    min-height: 280px;
    padding: 32px 20px;
  }
}
</style>
