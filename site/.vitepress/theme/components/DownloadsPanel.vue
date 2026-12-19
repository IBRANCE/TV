<script setup lang="ts">
import { computed, onMounted } from 'vue'
import { withBase } from 'vitepress'
import { useReleaseInfo } from '../composables/useReleaseInfo'

/**
 * 下载页顶部的「最新版本 + 一键下载」。
 *
 * 当前只发 Linux 桌面版（deb）。版本与资产名来自 useReleaseInfo（清单 + GitHub API
 * 双路），这里不写死版本号——直链必须命中 Release 里的真实资产名。
 */
const { generatedAt, failed, version: appVersion, ensureLoaded, resolve } = useReleaseInfo()

const deb = computed(() =>
  resolve(/^(?:TV|meow)[-_].*\.deb$/i, (v) => `TV_${v}_amd64.deb`),
)

onMounted(ensureLoaded)
</script>

<template>
  <section class="mw-dl" aria-label="最新版本下载">
    <header class="mw-dl-head">
      <div class="mw-dl-title">
        <span v-if="appVersion" class="mw-dl-ver">最新版 v{{ appVersion }}</span>
        <span v-else-if="failed" class="mw-dl-ver is-muted">实时版本暂不可用</span>
        <span v-else class="mw-dl-ver is-muted">读取版本中…</span>
        <span v-if="generatedAt" class="mw-dl-date">清单更新于 {{ generatedAt }}</span>
      </div>
      <a
        class="mw-dl-releases"
        href="https://github.com/IBRANCE/TV/releases/latest"
        target="_blank"
        rel="noreferrer"
        >Releases ↗</a
      >
    </header>

    <p class="mw-dl-hint">
      安装包只有壳。后端、drpy、Python、弹幕等<strong>插件在应用内「设置 → 本机插件」安装</strong>，
      不需要在这里下载；运行还需要系统装有 <strong>Java 21+</strong>。
    </p>

    <div class="mw-dl-grid">
      <article class="mw-dl-card">
        <a
          class="mw-dl-cardlink"
          :href="withBase('/guide/pc.html')"
          :aria-label="'Linux 桌面端安装指南'"
          tabindex="-1"
        ></a>
        <h3><span class="mw-dl-num">01</span>Linux 桌面端</h3>
        <p class="mw-dl-file">TV_{{ appVersion || '<版本>' }}_amd64.deb</p>
        <p class="mw-dl-meta">x86_64 · 依赖系统 Java 21+ · 约 5 MB</p>
        <div class="mw-dl-actions">
          <a class="mw-dl-btn" :href="deb" target="_blank" rel="noreferrer">下载 deb</a>
          <a class="mw-dl-btn is-ghost" :href="withBase('/guide/pc.html')">安装说明</a>
        </div>
      </article>

      <article class="mw-dl-card">
        <a
          class="mw-dl-cardlink"
          :href="withBase('/guide/source-pack.html')"
          :aria-label="'导入源包指南'"
          tabindex="-1"
        ></a>
        <h3><span class="mw-dl-num is-none" aria-hidden="true"></span>装完之后</h3>
        <p class="mw-dl-file">本机插件 + 源包</p>
        <p class="mw-dl-meta">插件在应用内下载；源包由你自行导入</p>
        <div class="mw-dl-actions">
          <a class="mw-dl-btn is-ghost" :href="withBase('/guide/source-pack.html')">导入源包</a>
        </div>
      </article>
    </div>

    <p v-if="failed" class="mw-dl-fallback">
      实时清单拉取失败（网络或代理限制），版本与直链以
      <a href="https://github.com/IBRANCE/TV/releases/latest" target="_blank" rel="noreferrer"
        >Releases 页</a
      >
      为准。
    </p>
  </section>
</template>

<style scoped>
/* 外层只做底衬、不再加边框：里面每张卡本身有 1px 边框，
   再套一层框就是三层线，观感发脏（2026-12-02 截图复现）。 */
.mw-dl {
  margin: 24px 0 8px;
  padding: 20px;
  border-radius: 16px;
  background: var(--mw-panel-flat);
}

.mw-dl-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 14px;
  padding-bottom: 14px;
  border-bottom: 1px solid var(--mw-line);
}

/* 防呆提示：只列主程序、插件应用内装（见模板注释） */
.mw-dl-hint {
  margin: 0 0 14px;
  padding: 10px 12px;
  border-radius: 10px;
  border: 1px solid var(--mw-line);
  background: var(--mw-card, transparent);
  color: var(--mw-text-2, var(--mw-text));
  font-size: 13px;
  line-height: 1.6;
}

.mw-dl-hint strong {
  color: var(--mw-text);
}

.mw-dl-title {
  display: flex;
  align-items: baseline;
  gap: 12px;
  flex-wrap: wrap;
}

.mw-dl-ver {
  padding: 2px 10px;
  border: 1px solid var(--mw-cyan);
  border-radius: 999px;
  color: var(--mw-cyan);
  font-size: 12.5px;
  font-weight: 700;
}

.mw-dl-ver.is-muted {
  border-color: var(--mw-line-strong);
  color: var(--mw-text-2);
}

.mw-dl-date {
  color: var(--mw-text-2);
  font-size: 12px;
}

.mw-dl-releases {
  flex: none;
  color: var(--mw-text-2);
  font-size: 12.5px;
  text-decoration: none;
}

