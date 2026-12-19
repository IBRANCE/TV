<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { withBase } from 'vitepress'
import { Swiper, SwiperSlide } from 'swiper/vue'
import { Autoplay, EffectFade, Keyboard, A11y } from 'swiper/modules'
import 'swiper/css'
import 'swiper/css/effect-fade'

/**
 * 首页「实际界面」轮播，基于 Swiper（开源）。
 *
 * 选择 Swiper 而不是手写：fade 的交叉混合、触摸拖拽惯性、
 * 循环衔接、可访问性都由库处理，观感比自己写的 opacity 切换顺滑得多。
 * 顺序与 HomePage.vue 的文案一致：首页→搜索→详情→播放→设置。
 *
 * 截图取自实际运行的应用；海报与画面版权归各自权利人，仅用于展示界面。
 */
const shots = [
  { src: '/screenshots/home.webp', cap: '首页 · 分类与推荐' },
  { src: '/screenshots/search.webp', cap: '搜索 · 结果与筛选' },
  { src: '/screenshots/detail.webp', cap: '详情 · 播放源与剧集' },
  { src: '/screenshots/play.webp', cap: '播放 · 弹幕与选集' },
  { src: '/screenshots/settings.webp', cap: '设置 · 连接与插件' },
]

// Swiper 的实例类型在包内导出，这里只用到少量方法，用最小接口描述
type SwiperLike = {
  slideNext: () => void
  slidePrev: () => void
  slideToLoop: (i: number) => void
  autoplay?: { stop: () => void; start: () => void }
}

const modules = [Autoplay, EffectFade, Keyboard, A11y]
const swiper = ref<SwiperLike | null>(null)
const index = ref(0)

const autoplay = {
  delay: 4600,
  disableOnInteraction: false,
  pauseOnMouseEnter: true,
}

function onSwiper(inst: SwiperLike) {
  swiper.value = inst
}

function onSlideChange(inst: { realIndex: number }) {
  index.value = inst.realIndex
  preload(inst.realIndex)
}

// 5 张合计约 0.6MB：只 eager 第一张，其余在切换前一帧才拉，避免首屏抢带宽
function preload(i: number) {
  const next = shots[(i + 1) % shots.length]
  if (!next) return
  const img = new Image()
  img.src = withBase(next.src)
}

onMounted(() => preload(0))

function go(i: number) {
  swiper.value?.slideToLoop(i)
}

function next() {
  swiper.value?.slideNext()
}

function prev() {
  swiper.value?.slidePrev()
}
</script>

<template>
  <ClientOnly>
    <div
      class="mw-carousel"
      role="region"
      aria-roledescription="carousel"
      aria-label="界面截图"
    >
      <div class="mw-carousel-stage">
        <Swiper
          class="mw-swiper"
          :modules="modules"
          effect="fade"
          :fade-effect="{ crossFade: true }"
          :speed="900"
          :loop="true"
          :autoplay="autoplay"
          :keyboard="{ enabled: true }"
          :a11y="{ enabled: true }"
          @swiper="onSwiper"
          @slide-change="onSlideChange"
        >
          <SwiperSlide v-for="(s, i) in shots" :key="s.src">
            <div class="mw-slide-frame">
              <img
                class="mw-carousel-img"
                :src="withBase(s.src)"
                :alt="s.cap"
                :loading="i === 0 ? 'eager' : 'lazy'"
                :fetchpriority="i === 0 ? 'high' : 'low'"
                decoding="async"
                draggable="false"
              />
            </div>
          </SwiperSlide>
        </Swiper>

        <button class="mw-carousel-arrow is-prev" type="button" aria-label="上一张" @click="prev">
          <svg viewBox="0 0 16 16" fill="none" aria-hidden="true">
            <path d="M10 3 5 8l5 5" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" />
          </svg>
        </button>
        <button class="mw-carousel-arrow is-next" type="button" aria-label="下一张" @click="next">
          <svg viewBox="0 0 16 16" fill="none" aria-hidden="true">
            <path d="m6 3 5 5-5 5" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" />
          </svg>
        </button>
      </div>

      <div class="mw-carousel-meta">
        <Transition name="mw-fade" mode="out-in">
          <span :key="index" class="mw-carousel-cap">{{ shots[index]?.cap }}</span>
        </Transition>
      </div>

      <div class="mw-carousel-dots" role="tablist" aria-label="选择截图">
        <button
          v-for="(s, i) in shots"
          :key="s.src"
          type="button"
          role="tab"
          :aria-selected="i === index"
          :aria-label="s.cap"
          :class="['mw-carousel-dot', i === index ? 'is-on' : '']"
          @click="go(i)"
        />
      </div>
    </div>
  </ClientOnly>
