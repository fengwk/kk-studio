import { describe, expect, it, vi } from 'vitest'
import {
  buildMessageBatchPlan,
  type CommandBatchPlan,
} from '@/features/thread/thread-commands-plan'
import {
  createAttachmentPart,
  createTextPart,
  type ComposerPart,
} from '@/features/thread/composer/composer-parts'
import type { BranchDraft } from '@/features/thread/thread-settings'
import { createBuiltinExecution, createLocalExecution } from '@/shared/api/contracts/ai-runtime'
import type { HarnessBranchSettingsDTO, HarnessThreadDTO } from '@/shared/api/generated/contracts'

function settings(overrides: Partial<HarnessBranchSettingsDTO> = {}): HarnessBranchSettingsDTO {
  return {
    agentId: 'agent-1',
    agentName: 'assistant',
    driver: overrides.execution?.driver ?? 'builtin',
    execution: null,
    modelName: 'MiniMax',
    variant: 'default',
    ...overrides,
  }
}

function thread(overrides: Partial<HarnessThreadDTO> = {}): HarnessThreadDTO {
  return {
    threadId: 't1',
    name: 'thread-name',
    sessionId: 's1',
    headEntryId: 'root',
    parentThreadId: null,
    rootThreadId: 't1',
    yoloEnabled: false,
    version: '0',
    status: 'IDLE',
    executionControl: 'RUNNABLE',
    branchSettings: settings(),
    contextWindow: 200_000,
    createdAt: 0,
    updatedAt: 0,
    ...overrides,
  }
}

function draftOf(overrides: Partial<BranchDraft> = {}): BranchDraft {
  return {
    agentId: 'agent-1',
    execution: null,
    yoloEnabled: false,
    ...overrides,
  }
}

function partsOf(...parts: ComposerPart[]): ComposerPart[] {
  return parts
}

function plan(
  options: Partial<Parameters<typeof buildMessageBatchPlan>[0]> = {},
): CommandBatchPlan {
  return buildMessageBatchPlan({
    thread: thread(),
    draft: draftOf(),
    parts: partsOf(createTextPart('hello')),
    createCommandId: () => 'stable-command',
    ...options,
  })
}

describe('turn submission identity', () => {
  it('allocates one key per independent plan for identical inputs', () => {
    const firstKey = 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee'
    const secondKey = 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeef'
    const createCommandId = vi.fn<() => string>().mockReturnValueOnce(firstKey).mockReturnValueOnce(secondKey)
    const input = {
      thread: thread({
        threadId: '11', rootThreadId: '11', sessionId: '12', headEntryId: '13',
        branchSettings: settings({ agentId: '14' }),
      }),
      draft: draftOf({ agentId: '14' }),
      parts: [createTextPart('hello')],
      createCommandId,
    }
    const first = buildMessageBatchPlan(input)
    const second = buildMessageBatchPlan(input)
    expect(createCommandId).toHaveBeenCalledTimes(2)
    expect(first.idempotencyKey).toBe(firstKey)
    expect(second).toStrictEqual({ ...first, idempotencyKey: secondKey })
  })

  it('preserves the injected key and immutable start payload', () => {
    const first = plan()
    const second = plan()
    expect(second).toStrictEqual(first)
    expect(second.threadId).toBe('t1')
    expect(second.idempotencyKey).toBe('stable-command')
    expect(second.turnRequest).toEqual({
      expectedHeadEntryId: 'root',
      agentId: 'agent-1',
      contents: [{ type: 'TEXT', text: 'hello' }],
    })
  })

  it('reflects changes to content, agent and destination in the payload and target', () => {
    const original = plan()
    expect(plan({ parts: partsOf(createTextPart('changed')) }).turnRequest.contents)
      .not.toEqual(original.turnRequest.contents)
    expect(plan({ draft: draftOf({ agentId: 'agent-2' }) }).turnRequest)
      .toMatchObject({ agentId: 'agent-2' })
    expect(plan({ thread: thread({ threadId: 't2' }) }).threadId).toBe('t2')
  })

  it('sends the explicit builtin override by modelId without the model name', () => {
    const overrideId = '22222222-2222-4222-8222-222222222222'
    const draft = draftOf({
      agentId: 'agent-2',
      execution: createBuiltinExecution(overrideId, 'v2', 'vendor:model:free'),
    })
    const result = plan({ draft })
    draft.agentId = 'agent-3'
    draft.execution = null
    expect(result.turnRequest).toEqual({
      expectedHeadEntryId: 'root',
      agentId: 'agent-2',
      modelOverride: { type: 'BUILTIN', modelId: overrideId, variant: 'v2' },
      contents: [{ type: 'TEXT', text: 'hello' }],
    })
    expect(result.turnRequest).not.toHaveProperty('commands')
    expect(JSON.stringify(result)).not.toContain('vendor:model:free')
  })

  it('omits modelOverride by default when the draft has no explicit override', () => {
    const result = plan()
    expect(result.turnRequest).not.toHaveProperty('modelOverride')
    expect(result.turnRequest).toMatchObject({ agentId: 'agent-1' })
  })

  it('omits an entirely blank Local override', () => {
    expect(plan({ draft: draftOf({ execution: createLocalExecution('  ', '\t') }) }).turnRequest)
      .not.toHaveProperty('modelOverride')
  })

  it('appends to the active turn without sending an agent id, cursor or override', () => {
    const result = plan({
      activeControlId: 'turn-1',
      draft: draftOf({ execution: createLocalExecution(null, 'high') }),
    })
    expect(result.turnRequest).toEqual({ controlId: 'turn-1', contents: [{ type: 'TEXT', text: 'hello' }] })
    expect(result.turnRequest).not.toHaveProperty('agentId')
    expect(result.turnRequest).not.toHaveProperty('expectedHeadEntryId')
  })
})

