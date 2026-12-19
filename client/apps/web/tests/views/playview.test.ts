import { describe, it, expect, afterEach, vi } from 'vitest'

// 2100 行页面 + 一整套 onMounted/竞态异步链，默认 5s 不够（同 views 下其它页面冒烟）
vi.setConfig({ testTimeout: 20_000 })
import { defineComponent, h, nextTick, type Component } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createMemoryHistory, createRouter, type Router } from 'vue-router'
import { createPinia, setActivePinia } from 'pinia'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { parse } from 'vue/compiler-sfc'
import PlayView from '../../src/views/PlayView.vue'
import SilentHintBar from '../../src/components/play/SilentHintBar.vue'
import PlayToastBar from '../../src/components/play/PlayToastBar.vue'
import EpisodeCountdown from '../../src/components/play/EpisodeCountdown.vue'
import { useAppStore } from '@/stores/app'
import { expectNoUnstubbedCalls, installFetchStub, type FetchCall, type StubRoute } from './mount-kit'

/**
 * PlayView 最小挂载冒烟 + #overlay 模板 AST 门禁（2026-12-17，rv-tests P0）。
 *
 * 为什么必须补这一层：PlayView 有 2100 行、四期刚接通「音频零解码」提示条、
 * 轻提示、连播倒计时、投屏浮层，但此前只有源码字符串断言 —— 把真实节点换成
 * 内容一模一样的 HTML 注释，toContain/indexOf 全绿，页面其实一个浮层都不渲染。
 *
 * 两条防线分工：
 *  · 挂载冒烟：组件真能挂、状态真能驱动出 DOM（注释骗不过 v-if / 渲染）；
 *  · AST 门禁：按 @vue/compiler-sfc 的元素节点断言 #overlay 里的真实节点与顺序
 *    （注释在 AST 里是 COMMENT 节点，永远不可能被当成元素）。
 */

/** 只渲 #overlay 插槽的播放器桩：真 VideoPlayer 会拉 artplayer，冒烟不需要 */
const VideoPlayerStub = defineComponent({
  name: 'VideoPlayer',
  emits: [
    'no-audio', 'started', 'high-drop', 'downshift', 'loaded', 'seek-applied',
    'seek-beyond', 'stale-src', 'ended', 'progress', 'error', 'retry', 'line',
    'switch', 'download', 'download-all', 'cast',
  ],
  setup(_props, { slots, expose }) {
    // PlayView 卸载时会调用 player.getTime()（flushToHistory），桩必须给这个方法；
    // 其余 stop/pauseSilent 都是 ?.() 可选调用，补上保持行为一致。
    expose({ getTime: () => 0, pauseSilent: () => {}, stop: () => {}, pause: () => {}, play: () => {} })
    return () => h('div', { 'data-testid': 'video-player-stub' }, slots.overlay ? slots.overlay() : [])
  },
})

function nullStub(name: string): Component {
  return defineComponent({ name, setup: () => () => h('div') })
}

/**
 * 只桩「与断言无关且必须避开真实现」的组件。
 * SilentHintBar / PlayToastBar / EpisodeCountdown 保持真身：断言要落在真实 DOM 上。
 */
const STUBS = {
  VideoPlayer: VideoPlayerStub,
  CastPanel: nullStub('CastPanel'),
  CastRemote: nullStub('CastRemote'),
  ImageListReader: nullStub('ImageListReader'),
  ParseRequiredState: nullStub('ParseRequiredState'),
  PlayErrorState: nullStub('PlayErrorState'),
}

const DEMO_SITES = [{ key: 'demo1', name: '演示源', api: 'csp_demo' }]
const PLAY_PATH = '/play/demo1?vod=v1&flag=线路A&ep=第1集'

/** 详情里给两条线路两集：ended 才有「下一集」可倒计时（默认 countdown） */
const DETAIL = {
  list: [
    {
      vod_name: '演示片',
      vod_remarks: '全2集',
      vod_play_from: '线路A',
      vod_play_url: '第1集$http://media.example/1.m3u8#第2集$http://media.example/2.m3u8',
    },
  ],
}

const routes: StubRoute[] = [
  // 首页/详情/播放都用真实请求体钉死：字段改名或 POST 改 GET 会落到 404
  { match: /\/api\/demo1\/detail$/, method: 'POST', body: { id: 'v1' }, json: DETAIL },
  {
    match: /\/api\/demo1\/play$/,
    method: 'POST',
    body: { flag: '线路A', id: '' },
    json: { url: 'http://media.example/1.m3u8' },
  },
  { match: /\/api\/cache(?:\?|$)/, method: 'GET', json: { state: 'none' } },
  { match: /\/api\/line\/probe(?:\?|$)/, method: 'GET', json: { state: 'unknown' } },
  // 转码不可用：no-audio 走「只提示换线路」分支，silentHint 一定非空
  { match: /\/api\/transcode(?:\?|$)/, method: 'GET', json: { available: false } },
  { match: /\/api\/policy(?:\?|$)/, method: 'GET', json: { danmakuPrefetch: false, playViaProxy: false } },
]