</template>

<style scoped>
.mw-carousel {
  position: relative;
}

.mw-carousel-stage {
  position: relative;
  padding: 0 56px;
}

.mw-swiper {
  width: 100%;
}

/* SwiperSlide 内是整图，保持原比例；圆角与描边挂在 frame 上 */
.mw-slide-frame {
  position: relative;
  overflow: hidden;
  border: 1px solid var(--mw-line);
  border-radius: 16px;
  background: var(--mw-panel);
  line-height: 0;
}

/* 当前帧做极慢的「呼吸缩放」，交叉淡变时两帧都带一点动势，观感更柔 */
.mw-carousel-img {
  display: block;
  width: 100%;
  height: auto;
  cursor: zoom-in;
  transform: scale(1.045);
  transition: transform 6.5s ease-out;
}

.mw-swiper :deep(.swiper-slide-active) .mw-carousel-img {
  transform: scale(1);
}

/* 覆盖 Swiper 默认线性缓动，用带动势的曲线 */
.mw-swiper :deep(.swiper-slide) {
  transition-timing-function: cubic-bezier(0.22, 1, 0.36, 1) !important;
}

/* Swiper fade 默认给 slide 绝对定位，容器高度靠第一张撑开 */
.mw-swiper :deep(.swiper-wrapper) {
  align-items: stretch;
}

.mw-swiper :deep(.swiper-slide) {
  height: auto;
}

.mw-carousel-meta {
  display: flex;
  justify-content: center;
  margin-top: 14px;
}

.mw-carousel-cap {
  color: var(--mw-text-2);
  font-size: 13px;
  text-align: center;
}

.mw-carousel-arrow {
  position: absolute;
  top: 42%;
  z-index: 2;
  display: grid;
  place-items: center;
  width: 40px;
  height: 40px;
  border: 1px solid var(--mw-line-strong);
  border-radius: 999px;
  background: var(--mw-panel);
  color: var(--mw-text-2);
  cursor: pointer;
  transform: translateY(-50%);
  transition: color 0.2s ease, border-color 0.2s ease, background 0.2s ease;
}

.mw-carousel-arrow:hover {
  color: var(--mw-cyan);
  border-color: var(--mw-cyan);
  background: var(--mw-panel-hover);
}

.mw-carousel-arrow svg {
  width: 16px;
  height: 16px;
}

.mw-carousel-arrow.is-prev {
  left: 0;
}

.mw-carousel-arrow.is-next {
  right: 0;
}

.mw-carousel-dots {
  display: flex;
  justify-content: center;
  gap: 8px;
  margin-top: 16px;
}

.mw-carousel-dot {
  width: 8px;
  height: 8px;
  padding: 0;
  border: 0;
  border-radius: 999px;
  background: var(--mw-line-strong);
  cursor: pointer;
  transition: width 0.25s ease, background 0.25s ease;
}

.mw-carousel-dot.is-on {
  width: 22px;
  background: var(--mw-cyan);
}

/* 说明文字淡入淡出 */
.mw-fade-enter-active,
.mw-fade-leave-active {
  transition: opacity 0.35s ease;
}

.mw-fade-enter-from,
.mw-fade-leave-to {
  opacity: 0;
}

/* VitePress 默认主题在 prefers-reduced-motion 下对 `*` 下 `transition-duration:0s !important`，
   会把 Swiper 的 fade 过渡削成瞬切，且 transitionend 不触发 → Swiper 的 animating 永挂 true，
   自动轮播与左右箭头（slideNext）全部失效，只剩指示点（slideToLoop）能走。
   轮播是首页主视觉，这里用更高特异性恢复过渡时长。 */
@media (prefers-reduced-motion: reduce) {
  .mw-swiper :deep(.swiper-wrapper) {
    transition-duration: 900ms !important;
  }

  .mw-swiper :deep(.swiper-slide) {
    transition-duration: 900ms !important;
  }

  .mw-carousel-img {
    transition-duration: 6.5s !important;
  }

  .mw-fade-enter-active,
  .mw-fade-leave-active {
    transition-duration: 0.35s !important;
  }
}

@media (max-width: 900px) {
  .mw-carousel-stage {
    padding: 0 44px;
  }

  .mw-carousel-arrow {
    width: 34px;
    height: 34px;
  }
}

@media (max-width: 640px) {
  .mw-carousel-stage {
    padding: 0;
  }

  /* 触屏上箭头与图 100% 重叠、还挡手势，移动端只留指示点 + 滑动 */
  .mw-carousel-arrow {
    display: none;
  }
}
</style>
