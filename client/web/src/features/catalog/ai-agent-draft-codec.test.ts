import { describe, expect, it } from 'vitest'
import { emptyAgentDraft, toAgentDraft, toEditableAgent, toEditableAgentUpdate } from '@/features/catalog/ai-agent-draft-codec'
import type { AgentDraft } from '@/features/catalog/ai-console-types'
import type { AgentDTO, ModelDTO } from '@/shared/api/generated/contracts'

const modelId = '1'
const agentId = '2'

function model(): ModelDTO {
  return {
    id: modelId,
    providerName: 'minimax',
    type: 'MODEL',
    name: 'model',
    modelId: 'model-id',
    description: null,
    config: {
      limit: { context: 128000, output: 8192 },
      abilities: { tools: true, reasoning: false, midConversationSystemMessages: false, messageLevelEffort: false, inputModalities: ['TEXT'] },
      pricing: {
        base: { input: '0', output: '0', cacheRead: '0', cacheWrite: '0', cacheWriteByTtl: {}, reasoning: null },
        rules: [], changes: [],
      },
      defaultVariant: 'quality',
      variants: [{ id: 'quality', promptCacheRetention: 'NONE' }],
    },
    version: '1',
    createdAt: 0,
    updatedAt: 0,
  }
}

function draft(overrides: Partial<AgentDraft> = {}): AgentDraft {
  return {
    ...emptyAgentDraft(model()),
    name: ' assistant ',
    description: ' description ',
    systemPrompt: ' prompt ',
    variant: 'quality',
    tools: [' read ', 'shell'],
    subagentIds: [agentId],
    runtime: 'node',
    model: 'runtime-model',
    effort: 'high',
    nativeAgent: 'native',
    launchArgs: ['--one', ' --two '],
    ...overrides,
  }
}

const baseAgent = (): AgentDTO => ({
  id: agentId,
  name: 'assistant',
  description: null,
  driver: 'builtin',
  systemPrompt: null,
  defaultModelId: modelId,
  variant: 'quality',
  tools: [' read ', ''],
  cliPermissions: ['SHARE'],
  subagentIds: [agentId],
  runtime: null,
  model: null,
  effort: null,
  nativeAgent: null,
  launchArgs: [],
  sharedSpaceCount: 0,
  version: '1',
  createdAt: 0,
  updatedAt: 0,
})

