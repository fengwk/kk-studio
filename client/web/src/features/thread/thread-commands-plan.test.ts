import { describe, expect, it } from 'vitest'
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
  it('keeps identity stable for the same immutable content and branch intent', () => {
    const first = plan()
    const second = plan()
    expect(second.identity).toBe(first.identity)
    expect(second.idempotencyKey).toBe('stable-command')
    expect(second.turnRequest).toEqual({
      expectedHeadEntryId: 'root',
      agentId: 'agent-1',
      contents: [{ type: 'TEXT', text: 'hello' }],
    })
  })

  it('changes identity when content, target draft, or Thread changes', () => {
    const original = plan()
    expect(plan({ parts: partsOf(createTextPart('changed')) }).identity)
      .not.toBe(original.identity)
    expect(plan({ draft: draftOf({ agentId: 'agent-2' }) }).identity)
      .not.toBe(original.identity)
    expect(plan({ thread: thread({ threadId: 't2' }) }).identity)
      .not.toBe(original.identity)
  })

  it('sends the explicit builtin override by modelId without the model name', () => {
    const overrideId = '22222222-2222-4222-8222-222222222222'
    const result = plan({
      draft: draftOf({
        agentId: 'agent-2',
        execution: createBuiltinExecution(overrideId, 'v2', 'vendor:model:free'),
      }),
    })
    expect(result.turnRequest).toMatchObject({
      agentId: 'agent-2',
      modelOverride: { type: 'BUILTIN', modelId: overrideId, variant: 'v2' },
      contents: [{ type: 'TEXT', text: 'hello' }],
    })
    expect(result.turnRequest).toEqual({
      expectedHeadEntryId: 'root',
      agentId: 'agent-2',
      modelOverride: { type: 'BUILTIN', modelId: overrideId, variant: 'v2' },
      contents: [{ type: 'TEXT', text: 'hello' }],
    })
    expect(result.turnRequest).not.toHaveProperty('commands')
    expect(result.targetDraft).toEqual(draftOf({
      agentId: 'agent-2',
      execution: createBuiltinExecution(overrideId, 'v2', 'vendor:model:free'),
    }))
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
      activeTurnId: 'turn-1',
      draft: draftOf({ execution: createLocalExecution(null, 'high') }),
    })
    expect(result.turnRequest).toEqual({ turnId: 'turn-1', contents: [{ type: 'TEXT', text: 'hello' }] })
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
        createTextPart('before'),
        createAttachmentPart('local-1', 'a.png', 'receipt-1'),
        createTextPart('after'),
      ),
    })
    expect(result.turnRequest.contents).toEqual([
      { type: 'TEXT', text: 'before' },
      { type: 'TEMP_ATTACHMENT', receiptId: 'receipt-1' },
      { type: 'TEXT', text: 'after' },
    ])
    expect(result.turnRequest).not.toHaveProperty('content')
    expect(result.turnRequest).not.toHaveProperty('role')
  })

  it('trims outer text while preserving attachment order', () => {
    const result = plan({
      parts: partsOf(
        createTextPart('  '),
        createTextPart('hello\n'),
        createAttachmentPart('local-1', 'a.png', 'receipt-1'),
        createTextPart('   '),
      ),
    })
    expect(result.turnRequest.contents).toEqual([
      { type: 'TEXT', text: 'hello\n' },
      { type: 'TEMP_ATTACHMENT', receiptId: 'receipt-1' },
    ])
  })

  it('supports attachment-only messages', () => {
    const result = plan({ parts: partsOf(createAttachmentPart('local-9', 'clip.mp4', 'receipt-9')) })
    expect(result.turnRequest.contents).toEqual([
      { type: 'TEMP_ATTACHMENT', receiptId: 'receipt-9' },
    ])
  })

  it('throws when an attachment part has no temp receipt id', () => {
    expect(() => plan({ parts: partsOf(createAttachmentPart('local-1', 'a.png')) })).toThrow(/tempReceiptId/)
  })
})
