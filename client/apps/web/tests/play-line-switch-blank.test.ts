import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { computed, ref } from 'vue'
import { useLineSwitch } from '../src/composables/play/lineSwitch'
import { stripHtmlComments } from './source-text'

/**
 * 错误页点「切换到「X」」后整页空白（2026-12-18 实机，3/3 复现）。
 *
 * 现场：POST /api/<site>/play 200 → GET /api/line/probe 200 → 之后没有任何请求；
 * `#app` 里只剩窗口控制条，video 元素 0 个，也没有 spinner / 错误文案 /「正在解析」。
 *
 * 根因是**状态机没有兜底**：PlayView 的 v-if 链是
 *   loading && !src → 无 src 提示 → 图集 → 需要解析器 → error → src
 * 换线路径会先把 error 清空、只留一个 autoRetryHint，而那段提示渲染在
 * **播放器内部**（没有 src 就没有播放器）—— 三者同时为空就是纯黑页。
 *
 * 三条判据（缺一条就会退回空白）：
 *   1. 模板最后一支必须是「有反馈、能退出」的兜底分支（加载/返回/重试）；
 *   2. load() 里等 3 秒仍没有地址/错误就落错误页；
 *   3. 换线走不通（线路不存在 / 这集不存在 / 没有候选）必须留下可见错误。
 */
const SRC = join(__dirname, '..', 'src')
const PLAYVIEW = stripHtmlComments(readFileSync(join(SRC, 'views', 'PlayView.vue'), 'utf8'))
const LINESWITCH = readFileSync(join(SRC, 'composables', 'play', 'lineSwitch.ts'), 'utf8')

describe('PlayView 模板：不允许出现全假分支', () => {
  it('v-if 链最后有 play-pending 兜底分支（加载 + 重试 + 返回）', () => {
    const pending = PLAYVIEW.indexOf('data-testid="play-pending"')
    expect(pending, '缺少 play-pending 兜底分支').toBeGreaterThan(-1)
    // 必须在播放器之后：前面几支都没命中时才会走到它
    expect(pending).toBeGreaterThan(PLAYVIEW.indexOf('<VideoPlayer'))
    const block = PLAYVIEW.slice(pending, pending + 1600)
    expect(block).toContain('autoRetryHint')
    expect(block).toContain('data-testid="play-pending-retry"')
    expect(block).toContain('data-testid="play-pending-back"')
    expect(block).toContain('router.back()')
    // 必须是 v-else（不是又一支 v-else-if），否则还会有落空的分支
    const open = PLAYVIEW.lastIndexOf('<div', pending)
    expect(PLAYVIEW.slice(open, pending)).toContain('v-else')
  })

  it('load() 收尾重新对齐 src（同一地址重试时 computed 没变，watch 不会回调）', () => {
    /*
     * 实机根因（2026-12-18，量子 lzm3u8 解码失败 → 点「重试全部」）：
     * POST /api/<site>/play 200 返回的 url 与上次**完全相同** → playableSrc
     * 算出的字符串没变 → watch(playableSrc) 不回调；而 watch(error) 早把 src
     * 清空了 → src 永远是空串，播放器不再挂载（video 0 个、之后 0 请求）。
     */
    const at = PLAYVIEW.indexOf('重新对齐 src')
    expect(at, '缺少 src 重新对齐').toBeGreaterThan(-1)
    const win = PLAYVIEW.slice(at, at + 1500)
    expect(win).toContain('src.value !== playableSrc.value')
    expect(win).toContain('src.value = playableSrc.value')
    // 只前进不回退的契约还在（错误页仍要能把播放器卸载掉）
    expect(PLAYVIEW).toContain('src.value = \'\'')
  })
  it('load() 里 3 秒仍没有地址/错误就落错误页', () => {
    const at = PLAYVIEW.indexOf('兜底二')
    expect(at, '缺少 3 秒兜底').toBeGreaterThan(-1)
    const win = PLAYVIEW.slice(at, at + 1400)
    expect(win).toContain('换线路后没有拿到可播地址')
    expect(win).toContain('}, 3000)')
    expect(win).toContain('if (src.value || error.value || imageList.value.length) return')
  })

  it('换线失败要落错误文案（静默返回 = 调用方那边是空白页）', () => {
    const at = PLAYVIEW.indexOf('useLineSwitch({')
    expect(at).toBeGreaterThan(-1)
    const block = PLAYVIEW.slice(at, PLAYVIEW.indexOf('})', at))
    // error 必须注入进去，否则 composable 没地方写错误
    expect(block).toContain('error,')
    // 清空失败记录后要让候选重算（sessionStorage 不是响应式的）
    expect(block).toContain('onFailedLinesChanged: bumpFailedLines,')
  })
})