function installPolyfills(): void {
  const w = window as unknown as Record<string, unknown>
  if (typeof w.matchMedia !== 'function') {
    w.matchMedia = (query: string) => ({
      matches: false,
      media: query,
      onchange: null,
      addListener: () => {},
      removeListener: () => {},
      addEventListener: () => {},
      removeEventListener: () => {},
      dispatchEvent: () => false,
    })
  }
  if (typeof w.ResizeObserver !== 'function') {
    w.ResizeObserver = class {
      observe() {}
      unobserve() {}
      disconnect() {}
    }
  }
  if (typeof w.IntersectionObserver !== 'function') {
    w.IntersectionObserver = class {
      observe() {}
      unobserve() {}
      disconnect() {}
      takeRecords() {
        return []
      }
    }
  }
  if (typeof Element.prototype.scrollTo !== 'function') {
    ;(Element.prototype as unknown as { scrollTo: () => void }).scrollTo = () => {}
  }
}

const STUB_PAGE = { render: () => null }

let activeCleanup: (() => void) | null = null

afterEach(() => {
  activeCleanup?.()
  activeCleanup = null
})

interface MountedPlay {
  wrapper: VueWrapper
  router: Router
  calls: FetchCall[]
  warns: string[]
}

async function mountPlay(): Promise<MountedPlay> {
  installPolyfills()
  const calls = installFetchStub(routes)
  const pinia = createPinia()
  setActivePinia(pinia)
  useAppStore().$patch({
    online: true,
    phase: 'online',
    sites: DEMO_SITES,
    current: 'demo1',
    privacy: { configured: false, locked: false, count: 0 },
  } as never)
  const router = createRouter({
    history: createMemoryHistory(PLAY_PATH),
    routes: [
      { path: '/play/:site', name: 'play', component: STUB_PAGE },
      { path: '/:pathMatch(.*)*', component: STUB_PAGE },
    ],
  })
  void router.push(PLAY_PATH)
  await router.isReady()

  const warns: string[] = []
  const origWarn = console.warn
  console.warn = (...args: unknown[]) => {
    const line = args.map((a) => (a instanceof Error ? a.message : String(a))).join(' ')
    if (line.includes('Vue warn')) warns.push(line)
  }

  const wrapper = mount(PlayView, {
    global: { plugins: [pinia, router], stubs: STUBS },
  })
  activeCleanup = () => {
    console.warn = origWarn
    try {
      wrapper.unmount()
    } catch {
      /* 组件在断言里已自卸载时忽略 */
    }
    vi.unstubAllGlobals()
  }

  // ensurePlaylist → load → probe/watch(playableSrc) 是好几层微任务
  await flushPromises()
  await nextTick()
  await flushPromises()
  return { wrapper, router, calls, warns }
}

describe('PlayView 挂载冒烟（2100 行页面，之前零运行时覆盖）', () => {
  it('挂载不抛错、无 Vue warn：播放器子树起来了，overlay 插槽被真实渲染', async () => {
    const { wrapper, calls, warns } = await mountPlay()
    expect(wrapper.exists()).toBe(true)
    expect(wrapper.find('[data-testid="video-player-stub"]').exists()).toBe(true)
    const detail = calls.find((c) => c.url.includes('/api/demo1/detail'))
    expect(detail?.method).toBe('POST')
    expect(detail?.body).toEqual({ id: 'v1' })
    const play = calls.find((c) => c.url.includes('/api/demo1/play'))
    expect(play?.method).toBe('POST')
    expect(play?.body).toEqual({ flag: '线路A', id: '' })
    expectNoUnstubbedCalls()
    expect(warns, warns.join('\n')).toEqual([])
  })

  it('SilentHintBar：初始不渲染；no-audio 事件后出现，关闭按钮真实接回状态', async () => {
    const { wrapper } = await mountPlay()
    expectNoUnstubbedCalls()
    expect(wrapper.findComponent(SilentHintBar).exists()).toBe(false)
    await wrapper.findComponent(VideoPlayerStub).vm.$emit('no-audio', true)
    await flushPromises()
    expect(wrapper.findComponent(SilentHintBar).exists()).toBe(true)
    expect(wrapper.get('[data-testid="play-silent-hint"]').text()).toContain('音轨')
    await wrapper.get('[data-testid="play-silent-hint-close"]').trigger('click')
    await nextTick()
    expect(wrapper.findComponent(SilentHintBar).exists()).toBe(false)
  })

  it('PlayToastBar：downshift 事件后出现（lineHint 状态真的驱动 DOM）', async () => {
    const { wrapper } = await mountPlay()
    expect(wrapper.findComponent(PlayToastBar).exists()).toBe(false)
    await wrapper.findComponent(VideoPlayerStub).vm.$emit('downshift', { height: 720 })
    await nextTick()
    expect(wrapper.findComponent(PlayToastBar).exists()).toBe(true)
    expect(wrapper.get('[data-testid="play-toast"]').text()).toContain('720P')
  })

  it('#overlay 里三层浮层按 DOM 顺序渲染：提示条 → 轻提示 → 倒计时', async () => {
    const { wrapper } = await mountPlay()
    const player = wrapper.findComponent(VideoPlayerStub)
    await player.vm.$emit('downshift', { height: 720 })
    await nextTick()
    await player.vm.$emit('no-audio', true)
    await flushPromises()
    await player.vm.$emit('ended')
    await nextTick()
    expect(wrapper.findComponent(EpisodeCountdown).exists()).toBe(true)
    const html = wrapper.get('[data-testid="video-player-stub"]').html()
    const at = (id: string) => html.indexOf('data-testid="' + id + '"')
    expect(at('play-silent-hint')).toBeGreaterThan(-1)
    expect(at('play-toast')).toBeGreaterThan(-1)
    expect(at('play-countdown')).toBeGreaterThan(-1)
    expect(at('play-silent-hint')).toBeLessThan(at('play-toast'))
    expect(at('play-toast')).toBeLessThan(at('play-countdown'))
  })
})

