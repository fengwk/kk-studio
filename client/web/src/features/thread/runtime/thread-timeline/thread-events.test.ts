import { describe, expect, it } from 'vitest'
import { snapshotToolStream } from '@/features/thread/runtime/thread-realtime/tool-stream'
import type { EntryType } from '@/shared/api/contracts/ai-runtime'
import type { ThreadEventRecord } from './thread-events'
import { buildThreadEventTimeline } from '@/test-support/thread-events.fixture'
import { eventStatusText } from '@/features/thread/runtime/thread-timeline/thread-events-types'
import type {
  RealtimeModelStream,
} from '@/features/thread/runtime/thread-realtime/model-stream'
import { ENTRY_TYPE_VALUES, type HarnessActiveAssistantOutputDTO, type HarnessBranchSettingsDTO, type HarnessGenerationFailureDTO, type HarnessSessionEntryDTO, type ToolInvocationDTO } from '@/shared/api/generated/contracts'
import type { GenerationStatus } from '@/shared/api/generated/contracts'
import { translate } from '@/shared/i18n'

/**
 * Event 投影矩阵（冻结方案）：每个 durable Entry 恰好一条 ThreadEventRecord；
 * 全部 kind/status、turnNumber/turnStartEntryId 线性跟踪、TURN_END 携带该 Turn
 * Assistant metadata 的完整 usage/cost、活跃 invocation synthetic 的物化消失、
 * 跨 Turn 同 identity 不误去重。
 */

function entry(
  entryId: string,
  entryType: EntryType,
  payload: Record<string, unknown>,
  createdAt = 1785232800000,
): HarnessSessionEntryDTO {
  return {
    entryId,
    sessionId: 's1',
    parentEntryId: null,
    entryType,
    payload,
    createdAt,
    usageCost: null,
  }
}

function messagePayload(role: string, contents: Array<Record<string, unknown>>, metadata?: unknown) {
  const payload: Record<string, unknown> = { message: { role, contents } }
  if (metadata !== undefined) {
    payload.assistantMetadata = metadata
  }
  return payload
}

/** 当前 generation 的公共活跃输出快照：只有 typed 字段，没有 Provider 原始 JSON。 */
function activeAssistantOutput(
  status: GenerationStatus,
  attempt: number,
  overrides: Partial<HarnessActiveAssistantOutputDTO> = {},
): HarnessActiveAssistantOutputDTO {
  return {
    generationId: 'model-1',
    turnStartEntryId: 'turn-1',
    requestHeadEntryId: 'head-1',
    status,
    attempt,
    sequence: '0',
    contents: [],
    error: null,
    resultEntryId: null,
    createdAt: 1785232800000,
    updatedAt: 1785232800000,
    ...overrides,
  }
}

function generationFailure(
  overrides: Partial<HarnessGenerationFailureDTO> = {},
): HarnessGenerationFailureDTO {
  return {
    generationId: 'model-1',
    turnStartEntryId: 'turn-1',
    requestHeadEntryId: 'head-1',
    attempt: 1,
    sequence: '3',
    text: 'partial answer',
    thinking: 'partial thinking',
    errorCode: 'TRANSIENT',
    errorMessage: 'try later',
    failedAt: 1785232800000,
    retryAt: 1785232805000,
    ...overrides,
  }
}

function toolInvocation(overrides: Partial<ToolInvocationDTO> = {}): ToolInvocationDTO {
  return {
    id: 'inv-1',
    threadId: 'thread-1',
    turnStartEntryId: 'turn-1',
    assistantEntryId: 'assistant-1',
    callIndex: 0,
    status: 'RUNNING',
    attempt: 1,
    toolCallId: 'call-1',
    queuedBehindToolCallId: null,
    toolName: 'shell',
    rendererKey: 'shell',
    environmentId: null,
    requiredEnvironmentId: null,
    waitingForEnvironment: false,
    requiredEnvironmentName: null,
    environmentWaitFreshnessAt: null,
    argumentsJson: '{"command":"ls"}',
    approval: null,
    result: null,
    error: null,
    createdAt: 1785232800000,
    updatedAt: 1785232800000,
    ...overrides,
  }
}

function modelStream(overrides: Partial<RealtimeModelStream> = {}): RealtimeModelStream {
  return {
    threadId: 'thread-1',
    invocationId: 'model-1',
    attempt: 2,
    sequence: 9,
    text: 'hello',
    thinking: '',
    toolCalls: [],
    createdAt: Date.parse('2026-07-28T10:00:06Z'),
    status: 'streaming',
    ...overrides,
  }
}

function build(
  entries: HarnessSessionEntryDTO[],
  overrides: Partial<Parameters<typeof buildThreadEventTimeline>[0]> = {},
): ThreadEventRecord[] {
  return buildThreadEventTimeline({
    entries,
    activeAssistantOutput: null,
    toolInvocations: [],
    ...overrides,
  })
}

