import { describe, expect, it } from 'vitest'
import { aggregateEntryUsage } from '@/features/thread/runtime/thread-timeline/turn-usage'
import type { HarnessSessionEntryDTO } from '@/shared/api/generated/contracts'

/**
 * aggregateEntryUsage 只从全部 Entry 事实（ASSISTANT assistantMetadata + usageCost 读取投影）派生，
 * 不依赖对话消息、卡片 visible、TURN_END 投影或任何 flag；compaction 等隐藏内容里真实发生的
 * token/费用同样进入累计。费用按精确十进制求和，缺失/跨币种不伪造完整总额。
 */
function canonicalUsage(usage: Record<string, number> | null): Record<string, number> | null {
  if (usage == null || Object.keys(usage).length === 0) {
    return null
  }
  return {
    inputTokens: 0,
    outputTokens: 0,
    cacheReadTokens: 0,
    cacheWriteTokens: 0,
    ...usage,
  }
}

function assistantEntry(
  entryId: string,
  usage: Record<string, number>,
  usageCost?: { currency: string; amount: string; estimated: boolean } | null,
  entryType: HarnessSessionEntryDTO['entryType'] = 'MESSAGE',
): HarnessSessionEntryDTO {
  const norm = canonicalUsage(usage)
  return {
    entryId,
    sessionId: 's1',
    parentEntryId: null,
    entryType,
    payload: {
      message: { role: 'ASSISTANT', contents: [{ type: 'text', text: 'ok' }] },
      ...(norm != null ? { assistantMetadata: { usage: norm } } : {}),
    },
    createdAt: 1785232800000,
    usageCost: usageCost ?? null,
  }
}

function otherEntry(entryId: string, entryType: HarnessSessionEntryDTO['entryType']): HarnessSessionEntryDTO {
  return {
    entryId,
    sessionId: 's1',
    parentEntryId: null,
    entryType,
    payload: { reason: 'USER_MESSAGE' },
    createdAt: 1785232740000,
    usageCost: null,
  }
}

/** COMPACTION 结果 Entry：canonical shape 的 summaryText + 可空 assistantMetadata。 */
function compactionEntry(
  entryId: string,
  usage: Record<string, number> | null,
  usageCost?: { currency: string; amount: string; estimated: boolean } | null,
): HarnessSessionEntryDTO {
  const norm = canonicalUsage(usage)
  return {
    entryId,
    sessionId: 's1',
    parentEntryId: null,
    entryType: 'COMPACTION',
    payload: {
      summaryText: 'summarized',
      assistantMetadata: norm == null ? null : { stopReason: 'COMPLETE', usage: norm },
    },
    createdAt: 1785232800000,
    usageCost: usageCost ?? null,
  }
}

