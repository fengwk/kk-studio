import { useState } from 'react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { AgentForm } from '@/features/catalog/AiAgentResourceForm'
import { emptyAgentDraft, toAgentDraft } from '@/features/catalog/ai-agent-draft-codec'
import { listLocalRuntimes, type LocalRuntime } from '@/features/environment/local-resources'
import type { AgentDraft } from '@/features/catalog/ai-console-types'
import type { EnvironmentDTO, ModelDTO, ToolCatalogEntryDTO } from '@/shared/api/generated/contracts'
import { setLocale } from '@/shared/i18n'
import { testDaemonConfig, testEnvironment } from '@/test-support/environment-test-fixtures'

vi.mock('@/features/environment/local-resources', async (importOriginal) => ({
  ...await importOriginal<typeof import('@/features/environment/local-resources')>(),
  listLocalRuntimes: vi.fn(async () => [
    { runtime: 'claude', version: '1.2.3', installed: true, supported: true, nativeAgent: true, probeFailed: false },
    { runtime: 'codex', version: '0.9.0', installed: true, supported: true, nativeAgent: false, probeFailed: false },
    { runtime: 'pi', version: '0.4.0', installed: true, supported: true, nativeAgent: false, probeFailed: false },
    { runtime: 'codebuddy', version: '1.0.0', installed: true, supported: true, nativeAgent: false, probeFailed: false },
    { runtime: 'opencode', version: '', installed: false, supported: true, nativeAgent: false, probeFailed: false },
    { runtime: 'qoder', version: '2.0.0', installed: true, supported: false, nativeAgent: false, probeFailed: false },
  ]),
}))

const installedRuntimes: LocalRuntime[] = [
  { runtime: 'claude', version: '1.2.3', installed: true, supported: true, nativeAgent: true, probeFailed: false },
  { runtime: 'codex', version: '0.9.0', installed: true, supported: true, nativeAgent: false, probeFailed: false },
  { runtime: 'pi', version: '0.4.0', installed: true, supported: true, nativeAgent: false, probeFailed: false },
  { runtime: 'codebuddy', version: '1.0.0', installed: true, supported: true, nativeAgent: false, probeFailed: false },
]

beforeEach(() => {
  vi.mocked(listLocalRuntimes).mockReset().mockResolvedValue([
    ...installedRuntimes,
    { runtime: 'opencode', version: '', installed: false, supported: true, nativeAgent: false, probeFailed: false },
    { runtime: 'qoder', version: '2.0.0', installed: true, supported: false, nativeAgent: false, probeFailed: false },
  ])
})

const environment: EnvironmentDTO = testEnvironment({ id: '256', name: 'Build host' })
const secondEnvironment: EnvironmentDTO = testEnvironment({ id: '257', name: 'Second host' })
const offlineEnvironment: EnvironmentDTO = testEnvironment({ id: '258', name: 'Offline host', status: 'OFFLINE' })

const modelId = '1'
const agentId = '2'

function model(): ModelDTO {
  return {
    id: modelId, providerName: 'provider', type: 'MODEL', name: 'model-name', modelId: 'wire-model', description: null,
    config: {
      limit: { context: 1000, output: 100 },
      abilities: { tools: true, reasoning: false, midConversationSystemMessages: false, messageLevelEffort: false, inputModalities: ['TEXT'] },
      pricing: { base: { input: '0', output: '0', cacheRead: '0', cacheWrite: '0', cacheWriteByTtl: {}, reasoning: null }, rules: [], changes: [] },
      defaultVariant: 'standard', variants: [{ id: 'standard', promptCacheRetention: 'NONE' }],
    },
    version: '1', createdAt: 0, updatedAt: 0,
  }
}

const agent = {
  id: agentId, name: 'helper', description: null, driver: 'builtin', systemPrompt: null,
  defaultModelId: null, variant: null, tools: [], cliPermissions: ['READ'], subagentIds: [], runtime: null,
  model: null, effort: null, nativeAgent: null, launchArgs: [],
  sharedSpaceCount: 0, version: '1', createdAt: 0, updatedAt: 0,
}

