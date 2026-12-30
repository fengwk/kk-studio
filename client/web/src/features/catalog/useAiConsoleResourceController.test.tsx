import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ResourceEditorModal } from '@/features/catalog/AiConsoleResourceEditorModal'
import { useAiConsoleResourceController } from '@/features/catalog/useAiConsoleResourceController'
import { setLocale } from '@/shared/i18n'
import { agentService } from '@/shared/api/agent-service'
import { ApiError } from '@/shared/api/client'
import { queryKeys } from '@/shared/lib/query-keys'
import type {
  AgentDTO,
  SingleModelDTO,
  ProviderDTO,
} from '@/shared/api/generated/contracts'

vi.mock('@/features/environment/environment-service', () => ({
  environmentService: {
    listEnvironments: vi.fn(async () => []),
    getEnvironmentRuntime: vi.fn(),
    startEnvironmentUpdate: vi.fn(),
  },
}))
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

describe('useAiConsoleResourceController', () => {
  let currentProvider = provider()
  let currentModel = model()
  let currentAgent = agent()

  beforeEach(() => {
    vi.clearAllMocks()
    currentProvider = provider()
    currentModel = model()
    currentAgent = agent()

    vi.mocked(agentService.listProviders).mockImplementation(async () => [currentProvider])
    vi.mocked(agentService.listModels).mockImplementation(async () => [currentModel])
    vi.mocked(agentService.listAgents).mockImplementation(async () => [currentAgent])
    vi.mocked(agentService.listTools).mockResolvedValue([])
    vi.mocked(agentService.createProvider).mockResolvedValue(currentProvider)
    vi.mocked(agentService.deleteProvider).mockResolvedValue(undefined)
    vi.mocked(agentService.createModel).mockResolvedValue(currentModel)
    vi.mocked(agentService.deleteModel).mockResolvedValue(undefined)
    vi.mocked(agentService.createAgent).mockResolvedValue(currentAgent)
    vi.mocked(agentService.deleteAgent).mockResolvedValue(undefined)
    vi.mocked(agentService.updateProvider).mockImplementation(async (_name, data) => {
      currentProvider = {
        ...currentProvider,
        ...data,
        description: data.description !== undefined ? data.description : currentProvider.description,
        baseUrl: data.baseUrl !== undefined ? data.baseUrl : currentProvider.baseUrl,
        credential:
          data.credential.operation === 'KEEP'
            ? currentProvider.credential
            : { configured: data.credential.operation === 'SET' },
        modelCallTimeoutMillis: String(data.modelCallTimeoutMillis),
        modelCallIdleTimeoutMillis: String(data.modelCallIdleTimeoutMillis),
        modelHttpRetryStatusCodes: data.modelHttpRetryStatusCodes !== undefined ? data.modelHttpRetryStatusCodes : currentProvider.modelHttpRetryStatusCodes,
      }
      currentModel = { ...currentModel, providerName: currentProvider.name }
      currentAgent = { ...currentAgent, defaultModelId: currentModel.id, variant: 'default' }
      return currentProvider
    })
    vi.mocked(agentService.updateModel).mockImplementation(async (_modelName, data) => {
      if (data.type === 'MODEL') {
        currentModel = {
          ...currentModel,
          name: data.name,
          providerName: data.providerName,
          modelId: data.modelId,
          description: data.description !== undefined ? data.description : currentModel.description,
          config: data.config,
        }
      }
      currentAgent = { ...currentAgent, defaultModelId: currentModel.id, variant: 'default' }
      return currentModel
    })
    vi.mocked(agentService.updateAgent).mockImplementation(async (_name, data) => {
      currentAgent = {
        ...currentAgent,
        ...data,
        description: data.description !== undefined ? data.description : currentAgent.description,
        systemPrompt: data.systemPrompt !== undefined ? data.systemPrompt : currentAgent.systemPrompt,
        name: currentAgent.name,
      }
      return currentAgent
    })
  })

  it('keeps Model and Model Group drafts independent while switching create tabs', async () => {
    const user = userEvent.setup()
    renderHarness()
    await ready()

    await user.click(screen.getByRole('button', { name: 'create-model' }))
    await user.type(screen.getByTestId('model-name'), 'model-a')
    await user.click(screen.getByRole('button', { name: 'switch-model-group' }))
    await user.type(screen.getByTestId('model-group-name'), 'group-a')
    await user.click(screen.getByRole('button', { name: 'switch-model' }))
    expect(screen.getByTestId('model-name')).toHaveValue('model-a')

    await user.click(screen.getByRole('button', { name: 'switch-model-group' }))
    expect(screen.getByTestId('model-group-name')).toHaveValue('group-a')
  })

  it('opens catalog resources by immutable names', async () => {
    const user = userEvent.setup()
    renderHarness()

    await waitFor(() => {
      expect(screen.getByTestId('ready')).toHaveTextContent('ready')
    })

    await user.click(screen.getByRole('button', { name: 'open-provider' }))
    await user.click(screen.getByRole('button', { name: 'submit' }))

    await waitFor(() => {
      expect(agentService.updateProvider).toHaveBeenCalledWith(
        'stub',
        expect.objectContaining({ expectedVersion: '0' }),
      )
    })

    await user.click(screen.getByRole('button', { name: 'open-model' }))
    expect(screen.getByTestId('model-provider')).toHaveValue('stub')
    await user.click(screen.getByRole('button', { name: 'submit' }))

    await waitFor(() => {
      expect(agentService.updateModel).toHaveBeenCalledWith(
        'acceptance-stub',
        expect.objectContaining({ expectedVersion: '0' }),
      )
    })

    await user.click(screen.getByRole('button', { name: 'open-agent' }))
    expect(screen.getByTestId('agent-model')).toHaveValue('32')
  })

  it('keeps unsaved Agent fields and the persisted model binding across query refreshes', async () => {
    const user = userEvent.setup()
    const { queryClient } = renderHarness()

    await waitFor(() => {
      expect(screen.getByTestId('ready')).toHaveTextContent('ready')
    })

    await user.click(screen.getByRole('button', { name: 'open-agent' }))
    await user.clear(screen.getByTestId('agent-description'))
    await user.type(screen.getByTestId('agent-description'), 'edited description')

    act(() => {
      queryClient.setQueryData(queryKeys.models.list, [{ ...currentModel, providerName: 'stub-v2', name: 'acceptance-stub-v2' }])
      queryClient.setQueryData(
        queryKeys.agents.list,
        [{ ...currentAgent, defaultModelId: currentModel.id, variant: 'default' }],
      )
    })

    await waitFor(() => {
      expect(screen.getByTestId('agent-model')).toHaveValue('32')
    })
    expect(screen.getByTestId('agent-description')).toHaveValue('edited description')
  })

  it('uses a late Agent model default without replacing the draft when that binding disappears', async () => {
    const user = userEvent.setup()
    const { queryClient } = renderHarness()
    await ready()
    act(() => { queryClient.setQueryData(queryKeys.models.list, []) })
    await user.click(screen.getByRole('button', { name: 'create-agent' }))
    await user.type(screen.getByTestId('agent-name'), 'draft-agent')
    expect(screen.getByTestId('agent-model')).toHaveValue('')

    act(() => { queryClient.setQueryData(queryKeys.models.list, [currentModel]) })
    await waitFor(() => expect(screen.getByTestId('agent-model')).toHaveValue(currentModel.id))
    await user.type(screen.getByTestId('agent-description'), 'unfinished draft')

    const replacement = { ...currentModel, id: '33', name: 'replacement' }
    act(() => { queryClient.setQueryData(queryKeys.models.list, [replacement]) })
    expect(screen.getByTestId('agent-model')).toHaveValue(currentModel.id)
    expect(screen.getByTestId('agent-description')).toHaveValue('unfinished draft')
    await user.click(screen.getByRole('button', { name: 'submit' }))
    expect(screen.getByTestId('field-error')).toHaveTextContent('请选择模型')
    expect(agentService.createAgent).not.toHaveBeenCalled()

    act(() => { queryClient.setQueryData(queryKeys.models.list, [replacement, currentModel]) })
    await user.click(screen.getByRole('button', { name: 'submit' }))
    expect(agentService.createAgent).toHaveBeenCalledWith(expect.objectContaining({
      name: 'draft-agent', defaultModelId: currentModel.id, description: 'unfinished draft',
    }))
  })

  it('closes the editor and invalidates dependent queries after successful create mutations', async () => {
    const user = userEvent.setup()
    const { queryClient } = renderHarness()
    await ready()

    const invalidateSpy = vi.spyOn(queryClient, 'invalidateQueries')

    await user.click(screen.getByRole('button', { name: 'create-provider' }))
    await user.type(screen.getByTestId('provider-name'), 'new-provider')
    await user.click(screen.getByRole('button', { name: 'submit' }))
    await waitFor(() => {
      expect(agentService.createProvider).toHaveBeenCalledWith(
        expect.objectContaining({ name: 'new-provider' }),
      )
      expect(screen.getByTestId('modal-open')).toHaveTextContent('closed')
    })
    expect(invalidateSpy).toHaveBeenCalledWith(
      expect.objectContaining({ queryKey: queryKeys.providers.list }),
    )

    await user.click(screen.getByRole('button', { name: 'create-model' }))
    await user.type(screen.getByTestId('model-name'), 'new-model')
    await user.type(screen.getByTestId('model-id'), 'new-wire-id')
    await user.click(screen.getByRole('button', { name: 'select-standard-cache' }))
    await user.click(screen.getByRole('button', { name: 'submit' }))
    await waitFor(() => {
      expect(agentService.createModel).toHaveBeenCalledWith(
        expect.objectContaining({ providerName: 'stub', name: 'new-model', modelId: 'new-wire-id' }),
      )
      expect(screen.getByTestId('modal-open')).toHaveTextContent('closed')
    })
    expect(invalidateSpy).toHaveBeenCalledWith(
      expect.objectContaining({ queryKey: queryKeys.models.list }),
    )

    await user.click(screen.getByRole('button', { name: 'create-agent' }))
    await user.type(screen.getByTestId('agent-name'), 'new-agent')
    await user.click(screen.getByRole('button', { name: 'submit' }))
    await waitFor(() => {
      expect(agentService.createAgent).toHaveBeenCalledWith(
        expect.objectContaining({ name: 'new-agent', driver: 'builtin', defaultModelId: currentModel.id }),
      )
      expect(screen.getByTestId('modal-open')).toHaveTextContent('closed')
    })
    expect(invalidateSpy).toHaveBeenCalledWith(
      expect.objectContaining({ queryKey: queryKeys.agents.list }),
    )
  })

  it('closes the editor and invalidates dependent queries after a successful agent update', async () => {
    const user = userEvent.setup()
    const { queryClient } = renderHarness()
    await ready()

    const invalidateSpy = vi.spyOn(queryClient, 'invalidateQueries')

    await user.click(screen.getByRole('button', { name: 'open-agent' }))
    await user.clear(screen.getByTestId('agent-description'))
    await user.type(screen.getByTestId('agent-description'), 'updated agent')
    await user.click(screen.getByRole('button', { name: 'submit' }))
    await waitFor(() => {
      expect(agentService.updateAgent).toHaveBeenCalledWith(
        '16',
        expect.objectContaining({ description: 'updated agent', defaultModelId: '32', expectedVersion: '0' }),
      )
      expect(screen.getByTestId('modal-open')).toHaveTextContent('closed')
    })
    expect(invalidateSpy).toHaveBeenCalledWith(
      expect.objectContaining({ queryKey: queryKeys.agents.list }),
    )
  })

  it('keeps newer validation and field feedback when a save of the previous draft fails', async () => {
    const user = userEvent.setup()
    const { queryClient } = renderHarness()
    await ready()

    let rejectUpdate!: (reason?: unknown) => void
    vi.mocked(agentService.updateProvider).mockImplementation(
      () => new Promise((_resolve, reject) => {
        rejectUpdate = reject
      }),
    )
    await user.click(screen.getByRole('button', { name: 'open-provider' }))
    await user.click(screen.getByRole('button', { name: 'submit' }))
    await waitFor(() => {
      expect(agentService.updateProvider).toHaveBeenCalled()
    })

    // API 请求尚未结束时，本地再次提交无效草稿，先形成字段错误。
    await user.clear(screen.getByTestId('provider-name'))
    await user.click(screen.getByRole('button', { name: 'submit' }))
    await waitFor(() => {
      expect(screen.getByTestId('form-error')).toHaveTextContent('请填写提供商名称')
    })
    expect(screen.getByTestId('field-error')).toHaveTextContent('请填写名称')

    act(() => {
      rejectUpdate(new ApiError('Conflict', 409, 'duplicate', undefined, undefined, 'provider name already exists: p'))
    })
    await waitFor(() => expect(queryClient.isMutating()).toBe(0))
    expect(screen.getByTestId('form-error')).toHaveTextContent('请填写提供商名称')
    expect(screen.getByTestId('field-error')).toHaveTextContent('请填写名称')
  })

  it('keeps the failure banner cleared once the user edits the draft', async () => {
    const user = userEvent.setup()
    const { queryClient } = renderHarness()
    await ready()

    vi.mocked(agentService.updateProvider).mockRejectedValue(
      new ApiError('Conflict', 409, 'duplicate', undefined, undefined, 'provider name already exists: p'),
    )
    await user.click(screen.getByRole('button', { name: 'open-provider' }))
    await user.click(screen.getByRole('button', { name: 'submit' }))
    await waitFor(() => {
      expect(screen.getByTestId('form-error')).toHaveTextContent('提供商名称已存在')
    })

    // 编辑草稿即清空校验状态：同一次失败不得在这一轮重渲染里重返横幅。
    await user.type(screen.getByTestId('provider-name'), '-renamed')
    await waitFor(() => {
      expect(screen.getByTestId('form-error')).toBeEmptyDOMElement()
    })

    // 与错误无关的重渲染（资源集合刷新）也不得使旧失败重现。
    act(() => {
      queryClient.setQueryData(queryKeys.models.list, [{ ...currentModel, description: 'refreshed' }])
    })
    await waitFor(() => {
      expect(screen.getByTestId('form-error')).toBeEmptyDOMElement()
    })
  })

  it('shows a network failure only until the resource editor closes', async () => {
    const user = userEvent.setup()
    renderHarness()
    await ready()

    vi.mocked(agentService.updateProvider).mockRejectedValue(
      new ApiError('Failed to fetch', undefined, 'network_error'),
    )
    await user.click(screen.getByRole('button', { name: 'open-provider' }))
    await user.click(screen.getByRole('button', { name: 'submit' }))
    await waitFor(() => {
      expect(screen.getByTestId('form-error')).toHaveTextContent('网络异常')
    })

    await user.click(screen.getByRole('button', { name: 'close-resource' }))
    expect(screen.getByTestId('modal-open')).toHaveTextContent('closed')
    expect(screen.getByTestId('form-error')).toBeEmptyDOMElement()
    await user.click(screen.getByRole('button', { name: 'open-provider' }))
    expect(screen.getByTestId('form-error')).toBeEmptyDOMElement()
  })

  it('ignores a late failure from the closed editor even after a different resource has failed', async () => {
    const user = userEvent.setup()
    const { queryClient } = renderHarness()
    await ready()

    let rejectUpdate!: (reason: unknown) => void
    vi.mocked(agentService.updateProvider).mockImplementationOnce(() => new Promise((_resolve, reject) => {
      rejectUpdate = reject
    }))
    await user.click(screen.getByRole('button', { name: 'open-provider' }))
    await user.click(screen.getByRole('button', { name: 'submit' }))
    await waitFor(() => expect(agentService.updateProvider).toHaveBeenCalled())

    await user.click(screen.getByRole('button', { name: 'close-resource' }))
    await user.click(screen.getByRole('button', { name: 'open-model' }))
    await user.type(screen.getByTestId('model-name'), '-new-draft')
    expect(screen.getByTestId('save-pending')).toHaveTextContent('idle')
    vi.mocked(agentService.updateModel).mockRejectedValueOnce('model write rejected')
    await user.click(screen.getByRole('button', { name: 'submit' }))
    await waitFor(() => expect(screen.getByTestId('form-error')).toHaveTextContent('保存失败，请检查表单后重试'))

    act(() => rejectUpdate(new ApiError('Failed to fetch', undefined, 'network_error')))
    await waitFor(() => expect(queryClient.isMutating()).toBe(0))
    expect(screen.getByTestId('form-error')).toHaveTextContent('保存失败，请检查表单后重试')
    expect(screen.getByTestId('model-name')).toHaveValue('acceptance-stub-new-draft')
  })

  it.each(['switch tab', 'edit draft'] as const)('keeps newer input on a late save success: %s', async (change) => {
    const user = userEvent.setup()
    const { queryClient } = renderHarness()
    await ready()
    const invalidate = vi.spyOn(queryClient, 'invalidateQueries')

    let resolveCreate!: (value: SingleModelDTO) => void
    vi.mocked(agentService.createModel).mockImplementationOnce(() => new Promise((resolve) => {
      resolveCreate = resolve
    }))
    await user.click(screen.getByRole('button', { name: 'create-model' }))
    if (change === 'switch tab') {
      await user.click(screen.getByRole('button', { name: 'switch-model-group' }))
      await user.type(screen.getByTestId('model-group-name'), 'group-draft')
      await user.click(screen.getByRole('button', { name: 'switch-model' }))
    }
    await user.type(screen.getByTestId('model-name'), 'pending-model')
    await user.type(screen.getByTestId('model-id'), 'pending-id')
    await user.click(screen.getByRole('button', { name: 'select-standard-cache' }))
    await user.click(screen.getByRole('button', { name: 'submit' }))
    await waitFor(() => expect(agentService.createModel).toHaveBeenCalled())

    if (change === 'switch tab') {
      await user.click(screen.getByRole('button', { name: 'switch-model-group' }))
    } else {
      await user.type(screen.getByTestId('model-name'), '-new-edit')
    }

    act(() => resolveCreate(currentModel))
    await waitFor(() => expect(queryClient.isMutating()).toBe(0))
    expect(invalidate).toHaveBeenCalledWith({ queryKey: queryKeys.models.list })
    expect(screen.getByTestId('modal-open')).toHaveTextContent('open')
    if (change === 'switch tab') {
      expect(screen.getByTestId('model-group-name')).toHaveValue('group-draft')
    } else {
      expect(screen.getByTestId('model-name')).toHaveValue('pending-model-new-edit')
    }
  })

  it('maps a rejected string to the generic form error', async () => {
    const user = userEvent.setup()
    renderHarness()
    await ready()

    vi.mocked(agentService.updateModel).mockRejectedValue('backend rejected')
    await user.click(screen.getByRole('button', { name: 'open-model' }))
    await user.click(screen.getByRole('button', { name: 'submit' }))
    await waitFor(() => {
      expect(screen.getByTestId('form-error')).toHaveTextContent('保存失败，请检查表单后重试')
    })
  })

  it('confirms provider/model deletes and Agent archive with identity/version', async () => {
    const user = userEvent.setup()
    renderHarness()
    await ready()

    await user.click(screen.getByRole('button', { name: 'delete-provider' }))
    await user.click(screen.getByRole('button', { name: 'confirm-delete' }))
    await waitFor(() => {
      expect(agentService.deleteProvider).toHaveBeenCalledWith('stub', '0')
      expect(screen.queryByTestId('delete-confirm-open')).not.toBeInTheDocument()
    })

    await user.click(screen.getByRole('button', { name: 'delete-model' }))
    await user.click(screen.getByRole('button', { name: 'confirm-delete' }))
    await waitFor(() => {
      expect(agentService.deleteModel).toHaveBeenCalledWith('acceptance-stub', '0')
      expect(screen.queryByTestId('delete-confirm-open')).not.toBeInTheDocument()
    })

    await user.click(screen.getByRole('button', { name: 'delete-agent' }))
    await user.click(screen.getByRole('button', { name: 'confirm-delete' }))
    await waitFor(() => {
      expect(agentService.deleteAgent).toHaveBeenCalledWith('default-assistant', '0')
      expect(screen.queryByTestId('delete-confirm-open')).not.toBeInTheDocument()
    })
  })

  it('closes the delete confirm modal without invoking any mutation', async () => {
    const user = userEvent.setup()
    renderHarness()
    await ready()

    await user.click(screen.getByRole('button', { name: 'delete-provider' }))
    expect(screen.getByTestId('delete-confirm-open')).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'close-delete' }))
    expect(screen.queryByTestId('delete-confirm-open')).not.toBeInTheDocument()
    expect(agentService.deleteProvider).not.toHaveBeenCalled()
    expect(agentService.deleteModel).not.toHaveBeenCalled()
    expect(agentService.deleteAgent).not.toHaveBeenCalled()
  })

  // 删除失败必须留在发起它的确认弹窗里：弹窗关闭前用户只看得到弹窗内容。
  it('shows the server reference conflict inside delete confirmation and clears it on close', async () => {
    const user = userEvent.setup()
    vi.mocked(agentService.deleteAgent).mockRejectedValueOnce(new ApiError('Conflict', 409, 'in_use', undefined, undefined, 'Agent is referenced by another Agent as a subagent'))

    renderHarness()
    await ready()

    await user.click(screen.getByRole('button', { name: 'delete-agent' }))
    expect(screen.getByTestId('delete-confirm-error')).toHaveTextContent('')
    await user.click(screen.getByRole('button', { name: 'confirm-delete' }))

    await waitFor(() => {
      expect(screen.getByTestId('delete-confirm-error')).toHaveTextContent('Agent is referenced by another Agent as a subagent')
    })
    expect(screen.getByTestId('delete-confirm-open')).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: 'close-delete' }))
    expect(screen.queryByTestId('delete-confirm-open')).not.toBeInTheDocument()
    expect(screen.getByTestId('delete-confirm-error')).toHaveTextContent('')
  })

  async function renderProviderModal() {
    setLocale('zh-CN')
    const user = userEvent.setup()
    const queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
    })

    function ProviderModalHarness() {
      const controller = useAiConsoleResourceController({
        providers: true,
        models: true,
        agents: true,
        tools: true,
        environments: true,
      })
      const loaded = !controller.queries.providers.isLoading
      return (
        <div>
          <div data-testid="modal-harness-ready">{loaded ? 'ready' : 'loading'}</div>
          <button type="button" onClick={() => controller.editorActions.createProvider()}>
            open-create-provider
          </button>
          <button type="button" onClick={() => controller.editorActions.editProvider('stub')}>
            open-edit-provider
          </button>
          <ResourceEditorModal {...controller.resourceEditorModal} />
        </div>
      )
    }

    render(
      <QueryClientProvider client={queryClient}>
        <ProviderModalHarness />
      </QueryClientProvider>,
    )
    await waitFor(() => expect(screen.getByTestId('modal-harness-ready')).toHaveTextContent('ready'))

    return user
  }

  it('freezes the edited provider until the update closes the dialog', async () => {
    const user = await renderProviderModal()
    let finish!: (result: ProviderDTO) => void
    vi.mocked(agentService.updateProvider).mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    await user.click(screen.getByRole('button', { name: 'open-edit-provider' }))
    const input = screen.getByRole('textbox', { name: '基础 URL' })
    const save = screen.getByRole('button', { name: '保存修改' })
    await user.type(input, '/new')
    await user.click(save)
    await waitFor(() => expect(save).toBeDisabled())
    await user.type(input, '/late')
    await user.click(save)
    expect(input).toHaveValue('http://stub.local/v1/new')
    expect(agentService.updateProvider).toHaveBeenCalledOnce()
    await act(async () => finish({ ...provider(), version: '1', baseUrl: 'http://stub.local/v1/new' }))
    await waitFor(() => expect(save).not.toBeInTheDocument())
  })

  it('shows invalid provider baseUrl under the baseUrl field without sending create or update requests', async () => {
    const user = await renderProviderModal()
    const expectedError = '请输入 http 或 https 地址，不要包含用户名、密码、查询参数或片段'
    await user.click(screen.getByRole('button', { name: 'open-create-provider' }))
    await user.type(screen.getByRole('textbox', { name: '名称' }), 'bad-provider')
    const baseUrlInput = screen.getByRole('textbox', { name: '基础 URL' })
    for (const invalidUrl of ['api.openai.com/v1', 'not a url', 'https://user:pw@host/v1']) {
      await user.clear(baseUrlInput)
      await user.type(baseUrlInput, invalidUrl)
      await user.click(screen.getByRole('button', { name: '创建' }))
      expect(baseUrlInput).toHaveAttribute('aria-invalid', 'true')
      const errorId = baseUrlInput.getAttribute('aria-describedby')
      expect(errorId).toBeTruthy()
      expect(document.getElementById(errorId!)).toHaveTextContent(expectedError)
    }
    expect(agentService.createProvider).not.toHaveBeenCalled()

    await user.click(screen.getByRole('button', { name: '取消' }))
    const discard = screen.queryByRole('button', { name: /放弃/ })
    if (discard) {
      await user.click(discard)
    }
    await user.click(screen.getByRole('button', { name: 'open-edit-provider' }))
    const editBaseUrlInput = screen.getByRole('textbox', { name: '基础 URL' })
    await user.clear(editBaseUrlInput)
    await user.type(editBaseUrlInput, 'https://user:pw@host/v1')
    await user.click(screen.getByRole('button', { name: '保存修改' }))
    expect(editBaseUrlInput).toHaveAttribute('aria-invalid', 'true')
    const editErrorId = editBaseUrlInput.getAttribute('aria-describedby')
    expect(editErrorId).toBeTruthy()
    expect(document.getElementById(editErrorId!)).toHaveTextContent(expectedError)
    expect(agentService.updateProvider).not.toHaveBeenCalled()
  })
})