describe('useLineSwitch：走不通必须说话', () => {
  function mk(opts: {
    lines: Array<{ name: string; episodes: Array<{ name: string; url: string }> }>
    flag?: string
    epName?: string
  }) {
    const flag = ref(opts.flag ?? 'A')
    const lines = ref(opts.lines)
    const epName = ref(opts.epName ?? '第1集')
    const lineAttempts = ref<Array<{ name: string; human: string }>>([])
    const error = ref('')
    const replaced: string[] = []
    const router = {
      replace: (loc: { query?: { flag?: string } }) => {
        replaced.push(String(loc.query?.flag ?? ''))
        return Promise.resolve()
      },
      back: () => Promise.resolve(),
    }
    const deps = {
      router: router as never,
      site: 'demo',
      title: '海王',
      vodId: '',
      flag,
      lines,
      epName,
      currentIndex: computed(() => 0),
      lineAttempts,
      nextLineCandidate: computed(() => {
        return lines.value.find((l) => l.name !== flag.value) || null
      }),
      player: ref(undefined),
      error,
      flushToHistory: () => {},
    }
    return { api: useLineSwitch(deps), error, replaced, flag }
  }

  it('目标线路不存在 → 落一条可见错误，且不发路由跳转', () => {
    const { api, error, replaced } = mk({
      lines: [{ name: 'A', episodes: [{ name: '第1集', url: 'a1' }] }],
    })
    api.switchLine('B')
    expect(replaced).toEqual([])
    expect(error.value).toContain('找不到线路「B」')
  })

  it('目标线路里没有这一集 → 落可见错误（换线期间旧 error 已被清空）', () => {
    const { api, error, replaced } = mk({
      lines: [
        { name: 'A', episodes: [{ name: '第1集', url: 'a1' }] },
        { name: 'B', episodes: [] },
      ],
    })
    error.value = ''
    api.switchLine('B')
    expect(replaced).toEqual([])
    expect(error.value).toContain('线路「B」里没有')
  })

  it('没有候选线路时「切换到下一条」不静默', () => {
    const { api, error } = mk({
      lines: [{ name: 'A', episodes: [{ name: '第1集', url: 'a1' }] }],
    })
    api.switchToNextLine()
    expect(error.value).toContain('没有其它可换的线路')
  })

  it('正常换线仍然按路由跳过去（不能因为加了守卫就断掉）', () => {
    const { api, error, replaced } = mk({
      lines: [
        { name: 'A', episodes: [{ name: '第1集', url: 'a1' }] },
        { name: 'B', episodes: [{ name: '第1集', url: 'b1' }] },
      ],
    })
    api.switchLine('B')
    expect(replaced).toEqual(['B'])
    expect(error.value).toBe('')
  })
})

describe('lineSwitch 源码约束', () => {
  it('两条失败路径都写 error（不再静默 return）', () => {
    expect(LINESWITCH).toContain('deps.error')
    expect(LINESWITCH).toContain('if (deps.error)')
    expect(LINESWITCH).toContain('没有其它可换的线路')
  })
})

