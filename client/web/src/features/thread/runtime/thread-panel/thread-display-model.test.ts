import { describe, expect, it } from 'vitest'
import { createBuiltinExecution, createLocalExecution } from '@/shared/api/contracts/ai-runtime'
import { resolveDisplayModel, type ThreadAgentOption } from './thread-display-model'
import type { HarnessBranchSettingsDTO } from '@/shared/api/generated/contracts'
import type { BranchDraft } from '@/features/thread/thread-settings'
import type { ThreadComposerModelOption } from './thread-composer-control-types'

const MODEL_ID = '11111111-1111-4111-8111-111111111111'
const OTHER_ID = '22222222-2222-4222-8222-222222222222'
const AGENT_ID = '33333333-3333-4333-8333-333333333333'

const models: ThreadComposerModelOption[] = [
  {
    id: MODEL_ID,
    name: 'vendor:model:free',
    type: 'MODEL',
    config: { defaultVariant: 'default', variants: [{ id: 'default' }, { id: 'high' }] },
  },
]

const otherModel: ThreadComposerModelOption = { id: OTHER_ID, name: 'vendor:other:free', type: 'MODEL', config: null }

function settings(overrides: Partial<HarnessBranchSettingsDTO> = {}): HarnessBranchSettingsDTO {
  return {
    agentId: AGENT_ID,
    agentName: 'Agent',
    driver: 'builtin',
    execution: null,
    modelName: 'vendor:model:free',
    variant: 'default',
    ...overrides,
  }
}

function draft(overrides: Partial<BranchDraft> = {}): BranchDraft {
  return { agentId: AGENT_ID, execution: null, yoloEnabled: false, ...overrides }
}

function agent(overrides: Partial<ThreadAgentOption> = {}): ThreadAgentOption {
  return {
    id: AGENT_ID,
    name: 'Agent',
    driver: 'builtin',
    environmentId: null,
    environmentName: null,
    environmentReady: null,
    owned: true,
    defaultModelId: MODEL_ID,
    variant: null,
    model: null,
    effort: null,
    ...overrides,
  }
}

const base = {
  threadSettings: settings(),
  draft: draft(),
  selectedAgent: agent(),
  models,
  selectedAgentResolved: true,
  agentDefaultLabel: 'Agent 默认值',
}