/** 直接驱动控制器回调，包含真实弹窗在保存中禁止的重提、编辑和页签切换。 */
function ResourceControllerHarness() {
  const controller = useAiConsoleResourceController({
    providers: true,
    models: true,
    agents: true,
    tools: true,
    environments: true,
  })
  const modal = controller.resourceEditorModal.modal
  const ready = !controller.queries.providers.isLoading && !controller.queries.models.isLoading && !controller.queries.agents.isLoading
  const editor = controller.resourceEditorModal
  const errorField = Object.entries(editor.fieldErrors)[0]?.[1] ?? ''
  const formError = editor.formError
    ? editor.formError
    : errorField
      ? `⟦${errorField}⟧`
      : ''

  return (
    <div>
      <div data-testid="ready">{ready ? 'ready' : 'loading'}</div>
      <div data-testid="modal-open">{modal ? 'open' : 'closed'}</div>
      <div data-testid="save-pending">{editor.pending ? 'pending' : 'idle'}</div>
      <div data-testid="form-error">{formError}</div>
      <div data-testid="field-error">{errorField}</div>
      <button type="button" onClick={() => editor.onClose()}>
        close-resource
      </button>
      <button type="button" onClick={() => controller.editorActions.createProvider()}>
        create-provider
      </button>
      <button type="button" onClick={() => controller.editorActions.editProvider('stub')}>
        open-provider
      </button>
      <button type="button" onClick={() => controller.editorActions.createModel()}>
        create-model
      </button>
      <button type="button" onClick={() => controller.editorActions.editModel('acceptance-stub')}>
        open-model
      </button>
      <button type="button" onClick={() => controller.editorActions.createAgent()}>
        create-agent
      </button>
      <button type="button" onClick={() => controller.editorActions.editAgent('16')}>
        open-agent
      </button>
      <form onSubmit={editor.onSubmit}>
        <button type="submit">submit</button>
      </form>

      {modal?.kind === 'provider' && (
        <input
          data-testid="provider-name"
          value={editor.providerDraft.name}
          onChange={(event) =>
            editor.onProviderDraftChange({
              ...editor.providerDraft,
              name: event.target.value,
            })
          }
        />
      )}

      {modal?.kind === 'model' && (
        <>
          {modal.mode === 'create' ? (
            <>
              <button type="button" onClick={() => editor.onModelCreateKindChange('GROUP')}>
                switch-model-group
              </button>
              <button type="button" onClick={() => editor.onModelCreateKindChange('MODEL')}>
                switch-model
              </button>
            </>
          ) : null}
          {modal.resourceKind === 'MODEL' ? (
            <>
              <input data-testid="model-provider" value={editor.modelDraft.providerName} readOnly />
              <input
                data-testid="model-name"
                value={editor.modelDraft.name}
                onChange={(event) =>
                  editor.onModelDraftChange({
                    ...editor.modelDraft,
                    name: event.target.value,
                  })
                }
              />
              <input
                data-testid="model-id"
                value={editor.modelDraft.modelId}
                onChange={(event) =>
                  editor.onModelDraftChange({
                    ...editor.modelDraft,
                    modelId: event.target.value,
                  })
                }
              />
              <button type="button" onClick={() => editor.onModelDraftChange({
                ...editor.modelDraft,
                variants: editor.modelDraft.variants.map((variant) => ({ ...variant, promptCacheRetention: 'SHORT' })),
              })}>
                select-standard-cache
              </button>
            </>
          ) : (
            <input
              data-testid="model-group-name"
              value={editor.modelGroupDraft.name}
              onChange={(event) =>
                editor.onModelGroupDraftChange({
                  ...editor.modelGroupDraft,
                  name: event.target.value,
                })
              }
            />
          )}
        </>
      )}

      {modal?.kind === 'agent' && (
        <>
          <input data-testid="agent-model" value={editor.agentDraft.defaultModelId} readOnly />
          <input
            data-testid="agent-name"
            value={editor.agentDraft.name}
            onChange={(event) =>
              editor.onAgentDraftChange({
                ...editor.agentDraft,
                name: event.target.value,
              })
            }
          />
          <input
            data-testid="agent-description"
            value={editor.agentDraft.description}
            onChange={(event) =>
              editor.onAgentDraftChange({
                ...editor.agentDraft,
                description: event.target.value,
              })
            }
          />
        </>
      )}

      {controller.deleteConfirmModal.modal && (
        <div data-testid="delete-confirm-open">open</div>
      )}
      <div data-testid="delete-confirm-error">{controller.deleteConfirmModal.modal?.error ?? ''}</div>
      <button type="button" onClick={() => controller.deleteResource.provider('stub', '0')}>
        delete-provider
      </button>
      <button type="button" onClick={() => controller.deleteResource.model('acceptance-stub', '0')}>
        delete-model
      </button>
      <button type="button" onClick={() => controller.deleteResource.agent('default-assistant', '0')}>
        delete-agent
      </button>
      <button type="button" onClick={() => controller.deleteConfirmModal.modal?.onConfirm()}>
        confirm-delete
      </button>
      <button type="button" onClick={() => controller.deleteConfirmModal.onClose()}>
        close-delete
      </button>
    </div>
  )
}

