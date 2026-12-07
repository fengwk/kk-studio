import type { ReactNode } from 'react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, renderHook, waitFor } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import {
  useCatalogPageController,
  type CatalogPageScope,
} from '@/features/catalog/useCatalogPageController'
import { agentService } from '@/shared/api/agent-service'
import { ApiError } from '@/shared/api/client'
import { environmentService } from '@/features/environment/environment-service'
import type {
  AgentDTO,
  ModelDTO,
  ProviderDTO,
} from '@/shared/api/generated/contracts'

vi.mock('@/shared/api/agent-service', () => ({
  agentService: {
    listProviders: vi.fn(),
    listModels: vi.fn(),
    listAgents: vi.fn(),
    listTools: vi.fn(),
    createProvider: vi.fn(),
    updateProvider: vi.fn(),
    deleteProvider: vi.fn(),
    createModel: vi.fn(),
    updateModel: vi.fn(),
    deleteModel: vi.fn(),
    createAgent: vi.fn(),
    updateAgent: vi.fn(),
    archiveAgent: vi.fn(),
    deleteAgent: vi.fn(),
    restoreAgent: vi.fn(),
  },
}))
vi.mock('@/features/environment/environment-service', () => ({
  environmentService: {
    listEnvironments: vi.fn(),
    getEnvironmentRuntime: vi.fn(),
    startEnvironmentUpdate: vi.fn(),
  },
}))

const scopeQueryMatrix: Array<{
  scope: CatalogPageScope
  expected: {
    providers: number
    models: number
    agents: number
    tools: number
    environments: number
  }
}> = [
  {
    scope: 'agents',
    expected: { providers: 1, models: 1, agents: 1, tools: 1, environments: 0 },
  },
  {
    scope: 'models',
    expected: { providers: 1, models: 1, agents: 0, tools: 0, environments: 0 },
  },
  {
    scope: 'providers',
    expected: { providers: 1, models: 0, agents: 0, tools: 0, environments: 0 },
  },
]

