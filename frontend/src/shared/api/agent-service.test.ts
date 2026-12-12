import { beforeEach, describe, expect, it, vi } from 'vitest'
import { agentService } from '@/shared/api/agent-service'
import { request } from '@/shared/api/client'
import type {
  AgentCreateDTO,
  AgentUpdateDTO,
  ModelCreateDTO,
  ModelUpdateDTO,
  ProviderCreateDTO,
  ProviderUpdateDTO,
} from '@/shared/api/generated/contracts'

vi.mock('@/shared/api/client', () => ({ request: vi.fn() }))

describe('agentService', () => {
  beforeEach(() => {
    vi.mocked(request).mockReset().mockResolvedValue(undefined)
  })

  it('maps global resource lists to catalog routes', async () => {
    const signal = new AbortController().signal
    await agentService.listProviders(signal)
    await agentService.listModels(signal)
    await agentService.listAgents(signal)
    await agentService.listTools()

    expect(request).toHaveBeenNthCalledWith(1, 'GET /api/platform/providers', {}, { signal })
    expect(request).toHaveBeenNthCalledWith(
      2,
      'GET /api/platform/models',
      {},
      { signal },
    )
    expect(request).toHaveBeenNthCalledWith(3, 'GET /api/platform/agents', {}, { signal })
    expect(request).toHaveBeenNthCalledWith(4, 'GET /api/platform/tools', {})
  })

  /**
   * Tests resource mutations, including UUID-based Agent fields and versioned archive routing.
   */
  it('maps provider, model and agent mutations to their catalog endpoints', async () => {
    const providerBody: ProviderCreateDTO = {
      name: 'minimax',
      providerType: 'openai',
      baseUrl: 'https://api.minimax.chat/v1',
      credential: { operation: 'SET', value: 'key' },
      modelCallTimeoutMillis: '1800000',
      modelCallIdleTimeoutMillis: '120000',
    }
    const modelBody: ModelCreateDTO = {
      providerName: 'minimax',
      type: 'MODEL',
      name: 'MiniMax-M2.7',
      modelId: 'wire-minimax',
      description: null,
      config: {
        limit: { context: 128000, output: 8192 },
        abilities: { tools: true, reasoning: false, midConversationSystemMessages: false, messageLevelEffort: false, inputModalities: ['TEXT'] },
        pricing: {
          base: { input: '0', output: '0', cacheRead: '0', cacheWrite: '0', cacheWriteByTtl: {}, reasoning: null },
          rules: [],
          changes: []
        },
        defaultVariant: 'default',
        variants: [{ id: 'default', promptCacheRetention: 'NONE' }],
      },
    }
    const agentBody: AgentCreateDTO = {
      name: 'default-assistant',
      description: null,
      driver: 'builtin',
      systemPrompt: null,
      defaultModelId: '00000000-0000-4000-8000-000000000001',
      variant: 'default',
      tools: [],
      skills: [],
      subagentIds: [],
      runtime: null,
      model: null,
      effort: null,
      nativeAgent: null,
      launchArgs: [],
    }
    const updateProviderBody: ProviderUpdateDTO = {
      credential: { operation: 'KEEP' },
      description: 'updated',
      modelCallTimeoutMillis: '1800000',
      modelCallIdleTimeoutMillis: '120000',
      expectedVersion: '7',
    }
    const updateModelBody: ModelUpdateDTO = {
      type: 'MODEL',
      name: 'MiniMax-M2.7-renamed',
      providerName: 'minimax',
      modelId: 'wire-minimax',
      description: null,
      expectedVersion: '8',
      config: {
        limit: { context: 128000, output: 8192 },
        abilities: { tools: true, reasoning: false, midConversationSystemMessages: false, messageLevelEffort: false, inputModalities: ['TEXT'] },
        pricing: {
          base: { input: '0', output: '0', cacheRead: '0', cacheWrite: '0', cacheWriteByTtl: {}, reasoning: null },
          rules: [],
          changes: []
        },
        defaultVariant: 'fast',
        variants: [{ id: 'fast', promptCacheRetention: 'NONE' }],
      },
    }
    const updateAgentBody: AgentUpdateDTO = {
      description: 'updated',
      expectedVersion: '9',
      driver: 'builtin',
      systemPrompt: null,
      defaultModelId: '00000000-0000-4000-8000-000000000001',
      variant: 'default',
      tools: [],
      skills: [],
      subagentIds: [],
      runtime: null,
      model: null,
      effort: null,
      nativeAgent: null,
      launchArgs: [],
    }
    await agentService.createProvider(providerBody)
    await agentService.updateProvider('minimax', updateProviderBody)
    await agentService.deleteProvider('minimax', '8')
    await agentService.createModel(modelBody)
    await agentService.updateModel('vendor/MiniMax M2.7', updateModelBody)
    await agentService.deleteModel('vendor/MiniMax M2.7', '10')
    await agentService.createAgent(agentBody)
    await agentService.updateAgent('default-assistant', updateAgentBody)
    await agentService.archiveAgent('default-assistant', '11')
    await agentService.deleteAgent('default-assistant', '12')

    expect(request).toHaveBeenNthCalledWith(1, 'POST /api/platform/providers', { body: providerBody })
    expect(request).toHaveBeenNthCalledWith(2, 'PUT /api/platform/providers/{name}', {
      path: { name: 'minimax' },
      body: updateProviderBody,
    })
    expect(request).toHaveBeenNthCalledWith(3, 'DELETE /api/platform/providers/{name}', {
      path: { name: 'minimax' },
      query: { expectedVersion: '8' },
    })
    expect(request).toHaveBeenNthCalledWith(
      4,
      'POST /api/platform/models',
      { body: modelBody },
    )
    expect(request).toHaveBeenNthCalledWith(
      5,
      'PUT /api/platform/models/{*name}',
      { path: { name: 'vendor/MiniMax M2.7' }, body: updateModelBody },
    )
    expect(request).toHaveBeenNthCalledWith(6, 'DELETE /api/platform/models/{*name}', {
      path: { name: 'vendor/MiniMax M2.7' },
      query: { expectedVersion: '10' },
    })
    expect(request).toHaveBeenNthCalledWith(7, 'POST /api/platform/agents', { body: agentBody })
    expect(request).toHaveBeenNthCalledWith(8, 'PUT /api/platform/agents/{name}', {
      path: { name: 'default-assistant' },
      body: updateAgentBody,
    })
    expect(request).toHaveBeenNthCalledWith(9, 'POST /api/platform/agents/{name}/archive', {
      path: { name: 'default-assistant' },
      query: { expectedVersion: '11' },
    })
    expect(request).toHaveBeenNthCalledWith(10, 'DELETE /api/platform/agents/{name}', {
      path: { name: 'default-assistant' },
      query: { expectedVersion: '12' },
    })
  })

  it('maps model catalog queries and refresh to their routes', async () => {
    await agentService.listModelCatalog(' speed ', 'cursor-1', 10)
    await agentService.refreshModelCatalog()

    expect(request).toHaveBeenNthCalledWith(
      1,
      'GET /api/platform/model-catalog',
      { query: { query: 'speed', cursor: 'cursor-1', limit: 10 } },
    )
    expect(request).toHaveBeenNthCalledWith(
      2,
      'POST /api/platform/model-catalog/refresh',
      {},
    )
  })
})