.mw-dl-releases:hover {
  color: var(--mw-cyan);
}

/* 三列 = 两张整齐的行；五列会把文件名折成锯齿、标题换行、第六张卡落单。 */
.mw-dl-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  /* 1fr = 两行卡片等高；否则「三行文本的卡」那一行整体更高，边界不齐。 */
  grid-auto-rows: 1fr;
  gap: 12px;
}

/* 行模板固定四段（标题 / 文件名 / 说明 / 按钮）：
   说明行吃剩余高度，六张卡的按钮落在同一条线上。
   position 是给整卡点击层（.mw-dl-cardlink）用的锚点。 */
.mw-dl-card {
  position: relative;
  display: grid;
  grid-template-rows: auto auto 1fr auto;
  padding: 14px;
  border: 1px solid var(--mw-line);
  border-radius: 12px;
  background: var(--mw-panel);
  /* 整张卡都是链接（.mw-dl-cardlink），指针要给可点反馈。 */
  cursor: pointer;
  transition: border-color 0.18s ease, background 0.18s ease;
}

.mw-dl-card:hover {
  border-color: var(--mw-line-strong);
}

.mw-dl-card:hover h3 {
  color: var(--mw-cyan);
}

.mw-dl-cardlink {
  position: absolute;
  inset: 0;
  z-index: 1;
  border-radius: inherit;
}

.mw-dl-actions {
  position: relative;
  z-index: 2;
}

.mw-dl-card h3 {
  display: flex;
  align-items: baseline;
  gap: 7px;
  margin: 0;
  padding: 0;
  border: 0;
  color: var(--mw-text);
  font-size: 14.5px;
  font-weight: 700;
  line-height: 1.4;
}

/* 序号与 Release 资产名同一套，卡片顺序 = 资产顺序。 */
.mw-dl-num {
  flex: none;
  color: var(--mw-cyan);
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 11.5px;
  font-weight: 700;
  letter-spacing: 0.04em;
  opacity: 0.85;
}

/* 第 6 张不属 01~05：留一个等宽空槽让标题与上面五张左对齐，不写占位符。 */
.mw-dl-num.is-none {
  min-width: 1.55em;
}

.mw-dl-file {
  /* 固定两行高度：等宽名在 688px 文档宽度下必然折行，行数不同会把按钮推歪。
     z-index 抬高是因为文件名可能被复制，需要压在整卡点击层之上。 */
  position: relative;
  z-index: 2;
  min-height: 3.2em;
  margin: 6px 0 0;
  color: var(--mw-text-2);
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 11px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}

.mw-dl-meta {
  /* 实测：中文行盒 22px（不是 12×1.5=18），两行 = 44px；按实测值锁死，
     否则「23.9 MB」这种一行的卡矮 8px，同排按钮就错位。 */
  min-height: 44px;
  margin: 0 0 12px;
  color: var(--mw-text-3);
  font-size: 12px;
  line-height: 1.5;
}

.mw-dl-actions {
  display: flex;
  gap: 6px;
}

.mw-dl-actions .mw-dl-btn {
  flex: 1;
}

/* 默认（浅色）用亮青实心 + 深色字：白底上的 #00897b 描边按钮对比度只有 2.4~3.0，
   不满足 AA；实心亮青底 + #04120f 字是站点 hero 主按钮同一套，对比度 > 10:1。 */
.mw-dl-btn {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 34px;
  padding: 6px 10px;
  border: 1px solid transparent;
  border-radius: 8px;
  background: linear-gradient(135deg, #7ef8ea, #03dac5 48%, #00b9a8);
  color: #04120f;
  font-size: 12.5px;
  font-weight: 700;
  line-height: 1.25;
  text-align: center;
  text-decoration: none;
  transition: filter 0.2s ease, border-color 0.2s ease, background 0.2s ease;
}

.mw-dl-btn:hover {
  filter: brightness(1.07);
}

.mw-dl-btn.is-ghost {
  border-color: var(--mw-line-strong);
  background: transparent;
  color: var(--mw-text);
}

.mw-dl-btn.is-ghost:hover {
  border-color: var(--mw-cyan);
  color: var(--mw-text);
  filter: none;
}

/* 深色主题恢复原来的柔和描边风格（深底上 #03dac5 字对比度已经够） */
html.dark .mw-dl-btn {
  border-color: rgba(3, 218, 197, 0.72);
  background: rgba(3, 218, 197, 0.2);
  color: var(--mw-cyan);
  font-weight: 650;
}

html.dark .mw-dl-btn:hover {
  border-color: var(--mw-cyan);
  background: rgba(3, 218, 197, 0.2);
  filter: none;
}

html.dark .mw-dl-btn.is-ghost {
  border-color: var(--mw-line-strong);
  background: transparent;
  color: var(--mw-text-2);
  font-weight: 650;
}

html.dark .mw-dl-btn.is-ghost:hover {
  color: var(--mw-text);
  border-color: var(--mw-cyan);
  background: transparent;
}

.mw-dl-fallback {
  margin: 14px 0 0;
  color: var(--mw-text-3);
  font-size: 12px;
}

.mw-dl-fallback a {
  color: var(--mw-text-2);
}

@media (max-width: 1000px) {
  .mw-dl-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 640px) {
  .mw-dl {
    padding: 14px;
  }

  .mw-dl-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
