/**
 * 六页挂载冒烟的公共件（2026-12-17，研究清单 #6 安全网）。
 *
 * 为什么在 fetch 层打桩而不是逐个 vi.mock('@/api')：六个页面 + 内嵌子组件
 * （AiPanel、HistoryView、SettingsView 的几十个区块）引用的 api 导出面太宽，
 * 逐名 mock 每搬一次文件就红一片；所有后端调用最终都收口在裸 `fetch`
 * （api/index.ts 的 request()），在 fetch 层回「最小真实形状」JSON，
 * 冒烟测试与页面搬移完全解耦。
 *
 * ★ 2026-12-17 加严（rv-tests 的 P1-8）：原来只按 URL 正则匹配、未知端点回
 *   200 + {}，于是「POST 改成 GET」「请求字段改名」都测不出来——页面拿到空对象
 *   照样渲染骨架，冒烟永远绿。现在：
 *     1) 未知端点回 **404**，调用方要么报错要么走空态，不再有假数据；
 *     2) 每次调用记录 method / url / body（`fetchCalls`），method 参与匹配；
 *     3) `expectNoUnstubbedCalls()` 断言「本页调过的每个端点都有人声明」——
 *        页面新加一个后端调用而测试没跟上，这里当场红。
 */
import { expect, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import {
  createRouter,
  createMemoryHistory,
  type RouteRecordRaw,
  type Router,
} from 'vue-router'
import { createPinia, setActivePinia } from 'pinia'
import { nextTick, type Component } from 'vue'
import { useAppStore } from '@/stores/app'
import realRouter from '@/router'
import type { HomeClass, Site, VodItem } from '@/api/types'

export const DEMO_SITES: Site[] = [{ key: 'demo1', name: '演示源', api: 'csp_demo' }]

export const DEMO_CLASSES: HomeClass[] = [
  { type_id: '1', type_name: '电影' },
  { type_id: '2', type_name: '电视剧' },
  { type_id: '3', type_name: '动漫' },
]

export function demoVod(i: number): VodItem {
  return {
    vod_id: `v${i}`,
    vod_name: `演示片 ${i}`,
    vod_pic: `https://img.example.com/p${i}.jpg`,
    vod_remarks: '更新至第 12 集',
    vod_score: '8.8',
  }
}

/** 一次 fetch 调用的实录 */
export interface FetchCall {
  method: string
  url: string
  /** 请求体：JSON 自动解析；非 JSON / 无 body 时为原值 / undefined */
  body: unknown
  /** route=测试声明的桩；builtin=kit 内置的引导端点；none=未打桩（已回 404） */
  source: 'route' | 'builtin' | 'none'
}

export interface StubRoute {
  match: RegExp
  /**
   * 限定 method（GET / POST…）。不写 = 不限。
   * ★ 写死它才有意义：fetchHome 从 POST 改成 GET 时会落到「未打桩」404，
   *   而不是照样命中同一条 URL 桩。
   */
  method?: string | string[]
  /** JSON 对象或按 URL 现算的函数 */
  json?: unknown | ((url: string) => unknown)
  /** 请求体匹配：对象按 JSON 相等，函数返回 true 才命中（method+body 都参与桩匹配） */
  body?: unknown | ((body: unknown) => boolean)
  /** 少数端点（如 /api/_hb）约定的是纯文本响应体 */
  text?: string
  /** 默认 200；测失败分支时可写 500 */
  status?: number
}

/** 当前挂载周期内的全部调用（`installFetchStub` 会清空重录） */
export const fetchCalls: FetchCall[] = []

function jsonResponse(payload: unknown, status = 200): Response {
  return new Response(JSON.stringify(payload), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

/** 只取 pathname：桩按端点匹配，不能让 query / 绝对 base 干扰 */
function pathOf(url: string): string {
  try {
    return new URL(url, 'http://stub.local').pathname
  } catch {
    return url
  }
}

/**
 * 全局引导端点（每个页面都会打的，不属于某一页的业务数据）。
 *
 * 这些是「页面骨架自己的保命调用」：health 决定连接徽标、sites 决定源列表、
 * _hb 是心跳。它们算已打桩，不进未打桩清单。
 */
function builtin(url: string, method: string): Response | null {
  const p = pathOf(url)
  // 埋点/日志通道（POST）：失败静默，回 200 即可
  if (method === 'POST' && (p === '/api/_clientlog' || p === '/api/trace/ingest')) {
    return jsonResponse({ ok: true })
  }
  if (method !== 'GET') return null
  if (p === '/api/health') return jsonResponse({ ok: true, version: 'stub', sites: 1, ext: 0 })
  if (p === '/api/sites') return jsonResponse({ sites: DEMO_SITES, ext: [] })
  if (p === '/api/privacy/status') return jsonResponse({ configured: false, locked: false, count: 0 })
  // 设置页 loadCfgBackup 直接取 r.backup，空对象会让页面崩（实测）
  if (p === '/api/config/backup') return jsonResponse({ backup: { exists: false } })
  if (p === '/api/_hb') return new Response('ok', { status: 200 })
  return null
}

function readBody(body: BodyInit | null | undefined): unknown {
  if (body == null) return undefined
  if (typeof body !== 'string') return body
  const t = body.trim()
  if (!t.startsWith('{') && !t.startsWith('[')) return body
  try {
    return JSON.parse(t)
  } catch {
    return body
  }
}

function methodOf(input: RequestInfo | URL, init?: RequestInit): string {
  const m =
    init?.method ?? (typeof input === 'object' && 'method' in input ? (input as Request).method : 'GET')
  return String(m || 'GET').toUpperCase()
}

function urlOf(input: RequestInfo | URL): string {
  return typeof input === 'string' ? input : input instanceof URL ? input.href : input.url
}

/** 未打桩的调用（source === 'none'） */
export function unstubbedCalls(): FetchCall[] {
  return fetchCalls.filter((c) => c.source === 'none')
}

/**
 * 断言「这次挂载里没有未声明的后端调用」。
 *
 * ★ 这是本 kit 的门禁：页面新增一个 fetch 端点、或把 POST 改成 GET 导致桩
 *   不再命中，都会在这里红，而不是静默回 404 后页面渲染空态、测试仍绿。
 */
export function expectNoUnstubbedCalls(): void {
  const bad = unstubbedCalls()
  expect(
    bad.map((c) => `${c.method} ${c.url}`),
    `有 ${bad.length} 个未打桩的后端调用（请在 fetchRoutes 里声明）：\n` +
      bad.map((c) => `  ${c.method} ${c.url}`).join('\n'),
  ).toEqual([])
}

let activeCleanup: (() => void) | null = null

/** 每个测试文件 afterEach 里调用，卸载组件并还原 console/fetch */
export function cleanupMount(): void {
  if (activeCleanup) {
    activeCleanup()
    activeCleanup = null
  }
}

/**
 * 装 fetch 桩。返回的数组就是模块级 `fetchCalls`（同一引用）。
 *
 * 匹配顺序：显式 routes（含 method 约束）→ 内置引导端点 → 404。
 * ★ 未知端点绝不回 200：那是 P1-8 的根因（空对象让骨架看起来正常）。
 */
export function installFetchStub(routes: StubRoute[]): FetchCall[] {
  fetchCalls.length = 0
  const stub = async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
    const url = urlOf(input)
    const method = methodOf(input, init)
    const call: FetchCall = { method, url, body: readBody(init?.body), source: 'none' }
    fetchCalls.push(call)
    for (const r of routes) {
      if (!r.match.test(url)) continue
      if (r.method) {
        const list = Array.isArray(r.method) ? r.method : [r.method]
        if (!list.some((m) => m.toUpperCase() === method)) {
          // URL 对上了但 method 不对 = 调用签名变了，按未打桩处理（404）
          continue
        }
      }
      if (r.body !== undefined) {
        const hit = typeof r.body === 'function'
          ? (r.body as (body: unknown) => boolean)(call.body)
          : JSON.stringify(r.body) === JSON.stringify(call.body)
        if (!hit) continue
      }
      call.source = 'route'
      const status = r.status ?? 200
      if (r.text !== undefined) return new Response(r.text, { status })
      return jsonResponse(typeof r.json === 'function' ? r.json(url) : r.json, status)
    }
    const hit = builtin(url, method)
    if (hit) {
      call.source = 'builtin'
      return hit
    }
    return jsonResponse(
      { error: 'unstubbed', method, url, hint: '在 fetchRoutes 里加一条桩（见 tests/views/mount-kit.ts）' },
      404,
    )
  }
  vi.stubGlobal('fetch', vi.fn(stub))
  return fetchCalls
}

const STUB_PAGE = { render: () => null }

/**
 * 路由表**从真实表生成**，不手抄。
 *
 * ★ 来源：client/apps/web/src/router/index.ts。这里 import 那个 router 只为了读
 *   它的 getRoutes()：保留 path / name / redirect，只把 component 换成空桩。
 *   真实表新增/改名路由（含 /home、/:pathMatch(.*)*、/library/add 三条兜底
 *   重定向），冒烟自动跟上——手抄的表会漂（新增路由后冒烟仍然绿）。
 *
 * 为什么挂载用自己建的 memory router：单挂一个视图时导航副作用
 * （OfflineView 的 redirect、MeView 的 goTab）不该把别的页面也拉起来，
 * 也不该改写真实 router 单例的当前路由。
 */
export function realRouteTable(): RouteRecordRaw[] {
  const table = realRouter.getRoutes()
  // 空表会让"导航"变成静默 no-op（push 不报错、页面拿不到 params），必须当场炸
  if (!table.length) throw new Error('路由镜像为空：src/router/index.ts 的 getRoutes() 没返回记录')
  return table.map((r) => {
    if (r.redirect) return { path: r.path, name: r.name, redirect: r.redirect }
    return { path: r.path, name: r.name, component: STUB_PAGE }
  })
}

export function makeRouter(initial: string): Router {
  return createRouter({
    history: createMemoryHistory(initial),
    routes: realRouteTable(),
  })
}

function installBrowserPolyfills(): void {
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
  // jsdom 的 window.scrollTo 存在但会打「Not implemented」；页面切分类/筛选会调它。
  w.scrollTo = () => {}
}

export interface MountOpts {
  /** 路由初始地址（memory history），决定 route.params / route.query */
  path?: string
  fetchRoutes?: StubRoute[]
  /** 挂载前直接写入 app store 的状态；默认模拟「后端已就绪」 */
  patchStore?: Record<string, unknown>
  /**
   * 壳身份（html[data-shell]）。桌面专属分区（设置页的本机插件/桌面端行为）
   * 只在 tauri 身份下渲染，冒烟要覆盖它们就得显式声明。挂载结束自动还原。
   */
  shell?: 'web' | 'tauri'
}

export interface MountResult {
  wrapper: VueWrapper
  router: Router
  /** 本次挂载期间的全部 fetch 调用（method / url / body） */
  fetchCalls: FetchCall[]
  /** 挂载 + 首轮异步 onMounted 期间捕获的 Vue warn（原文） */
  warns: string[]
  expectNoVueWarn: () => void
  /** 断言没有未打桩的调用 */
  expectNoUnstubbedCalls: () => void
}

export async function mountView(comp: Component, opts: MountOpts = {}): Promise<MountResult> {
  installBrowserPolyfills()
  const calls = installFetchStub(opts.fetchRoutes ?? [])
  const prevShell = document.documentElement.dataset.shell
  if (opts.shell) document.documentElement.dataset.shell = opts.shell

  const pinia = createPinia()
  setActivePinia(pinia)
  const app = useAppStore()
  app.$patch({
    online: true,
    phase: 'online',
    sites: DEMO_SITES,
    current: 'demo1',
    privacy: { configured: false, locked: false, count: 0 },
    ...(opts.patchStore ?? {}),
  } as never)

  // ★ 初始导航不会自己发生：mount 前 active push 目标路由，让 setup 读到的
  //   route.params/query 已经是最终值（CategoryView 的 site、MeView 的 tab 都
  //   在 setup 里读，mount 后再导航就晚了）；isReady() 提前调用会永远 pending，
  //   必须放在 push 之后 / mount 之后各等一次（实测）。
  const router = makeRouter(opts.path ?? '/')
  void router.push(opts.path ?? '/')
  await router.isReady()

  const warns: string[] = []
  const origWarn = console.warn
  console.warn = (...args: unknown[]) => {
    const line = args.map((a) => (a instanceof Error ? a.message : String(a))).join(' ')
    if (line.includes('Vue warn')) warns.push(line)
  }

  const wrapper = mount(comp, { global: { plugins: [pinia, router] } })
  activeCleanup = () => {
    console.warn = origWarn
    if (opts.shell) {
      if (prevShell === undefined) delete document.documentElement.dataset.shell
      else document.documentElement.dataset.shell = prevShell
    }
    try {
      wrapper.unmount()
    } catch {
      /* 组件已在断言里自卸载时忽略 */
    }
    vi.unstubAllGlobals()
  }

  // onMounted 里的 async 任务（loadHome / boot / loadPolicy…）可能链好几层微任务
  await flushPromises()
  await nextTick()
  await flushPromises()

  return {
    wrapper,
    router,
    fetchCalls: calls,
    warns,
    expectNoVueWarn() {
      expect(warns, warns.join('\n')).toEqual([])
    },
    expectNoUnstubbedCalls,
  }
}