describe('ai-agent-draft-codec', () => {
  it('seeds the default Model by UUID and handles an empty catalog', () => {
    expect(emptyAgentDraft(model())).toMatchObject({ driver: 'builtin', defaultModelId: modelId })
    expect(emptyAgentDraft()).toMatchObject({ driver: 'builtin', defaultModelId: '', subagentIds: [], cliPermissions: ['READ'] })
  })

  it('round-trips empty and write-only permissions for both drivers', () => {
    for (const cliPermissions of [[], ['DELETE', 'ORGANIZE']]) {
      for (const config of [{}, { driver: 'local', environmentId: '256', runtime: 'claude' }]) {
        const input = draft({ ...config, cliPermissions })
        expect(toEditableAgent(input).cliPermissions).toEqual(cliPermissions)
        expect(toEditableAgentUpdate(input).cliPermissions).toEqual(cliPermissions)
      }
    }
  })

  it('projects flat Agent DTOs into editable drafts', () => {
    expect(toAgentDraft(baseAgent())).toEqual({
      name: 'assistant', description: '', driver: 'builtin', systemPrompt: '',
      defaultModelId: modelId, variant: 'quality', tools: ['read'],
      cliPermissions: ['SHARE'], subagentIds: [agentId], environmentId: '', runtime: '', model: '', effort: '',
      nativeAgent: '', launchArgs: [],
    })
  })

  it('creates flat UUID-based create and update bodies', () => {
    expect(toEditableAgent(draft())).toEqual({
      name: 'assistant', description: 'description', driver: 'builtin', systemPrompt: 'prompt',
      defaultModelId: modelId, variant: 'quality', tools: ['read', 'shell'],
      cliPermissions: ['READ'], subagentIds: [agentId], environmentId: null, runtime: null, model: null, effort: null,
      nativeAgent: null, launchArgs: [],
    })
    expect(toEditableAgentUpdate(draft())).toEqual({
      description: 'description', driver: 'builtin', systemPrompt: 'prompt',
      defaultModelId: modelId, variant: 'quality', tools: ['read', 'shell'],
      cliPermissions: ['READ'], subagentIds: [agentId], environmentId: null, runtime: null, model: null, effort: null,
      nativeAgent: null, launchArgs: [],
    })
  })

  it('strips built-in fields from local Agent payloads and preserves launch argument literals', () => {
    const environmentId = '9'
    const local = draft({
      driver: 'local', defaultModelId: '', variant: '', systemPrompt: '', tools: [], subagentIds: [],
      environmentId, runtime: 'claude', launchArgs: [' --keep-space ', ''],
    })
    expect(toEditableAgent(local)).toEqual({
      name: 'assistant', description: 'description', driver: 'local', systemPrompt: null,
      defaultModelId: null, variant: null, tools: [], cliPermissions: ['READ'], subagentIds: [],
      environmentId, runtime: 'claude', model: 'runtime-model', effort: 'high', nativeAgent: 'native',
      launchArgs: [' --keep-space ', ''],
    })
    expect(toAgentDraft({ ...baseAgent(), driver: 'local', runtime: 'claude', launchArgs: [' --keep-space ', ''] }).launchArgs)
      .toEqual([' --keep-space ', ''])
    expect(toAgentDraft({ ...baseAgent(), driver: 'local', environmentId, runtime: 'claude' }).environmentId)
      .toBe(environmentId)
  })

  it('normalizes blank optional fields and rejects invalid or duplicate references', () => {
    const environmentId = '9'
    expect(toEditableAgent(draft({ driver: 'local', defaultModelId: '', description: '', systemPrompt: '', tools: [], subagentIds: [], environmentId, runtime: 'claude' }))).toMatchObject({
      description: null, defaultModelId: null,
    })
    expect(() => toEditableAgent(draft({ name: ' ' }))).toThrow(/请填写名称/)
    expect(() => toEditableAgent(draft({ defaultModelId: '' }))).toThrow(/请选择模型/)
    expect(() => toEditableAgent(draft({ driver: 'local', environmentId: '', runtime: 'claude' }))).toThrow(/请为本地 Agent 选择环境/)
    expect(() => toEditableAgent(draft({ driver: 'local', environmentId: 'not-a-uuid', runtime: 'claude' }))).toThrow(/规范十进制/)
    expect(() => toEditableAgent(draft({ driver: 'local', environmentId, runtime: 'node' }))).toThrow(/请选择本地运行时/)
    expect(() => toEditableAgent(draft({ driver: 'local', environmentId, runtime: 'codex' }))).toThrow(/原生 Agent/)
    expect(() => toEditableAgent(draft({ driver: 'local', environmentId, runtime: 'pi', nativeAgent: '' }))).toThrow(/启动参数/)
    expect(() => toEditableAgent(draft({ driver: 'local', environmentId, runtime: 'dsh', nativeAgent: '', launchArgs: ['--x'] }))).toThrow(/启动参数/)
    expect(() => toEditableAgent(draft({ driver: 'local', environmentId, runtime: 'bottega', nativeAgent: '', launchArgs: ['--x'] }))).toThrow(/启动参数/)
    expect(() => toEditableAgent(draft({ defaultModelId: 'not-a-uuid' }))).toThrow(/规范十进制/)
    expect(() => toEditableAgent(draft({ tools: ['read', 'read'] }))).toThrow(/名称不能重复/)
    expect(() => toEditableAgent(draft({ subagentIds: [agentId, agentId] }))).toThrow(/名称不能重复/)
  })
})
