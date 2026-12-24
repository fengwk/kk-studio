import { describe, expect, it } from 'vitest'
import {
  branchDraftFromBranchSettings,
} from '@/features/thread/thread-settings'
import { createBuiltinExecution } from '@/shared/api/contracts/ai-runtime'
import type { HarnessBranchSettingsDTO } from '@/shared/api/generated/contracts'

describe('BranchDraft conversion', () => {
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
})
