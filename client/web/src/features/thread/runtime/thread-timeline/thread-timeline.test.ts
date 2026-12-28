import { describe, expect, it } from 'vitest'
import {
  type EntryType,
  createBuiltinExecution,
} from '@/shared/api/contracts/ai-runtime'
import type {
  RealtimeModelStream,
} from '@/features/thread/runtime/thread-realtime/model-stream'
import {
  snapshotModelStream,
} from '@/features/thread/runtime/thread-realtime/model-stream'
import type {
  RealtimeToolStream,
} from '@/features/thread/runtime/thread-realtime/tool-stream'
import type { EntryEventDialogueMessage, ToolDialogueMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { buildThreadTimeline, isThreadWorking } from '@/features/thread/runtime/thread-timeline/thread-timeline'
import { buildThreadTimeline as buildCompactionTimeline } from '@/features/thread/runtime/thread-timeline/thread-timeline-builder'
import { FULL_COMPACTION_SUMMARY } from '@/test-support/resources/compaction-summary'
import type { HarnessActiveAssistantOutputDTO, HarnessGenerationFailureDTO, HarnessSessionEntryDTO, HarnessThreadCommandDTO, ToolInvocationDTO } from '@/shared/api/generated/contracts'
import type { ToolInvocationStatus } from '@/shared/api/generated/contracts'
import type { GenerationStatus } from '@/shared/api/generated/contracts'

const MODEL_A = '11111111-1111-4111-8111-111111111111'
const MODEL_B = '22222222-2222-4222-8222-222222222222'

/**
 * 压缩卡的生命周期：卡片随 COMPACTION_START 出现，状态只由 ASSISTANT_ERROR、COMPACTION 与匹配的
 * COMPACTION_END 决定；失败与停止显示原因并提供重新压缩入口。
 */
describe('compaction summary projection', () => {
  const buildThreadTimeline = buildCompactionTimeline

  it('projects one durable card for a completed compaction', () => {
    const timeline = buildThreadTimeline(
      [
        userEntry('before', 'entry-user-1'),
        ...compactionTurn('cs1', [compactionEntry('comp1', FULL_COMPACTION_SUMMARY)]),
        userEntry('after', 'entry-user-2'),
      ],
      [],
      [],
    )

    const cards = compactionCards(timeline.messages)
    expect(cards).toHaveLength(1)
    expect(cards[0]).toMatchObject({
      id: 'entry:cs1',
      role: 'entry',
      kind: 'compaction',
      title: '上下文已压缩',
      // 摘要正文逐字保留。
      text: FULL_COMPACTION_SUMMARY,
      subjectEntryId: 'cs1',
      status: 'done',
      compaction: {
        state: 'compacted',
        childThreadId: 'child-thread-1',
        cutEntryId: 'cut-1',
        errorCode: null,
      },
    })
    expect(cards[0].createdAt).toBe(1767225603)

    // 卡片留在原压缩回合的位置：此前对话之后、后续对话之前。
    expect(timeline.messages.map((message) =>
      message.role === 'entry' ? `entry:${message.kind}` : message.role)).toEqual([
      'user',
      'entry:compaction',
      'user',
    ])
  })

  it('projects a completed compaction', () => {
    const timeline = buildThreadTimeline(
      [...compactionTurn('cs1', [compactionEntry('comp1', 'summary')])],
      [],
      [],
    )

    expect(compactionCards(timeline.messages)).toMatchObject([
      {
        kind: 'compaction',
        text: 'summary',
        subjectEntryId: 'cs1',
        compaction: { state: 'compacted' },
      },
    ])
  })

  it.each(['FAILED', 'STOPPED'])(
    'keeps a card closed as %s instead of hiding the turn',
    (outcome) => {
      const timeline = buildThreadTimeline(
        [
          ...compactionTurn('cs1', [compactionEntry('comp1', 'summary')], outcome),
        ],
        [],
        [],
      )

      expect(compactionCards(timeline.messages)).toMatchObject([
        {
          id: 'entry:cs1',
          title: outcome === 'STOPPED' ? '上下文压缩已停止' : '上下文压缩失败',
          text: '',
          compaction: { state: outcome === 'STOPPED' ? 'stopped' : 'failed' },
        },
      ])
    },
  )

  it('shows a running card for a compaction turn that never closed', () => {
    const timeline = buildThreadTimeline(
      [
        compactionStart('cs1'),
        compactionEntry('comp1', 'unclosed summary'),
      ],
      [],
      [],
    )

    expect(compactionCards(timeline.messages)).toMatchObject([
      {
        id: 'entry:cs1',
        title: '正在压缩上下文…',
        text: '',
        compaction: { state: 'running' },
      },
    ])
  })

  it('keeps the card running when COMPACTION_END references another COMPACTION_START', () => {
    const timeline = buildThreadTimeline(
      [
        compactionStart('cs1'),
        compactionEntry('comp1', 'mismatched summary'),
        compactionEnd('cs-other', 'COMPLETED'),
      ],
      [],
      [],
    )

    expect(compactionCards(timeline.messages)).toMatchObject([
      { compaction: { state: 'running' } },
    ])
  })

  it('applies a saved summary without resuming the owner model', () => {
    const timeline = buildThreadTimeline(
      [
        compactionStart('cs1'),
        compactionEntry('comp1', 'summary'),
        compactionEnd('cs1', 'COMPLETED'),
      ],
      [],
      [],
    )

    expect(compactionCards(timeline.messages)).toMatchObject([
      { title: '上下文已压缩', text: 'summary', compaction: { state: 'compacted' } },
    ])
  })

  it('turns empty or non-string summaryText into a failed card', () => {
    // CompactionPayload 保证非空 summaryText；空/未知形状不能伪装成成功。
    const timeline = buildThreadTimeline(
      [
        compactionStart('cs1'),
        entry('empty', 'COMPACTION', { summaryText: '   ' }),
        entry('wrong-shape', 'COMPACTION', { summaryText: 42 }),
        entry('missing', 'COMPACTION', {}),
        compactionEnd('cs1', 'COMPLETED'),
      ],
      [],
      [],
    )

    expect(compactionCards(timeline.messages)).toMatchObject([
      { title: '上下文压缩失败', text: '', compaction: { state: 'failed' } },
    ])
  })

  it('shows a user stop as a neutral notice instead of an error', () => {
    const { messages } = buildThreadTimeline([
      turnStart('stop', 'STOP'),
      entry('barrier', 'ASSISTANT_ERROR', { error: { code: 'CANCELLED', message: 'Cancelled by user' } }),
      turnEnd('stop', 'STOPPED'),
    ], [], [])
    expect(messages.find(message => message.id === 'barrier')).toMatchObject({ role: 'entry', kind: 'process_notice', title: '已停止' })
    expect(messages.some(message => message.role === 'assistant')).toBe(false)
  })

  it('uses the ASSISTANT_ERROR code as the failure reason', () => {
    const timeline = buildThreadTimeline(
      [
        compactionStart('cs1'),
        entry('error-1', 'ASSISTANT_ERROR', {
          error: { code: 'COMPACTION_OUTPUT_TRUNCATED', message: 'summary was truncated' },
        }),
        compactionEnd('cs1', 'FAILED'),
      ],
      [],
      [],
    )

    expect(compactionCards(timeline.messages)).toMatchObject([
      { compaction: { state: 'failed', errorCode: 'COMPACTION_OUTPUT_TRUNCATED' } },
    ])
    // 回合内的失败审计只进入卡片事实，不产生独立的 assistant error 块。
    expect(timeline.messages.some((message) => message.role === 'assistant')).toBe(false)
  })

  it('keeps each complete success as its own card in scan order', () => {
    const timeline = buildThreadTimeline(
      [
        ...compactionTurn('cs1', [compactionEntry('comp1', 'first')]),
        userEntry('between', 'entry-user-1'),
        ...compactionTurn('cs2', [compactionEntry('comp2', 'second')]),
      ],
      [],
      [],
    )

    expect(timeline.messages.map((message) =>
      message.role === 'entry' ? `${message.kind}:${message.text}` : message.role)).toEqual([
      'compaction:first',
      'user',
      'compaction:second',
    ])
    // 卡片以压缩回合的 TURN_START 身份区分，刷新前后 key 稳定。
    expect(compactionCards(timeline.messages).map((message) => message.id))
      .toEqual(['entry:cs1', 'entry:cs2'])
  })

  it('places the retained separator before the first entry after the latest completed cut', () => {
    const timeline = buildThreadTimeline(
      [
        userEntry('old', 'entry-user-1'),
        turnEnd('old-turn', 'COMPLETED', false, 'end'),
        userEntry('retained', 'entry-user-2'),
        ...compactionTurn('cs1', [compactionEntry('comp1', 'first')], 'COMPLETED', 'end'),
        userEntry('after-compaction', 'entry-user-4'),
      ],
      [],
      [],
    )

    const rendered = timeline.messages.map((message) =>
      message.role === 'entry' ? `entry:${message.kind}` : message.role)
    expect(rendered).toEqual([
      'user',
      'meta',
      'entry:compaction_separator',
      'user',
      'entry:compaction',
      'user',
    ])
    expect(timeline.messages[2]).toMatchObject({
      kind: 'compaction_separator',
      text: '以上内容已压缩为摘要',
    })
  })

  it('does not place a separator for failed, stopped or open compactions', () => {
    for (const outcome of ['FAILED', 'STOPPED']) {
      const timeline = buildThreadTimeline(
        [
          userEntry('old', 'entry-user-1'),
          turnEnd('old-turn', 'COMPLETED', false, 'end'),
          ...compactionTurn('cs1', [compactionEntry('comp1', 'x')], outcome, 'end'),
        ],
        [],
        [],
      )
      expect(timeline.messages.some((message) =>
        message.role === 'entry' && message.kind === 'compaction_separator')).toBe(false)
    }
    const open = buildThreadTimeline(
      [
        userEntry('old', 'entry-user-1'),
        turnEnd('old-turn', 'COMPLETED', false, 'end'),
        compactionStart('cs1', 'end'),
      ],
      [],
      [],
    )
    expect(open.messages.some((message) =>
      message.role === 'entry' && message.kind === 'compaction_separator')).toBe(false)
  })


  it('keeps internal compaction streams and usage hidden', () => {
    const timeline = buildThreadTimeline(
      [
        compactionStart('cs1'),
        entry('assistant', 'MESSAGE', {
          message: {
            role: 'ASSISTANT',
            contents: [
              { type: 'text', text: 'internal stream' },
            ],
          },
          assistantMetadata: {
            // 使用有效用量，避免把非法旧别名被忽略误当作压缩回合隐藏用量。
            usage: {
              inputTokens: 10,
              outputTokens: 5,
              cacheReadTokens: 0,
              cacheWriteTokens: 0,
              reasoningTokens: 0,
              providerTotalTokens: 15,
            },
          },
        }),
        compactionEntry('comp1', 'final summary'),
        compactionEnd('cs1', 'COMPLETED', true),
      ],
      [],
      [],
    )

    expect(timeline.messages).toMatchObject([
      { role: 'entry', kind: 'compaction', text: 'final summary' },
    ])
    expect(timeline.messages.some((message) => message.role === 'meta')).toBe(false)
    expect(timeline.messages.some((message) => message.role === 'assistant')).toBe(false)
  })

  it('never emits a TURN_END footer or turn fork from a compaction coordination span', () => {
    const timeline = buildThreadTimeline([
      turnStart('turn-1', 'INPUT'),
      turnEnd('turn-1', 'COMPLETED', false, 'turn-1-end'),
      compactionStart('cs1'),
      entry('cs1-model', 'MESSAGE', {
        message: { role: 'ASSISTANT', contents: [{ type: 'text', text: 'internal' }] },
      }),
      compactionEnd('cs1', 'COMPLETED', true),
    ], [], [])
    const endIds = timeline.messages
      .filter((message) => message.role === 'meta')
      .map((message) => (message as { endEntryId?: string }).endEntryId)
    expect(endIds).toEqual(['turn-1-end'])
    expect(compactionCards(timeline.messages)).toHaveLength(1)
  })

  it('does not open a compaction card for a legacy TURN_START compaction shape', () => {
    const timeline = buildThreadTimeline([
      entry('legacy', 'TURN_START', {
        reason: 'COMPACTION',
        settings: {},
        compaction: { cutEntryId: 'cut-1', childThreadId: 'child-thread-1' },
      }),
      entry('legacy-summary', 'COMPACTION', { summaryText: 'orphan summary' }),
      entry('legacy-close', 'TURN_END', { turnStartEntryId: 'legacy', outcome: 'COMPLETED' }),
    ], [], [])
    expect(compactionCards(timeline.messages)).toHaveLength(0)
  })

  function compactionCards(messages: ReturnType<typeof buildThreadTimeline>['messages']) {
    return messages.filter(
      (message): message is EntryEventDialogueMessage =>
        message.role === 'entry' && message.kind === 'compaction',
    )
  }

  function compactionTurn(
    startEntryId: string,
    body: HarnessSessionEntryDTO[],
    outcome = 'COMPLETED',
    cutEntryId = 'cut-1',
  ): HarnessSessionEntryDTO[] {
    return [
      compactionStart(startEntryId, cutEntryId),
      ...body,
      compactionEnd(startEntryId, outcome, outcome === 'COMPLETED'),
    ]
  }

  function compactionStart(startEntryId: string, cutEntryId = 'cut-1'): HarnessSessionEntryDTO {
    return entry(startEntryId, 'COMPACTION_START', {
      compaction: {
        mode: 'SUMMARY',
        trigger: 'THRESHOLD',
        cutEntryId,
        childThreadId: 'child-thread-1',
        joinInvocationId: 'join-1',
      },
      settings: {
        agentId: 'agent-1',
        agentName: 'coder',
        execution: createBuiltinExecution(MODEL_A, 'high', 'm'),
      },
      ownerThreadId: 'thread-1',
    })
  }

  function compactionEnd(
    startEntryId: string,
    outcome: string,
    continueModel = false,
  ): HarnessSessionEntryDTO {
    return entry(`${startEntryId}-end`, 'COMPACTION_END', {
      compactionStartEntryId: startEntryId, outcome, continueModel, reason: null,
    })
  }

  function turnStart(
    startEntryId: string,
    reason: string,
  ): HarnessSessionEntryDTO {
    return entry(startEntryId, 'TURN_START', {
      reason,
      settings: {
        agentId: 'agent-1',
        agentName: 'coder',
        execution: createBuiltinExecution(MODEL_A, 'high', 'm'),
      },
      ownerThreadId: 'thread-1',
    })
  }

  function turnEnd(
    startEntryId: string,
    outcome: string,
    continueModel = false,
    entryId = `${startEntryId}-end`,
  ): HarnessSessionEntryDTO {
    return entry(entryId, 'TURN_END', { turnStartEntryId: startEntryId, outcome, continueModel })
  }

  function compactionEntry(entryId: string, summaryText: string): HarnessSessionEntryDTO {
    return entry(entryId, 'COMPACTION', { summaryText })
  }

  function userEntry(text: string, entryId: string): HarnessSessionEntryDTO {
    return entry(entryId, 'MESSAGE', {
      message: { role: 'USER', contents: [{ type: 'text', text }] },
    })
  }

  function entry(
    entryId: string,
    entryType: EntryType,
    payload: Record<string, unknown>,
  ): HarnessSessionEntryDTO {
    return {
      entryId,
      sessionId: 'session-1',
      parentEntryId: null,
      entryType,
      payload,
      createdAt: 1767225600 + (entryId === 'assistant' ? 2 : 3),
      usageCost: null,
    }
  }
})

describe('thread timeline', () => {
  it.each([
    'READY', 'WAITING_APPROVAL', 'WAITING_INPUT', 'RUNNING',
    'SUCCEEDED', 'FAILED', 'CANCELLED', 'UNKNOWN',
  ])('preserves durable %s and frozen environment facts at the sole overlay boundary', (status) => {
    const tool = invocation('inv-status', 'assistant-status', 'call-status', {
      status: status as ToolInvocationStatus, requiredEnvironmentId: 'frozen-route', requiredEnvironmentName: 'archlinux',
      waitingForEnvironment: status === 'READY', environmentWaitFreshnessAt: 1791417600,
    })
    const timeline = buildThreadTimeline([
      entry('assistant-status', 'MESSAGE', messagePayload('ASSISTANT', [{
        type: 'tool_call', toolCallId: 'call-status', toolName: 'shell', rendererKey: 'shell',
        argumentsJson: '{"command":"ls"}',
      }])),
    ], [], [tool])
    const call = timeline.messages.find((m): m is ToolDialogueMessage => m.role === 'tool' && m.phase === 'call')
    expect(call).toMatchObject({
      invocationId: tool.id, invocationStatus: status,
      requiredEnvironmentId: 'frozen-route', requiredEnvironmentName: 'archlinux',
      waitingForEnvironment: status === 'READY', environmentWaitFreshnessAt: 1791417600,
    })
    if (status !== 'RUNNING') {
      expect(call?.status).not.toBe('streaming')
    }
  })

  it('projects durable entries as the transcript baseline', () => {
    const timeline = buildThreadTimeline(
      [
        entry('1', 'ROOT', { settings: {
          agentId: 'agent-1', agentName: 'JIJI', execution: createBuiltinExecution(MODEL_A, 'default', 'model'),
        } }),
        entry('2', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: '检查大纲' }])),
        entry('3', 'MESSAGE', messagePayload('ASSISTANT', [
          { type: 'text', text: '结构完整。' },
        ])),
      ],
      [],
      [],
    )

    expect(timeline.messages).toMatchObject([
      { role: 'entry', kind: 'root', title: '会话开始 · Agent: JIJI · 模型: model (default)', status: 'done' },
      { role: 'user', text: '检查大纲', status: 'done' },
      { role: 'assistant', text: '结构完整。', status: 'done' },
    ])
    expect(timeline.queuedMessages).toEqual([])
    expect(timeline.hasPendingInputs).toBe(false)
  })

  it('projects local-agent ROOT and TURN_START settings from the wire', () => {
    const settings = {
      agentId: 'agent-1',
      agentName: '123',
      execution: {
        driver: 'local',
        settings: { effort: 'max', model: 'openai/gpt-6.2-sol' },
        modelName: 'openai/gpt-6.2-sol',
      },
    }
    const { messages } = buildThreadTimeline([
      entry('root', 'ROOT', { settings }),
      entry('turn', 'TURN_START', { reason: 'INPUT', settings }),
    ], [], [])

    expect(messages[0]).toMatchObject({ kind: 'root', title: '会话开始 · Agent: 123 · 模型: openai/gpt-6.2-sol (max)' })
    expect(messages.some((message) => message.role === 'entry' && message.kind === 'invalid_settings')).toBe(false)
  })

  it('projects Agent default for a Local ROOT without a model or effort', () => {
    const { messages } = buildThreadTimeline([
      entry('root', 'ROOT', { settings: {
        agentId: 'agent-1', agentName: '123', execution: null,
      } }),
    ], [], [])

    expect(messages).toMatchObject([{ kind: 'root', title: '会话开始 · Agent: 123 · 模型: Agent 默认值' }])
  })

  it('projects Local model and effort changes without repeating an unchanged label', () => {
    const localSettings = (settings: Record<string, unknown>) => ({
      agentId: 'agent-1',
      agentName: '123',
      execution: {
        driver: 'local',
        settings,
        modelName: typeof settings.model === 'string' ? settings.model : null,
      },
    })
    const initial = { model: 'openai/gpt-6.2-sol', effort: 'max' }
    const { messages } = buildThreadTimeline([
      entry('root', 'ROOT', { settings: localSettings(initial) }),
      entry('same', 'TURN_START', { reason: 'INPUT', settings: localSettings(initial) }),
      entry('changed', 'TURN_START', {
        reason: 'INPUT', settings: localSettings({ model: 'openai/next-model', effort: 'high' }),
      }),
    ], [], [])

    expect(messages.filter(message => message.role === 'entry' && message.kind === 'settings_change')).toMatchObject([
      { id: 'entry:changed:model', title: '模型改为 openai/next-model (high)' },
    ])
  })

  it.each([
    ['agentId', { agentName: 'coding', execution: createBuiltinExecution(MODEL_A, 'default', 'm') }],
    ['agentName', { agentId: 'agent-1', execution: createBuiltinExecution(MODEL_A, 'default', 'm') }],
    ['execution', { agentId: 'agent-1', agentName: 'coding' }],
    ['execution driver', { agentId: 'agent-1', agentName: 'coding', execution: { settings: {} } }],
    ['execution modelName', { agentId: 'agent-1', agentName: 'coding', execution: { driver: 'local', settings: { model: 'm' } } }],
    ['builtin modelId', { agentId: 'agent-1', agentName: 'coding', execution: { driver: 'builtin', settings: { modelName: 'm' }, modelName: 'm' } }],
    ['builtin model UUID', { agentId: 'agent-1', agentName: 'coding', execution: { driver: 'builtin', settings: { modelId: 'm', variant: null }, modelName: 'm' } }],
    ['local settings', { agentId: 'agent-1', agentName: 'coding', execution: { driver: 'local', settings: {}, modelName: null } }],
  ])('projects an invalid settings event for a snapshot missing %s', (_, settings) => {
    const { messages } = buildThreadTimeline([entry('root', 'ROOT', { settings })], [], [])
    expect(messages).toMatchObject([{ kind: 'invalid_settings', title: '配置快照不可解析' }])
  })

  it('projects committed settings snapshots before messages, never compaction settings', () => {
    // 测试意图：配置事件来自持久快照，固定字段顺序且有稳定的复合 ID。
    const initial = {
      agentId: 'agent-1', agentName: 'coding', execution: createBuiltinExecution(MODEL_A, 'default', 'm1'),
    }
    const changed = {
      agentId: 'agent-2', agentName: 'reviewer', execution: createBuiltinExecution(MODEL_B, 'high', 'm2'),
    }
    const entries = [
      entry('root', 'ROOT', { settings: initial }),
      entry('compact', 'COMPACTION_START', {
        compaction: { mode: 'SUMMARY', cutEntryId: 'root', childThreadId: null }, settings: changed, ownerThreadId: 'thread-1',
      }),
      entry('compact-end', 'COMPACTION_END', { compactionStartEntryId: 'compact', outcome: 'COMPLETED' }),
      entry('turn', 'TURN_START', { reason: 'CONTINUATION', settings: changed }),
      entry('failed', 'ASSISTANT_ERROR', { error: { message: 'failed' } }),
      entry('same', 'TURN_START', { reason: 'INPUT', settings: changed }),
      entry('user', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'next input' }])),
    ]
    const projected = buildThreadTimeline(entries, [], []).messages
    expect(projected.map(({ id }) => id)).toEqual([
      'entry:root', 'entry:compact', 'entry:turn:agent', 'entry:turn:model',
      'failed', 'user',
    ])
    expect(projected.slice(2, 4).map((message) => message.role === 'entry' ? message.title : '')).toEqual([
      'Agent 改为 reviewer', '模型改为 m2 (high)',
    ])
    expect(buildThreadTimeline(entries, [], []).messages).toEqual(projected)
  })

  it('clears the diff baseline on malformed snapshots and recovers without invented changes', () => {
    // 测试意图：损坏快照中断差值链；下一完整快照只重建基准，不虚构变更。
    const settings = {
      agentId: 'agent-1', agentName: 'coding', execution: createBuiltinExecution(MODEL_A, 'default', 'm'),
    }
    const projected = buildThreadTimeline([
      entry('root', 'ROOT', { settings }),
      entry('broken', 'TURN_START', { reason: 'INPUT', settings: { agentId: 'agent-1', agentName: 'reviewer' } }),
      entry('recovered', 'TURN_START', {
        reason: 'CONTINUATION', settings: { ...settings, agentName: 'reviewer' },
      }),
      entry('changed', 'TURN_START', { reason: 'INPUT', settings: { ...settings, agentId: 'agent-2', agentName: 'coding' } }),
    ], [], []).messages
    expect(projected.map(({ id }) => id)).toEqual([
      'entry:root', 'entry:broken', 'entry:changed:agent',
    ])
    expect(projected[1]).toMatchObject({ kind: 'invalid_settings', title: '配置快照不可解析' })
    expect(projected[2]).toMatchObject({ kind: 'settings_change', title: 'Agent 改为 coding' })
  })

  it('projects SETTINGS at the head once and preserves the preceding turn usage', () => {
    // 安全点变更立即生效，相同 SETTINGS 和下一 TURN_START 不重复展示。
    const rootSettings = {
      agentId: 'agent-1',
      agentName: 'JIJI',
      execution: createBuiltinExecution(MODEL_A, 'high', 'glm-5.3-flash'),
    }
    const realPayloadSettings = {
      agentId: 'agent-2',
      agentName: 'reviewer',
      execution: createBuiltinExecution(MODEL_A, 'max', 'glm-5.3-flash'),
    }
    const entries = [
      entry('root-1', 'ROOT', { settings: rootSettings }),
      entry('turn-1', 'TURN_START', { reason: 'INPUT', settings: rootSettings }),
      entry('user-1', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'hello' }])),
      entry('assistant-1', 'MESSAGE', {
        ...messagePayload('ASSISTANT', [{ type: 'text', text: 'ok' }]),
        assistantMetadata: {
          usage: { inputTokens: 100, outputTokens: 50, cacheReadTokens: 0, cacheWriteTokens: 0 },
        },
      }),
      entry('end-1', 'TURN_END', { outcome: 'COMPLETED', turnStartEntryId: 'turn-1' }),
      entry('settings-head', 'SETTINGS', {
        settings: realPayloadSettings,
        ownerThreadId: 'thread-root-1',
      }),
    ]

    const headTimeline = buildThreadTimeline(entries, [], [])
    const headMessages = headTimeline.messages
    expect(headMessages.map((m) => m.id)).toEqual([
      'entry:root-1',
      'user-1',
      'assistant-1',
      'meta-usage-entry-assistant-1',
      'entry:settings-head:agent',
      'entry:settings-head:model',
    ])
    expect(headMessages.some((m) => m.role === 'entry' && m.kind === 'unknown_entry')).toBe(false)
    const settingsChanges = headMessages.filter((m) => m.role === 'entry' && m.kind === 'settings_change')
    expect(settingsChanges).toHaveLength(2)
    expect(settingsChanges.map((m) => (m.role === 'entry' ? m.title : ''))).toEqual([
      'Agent 改为 reviewer',
      '模型改为 glm-5.3-flash (max)',
    ])
    // 变更的 subjectEntryId 和 createdAt 严格来自该 SETTINGS entry
    for (const change of settingsChanges) {
      expect(change.subjectEntryId).toBe('settings-head')
      expect(change.createdAt).toBe(1767225600)
    }

    const extendedEntries = [
      ...entries,
      entry('same-settings', 'SETTINGS', {
        settings: realPayloadSettings,
        ownerThreadId: 'thread-root-1',
      }),
      entry('turn-2', 'TURN_START', { reason: 'INPUT', settings: realPayloadSettings }),
      entry('user-2', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'continue' }])),
    ]
    const extendedMessages = buildThreadTimeline(extendedEntries, [], []).messages
    const turnEndMeta = extendedMessages.find(
      (m) => m.id === 'meta-usage-entry-assistant-1',
    )
    expect(turnEndMeta).toMatchObject({
      endEntryId: 'end-1',
      turnUsage: { input: 100, output: 50 },
      details: { input: 100, output: 50 },
    })

    // 确认后续同一个 SETTINGS 快照和同配置 TURN_START 没有重复发射任何 settings_change
    const allChanges = extendedMessages.filter((m) => m.role === 'entry' && m.kind === 'settings_change')
    expect(allChanges).toHaveLength(2)
    expect(allChanges.map((m) => m.id)).toEqual([
      'entry:settings-head:agent',
      'entry:settings-head:model',
    ])

    // 真正未知的类型仍保留兜底。
    const withUnknown = buildThreadTimeline([
      ...extendedEntries,
      entry('unknown-entry-1', 'SOMETHING_NEW' as EntryType, { data: 123 }),
    ], [], []).messages
    const unknownMsg = withUnknown.find((m) => m.id === 'entry:unknown-entry-1')
    expect(unknownMsg).toBeDefined()
    expect(unknownMsg).toMatchObject({
      role: 'entry',
      kind: 'unknown_entry',
      title: '未识别 Entry：SOMETHING_NEW',
    })
  })

  it('establishes a SETTINGS baseline without inventing changes and applies it after compaction', () => {
    const settings = {
      agentId: 'agent-1',
      agentName: 'JIJI',
      execution: createBuiltinExecution(MODEL_A, 'high', 'grok-4.7'),
    }
    const messages = buildThreadTimeline([
      entry('baseline', 'SETTINGS', { settings }),
      entry('compact', 'COMPACTION_START', {
        compaction: { mode: 'SUMMARY', cutEntryId: 'cut-1', childThreadId: null }, settings, ownerThreadId: 'thread-1',
      }),
      entry('summary', 'COMPACTION', { summaryText: 'Earlier work' }),
      entry('compact-end', 'COMPACTION_END', {
        outcome: 'COMPLETED', compactionStartEntryId: 'compact', continueModel: true,
      }),
      entry('changed', 'SETTINGS', {
        settings: { ...settings, execution: createBuiltinExecution(MODEL_A, 'xhigh', 'grok-4.7') },
      }),
    ], [], []).messages
    expect(messages.map(({ id }) => id)).toEqual(['entry:compact', 'entry:changed:model'])
    expect(messages[1]).toMatchObject({
      kind: 'settings_change', title: '模型改为 grok-4.7 (xhigh)',
    })
  })

  it('handles invalid SETTINGS snapshot by clearing baseline and recovers safely on next valid settings', () => {
    // 测试意图：无效的 SETTINGS 快照产生 invalid_settings 事件并清空 baseline，
    // 下一次有效 SETTINGS 仅重新建立 baseline，绝不伪造虚假变更。
    const initial = {
      agentId: 'agent-1',
      agentName: 'initial-agent',
      execution: createBuiltinExecution(MODEL_A, 'v1', 'm'),
    }
    const next = {
      agentId: 'agent-2',
      agentName: 'next-agent',
      execution: createBuiltinExecution(MODEL_A, 'v2', 'm'),
    }
    const timeline = buildThreadTimeline([
      entry('root-1', 'ROOT', { settings: initial }),
      // 损坏快照
      entry('bad-settings', 'SETTINGS', { settings: { broken: true } }),
      // 恢复快照：baseline 被重置，不再能产出与 initial 的 diff，重新建立 baseline
      entry('recover-settings', 'SETTINGS', { settings: next }),
      // 下一有效变更正常计算与 recover-settings 的差异
      entry('third-settings', 'SETTINGS', {
        settings: { ...next, agentId: 'agent-3', agentName: 'third-agent' },
      }),
    ], [], []).messages

    expect(timeline.map((m) => m.id)).toEqual([
      'entry:root-1',
      'entry:bad-settings',
      'entry:third-settings:agent',
    ])
    expect(timeline[1]).toMatchObject({
      kind: 'invalid_settings',
      title: '配置快照不可解析',
    })
    expect(timeline[2]).toMatchObject({
      kind: 'settings_change',
      title: 'Agent 改为 third-agent',
    })
  })

  it('appends a transient assistant modelStream overlay after durable entries', () => {
    const stream: RealtimeModelStream = {
      threadId: 'thread-1',
      invocationId: 'model-1',
      attempt: 1,
      sequence: 1,
      text: '正在输出',
      thinking: '正在思考',
      toolCalls: [],
      createdAt: Date.parse('2026-07-28T10:00:00Z'),
      status: 'streaming',
    }
    const live = buildThreadTimeline([], [], [], stream)
    const durable = buildThreadTimeline(
      [
        entry(
          '2',
          'MESSAGE',
          messagePayload('ASSISTANT', [
            { type: 'text', text: '正在输出' },
          ]),
        ),
      ],
      [],
      [],
      null,
    )

    expect(live.messages).toMatchObject([
      { role: 'assistant', text: '正在输出', thinking: '正在思考', status: 'streaming' },
    ])
    expect(durable.messages).toMatchObject([
      { role: 'assistant', text: '正在输出', status: 'done' },
    ])
    expect(durable.messages).toHaveLength(1)
  })

  it('projects streaming tool-call argument fragments before durable assistant tool_call entries exist', () => {
    const stream: RealtimeModelStream = {
      threadId: 'thread-1',
      invocationId: 'model-1',
      attempt: 1,
      sequence: 4,
      text: '',
      thinking: '',
      toolCalls: [
        {
          index: 0,
          id: 'call-write',
          name: 'write',
          argumentsJson: '{"path":"App.java","content":"class App {}"}',
        },
      ],
      createdAt: Date.parse('2026-07-28T10:00:00Z'),
      status: 'streaming',
    }

    const timeline = buildThreadTimeline([], [], [], stream)

    expect(timeline.messages).toMatchObject([
      {
        role: 'tool',
        phase: 'call',
        toolName: 'write',
        rendererKey: 'write',
        arguments: '{"path":"App.java","content":"class App {}"}',
        status: 'streaming',
      },
    ])
  })

  it('projects active failed attempts before the current realtime attempt', () => {
    const stream: RealtimeModelStream = {
      threadId: 'thread-1',
      invocationId: 'model-1',
      attempt: 2,
      sequence: 1,
      text: 'current output',
      thinking: 'current plan',
      toolCalls: [],
      createdAt: Date.parse('2026-07-28T10:00:03Z'),
      status: 'streaming',
    }
    const timeline = buildThreadTimeline(
      [entry('user-1', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: '请求' }]))],
      [],
      [],
      stream,
      null,
      [generationFailure()],
    )

    expect(timeline.messages).toMatchObject([
      {
        role: 'user',
        text: '请求',
      },
      {
        role: 'model_attempt_failure',
        attempt: 1,
        sequence: '3',
        text: 'partial answer',
        thinking: 'partial thinking',
        errorCode: 'TRANSIENT',
        errorMessage: 'try later',
        retryAt: 1785232805000,
        nextAttempt: 2,
      },
      {
        role: 'assistant',
        text: 'current output',
        thinking: 'current plan',
      },
    ])
    expect(timeline.messages.map((message) => message.role)).toEqual([
      'user',
      'model_attempt_failure',
      'assistant',
    ])
  })

  it('suppresses the stale realtime overlay once the same attempt is durably failed', () => {
    const stale: RealtimeModelStream = {
      threadId: 'thread-1',
      invocationId: 'model-1',
      attempt: 1,
      sequence: 3,
      text: 'partial answer',
      thinking: 'partial thinking',
      toolCalls: [],
      createdAt: Date.parse('2026-07-28T10:00:00Z'),
      status: 'streaming',
    }

    const timeline = buildThreadTimeline(
      [],
      [],
      [],
      stale,
      null,
      [generationFailure()],
    )

    expect(timeline.messages).toMatchObject([
      {
        role: 'model_attempt_failure',
        attempt: 1,
        text: 'partial answer',
        thinking: 'partial thinking',
      },
    ])
    expect(timeline.messages).toHaveLength(1)
  })

  it('does not let a malformed snapshot failure hide the current realtime overlay', () => {
    const current: RealtimeModelStream = {
      threadId: 'thread-1',
      invocationId: 'model-1',
      attempt: 1,
      sequence: 3,
      text: 'current output',
      thinking: '',
      toolCalls: [],
      createdAt: Date.parse('2026-07-28T10:00:00Z'),
      status: 'streaming',
    }
    // 非 canonical sequence（带前导零）不是合法失败事实，必须被整条丢弃。
    const malformed = generationFailure({
      sequence: '03',
    })

    const timeline = buildThreadTimeline([], [], [], current, null, [malformed])

    expect(timeline.messages).toMatchObject([
      {
        role: 'assistant',
        text: 'current output',
      },
    ])
    expect(timeline.messages).toHaveLength(1)
  })

  it('only marks a failure as live while its next Provider attempt is still pending', () => {
    const failure = generationFailure()
    const pending = buildThreadTimeline(
      [],
      [],
      [],
      null,
      null,
      [failure],
      activeAssistantOutput('READY', 1),
    )
    const running = buildThreadTimeline(
      [],
      [],
      [],
      null,
      null,
      [failure],
      activeAssistantOutput('RUNNING', 2),
    )

    expect(pending.messages[0]).toMatchObject({
      role: 'model_attempt_failure',
      generationId: 'model-1',
      nextAttempt: 2,
    })
    expect(running.messages[0]).toMatchObject({
      role: 'model_attempt_failure',
      nextAttempt: 2,
    })
    expect(running.messages[0]).not.toHaveProperty('generationId')
  })

  it('projects a terminal pending attempt as partial content plus a separate error', () => {
    // 终止态 typed 输出：contents 承载 partial 正文，error 承载稳定错误码与原文。
    const terminal = activeAssistantOutput('FAILED', 2, {
      sequence: '7',
      contents: [
        { type: 'text', text: 'terminal partial' },
        { type: 'thinking', text: 'terminal thinking' },
      ],
      error: { code: 'INVALID_REQUEST', message: 'terminal failure' },
    })

    const timeline = buildThreadTimeline(
      [],
      [],
      [],
      activeOutputStream(terminal),
      null,
      [],
      terminal,
    )

    expect(timeline.messages).toMatchObject([
      {
        role: 'model_attempt_failure',
        attempt: 2,
        sequence: '7',
        text: 'terminal partial',
        thinking: 'terminal thinking',
        errorCode: 'INVALID_REQUEST',
        errorMessage: 'terminal failure',
        retryAt: null,
        nextAttempt: null,
      },
    ])
  })

  it('keeps the terminal barrier visible when its attempt was already recorded as failed', () => {
    const terminal = activeAssistantOutput('FAILED', 1, {
      error: { code: 'INVALID_REQUEST', message: 'retry budget exhausted' },
    })

    const timeline = buildThreadTimeline(
      [],
      [],
      [],
      activeOutputStream(terminal),
      null,
      [generationFailure()],
      terminal,
    )

    expect(timeline.messages.map((message) => message.role)).toEqual([
      'model_attempt_failure',
      'assistant',
    ])
    expect(timeline.messages[1]).toMatchObject({
      role: 'assistant',
      text: 'retry budget exhausted',
      status: 'error',
    })
  })

  it('projects a pending cancellation checkpoint like the durable aborted Entry', () => {
    const cancelled = activeAssistantOutput('CANCELLED', 1, {
      sequence: '4',
      contents: [
        { type: 'text', text: 'stopped partial' },
        { type: 'thinking', text: 'stopped thinking' },
      ],
    })

    const timeline = buildThreadTimeline(
      [],
      [],
      [],
      activeOutputStream(cancelled),
      null,
      [],
      cancelled,
    )

    expect(timeline.messages).toMatchObject([
      {
        role: 'assistant',
        text: 'stopped partial',
        thinking: 'stopped thinking',
        status: 'done',
        aborted: true,
      },
    ])
  })

  it('projects typed active output contents as streaming and done assistant cards', () => {
    // 意图：公共活跃输出的 contents 才是 transcript 正文来源；READY（尚无内容）
    // 不产生任何 transcript 正文，只在事件视图里保持 pending。
    const running = activeAssistantOutput('RUNNING', 1, {
      sequence: '4',
      contents: [
        { type: 'text', text: '正在输出' },
        { type: 'thinking', text: '正在思考' },
      ],
    })
    const streaming = buildThreadTimeline(
      [],
      [],
      [],
      activeOutputStream(running),
      null,
      [],
      running,
    )
    expect(streaming.messages).toMatchObject([
      { role: 'assistant', text: '正在输出', thinking: '正在思考', status: 'streaming' },
    ])

    const succeeded = activeAssistantOutput('SUCCEEDED', 1, {
      sequence: '5',
      contents: [{ type: 'text', text: '完成' }],
    })
    const done = buildThreadTimeline(
      [],
      [],
      [],
      activeOutputStream(succeeded),
      null,
      [],
      succeeded,
    )
    expect(done.messages).toMatchObject([
      { role: 'assistant', text: '完成', status: 'done' },
    ])

    const ready = activeAssistantOutput('READY', 1)
    const pending = buildThreadTimeline(
      [],
      [],
      [],
      activeOutputStream(ready),
      null,
      [],
      ready,
    )
    expect(pending.messages).toEqual([])
  })

  it('keeps multiple active failed attempts ordered and separate', () => {
    const failures = [
      generationFailure({
        attempt: 2,
        sequence: '4',
        text: 'second partial',
        thinking: 'second thinking',
        errorMessage: 'second error',
      }),
      generationFailure(),
      generationFailure(),
    ]

    const timeline = buildThreadTimeline([], [], [], null, null, failures)
    const projected = timeline.messages.filter(
      (message) => message.role === 'model_attempt_failure',
    )

    expect(projected.map((message) => message.attempt)).toEqual([1, 2])
    expect(projected.map((message) => message.text)).toEqual([
      'partial answer',
      'second partial',
    ])
    expect(projected[0]).not.toBe(projected[1])
  })

  it('keeps non-canonical Entry types visible as an unknown durable event', () => {
    const malformed = {
      ...entry('1', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'hidden' }])),
      entryType: 'message',
    } as unknown as HarnessSessionEntryDTO

    expect(buildThreadTimeline([malformed], [], []).messages).toMatchObject([
      {
        role: 'entry',
        kind: 'unknown_entry',
        title: '未识别 Entry：message',
        subjectEntryId: '1',
      },
    ])
  })

  it('keeps a blank payload Entry inspectable through the durable Entry fallback', () => {
    const root = {
      ...entry('root', 'ROOT', {}),
      payload: '',
    }

    const timeline = buildThreadTimeline([root], [], [])

    expect(timeline.messages).toMatchObject([
      { role: 'entry', kind: 'invalid_settings', subjectEntryId: 'root' },
    ])
  })

  it('keeps a blank Entry type inspectable instead of dropping it', () => {
    const malformed = {
      ...entry('unknown', 'ROOT', {}),
      entryType: '' as unknown as EntryType,
    }

    const timeline = buildThreadTimeline([malformed], [], [])

    expect(timeline.messages).toMatchObject([
      {
        role: 'entry',
        kind: 'unknown_entry',
        title: '未识别 Entry：未知类型',
        subjectEntryId: 'unknown',
      },
    ])
  })

  it('keeps QUEUED USER_MESSAGE inputs out of the transcript', () => {
    const timeline = buildThreadTimeline(
      [entry('2', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: '第一句' }]))],
      [command('in-2', '1', 'USER_MESSAGE', messagePayload('USER', [{ type: 'text', text: '排队中' }]), 'QUEUED')],
      [],
    )
    expect(timeline.messages).toMatchObject([{ role: 'user', text: '第一句' }])
    expect(timeline.queuedMessages).toMatchObject([
      { idempotencyKey: 'cid-in-2', role: 'user', text: '排队中', sequence: '1' },
    ])
    expect(timeline.hasPendingInputs).toBe(true)
  })

  it('preserves backend mailbox order instead of sorting inputs in the frontend', () => {
    const first = command('in-2', '2', 'USER_MESSAGE', messagePayload('USER', [{ type: 'text', text: '后端第一条' }]), 'QUEUED')
    const second = command('in-1', '1', 'USER_MESSAGE', messagePayload('USER', [{ type: 'text', text: '后端第二条' }]), 'QUEUED')

    const timeline = buildThreadTimeline([], [first, second], [])

    expect(timeline.messages).toEqual([])
    expect(timeline.queuedMessages.map((message) => message.text)).toEqual(['后端第一条', '后端第二条'])
  })

  it('never bridges APPLIED inputs into the transcript; Entries are authoritative', () => {
    const timeline = buildThreadTimeline(
      [],
      [command('in-1', '1', 'USER_MESSAGE', messagePayload('USER', [{ type: 'text', text: '仍可见' }]), 'APPLIED')],
      [],
    )
    expect(timeline.messages).toEqual([])
    expect(timeline.queuedMessages).toEqual([])
    expect(timeline.hasPendingInputs).toBe(false)
  })

  it('dedupes applied USER_MESSAGE inputs once Entry appears', () => {
    const timeline = buildThreadTimeline(
      [entry('11', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: '已落库' }]))],
      [command('in-1', '1', 'USER_MESSAGE', messagePayload('USER', [{ type: 'text', text: '已落库' }]), 'APPLIED')],
      [],
    )
    expect(timeline.messages.filter((message) => message.role === 'user')).toHaveLength(1)
    expect(timeline.messages).toMatchObject([{ role: 'user', text: '已落库', id: '11' }])
    expect(timeline.hasPendingInputs).toBe(false)
  })

  it('keeps terminal assistant errors visible before a later successful response', () => {
    const timeline = buildThreadTimeline(
      [
        entry('1', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: '问题' }])),
        entry('2', 'ASSISTANT_ERROR', { error: { kind: 'TRANSIENT', message: '第一次失败' } }),
        entry('3', 'ASSISTANT_ERROR', { error: { kind: 'TRANSIENT', message: '第二次失败' } }),
        entry('4', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: '最终成功' }])),
      ],
      [],
      [],
    )

    expect(timeline.messages).toMatchObject([
      { id: '1', role: 'user', text: '问题' },
      { id: '2', role: 'assistant', text: '助手回复失败', status: 'error' },
      { id: '3', role: 'assistant', text: '助手回复失败', status: 'error' },
      { id: '4', role: 'assistant', text: '最终成功', status: 'done' },
    ])
  })

  it('projects control boundaries as no entry rows plus the TURN_END footer meta', () => {
    const settings = {
      agentId: 'agent-1', agentName: 'JIJI', execution: createBuiltinExecution(MODEL_A, 'default', 'model'),
    }
    const timeline = buildThreadTimeline(
      [
        entry('0', 'ROOT', { settings }),
        entry('1', 'TURN_START', { reason: 'INPUT', settings }),
        entry('2', 'TURN_END', {
          turnStartEntryId: '1',
          outcome: 'COMPLETED',
          continueModel: false,
          reason: 'no-continuation',
        }),
        entry('3', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'next turn' }])),
      ],
      [],
      [],
    )

    // TURN_START 不投影；TURN_END 恒定投影一条携带真实 Entry id 的页脚 meta
    // （回合 footer 的“从此处分支”只认这个 id，与 usage 是否存在无关）。
    expect(timeline.messages.map((m) => m.id)).toEqual([
      'entry:0',
      'meta-turn-end-2',
      '3',
    ])
    expect(timeline.messages[1]?.role).toBe('meta')
    // endEntryId 由 usage-owner 加在共享类型上；合并后可直接读字段。
    expect((timeline.messages[1] as { endEntryId?: string } | undefined)?.endEntryId).toBe('2')
    expect(timeline.messages.find((m) => m.role === 'entry' && m.kind === 'unknown_entry')).toBeUndefined()
  })

  it('projects durable TOOL results with correlated tool_call arguments', () => {
    const timeline = buildThreadTimeline(
      [
        entry(
          '40',
          'MESSAGE',
          messagePayload('ASSISTANT', [
            {
              type: 'tool_call',
              toolCallId: 'call-1',
              toolName: 'shell',
              rendererKey: 'shell-command',
              argumentsJson: '{"command":"ls"}',
            },
            { type: 'text', text: 'run' },
          ]),
        ),
        entry(
          '41',
          'MESSAGE',
          messagePayload('TOOL', [
            {
              type: 'tool_result',
              toolCallId: 'call-1',
              toolName: 'shell',
              rendererKey: 'shell-command',
              error: false,
              detailsJson: '{}',
              contents: [
                { type: 'text', text: 'ok' },
                { type: 'json', json: '{"nested":true,"n":1}' },
                { type: 'json', json: '[1,2]' },
                // Durable codec stores json content as raw text, including string scalars.
                { type: 'json', json: '"{\\"nested\\":true}"' },
                { type: 'json', json: { nested: true } },
              ],
            },
          ]),
        ),
      ],
      [],
      [],
    )
    expect(timeline.messages).toMatchObject([
      { role: 'assistant', text: 'run', status: 'done' },
      {
        role: 'tool',
        phase: 'call',
        toolName: 'shell',
        rendererKey: 'shell-command',
        arguments: '{"command":"ls"}',
        contents: [],
        status: 'done',
      },
      {
        role: 'tool',
        phase: 'result',
        toolName: 'shell',
        rendererKey: 'shell-command',
        arguments: '{"command":"ls"}',
        contents: [
          { type: 'text', text: 'ok' },
          { type: 'json', value: { nested: true, n: 1 } },
          { type: 'json', value: [1, 2] },
          { type: 'json', value: '{"nested":true}' },
        ],
        status: 'done',
      },
    ])
  })

  it('overlays tool invocation status/approval/partial onto the durable tool call', () => {
    const invocations: ToolInvocationDTO[] = [
      {
        id: 'inv-1',
        threadId: 'thread-1',
        turnStartEntryId: 'turn-1',
        assistantEntryId: '40',
        callIndex: 0,
        status: 'WAITING_APPROVAL',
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
        approval: { required: true, decision: null, decisionId: null },
        result: null,
        error: null,
        createdAt: 1785232800000,
        updatedAt: 1785232800000,
      },
    ]
    const toolStreams = new Map<string, RealtimeToolStream>([
      ['inv-1', {
        threadId: 'thread-1',
        invocationId: 'inv-1',
        attempt: 1,
        toolCallId: 'call-1',
        text: 'streaming partial output',
        error: false,
        createdAt: Date.parse('2026-07-28T10:00:01Z'),
      }],
    ])
    const timeline = buildThreadTimeline(
      [
        entry(
          '40',
          'MESSAGE',
          messagePayload('ASSISTANT', [
            {
              type: 'tool_call',
              toolCallId: 'call-1',
              toolName: 'shell',
              rendererKey: 'shell',
              argumentsJson: '{"command":"ls"}',
            },
          ]),
        ),
      ],
      [],
      invocations,
      null,
      toolStreams,
    )

    const call = timeline.messages.find((m): m is ToolDialogueMessage => m.role === 'tool' && m.phase === 'call')
    expect(call).toMatchObject({
      role: 'tool',
      phase: 'call',
      status: 'done',
      invocationStatus: 'WAITING_APPROVAL',
      invocationId: 'inv-1',
      partialContents: [{ type: 'text', text: 'streaming partial output' }],
      approval: { required: true, decision: null, decisionId: null },
    })
  })

  it('retains the invocation route id and structured capability failure separately from work affinity', () => {
    const timeline = buildThreadTimeline(
      [entry('40', 'MESSAGE', messagePayload('ASSISTANT', [{
        type: 'tool_call', toolCallId: 'cap-call', toolName: 'shell', rendererKey: 'shell',
        argumentsJson: '{"command":"uname -a"}',
      }]))],
      [],
      [invocation('cap-inv', '40', 'cap-call', {
        status: 'FAILED',
        environmentId: 'invocation-route-environment',
        requiredEnvironmentId: 'work-affinity-environment',
        error: { kind: 'CAPABILITY_UNAVAILABLE', message: 'unsupported' },
      })],
    )
    const call = timeline.messages.find((item): item is ToolDialogueMessage =>
      item.role === 'tool' && item.phase === 'call')

    expect(call).toMatchObject({
      environmentId: 'invocation-route-environment',
      requiredEnvironmentId: 'work-affinity-environment',
      errorKind: 'CAPABILITY_UNAVAILABLE',
    })
  })

  it('projects overlays by durable identity, never by reused toolCallId on an older Entry', () => {
    const invocation: ToolInvocationDTO = {
      id: 'inv-2',
      threadId: 'thread-1',
      turnStartEntryId: 'turn-1',
      assistantEntryId: '41',
      callIndex: 0,
      status: 'WAITING_APPROVAL',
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
      approval: { required: true, decision: null, decisionId: null },
      result: null,
      error: null,
      createdAt: 1785232800000,
      updatedAt: 1785232800000,
    }
    const toolStreams = new Map<string, RealtimeToolStream>([
      ['inv-2', {
        threadId: 'thread-1',
        invocationId: 'inv-2',
        attempt: 1,
        toolCallId: 'call-1',
        text: 'second-turn partial output',
        error: false,
        createdAt: Date.parse('2026-07-28T10:00:01Z'),
      }],
    ])
    const timeline = buildThreadTimeline(
      [
        entry(
          '40',
          'MESSAGE',
          messagePayload('ASSISTANT', [
            {
              type: 'tool_call',
              toolCallId: 'call-1',
              toolName: 'shell',
              rendererKey: 'shell',
              argumentsJson: '{"command":"ls"}',
            },
          ]),
        ),
        entry(
          '41',
          'MESSAGE',
          messagePayload('ASSISTANT', [
            {
              type: 'tool_call',
              toolCallId: 'call-1',
              toolName: 'shell',
              rendererKey: 'shell',
              argumentsJson: '{"command":"ls"}',
            },
          ]),
        ),
      ],
      [],
      [invocation],
      null,
      toolStreams,
    )

    const calls = timeline.messages.filter((m) => m.role === 'tool' && m.phase === 'call')
    expect(calls).toHaveLength(2)
    // 两个持久调用在序号 0 处共用 toolCallId 'call-1'，但只有 invocation 真实所属的
    // Entry 才允许接收 streaming/approval/invocationId/partial。
    expect(calls[0]).toMatchObject({
      subjectEntryId: '40',
      toolCallId: 'call-1',
      status: 'done',
    })
    expect(calls[0]).not.toHaveProperty('invocationId')
    expect(calls[0]).not.toHaveProperty('partialContents')
    expect(calls[0]).not.toHaveProperty('approval')
    expect(calls[1]).toMatchObject({
      subjectEntryId: '41',
      toolCallId: 'call-1',
      status: 'done',
      invocationStatus: 'WAITING_APPROVAL',
      invocationId: 'inv-2',
      partialContents: [{ type: 'text', text: 'second-turn partial output' }],
      approval: { required: true, decision: null, decisionId: null },
    })
  })

  it('does not project an invocation whose toolCallId disagrees with the durable call', () => {
    const invocation: ToolInvocationDTO = {
      id: 'inv-3',
      threadId: 'thread-1',
      turnStartEntryId: 'turn-1',
      assistantEntryId: '42',
      callIndex: 0,
      status: 'WAITING_APPROVAL',
      attempt: 1,
      toolCallId: 'call-other',
      queuedBehindToolCallId: null,
      toolName: 'shell',
      rendererKey: 'shell',
      environmentId: null,
      requiredEnvironmentId: null,
      waitingForEnvironment: false,
      requiredEnvironmentName: null,
      environmentWaitFreshnessAt: null,
      argumentsJson: '{"command":"ls"}',
      approval: { required: true, decision: null, decisionId: null },
      result: null,
      error: null,
      createdAt: 1785232800000,
      updatedAt: 1785232800000,
    }
    const timeline = buildThreadTimeline(
      [
        entry(
          '42',
          'MESSAGE',
          messagePayload('ASSISTANT', [
            {
              type: 'tool_call',
              toolCallId: 'call-1',
              toolName: 'shell',
              rendererKey: 'shell',
              argumentsJson: '{"command":"ls"}',
            },
          ]),
        ),
      ],
      [],
      [invocation],
    )
    expect(timeline.messages).toMatchObject([
      {
        role: 'tool',
        phase: 'call',
        subjectEntryId: '42',
        toolCallId: 'call-1',
        status: 'done',
      },
    ])
    const call = timeline.messages.find((m): m is ToolDialogueMessage => m.role === 'tool' && m.phase === 'call')
    expect(call).not.toHaveProperty('invocationId')
    expect(call).not.toHaveProperty('partial')
    expect(call).not.toHaveProperty('approval')
  })

  it('separates durable transcript from a later queued mailbox input', () => {
    const timeline = buildThreadTimeline(
      [
        entry('10', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: '先回答' }])),
      ],
      [
        command('in-2', '1', 'USER_MESSAGE', messagePayload('USER', [{ type: 'text', text: '第二句' }]), 'QUEUED'),
      ],
      [],
    )
    expect(timeline.messages).toMatchObject([{ role: 'assistant', text: '先回答' }])
    expect(timeline.queuedMessages).toMatchObject([{ role: 'user', text: '第二句' }])
  })

  it('preserves backend Entry path order when wall-clock timestamps regress', () => {
    const timeline = buildThreadTimeline(
      [
        { ...entry('1', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'A' }])), createdAt: 1767225603 },
        { ...entry('2', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'B' }])), createdAt: 1767225601 },
        { ...entry('3', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'C' }])), createdAt: 1767225602 },
      ],
      [],
      [],
    )
    expect(timeline.messages.map((message) => 'text' in message ? message.text : '')).toEqual(['A', 'B', 'C'])
  })

  it('keeps multi-turn USER then ASSISTANT causality when child timestamps regress', () => {
    const timeline = buildThreadTimeline(
      [
        { ...entry('1', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: '问题一' }])), createdAt: 1767225603 },
        { ...entry('2', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: '回答一' }])), createdAt: 1767225601 },
        { ...entry('3', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: '问题二' }])), createdAt: 1767225606 },
        { ...entry('4', 'MESSAGE', messagePayload('ASSISTANT', [{ type: 'text', text: '回答二' }])), createdAt: 1767225604 },
      ],
      [],
      [],
    )

    expect(timeline.messages.map((message) => [message.role, 'text' in message ? message.text : ''])).toEqual([
      ['user', '问题一'],
      ['assistant', '回答一'],
      ['user', '问题二'],
      ['assistant', '回答二'],
    ])
  })

  it('does not inspect createdAt when projecting the backend Entry path', () => {
    const timeline = buildThreadTimeline(
      [
        { ...entry('1', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'late-valid' }])), createdAt: 1767225603 },
        { ...entry('2', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'invalid' }])), createdAt: Number.NaN },
        { ...entry('3', 'MESSAGE', messagePayload('USER', [{ type: 'text', text: 'early-valid' }])), createdAt: 1767225601 },
      ],
      [],
      [],
    )
    expect(timeline.messages.map((message) => 'text' in message ? message.text : '')).toEqual(['late-valid', 'invalid', 'early-valid'])
  })

  it('projects terminal invocation error overlay and drops partial on attempt mismatch', () => {
    // overlay 与 invocation 的 attempt 不一致时视为陈旧（不投影 partial）；终态
    // error 存在时 status 投影为 error，partial 错误文案来自 errorText。
    const invocations: ToolInvocationDTO[] = [
      invocation('inv-term', '40', 'call-1', {
        status: 'FAILED',
        attempt: 1,
        result: null,
        error: { message: 'tool crashed' },
        approval: null,
      }),
    ]
    const staleStream: RealtimeToolStream = {
      threadId: 'thread-1',
      invocationId: 'inv-term',
      attempt: 2,
      toolCallId: 'call-1',
      text: 'stale partial',
      error: false,
      createdAt: Date.parse('2026-07-28T10:00:01Z'),
    }
    const timeline = buildThreadTimeline(
      [
        entry(
          '40',
          'MESSAGE',
          messagePayload('ASSISTANT', [
            {
              type: 'tool_call',
              toolCallId: 'call-1',
              toolName: 'shell',
              rendererKey: 'shell',
              argumentsJson: '{"command":"ls"}',
            },
          ]),
        ),
      ],
      [],
      invocations,
      null,
      new Map([['inv-term', staleStream]]),
    )
    const call = timeline.messages.find((m): m is ToolDialogueMessage => m.role === 'tool' && m.phase === 'call')
    expect(call).toMatchObject({
      role: 'tool',
      phase: 'call',
      status: 'error',
      invocationId: 'inv-term',
    })
    // attempt 不一致的 overlay 不投影 partial / partialErrorText（builder 显式
    // 赋 undefined own property，因此用 toBeUndefined 断言）。
    expect(call?.partialContents).toBeUndefined()
    expect(call?.partialErrorText).toBeUndefined()
  })

  it('projects terminal success via result and drops the stale streaming overlay', () => {
    // result 已物化的终态 overlay：status 投影为 done，partial 字段消失。
    const invocations: ToolInvocationDTO[] = [
      invocation('inv-done', '40', 'call-1', {
        status: 'SUCCEEDED',
        attempt: 1,
        result: { contents: [{ type: 'text', text: 'ok' }], error: false },
        error: null,
        approval: null,
      }),
    ]
    const liveStream: RealtimeToolStream = {
      threadId: 'thread-1',
      invocationId: 'inv-done',
      attempt: 1,
      toolCallId: 'call-1',
      text: 'streaming partial',
      error: false,
      createdAt: Date.parse('2026-07-28T10:00:01Z'),
    }
    const timeline = buildThreadTimeline(
      [
        entry(
          '40',
          'MESSAGE',
          messagePayload('ASSISTANT', [
            {
              type: 'tool_call',
              toolCallId: 'call-1',
              toolName: 'shell',
              rendererKey: 'shell',
              argumentsJson: '{"command":"ls"}',
            },
          ]),
        ),
      ],
      [],
      invocations,
      null,
      new Map([['inv-done', liveStream]]),
    )
    const call = timeline.messages.find((m): m is ToolDialogueMessage => m.role === 'tool' && m.phase === 'call')
    expect(call).toMatchObject({
      role: 'tool',
      phase: 'call',
      status: 'done',
      invocationId: 'inv-done',
    })
    // 终态 result 到达后，同 attempt 的旧 partial 不再覆盖最终正文。
    expect(call?.partialContents).toBeUndefined()
    expect(timeline.messages.find((message) => message.role === 'tool' && message.phase === 'result'))
      .toMatchObject({ contents: [{ type: 'text', text: 'ok' }], status: 'done' })
  })

  it('deduplicates tool invocations by assistantEntryId:callIndex identity', () => {
    // 同一持久身份（assistantEntryId:callIndex）的重复 invocation 只取第一条：
    // 第二条不得改写第一条的 overlay（保持第一条的 approval 状态）。
    const duplicates: ToolInvocationDTO[] = [
      invocation('inv-a', '40', 'call-1', {
        status: 'WAITING_APPROVAL',
        attempt: 1,
        approval: { required: true, decision: null, decisionId: null },
      }),
      invocation('inv-b', '40', 'call-1', {
        status: 'RUNNING',
        attempt: 1,
        approval: null,
      }),
    ]
    const timeline = buildThreadTimeline(
      [
        entry(
          '40',
          'MESSAGE',
          messagePayload('ASSISTANT', [
            {
              type: 'tool_call',
              toolCallId: 'call-1',
              toolName: 'shell',
              rendererKey: 'shell',
              argumentsJson: '{"command":"ls"}',
            },
          ]),
        ),
      ],
      [],
      duplicates,
    )
    const call = timeline.messages.find((m): m is ToolDialogueMessage => m.role === 'tool' && m.phase === 'call')
    expect(call).toMatchObject({
      invocationId: 'inv-a',
      approval: { required: true, decision: null, decisionId: null },
    })
    // 第二条 invocation 未命中（byDurableIdentity 去重），overlay 无 partial。
    expect(call?.partialContents).toBeUndefined()
  })

  it('skips overlay when invocation rendererKey disagrees with the durable call', () => {
    // 只有 rendererKey 也精确匹配的 invocation 才允许投影：不同 renderer 的
    // invocation 不能覆盖 durable tool call 的展示身份。
    const mismatched: ToolInvocationDTO[] = [
      invocation('inv-key', '40', 'call-1', {
        status: 'WAITING_APPROVAL',
        attempt: 1,
        rendererKey: 'other-renderer',
        approval: { required: true, decision: null, decisionId: null },
      }),
    ]
    const timeline = buildThreadTimeline(
      [
        entry(
          '40',
          'MESSAGE',
          messagePayload('ASSISTANT', [
            {
              type: 'tool_call',
              toolCallId: 'call-1',
              toolName: 'shell',
              rendererKey: 'shell',
              argumentsJson: '{"command":"ls"}',
            },
          ]),
        ),
      ],
      [],
      mismatched,
    )
    const call = timeline.messages.find((m): m is ToolDialogueMessage => m.role === 'tool' && m.phase === 'call')
    expect(call).toMatchObject({ subjectEntryId: '40', toolCallId: 'call-1', status: 'done' })
    expect(call).not.toHaveProperty('invocationId')
    expect(call).not.toHaveProperty('approval')
    expect(timeline.messages.filter((m) => m.role === 'tool' && m.phase === 'result')).toEqual([])
  })

  it('shows a succeeded sibling result while another tool in the batch is still waiting', () => {
    // 同批兄弟仍 WAITING_APPROVAL 时，已成功调用必须按自身 result 展示，不能一起 pending。
    const timeline = buildThreadTimeline(
      [
        entry('40', 'MESSAGE', messagePayload('ASSISTANT', [
          toolCallContent('call-ok', 0),
          toolCallContent('call-ask', 1),
        ])),
      ],
      [],
      [
        invocation('inv-ok', '40', 'call-ok', {
          status: 'SUCCEEDED',
          callIndex: 0,
          result: {
            contents: [
              { type: 'text', text: 'listed files' },
              { type: 'resource', uri: 'blob-upload:00000000-0000-4000-8000-000000000001', mediaType: 'text/plain', name: 'out.txt', size: 4, sha256: 'a'.repeat(64) },
            ],
            error: false,
          },
          environmentId: 'env-must-not-be-thread',
        }),
        invocation('inv-ask', '40', 'call-ask', {
          status: 'WAITING_APPROVAL',
          callIndex: 1,
          toolCallId: 'call-ask',
          approval: { required: true, decision: null, decisionId: null },
        }),
      ],
      null,
      null,
      [],
      activeAssistantOutput('RUNNING', 1),
    )
    const tools = timeline.messages.filter((message) => message.role === 'tool')
    expect(tools).toMatchObject([
      { phase: 'call', toolCallId: 'call-ok', status: 'done', threadId: 'thread-1' },
      {
        phase: 'result',
        toolCallId: 'call-ok',
        contents: [
          { type: 'text', text: 'listed files' },
          expect.objectContaining({ type: 'resource' }),
        ],
        status: 'done',
      },
      { phase: 'call', toolCallId: 'call-ask', status: 'done', invocationStatus: 'WAITING_APPROVAL', threadId: 'thread-1' },
    ])
    // 有序内容：文本在前、资源在后，不被压平成「全部文本 + 全部附件」。
    expect(tools[1]?.role === 'tool' ? tools[1].contents : []).toEqual([
      { type: 'text', text: 'listed files' },
      expect.objectContaining({
        type: 'resource',
        attachment: expect.objectContaining({ name: 'out.txt', mime: 'text/plain' }),
      }),
    ])
    const waiting = tools.find((message) => message.toolCallId === 'call-ask')
    expect(waiting?.role === 'tool' ? waiting.partialContents : ['present']).toBeUndefined()
    expect(tools.filter((message) => message.phase === 'result')).toHaveLength(1)
  })

  it('projects failed, error-result, and unmatched invocations without treating argument completion as success', () => {
    // error=true 即使 invocation SUCCEEDED 也是错误；FAILED/UNKNOWN/CANCELLED 无正文同样是错误。
    // 身份不匹配或没有终态证据时保持 pending，不能把 durable call.status=done 当成成功。
    const failed = buildThreadTimeline(
      [assistantCalls(['call-error', 'call-failed', 'call-unknown', 'call-cancelled', 'call-live'])],
      [],
      [
        invocation('inv-error', '40', 'call-error', {
          status: 'SUCCEEDED',
          callIndex: 0,
          result: { contents: [{ type: 'text', text: 'rejected' }], error: true },
        }),
        invocation('inv-failed', '40', 'call-failed', {
          status: 'FAILED',
          callIndex: 1,
          toolCallId: 'call-failed',
        }),
        invocation('inv-unknown', '40', 'call-unknown', {
          status: 'UNKNOWN',
          callIndex: 2,
          toolCallId: 'call-unknown',
          error: { message: 'lost' },
        }),
        invocation('inv-cancelled', '40', 'call-cancelled', {
          status: 'CANCELLED',
          callIndex: 3,
          toolCallId: 'call-cancelled',
        }),
        invocation('inv-live', '40', 'call-live', {
          status: 'RUNNING',
          callIndex: 4,
          toolCallId: 'call-live',
        }),
      ],
    )
    expect(failed.messages.filter((message) => message.role === 'tool')).toMatchObject([
      { toolCallId: 'call-error', phase: 'call', status: 'error' },
      {
        toolCallId: 'call-error',
        phase: 'result',
        status: 'error',
        contents: [{ type: 'text', text: 'rejected' }],
      },
      { toolCallId: 'call-failed', phase: 'call', status: 'error' },
      { toolCallId: 'call-failed', phase: 'result', status: 'error' },
      { toolCallId: 'call-unknown', phase: 'call', status: 'error' },
      { toolCallId: 'call-unknown', phase: 'result', status: 'error' },
      { toolCallId: 'call-cancelled', phase: 'call', status: 'error' },
      { toolCallId: 'call-cancelled', phase: 'result', status: 'error' },
      { toolCallId: 'call-live', phase: 'call', status: 'streaming' },
    ])

    const mismatched = buildThreadTimeline(
      [assistantCalls(['call-1'])],
      [],
      [invocation('inv-other-entry', 'other-entry', 'call-1', {
        status: 'SUCCEEDED',
        result: { contents: [{ type: 'text', text: 'wrong call' }], error: false },
      })],
    )
    expect(mismatched.messages.filter((message) => message.role === 'tool')).toMatchObject([
      { phase: 'call', status: 'done' },
    ])
  })

  it('keeps a reused toolCallId on the current assistant independent of an older result', () => {
    // 历史 assistant A 的 result 不能按 toolCallId 屏蔽当前 assistant B 的 transient result。
    const timeline = buildThreadTimeline(
      [
        entry('A', 'MESSAGE', messagePayload('ASSISTANT', [toolCallContent('x', 0)])),
        entry('A-result', 'MESSAGE', {
          ...messagePayload('TOOL', [{
            type: 'tool_result',
            toolCallId: 'x',
            toolName: 'shell',
            rendererKey: 'shell',
            error: false,
            contents: [{ type: 'text', text: 'old output' }],
          }]),
          toolResultMetadata: {
            assistantEntryId: 'A',
            callIndex: 0,
            status: 'SUCCEEDED',
            reason: null,
          },
        }),
        entry('B', 'MESSAGE', messagePayload('ASSISTANT', [toolCallContent('x', 0)])),
      ],
      [],
      [invocation('inv-b', 'B', 'x', {
        status: 'SUCCEEDED',
        result: { contents: [{ type: 'text', text: 'current output' }], error: false },
      })],
    )
    const current = timeline.messages.filter((message) =>
      message.role === 'tool' && (message.subjectEntryId === 'B' || message.callIdentity === 'B:0'),
    )
    expect(current).toMatchObject([
      { phase: 'call', callIdentity: 'B:0', status: 'done' },
      {
        phase: 'result',
        callIdentity: 'B:0',
        contents: [{ type: 'text', text: 'current output' }],
        status: 'done',
      },
    ])
    expect(timeline.messages.filter((message): message is ToolDialogueMessage => message.role === 'tool' && message.phase === 'result')
      .map((message) => message.contents)).toEqual([
      [{ type: 'text', text: 'old output' }],
      [{ type: 'text', text: 'current output' }],
    ])
  })

  it('does not exchange results between reused ids or different call indexes', () => {
    // 两条历史复用和同批两个 callIndex 都必须各自配对，不能拿相邻结果。
    const timeline = buildThreadTimeline(
      [
        entry('A', 'MESSAGE', messagePayload('ASSISTANT', [
          toolCallContent('x', 0),
          toolCallContent('x', 1),
        ])),
        entry('A-result-0', 'MESSAGE', {
          ...messagePayload('TOOL', [toolResult('x', 'first output')]),
          toolResultMetadata: toolResultMetadata('A', 0),
        }),
        entry('A-result-1', 'MESSAGE', {
          ...messagePayload('TOOL', [toolResult('x', 'second output')]),
          toolResultMetadata: toolResultMetadata('A', 1),
        }),
        entry('B', 'MESSAGE', messagePayload('ASSISTANT', [
          toolCallContent('x', 0),
          toolCallContent('x', 1),
        ])),
        entry('B-result', 'MESSAGE', {
          ...messagePayload('TOOL', [toolResult('x', 'current first')]),
          toolResultMetadata: toolResultMetadata('B', 0),
        }),
      ],
      [],
      [
        invocation('inv-b0', 'B', 'x', {
          callIndex: 0,
          status: 'SUCCEEDED',
          result: { contents: [{ type: 'text', text: 'stale transient' }], error: false },
        }),
        invocation('inv-b1', 'B', 'x', {
          callIndex: 1,
          status: 'SUCCEEDED',
          result: { contents: [{ type: 'text', text: 'current second' }], error: false },
          error: { code: 'TOOL_FAILED', message: 'disk full' },
        }),
      ],
    )
    expect(timeline.messages.filter((message) => message.role === 'tool')).toMatchObject([
      { phase: 'call', callIdentity: 'A:0' },
      { phase: 'call', callIdentity: 'A:1' },
      { phase: 'result', callIdentity: 'A:0', contents: [{ type: 'text', text: 'first output' }] },
      { phase: 'result', callIdentity: 'A:1', contents: [{ type: 'text', text: 'second output' }] },
      { phase: 'call', callIdentity: 'B:0' },
      { phase: 'call', callIdentity: 'B:1', status: 'error', errorMessage: 'disk full' },
      {
        phase: 'result',
        callIdentity: 'B:1',
        contents: [{ type: 'text', text: 'current second' }],
        status: 'error',
        errorMessage: 'disk full',
      },
      { phase: 'result', callIdentity: 'B:0', contents: [{ type: 'text', text: 'current first' }] },
    ])
    expect(timeline.messages.some((message) =>
      message.role === 'tool' && message.id.startsWith('transient:tool-result:inv-b0'))).toBe(false)
    expect(timeline.messages.filter((message) =>
      message.role === 'tool'
      && message.contents.some((content) => content.type === 'text' && content.text === 'first output'),
    )).toHaveLength(1)
  })

  it('replaces a transient invocation result with the durable result and keeps a later success', () => {
    // durable tool result 到达后是唯一输出；同 attempt 的旧 partial 错误不能盖过最终成功。
    const timeline = buildThreadTimeline(
      [
        assistantCalls(['call-1']),
        entry('41', 'MESSAGE', {
          ...messagePayload('TOOL', [{
            type: 'tool_result',
            toolCallId: 'call-1',
            toolName: 'shell',
            rendererKey: 'shell',
            error: false,
            contents: [{ type: 'text', text: 'durable final' }],
          }]),
          toolResultMetadata: toolResultMetadata('40', 0),
        }),
      ],
      [],
      [invocation('inv-1', '40', 'call-1', {
        status: 'SUCCEEDED',
        result: { contents: [{ type: 'text', text: 'transient ok' }], error: false },
      })],
      null,
      new Map([['inv-1', {
        threadId: 'thread-1',
        invocationId: 'inv-1',
        attempt: 1,
        toolCallId: 'call-1',
        text: 'stale partial',
        error: true,
        errorText: 'temporary',
        createdAt: Date.parse('2026-07-28T10:00:01Z'),
      }]]),
    )
    const tools = timeline.messages.filter((message) => message.role === 'tool')
    expect(tools).toMatchObject([
      { phase: 'call', status: 'done', callIdentity: '40:0' },
      {
        phase: 'result',
        contents: [{ type: 'text', text: 'durable final' }],
        status: 'done',
        callIdentity: '40:0',
      },
    ])
    expect(tools[0]?.role === 'tool' ? tools[0].partialContents : 'present').toBeUndefined()
    expect(tools[0]?.role === 'tool' ? tools[0].partialErrorText : 'present').toBeUndefined()
    expect(tools.filter((message) => message.phase === 'result')).toHaveLength(1)
    expect(tools.some((message) => message.id.startsWith('transient:tool-result:'))).toBe(false)
  })

  it('keeps a terminal model stream with content as a done assistant message', () => {
    // modelStream status='done'（持久终止态 result 投影）走非 streaming 分支：
    // 有文本/思考时投影为 done assistant，而不是丢弃。
    const done: RealtimeModelStream = {
      threadId: 'thread-1',
      invocationId: 'model-1',
      attempt: 1,
      sequence: 5,
      text: 'final answer',
      thinking: '',
      toolCalls: [],
      createdAt: Date.parse('2026-07-28T10:00:00Z'),
      status: 'done',
    }
    const timeline = buildThreadTimeline([], [], [], done)
    expect(timeline.messages).toMatchObject([
      {
        role: 'assistant',
        text: 'final answer',
        status: 'done',
      },
    ])
  })

  it('projects an approval overlay with decision, reason, and non-required flag', () => {
    // 审批投影：required=true 且决策已落地时保留 decision/reason；required=false
    // 的审批条目不投影（builder 只输出 required 的 approval）。
    const invocations: ToolInvocationDTO[] = [
      invocation('inv-decided', '40', 'call-1', {
        status: 'SUCCEEDED',
        attempt: 1,
        approval: {
          required: true,
          decision: 'ALLOWED',
          decisionId: 'dec-1',
          reason: 'user approved',
        },
      }),
    ]
    const decided = buildThreadTimeline(
      [
        entry(
          '40',
          'MESSAGE',
          messagePayload('ASSISTANT', [
            {
              type: 'tool_call',
              toolCallId: 'call-1',
              toolName: 'shell',
              rendererKey: 'shell',
              argumentsJson: '{"command":"ls"}',
            },
          ]),
        ),
      ],
      [],
      invocations,
    )
    expect(decided.messages.find((m) => m.role === 'tool')).toMatchObject({
      approval: {
        required: true,
        decision: 'ALLOWED',
        decisionId: 'dec-1',
        reason: 'user approved',
      },
    })
    const notRequired = buildThreadTimeline(
      [
        entry(
          '41',
          'MESSAGE',
          messagePayload('ASSISTANT', [
            {
              type: 'tool_call',
              toolCallId: 'call-1',
              toolName: 'shell',
              rendererKey: 'shell',
              argumentsJson: '{"command":"ls"}',
            },
          ]),
        ),
      ],
      [],
      [invocation('inv-free', '41', 'call-1', {
        status: 'RUNNING',
        attempt: 1,
        approval: { required: false, decision: null },
      })],
    )
    const free = notRequired.messages.find((m) => m.role === 'tool')
    // required=false 的审批不投影 approval（builder 显式赋 undefined own property）。
    expect(free?.approval).toBeUndefined()
  })

  it('derives working from activity independently of execution control and pending inputs', () => {
    expect(isThreadWorking(
        { status: 'RUNNING', executionControl: 'STOPPED' } as never,
        { hasPendingInputs: false },
      ),
    ).toBe(true)
    expect(
      isThreadWorking(
        { status: 'IDLE', executionControl: 'RUNNABLE' } as never,
        { hasPendingInputs: true },
      ),
    ).toBe(true)
    expect(
      isThreadWorking(
        { status: 'IDLE', executionControl: 'STOPPED' } as never,
        { hasPendingInputs: false },
      ),
    ).toBe(false)
    expect(
      isThreadWorking(
        { status: 'WAITING', executionControl: 'RUNNABLE' } as never,
        { hasPendingInputs: false },
      ),
    ).toBe(true)
  })

  it('projects editReview from pending ToolInvocation approval.editReview onto call message', () => {
    const validSha = '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef'
    const review = {
      path: '/canonical/src/App.tsx',
      diff: '-1|old\n+1|new',
      sha256: validSha,
    }
    const timeline = buildThreadTimeline(
      [
        entry('asst-1', 'MESSAGE', messagePayload('ASSISTANT', [{
          type: 'tool_call',
          toolCallId: 'call-edit-1',
          toolName: 'edit',
          rendererKey: 'edit',
          argumentsJson: '{"path":"/canonical/src/App.tsx","edits":[{"old_string":"old","new_string":"new"}]}',
        }])),
      ],
      [],
      [
        invocation('inv-edit-1', 'asst-1', 'call-edit-1', {
          toolName: 'edit',
          rendererKey: 'edit',
          status: 'WAITING_APPROVAL',
          approval: {
            required: true,
            editReview: review,
          },
        }),
      ],
    )

    const callMsg = timeline.messages.find(
      (m): m is ToolDialogueMessage => m.role === 'tool' && m.phase === 'call',
    )
    expect(callMsg?.approval?.editReview).toEqual(review)
    expect(callMsg?.editReview).toEqual(review)
  })

  it('projects editReview from terminal invocation result details.editReview', () => {
    const validSha = '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef'
    const resultReview = {
      path: '/canonical/src/AutoAllowed.tsx',
      diff: '-10|before\n+10|after',
      sha256: validSha,
    }
    const timeline = buildThreadTimeline(
      [
        entry('asst-2', 'MESSAGE', messagePayload('ASSISTANT', [{
          type: 'tool_call',
          toolCallId: 'call-edit-2',
          toolName: 'edit',
          rendererKey: 'edit',
          argumentsJson: '{"path":"/canonical/src/AutoAllowed.tsx"}',
        }])),
      ],
      [],
      [
        invocation('inv-edit-2', 'asst-2', 'call-edit-2', {
          toolName: 'edit',
          rendererKey: 'edit',
          status: 'SUCCEEDED',
          result: {
            toolCallId: 'call-edit-2',
            contents: [{ type: 'text', text: 'ok' }],
            error: false,
            details: { editReview: resultReview },
          },
        }),
      ],
    )

    const callMsg = timeline.messages.find(
      (m): m is ToolDialogueMessage => m.role === 'tool' && m.phase === 'call',
    )
    const resultMsg = timeline.messages.find(
      (m): m is ToolDialogueMessage => m.role === 'tool' && m.phase === 'result',
    )
    expect(callMsg?.editReview).toEqual(resultReview)
    expect(resultMsg?.editReview).toEqual(resultReview)
  })

  it('projects editReview from durable tool_result entry without pending invocations', () => {
    const validSha = '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef'
    const durableReview = {
      path: '/canonical/src/Durable.tsx',
      diff: '-20|durableOld\n+20|durableNew',
      sha256: validSha,
    }
    const timeline = buildThreadTimeline(
      [
        entry('asst-3', 'MESSAGE', messagePayload('ASSISTANT', [{
          type: 'tool_call',
          toolCallId: 'call-edit-3',
          toolName: 'edit',
          rendererKey: 'edit',
          argumentsJson: '{"path":"/canonical/src/Durable.tsx"}',
        }])),
        entry('result-3', 'MESSAGE', {
          ...messagePayload('TOOL', [{
            type: 'tool_result',
            toolCallId: 'call-edit-3',
            toolName: 'edit',
            rendererKey: 'edit',
            error: false,
            detailsJson: JSON.stringify({ editReview: durableReview }),
            contents: [{ type: 'text', text: 'durable applied' }],
          }]),
          toolResultMetadata: {
            assistantEntryId: 'asst-3',
            callIndex: 0,
            status: 'SUCCEEDED',
            reason: null,
          },
        }),
      ],
      [],
      [],
    )

    const resultMsg = timeline.messages.find(
      (m): m is ToolDialogueMessage => m.role === 'tool' && m.phase === 'result',
    )
    expect(resultMsg?.editReview).toEqual(durableReview)
  })

  it('prioritizes approved review snapshot on call message when approval and result conflict', () => {
    const validSha = '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef'
    const approvalReview = {
      path: '/canonical/src/Conflict.tsx',
      diff: '-1|approvedDiff\n+1|approvedDiff',
      sha256: validSha,
    }
    const resultReview = {
      path: '/canonical/src/Conflict.tsx',
      diff: '-1|resultDiff\n+1|resultDiff',
      sha256: validSha,
    }
    const timeline = buildThreadTimeline(
      [
        entry('asst-4', 'MESSAGE', messagePayload('ASSISTANT', [{
          type: 'tool_call',
          toolCallId: 'call-edit-4',
          toolName: 'edit',
          rendererKey: 'edit',
          argumentsJson: '{"path":"/canonical/src/Conflict.tsx"}',
        }])),
      ],
      [],
      [
        invocation('inv-edit-4', 'asst-4', 'call-edit-4', {
          toolName: 'edit',
          rendererKey: 'edit',
          status: 'SUCCEEDED',
          approval: {
            required: true,
            decision: 'ALLOWED',
            editReview: approvalReview,
          },
          result: {
            toolCallId: 'call-edit-4',
            contents: [{ type: 'text', text: 'applied' }],
            error: false,
            details: { editReview: resultReview },
          },
        }),
      ],
    )

    const callMsg = timeline.messages.find(
      (m): m is ToolDialogueMessage => m.role === 'tool' && m.phase === 'call',
    )
    expect(callMsg?.editReview).toEqual(approvalReview)
  })
})