describe('「已试过线路」要能触发重算（sessionStorage 不是响应式的）', () => {
  it('播放页有响应式版本号，且 nextLineCandidate 依赖它', () => {
    expect(PLAYVIEW).toContain('const failedLinesRev = ref(0)')
    const at = PLAYVIEW.indexOf('const nextLineCandidate = computed')
    expect(at).toBeGreaterThan(-1)
    const block = PLAYVIEW.slice(at, PLAYVIEW.indexOf('})', at))
    expect(block).toContain('void failedLinesRev.value')
  })

  it('addFailedLine / 手动换线 / 重试 三处都要 bump', () => {
    const add = PLAYVIEW.slice(PLAYVIEW.indexOf('function addFailedLine'))
    expect(add.slice(0, 900)).toContain('bumpFailedLines()')
    expect(LINESWITCH).toContain('deps.onFailedLinesChanged?.()')
    const EVENTS = readFileSync(join(SRC, 'composables', 'play', 'playerEvents.ts'), 'utf8')
    expect(EVENTS).toContain('onFailedLinesChanged?.()')
  })
})

describe('重建期间界面必须有反馈（不能黑屏 0:00）', () => {
  const V = readFileSync(join(SRC, 'components', 'player', 'VideoPlayer.vue'), 'utf8')

  it('缓冲动画里给「正在重建播放管线」并带 data 标记（够 MCP 断言）', () => {
    expect(V).toContain('data-buffering-hint="rebuild"')
    expect(V).toContain('正在重建播放管线')
    // 重建时必须置 rebuilding（只置 buffering 看不出是「在救」还是「卡死」）
    const at = V.indexOf('function rebuildHlsPipeline')
    const fn = V.slice(at, V.indexOf('}, 0)', at))
    expect(fn).toContain('rebuilding.value = true')
    // 不能置 loadingSrc：模板里的缓冲块带 `!loadingSrc`，置了就把动画一起藏掉
    expect(fn).not.toContain('loadingSrc.value = true')
  })

  it('兜底判死窗口 ≤5s（错误页要在 6 秒内出现）', () => {
    const m = /const REBUILD_FAIL_MS = ([0-9_]+)/.exec(V)
    expect(m, '缺少 REBUILD_FAIL_MS').toBeTruthy()
    expect(Number(m![1].replace(/_/g, ''))).toBeLessThanOrEqual(5000)
  })
})

describe('错误页不能被转码探针拖住（≤6 秒）', () => {
  const EVENTS = readFileSync(join(SRC, 'composables', 'play', 'playerEvents.ts'), 'utf8')

  it('没有候选线路时先落 error，再去 await 转码能力探针', () => {
    // 只看 onPlayerError 的函数体：onHighDrop 里也有一处 ensureTranscodeProbe
    const body = EVENTS.slice(
      EVENTS.indexOf('async function onPlayerError'),
      EVENTS.indexOf('function retryFromError'),
    )
    const errAt = body.indexOf('没有可换线路就')
    const probeAt = body.indexOf('await ensureTranscodeProbe()')
    expect(errAt, '缺少「先落错误页」').toBeGreaterThan(-1)
    expect(probeAt, '缺少转码探针').toBeGreaterThan(-1)
    // 探针要 5–7 秒才回来：它必须排在落错误页之后，否则错误页被拖到十几秒
    expect(errAt).toBeLessThan(probeAt)
  })

  it('真去转码时把错误页撤掉（转码有自己的等待浮层）', () => {
    // 2026-12-18：转码调用现在还会透传失败位置（见 play-transcode-start.test.ts）
    const at = EVENTS.indexOf('void tryTranscode(u, false, false, startAt)')
    expect(at).toBeGreaterThan(-1)
    const before = EVENTS.slice(Math.max(0, at - 320), at)
    expect(before).toContain("error.value = ''")
  })
})

describe('媒体类失败必须先落错误页（≤6 秒出口）', () => {
  const EVENTS = readFileSync(join(SRC, 'composables', 'play', 'playerEvents.ts'), 'utf8')

  it('勾上 kind=media 的条件：解码失败立刻给错误页，再考虑换线', () => {
    expect(EVENTS).toContain("if (!cand || kind === 'media') {")
    // 必须在 switchLine 之前（换线一开 load() 就会清 error）
    const errAt = EVENTS.indexOf("if (!cand || kind === 'media') {")
    const swAt = EVENTS.indexOf('switchLine(cand.name, { auto: true })')
    expect(errAt).toBeGreaterThan(-1)
    expect(swAt).toBeGreaterThan(errAt)
  })
})