describe('useCatalogPageController', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(agentService.listProviders).mockResolvedValue([provider()])
    vi.mocked(agentService.listModels).mockResolvedValue([model()])
    vi.mocked(agentService.listAgents).mockResolvedValue([agent()])
    vi.mocked(agentService.listTools).mockResolvedValue([])
    vi.mocked(environmentService.listEnvironments).mockResolvedValue([])
  })

  it.each(scopeQueryMatrix)(
    'loads only the resource queries required by the $scope catalog page',
    async ({ scope, expected }) => {
      const { result } = renderHook(() => useCatalogPageController(scope), {
        wrapper: queryWrapper(new QueryClient(queryClientOptions)),
      })

      await waitFor(() => {
        expect(agentService.listProviders).toHaveBeenCalledTimes(expected.providers)
        expect(agentService.listModels).toHaveBeenCalledTimes(expected.models)
        expect(agentService.listAgents).toHaveBeenCalledTimes(expected.agents)
        expect(agentService.listTools).toHaveBeenCalledTimes(expected.tools)
        expect(environmentService.listEnvironments).toHaveBeenCalledTimes(
          expected.environments,
        )
        expect(result.current.busy).toBe(false)
        expect(result.current.error).toBeNull()
      })
    },
  )

  // 页面级失败只能来自当前作用域的主列表：附属目录失败由能力面板就地降级，不能吞掉已读到的 Agent。
  it('keeps the primary list usable when only the capability directories fail', async () => {
    vi.mocked(agentService.listTools).mockRejectedValue(
      new ApiError('tools down', 500),
    )

    const { result } = renderHook(() => useCatalogPageController('agents'), {
      wrapper: queryWrapper(new QueryClient(queryClientOptions)),
    })

    await waitFor(() => expect(result.current.agentPanelProps.agents).toHaveLength(1))
    expect(result.current.busy).toBe(false)
    expect(result.current.error).toBeNull()
  })

  it('surfaces the primary list failure and retries the same query', async () => {
    vi.mocked(agentService.listAgents).mockRejectedValueOnce(
      new ApiError('agents down', 500),
    )

    const { result } = renderHook(() => useCatalogPageController('agents'), {
      wrapper: queryWrapper(new QueryClient(queryClientOptions)),
    })

    await waitFor(() => expect(result.current.error).not.toBeNull())
    expect(result.current.agentPanelProps.agents).toHaveLength(0)

    vi.mocked(agentService.listAgents).mockResolvedValue([agent()])
    act(() => result.current.retry())

    await waitFor(() => expect(result.current.error).toBeNull())
    expect(result.current.agentPanelProps.agents).toHaveLength(1)
  })

  // Restore submits the archived version and refreshes the personal Agent list.
  it('restores an archived Agent by ID and version', async () => {
    const archived = { ...agent(), archived: true, version: '7' }
    vi.mocked(agentService.listAgents).mockResolvedValueOnce([archived])
    vi.mocked(agentService.restoreAgent).mockResolvedValue(agent())
    const { result } = renderHook(() => useCatalogPageController('agents'), {
      wrapper: queryWrapper(new QueryClient(queryClientOptions)),
    })
    await waitFor(() => expect(result.current.agentPanelProps.agents[0]?.archived).toBe(true))
    act(() => result.current.agentPanelProps.onRestore(archived))
    await waitFor(() => expect(result.current.agentPanelProps.agents[0]?.archived).toBe(false))
    expect(agentService.restoreAgent).toHaveBeenCalledWith(archived.id, '7')
  })

  // 删除失败发生在确认弹窗内：错误随弹窗就地呈现，页面横幅不再承担它。
  it('keeps a failed Agent archive inside its confirm modal instead of the page banner', async () => {
    vi.mocked(agentService.archiveAgent).mockRejectedValue(
      new ApiError('Conflict', 409),
    )

    const { result } = renderHook(() => useCatalogPageController('agents'), {
      wrapper: queryWrapper(new QueryClient(queryClientOptions)),
    })
    await waitFor(() => expect(result.current.agentPanelProps.agents).toHaveLength(1))

    act(() => result.current.agentPanelProps.onDelete(agent()))
    await act(async () => {
      result.current.resourceDeleteConfirmModal.modal?.onConfirm()
    })

    await waitFor(() =>
      expect(result.current.resourceDeleteConfirmModal.modal?.error).toBe('资源冲突，请刷新后重试'),
    )
    expect(result.current.mutationError).toBeNull()
  })

  it('keeps provider/model delete and Agent archive interactions in the Catalog runtime', async () => {
    const { result } = renderHook(() => useCatalogPageController('agents'), {
      wrapper: queryWrapper(new QueryClient(queryClientOptions)),
    })

    await waitFor(() => expect(result.current.busy).toBe(false))

    act(() => result.current.providerPanelProps.onCreate())
    expect(result.current.resourceEditorModal.modal).toMatchObject({
      kind: 'provider',
      mode: 'create',
    })
    act(() => result.current.resourceEditorModal.onClose())
    act(() => result.current.providerPanelProps.onEdit(provider()))
    expect(result.current.resourceEditorModal.modal).toMatchObject({
      kind: 'provider',
      mode: 'edit',
    })
    act(() => result.current.providerPanelProps.onDelete(provider()))
    expect(result.current.resourceDeleteConfirmModal.modal?.title).toBe(
      '删除提供商：stub',
    )

    act(() => result.current.modelPanelProps.onCreate())
    expect(result.current.resourceEditorModal.modal).toMatchObject({
      kind: 'model',
      mode: 'create',
    })
    act(() => result.current.resourceEditorModal.onClose())
    act(() =>
      result.current.modelPanelProps.onEdit(
        result.current.modelPanelProps.models[0],
      ),
    )
    expect(result.current.resourceEditorModal.modal).toMatchObject({
      kind: 'model',
      mode: 'edit',
    })
    act(() =>
      result.current.modelPanelProps.onDelete(
        result.current.modelPanelProps.models[0],
      ),
    )
    expect(result.current.resourceDeleteConfirmModal.modal?.title).toBe(
      '删除模型：model',
    )

    act(() => result.current.agentPanelProps.onCreate())
    expect(result.current.resourceEditorModal.modal).toMatchObject({
      kind: 'agent',
      mode: 'create',
    })
    act(() => result.current.resourceEditorModal.onClose())
    act(() =>
      result.current.agentPanelProps.onEdit(
        result.current.agentPanelProps.agents[0],
      ),
    )
    expect(result.current.resourceEditorModal.modal).toMatchObject({
      kind: 'agent',
      mode: 'edit',
    })
    act(() =>
      result.current.agentPanelProps.onDelete(
        result.current.agentPanelProps.agents[0],
      ),
    )
    expect(result.current.resourceDeleteConfirmModal.modal?.title).toBe(
      '归档 Agent：default-assistant',
    )
  })
})

const queryClientOptions = {
  defaultOptions: {
    queries: { retry: false },
    mutations: { retry: false },
  },
}

function queryWrapper(queryClient: QueryClient) {
  return function QueryWrapper({ children }: { children: ReactNode }) {
    return (
      <QueryClientProvider client={queryClient}>
        {children}
      </QueryClientProvider>
    )
  }
}

function provider(): ProviderDTO {
  return {
    id: '00000000-0000-4000-8000-000000000040',
    name: 'stub',
    description: 'Local provider',
    providerType: 'openai',
    promptCacheRetentions: ['NONE', 'SHORT', 'LONG'],
    baseUrl: 'http://stub.local/v1',
    credential: { configured: true },
    modelCallTimeoutMillis: '1800000',
    modelCallIdleTimeoutMillis: '120000',
    version: '1',
    createdAt: 0,
    updatedAt: 0,
    modelHttpRetryStatusCodes: null,
  }
}

function model(): ModelDTO {
  return {
    id: '00000000-0000-4000-8000-000000000020',
    providerName: 'stub',
    type: 'MODEL',
    name: 'model',
    modelId: 'model-1',
    description: 'Test model',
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
    version: '1',
    createdAt: 0,
    updatedAt: 0,
  }
}

function agent(): AgentDTO {
  return {
    id: '00000000-0000-4000-8000-000000000010',
    name: 'default-assistant', description: null, driver: 'builtin', systemPrompt: null,
    defaultModelId: '00000000-0000-4000-8000-000000000020', variant: 'default',
    tools: [], skills: [], subagentIds: [], runtime: null, model: null, effort: null,
    nativeAgent: null, launchArgs: [], archived: false, sharedSpaceCount: 0,
    version: '1',
    createdAt: 0,
    updatedAt: 0,
  }
}