function entry(entryId: string, entryType: EntryType, payload: Record<string, unknown>): HarnessSessionEntryDTO {
  return {
    entryId,
    sessionId: 's1',
    parentEntryId: null,
    entryType,
    payload,
    createdAt: 1767225600,
    usageCost: null,
  }
}

function command(
  label: string,
  sequence: string,
  type: 'USER_MESSAGE' | 'CUSTOM_MESSAGE',
  payload: Record<string, unknown>,
  state: 'QUEUED' | 'APPLIED',
): HarnessThreadCommandDTO {
  return {
    threadId: 't1',
    sequence,
    type,
    state,
    idempotencyKey: `cid-${label}`,
    payload,
    cancelledAt: null,
    createdAt: 1767225600,
  }
}

function messagePayload(role: string, contents: Array<Record<string, unknown>>) {
  return {
    message: { role, contents },
  }
}

function toolResultMetadata(
  assistantEntryId: string,
  callIndex: number,
): Record<string, unknown> {
  return {
    assistantEntryId,
    callIndex,
    status: 'SUCCEEDED',
    reason: null,
  }
}

function toolResult(toolCallId: string, text: string): Record<string, unknown> {
  return {
    type: 'tool_result',
    toolCallId,
    toolName: 'shell',
    rendererKey: 'shell',
    error: false,
    contents: [{ type: 'text', text }],
  }
}

