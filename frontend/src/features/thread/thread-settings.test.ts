import { describe, expect, it } from 'vitest'
import {
  branchDraftFromBranchSettings,
  branchDraftsEqual,
  compareDecimalStrings,
  projectPendingTarget,
} from '@/features/thread/thread-settings'
import type { BranchDraft } from '@/features/thread/thread-settings'
import { createBuiltinExecution } from '@/shared/api/contracts/ai-runtime'
import type { HarnessBranchSettingsDTO, HarnessThreadCommandDTO, ThreadCommandType } from '@/shared/api/generated/contracts'

function draftWith(
  overrides: Partial<BranchDraft> = {},
): BranchDraft {
  return {
    agentName: 'assistant',
    execution: createBuiltinExecution('MiniMax', 'default'),
    environmentName: null,
    yoloEnabled: false,
    ...overrides,
  }
}

function queuedSettingCommand(
  sequence: string,
  type: ThreadCommandType,
  payload: Record<string, unknown>,
): HarnessThreadCommandDTO {
  return {
    threadId: 't1',
    sequence,
    type,
    state: 'QUEUED',
    idempotencyKey: `queued-${sequence}`,
    payload,
    cancelledAt: null,
    createdAt: 0,
  }
}

describe('BranchDraft conversion and equality', () => {
  function createSettings(): HarnessBranchSettingsDTO {
    return {
      agentName: 'assistant',
      execution: createBuiltinExecution('MiniMax', 'default'),
    }
  }

  it('converts current branch settings without a persisted environment selection', () => {
    expect(branchDraftFromBranchSettings(createSettings(), true)).toEqual({
      agentName: 'assistant',
      execution: createBuiltinExecution('MiniMax', 'default'),
      environmentName: null,
      yoloEnabled: true,
    })
  })

  it('compares local branch and runtime policy fields', () => {
    expect(branchDraftsEqual(draftWith({ agentName: 'a' }), draftWith({ agentName: 'a' }))).toBe(true)
    expect(branchDraftsEqual(draftWith({ agentName: 'a' }), draftWith({ agentName: 'b' }))).toBe(false)
    expect(branchDraftsEqual(draftWith({ yoloEnabled: true }), draftWith({ yoloEnabled: false }))).toBe(false)
    expect(branchDraftsEqual(draftWith({ environmentName: 'env-1' }), draftWith({ environmentName: 'env-1' }))).toBe(true)
    expect(branchDraftsEqual(draftWith({ environmentName: 'env-1' }), draftWith({ environmentName: 'env-2' }))).toBe(false)
  })
})

describe('projectPendingTarget setting projection', () => {
  it('projects queued execution selections in sequence order while preserving agent and environment', () => {
    const base = draftWith({ environmentName: 'local-only' })
    const projected = projectPendingTarget(base, [
      queuedSettingCommand('2', 'SET_EXECUTION', { execution: createBuiltinExecution('Newer', null) }),
      queuedSettingCommand('1', 'SET_EXECUTION', { execution: createBuiltinExecution('Other', 'v2') }),
    ])
    expect(projected.agentName).toBe(base.agentName)
    expect(projected.execution).toEqual(createBuiltinExecution('Newer', null))
    expect(projected.environmentName).toBe(base.environmentName)
  })

  it('ignores non-settings and non-queued commands while keeping base values', () => {
    const base = draftWith()
    const projected = projectPendingTarget(base, [
      queuedSettingCommand('1', 'USER_MESSAGE', { message: { role: 'USER' } }),
      queuedSettingCommand('2', 'SET_EXECUTION', { execution: createBuiltinExecution('Other', null) }),
      {
        ...queuedSettingCommand('3', 'SET_EXECUTION', { execution: createBuiltinExecution('applied', null) }),
        state: 'APPLIED',
      },
    ])
    expect(projected.agentName).toBe(base.agentName)
    expect(projected.execution).toEqual(createBuiltinExecution('Other', null))
  })

  it('keeps base model fields when execution payload is malformed', () => {
    const base = draftWith()
    const projected = projectPendingTarget(base, [
      queuedSettingCommand('1', 'SET_EXECUTION', { execution: 'minimax/MiniMax' }),
    ])
    expect(projected.execution).toEqual(base.execution)
  })

  it('fills missing SET_EXECUTION fields from the base selection', () => {
    const projected = projectPendingTarget(draftWith(), [
      queuedSettingCommand('1', 'SET_EXECUTION', {
        execution: { driver: 'builtin', settings: { modelName: 'New' } },
      }),
    ])
    expect(projected.execution).toEqual(createBuiltinExecution('New', 'default'))
  })

  it('treats an unknown command type as a no-op', () => {
    const base = draftWith()
    const projected = projectPendingTarget(base, [
      queuedSettingCommand('1', 'SET_UNKNOWN' as ThreadCommandType, { agentName: 'coder' }),
    ])
    expect(projected).toEqual(base)
  })
})

describe('compareDecimalStrings', () => {
  it('orders decimal command sequences numerically', () => {
    expect(compareDecimalStrings('1', '2')).toBe(-1)
    expect(compareDecimalStrings('2', '1')).toBe(1)
    expect(compareDecimalStrings('10', '9')).toBe(1)
    expect(compareDecimalStrings('42', '42')).toBe(0)
  })

  it('rejects non-canonical sequences instead of ordering them silently', () => {
    expect(() => compareDecimalStrings('abc', '42')).toThrow()
  })
})
