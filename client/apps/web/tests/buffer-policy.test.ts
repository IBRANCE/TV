import { describe, expect, it } from 'vitest'
import {
  adaptiveBufferTarget,
  bufferedSegmentsPct,
  bufferedSpans,
  classifyStall,
  deviceBufferBudgetMB,
  evaluateSlowMode,
  fragRatio,
  isBufferedAt,
  ladderActionFor,
  nextPrefetchDepth,
  PREFETCH_DEPTH_MAX,
  PREFETCH_DEPTH_MIN,
  PREFETCH_DEPTH_START,
  SLOW_EXTRA_SEC,
  snapSeekIntoBuffered,
} from '../src/components/player/bufferPolicy'

function s(durationSec: number, loadMs: number) {
  return { durationSec, loadMs }
}

describe('分片实时倍率', () => {
  it('10s 片 8s 下完 = 1.25 倍实时', () => {
    expect(fragRatio(s(10, 8000))).toBeCloseTo(1.25, 3)
  })

  it('10s 片 12s 才下完 = 0.83，生产跟不上', () => {
    expect(fragRatio(s(10, 12000))).toBeCloseTo(0.833, 2)
  })

  it('脏数据返回 0，不产生 NaN/Infinity', () => {
    expect(fragRatio(s(0, 1000))).toBe(0)
    expect(fragRatio(s(10, 0))).toBe(0)
  })
})

describe('设备字节预算', () => {
  it('TV 2GB / 4GB / 6GB 分档递增', () => {
    const a = deviceBufferBudgetMB(2, true)
    const b = deviceBufferBudgetMB(4, true)
    const c = deviceBufferBudgetMB(6, true)
    expect(a).toBeLessThan(b)
    expect(b).toBeLessThan(c)
  })

  it('省内存档恒 48MB（老设备兜底）', () => {
    expect(deviceBufferBudgetMB(8, true, 'low')).toBe(48)
    expect(deviceBufferBudgetMB(undefined, false, 'low')).toBe(48)
  })

  it('激进档在 2GB TV 上不生效，6GB 上放大', () => {
    expect(deviceBufferBudgetMB(2, true, 'aggressive')).toBe(
      deviceBufferBudgetMB(2, true, 'auto'),
    )
    expect(deviceBufferBudgetMB(6, true, 'aggressive')).toBeGreaterThan(
      deviceBufferBudgetMB(6, true, 'auto'),
    )
  })

  it('未知内存的桌面走 144MB，不被当成低配', () => {
    expect(deviceBufferBudgetMB(undefined, false)).toBe(144)
    expect(deviceBufferBudgetMB(undefined, true)).toBe(64)
  })
})

describe('动态缓冲目标', () => {
  const base = { baseSec: 60, tvShell: true, mode: 'auto' as const, deviceMemoryGB: 4 }

  it('快源保持基础 60s，不因为"能缓存"就乱涨', () => {
    const t = adaptiveBufferTarget({ ...base, slowMode: false, bitrateBps: 8_000_000 })
    expect(t.targetSec).toBe(60)
    expect(t.maxSec).toBe(60)
  })

  it('慢源加缓冲，但被 4GB 的 88MB 预算压到 92s（不是无脑 120s）', () => {
    const t = adaptiveBufferTarget({ ...base, slowMode: true, bitrateBps: 8_000_000 })
    // 88MB = 738,197,504 bit；÷ 8Mbps ≈ 92s < 120s
    expect(t.targetSec).toBe(92)
    expect(t.targetSec).toBeLessThan(60 + SLOW_EXTRA_SEC)
  })

  it('高码率不会被"慢源多缓冲"撑爆：4K 20Mbps 仍是 60s 起步，被字节预算压回', () => {
    const t = adaptiveBufferTarget({ ...base, slowMode: true, bitrateBps: 20_000_000 })
    // 88MB × 8 / 20Mbps = 35s < base 60 → 仍以 base 为准
    expect(t.targetSec).toBe(60)
  })

  it('低码率慢源能吃到 120s', () => {
    const t = adaptiveBufferTarget({ ...base, slowMode: true, bitrateBps: 2_000_000 })
    expect(t.targetSec).toBe(120)
  })

  it('码率未知按 4Mbps 估，不会压到 30s', () => {
    const t = adaptiveBufferTarget({ ...base, slowMode: false, bitrateBps: 0 })
    expect(t.targetSec).toBe(60)
  })

  it('maxSec 等于 target，避免低码率被 maxBufferSize 反推抬到 200s+', () => {
    const t = adaptiveBufferTarget({ ...base, slowMode: false, bitrateBps: 1_000_000 })
    expect(t.maxSec).toBe(t.targetSec)
  })
})

