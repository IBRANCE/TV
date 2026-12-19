<script setup lang="ts">
import { computed, ref } from 'vue'

// 流光 = 原线条 + 四层叠加的"彗星"（亮头 + 三级渐隐尾），沿路径从左流到右。
// 关键：dash 用像素 + 统一周期 100，不再用 pathLength 百分比归一化——
// 出线只有 ~78px、入线 ~150px，按百分比算会让出线的流光物理尺寸缩一半，看着像没有。
// 四层同 delay 起点重合，长度 8/16/36/60 逐层变长变淡，叠出来就是渐变尾巴。

type Lane = 'web' | 'pc' | 'mobile' | 'tv'

const shells: { key: Lane; title: string; sub: string; y: number }[] = [
  { key: 'web', title: '搜索', sub: '站点聚合', y: 16 },
  { key: 'pc', title: '播放', sub: '解析 · 转码', y: 118 },
  { key: 'mobile', title: '片库', sub: 'WebDAV · 本地', y: 220 },
  { key: 'tv', title: '直播', sub: 'IPTV · FLV', y: 322 },
]

const lanes: { key: Lane; d: string }[] = [
  { key: 'web', d: 'M172 52 C 206 52, 212 198, 250 206' },
  { key: 'pc', d: 'M172 154 C 200 154, 222 208, 250 214' },
  { key: 'mobile', d: 'M172 256 C 200 256, 222 232, 250 228' },
  { key: 'tv', d: 'M172 358 C 206 358, 212 240, 250 236' },
]

const OUT_D = 'M430 220 C 464 220, 472 220, 508 220'

// 由远到近，后画的盖在前面的上面；四层让尾迹衰减更平滑
const layers = ['fade', 'far', 'mid', 'head'] as const

const locked = ref<Lane | null>(null)
const hovered = ref<Lane | null>(null)
const focused = computed(() => locked.value ?? hovered.value)

function toggle(key: Lane) {
  locked.value = locked.value === key ? null : key
}
</script>

<template>
  <svg
    class="kw-diagram"
    :class="{ 'has-active': focused !== null }"
    viewBox="0 0 660 420"
    role="img"
    aria-label="搜索、播放、片库、直播四条能力通过同一个本地宿主加载第三方源包；悬停或点选可只看该条链路的流向"
  >
    <defs>
      <filter id="kw-glow" x="-40%" y="-40%" width="180%" height="180%">
        <feGaussianBlur stdDeviation="7" result="blur" />
        <feMerge>
          <feMergeNode in="blur" />
          <feMergeNode in="SourceGraphic" />
        </feMerge>
      </filter>
      <!-- 彗星柔光。必须用 userSpaceOnUse：出线是完全水平的直线，包围盒高度为 0，
           百分比 filter 区域会算成 0 高导致整条滤镜链不可见（实测：出线流光"没到源包"）。 -->
      <filter id="kw-comet-glow" filterUnits="userSpaceOnUse" x="150" y="0" width="380" height="420">
        <feGaussianBlur stdDeviation="1.8" result="blur" />
        <feMerge>
          <feMergeNode in="blur" />
          <feMergeNode in="SourceGraphic" />
        </feMerge>
      </filter>
      <!-- 亮头的强光晕，同理用绝对区域 -->
      <filter id="kw-comet-head-glow" filterUnits="userSpaceOnUse" x="150" y="0" width="380" height="420">
        <feGaussianBlur stdDeviation="2.6" result="blur" />
        <feMerge>
          <feMergeNode in="blur" />
          <feMergeNode in="blur" />
          <feMergeNode in="SourceGraphic" />
        </feMerge>
      </filter>
      <linearGradient id="kw-core-fill" x1="0" y1="0" x2="1" y2="1">
        <stop offset="0%" stop-color="rgba(242,169,59,0.16)" />
        <stop offset="100%" stop-color="rgba(124,92,255,0.10)" />
      </linearGradient>
    </defs>

    <!-- 原线条：静态细虚线，作为底子 -->
    <g class="kw-wires" fill="none" stroke-linecap="round">
      <path
        v-for="l in lanes"
        :key="'w-' + l.key"
        :d="l.d"
        class="kw-wire"
        :class="['lane-' + l.key, { 'is-dim': focused !== null && focused !== l.key }]"
      />
      <path :d="OUT_D" class="kw-wire kw-wire-out" />
    </g>

    <!-- 流光彗星：四层同起点，由远及近叠加；
         全部 pathLength=100 归一化，dash 周期恰好等于整条路径，
         任何时刻每条线上都恰有一颗彗星在跑（不会出现"空档"） -->
    <g class="kw-comets" fill="none" stroke-linecap="round">
      <template v-for="l in lanes" :key="'c-' + l.key">
        <path
          v-for="k in layers"
          :key="l.key + '-' + k"
          :d="l.d"
          pathLength="100"
          class="kw-comet"
          :class="['kw-comet-' + k, 'lane-' + l.key, { 'is-dim': focused !== null && focused !== l.key }]"
        />
      </template>
      <!-- 出线只有 ~78px，用同一套归一化 dash；dash 值单独放大，
           保证物理尺寸与入线接近、肉眼能看清一直流到源包 -->
      <template v-for="k in layers" :key="'out-' + k">
        <path
          :d="OUT_D"
          pathLength="100"
          class="kw-comet kw-comet-out"
          :class="'kw-comet-' + k"
        />
      </template>
    </g>

    <!-- 四条出口线：悬停预览、点击锁定 -->
    <g
      v-for="n in shells"
      :key="'n-' + n.key"
      class="kw-node"
      :class="[
        'kw-node-' + n.key,
        { 'is-selected': locked === n.key, 'is-dim': focused !== null && focused !== n.key }
      ]"
      tabindex="0"
      role="button"
      :aria-pressed="locked === n.key"
      @mouseenter="hovered = n.key"
      @mouseleave="hovered = null"
      @click="toggle(n.key)"
      @keydown.enter.prevent="toggle(n.key)"
      @keydown.space.prevent="toggle(n.key)"
    >
      <rect x="14" :y="n.y" width="158" height="72" rx="12" />
      <text x="93" :y="n.y + 30" class="kw-node-title" text-anchor="middle">{{ n.title }}</text>
      <text x="93" :y="n.y + 52" class="kw-node-sub" text-anchor="middle">{{ n.sub }}</text>
    </g>

    <!-- 宿主核心 -->
    <g class="kw-core" :class="{ 'is-focused': focused !== null }" filter="url(#kw-glow)">
      <rect x="250" y="130" width="180" height="180" rx="20" />
      <text x="340" y="176" class="kw-core-title" text-anchor="middle">JVM 宿主</text>
      <text x="340" y="204" class="kw-core-sub" text-anchor="middle">classpath · DexClassLoader</text>
      <line x1="276" y1="222" x2="404" y2="222" class="kw-core-line" />
      <text x="340" y="252" class="kw-core-sub" text-anchor="middle">同一份 spider jar</text>
      <text x="340" y="276" class="kw-core-sub" text-anchor="middle">同一套配置语义</text>
    </g>

    <!-- 源包 -->
    <g class="kw-node kw-node-source">
      <rect x="508" y="175" width="144" height="90" rx="12" />
      <text x="580" y="208" class="kw-node-title" text-anchor="middle">源包</text>
      <text x="580" y="230" class="kw-node-sub" text-anchor="middle">config.json</text>
      <text x="580" y="249" class="kw-node-sub" text-anchor="middle">+ spider jar</text>
    </g>
  </svg>
