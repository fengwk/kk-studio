import { describe, expect, it } from 'vitest'
import {
  branchDraftFromBranchSettings,
  branchDraftsEqual,
  executionForAgent,
  compareDecimalStrings,
  projectPendingTarget,
} from '@/features/thread/thread-settings'
import type { BranchDraft } from '@/features/thread/thread-settings'
import { createBuiltinExecution } from '@/shared/api/contracts/ai-runtime'
import type { AgentDTO, HarnessBranchSettingsDTO, HarnessThreadCommandDTO, ThreadCommandType } from '@/shared/api/generated/contracts'

function draftWith(
  overrides: Partial<BranchDraft> = {},
): BranchDraft {
  return {
    agentName: 'assistant',
    execution: createBuiltinExecution('MiniMax', 'default'),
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

  it('converts current branch settings and runtime policy', () => {
    expect(branchDraftFromBranchSettings(createSettings(), true)).toEqual({
      agentName: 'assistant',
      execution: createBuiltinExecution('MiniMax', 'default'),
      yoloEnabled: true,
    })
  })

  it('compares local branch and runtime policy fields', () => {
    expect(branchDraftsEqual(draftWith({ agentName: 'a' }), draftWith({ agentName: 'a' }))).toBe(true)
    expect(branchDraftsEqual(draftWith({ agentName: 'a' }), draftWith({ agentName: 'b' }))).toBe(false)
    expect(branchDraftsEqual(draftWith({ yoloEnabled: true }), draftWith({ yoloEnabled: false }))).toBe(false)
  })
})

describe('executionForAgent', () => {
  it('uses the selected builtin or Local Agent defaults', () => {
    const builtin: AgentDTO = {
      id: 'builtin-agent', name: 'builtin', driver: 'builtin', defaultModelId: 'model-1', variant: 'thinking',
      tools: [], skills: [], subagentIds: [], launchArgs: [], archived: false, sharedSpaceCount: 0,
      version: '0', createdAt: 0, updatedAt: 0,
    }
    const local: AgentDTO = {
      ...builtin,
      id: 'local-agent', name: 'local', driver: 'local', defaultModelId: null, variant: null,
      model: '  claude-sonnet  ', effort: ' high ',
    }
    const models = [{ id: 'model-1', name: 'Claude', config: { defaultVariant: 'fast' } }]
    expect(executionForAgent(builtin, models)).toEqual(createBuiltinExecution('Claude', 'thinking'))
    expect(executionForAgent({ ...builtin, variant: null }, models)).toEqual(createBuiltinExecution('Claude', 'fast'))
    expect(executionForAgent(local, models)).toEqual({
      driver: 'local', settings: { model: 'claude-sonnet', effort: 'high' },
    })
  })

  it('represents an unavailable builtin model as the Agent default', () => {
    const agent: AgentDTO = {
      id: 'builtin-agent', name: 'builtin', driver: 'builtin', defaultModelId: 'unknown', variant: 'thinking',
      tools: [], skills: [], subagentIds: [], launchArgs: [], archived: false, sharedSpaceCount: 0,
      version: '0', createdAt: 0, updatedAt: 0,
    }
    expect(executionForAgent(agent, [])).toEqual({ driver: 'builtin', settings: {} })
  })
})

describe('projectPendingTarget setting projection', () => {
  it('projects queued execution selections in sequence order while preserving the agent', () => {
    const base = draftWith()
    const projected = projectPendingTarget(base, [
      queuedSettingCommand('2', 'SET_EXECUTION', { execution: createBuiltinExecution('Newer', null) }),
      queuedSettingCommand('1', 'SET_EXECUTION', { execution: createBuiltinExecution('Other', 'v2') }),
    ])
    expect(projected.agentName).toBe(base.agentName)
    expect(projected.execution).toEqual(createBuiltinExecution('Newer', null))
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