/* ------------------------------------------------------------------ AST 门禁 */

interface AstNode {
  type: number
  tag?: string
  props?: Array<{ type: number; name: string; arg?: { content?: string } }>
  children?: AstNode[]
}

const PLAY = readFileSync(join(__dirname, '..', '..', 'src', 'views', 'PlayView.vue'), 'utf8')

function collectElements(node: AstNode, out: AstNode[] = []): AstNode[] {
  for (const child of node.children || []) {
    if (child.type === 1) {
      out.push(child)
      collectElements(child, out)
    }
  }
  return out
}

function isOverlayTemplate(node: AstNode): boolean {
  return (
    node.tag === 'template' &&
    (node.props || []).some(
      (p) => p.type === 7 && p.name === 'slot' && p.arg?.content === 'overlay',
    )
  )
}

/**
 * #overlay 子树里全部元素标签，按文档顺序展开（pre-order）。
 * 轻提示外面包了一层定位 div，只看直接子元素会漏掉 PlayToastBar；
 * 注释是 COMMENT 节点，天然不会被算进来。
 */
function overlayElementTags(source: string): string[] {
  const { descriptor, errors } = parse(source, { filename: 'playview-fixture.vue' })
  expect(errors, errors.map(String).join('\n')).toEqual([])
  const root = descriptor.template?.ast as unknown as AstNode
  const overlay = collectElements(root).find(isOverlayTemplate)
  expect(overlay, '找不到 #overlay 模板（VideoPlayer 的具名插槽）').toBeTruthy()
  return collectElements(overlay!).map((n) => n.tag || '')
}

describe('PlayView #overlay 模板 AST（注释骗不过元素节点）', () => {
  it('四个浮层组件都是真实元素节点，且顺序为 倒计时前 → 倒计时 → 投屏面板', () => {
    const tags = overlayElementTags(PLAY)
    expect(tags).toContain('SilentHintBar')
    expect(tags.filter((t) => t === 'PlayToastBar')).toHaveLength(3)
    expect(tags).toContain('CastRemote')
    expect(tags).toContain('EpisodeCountdown')
    expect(tags).toContain('CastPanel')
    // 顺序：SilentHintBar → PlayToastBar×3 → CastRemote → EpisodeCountdown → CastPanel
    const first = (tag: string) => tags.indexOf(tag)
    expect(first('SilentHintBar')).toBeGreaterThan(-1)
    expect(first('SilentHintBar')).toBeLessThan(first('PlayToastBar'))
    expect(first('PlayToastBar')).toBeLessThan(first('CastRemote'))
    expect(first('CastRemote')).toBeLessThan(first('EpisodeCountdown'))
    expect(first('EpisodeCountdown')).toBeLessThan(first('CastPanel'))
  })

  // 门禁自检：如果这些名字只写在注释里，AST 必须一个都不返回（否则本门禁是摆设）
  it('门禁自检：注释里的同名标签不算渲染点', () => {
    const fake = [
      '<template>',
      '  <VideoPlayer src="x.m3u8">',
      '    <template #overlay>',
      '      <!-- <SilentHintBar v-if="silentHint" :text="silentHint" /> -->',
      '      <!-- <CastRemote v-if="castSession" /> -->',
      '      <!-- <CastPanel v-if="castSearching" /> -->',
      '      <EpisodeCountdown v-if="countdown" :left="1" next-name="x" />',
      '    </template>',
      '  </VideoPlayer>',
      '</template>',
    ].join('\n')
    expect(overlayElementTags(fake)).toEqual(['EpisodeCountdown'])
  })
})
