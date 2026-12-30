import type { ReactNode } from 'react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, renderHook, screen, waitFor, within } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import {
  useCatalogPageController,
  type CatalogPageScope,
} from '@/features/catalog/useCatalogPageController'
import { agentService } from '@/shared/api/agent-service'
import { ResourceDeleteDialog, ResourceEditorDialog } from '@/app/ai-console/ai-extension'
import { CatalogPage } from './CatalogPage'
import { queryKeys } from '@/shared/lib/query-keys'
import { ApiError } from '@/shared/api/client'
import { environmentService } from '@/features/environment/environment-service'
import { skillLibraryService } from '@/shared/api/skill-library-service'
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
    deleteAgent: vi.fn(),
  },
}))
vi.mock('@/shared/api/skill-library-service', () => ({
  skillLibraryService: { list: vi.fn(async () => []) },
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
    expected: { providers: 1, models: 1, agents: 1, tools: 1, environments: 1 },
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

  it.each([
    ['agents', 'Agent', '新建 Agent'],
    ['models', '模型', '新建模型'],
    ['providers', '提供商', '新建提供商'],
  ] as const)('uses the %s page inventory for its heading, search and editor', async (scope, title, action) => {
    render(<CatalogPage scope={scope}><ResourceEditorDialog /></CatalogPage>, { wrapper: queryWrapper(new QueryClient(queryClientOptions)) })
    expect(await screen.findByRole('heading', { level: 1, name: title + ' 1' })).toBeVisible()
    fireEvent.change(screen.getByRole('textbox', { name: '搜索资源...' }), { target: { value: 'not-in-this-inventory' } })
    expect(await screen.findByText('没有匹配的资源。')).toBeVisible()
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent(title + ' 1')
    fireEvent.click(screen.getByRole('button', { name: action }))
    expect(await screen.findByRole('dialog', { name: '创建 ' + title })).toBeVisible()
  })

  // 模型与技能目录读到之前只占位，卡片不展示内部 ID。
  it('shows no internal ids while the model and skill catalogs load', async () => {
    vi.mocked(agentService.listModels).mockReturnValue(new Promise(() => undefined))
    vi.mocked(skillLibraryService.list).mockReturnValue(new Promise(() => undefined))
    vi.mocked(agentService.listAgents).mockResolvedValue([{ ...agent(), defaultModelId: 'model-uuid', skillIds: ['skill-uuid'] }])
    render(<CatalogPage scope="agents" />, { wrapper: queryWrapper(new QueryClient(queryClientOptions)) })
    expect(await screen.findByRole('heading', { level: 1, name: 'Agent 1' })).toBeVisible()
    expect(screen.getAllByText('…')).toHaveLength(2)
    expect(screen.queryByText(/model-uuid|skill-uuid/)).not.toBeInTheDocument()
  })

  it('offers a single create entry with grouped agents and with none', async () => {
    const page = render(<CatalogPage scope="agents" />, { wrapper: queryWrapper(new QueryClient(queryClientOptions)) })
    expect(await screen.findByRole('heading', { name: agent().name })).toBeVisible()
    expect(screen.getAllByRole('button', { name: '新建 Agent' })).toHaveLength(1)
    page.unmount()

    vi.mocked(agentService.listAgents).mockResolvedValueOnce([])
    render(<CatalogPage scope="agents" />, { wrapper: queryWrapper(new QueryClient(queryClientOptions)) })
    expect(await screen.findByRole('heading', { name: '新建第一个 Agent' })).toBeVisible()
    expect(screen.getAllByRole('button', { name: '新建 Agent' })).toHaveLength(1)
  })

  it('distinguishes an unread catalog from a cached empty list during a temporary outage', async () => {
    const client = new QueryClient(queryClientOptions)
    const read = vi.mocked(agentService.listAgents)
    const outage = new ApiError('Service unavailable', 503)
    read.mockRejectedValueOnce(outage).mockResolvedValueOnce([])
    render(<CatalogPage scope="agents" />, { wrapper: queryWrapper(client) })
    expect(await screen.findByRole('alert')).toBeVisible()
    expect(screen.queryByRole('button', { name: '新建 Agent' })).toBeNull()

    fireEvent.click(screen.getByRole('button', { name: '重试' }))
    expect(await screen.findByRole('button', { name: '新建 Agent' })).toBeVisible()
    read.mockRejectedValueOnce(outage)
    await act(() => client.invalidateQueries({ queryKey: queryKeys.agents.list, exact: true }))
    expect(await screen.findByRole('alert')).toBeVisible()
    expect(screen.getByRole('button', { name: '新建 Agent' })).toBeVisible()
  })

  it('keeps a loaded Agent visible alongside the error when the primary list fails to refresh', async () => {
    const client = new QueryClient(queryClientOptions)
    render(<CatalogPage scope="agents" />, { wrapper: queryWrapper(client) })
    const card = await screen.findByRole('heading', { name: agent().name })
    vi.mocked(agentService.listAgents).mockRejectedValueOnce(new ApiError('refresh failed', 503))
    await act(() => client.invalidateQueries({ queryKey: queryKeys.agents.list, exact: true }))
    expect(await screen.findByRole('alert')).toBeVisible()
    expect(card).toBeVisible()
    expect(screen.getByRole('heading', { level: 1 })).toHaveAccessibleName('Agent 1')

    vi.mocked(agentService.listAgents).mockRejectedValueOnce(new ApiError('access denied', 403))
    await act(() => client.invalidateQueries({ queryKey: queryKeys.agents.list, exact: true }))
    await waitFor(() => expect(screen.queryByRole('heading', { name: agent().name })).toBeNull())
    expect(screen.getByRole('heading', { level: 1 })).toHaveAccessibleName('Agent')
    // A later outage is not new evidence of access. Only a successful read can restore inventory.
    vi.mocked(agentService.listAgents).mockRejectedValueOnce(new ApiError('still unavailable', 503))
    await act(() => client.invalidateQueries({ queryKey: queryKeys.agents.list, exact: true }))
    await waitFor(() => expect(screen.getByRole('alert')).toHaveTextContent('服务暂时异常，请稍后重试'))
    expect(screen.queryByRole('heading', { name: agent().name })).toBeNull()
    expect(screen.queryByRole('button', { name: '新建 Agent' })).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: '重试' }))
    expect(await screen.findByRole('heading', { name: agent().name })).toBeVisible()
  })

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

  it('does not leave a page alert or a reopened editor alert after a failed save is dismissed', async () => {
    vi.mocked(agentService.createProvider).mockRejectedValueOnce(new ApiError('Failed to fetch', undefined, 'network_error'))
    render(<CatalogPage scope="providers"><ResourceEditorDialog /></CatalogPage>, { wrapper: queryWrapper(new QueryClient(queryClientOptions)) })
    const create = await screen.findByRole('button', { name: '新建提供商' })
    fireEvent.click(create)
    const dialog = within(await screen.findByRole('dialog', { name: '创建 提供商' }))
    fireEvent.change(dialog.getByRole('textbox', { name: '名称' }), { target: { value: 'draft-provider' } })
    fireEvent.click(dialog.getByRole('button', { name: '创建' }))
    expect(await dialog.findByText('网络异常，请稍后重试')).toBeVisible()

    fireEvent.click(dialog.getByRole('button', { name: '取消' }))
    fireEvent.click(await screen.findByRole('button', { name: /放弃/ }))
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()

    fireEvent.click(create)
    const reopened = within(await screen.findByRole('dialog', { name: '创建 提供商' }))
    expect(reopened.getByRole('textbox', { name: '名称' })).toHaveValue('')
    expect(reopened.queryByRole('alert')).not.toBeInTheDocument()
  })

  // 删除失败发生在确认弹窗内：错误随弹窗就地呈现，不写入页面横幅。
  it('keeps a failed Agent delete inside its confirm modal instead of the page banner', async () => {
    vi.mocked(agentService.deleteAgent).mockRejectedValue(
      new ApiError('Conflict', 409),
    )

    render(<CatalogPage scope="agents"><ResourceDeleteDialog /></CatalogPage>, { wrapper: queryWrapper(new QueryClient(queryClientOptions)) })
    fireEvent.click(await screen.findByRole('button', { name: `删除 ${agent().name}` }))
    const dialog = within(screen.getByRole('alertdialog'))
    fireEvent.click(dialog.getByRole('button', { name: '删除' }))
    expect(await dialog.findByRole('alert')).toHaveTextContent('资源冲突，请刷新后重试')
    fireEvent.click(dialog.getByRole('button', { name: '取消' }))
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it('keeps provider/model/Agent delete interactions in the Catalog runtime', async () => {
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
      '删除 Agent：default-assistant',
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
    id: '64',
    name: 'stub',
    description: 'Local provider',
    providerType: 'openai',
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
    id: '32',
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
    id: '16',
    name: 'default-assistant', description: null, driver: 'builtin', systemPrompt: null,
    defaultModelId: '32', variant: 'default',
    tools: [], skillIds: [], useProjectSkills: false, allowDelegation: false, subagentIds: [], runtime: null, model: null, effort: null,
    nativeAgent: null, launchArgs: [], sharedSpaceCount: 0,
    version: '1',
    createdAt: 0,
    updatedAt: 0,
  }
}