async function ready() {
  await waitFor(() => {
    expect(screen.getByTestId('ready')).toHaveTextContent('ready')
  })
}

function renderHarness() {
  const queryClient = new QueryClient({
    defaultOptions: {
      queries: { retry: false },
      mutations: { retry: false },
    },
  })
  const rendered = render(
    <QueryClientProvider client={queryClient}>
      <ResourceControllerHarness />
    </QueryClientProvider>,
  )
  return {
    queryClient,
    ...rendered,
  }
}

function provider(): ProviderDTO {
  return {
    id: '64',
    name: 'stub',
    description: 'Local deterministic provider',
    providerType: 'openai',
    baseUrl: 'http://stub.local/v1',
    credential: { configured: true },
    modelCallTimeoutMillis: '1800000',
    modelCallIdleTimeoutMillis: '120000',
    version: '0',
    createdAt: 1781920800,
    updatedAt: 1781920800,
    modelHttpRetryStatusCodes: null,
  }
}

function model(): SingleModelDTO {
  return {
    id: '32',
    providerName: 'stub',
    type: 'MODEL',
    name: 'acceptance-stub',
    modelId: 'acceptance-wire-id',
    description: 'Acceptance model',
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
    version: '0',
    createdAt: 1781920800,
    updatedAt: 1781920800,
  }
}

function agent(): AgentDTO {
  return {
    id: '16',
    name: 'default-assistant', description: 'Cloud agent', driver: 'builtin',
    systemPrompt: 'You are helpful', defaultModelId: '32',
    variant: 'default', tools: [], skillIds: [], useProjectSkills: false, allowDelegation: false, subagentIds: [], runtime: null, model: null,
    effort: null, nativeAgent: null, launchArgs: [], sharedSpaceCount: 0,
    version: '0',
    createdAt: 1781920800,
    updatedAt: 1781920800,
  }
}
