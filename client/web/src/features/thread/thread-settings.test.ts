import { describe, expect, it } from 'vitest'
import {
  branchDraftFromBranchSettings,
  branchDraftsEqual,
} from '@/features/thread/thread-settings'
import type { BranchDraft } from '@/features/thread/thread-settings'
import { createBuiltinExecution } from '@/shared/api/contracts/ai-runtime'
import type { HarnessBranchSettingsDTO } from '@/shared/api/generated/contracts'

function draftWith(
  overrides: Partial<BranchDraft> = {},
): BranchDraft {
  return {
    agentId: 'agent-1',
    execution: createBuiltinExecution('model-1', 'default', 'MiniMax'),
    yoloEnabled: false,
    ...overrides,
  }
}

describe('BranchDraft conversion and equality', () => {
  function createSettings(): HarnessBranchSettingsDTO {
    return {
      agentId: 'agent-1',
      agentName: 'assistant',
      driver: 'builtin',
      execution: createBuiltinExecution('model-1', 'default', 'MiniMax'),
      modelName: 'MiniMax',
      variant: 'default',
    }
  }

  it('converts current branch settings and runtime policy', () => {
    expect(branchDraftFromBranchSettings(createSettings(), true)).toEqual({
      agentId: 'agent-1',
      execution: createBuiltinExecution('model-1', 'default', 'MiniMax'),
      yoloEnabled: true,
    })
  })

  it('compares agent id, execution selection and runtime policy fields', () => {
    expect(branchDraftsEqual(draftWith({ agentId: 'a' }), draftWith({ agentId: 'a' }))).toBe(true)
    expect(branchDraftsEqual(draftWith({ agentId: 'a' }), draftWith({ agentId: 'b' }))).toBe(false)
    expect(branchDraftsEqual(
      draftWith({ execution: createBuiltinExecution('model-1', 'default', 'Old name') }),
      draftWith({ execution: createBuiltinExecution('model-1', 'default', 'New name') }),
    )).toBe(true)
    expect(branchDraftsEqual(draftWith({ yoloEnabled: true }), draftWith({ yoloEnabled: false }))).toBe(false)
  })
})