describe('aggregateEntryUsage', () => {
  it('returns null when no Entry carries usage facts', () => {
    expect(aggregateEntryUsage([])).toBeNull()
    expect(aggregateEntryUsage([
      otherEntry('turn-1', 'TURN_START'),
      assistantEntry('assistant-1', {}),
    ])).toBeNull()
  })

  it('sums every model call across the whole branch', () => {
    const aggregated = aggregateEntryUsage([
      otherEntry('turn-1', 'TURN_START'),
      assistantEntry('assistant-1', {
        inputTokens: 10, outputTokens: 8, cacheReadTokens: 3, cacheWriteTokens: 4,
        reasoningTokens: 5, providerTotalTokens: 24,
      }, { currency: 'USD', amount: '0.125000000000', estimated: false }),
      otherEntry('end-1', 'TURN_END'),
      otherEntry('turn-2', 'TURN_START'),
      assistantEntry('assistant-2', {
        inputTokens: 20, outputTokens: 20, cacheReadTokens: 11, cacheWriteTokens: 13,
        reasoningTokens: 17, providerTotalTokens: 68,
      }, { currency: 'USD', amount: '0.375000000000', estimated: false }),
    ])

    expect(aggregated).toMatchObject({
      input: 30,
      output: 28,
      cacheRead: 14,
      cacheWrite: 17,
      reasoning: 22,
      providerTotal: 92,
      decodeTokens: null,
      decodeDurationMillis: null,
    })
    // 精确十进制求和：0.125 + 0.375 必须正好等于 0.5，无浮点残差
    expect(aggregated?.cost).toEqual({ currency: 'USD', amount: '0.5' })
  })

  // 压缩协调区间的真实 usage 由结果 Entry 的 canonical assistantMetadata 承载：同样不能因隐藏内容漏计，也不计为模型步骤
  it('includes model usage recorded on a compaction result entry without counting a model step', () => {
    const aggregated = aggregateEntryUsage([
      otherEntry('compact-start', 'COMPACTION_START'),
      compactionEntry(
        'compaction-1',
        { inputTokens: 1000, outputTokens: 100, providerTotalTokens: 1100 },
        { currency: 'USD', amount: '1.5', estimated: false },
      ),
      otherEntry('compact-end', 'COMPACTION_END'),
      assistantEntry('assistant-real', {
        inputTokens: 10, outputTokens: 1, providerTotalTokens: 11,
      }, { currency: 'USD', amount: '0.25', estimated: false }),
    ])
    expect(aggregated).toMatchObject({ input: 1010, output: 101, providerTotal: 1111 })
    expect(aggregated?.cost).toEqual({ currency: 'USD', amount: '1.75' })
  })

  // 纯摘要（无 metadata）没有真实模型用量：既不计价也不伪造 0，也不产生模型步骤缺失计数
  it('ignores a compaction result without canonical metadata', () => {
    expect(aggregateEntryUsage([
      otherEntry('compact-start', 'COMPACTION_START'),
      compactionEntry('compaction-1', null),
      otherEntry('compact-end', 'COMPACTION_END'),
    ])).toBeNull()
  })

  // 亚微级费用必须精确保留：先 sum 后 round，绝不在中间截断
  it('preserves sub-micro cost precision before formatting', () => {
    const aggregated = aggregateEntryUsage([
      assistantEntry('a', { inputTokens: 1, providerTotalTokens: 1 }, { currency: 'USD', amount: '0.0000004', estimated: false }),
      assistantEntry('b', { inputTokens: 1, providerTotalTokens: 1 }, { currency: 'USD', amount: '0.0000005', estimated: false }),
    ])
    expect(aggregated?.cost).toEqual({ currency: 'USD', amount: '0.0000009' })
  })

  // 缺失定价或跨币种：不给误导性的完整总额，也不伪造成 $0
  it('keeps known prices and separates currencies', () => {
    const usd = assistantEntry('a', { inputTokens: 1 }, { currency: 'USD', amount: '0.1', estimated: false })
    const unpriced = assistantEntry('b', { inputTokens: 1 })
    const eur = assistantEntry('c', { inputTokens: 1 }, { currency: 'EUR', amount: '0.1', estimated: false })

    expect(aggregateEntryUsage([usd, unpriced])?.cost).toEqual({ currency: 'USD', amount: '0.1' })
    expect(aggregateEntryUsage([usd, eur])?.costs).toEqual([{ currency: 'USD', amount: '0.1' }, { currency: 'EUR', amount: '0.1' }])
    // 全部无定价时整体 cost 仍为 null（不是 0）
    expect(aggregateEntryUsage([unpriced])?.cost).toBeNull()
  })

  // 测速样本按 token/duration 分子分母加权累加，无样本项不参与；上下文取最新调用
  it('weights speed samples and takes the latest context estimate', () => {
    const withSpeed = (entryId: string, input: number, tokens: number, millis: number): HarnessSessionEntryDTO => ({
      ...assistantEntry(entryId, { inputTokens: input, outputTokens: tokens, reasoningTokens: 0, providerTotalTokens: input + tokens }),
      payload: {
        message: { role: 'ASSISTANT', contents: [{ type: 'text', text: 'ok' }] },
        assistantMetadata: {
          usage: { inputTokens: input, outputTokens: tokens, cacheReadTokens: 0, cacheWriteTokens: 0 },
          decodeDurationMillis: millis,
        },
      },
    })

    const aggregated = aggregateEntryUsage([
      withSpeed('a', 100, 50, 1000), // 50 tok/s
      withSpeed('b', 200, 120, 2000), // 60 tok/s
      assistantEntry('c', { inputTokens: 50, outputTokens: 10 }), // 无测速样本
    ])
    // 加权总速率 = (50 + 120) / (1000 + 2000) * 1000 = 56.67 -> 57
    expect(aggregated?.decodeTokens).toBe(170)
    expect(aggregated?.decodeDurationMillis).toBe(3000)
    expect(aggregated?.contextInputTokens).toBe(50)
  })

  it('ignores non-assistant and non-message entries', () => {
    expect(aggregateEntryUsage([
      otherEntry('root', 'ROOT'),
      otherEntry('turn-1', 'TURN_START'),
      otherEntry('end-1', 'TURN_END'),
      otherEntry('compaction-1', 'COMPACTION'),
    ])).toMatchObject({ input: null, missingSteps: 1 })
  })

  it('sums known reasoning and provider totals', () => {
    const known = assistantEntry('a', {
      inputTokens: 10, outputTokens: 5, cacheReadTokens: 0, cacheWriteTokens: 0,
      reasoningTokens: 2, providerTotalTokens: 17,
    })
    const unknown = assistantEntry('b', {
      inputTokens: 20, outputTokens: 10, cacheReadTokens: 0, cacheWriteTokens: 0,
    })
    const aggregated = aggregateEntryUsage([known, unknown])
    expect(aggregated?.reasoning).toBe(2)
    expect(aggregated?.providerTotal).toBe(17)
  })

  // 定向用例：无 metadata 人工消息不计入，不污染真实用量
  it('does not count manual assistant messages without assistantMetadata', () => {
    const manualOnly = aggregateEntryUsage([
      otherEntry('turn-1', 'TURN_START'),
      {
        entryId: 'manual-1',
        sessionId: 's1',
        parentEntryId: null,
        entryType: 'MESSAGE',
        payload: {
          message: { role: 'ASSISTANT', contents: [{ type: 'text', text: '人工消息' }] },
        },
        createdAt: 1785232800000,
        usageCost: null,
      },
      otherEntry('end-1', 'TURN_END'),
    ])
    // 全新无调用返回 null
    expect(manualOnly).toMatchObject({ input: null, missingSteps: 1 })

    const mixed = aggregateEntryUsage([
      otherEntry('turn-1', 'TURN_START'),
      assistantEntry('assistant-real', {
        inputTokens: 50, outputTokens: 10, cacheReadTokens: 0, cacheWriteTokens: 0,
      }, { currency: 'USD', amount: '0.01', estimated: false }),
      {
        entryId: 'manual-1',
        sessionId: 's1',
        parentEntryId: null,
        entryType: 'MESSAGE',
        payload: {
          message: { role: 'ASSISTANT', contents: [{ type: 'text', text: '人工消息' }] },
        },
        createdAt: 1785232810000,
        usageCost: null,
      },
      otherEntry('end-1', 'TURN_END'),
    ])
    // 人工消息不污染已有事实
    expect(mixed).toMatchObject({
      input: 50,
      output: 10,
      cost: { currency: 'USD', amount: '0.01' },
    })
  })

  // 定向用例：有模型 metadata 缺 usage 时双向顺序均传播未知，且与全新无调用（null）不同
  it('keeps known partial usage and independent costs in either order', () => {
    const known = assistantEntry('known', {
      inputTokens: 100, outputTokens: 50, cacheReadTokens: 0, cacheWriteTokens: 0,
    }, { currency: 'USD', amount: '0.05', estimated: false })

    const unknown: HarnessSessionEntryDTO = {
      entryId: 'unknown',
      sessionId: 's1',
      parentEntryId: null,
      entryType: 'MESSAGE',
      payload: {
        message: { role: 'ASSISTANT', contents: [{ type: 'text', text: '模型调用输出' }] },
        assistantMetadata: {}, // 显式空 metadata 不是人工消息
      },
      createdAt: 1785232850000,
      usageCost: { currency: 'USD', amount: '0.02', estimated: false },
    }

    // 1. 单独调用未知：返回全 unknown TurnUsage 对象，绝非 null（与全新无调用区分），也非 0
    const singleUnknown = aggregateEntryUsage([unknown])
    expect(singleUnknown).not.toBeNull()
    expect(singleUnknown).toMatchObject({ input: null, output: null, cost: { currency: 'USD', amount: '0.02' } })
    for (const entries of [[known, unknown], [unknown, known]]) {
      expect(aggregateEntryUsage(entries)).toMatchObject({ input: 100, output: 50, cacheRead: 0, cacheWrite: 0, cost: { currency: 'USD', amount: '0.07' } })
    }
  })

  // 定向用例：已知费用未知 reasoning 在 branch 上精确累计
  it('retains branch cost when model call has known cost but unknown reasoning', () => {
    const e1: HarnessSessionEntryDTO = {
      entryId: 'e1',
      sessionId: 's1',
      parentEntryId: null,
      entryType: 'MESSAGE',
      payload: {
        message: { role: 'ASSISTANT', contents: [{ type: 'text', text: 'hi' }] },
        assistantMetadata: {
          usage: { inputTokens: 50, outputTokens: 20, cacheReadTokens: 0, cacheWriteTokens: 0, reasoningTokens: null },
        },
      },
      createdAt: 1785232800000,
      usageCost: { currency: 'USD', amount: '0.005', estimated: false },
    }
    const e2 = assistantEntry('e2', {
      inputTokens: 50, outputTokens: 20, cacheReadTokens: 0, cacheWriteTokens: 0,
      reasoningTokens: 10,
    }, { currency: 'USD', amount: '0.002', estimated: false })

    const total = aggregateEntryUsage([e1, e2])
    expect(total?.cost).toEqual({ currency: 'USD', amount: '0.007' })
    expect(total?.reasoning).toBe(10) // reasoning 未知传播
    expect(total?.input).toBe(100)
    expect(total?.output).toBe(40)
  })
})