describe('turn content serialization', () => {
  it('rejects an empty message before creating a request', () => {
    expect(() => plan({ parts: [] })).toThrow('message content')
  })

  it('serializes text, attachment, and text in order without non-contract fields', () => {
    const result = plan({
      parts: partsOf(
        createTextPart('  before\n'),
        createAttachmentPart('local-1', 'a.png', '1'),
        createTextPart('\nafter  '),
      ),
    })
    expect(result.turnRequest.contents).toEqual([
      { type: 'TEXT', text: 'before\n' },
      { type: 'TEMP_ATTACHMENT', receiptId: '1' },
      { type: 'TEXT', text: '\nafter' },
    ])
    expect(result.turnRequest).not.toHaveProperty('content')
    expect(result.turnRequest).not.toHaveProperty('role')
  })

  it.each([['  a  b\n'], ['  a ', ' b\n']])('trims both ends of merged text: %s', (...texts) => {
    const result = plan({ parts: texts.map((text) => createTextPart(text)) })
    expect(result.turnRequest.contents).toEqual([{ type: 'TEXT', text: 'a  b' }])
  })

  it('trims outer text while preserving attachment order', () => {
    const result = plan({
      parts: partsOf(
        createTextPart('  '),
        createTextPart('hello\n'),
        createAttachmentPart('local-1', 'a.png', '1'),
        createTextPart('   '),
      ),
    })
    expect(result.turnRequest.contents).toEqual([
      { type: 'TEXT', text: 'hello\n' },
      { type: 'TEMP_ATTACHMENT', receiptId: '1' },
    ])
  })

  it('supports attachment-only messages', () => {
    const result = plan({ parts: partsOf(createAttachmentPart('local-9', 'clip.mp4', '9223372036854775807')) })
    expect(result.turnRequest.contents).toEqual([
      { type: 'TEMP_ATTACHMENT', receiptId: '9223372036854775807' },
    ])
  })

  it('throws when an attachment part has no temp receipt id', () => {
    const handle = '00000000-0000-0000-0000-000000000001'
    expect(() => plan({ parts: partsOf(createAttachmentPart('local-1', 'a.png', handle)) })).toThrow(/tempReceiptId/)
    expect(() => plan({ parts: partsOf(createAttachmentPart('local-1', 'a.png')) })).toThrow(/tempReceiptId/)
  })
})
