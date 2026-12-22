import { describe, expect, it } from 'vitest'
import {
  createAgentEditorPlan,
  createModelEditorPlan,
  createProviderEditorPlan,
  editAgentEditorPlan,
  editModelEditorPlan,
  editProviderEditorPlan,
} from '@/features/catalog/ai-resource-editor-open-plans'
import type {
  AgentDTO,
  ModelConfigDTO,
  ModelDTO,
  ProviderDTO,
} from '@/shared/api/generated/contracts'

function modelConfig(): ModelConfigDTO {
  return {
    limit: { context: 128000, output: 8192 },
    abilities: { tools: true, reasoning: false, midConversationSystemMessages: false, messageLevelEffort: false, inputModalities: ['TEXT'] },
    pricing: {
      base: { input: '0', output: '0', cacheRead: '0', cacheWrite: '0', cacheWriteByTtl: {}, reasoning: null },
      rules: [],
      changes: []
    },
    defaultVariant: 'default',
    variants: [{ id: 'default', promptCacheRetention: 'NONE' }],
  }
}

function provider(id: string, name: string): ProviderDTO {
  return {
    id,
    name,
    description: null,
    providerType: 'openai',
    promptCacheRetentions: ['NONE', 'SHORT', 'LONG'],
    baseUrl: null,
    credential: { configured: true },
    modelCallTimeoutMillis: '1800000',
    modelCallIdleTimeoutMillis: '120000',
    version: '1',
    createdAt: 0,
    updatedAt: 0,
    modelHttpRetryStatusCodes: null,
  }
}

function model(id: string, providerName: string): ModelDTO {
  return {
    id: '00000000-0000-4000-8000-000000000001',
    providerName,
    type: 'MODEL',
    name: id,
    modelId: id.toLowerCase(),
    description: null,
    config: modelConfig(),
    version: '1',
    createdAt: 0,
    updatedAt: 0,
  }
}

function agent(name: string, modelName: string): AgentDTO {
  return {
    id: '00000000-0000-4000-8000-000000000002',
    name,
    description: null,
    driver: 'builtin',
    systemPrompt: null,
    defaultModelId: modelName === 'MiniMax' ? '00000000-0000-4000-8000-000000000001' : '00000000-0000-4000-8000-000000000003',
    variant: 'default',
    tools: [], skills: [], subagentIds: [], runtime: null, model: null, effort: null, nativeAgent: null,
    launchArgs: [], sharedSpaceCount: 0,
    version: '1',
    createdAt: 0,
    updatedAt: 0,
  }
}

describe('ai-resource-editor-open-plans', () => {
  it('leaves the new model plan unbound to a provider', () => {
    const plan = createModelEditorPlan()
    expect(plan.kind).toBe('model')
    if (plan.kind !== 'model') return
    expect(plan.modelDraft.providerName).toBe('')
  })

  it('returns null when editModelEditorPlan cannot find the model', () => {
    const providers = [provider('p1', 'minimax')]
    const models = [model('MiniMax', 'minimax')]
    expect(editModelEditorPlan(models, 'missing')).toBeNull()
    expect(editProviderEditorPlan(providers, 'missing' as never)).toBeNull()
    expect(editAgentEditorPlan([agent('a1', 'MiniMax')], 'missing' as never)).toBeNull()
  })

  it('builds an edit model plan when the model exists', () => {
    const models = [model('MiniMax', 'minimax')]
    const plan = editModelEditorPlan(models, 'MiniMax')
    expect(plan).not.toBeNull()
    if (!plan) return
    expect(plan.kind).toBe('model')
    if (plan.kind !== 'model') return
    expect(plan.modelDraft.name).toBe('MiniMax')
    expect(plan.modal).toMatchObject({ mode: 'edit', resourceKind: 'MODEL', name: 'MiniMax', expectedVersion: '1' })
  })

  it('prefills the driver and environment when creating inside a group', () => {
    expect(createAgentEditorPlan('archlinux').agentDraft).toMatchObject({ driver: 'local', environmentId: 'archlinux' })
    expect(createAgentEditorPlan().agentDraft).toMatchObject({ driver: 'builtin', environmentId: '' })
  })

  it('leaves the new agent plan unbound to a model', () => {
    const plan = createAgentEditorPlan()
    expect(plan.kind).toBe('agent')
    if (plan.kind !== 'agent') return
    expect(plan.agentDraft.defaultModelId).toBe('')
  })

  it('builds edit plan when the agent exists', () => {
    const agents = [agent('a1', 'MiniMax')]
    const plan = editAgentEditorPlan(agents, agents[0].id)
    expect(plan).not.toBeNull()
    if (!plan) return
    expect(plan.kind).toBe('agent')
    expect(plan.modal).toMatchObject({ mode: 'edit', name: 'a1', expectedVersion: '1' })
  })

  it('keeps an Agent edit plan identity when its Model is deleted or off-page', () => {
    const agents = [agent('a1', 'Deleted-Model')]
    const plan = editAgentEditorPlan(agents, agents[0].id)

    expect(plan).not.toBeNull()
    if (!plan) return
    expect(plan.agentDraft.defaultModelId).toBe('00000000-0000-4000-8000-000000000003')
    expect(plan.modal).toMatchObject({ mode: 'edit' })
  })

  it('builds a provider edit plan', () => {
    const providers = [provider('p1', 'minimax')]
    const plan = editProviderEditorPlan(providers, 'minimax')
    expect(plan).not.toBeNull()
    if (!plan) return
    expect(plan.kind).toBe('provider')
    if (plan.kind !== 'provider') return
    expect(plan.providerDraft.name).toBe('minimax')
    expect(plan.modal).toMatchObject({ mode: 'edit', name: 'minimax', expectedVersion: '1' })
  })

  it('returns a provider create plan', () => {
    const plan = createProviderEditorPlan()
    expect(plan.kind).toBe('provider')
    if (plan.kind !== 'provider') return
    expect(plan.modal.mode).toBe('create')
  })
})