const tool: ToolCatalogEntryDTO = {
  name: 'read', description: 'Read files',
}

function Harness({ initial = emptyAgentDraft(model()), environments = [environment], mode = 'create', onDraft }: { initial?: AgentDraft; onDraft?: (draft: AgentDraft) => void; environments?: EnvironmentDTO[]; mode?: 'create' | 'edit' }) {
  const [draft, setDraft] = useState(initial)
  const [queryClient] = useState(() => new QueryClient({ defaultOptions: { queries: { retry: false } } }))
  return <QueryClientProvider client={queryClient}><AgentForm draft={draft} mode={mode} parentId={mode === 'edit' ? agentId : undefined} models={[model()]} agents={[agent]} environments={environments} toolCatalog={[tool]}
    onChange={next => { setDraft(next); onDraft?.(next) }} /></QueryClientProvider>
}

describe('AgentForm flat catalog contract', () => {
  it('switches between built-in and local controls without adding an MCP picker for a configured environment', async () => {
    const user = userEvent.setup()
    const mcpEnvironment = {
      ...environment,
      daemonConfig: testDaemonConfig({ mcpServers: {
        docs: { type: 'http', url: 'https://mcp.example.com/mcp', enabled: true, includeTools: [], excludeTools: [] },
      } }),
    }
    render(<Harness environments={[mcpEnvironment]} />)
    expect(screen.getByRole('group', { name: '工具' })).toBeInTheDocument()
    expect(screen.queryByText(/MCP/i)).not.toBeInTheDocument()
    expect(screen.queryByRole('textbox', { name: '运行时模型' })).not.toBeInTheDocument()
    expect(screen.queryByRole('textbox', { name: '启动参数' })).not.toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: '驱动' }))
    await user.click(screen.getByRole('option', { name: '本地运行时' }))
    expect(screen.getByRole('button', { name: '环境' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '运行时' })).toBeDisabled()
    await user.click(screen.getByRole('button', { name: '环境' }))
    await user.click(screen.getByRole('option', { name: 'Build host' }))
    await waitFor(() => expect(screen.getByRole('button', { name: '运行时' })).toBeEnabled())
    await user.click(screen.getByRole('button', { name: '运行时' }))
    await user.click(screen.getByRole('option', { name: /^codex/ }))
    fireEvent.change(screen.getByRole('textbox', { name: '运行时模型' }), { target: { value: 'runtime-model' } })
    fireEvent.change(screen.getByRole('textbox', { name: '启动参数' }), { target: { value: '--safe\n--quiet' } })
    expect(screen.getByRole('button', { name: '驱动' })).toHaveTextContent('本地运行时')
    expect(screen.getByRole('button', { name: '运行时' })).toHaveTextContent('codex')
    expect(screen.getByRole('textbox', { name: '运行时模型' })).toHaveValue('runtime-model')
    expect(screen.getByRole('textbox', { name: '启动参数' })).toHaveValue('--safe\n--quiet')
    expect(screen.queryByRole('button', { name: '默认模型' })).not.toBeInTheDocument()
    expect(screen.queryByRole('group', { name: '工具' })).not.toBeInTheDocument()
    expect(screen.queryByText(/MCP/i)).not.toBeInTheDocument()
    expect(screen.queryByLabelText('系统提示词')).not.toBeInTheDocument()
    expect(screen.queryByLabelText('原生 Agent')).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '运行时' }))
    await user.click(screen.getByRole('option', { name: /^claude/ }))
    expect(screen.getByLabelText('原生 Agent')).toBeInTheDocument()
    await user.type(screen.getByLabelText('原生 Agent'), 'helper')
    await user.click(screen.getByRole('button', { name: '运行时' }))
    await user.click(screen.getByRole('option', { name: /^pi/ }))
    expect(screen.queryByLabelText('原生 Agent')).not.toBeInTheDocument()
    expect(screen.queryByLabelText('启动参数')).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '运行时' }))
    await user.click(screen.getByRole('option', { name: /^claude/ }))
    expect(screen.getByLabelText('原生 Agent')).toHaveValue('')
    expect(screen.getByLabelText('启动参数')).toHaveValue('')
  })

  it('keeps independent CLI permissions across drivers and locales', async () => {
    const user = userEvent.setup()
    const onDraft = vi.fn<(draft: AgentDraft) => void>()
    render(<Harness onDraft={onDraft} />)
    const group = screen.getByRole('group', { name: 'CLI 权限' })
    const boxes = group.querySelectorAll('input:checked')
    expect(boxes).toHaveLength(1)
    await user.click(screen.getByRole('checkbox', { name: '读取' }))
    expect(onDraft.mock.lastCall![0].cliPermissions).toEqual([])
    await user.click(screen.getByRole('checkbox', { name: '删除' }))
    await user.click(screen.getByRole('checkbox', { name: '协作' }))
    expect(onDraft.mock.lastCall![0].cliPermissions).toEqual(['DELETE', 'COLLABORATE'])
    await user.click(screen.getByRole('button', { name: '驱动' }))
    await user.click(screen.getByRole('option', { name: '本地运行时' }))
    expect(screen.getByRole('checkbox', { name: '删除' })).toBeChecked()

    act(() => setLocale('en-US'))
    try {
      expect(screen.getByRole('checkbox', { name: 'Collaborate' })).toBeChecked()
      expect(screen.getByRole('checkbox', { name: 'Read' })).not.toBeChecked()
    } finally {
      act(() => setLocale('zh-CN'))
    }
  })

  it('reads the edited Local Agent permissions without adding READ', () => {
    render(<Harness mode="edit" initial={toAgentDraft({
      ...agent,
      driver: 'local',
      environmentId: environment.id,
      runtime: 'claude',
      cliPermissions: ['SHARE'],
    })} />)
    expect(screen.getByRole('checkbox', { name: '共享' })).toBeChecked()
    expect(screen.getByRole('checkbox', { name: '读取' })).not.toBeChecked()
  })

  it('renders Environment before Runtime and preserves an offline binding without alternative runtime choices', async () => {
    render(<Harness
      environments={[environment, offlineEnvironment]}
      initial={{ ...emptyAgentDraft(), name: 'offline-agent', driver: 'local', environmentId: offlineEnvironment.id, runtime: 'claude', model: 'offline-model', effort: 'high', cliPermissions: ['COLLABORATE'] }}
    />)
    const environmentButton = screen.getByRole('button', { name: '环境' })
    const runtimeButton = screen.getByRole('button', { name: '运行时' })
    expect(environmentButton.compareDocumentPosition(runtimeButton) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
    expect(environmentButton).toHaveTextContent('Offline host · 离线')
    expect(runtimeButton).toHaveTextContent('claude')
    expect(runtimeButton).toBeDisabled()
    expect(screen.getByRole('textbox', { name: '运行时模型' })).toHaveValue('offline-model')
    expect(screen.getByRole('textbox', { name: '推理强度' })).toHaveValue('high')
    expect(listLocalRuntimes).not.toHaveBeenCalled()
    expect(screen.queryByRole('option', { name: /codex/ })).not.toBeInTheDocument()
    expect(screen.getByRole('checkbox', { name: '协作' })).toBeChecked()
  })

  it('shows only supported installed runtimes after probing and keeps an unavailable current selection visible', async () => {
    const user = userEvent.setup()
    let resolveProbe!: (runtimes: LocalRuntime[]) => void
    vi.mocked(listLocalRuntimes).mockReturnValue(new Promise((resolve) => { resolveProbe = resolve }))
    render(<Harness
      environments={[environment, secondEnvironment]}
      initial={{ ...emptyAgentDraft(), name: 'online-agent', driver: 'local', environmentId: environment.id, runtime: 'opencode', cliPermissions: ['COLLABORATE'] }}
    />)
    const runtimeButton = screen.getByRole('button', { name: '运行时' })
    expect(runtimeButton).toBeDisabled()
    expect(runtimeButton).toHaveTextContent('opencode')
    expect(screen.queryByRole('option', { name: /^codex/ })).not.toBeInTheDocument()
    expect(await screen.findByText('正在加载资源')).toBeInTheDocument()

    resolveProbe([
      ...installedRuntimes,
      { runtime: 'opencode', version: '2.1.0', installed: false, supported: true, nativeAgent: false, probeFailed: false },
      { runtime: 'qoder', version: '2.0.0', installed: true, supported: false, nativeAgent: false, probeFailed: false },
    ])
    await waitFor(() => expect(runtimeButton).toBeEnabled())
    await user.click(runtimeButton)
    expect(screen.getByRole('option', { name: 'claude · 1.2.3' })).toBeEnabled()
    expect(screen.getByRole('option', { name: 'codex · 0.9.0' })).toBeEnabled()
    expect(screen.getByRole('option', { name: 'opencode · 不可用' })).toBeDisabled()
    expect(screen.queryByRole('option', { name: /qoder/ })).not.toBeInTheDocument()
    await user.keyboard('{Escape}')
  })

  it('labels runtimes whose detection failed instead of reporting them as not installed', async () => {
    const user = userEvent.setup()
    vi.mocked(listLocalRuntimes).mockResolvedValue([
      ...installedRuntimes,
      { runtime: 'opencode', version: '', installed: false, supported: false, nativeAgent: false, probeFailed: true },
    ])
    render(<Harness
      initial={{ ...emptyAgentDraft(), name: 'probe-failed-agent', driver: 'local', environmentId: environment.id, runtime: 'opencode' }}
    />)
    const runtimeButton = screen.getByRole('button', { name: '运行时' })
    await waitFor(() => expect(runtimeButton).toBeEnabled())
    expect(screen.getByText('检测失败')).toBeInTheDocument()
    await user.click(runtimeButton)
    expect(screen.getByRole('option', { name: 'opencode · 检测失败' })).toBeDisabled()
    expect(screen.queryByText('此环境没有已安装且受支持的运行时。')).toBeNull()
    await user.keyboard('{Escape}')
  })

  it('does not offer static runtime IDs while the probe fails and allows retry', async () => {
    const user = userEvent.setup()
    vi.mocked(listLocalRuntimes).mockRejectedValueOnce(new Error('probe failed'))
    render(<Harness
      initial={{ ...emptyAgentDraft(), name: 'probe-error', driver: 'local', environmentId: environment.id, runtime: 'claude', model: 'm', effort: 'e', nativeAgent: 'n', launchArgs: ['--x'] }}
    />)
    const runtimeButton = screen.getByRole('button', { name: '运行时' })
    await waitFor(() => expect(screen.getByRole('alert')).toHaveTextContent('运行时加载失败'))
    expect(runtimeButton).toBeDisabled()
    expect(runtimeButton).toHaveTextContent('claude')
    expect(screen.queryByRole('option', { name: /^codex/ })).not.toBeInTheDocument()
    expect(screen.getByRole('textbox', { name: '运行时模型' })).toHaveValue('m')
    expect(screen.getByRole('textbox', { name: '推理强度' })).toHaveValue('e')

    await user.click(screen.getByRole('button', { name: '重试' }))
    await waitFor(() => expect(runtimeButton).toBeEnabled())
    await user.click(runtimeButton)
    expect(screen.getByRole('option', { name: 'claude · 1.2.3' })).toBeEnabled()
    expect(screen.queryByRole('option', { name: /opencode|qoder/ })).not.toBeInTheDocument()
  })

  it('requires confirmation before rebinding and clears runtime, model, effort, native agent, and launch arguments while keeping CLI permissions', async () => {
    const user = userEvent.setup()
    render(<Harness
      mode="edit"
      environments={[environment, secondEnvironment]}
      initial={{
        ...emptyAgentDraft(), name: 'existing', driver: 'local', environmentId: environment.id,
        runtime: 'claude', model: 'sonnet', effort: 'high', nativeAgent: 'helper', launchArgs: ['--safe'], cliPermissions: ['COLLABORATE'],
      }}
    />)
    await waitFor(() => expect(screen.getByRole('button', { name: '运行时' })).toBeEnabled())

    await user.click(screen.getByRole('button', { name: '环境' }))
    await user.click(screen.getByRole('option', { name: 'Second host' }))
    expect(screen.getByRole('alertdialog', { name: '更改绑定的环境？' })).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '取消' }))
    expect(screen.getByRole('button', { name: '环境' })).toHaveTextContent('Build host')
    expect(screen.getByRole('button', { name: '运行时' })).toHaveTextContent('claude')
    expect(screen.getByRole('textbox', { name: '运行时模型' })).toHaveValue('sonnet')
    expect(screen.getByLabelText('原生 Agent')).toHaveValue('helper')

    await user.click(screen.getByRole('button', { name: '环境' }))
    await user.click(screen.getByRole('option', { name: 'Second host' }))
    await user.click(screen.getByRole('button', { name: '更改环境' }))
    expect(screen.getByRole('button', { name: '环境' })).toHaveTextContent('Second host')
    await waitFor(() => expect(listLocalRuntimes).toHaveBeenCalledWith(secondEnvironment.id, expect.any(AbortSignal)))
    await waitFor(() => expect(screen.getByRole('button', { name: '运行时' })).toBeEnabled())
    expect(screen.getByRole('button', { name: '运行时' })).toHaveAttribute('data-value', '')
    expect(screen.getByRole('textbox', { name: '运行时模型' })).toHaveValue('')
    expect(screen.getByRole('textbox', { name: '推理强度' })).toHaveValue('')
    expect(screen.queryByLabelText('原生 Agent')).not.toBeInTheDocument()
    expect(screen.queryByLabelText('启动参数')).not.toBeInTheDocument()
    expect(screen.getByRole('checkbox', { name: '协作' })).toBeChecked()
  })

  it('clears runtime-specific fields on runtime change without changing permissions', async () => {
    const user = userEvent.setup()
    render(<Harness
      environments={[environment]}
      initial={{
        ...emptyAgentDraft(), name: 'runtime-change', driver: 'local', environmentId: environment.id,
        runtime: 'claude', model: 'sonnet', effort: 'high', nativeAgent: 'helper', launchArgs: ['--safe'], cliPermissions: ['COLLABORATE'],
      }}
    />)
    await waitFor(() => expect(screen.getByRole('button', { name: '运行时' })).toBeEnabled())

    await user.click(screen.getByRole('button', { name: '运行时' }))
    await user.click(screen.getByRole('option', { name: /^codex/ }))
    expect(screen.getByRole('button', { name: '运行时' })).toHaveTextContent('codex')
    expect(screen.getByRole('textbox', { name: '运行时模型' })).toHaveValue('')
    expect(screen.getByRole('textbox', { name: '推理强度' })).toHaveValue('')
    expect(screen.queryByLabelText('原生 Agent')).not.toBeInTheDocument()
    expect(screen.getByLabelText('启动参数')).toHaveValue('')
    expect(screen.getByRole('checkbox', { name: '协作' })).toBeChecked()

    await user.click(screen.getByRole('button', { name: '运行时' }))
    await user.click(screen.getByRole('option', { name: /^codebuddy/ }))
    expect(screen.queryByRole('alertdialog')).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: '运行时' })).toHaveTextContent('codebuddy')
    expect(screen.getByRole('checkbox', { name: '协作' })).toBeChecked()
  })

  it('clears nonportable fields immediately when changing environment during creation', async () => {
    const user = userEvent.setup()
    render(<Harness
      environments={[environment, secondEnvironment]}
      initial={{
        ...emptyAgentDraft(), name: 'new-agent', driver: 'local', environmentId: environment.id,
        runtime: 'claude', model: 'sonnet', effort: 'high', nativeAgent: 'helper', launchArgs: ['--safe'], cliPermissions: ['COLLABORATE'],
      }}
    />)
    await waitFor(() => expect(screen.getByRole('button', { name: '运行时' })).toBeEnabled())
    await user.click(screen.getByRole('button', { name: '环境' }))
    await user.click(screen.getByRole('option', { name: 'Second host' }))
    expect(screen.queryByRole('alertdialog')).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: '环境' })).toHaveTextContent('Second host')
    expect(screen.getByRole('textbox', { name: '运行时模型' })).toHaveValue('')
    expect(screen.getByRole('textbox', { name: '推理强度' })).toHaveValue('')
    expect(screen.getByRole('button', { name: '运行时' })).toHaveAttribute('data-value', '')
    expect(screen.queryByLabelText('原生 Agent')).not.toBeInTheDocument()
    expect(screen.queryByLabelText('启动参数')).not.toBeInTheDocument()
    expect(screen.getByRole('checkbox', { name: '协作' })).toBeChecked()
  })

  it.each(['create', 'edit'] as const)('checks self selection and missing model identity in %s', (mode) => {
    render(<Harness mode={mode} initial={{ ...emptyAgentDraft(model()), defaultModelId: '99' }} />)
    const selector = screen.getByLabelText('默认模型')
    expect(selector).toHaveAttribute('data-value', '99')
    const parent = screen.getByRole('checkbox', { name: /helper/ })
    if (mode === 'edit') {
      expect(parent).toBeDisabled()
      expect(parent).toHaveAccessibleDescription(/不能选择自己/)
      expect(selector).toHaveAccessibleDescription(/不可用；保存其他字段时仍保留原始身份/)
    } else {
      expect(parent).toBeEnabled()
      expect(screen.queryByText(/不可用；保存其他字段时仍保留原始身份/)).not.toBeInTheDocument()
    }
  })

  it.each(['create', 'edit'] as const)('requires a stable default Model and edits the override in %s', async (mode) => {
    const user = userEvent.setup()
    render(<Harness mode={mode} />)
    const selector = screen.getByRole('button', { name: '默认模型' })
    expect(selector).toHaveAttribute('aria-required', 'true')
    expect(selector).toHaveAttribute('data-value', modelId)
    await user.click(screen.getByLabelText('模型预设覆盖'))
    await user.click(screen.getByRole('option', { name: 'standard' }))
    expect(screen.getByLabelText('模型预设覆盖')).toHaveAttribute('data-value', 'standard')
    await user.click(selector)
    expect(screen.getAllByRole('option')).toHaveLength(1)
    await user.click(screen.getByRole('option', { name: /model-name/ }))
    expect(screen.getByLabelText('默认模型')).toHaveAttribute('data-value', modelId)
  })

  it('stores direct tool names and subagent IDs in separate selections', async () => {
    const user = userEvent.setup()
    const onDraft = vi.fn<(draft: AgentDraft) => void>()
    render(<Harness onDraft={onDraft} />)
    await user.click(screen.getByRole('checkbox', { name: /read/ }))
    expect(screen.getByRole('checkbox', { name: /read/ })).toBeChecked()
    expect(screen.getByRole('group', { name: /子 Agent/ })).toBeInTheDocument()
    await user.click(screen.getByRole('checkbox', { name: /helper/ }))
    expect(screen.getByRole('checkbox', { name: /helper/ })).toBeChecked()
    expect(onDraft.mock.lastCall![0]).toMatchObject({ tools: ['read'], subagentIds: [agentId] })
  })
})
