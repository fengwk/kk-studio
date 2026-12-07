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
import { createBuiltinExecution } from '@/shared/api/contracts/ai-runtime'
import type { HarnessBranchSettingsDTO, HarnessThreadDTO } from '@/shared/api/generated/contracts'

function settings(overrides: Partial<HarnessBranchSettingsDTO> = {}): HarnessBranchSettingsDTO {
  return {
    agentName: 'assistant',
    execution: createBuiltinExecution('MiniMax', 'default'),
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
    nextCommandSequence: '1',
    version: '0',
    status: 'IDLE',
    executionControl: 'RUNNABLE',
    branchSettings: settings(),
    createdAt: 0,
    updatedAt: 0,
    ...overrides,
  }
}

function draftOf(overrides: Partial<BranchDraft> = {}): BranchDraft {
  return {
    agentName: 'assistant',
    execution: createBuiltinExecution('MiniMax', 'default'),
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
    agentId: 'agent-1',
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
    expect(plan({ draft: draftOf({ agentName: 'coder' }) }).identity)
      .not.toBe(original.identity)
    expect(plan({ thread: thread({ threadId: 't2' }) }).identity)
      .not.toBe(original.identity)
  })

  it('keeps agent and model selection in the turn request rather than settings commands', () => {
    const result = plan({
      modelOverride: { type: 'BUILTIN', modelName: 'GPT-5', variant: 'v2' },
      draft: draftOf({ agentName: 'coder' }),
    })
    expect(result.turnRequest).toMatchObject({
      agentId: 'agent-1',
      modelOverride: { type: 'BUILTIN', modelName: 'GPT-5', variant: 'v2' },
      contents: [{ type: 'TEXT', text: 'hello' }],
    })
    expect(result.turnRequest).not.toHaveProperty('commands')
    expect(result.targetDraft).toEqual(draftOf({ agentName: 'coder' }))
  })

  it('omits an entirely blank Local override', () => {
    expect(plan({ modelOverride: { type: 'LOCAL', model: '  ', effort: '\t' } }).turnRequest)
      .not.toHaveProperty('modelOverride')
  })

  it('appends to the active turn without sending an agent id, cursor or override', () => {
    const result = plan({ activeTurnId: 'turn-1', modelOverride: { type: 'LOCAL', effort: 'high' } })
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
        createAttachmentPart('upload-1', 'a.png'),
        createTextPart('after'),
      ),
    })
    expect(result.turnRequest.contents).toEqual([
      { type: 'TEXT', text: 'before' },
      { type: 'ATTACHMENT', uploadId: 'upload-1' },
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
        createAttachmentPart('upload-1', 'a.png'),
        createTextPart('   '),
      ),
    })
    expect(result.turnRequest.contents).toEqual([
      { type: 'TEXT', text: 'hello\n' },
      { type: 'ATTACHMENT', uploadId: 'upload-1' },
    ])
  })

  it('supports attachment-only messages', () => {
    const result = plan({ parts: partsOf(createAttachmentPart('upload-9', 'clip.mp4')) })
    expect(result.turnRequest.contents).toEqual([
      { type: 'ATTACHMENT', uploadId: 'upload-9' },
    ])
  })
})