describe('buildThreadEventTimeline', () => {
  it.each(ENTRY_TYPE_VALUES)('%s is projected without falling through to unknown', (entryType) => {
    const payload: Record<string, unknown> = {
      message: { role: 'USER', contents: [{ type: 'text', text: 'input' }] },
    }
    if (entryType === 'MODEL_ATTEMPT_FAILURE') {
      Object.assign(payload, {
        attempt: { attempt: 1, sequence: 0, text: 'partial', thinking: '' },
        error: { code: 'TRANSIENT', message: 'failed' },
        retryAt: '2026-01-01T00:00:05Z',
      })
    }
    const [record] = build([entry(`entry-${entryType}`, entryType, payload)])
    expect(record).toBeDefined()
    expect(record?.kind).not.toBe('UNKNOWN_ENTRY')
    if (entryType === 'SYSTEM') {
      expect(record).toMatchObject({ kind: 'SYSTEM', title: 'SYSTEM' })
    }
    if (entryType === 'NATIVE_COMPACTION') {
      expect(record).toMatchObject({ kind: 'NATIVE_COMPACTION', title: 'NATIVE_COMPACTION' })
    }
    if (entryType === 'STOP') {
      expect(record).toMatchObject({ kind: 'STOP', title: 'STOP', status: 'stopped' })
    }
  })
  it('summarizes SYSTEM section and tool changes instead of exposing its payload as the summary', () => {
    const [event] = build([entry('system-delta', 'SYSTEM', {
      sections: [{ name: 'updated', bytes: 7 }],
      removedSections: ['removed'],
      addedTools: [{ name: 'added' }],
      removedTools: ['deleted'],
      addedHostedTools: [{ name: 'hosted' }],
      removedHostedTools: ['unhosted'],
    })])

    expect(event?.kind).toBe('SYSTEM')
    expect(event?.summary).toContain(translate('ai.runtime.event.system.sectionUpdated', { name: 'updated' }))
    expect(event?.summary).toContain(translate('ai.runtime.event.system.sectionRemoved', { name: 'removed' }))
    expect(event?.summary).toContain(translate('ai.runtime.event.system.toolAdded', { name: 'added' }))
    expect(event?.summary).toContain(translate('ai.runtime.event.system.toolRemoved', { name: 'deleted' }))
    expect(event?.summary).toContain(translate('ai.runtime.event.system.hostedToolAdded', { name: 'hosted' }))
    expect(event?.summary).toContain(translate('ai.runtime.event.system.hostedToolRemoved', { name: 'unhosted' }))
  })

  it('projects every durable Entry kind exactly once with turn identity and valid rawJson', () => {
    const entries: HarnessSessionEntryDTO[] = [
      entry('root-1', 'ROOT', {}),
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('user-1', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'hi' }])),
      entry('custom-message-1', 'CUSTOM_MESSAGE', {
        message: { role: 'USER', contents: [{ type: 'text', text: 'custom' }] },
      }),
      entry('fail-1', 'MODEL_ATTEMPT_FAILURE', {
        attempt: { attempt: 1, sequence: 2, text: 'p', thinking: '' },
        error: { code: 'TRANSIENT', message: 'boom' },
        retryAt: '2026-07-28T10:00:05Z',
      }),
      entry('error-1', 'ASSISTANT_ERROR', { error: { message: 'failed' } }),
      entry('aborted-1', 'ASSISTANT_ABORTED', {
        message: { role: 'ASSISTANT', contents: [{ type: 'text', text: 'partial' }] },
      }),
      entry('end-1', 'TURN_END', { outcome: 'COMPLETED', reason: null }),
      entry('compact-start', 'COMPACTION_START', {
        compaction: { mode: 'SUMMARY', trigger: 'THRESHOLD', cutEntryId: 'root-1' },
      }),
      entry('compact-1', 'COMPACTION', { summaryText: 'summary' }),
      entry('compact-end', 'COMPACTION_END', {
        compactionStartEntryId: 'compact-start', outcome: 'COMPLETED', continueModel: true, reason: null,
      }),
      entry('settings-1', 'SETTINGS', {
        settings: {
          agentName: 'JIJI',
          execution: { driver: 'builtin', settings: { modelName: 'glm-5.3-flash', variant: 'high' } },
        },
        ownerThreadId: 't1',
      }),
      entry('system-1', 'SYSTEM', { baseline: true, sections: [{ name: 'base', bytes: 11 }] }),
      entry('native-compact-1', 'NATIVE_COMPACTION', {
        trigger: 'CONTEXT_LIMIT', preTokens: 100, postTokens: 40,
        cumulativeDroppedTokens: 60, durationMs: 12,
      }),
      entry('unknown-1', 'UNKNOWN_TYPE' as EntryType, {}),
    ]

    const events = build(entries)

    expect(events.map((event) => event.id)).toEqual([
      'entry:root-1',
      'entry:turn-1',
      'entry:user-1',
      'entry:custom-message-1',
      'entry:fail-1',
      'entry:error-1',
      'entry:aborted-1',
      'entry:end-1',
      'entry:compact-start',
      'entry:compact-1',
      'entry:compact-end',
      'entry:settings-1',
      'entry:system-1',
      'entry:native-compact-1',
      'entry:unknown-1',
    ])
    // 每个 durable Entry 恰好一条记录。
    expect(events).toHaveLength(entries.length)
    expect(events.map((event) => event.kind)).toEqual([
      'ROOT',
      'TURN_START',
      'USER_MESSAGE',
      'CUSTOM_MESSAGE',
      'MODEL_ATTEMPT_FAILURE',
      'ASSISTANT_ERROR',
      'ASSISTANT_ABORTED',
      'TURN_END',
      'COMPACTION_START',
      'COMPACTION',
      'COMPACTION_END',
      'SETTINGS',
      'SYSTEM',
      'NATIVE_COMPACTION',
      'UNKNOWN_ENTRY',
    ])
    expect(events[12]?.summary).toContain(translate('ai.runtime.event.system.baseline', { sections: 'base' }))
    expect(events[13]?.summary).toContain(translate('ai.runtime.event.nativeCompaction.tokens', {
      before: '100',
      after: '40',
    }))
    expect(events[13]?.summary).toContain(translate('ai.runtime.event.nativeCompaction.dropped', { count: '60' }))
    expect(events.map((event) => event.status)).toEqual([
      'completed',
      'completed',
      'completed',
      'completed',
      'failed',
      'failed',
      'stopped',
      'completed',
      'completed',
      'completed',
      'completed',
      'completed',
      'completed',
      'completed',
      'completed',
    ])
    // 线性扫描：ROOT 在第一个 TURN_START 之前 → turn 0；压缩协调区间不是模型回合 → turn 0；
    // 回合后的 SYSTEM 等下一轮（此处无下一轮 → 0），其余模型回合内记录都在 turn 1。
    expect(events[0]!.turnNumber).toBe(0)
    expect(events[0]!.turnStartEntryId).toBeNull()
    for (const index of [8, 9, 10, 12]) {
      expect(events[index]).toMatchObject({ turnNumber: 0, turnStartEntryId: null })
    }
    for (const event of events.filter((_, index) => ![0, 8, 9, 10, 12].includes(index))) {
      expect(event.turnNumber).toBe(1)
      expect(event.turnStartEntryId).toBe('turn-1')
    }
    expect(events.map((event) => event.title)).toEqual([
      'ROOT',
      'TURN_START',
      'USER',
      'USER',
      'MODEL_ATTEMPT_FAILURE',
      'ASSISTANT_ERROR',
      'ASSISTANT_ABORTED',
      'TURN_END',
      'COMPACTION_START',
      'COMPACTION',
      'COMPACTION_END',
      'SETTINGS',
      'SYSTEM',
      'NATIVE_COMPACTION',
      '未知条目：UNKNOWN_TYPE',
    ])
    expect(events[2]!.summary).toBe(JSON.stringify(messagePayload('USER', [{ type: 'text', text: 'hi' }])))
    expect(JSON.parse(events[2]!.rawJson!)).toEqual(messagePayload('USER', [{ type: 'text', text: 'hi' }]))
    for (const event of events) {
      expect(() => JSON.parse(event.rawJson!)).not.toThrow()
    }
  })

  it('keeps compaction span usage out of model turn usage and turn numbering', () => {
    const meta = (inputTokens: number, outputTokens: number) => ({
      assistantMetadata: {
        usage: {
          inputTokens, outputTokens, cacheReadTokens: 0, cacheWriteTokens: 0,
          reasoningTokens: 0, providerTotalTokens: inputTokens + outputTokens,
        },
      },
    })
    const events = build([
      entry('t1', 'TURN_START', { reason: 'INPUT' }),
      entry('a1', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: 'one' }], meta(10, 5).assistantMetadata)),
      entry('e1', 'TURN_END', { turnStartEntryId: 't1', outcome: 'COMPLETED' }),
      entry('cs', 'COMPACTION_START', {
        compaction: { mode: 'SUMMARY', trigger: 'USER_REQUEST', cutEntryId: 'e1' },
        controlId: '193',
      }),
      entry('sum', 'COMPACTION', {
        summaryText: 'done summary', ...meta(100, 50),
      }),
      entry('ce', 'COMPACTION_END', {
        compactionStartEntryId: 'cs', outcome: 'COMPLETED', continueModel: true, reason: null,
      }),
      entry('t2', 'TURN_START', { reason: 'INPUT' }),
      entry('a2', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: 'two' }], meta(7, 3).assistantMetadata)),
      entry('e2', 'TURN_END', { turnStartEntryId: 't2', outcome: 'COMPLETED' }),
    ])

    const byId = (id: string) => events.find((record) => record.id === `entry:${id}`)!
    for (const id of ['cs', 'sum', 'ce']) {
      expect(byId(id)).toMatchObject({ turnNumber: 0, turnStartEntryId: null })
    }
    expect(byId('t2').turnNumber).toBe(2)
    const inputOf = (record: (typeof events)[number]) =>
      record.details.find((row) => row.label === translate('ai.runtime.event.detail.input'))?.value
    expect(inputOf(byId('ce'))).toBe('100')
    expect(inputOf(byId('e1'))).toBe('10')
    expect(inputOf(byId('e2'))).toBe('7')
    const rawStart = JSON.parse(byId('cs').rawJson!) as Record<string, unknown>
    expect(rawStart.controlId).toBe('193')
    expect(rawStart).not.toHaveProperty('identity')
  })

  it('classifies MESSAGE roles into USER_MESSAGE / ASSISTANT_MESSAGE / TOOL_CALL / TOOL_RESULT / CUSTOM_MESSAGE', () => {
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('user-1', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'prompt' }])),
      entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: 'reply' }])),
      entry('assistant-tool-1', 'MESSAGE', messagePayload('ASSISTANT', [
        { type: 'text', text: 'running' },
        { type: 'tool_call', toolCallId: 'call-1', toolName: 'shell', rendererKey: 'shell', argumentsJson: '{"command":"ls"}' },
      ])),
      entry('tool-1', 'MESSAGE', messagePayload('TOOL', [
        { type: 'tool_result', toolCallId: 'call-1', toolName: 'shell', rendererKey: 'shell', contents: [{ type: 'text', text: 'ok' }] },
      ])),
      entry('system-1', 'MESSAGE', messagePayload('SYSTEM', [{ type: 'text', text: 'system note' }])),
      entry('weird-1', 'MESSAGE', messagePayload('SOMETHING', [{ type: 'text', text: 'odd' }])),
    ]
    const events = build(entries)
    expect(events.map((event) => event.kind)).toEqual([
      'TURN_START',
      'USER_MESSAGE',
      'ASSISTANT_MESSAGE',
      'TOOL_CALL',
      'TOOL_RESULT',
      'CUSTOM_MESSAGE',
      'CUSTOM_MESSAGE',
    ])
    expect(events.map((event) => event.title)).toEqual([
      'TURN_START',
      'USER',
      'ASSISTANT',
      'ASSISTANT',
      'TOOL',
      'SYSTEM',
      'SOMETHING',
    ])
    expect(events[3]!.summary).toContain('"tool_call"')
    expect(events[3]!.summary).toContain('shell')
    expect(events[4]!.summary).toContain('"tool_result"')
    expect(events[4]!.summary).toContain('call-1')
  })

  it('tracks turnNumber/turnStartEntryId across multiple turns', () => {
    const entries = [
      entry('root-1', 'ROOT', {}),
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('user-1', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'a' }])),
      entry('end-1', 'TURN_END', { outcome: 'COMPLETED' }),
      entry('turn-2', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('user-2', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'b' }])),
      entry('end-2', 'TURN_END', { outcome: 'COMPLETED' }),
    ]
    const events = build(entries)
    expect(events.map((event) => `${event.id}:${event.turnNumber}:${event.turnStartEntryId}`)).toEqual([
      'entry:root-1:0:null',
      'entry:turn-1:1:turn-1',
      'entry:user-1:1:turn-1',
      'entry:end-1:1:turn-1',
      'entry:turn-2:2:turn-2',
      'entry:user-2:2:turn-2',
      'entry:end-2:2:turn-2',
    ])
  })

  it('retains raw empty assistant and completed turn facts in debug events', () => {
    // 展示空消息不改变 Debug 中的原始内容、用量与完成事实。
    const payload = messagePayload('ASSISTANT', [], {
      usage: { inputTokens: 10, outputTokens: 0, cacheReadTokens: 0, cacheWriteTokens: 0 },
      decodeDurationMillis: 1000,
    })
    const events = build([
      entry('assistant-empty', 'MESSAGE', payload),
      entry('end-empty', 'TURN_END', { outcome: 'COMPLETED' }),
    ])
    expect(JSON.parse(events[0]!.rawJson!)).toEqual(payload)
    expect(JSON.parse(events[1]!.rawJson!)).toEqual({ outcome: 'COMPLETED' })
    expect(events[1]!.details.find((row) => row.label === '输出 tokens')?.value).toBe('0')
  })

  it('projects TURN_END with the turn usage summary and the read-time cost projection', () => {
    const usage = {
      usage: {
        inputTokens: 10,
        outputTokens: 20,
        cacheReadTokens: 5,
        cacheWriteTokens: 3,
        reasoningTokens: 7,
        // 合成用量保持分类合计一致，reasoning 已包含在 output 中。
        providerTotalTokens: 38,
      },
    }
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('user-1', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'a' }])),
      {
        ...entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: 'r' }], usage)),
        usageCost: { currency: 'USD', amount: '0.001250000000', estimated: false },
      },
      entry('end-1', 'TURN_END', { outcome: 'COMPLETED' }),
    ]
    const events = build(entries)
    const turnEnd = events[3]!
    expect(turnEnd.kind).toBe('TURN_END')
    expect(turnEnd.title).toBe('TURN_END')
    expect(turnEnd.summary).toBe(JSON.stringify({ outcome: 'COMPLETED' }))
    expect(JSON.parse(turnEnd.rawJson!)).toEqual({ outcome: 'COMPLETED' })
    // 精确读取投影：不做 toFixed(3) 截断
    expect(turnEnd.details.find((row) => row.label === '费用')?.value).toBe('$0.00125')
  })

  // 定向用例：Turn 内存在缺 usage 的模型调用时，双向顺序均污染 TURN_END 的 cost 与 tokens 为未知
  it('preserves partial turn usage bidirectionally in thread events when a model output lacks usage', () => {
    const knownUsage = {
      usage: { inputTokens: 50, outputTokens: 25, cacheReadTokens: 0, cacheWriteTokens: 0 },
    }
    const missingUsage = false // 显式非法 metadata，不能先压成无模型调用

    // 1. 顺序 A: known + missing
    const entriesForward = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      {
        ...entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: '1' }], knownUsage)),
        usageCost: { currency: 'USD', amount: '0.05', estimated: false },
      },
      entry('assistant-2', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: '2' }], missingUsage)),
      entry('end-1', 'TURN_END', { outcome: 'COMPLETED' }),
    ]
    const eventsForward = build(entriesForward)
    const turnEndForward = eventsForward.find((e) => e.id === 'entry:end-1')!
    expect(turnEndForward.details.find((row) => row.label === '输入 tokens')?.value).toBe('50')
    expect(turnEndForward.details.find((row) => row.label === '输出 tokens')?.value).toBe('25')
    expect(turnEndForward.details.find((row) => row.label === '费用')?.value).toBe('$0.05')
    expect(turnEndForward.details.find((row) => row.label === '缓存写 tokens')?.value).toBe('0')

    // 2. 顺序 B: missing + known（双向一致性）
    const entriesBackward = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: '1' }], missingUsage)),
      {
        ...entry('assistant-2', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: '2' }], knownUsage)),
        usageCost: { currency: 'USD', amount: '0.05', estimated: false },
      },
      entry('end-1', 'TURN_END', { outcome: 'COMPLETED' }),
    ]
    const eventsBackward = build(entriesBackward)
    const turnEndBackward = eventsBackward.find((e) => e.id === 'entry:end-1')!
    expect(turnEndBackward.details.find((row) => row.label === '输入 tokens')?.value).toBe('50')
    expect(turnEndBackward.details.find((row) => row.label === '输出 tokens')?.value).toBe('25')
    expect(turnEndBackward.details.find((row) => row.label === '费用')?.value).toBe('$0.05')
    expect(turnEndBackward.details).toEqual(turnEndForward.details)
  })

  // 定向用例：Turn 内无 metadata 人工消息不污染已知的模型用量与费用
  it('does not pollute known turn usage when followed by manual assistant message without metadata', () => {
    const knownUsage = {
      usage: { inputTokens: 80, outputTokens: 40, cacheReadTokens: 0, cacheWriteTokens: 0 },
    }
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      {
        ...entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: 'model' }], knownUsage)),
        usageCost: { currency: 'USD', amount: '0.008', estimated: false },
      },
      // 人工 ASSISTANT：无 assistantMetadata
      entry('assistant-manual', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: 'manual' }])),
      entry('end-1', 'TURN_END', { outcome: 'COMPLETED' }),
    ]
    const events = build(entries)
    const turnEnd = events.find((e) => e.id === 'entry:end-1')!
    expect(turnEnd.details.find((row) => row.label === '输入 tokens')?.value).toBe('80')
    expect(turnEnd.details.find((row) => row.label === '输出 tokens')?.value).toBe('40')
    expect(turnEnd.details.find((row) => row.label === '费用')?.value).toBe('$0.008')
  })

  it('attributes a compaction result usage to its coordination span end and flags preview eligibility', () => {
    const entries = [
      entry('cs-1', 'COMPACTION_START', { compaction: { mode: 'SUMMARY', cutEntryId: 'cut-1' } }),
      entry('compact-1', 'COMPACTION', {
        summaryText: 'summarized',
        assistantMetadata: {
          stopReason: 'COMPLETE',
          usage: { inputTokens: 1000, outputTokens: 100, cacheReadTokens: 0, cacheWriteTokens: 0, providerTotalTokens: 1100 },
        },
      }),
      entry('ce-1', 'COMPACTION_END', { compactionStartEntryId: 'cs-1', outcome: 'COMPLETED' }),
      entry('cs-2', 'COMPACTION_START', { compaction: { mode: 'SUMMARY', cutEntryId: 'cut-1' } }),
      entry('compact-2', 'COMPACTION', { summaryText: 'pure summary', assistantMetadata: null }),
      entry('ce-2', 'COMPACTION_END', { compactionStartEntryId: 'cs-2', outcome: 'COMPLETED' }),
    ]
    const events = build(entries)

    // 压缩结果是真实模型输出：带 canonical metadata 时可读取历史预览。
    const compaction = events.find((event) => event.id === 'entry:compact-1')!
    expect(compaction.kind).toBe('COMPACTION')
    expect(compaction.historicalPreviewEligible).toBe(true)

    // 压缩协调区间真实发生的用量展示在匹配的 COMPACTION_END，不伪造模型 TURN_END。
    const firstEnd = events.find((event) => event.id === 'entry:ce-1')!
    expect(firstEnd.kind).toBe('COMPACTION_END')
    expect(firstEnd.details.find((row) => row.label === '输入 tokens')?.value).toBe('1000')
    expect(firstEnd.details.find((row) => row.label === '输出 tokens')?.value).toBe('100')

    // 纯摘要（无 metadata）没有可重建的请求：不提供预览入口，也不贡献任何用量。
    const pureCompaction = events.find((event) => event.id === 'entry:compact-2')!
    expect(pureCompaction.historicalPreviewEligible).toBe(false)
    const secondEnd = events.find((event) => event.id === 'entry:ce-2')!
    expect(secondEnd.details.some((row) => row.label === '输入 tokens')).toBe(false)
  })

  it('omits zero cache segments from the TURN_END summary but keeps input/output', () => {
    const usage = {
      usage: { inputTokens: 100, outputTokens: 200, cacheReadTokens: 0, cacheWriteTokens: 0, reasoningTokens: 0, providerTotalTokens: 300 },
    }
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: 'r' }], usage)),
      entry('end-1', 'TURN_END', { outcome: 'COMPLETED' }),
    ]
    const events = build(entries)
    expect(events[2]!.title).toBe('TURN_END')
    expect(events[2]!.summary).toBe(JSON.stringify({ outcome: 'COMPLETED' }))
    // 真实 0 保留
    expect(events[2]!.details.find((row) => row.label === '推理 tokens')?.value).toBe('0')
    // 无定价事实不能伪装成 $0。
    expect(events[2]!.details.find((row) => row.label === '费用')?.value).toBe('—')
  })

  it('marks unknown reasoning and providerTotal as noData when omitted in usage facts', () => {
    const usage = {
      usage: { inputTokens: 100, outputTokens: 200, cacheReadTokens: 0, cacheWriteTokens: 0 },
    }
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: 'r' }], usage)),
      entry('end-1', 'TURN_END', { outcome: 'COMPLETED' }),
    ]
    const events = build(entries)
    expect(events[2]!.details.find((row) => row.label === '推理 tokens')?.value).toBe('—')
    expect(events[2]!.details.find((row) => row.label === '提供商总 tokens')?.value).toBe('—')
  })

  it('keeps TURN_END summary as the bare outcome when the turn has no usage', () => {
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('user-1', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'a' }])),
      entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: 'r' }])),
      entry('end-1', 'TURN_END', { outcome: 'COMPLETED' }),
    ]
    const events = build(entries)
    expect(events[3]!.title).toBe('TURN_END')
    expect(events[3]!.summary).toBe(JSON.stringify({ outcome: 'COMPLETED' }))
  })

  it('anchors the active model invocation as a single synthetic record with mapped status', () => {
    const entries = [
      entry('root-1', 'ROOT', {}),
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('user-1', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'go' }])),
      entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: 'ok' }])),
      entry('end-1', 'TURN_END', { outcome: 'COMPLETED' }),
    ]
    const stream = modelStream({ sequence: 5, text: 'ok', thinking: '' })
    const events = build(entries, { activeAssistantOutput: activeAssistantOutput('RUNNING', 2), modelStream: stream })

    // 活跃 model 事件锚定在 turn start 之后，且只出现一条（delta token 不逐条成行）。
    expect(events.map((event) => event.id)).toEqual([
      'entry:root-1',
      'entry:turn-1',
      'active:model:model-1',
      'entry:user-1',
      'entry:assistant-1',
      'entry:end-1',
    ])
    const modelEvent = events[2]!
    expect(modelEvent.source).toBe('active-model')
    expect(modelEvent.kind).toBe('ACTIVE_MODEL_INVOCATION')
    expect(modelEvent.status).toBe('running')
    const modelPayload = JSON.parse(modelEvent.rawJson ?? '{}')
    expect(modelPayload.generationId).toBe('model-1')
    expect(modelPayload.status).toBe('RUNNING')
    expect(modelPayload.realtimeStream?.text).toBe('ok')
    expect(modelEvent.entryId).toBeNull()
    expect(modelEvent.turnNumber).toBe(1)
    expect(modelEvent.details).toEqual(
      expect.arrayContaining([
        { label: '状态', value: '运行中' },
        { label: '原始状态', value: 'RUNNING' },
        { label: '生成 ID', value: 'model-1' },
        { label: '尝试次数', value: '2' },
        { label: '序号', value: '0' },
        { label: '已流式字符数', value: '2' },
      ]),
    )
  })

  it('maps active model statuses to the five frozen states', () => {
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('user-1', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'go' }])),
    ]
    const byStatus = (raw: string) =>
      build(entries, { activeAssistantOutput: activeAssistantOutput(raw as GenerationStatus, 1) }).find(
        (event) => event.source === 'active-model',
      )!.status
    expect(byStatus('READY')).toBe('pending')
    expect(byStatus('WAITING_RETRY')).toBe('pending')
    expect(byStatus('RUNNING')).toBe('running')
    expect(byStatus('SUCCEEDED')).toBe('completed')
    expect(byStatus('FAILED')).toBe('failed')
    expect(byStatus('BLOCKED')).toBe('failed')
    expect(byStatus('CANCELLED')).toBe('stopped')
    // realtime stream error 覆盖 active output 状态。
    const streamError = build(entries, {
      activeAssistantOutput: activeAssistantOutput('RUNNING', 1),
      modelStream: modelStream({ status: 'error' }),
    })
    expect(streamError.find((event) => event.source === 'active-model')!.status).toBe('failed')
  })

  it('drops the active model output when its resultEntryId already exists in entries', () => {
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('user-1', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'go' }])),
      entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: 'ok' }])),
      entry('end-1', 'TURN_END', { outcome: 'COMPLETED' }),
    ]
    const materialized = build(entries, {
      activeAssistantOutput: activeAssistantOutput('SUCCEEDED', 1, { resultEntryId: 'end-1' }),
    })
    expect(materialized.some((event) => event.source === 'active-model')).toBe(false)
    const pending = build(entries, {
      activeAssistantOutput: activeAssistantOutput('SUCCEEDED', 1, { resultEntryId: 'end-404' }),
    })
    expect(pending.some((event) => event.source === 'active-model')).toBe(true)
  })

  it.each([
    ['CANCELLED', true, 'stopped'],
    ['UNKNOWN', true, 'failed'],
    ['FAILED', true, 'failed'],
    ['SUCCEEDED', true, 'failed'],
    ['SUCCEEDED', false, 'completed'],
  ] as const)('projects tool snapshot %s error=%s with and without seeded stream', (status, error, expected) => {
    const invocation = toolInvocation({
      status,
      result: status === 'SUCCEEDED' ? { contents: [], error } : null,
      error: status === 'SUCCEEDED' ? null : { message: status },
    })
    const stream = snapshotToolStream(invocation, invocation.threadId)!
    for (const toolStreams of [undefined, new Map([[invocation.id, stream]])]) {
      const [event] = build([], { toolInvocations: [invocation], toolStreams })
      expect(event?.status).toBe(expected)
      expect(JSON.parse(event!.rawJson!)).toMatchObject(invocation)
    }
  })

  it.each([
    ['CANCELLED', true, 'stopped'],
    ['UNKNOWN', true, 'failed'],
    ['FAILED', true, 'failed'],
    ['SUCCEEDED', true, 'failed'],
    ['SUCCEEDED', false, 'completed'],
    ['FAILED', undefined, 'failed'],
    ['UNKNOWN', undefined, 'failed'],
    [undefined, true, 'failed'],
    [undefined, false, 'completed'],
  ])('projects durable tool result %s error=%s after refresh', (status, error, expected) => {
    const payload = messagePayload('TOOL', [
      { type: 'tool_result', toolCallId: 'call-1', toolName: 'shell', contents: [], ...(error == null ? {} : { error }) },
    ])
    if (status) {
      payload.toolResultMetadata = { assistantEntryId: 'assistant-1', callIndex: 0, status }
    }
    const [event] = build([entry('tool-1', 'MESSAGE', payload)])
    expect(event).toMatchObject({ kind: 'TOOL_RESULT', status: expected })
    expect(JSON.parse(event!.rawJson!)).toEqual(payload)
  })

  it('projects active tool invocation with mapped status anchored after its assistant entry', () => {
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [
        { type: 'text', text: 'run' },
        { type: 'tool_call', toolCallId: 'call-1', toolName: 'shell', rendererKey: 'shell', argumentsJson: '{}' },
      ])),
      entry('end-1', 'TURN_END', { outcome: 'COMPLETED' }),
    ]
    const invocation = toolInvocation({ status: 'WAITING_APPROVAL' })
    const events = build(entries, { toolInvocations: [invocation] })

    expect(events.map((event) => event.id)).toEqual([
      'entry:turn-1',
      'entry:assistant-1',
      'active:tool:inv-1',
      'entry:end-1',
    ])
    const toolEvent = events[2]!
    expect(toolEvent.kind).toBe('ACTIVE_TOOL_INVOCATION')
    expect(toolEvent.status).toBe('pending')
    expect(toolEvent.summary).toContain('shell')
    expect(toolEvent.details).toEqual(
      expect.arrayContaining([
        { label: '工具', value: 'shell' },
        { label: '工具调用 ID', value: 'call-1' },
      ]),
    )

    // error / stream error → failed；result → completed。
    expect(build(entries, { toolInvocations: [toolInvocation({ error: '{}' })] })[2]!.status).toBe('failed')
    expect(build(entries, { toolInvocations: [toolInvocation({ result: '{}' })] })[2]!.status).toBe('completed')
  })

  it('dedups active attempt failures and anchors them before the model event', () => {
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: 'ok' }])),
    ]
    const failure = generationFailure({ attempt: 1 })
    const events = build(
      entries,
      {
        activeAssistantOutput: activeAssistantOutput('RUNNING', 2),
        generationFailures: [failure, failure, generationFailure({ attempt: 1, sequence: '4' })],
        modelStream: modelStream(),
      },
    )

    const ids = events.map((event) => event.id)
    // 同 identity 去重：活跃失败记录只有一条。
    expect(ids.filter((id) => id.startsWith('active:attempt-failure:')).length).toBe(1)
    expect(events.find((event) => event.source === 'attempt-failure')!.status).toBe('failed')
    // 失败在 model 事件之前（按 attempt 排序）。
    expect(ids.indexOf('active:attempt-failure:model-1:1')).toBeLessThan(
      ids.indexOf('active:model:model-1'),
    )
  })

  it('scopes failure dedup identity to the turn (same attempt/sequence across turns)', () => {
    // 旧 Turn（turn-1）已有 durable failure (attempt 1, sequence 3)；新 Turn（turn-2）
    // 的活跃 overlay 复用相同的 attempt/sequence 数字 —— 带 Turn 的身份不得误抑制。
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('fail-1', 'MODEL_ATTEMPT_FAILURE', {
        attempt: { attempt: 1, sequence: 3, text: 'p', thinking: '' },
        error: { code: 'TRANSIENT', message: 'boom' },
        retryAt: '2026-07-28T10:00:05Z',
      }),
      entry('end-1', 'TURN_END', { outcome: 'COMPLETED' }),
      entry('turn-2', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('assistant-2', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: 'ok' }])),
    ]
    const newTurnFailure = generationFailure({
      generationId: 'model-2',
      turnStartEntryId: 'turn-2',
      attempt: 1,
      sequence: '3',
    })
    const events = build(entries, { generationFailures: [newTurnFailure] })
    expect(events.map((event) => event.id)).toEqual([
      'entry:turn-1',
      'entry:fail-1',
      'entry:end-1',
      'entry:turn-2',
      'active:attempt-failure:model-2:1',
      'entry:assistant-2',
    ])
  })

  it('skips active failure overlays already materialized in the same turn', () => {
    // GenerationTerminalPending 窗口内 durable Entry 与活跃 overlay 同时存在；
    // 相同 Turn 的 (attempt, sequence) identity 只保留 durable 权威记录。
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('fail-1', 'MODEL_ATTEMPT_FAILURE', {
        attempt: { attempt: 1, sequence: 3, text: 'p', thinking: '' },
        error: { code: 'TRANSIENT', message: 'boom' },
        retryAt: '2026-07-28T10:00:05Z',
      }),
      entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: 'ok' }])),
    ]
    const materialized = generationFailure({ attempt: 1, sequence: '3' })
    const pending = generationFailure({ attempt: 2, sequence: '7' })
    const events = build(
      entries,
      {
        activeAssistantOutput: activeAssistantOutput('RUNNING', 3),
        generationFailures: [materialized, pending],
      },
    )
    expect(events.map((event) => event.id)).toEqual([
      'entry:turn-1',
      'active:attempt-failure:model-1:2',
      'active:model:model-1',
      'entry:fail-1',
      'entry:assistant-1',
    ])
  })

  it('keeps running tool overlays visible while only the durable tool_call exists', () => {
    // durable assistant tool_call 只是调用记录：结果尚未物化时，运行中的 tool
    // invocation 必须继续作为活跃 overlay 展示。
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [
        { type: 'text', text: 'run' },
        { type: 'tool_call', toolCallId: 'call-1', toolName: 'shell', rendererKey: 'shell', argumentsJson: '{}' },
      ])),
    ]
    const invocation = toolInvocation({ status: 'RUNNING' })
    const events = build(entries, { toolInvocations: [invocation] })
    expect(events.map((event) => event.id)).toEqual([
      'entry:turn-1',
      'entry:assistant-1',
      'active:tool:inv-1',
    ])
    expect(events[2]!.status).toBe('running')
  })

  it('scopes tool result dedup to the turn (same toolCallId across turns)', () => {
    // turn-1 的 durable tool_result 已物化 call-1；turn-2 复用同一 toolCallId 的
    // 新 invocation 仍在运行 —— 跨 Turn 绝不能因旧 Turn 的结果被误抑制。
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [
        { type: 'tool_call', toolCallId: 'call-1', toolName: 'shell', rendererKey: 'shell', argumentsJson: '{}' },
      ])),
      entry('tool-1', 'MESSAGE', messagePayload('TOOL', [
        { type: 'tool_result', toolCallId: 'call-1', toolName: 'shell', rendererKey: 'shell', contents: [{ type: 'text', text: 'ok' }] },
      ])),
      entry('end-1', 'TURN_END', { outcome: 'COMPLETED' }),
      entry('turn-2', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('assistant-2', 'MESSAGE', messagePayload('ASSISTANT', [
        { type: 'tool_call', toolCallId: 'call-1', toolName: 'shell', rendererKey: 'shell', argumentsJson: '{}' },
      ])),
    ]
    const newTurnInvocation = toolInvocation({
      id: 'inv-2',
      assistantEntryId: 'assistant-2',
      toolCallId: 'call-1',
      status: 'RUNNING',
    })
    const events = build(entries, { toolInvocations: [newTurnInvocation] })
    expect(events.map((event) => event.id)).toEqual([
      'entry:turn-1',
      'entry:assistant-1',
      'entry:tool-1',
      'entry:end-1',
      'entry:turn-2',
      'entry:assistant-2',
      'active:tool:inv-2',
    ])
  })

  it('suppresses tool overlays once a durable tool_result is materialized in the same turn', () => {
    const assistantToolCall = {
      type: 'tool_call' as const,
      toolCallId: 'call-1',
      toolName: 'shell',
      rendererKey: 'shell',
      argumentsJson: '{}',
    }
    // durable tool_result 已物化（同 Turn）：durable Entry 是权威记录，overlay 消失。
    const durable = build(
      [
        entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
        entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [assistantToolCall])),
        entry('tool-1', 'MESSAGE', messagePayload('TOOL', [
          { type: 'tool_result', toolCallId: 'call-1', contents: [{ type: 'text', text: 'ok' }] },
        ])),
      ],
      { toolInvocations: [toolInvocation()] },
    )
    expect(durable.some((event) => event.source === 'active-tool')).toBe(false)

    // durable tool_result 尚未物化：terminal-pending overlay 继续展示。ToolResult
    // Entry 写入与 invocation 删除原子提交，因此直到 durable Entry 落地
    // （invocation 随 snapshot 消失）才有权威记录。
    const pending = build(
      [
        entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
        entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [assistantToolCall])),
      ],
      { toolInvocations: [toolInvocation({ result: '{"toolCallId":"call-1","contents":[]}' })] },
    )
    expect(pending.some((event) => event.source === 'active-tool')).toBe(true)
  })

  it('falls back to appending overlay records whose anchor entry is missing', () => {
    const entries = [entry('root-1', 'ROOT', {})]
    const events = build(
      entries,
      {
        activeAssistantOutput: activeAssistantOutput('RUNNING', 1),
        toolInvocations: [toolInvocation()],
        generationFailures: [generationFailure()],
      },
    )
    expect(events.map((event) => event.id)).toEqual([
      'entry:root-1',
      'active:attempt-failure:model-1:1',
      'active:model:model-1',
      'active:tool:inv-1',
    ])
    // 锚点缺失的 synthetic 记录 turn 身份为空。
    expect(events[1]!.turnNumber).toBe(0)
    expect(events[1]!.turnStartEntryId).toBeNull()
  })

  it('renders scalar payload nodes without interpreting them as JSON text', () => {
    const events = build([
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      { ...entry('bad-1', 'MESSAGE', {}), payload: 'not-json' },
    ])
    const bad = events[1]!
    expect(bad.kind).toBe('CUSTOM_MESSAGE')
    expect(bad.summary).toBe('"not-json"')
    expect(bad.rawJson).toBe('"not-json"')
    const blank = build([{ ...entry('blank-1', 'MESSAGE', {}), payload: '' }])[0]!
    expect(blank.kind).toBe('CUSTOM_MESSAGE')
    expect(blank.summary).toBe('""')
  })

  it('maps unknown active statuses to pending and stream errors to failed', () => {
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('user-1', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'go' }])),
    ]
    // 未知 active output 状态冻结为 pending（不做猜测）。
    const unknown = build(entries, { activeAssistantOutput: activeAssistantOutput('STRANGE' as GenerationStatus, 1) }).find(
      (event) => event.source === 'active-model',
    )!
    expect(unknown.status).toBe('pending')
    // 活跃 tool overlay 的 stream error 优先于 invocation 状态：failed。
    const entriesTool = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [
        { type: 'tool_call', toolCallId: 'call-1', toolName: 'shell', rendererKey: 'shell', argumentsJson: '{}' },
      ])),
    ]
    const toolStream = {
      threadId: 'thread-1',
      invocationId: 'inv-1',
      attempt: 1,
      toolCallId: 'call-1',
      text: '',
      error: true,
      errorText: 'boom',
      createdAt: 1785232800000,
    }
    const failed = build(entriesTool, {
      toolInvocations: [toolInvocation({ status: 'RUNNING' })],
      toolStreams: new Map([['inv-1', toolStream]]),
    }).find((event) => event.source === 'active-tool')!
    expect(failed.status).toBe('failed')
    // tool_result 无正文时 summary 回退到空文本占位（不是 undefined）。
    const emptyResult = build([
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [
        { type: 'tool_call', toolCallId: 'call-1', toolName: 'shell', rendererKey: 'shell', argumentsJson: '{}' },
      ])),
      entry('tool-1', 'MESSAGE', messagePayload('TOOL', [
        { type: 'tool_result', toolCallId: 'call-1', contents: [{ type: 'text', text: '' }] },
      ])),
    ])
    // durable Entry 的 summary 是压缩后的原始 payload JSON（toolResultText 只用于
    // 详情摘要文本，tool_result 无正文时详情行 value 为空串而非 undefined）。
    expect(emptyResult[2]!.summary).toContain('"tool_result"')
    expect(
      emptyResult[2]!.details.find((row) => row.label === '工具调用 ID')!.value,
    ).toBe('call-1')
  })

  it('orders same-attempt failures by failedAt and keeps the earliest active overlay', () => {
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: 'ok' }])),
    ]
    const failures = [
      generationFailure({ attempt: 2, sequence: '6', failedAt: 1785232800000 }),
      generationFailure({ attempt: 2, sequence: '5', failedAt: 1785232700500, retryAt: 1785232701000 }),
      generationFailure({ attempt: 2, sequence: '7', failedAt: 1785232900000 }),
    ]
    const events = build(entries, {
      generationFailures: failures,
      activeAssistantOutput: activeAssistantOutput('RUNNING', 3),
    })
    // attempt 相同 → 三个失败共享同一 identity，只保留 failedAt 最早的一条活跃 overlay。
    const attemptFailures = events.filter((event) => event.source === 'attempt-failure')
    expect(attemptFailures.map((event) => event.id)).toEqual([
      'active:attempt-failure:model-1:2',
    ])
    expect(
      attemptFailures[0]!.details.find((row) => row.label === '序号')!.value,
    ).toBe('5')
  })

  it('keeps the full compact payload JSON in the summary and leaves overflow to CSS', () => {
    const long = 'x'.repeat(300)
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('user-1', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: long }])),
    ]
    const events = build(entries)
    expect(events[1]!.summary).toContain(long)
    expect(events[1]!.summary.endsWith('…')).toBe(false)
    expect(JSON.parse(events[1]!.summary)).toEqual(messagePayload('USER', [{ type: 'text', text: long }]))
  })

  it('projects tool invocation with the tool renderer key', () => {
    // 意图：验证统一 ToolInvocation 正常被 timeline/event 系统投影。
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
    ]
    const invocation = toolInvocation({
      id: 'inv-tool',
      toolName: 'health_check',
      rendererKey: 'tool',
      status: 'RUNNING',
    })

    const events = build(entries, { toolInvocations: [invocation] })
    const activeTool = events.find((e) => e.id === 'active:tool:inv-tool')
    expect(activeTool).toBeDefined()
    expect(activeTool?.title).toBe('ACTIVE_TOOL_INVOCATION')
    expect(activeTool?.summary).toBe('health_check · 运行中')
  })

  it('projects active tool invocation with full raw payload and structured details for arguments, approval, result, error, and realtime stream', () => {
    // 意图：验证活跃 Tool invocation 的 details 结构化展示所有关键字段（状态、原始状态、ID、参数、审批、结果、错误、环境、实时流），
    // 且 rawJson 完整包含全部 DTO 字段与 realtimeStream 数据，不遗漏任何细节。
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('assistant-1', 'MESSAGE', messagePayload('ASSISTANT', [
        { type: 'tool_call', toolCallId: 'call-full', toolName: 'shell' },
      ])),
    ]
    const fullInvocation = toolInvocation({
      id: 'inv-full',
      threadId: 'thread-1',
      turnStartEntryId: 'turn-1',
      assistantEntryId: 'assistant-1',
      callIndex: 2,
      status: 'SUCCEEDED',
      attempt: 1,
      toolCallId: 'call-full',
      toolName: 'shell',
      rendererKey: 'shell-renderer',
      environmentId: 'env-1',
      argumentsJson: '{"command":"echo hello","timeout":30}',
      approval: { approved: true, approver: 'admin' },
      result: { exitCode: 0, stdout: 'hello\n' },
      error: null,
    })
    const toolStreamMap = new Map([
      [
        'inv-full',
        {
          threadId: 'thread-1',
          invocationId: 'inv-full',
          attempt: 1,
          toolCallId: 'call-full',
          text: 'hello\n',
          error: false,
          createdAt: 1785232802000,
        },
      ],
    ])

    const events = buildThreadEventTimeline({
      entries,
      activeAssistantOutput: null,
      toolInvocations: [fullInvocation],
      toolStreams: toolStreamMap,
    })

    const toolEvent = events.find((e) => e.id === 'active:tool:inv-full')
    expect(toolEvent).toBeDefined()
    expect(toolEvent!.kind).toBe('ACTIVE_TOOL_INVOCATION')
    expect(toolEvent!.status).toBe('completed')

    // details 验证结构化展示
    const detailMap = new Map(toolEvent!.details.map((d) => [d.label, d.value]))
    expect(detailMap.get('状态')).toBe('已完成')
    expect(detailMap.get('原始状态')).toBe('SUCCEEDED')
    expect(detailMap.get('调用 ID')).toBe('inv-full')
    expect(detailMap.get('会话线程 ID')).toBe('thread-1')
    expect(detailMap.get('回合起始 Entry ID')).toBe('turn-1')
    expect(detailMap.get('助手 Entry ID')).toBe('assistant-1')
    expect(detailMap.get('工具')).toBe('shell')
    expect(detailMap.get('工具调用 ID')).toBe('call-full')
    expect(detailMap.get('渲染器')).toBe('shell-renderer')
    expect(detailMap.get('调用索引')).toBe('2')
    expect(detailMap.get('尝试次数')).toBe('1')

    // 格式化后的 JSON 字符串断言
    expect(detailMap.get('参数')).toBe(JSON.stringify(JSON.parse(fullInvocation.argumentsJson), null, 2))
    expect(detailMap.get('审批')).toBe(JSON.stringify(fullInvocation.approval, null, 2))
    expect(detailMap.get('结果')).toBe(JSON.stringify(fullInvocation.result, null, 2))
    expect(detailMap.has('错误')).toBe(false)
    expect(detailMap.get('运行环境')).toBe('env-1')
    expect(detailMap.get('实时流')).toContain('hello\\n')

    // rawJson 验证完整性
    expect(toolEvent!.rawJson).not.toBeNull()
    const rawParsed = JSON.parse(toolEvent!.rawJson!)
    expect(rawParsed.id).toBe('inv-full')
    expect(rawParsed.threadId).toBe('thread-1')
    expect(rawParsed.turnStartEntryId).toBe('turn-1')
    expect(rawParsed.argumentsJson).toBe(fullInvocation.argumentsJson)
    expect(rawParsed.result).toEqual(fullInvocation.result)
    expect(rawParsed.approval).toEqual(fullInvocation.approval)
    expect(rawParsed.error).toBeNull()
    expect(rawParsed.realtimeStream?.text).toBe('hello\n')

    // 验证失败工具调用时包含 error 且 status 为 failed
    const failedInvocation = toolInvocation({
      id: 'inv-failed',
      assistantEntryId: 'assistant-1',
      status: 'FAILED',
      result: null,
      error: { code: 'IO_ERROR', message: 'disk full' },
    })
    const failedEvents = buildThreadEventTimeline({
      entries,
      activeAssistantOutput: null,
      toolInvocations: [failedInvocation],
    })
    const failedEvent = failedEvents.find((e) => e.id === 'active:tool:inv-failed')!
    expect(failedEvent.status).toBe('failed')
    const failedDetailMap = new Map(failedEvent.details.map((d) => [d.label, d.value]))
    expect(failedDetailMap.get('错误')).toBe(JSON.stringify(failedInvocation.error, null, 2))
    expect(JSON.parse(failedEvent.rawJson!).error).toEqual(failedInvocation.error)
  })

  it('keeps invalid raw arguments and renders scalar nodes without parsing them', () => {
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
    ]
    const malformedInvocation = toolInvocation({
      id: 'inv-malformed',
      argumentsJson: '{ malformed json: not valid }',
      approval: 'invalid approval [[[',
      result: '{ unclosed string: "abc }',
      error: 'some plain text error',
    })

    const events = build(entries, { toolInvocations: [malformedInvocation] })
    const toolEvent = events.find((e) => e.id === 'active:tool:inv-malformed')
    expect(toolEvent).toBeDefined()

    const detailMap = new Map(toolEvent!.details.map((d) => [d.label, d.value]))
    expect(detailMap.get('参数')).toBe('{ malformed json: not valid }')
    expect(detailMap.get('审批')).toBe(JSON.stringify('invalid approval [[['))
    expect(detailMap.get('结果')).toBe(JSON.stringify('{ unclosed string: "abc }'))
    expect(detailMap.get('错误')).toBe(JSON.stringify('some plain text error'))
    expect(toolEvent!.rawJson).not.toBeNull()
  })

  it('projects active model attempt failure with full failure DTO in rawJson and complete failure details', () => {
    // 意图：验证 synthetic MODEL_ATTEMPT_FAILURE 的 rawJson 包含完整的 failure DTO 与 partial text/thinking。
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
    ]
    const failure = generationFailure({
      generationId: 'model-fail-1',
      turnStartEntryId: 'turn-1',
      requestHeadEntryId: 'head-fail-1',
      attempt: 3,
      sequence: '10',
      text: 'partial stream output text',
      thinking: 'thinking trace details',
      errorCode: 'CONTEXT_LENGTH_EXCEEDED',
      errorMessage: 'Prompt too long',
    })

    const events = build(entries, {
      activeAssistantOutput: activeAssistantOutput('FAILED', 3),
      generationFailures: [failure],
    })

    const failureEvent = events.find((e) => e.source === 'attempt-failure')
    expect(failureEvent).toBeDefined()
    expect(failureEvent!.status).toBe('failed')

    const detailMap = new Map(failureEvent!.details.map((d) => [d.label, d.value]))
    expect(detailMap.get('生成 ID')).toBe('model-fail-1')
    expect(detailMap.get('回合起始 Entry ID')).toBe('turn-1')
    expect(detailMap.get('请求头 Entry ID')).toBe('head-fail-1')
    expect(detailMap.get('尝试次数')).toBe('3')
    expect(detailMap.get('序号')).toBe('10')
    expect(detailMap.get('错误码')).toBe('CONTEXT_LENGTH_EXCEEDED')
    expect(detailMap.get('错误信息')).toBe('Prompt too long')
    expect(detailMap.get('部分输出')).toBe('partial stream output text')
    expect(detailMap.get('部分思考')).toBe('thinking trace details')

    expect(failureEvent!.rawJson).not.toBeNull()
    const rawParsed = JSON.parse(failureEvent!.rawJson!)
    expect(rawParsed.generationId).toBe('model-fail-1')
    expect(rawParsed.errorCode).toBe('CONTEXT_LENGTH_EXCEEDED')
    expect(rawParsed.text).toBe('partial stream output text')
  })

  it.each([
    { type: 'text', text: 'hello' },
    { type: 'tool_call', toolCallId: 'c1', toolName: 'shell', argumentsJson: '{}' },
  ])('excludes only native $type outputs from historical preview with metadata', content => {
    const project = (nativeStep: unknown) => build([
      { ...entry('1', 'MESSAGE', messagePayload('ASSISTANT', [content], { nativeStep, usage: { inputTokens: 10, outputTokens: 5 } })), sessionId: '2' },
    ]).find(event => event.id === 'entry:1')!
    expect(project(null).historicalPreviewEligible).toBe(true)
    expect(project({ gapBefore: false, truncated: false }).historicalPreviewEligible).toBeUndefined()
  })

  it('flags historical preview eligibility strictly for model outputs with assistantMetadata', () => {
    // 测试意图：验证普通 ASSISTANT 与带 tool_call 的 ASSISTANT 只有在携带 assistantMetadata 时才具备历史请求预览资格；
    // 无 metadata 的 ASSISTANT 以及 USER/TOOL_RESULT/NOTIFICATION 均不具备该资格。
    const entries = [
      entry('turn-1', 'TURN_START', { reason: 'USER_MESSAGE' }),
      entry('user-1', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'hi' }])),
      entry('asst-with-meta', 'MESSAGE', messagePayload(
        'ASSISTANT',
        [{ type: 'text', text: 'hello' }],
        { usage: { inputTokens: 10, outputTokens: 20 } },
      )),
      entry('asst-no-meta', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: 'no meta' }])),
      entry('tool-call-with-meta', 'MESSAGE', messagePayload(
        'ASSISTANT',
        [{ type: 'tool_call', toolCallId: 'c1', toolName: 'shell', argumentsJson: '{}' }],
        { usage: { inputTokens: 15, outputTokens: 5 } },
      )),
      entry('tool-call-no-meta', 'MESSAGE', messagePayload(
        'ASSISTANT',
        [{ type: 'tool_call', toolCallId: 'c2', toolName: 'shell', argumentsJson: '{}' }],
      )),
      entry('tool-result-1', 'MESSAGE', messagePayload(
        'TOOL',
        [{ type: 'tool_result', toolCallId: 'c1', toolName: 'shell', contents: [{ type: 'text', text: 'ok' }] }],
      )),
      entry('notification-1', 'NOTIFICATION', { kind: 'JOB_RESULT', sourceThreadId: 'sub-1' }),
    ]

    const events = build(entries)
    const asstWithMeta = events.find((e) => e.id === 'entry:asst-with-meta')!
    expect(asstWithMeta.historicalPreviewEligible).toBe(true)

    const asstNoMeta = events.find((e) => e.id === 'entry:asst-no-meta')!
    expect(asstNoMeta.historicalPreviewEligible).toBeUndefined()

    const toolCallWithMeta = events.find((e) => e.id === 'entry:tool-call-with-meta')!
    expect(toolCallWithMeta.historicalPreviewEligible).toBe(true)
    expect(toolCallWithMeta.kind).toBe('TOOL_CALL')
    expect(toolCallWithMeta.title).toBe('ASSISTANT')

    const toolCallNoMeta = events.find((e) => e.id === 'entry:tool-call-no-meta')!
    expect(toolCallNoMeta.historicalPreviewEligible).toBeUndefined()

    const toolResult = events.find((e) => e.id === 'entry:tool-result-1')!
    expect(toolResult.historicalPreviewEligible).toBeUndefined()

    const notification = events.find((e) => e.id === 'entry:notification-1')!
    expect(notification.kind).toBe('NOTIFICATION')
    expect(notification.title).toBe('JOB_RESULT')
    expect(notification.historicalPreviewEligible).toBeUndefined()
  })

  it('recognizes SETTINGS events and preserves valid or malformed payloads for inspection', () => {
    // 已知类型保留原始事实；损坏快照也不冒充未知类型。
    const settings: HarnessBranchSettingsDTO = {
      agentId: 'agent-architect',
      agentName: 'architect',
      driver: 'builtin',
      execution: {
        driver: 'builtin',
        settings: { modelId: '286349917998447377', variant: 'high' },
        modelName: 'glm-5.3-flash',
      },
      modelName: 'glm-5.3-flash',
      variant: 'high',
    }
    const validPayload = { settings, ownerThreadId: 't-root' }
    const validEntry = entry('settings-valid', 'SETTINGS', validPayload)
    const invalidEntry = entry('settings-invalid', 'SETTINGS', {
      settings: { invalid: true },
      ownerThreadId: 't-root',
    })

    const events = build([validEntry, invalidEntry])
    expect(events).toHaveLength(2)

    const validEvent = events[0]!
    expect(validEvent.id).toBe('entry:settings-valid')
    expect(validEvent.kind).toBe('SETTINGS')
    expect(validEvent.title).toBe('SETTINGS')
    expect(validEvent.status).toBe('completed')
    expect(JSON.parse(validEvent.summary)).toEqual(validPayload)
    expect(JSON.parse(validEvent.rawJson!)).toEqual(validPayload)

    const invalidEvent = events[1]!
    expect(invalidEvent.id).toBe('entry:settings-invalid')
    expect(invalidEvent.kind).toBe('SETTINGS')
    expect(invalidEvent.title).toBe('SETTINGS')
    expect(JSON.parse(invalidEvent.summary)).toEqual({
      settings: { invalid: true },
      ownerThreadId: 't-root',
    })
  })
})

describe('eventStatusText', () => {
  it('localizes the five frozen states', () => {
    expect(eventStatusText('pending')).toBe('等待中')
    expect(eventStatusText('running')).toBe('运行中')
    expect(eventStatusText('completed')).toBe('已完成')
    expect(eventStatusText('failed')).toBe('失败')
    expect(eventStatusText('stopped')).toBe('已停止')
  })
})