</template>

<style scoped>
.kw-diagram {
  width: 100%;
  height: auto;
  overflow: visible;
}

.kw-node rect {
  fill: var(--mw-panel);
  stroke: var(--mw-line);
  stroke-width: 1;
  transition: stroke 0.25s ease, fill 0.25s ease, opacity 0.25s ease;
}

.kw-node:not(.kw-node-source) {
  cursor: pointer;
  /* 点击时浏览器会给 tabindex 元素画默认 focus 描边，与 hover 态重复，去掉 */
  outline: none;
}

.kw-node:not(.kw-node-source):hover rect,
.kw-node.is-selected rect {
  stroke: var(--mw-cyan);
  fill: var(--mw-panel-hover);
}

/* 键盘聚焦只保留与 hover 完全相同的高亮，不加粗、不加外圈 */
.kw-node:focus-visible rect {
  stroke: var(--mw-cyan);
  fill: var(--mw-panel-hover);
}

.kw-node.is-dim {
  opacity: 0.38;
}

.kw-node-title {
  fill: var(--mw-text);
  font-size: 19px;
  font-weight: 700;
  letter-spacing: 0.01em;
}

.kw-node-sub {
  fill: var(--mw-text-2);
  font-size: 13px;
}

.kw-node-source rect {
  stroke: var(--mw-line-strong);
}

