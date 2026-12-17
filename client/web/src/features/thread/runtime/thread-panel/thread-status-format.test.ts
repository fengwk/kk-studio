import { describe, expect, it } from 'vitest'
import {
  buildThreadStatusModel,
  formatThreadStatusLabel,
  formatUsageDetails,
  isExitPendingStatus,
  isThreadActiveStatus,
} from '@/features/thread/runtime/thread-panel/thread-status-format'
import type { UsageCost } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { setLocale, translate as t } from '@/shared/i18n'

const EMPTY_USAGE = {
  input: 0,
  output: 0,
  cacheRead: 0,
  cacheWrite: 0,
  reasoning: null as number | null,
  providerTotal: null as number | null,
  cost: null as UsageCost | null,
}

describe('thread status formatting', () => {
  it.each([
    'RUNNING', 'EXIT_PENDING', 'WAITING', 'IDLE',
  ])('localizes %s through its runtime status key', (status) => {
    expect(formatThreadStatusLabel(status, (key) => `translated:${key}`))
      .toBe(`translated:ai.runtime.thread.status.${status}`)
  })

  it.each([null, undefined, ''])('omits an absent status: %s', (status) => {
    expect(formatThreadStatusLabel(status)).toBe('')
  })

  it('preserves an unknown status without inventing a localized state', () => {
    expect(formatThreadStatusLabel('UNRECOGNIZED')).toBe('UNRECOGNIZED')
    expect(formatThreadStatusLabel('WAITING_APPROVAL')).toBe('WAITING_APPROVAL')
  })

  it('formats genuine four-state labels with default translator', () => {
    expect(formatThreadStatusLabel('RUNNING')).toBe('运行中')
    expect(formatThreadStatusLabel('EXIT_PENDING')).toBe('等待退出确认')
    expect(formatThreadStatusLabel('WAITING')).toBe('等待异步结果')
    expect(formatThreadStatusLabel('IDLE')).toBe('空闲')
  })

  it('classifies exit pending and every non-idle status without treating it as idle', () => {
    // 测试意图：EXIT_PENDING 是显式退出待确认事实，所有非 IDLE 状态都仍有待收敛工作。
    expect(isExitPendingStatus('EXIT_PENDING')).toBe(true)
    expect(isExitPendingStatus('RUNNING')).toBe(false)
    expect(isThreadActiveStatus('EXIT_PENDING')).toBe(true)
    expect(isThreadActiveStatus('RUNNING')).toBe(true)
    expect(isThreadActiveStatus('WAITING')).toBe(true)
    expect(isThreadActiveStatus('IDLE')).toBe(false)
    expect(isThreadActiveStatus(undefined)).toBe(false)
  })

  // 缺失或无效窗口不能制造上下文占用事实；用量摘要仍应稳定显示。
  it.each([undefined, 0, -1, NaN, Infinity])('omits invalid context window %s', (contextWindow) => {
    const model = buildThreadStatusModel({ contextWindow }, t)
    expect(model.segments.map((segment) => segment.key)).toEqual(['environment', 'usage'])
  })

  // 上下文比例使用 ctx 与大写 K，且小于千位时不加 K。
  it.each([
    [999, '999'],
    [1000, '1.0K'],
    [10000, '10K'],
    [272000, '272K'],
    [1000000, '1.0M'],
  ])('formats context window %s as %s', (contextWindow, text) => {
    const context = buildThreadStatusModel({ contextWindow }, t).segments
      .find((segment) => segment.key === 'context')
    expect(context?.text).toBe(`ctx —/${text}`)
  })

  it('formats context ratio identically with exact ctx and uppercase K in zh-CN and en-US', () => {
    try {
      setLocale('zh-CN')
      const zh = buildThreadStatusModel({
        contextWindow: 272_000,
        branchUsage: { ...EMPTY_USAGE, contextInputTokens: 11_000 },
      }, t).segments.find((segment) => segment.key === 'context')
      expect(zh?.text).toBe('ctx 11K/272K')

      const zhSmall = buildThreadStatusModel({
        contextWindow: 999,
        branchUsage: { ...EMPTY_USAGE, contextInputTokens: 500 },
      }, t).segments.find((segment) => segment.key === 'context')
      expect(zhSmall?.text).toBe('ctx 500/999')

      setLocale('en-US')
      const en = buildThreadStatusModel({
        contextWindow: 272_000,
        branchUsage: { ...EMPTY_USAGE, contextInputTokens: 11_000 },
      }, t).segments.find((segment) => segment.key === 'context')
      expect(en?.text).toBe('ctx 11K/272K')
    } finally {
      setLocale('zh-CN')
    }
  })

  // 上下文占用：已知/未知必须区分，且只使用最近一次调用的估计，绝不用累计输入冒充
  it('labels the context occupancy estimate and its unknown state', () => {
    const known = buildThreadStatusModel({
      contextWindow: 128_000,
      branchUsage: { ...EMPTY_USAGE, contextInputTokens: 61 },
    }, t).segments.find((segment) => segment.key === 'context')
    expect(known?.title).toBe('上下文占用，最近一次模型调用估算：约 61 / 128000 tokens')

    const unknown = buildThreadStatusModel({ contextWindow: 128_000 }, t).segments
      .find((segment) => segment.key === 'context')
    expect(unknown?.title).toBe('上下文占用：尚未测量，上限 128000 tokens')
  })

  // hover：完整数字 + 全称字段（含推理），无冗余的累计标题；主行保持紧凑
  it('builds a full-number readout without a redundant cumulative title', () => {
    const usage = buildThreadStatusModel({
      contextWindow: 128_000,
      branchUsage: {
        input: 30,
        output: 9,
        cacheRead: 14,
        cacheWrite: 17,
        reasoning: 4,
        providerTotal: 70,
        cost: { currency: 'USD', amount: '0.500000000000' },
        decodeTokens: 9,
        decodeDurationMillis: 500,
        contextInputTokens: 61,
      },
    }, t).segments.find((segment) => segment.key === 'usage')

    expect(usage?.text).toBe('↑30 · ↓9 · R14 · W17 · $0.5 · cache 22.95% · 18 tok/s')
    expect(usage?.title).toBe(
      [
        '未缓存输入：30 tokens；输出：9 tokens；推理：4 tokens',
        '缓存读取：14 tokens；缓存写入：17 tokens',
        '估算费用：$0.5；缓存命中率：22.95%；生成速度：18 tok/s',
      ].join('\n'),
    )
    expect(usage?.title).not.toContain('累计')
  })

  // 缺费用与速率不可显示 0；hover 仍区分未计量的事实。
  it('displays no-data for missing cost and speed metrics while preserving real zero', () => {
    const usage = buildThreadStatusModel({
      branchUsage: { ...EMPTY_USAGE, contextInputTokens: 0 },
    }, t).segments.find((segment) => segment.key === 'usage')

    expect(usage?.text).toBe('↑0 · ↓0 · R0 · W0 · — · cache 0.00% · — tok/s')
    expect(usage?.title).toContain('估算费用：—；缓存命中率：—；生成速度：— tok/s')
  })

  it.each([undefined, null, -1, NaN, Infinity])(
    'marks a missing or invalid context estimate as unknown: %s',
    (contextInputTokens) => {
      const branchUsage = { ...EMPTY_USAGE, input: 100, contextInputTokens }
      const context = buildThreadStatusModel({ contextWindow: 256_000, branchUsage }, t)
        .segments.find((segment) => segment.key === 'context')

      expect(context?.text).toBe('ctx —/256K')
      expect(branchUsage.contextInputTokens).toBe(contextInputTokens)
    },
  )
})