it('tracks missing steps and excluded jobs without deriving a context window from entries', () => {
  const result = aggregateEntryUsage([
    { ...otherEntry('start', 'TURN_START'), payload: { contextWindow: 1000 } },
    assistantEntry('known', { inputTokens: 100, outputTokens: 10 }),
    otherEntry('end', 'TURN_END'), otherEntry('start2', 'TURN_START'), otherEntry('end2', 'TURN_END'),
    { ...otherEntry('notification', 'NOTIFICATION'), payload: { kind: 'JOB_RESULT' } },
  ])
  expect(result).toMatchObject({ input: 100, output: 10, missingSteps: 1, excludesJobs: true })
  expect(result?.contextWindow).toBeUndefined()
})

it.each([
  [{ kind: 'job.started', jobId: '101', jobKind: 'SHELL', title: 'Build', deadlineAt: 1785232860000 }, true],
  [{ exitCode: 0 }, false],
] as const)('marks excluded jobs from tool results alone: %j', (details, excludesJobs) => {
  const content = { type: 'tool_result', toolName: 'shell', toolCallId: 'c1', contents: [], detailsJson: JSON.stringify(details) }
  const total = aggregateEntryUsage([
    { ...assistantEntry('1', { inputTokens: 10, outputTokens: 5 }, { amount: '1', currency: 'USD', estimated: false }), sessionId: '3' },
    { ...otherEntry('2', 'MESSAGE'), sessionId: '3', payload: { message: { role: 'TOOL', contents: [content] } } },
  ])
  expect(total).toMatchObject({ input: 10, output: 5, cost: { amount: '1', currency: 'USD' }, excludesJobs })
})