.kw-core rect {
  fill: url(#kw-core-fill);
  stroke: var(--mw-cyan);
  stroke-width: 1.4;
  transition: stroke-width 0.25s ease;
}

.kw-core.is-focused rect {
  stroke-width: 2.2;
}

.kw-core-title {
  fill: var(--mw-text);
  font-size: 22px;
  font-weight: 800;
}

.kw-core-sub {
  fill: var(--mw-text-2);
  font-size: 12.5px;
}

.kw-core-line {
  stroke: var(--mw-line);
  stroke-width: 1;
}

/* ── 原线条：静态细虚线 ── */
.kw-wire {
  stroke: var(--mw-cyan);
  stroke-width: 1.3;
  stroke-dasharray: 5 9;
  opacity: 0.35;
}

.kw-wire-out {
  stroke: var(--mw-violet);
}

.kw-wire.is-dim {
  opacity: 0.06;
}

/* 聚焦时出线并入同一条流向（青色） */
.kw-diagram.has-active .kw-wire-out {
  stroke: var(--mw-cyan);
  opacity: 0.5;
}

/* ── 流光彗星：四层叠加（亮头 + 中尾 + 远尾 + 淡尾），pathLength=100 百分比 dash ──
   每层前端对齐（keyframes 起始 offset = 层长 − 头长），淡尾拖在亮头身后。
   dash+gap=100 恰好等于整条路径，任何时刻每条线上都恰有一段可见。 */

.kw-comet {
  stroke: #2fe3cf;
  pointer-events: none;
}

/* 淡尾：最长、最淡，负责衰减到无 */
.kw-comet-fade {
  stroke-width: 1.8;
  stroke-dasharray: 68 32;
  opacity: 0.045;
  animation: kw-comet-fade 2.2s linear infinite;
}

/* 远尾 */
.kw-comet-far {
  stroke-width: 2;
  stroke-dasharray: 48 52;
  opacity: 0.1;
  animation: kw-comet-far 2.2s linear infinite;
}

/* 近尾：中段 */
.kw-comet-mid {
  stroke-width: 2.4;
  stroke-dasharray: 26 74;
  opacity: 0.3;
  filter: url(#kw-comet-glow);
  animation: kw-comet-mid 2.2s linear infinite;
}

/* 亮头：短、圆头、青色微亮（纯白会显"胶囊"），带光晕 */
.kw-comet-head {
  stroke: #8ffcf0;
  stroke-width: 2.8;
  stroke-dasharray: 5 95;
  filter: url(#kw-comet-head-glow);
  animation: kw-comet-head 2.2s linear infinite;
}

/* 出线只有 ~78px：dash 百分比放大到与入线物理尺寸接近 */
.kw-comet-out.kw-comet-fade {
  stroke-dasharray: 92 8;
  animation-name: kw-comet-out-fade;
}

.kw-comet-out.kw-comet-far {
  stroke-dasharray: 70 30;
  animation-name: kw-comet-out-far;
}

.kw-comet-out.kw-comet-mid {
  stroke-dasharray: 40 60;
  animation-name: kw-comet-out-mid;
}

.kw-comet-out.kw-comet-head {
  stroke-dasharray: 14 86;
  animation-name: kw-comet-out-head;
}

/* 四路入线错峰，出线接在后面 —— 读起来是"四路汇入 → 再流出到源包" */
.kw-comet.lane-pc {
  animation-delay: -0.45s;
}

.kw-comet.lane-mobile {
  animation-delay: -0.9s;
}

.kw-comet.lane-tv {
  animation-delay: -1.35s;
}

.kw-comet-out {
  animation-delay: -0.9s;
}

/* 未聚焦的入线整体淡出并停住 */
.kw-comet.is-dim {
  opacity: 0.03;
  animation-play-state: paused;
}

/* 各层起止 offset 让四层"前端"对齐：淡尾拖在亮头身后。
   入线头 5：中 26（前置 21）→ 远 48（前置 43）→ 淡 68（前置 63）；
   出线头 14：中 40（前置 26）→ 远 70（前置 56）→ 淡 92（前置 78）。 */
@keyframes kw-comet-head {
  from {
    stroke-dashoffset: 0;
  }
  to {
    stroke-dashoffset: -100;
  }
}

@keyframes kw-comet-mid {
  from {
    stroke-dashoffset: -21;
  }
  to {
    stroke-dashoffset: -121;
  }
}

@keyframes kw-comet-far {
  from {
    stroke-dashoffset: -43;
  }
  to {
    stroke-dashoffset: -143;
  }
}

@keyframes kw-comet-fade {
  from {
    stroke-dashoffset: -63;
  }
  to {
    stroke-dashoffset: -163;
  }
}

@keyframes kw-comet-out-mid {
  from {
    stroke-dashoffset: -26;
  }
  to {
    stroke-dashoffset: -126;
  }
}

@keyframes kw-comet-out-far {
  from {
    stroke-dashoffset: -56;
  }
  to {
    stroke-dashoffset: -156;
  }
}

@keyframes kw-comet-out-fade {
  from {
    stroke-dashoffset: -78;
  }
  to {
    stroke-dashoffset: -178;
  }
}

/* 出线亮头与入线同节奏 */
@keyframes kw-comet-out-head {
  from {
    stroke-dashoffset: 0;
  }
  to {
    stroke-dashoffset: -100;
  }
}

/* VitePress 默认主题在 prefers-reduced-motion 下用
   `* { animation-duration:1ms !important; animation-iteration-count:1 !important }`
   压掉全站动画，流光会定格（实测反馈"流光不动"）。
   主视觉要求始终流动，这里用更高特异性 + !important 覆盖回来。 */
@media (prefers-reduced-motion: reduce) {
  .kw-diagram .kw-comet {
    animation-duration: 2.2s !important;
    animation-iteration-count: infinite !important;
  }

  .kw-diagram .kw-comet.lane-pc {
    animation-delay: -0.45s !important;
  }

  .kw-diagram .kw-comet.lane-mobile {
    animation-delay: -0.9s !important;
  }

  .kw-diagram .kw-comet.lane-tv {
    animation-delay: -1.35s !important;
  }

  .kw-diagram .kw-comet.kw-comet-out {
    animation-delay: -0.9s !important;
  }

  .kw-diagram .kw-comet.is-dim {
    animation-play-state: paused !important;
  }
}
</style>