/** 单回合 hover 与 Footer 累计共用同一份详情格式化，必须逐字一致。 */
describe('turn usage details', () => {
  const usage = {
    input: 1200,
    output: 340,
    cacheRead: 0,
    cacheWrite: 0,
    reasoning: 7,
    providerTotal: 1547,
    cost: { currency: 'USD', amount: '0.001200000000' } as UsageCost,
    decodeTokens: 347,
    decodeDurationMillis: 1000,
  }

  it('reads out full numbers and long field names without the compact legend', () => {
    const title = formatUsageDetails(usage, t)

    expect(title.split('\n')).toEqual([
      '未缓存输入：1200 tokens；输出：340 tokens；推理：7 tokens',
      '缓存读取：0 tokens；缓存写入：0 tokens',
      '估算费用：$0.0012；缓存命中率：0.00%；生成速度：347 tok/s',
    ])
    // 紧凑图例（↑↓R W $ cache tok/s）不参与 hover 读数。
    expect(title).not.toContain('↑')
  })

  it('marks absent cost and speed samples as no-data instead of zero', () => {
    const title = formatUsageDetails(
      { ...usage, cost: null, decodeTokens: 0, decodeDurationMillis: 0 },
      t,
    )

    expect(title).toContain('估算费用：—；缓存命中率：0.00%；生成速度：— tok/s')
    expect(title).not.toContain('$0')
  })

  it('marks absent reasoning as no-data instead of null', () => {
    const title = formatUsageDetails(
      { ...usage, reasoning: null },
      t,
    )

    expect(title).toContain('推理：— tokens')
    expect(title).not.toContain('null')
  })

  it('distinguishes unknown English details from a valid zero-speed sample', () => {
    // hover 的未知用量和真实零样本均使用 catalog，而不是测试翻译桩。
    try {
      setLocale('en-US')
      const unknown = formatUsageDetails({
        input: null, output: null, cacheRead: null, cacheWrite: null,
        reasoning: null, providerTotal: null, cost: null,
      }, t)
      expect(unknown.split('\n')).toEqual([
        'Uncached input: — tokens; output: — tokens; reasoning: — tokens',
        'Cache read: — tokens; write: — tokens',
        'Estimated cost: —; cache hit rate: —; generation speed: — tok/s',
      ])
      const zero = formatUsageDetails({
        ...usage, cost: { currency: 'USD', amount: '0' }, decodeTokens: 0, decodeDurationMillis: 1000,
      }, t)
      expect(zero).toContain('Estimated cost: $0; cache hit rate: 0.00%; generation speed: 0 tok/s')
    } finally {
      setLocale('zh-CN')
    }
  })

  it('formats a quarter cache hit rate with two decimals', () => {
    const title = formatUsageDetails(
      { ...usage, input: 150, cacheRead: 50, cacheWrite: 0 },
      t,
    )

    expect(title).toContain('缓存命中率：25.00%；')
  })
})
