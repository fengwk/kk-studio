import { describe, expect, it } from 'vitest'
import { projectCompactionBranch } from '@/features/thread/runtime/state/compaction-branch'
import type { EntryType } from '@/shared/api/contracts/ai-runtime'
import type { HarnessSessionEntryDTO } from '@/shared/api/generated/contracts'

const INSTRUCTION = '[Compaction mode]\nSummarize the conversation.'

function entry(
  entryId: string,
  entryType: EntryType,
  payload: unknown,
  usageCost: { currency: string; amount: string; estimated: boolean } | null = null,
): HarnessSessionEntryDTO {
  return {
    entryId,
    sessionId: '91',
    parentEntryId: null,
    entryType,
    payload,
    createdAt: 1767225600000,
    usageCost,
  }
}

function assistant(
  entryId: string,
  usage: Record<string, unknown>,
  usageCost: { currency: string; amount: string; estimated: boolean } | null = null,
): HarnessSessionEntryDTO {
  return entry(entryId, 'MESSAGE', {
    message: { role: 'ASSISTANT', contents: [{ type: 'text', text: 'summary draft' }] },
    assistantMetadata: { stopReason: 'COMPLETE', usage },
  }, usageCost)
}

describe('compaction branch projection', () => {
  it('loads the instruction, inherited amount, model calls and disabled tool results', () => {
    // 分支自己的 Entry：指令 + 工具循环 + 摘要结果；继承量取首次调用的输入估算。
    const branch = projectCompactionBranch([
      entry('instruction', 'CUSTOM_MESSAGE', {
        message: { role: 'USER', contents: [{ type: 'text', text: INSTRUCTION }] },
      }),
      entry('start', 'TURN_START', { reason: 'INPUT' }),
      assistant('first-call', {
        inputTokens: 100,
        outputTokens: 20,
        cacheReadTokens: 40,
        cacheWriteTokens: 10,
        reasoningTokens: 5,
        providerTotalTokens: 120,
      }),
      entry('tool-result', 'MESSAGE', {
        message: {
          role: 'TOOL',
          contents: [{
            type: 'tool_result',
            toolCallId: 'call-1',
            toolName: 'read',
            rendererKey: 'read',
            error: true,
            contents: [{ type: 'text', text: 'Tools are disabled in compaction mode.' }],
          }],
        },
      }),
      assistant('second-call', {
        inputTokens: 180,
        outputTokens: 30,
        cacheReadTokens: 0,
        cacheWriteTokens: 0,
        reasoningTokens: 0,
        providerTotalTokens: 210,
      }, { currency: 'USD', amount: '0.0042', estimated: false }),
      entry('end', 'TURN_END', { outcome: 'COMPLETED', continueModel: false }),
    ])

    expect(branch.assistantEntries.map((entry) => entry.entryId)).toEqual(['first-call', 'second-call'])
    expect(branch.outcome).toBe('COMPLETED')
    expect(branch.instruction).toBe(INSTRUCTION)
    // 第一次模型调用的上下文输入 = 未缓存输入 + 缓存读写。
    expect(branch.inheritedContextTokens).toBe(150)
    expect(branch.modelCalls.map((call) => call.entryId)).toEqual(['first-call', 'second-call'])
    expect(branch.modelCalls[1]?.usage.cost).toEqual({ currency: 'USD', amount: '0.0042' })
    expect(branch.toolErrors).toEqual([
      { id: 'tool-result:call-1', toolName: 'read', text: 'Tools are disabled in compaction mode.' },
    ])
  })

  it('keeps inherited context unknown when the first call has no usable usage', () => {
    const branch = projectCompactionBranch([
      entry('instruction', 'CUSTOM_MESSAGE', {
        message: { role: 'USER', contents: [{ type: 'text', text: INSTRUCTION }] },
      }),
      assistant('first-call', { inputTokens: 'unknown' }),
    ])

    expect(branch.inheritedContextTokens).toBeNull()
    expect(branch.modelCalls).toHaveLength(1)
    expect(branch.modelCalls[0]?.usage.input).toBeNull()
  })

  it('does not borrow later usage when the first native step has no counts', () => {
    // 只有原生步骤允许 usage 为 null，云端助手必须携带用量。
    const nativeCall = (id: string, usage: Record<string, unknown> | null) => entry(id, 'MESSAGE', {
      message: { role: 'ASSISTANT', contents: [{ type: 'text', text: 'summary draft' }] },
      assistantMetadata: { stopReason: 'COMPLETE', usage, nativeStep: { runtime: 'pi', truncated: false, gapBefore: false } },
    })
    const branch = projectCompactionBranch([
      nativeCall('11', null),
      nativeCall('12', {
        inputTokens: 180, outputTokens: 30, cacheReadTokens: 0, cacheWriteTokens: 0, cacheWriteByTtl: {},
        reasoningTokens: 0, providerTotalTokens: 210,
      }),
    ])
    expect(branch.modelCalls.map(call => [call.entryId, call.usage.contextInputTokens]))
      .toEqual([['11', null], ['12', 180]])
    expect(branch.inheritedContextTokens).toBeNull()
  })

  it('ignores non-error tool results and tolerates an empty branch', () => {
    const branch = projectCompactionBranch([
      entry('tool-result', 'MESSAGE', {
        message: {
          role: 'TOOL',
          contents: [{
            type: 'tool_result',
            toolCallId: 'call-1',
            toolName: 'read',
            rendererKey: 'read',
            error: false,
            contents: [{ type: 'text', text: 'ok' }],
          }],
        },
      }),
    ])

    expect(branch).toEqual({
      assistantEntries: [],
      outcome: null,
      instruction: null,
      inheritedContextTokens: null,
      modelCalls: [],
      toolErrors: [],
    })
  })
})