describe('resolveDisplayModel', () => {
  it('uses branch settings while a turn is running even when the draft differs', () => {
    const result = resolveDisplayModel({
      ...base,
      activeTurn: true,
      threadSettings: settings({ modelName: 'running-model', variant: 'high' }),
      draft: draft({ execution: createBuiltinExecution(OTHER_ID, 'low', 'draft-model') }),
    })
    expect(result).toMatchObject({ driver: 'builtin', modelLabel: 'running-model (high)', overrideActive: false })
  })

  it('uses an explicit builtin override owned by the user', () => {
    const result = resolveDisplayModel({
      ...base,
      activeTurn: false,
      models: [...models, otherModel],
      draft: draft({ execution: createBuiltinExecution(OTHER_ID, 'high', 'vendor:other:free') }),
    })
    expect(result).toMatchObject({
      driver: 'builtin',
      overrideActive: true,
      modelLabel: 'vendor:other:free (high)',
      modelSelection: { modelId: OTHER_ID, modelName: 'vendor:other:free', variant: 'high' },
    })
  })

  it('uses an explicit local override', () => {
    const result = resolveDisplayModel({
      ...base,
      activeTurn: false,
      selectedAgent: agent({ driver: 'local' }),
      threadSettings: settings({ driver: 'local', modelName: 'sonnet', variant: 'high' }),
      draft: draft({ execution: createLocalExecution('opus', 'low') }),
    })
    expect(result).toMatchObject({
      driver: 'local',
      overrideActive: true,
      modelLabel: 'opus (low)',
      localModelSelection: { model: 'opus', effort: 'low' },
    })
  })

  it('uses branch settings when the draft follows the thread Agent without an override', () => {
    const result = resolveDisplayModel({
      ...base,
      activeTurn: false,
      threadSettings: settings({ driver: 'local', modelName: 'sonnet', variant: 'high' }),
      selectedAgent: agent({ driver: 'local', model: 'sonnet', effort: 'high' }),
    })
    expect(result).toMatchObject({ driver: 'local', overrideActive: false, modelLabel: 'sonnet (high)' })
  })

  it('uses the selected owned builtin Agent default model and variant', () => {
    const result = resolveDisplayModel({
      ...base,
      activeTurn: false,
      threadSettings: settings({ agentId: '44444444-4444-4444-8444-444444444444' }),
      selectedAgent: agent({ id: '55555555-5555-4555-8555-555555555555', variant: 'high' }),
    })
    expect(result).toMatchObject({
      driver: 'builtin',
      overrideActive: false,
      modelLabel: 'vendor:model:free (high)',
      modelSelection: { modelId: MODEL_ID, modelName: 'vendor:model:free', variant: 'high' },
    })
  })

  it('uses the selected owned Local Agent default model and effort', () => {
    const result = resolveDisplayModel({
      ...base,
      activeTurn: false,
      threadSettings: settings({ agentId: '44444444-4444-4444-8444-444444444444' }),
      selectedAgent: agent({
        id: '55555555-5555-4555-8555-555555555555', driver: 'local', model: 'sonnet', effort: 'low',
      }),
    })
    expect(result).toMatchObject({ driver: 'local', overrideActive: false, modelLabel: 'sonnet (low)' })
  })

  it('shows Agent default for a shared Agent and ignores any override in the draft', () => {
    const result = resolveDisplayModel({
      ...base,
      activeTurn: false,
      selectedAgent: agent({ owned: false }),
      draft: draft({ execution: createBuiltinExecution(OTHER_ID, 'high', 'shared-model') }),
    })
    expect(result).toMatchObject({ driver: 'builtin', overrideActive: false, modelLabel: 'Agent 默认值' })
    expect(result.modelSelection).toBeNull()
  })

  it('shows only the Agent when the deleted Agent has no driver', () => {
    const result = resolveDisplayModel({
      ...base,
      activeTurn: false,
      threadSettings: settings({ agentName: null, driver: null, execution: null, modelName: null, variant: null }),
      selectedAgent: undefined,
    })
    expect(result).toMatchObject({ driver: null, modelLabel: '' })
  })

  it('shows Deleted model for a deleted override model and a deleted builtin default model', () => {
    expect(resolveDisplayModel({
      ...base,
      activeTurn: false,
      draft: draft({ execution: createBuiltinExecution(OTHER_ID, 'high', null) }),
    }).modelLabel).toBe('已删除的模型')
    expect(resolveDisplayModel({
      ...base,
      activeTurn: false,
      threadSettings: settings({ modelName: null, variant: null }),
      selectedAgent: agent({ defaultModelId: '66666666-6666-4666-8666-666666666666' }),
    }).modelLabel).toBe('已删除的模型')
  })

  it('shows Agent default for an owned Local Agent without a configured model', () => {
    expect(resolveDisplayModel({
      ...base,
      activeTurn: false,
      threadSettings: settings({ agentId: '44444444-4444-4444-8444-444444444444' }),
      selectedAgent: agent({
        id: '55555555-5555-4555-8555-555555555555', driver: 'local', model: null, effort: null,
      }),
    }).modelLabel).toBe('Agent 默认值')
  })
})

describe('resolveDisplayModel catalog freshness', () => {
  const override = draft({ execution: createBuiltinExecution(OTHER_ID, 'high', 'old-name') })
  const label = (input: Partial<Parameters<typeof resolveDisplayModel>[0]>) =>
    resolveDisplayModel({ ...base, activeTurn: false, draft: override, ...input }).modelLabel

  // 覆盖模型按目录中的当前名称展示：改名跟随目录，删除后提示已删除。
  it('follows a renamed or deleted override model', () => {
    expect(label({ models: [...models, otherModel] })).toBe('vendor:other:free (high)')
    expect(label({ models })).toBe('已删除的模型')
  })

  // 目录或归属尚未读到时不猜测，也不把未知当作已删除。
  it('shows no wrong name while catalogs are loading', () => {
    expect(label({ models: null, draft: draft(), threadSettings: settings({ execution: null }), selectedAgent: agent({ id: 'other' }) })).not.toBe('已删除的模型')
    expect(label({ models: null, draft: draft({ agentId: 'other' }), selectedAgent: agent({ id: 'other' }) })).toBe('')
    expect(label({ selectedAgentResolved: false, selectedAgent: undefined })).toBe('')
    expect(resolveDisplayModel({ ...base, activeTurn: false, selectedAgent: undefined, selectedAgentResolved: false }).driver).toBe('builtin')
  })
})