describe('慢源检测（带迟滞）', () => {
  const now = 1_000_000

  it('连续 3 片慢且最近 3 片有慢 → 进入', () => {
    const r = evaluateSlowMode({
      active: false,
      samples: [s(10, 9000), s(10, 9500), s(10, 12000)],
      underruns180s: 0,
      fastSinceMs: null,
      nowMs: now,
    })
    expect(r.active).toBe(true)
    expect(r.reason).toBe('ratio')
  })

  it('只是偶发一片慢 → 不进', () => {
    const r = evaluateSlowMode({
      active: false,
      samples: [s(10, 2000), s(10, 3000), s(10, 12000)],
      underruns180s: 0,
      fastSinceMs: null,
      nowMs: now,
    })
    expect(r.active).toBe(false)
  })

  it('一次欠载直接进入（欠载比比例更可信）', () => {
    const r = evaluateSlowMode({
      active: false,
      samples: [],
      underruns180s: 1,
      fastSinceMs: null,
      nowMs: now,
    })
    expect(r.active).toBe(true)
    expect(r.reason).toBe('underrun')
  })

  it('慢源模式下 6 片全快但未满 60s → 保持', () => {
    const r = evaluateSlowMode({
      active: true,
      samples: Array.from({ length: 6 }, () => s(10, 3000)),
      underruns180s: 0,
      fastSinceMs: now - 30_000,
      nowMs: now,
    })
    expect(r.active).toBe(true)
    expect(r.reason).toBe('hold')
  })

  it('全快满 60s → 退出', () => {
    const r = evaluateSlowMode({
      active: true,
      samples: Array.from({ length: 6 }, () => s(10, 3000)),
      underruns180s: 0,
      fastSinceMs: now - 61_000,
      nowMs: now,
    })
    expect(r.active).toBe(false)
    expect(r.reason).toBe('recovered')
  })
})

describe('卡住分类', () => {
  const base = {
    aheadSec: 0,
    lastByteAgeMs: 1000,
    droppedRecent: 0,
    bufferedRanges: 1,
    httpCode: 0,
    fragsLoaded: 5,
  }

  it('4xx 硬错', () => {
    expect(classifyStall({ ...base, httpCode: 404 })).toBe('hard')
  })

  it('403 不算硬错（可能是 Referer 过期，值得重试）', () => {
    expect(classifyStall({ ...base, httpCode: 403 })).toBe('network')
  })

  it('一个分片都没成 + 20s 无字节 = 死源', () => {
    expect(classifyStall({ ...base, fragsLoaded: 0, lastByteAgeMs: 21_000 })).toBe('hard')
  })

  it('缓冲见底但字节在涨 = 网络慢，耐等', () => {
    expect(classifyStall({ ...base, aheadSec: 0.4, lastByteAgeMs: 3000 })).toBe('network')
  })

  it('缓冲见底且 20s 无字节 = 死源', () => {
    expect(classifyStall({ ...base, aheadSec: 0.4, lastByteAgeMs: 20_000 })).toBe('hard')
  })

  it('缓冲很厚 + 丢帧 = 解码扛不住，不换线', () => {
    expect(
      classifyStall({ ...base, aheadSec: 12, droppedRecent: 30 }),
    ).toBe('decode')
  })

  it('多段缓冲 = 空洞', () => {
    expect(
      classifyStall({ ...base, aheadSec: 12, bufferedRanges: 3 }),
    ).toBe('gap')
  })
})

describe('恢复阶梯', () => {
  it('多码率：第 1 级降档', () => {
    expect(ladderActionFor(1, true)).toBe('downshift')
  })

  it('单码率：跳过降档直接重拉', () => {
    expect(ladderActionFor(1, false)).toBe('reload')
  })

  it('第 2/3/4 级动作固定', () => {
    expect(ladderActionFor(2, true)).toBe('reload')
    expect(ladderActionFor(3, true)).toBe('flush')
    expect(ladderActionFor(4, true)).toBe('wait')
    expect(ladderActionFor(5, true)).toBe('fail')
  })
})