function toolCallContent(toolCallId: string, _callIndex: number): Record<string, unknown> {
  return {
    type: 'tool_call',
    toolCallId,
    toolName: 'shell',
    rendererKey: 'shell',
    argumentsJson: '{"command":"ls"}',
  }
}

function assistantCalls(toolCallIds: string[]): HarnessSessionEntryDTO {
  return entry('40', 'MESSAGE', messagePayload(
    'ASSISTANT',
    toolCallIds.map((toolCallId, index) => toolCallContent(toolCallId, index)),
  ))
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

/**
 * 当前 generation 的公共活跃输出快照：只有 typed 字段，没有 Provider 原始 JSON。
 * contents 承载已完成的 text/thinking 片段。
 */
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

/** 公共活跃输出 -> 瞬态 model overlay（与生产 snapshot 投影同路径）。 */
function activeOutputStream(output: HarnessActiveAssistantOutputDTO): RealtimeModelStream {
  const stream = snapshotModelStream('thread-1', output)
  if (stream == null) {
    throw new Error('active assistant output must project to a realtime model stream')
  }
  return stream
}

function invocation(
  id: string,
  assistantEntryId: string,
  toolCallId: string,
  overrides: Partial<ToolInvocationDTO> = {},
): ToolInvocationDTO {
  return {
    id,
    threadId: 'thread-1',
    turnStartEntryId: 'turn-1',
    assistantEntryId,
    callIndex: 0,
    status: 'RUNNING',
    attempt: 1,
    toolCallId,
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