describe('已缓冲区间（进度条灰段）', () => {
  const ranges = (arr: Array<[number, number]>) => ({
    length: arr.length,
    start: (i: number) => arr[i][0],
    end: (i: number) => arr[i][1],
  })

  it('TimeRanges → 数组；缺 start 的旧 mock 返回空，不抛', () => {
    expect(bufferedSpans(ranges([[0, 96]]))).toEqual([{ start: 0, end: 96 }])
    expect(bufferedSpans({ length: 0, end: () => 0 } as any)).toEqual([])
  })

  it('多段时逐段换算百分比：中间的洞不涂', () => {
    const segs = bufferedSegmentsPct(
      [{ start: 0, end: 10 }, { start: 20, end: 30 }],
      100,
    )
    expect(segs).toEqual([
      { left: 0, width: 10 },
      { left: 20, width: 10 },
    ])
  })

  it('边界：pos === end 不算在缓冲内（hls bufferInfo 用严格小于）', () => {
    const spans = [{ start: 0, end: 120 }]
    expect(isBufferedAt(120, spans)).toBe(false)
    expect(isBufferedAt(119.99, spans)).toBe(true)
  })

  it('seek 目标贴灰条末端时退 0.05s 才算真命中', () => {
    const spans = [{ start: 0, end: 120 }]
    expect(snapSeekIntoBuffered(120, spans)).toBe(119.95)
    expect(snapSeekIntoBuffered(60, spans)).toBe(60)
  })

  it('小洞（<=0.5s）挪到下一段起点，大洞原样', () => {
    const spans = [{ start: 0, end: 100 }, { start: 102, end: 200 }]
    expect(snapSeekIntoBuffered(101.7, spans)).toBe(102)
    expect(snapSeekIntoBuffered(105, [{ start: 0, end: 90 }, { start: 120, end: 200 }])).toBe(105)
  })
})

describe('自适应预取窗口', () => {
  const base = {
    current: PREFETCH_DEPTH_START,
    deficitSec: 0,
    underruns60s: 0,
    recentLoadMs: 0,
    nowMs: 100_000,
    lastAdjustMs: 0,
  }

  it('最近 1 分钟欠载过：直接拉满', () => {
    expect(nextPrefetchDepth({ ...base, underruns60s: 1, deficitSec: 5 })).toBe(PREFETCH_DEPTH_MAX)
  })

  it('seek 后亏空 >= 90s：直接拉满', () => {
    expect(nextPrefetchDepth({ ...base, deficitSec: 90 })).toBe(PREFETCH_DEPTH_MAX)
  })

  it('亏空 >= 30s：每次 +1，封顶 8', () => {
    expect(nextPrefetchDepth({ ...base, deficitSec: 30 })).toBe(PREFETCH_DEPTH_START + 1)
    expect(nextPrefetchDepth({ ...base, current: 7, deficitSec: 45 })).toBe(PREFETCH_DEPTH_MAX)
    expect(nextPrefetchDepth({ ...base, current: PREFETCH_DEPTH_MAX, deficitSec: 45 })).toBe(
      PREFETCH_DEPTH_MAX,
    )
  })

  it('接近目标且最近 3 片预取命中很快：每次 -1，不低于 3', () => {
    expect(nextPrefetchDepth({ ...base, deficitSec: 5, recentLoadMs: 20 })).toBe(
      PREFETCH_DEPTH_START - 1,
    )
    expect(nextPrefetchDepth({ ...base, current: PREFETCH_DEPTH_MIN, deficitSec: 5, recentLoadMs: 20 })).toBe(
      PREFETCH_DEPTH_MIN,
    )
  })

  it('亏空小但加载仍慢（未命中预取）就不收窗口', () => {
    expect(nextPrefetchDepth({ ...base, deficitSec: 5, recentLoadMs: 800 })).toBe(
      PREFETCH_DEPTH_START,
    )
  })

  it('亏空 10–29s 且加载慢：保持不动，别在中间态抖', () => {
    expect(nextPrefetchDepth({ ...base, deficitSec: 20, recentLoadMs: 800 })).toBe(
      PREFETCH_DEPTH_START,
    )
  })

  it('10s 节流：距上次调整不足 10s 时不动，即使有欠载', () => {
    expect(
      nextPrefetchDepth({ ...base, nowMs: 105_000, lastAdjustMs: 100_000, underruns60s: 2 }),
    ).toBe(PREFETCH_DEPTH_START)
  })

  it('脏输入收敛到 3–8，不产生 NaN', () => {
    expect(nextPrefetchDepth({ ...base, current: Number.NaN })).toBe(PREFETCH_DEPTH_START)
    expect(nextPrefetchDepth({ ...base, current: 0 })).toBe(PREFETCH_DEPTH_MIN)
    expect(nextPrefetchDepth({ ...base, current: 99 })).toBe(PREFETCH_DEPTH_MAX)
  })
})
