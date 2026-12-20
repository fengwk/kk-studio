import { useState } from 'react'
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it, vi } from 'vitest'
import { AgentForm } from '@/features/catalog/AiAgentResourceForm'
import { emptyAgentDraft } from '@/features/catalog/ai-agent-draft-codec'
import { listEnvironmentSkills, listLocalRuntimes } from '@/features/environment/local-resources'
import type { AgentDraft } from '@/features/catalog/ai-console-types'
import type { EnvironmentDTO, ModelDTO, ToolCatalogEntryDTO } from '@/shared/api/generated/contracts'
import { testEnvironment } from '@/test-support/environment-test-fixtures'

vi.mock('@/features/environment/local-resources', () => ({
  listEnvironmentSkills: vi.fn(async () => []),
  listLocalRuntimes: vi.fn(async () => [
    { runtime: 'claude', version: '1.2.3', installed: true, supported: true, nativeAgent: true },
    { runtime: 'codex', version: '0.9.0', installed: true, supported: true, nativeAgent: false },
    { runtime: 'pi', version: '0.4.0', installed: true, supported: true, nativeAgent: false },
    { runtime: 'codebuddy', version: '1.0.0', installed: true, supported: true, nativeAgent: false },
    { runtime: 'opencode', version: '', installed: false, supported: true, nativeAgent: false },
  ]),
}))

const environment: EnvironmentDTO = testEnvironment({ id: '00000000-0000-4000-8000-000000000100', name: 'Build host' })
const secondEnvironment: EnvironmentDTO = testEnvironment({ id: '00000000-0000-4000-8000-000000000101', name: 'Second host' })
const offlineEnvironment: EnvironmentDTO = testEnvironment({ id: '00000000-0000-4000-8000-000000000102', name: 'Offline host', ready: false, status: 'OFFLINE' })

const modelId = '00000000-0000-4000-8000-000000000001'
const agentId = '00000000-0000-4000-8000-000000000002'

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
  defaultModelId: null, variant: null, tools: [], skills: [], subagentIds: [], runtime: null,
  model: null, effort: null, nativeAgent: null, launchArgs: [],
  sharedSpaceCount: 0, version: '1', createdAt: 0, updatedAt: 0,
}

const tool: ToolCatalogEntryDTO = {
  name: 'read', description: 'Read files', provider: { kind: 'BUILTIN', id: 'builtin', name: 'Built-in' },
}

function Harness({ initial = emptyAgentDraft(model()), environments = [environment], mode = 'create' }: { initial?: AgentDraft; environments?: EnvironmentDTO[]; mode?: 'create' | 'edit' }) {
  const [draft, setDraft] = useState(initial)
  return <AgentForm draft={draft} mode={mode} models={[model()]} agents={[agent]} environments={environments} toolCatalog={[tool]} onChange={setDraft} />
}

describe('AgentForm flat catalog contract', () => {
  it('switches between built-in and local controls and hides incompatible fields', async () => {
    const user = userEvent.setup()
    render(<Harness />)
    expect(screen.queryByRole('textbox', { name: '运行时模型' })).not.toBeInTheDocument()
    expect(screen.queryByRole('textbox', { name: '启动参数' })).not.toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: '驱动' }))
    await user.click(screen.getByRole('option', { name: '本地运行时' }))
    expect(screen.getByRole('button', { name: '环境' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '运行时' })).toBeDisabled()
    await user.click(screen.getByRole('button', { name: '环境' }))
    await user.click(screen.getByRole('option', { name: 'Build host' }))
    await user.click(screen.getByRole('button', { name: '运行时' }))
    await user.click(screen.getByRole('option', { name: /^codex/ }))
    fireEvent.change(screen.getByRole('textbox', { name: '运行时模型' }), { target: { value: 'runtime-model' } })
    fireEvent.change(screen.getByRole('textbox', { name: '启动参数' }), { target: { value: '--safe\n--quiet' } })
    expect(screen.getByRole('button', { name: '驱动' })).toHaveTextContent('本地运行时')
    expect(screen.getByRole('button', { name: '运行时' })).toHaveTextContent('codex')
    expect(screen.getByRole('textbox', { name: '运行时模型' })).toHaveValue('runtime-model')
    expect(screen.getByRole('textbox', { name: '启动参数' })).toHaveValue('--safe\n--quiet')
    expect(screen.queryByRole('button', { name: '默认模型' })).not.toBeInTheDocument()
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

  it('renders Environment before Runtime, preserves offline bindings, and falls back to static runtime options', async () => {
    const user = userEvent.setup()
    vi.mocked(listLocalRuntimes).mockClear()
    vi.mocked(listEnvironmentSkills).mockClear()
    render(<Harness
      environments={[environment, offlineEnvironment]}
      initial={{ ...emptyAgentDraft(), name: 'offline-agent', driver: 'local', environmentId: offlineEnvironment.id, runtime: 'claude', skills: ['review'] }}
    />)
    const environmentButton = screen.getByRole('button', { name: '环境' })
    const runtimeButton = screen.getByRole('button', { name: '运行时' })
    expect(environmentButton.compareDocumentPosition(runtimeButton) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
    expect(environmentButton).toHaveTextContent('Offline host · 离线')
    expect(runtimeButton).toHaveTextContent('claude')
    expect(listLocalRuntimes).not.toHaveBeenCalled()

    await user.click(runtimeButton)
    expect(screen.getByRole('option', { name: 'codex' })).toBeInTheDocument()
    expect(screen.getByText('review')).toBeInTheDocument()
  })

  it('loads real runtime and skill options for the pinned online Environment', async () => {
    const user = userEvent.setup()
    vi.mocked(listLocalRuntimes).mockClear()
    vi.mocked(listEnvironmentSkills).mockReset().mockResolvedValue([
      { name: 'review', description: 'Review changes', status: 'installed' },
    ])
    render(<Harness
      environments={[environment, secondEnvironment]}
      initial={{ ...emptyAgentDraft(), name: 'online-agent', driver: 'local', environmentId: environment.id, runtime: 'codex' }}
    />)
    await waitFor(() => expect(listLocalRuntimes).toHaveBeenCalledWith(environment.id, expect.any(AbortSignal)))

    await user.click(screen.getByRole('button', { name: '运行时' }))
    expect(screen.getByRole('option', { name: 'claude · 1.2.3' })).toBeEnabled()
    expect(screen.getByRole('option', { name: 'opencode · 未安装' })).toBeDisabled()
    await user.keyboard('{Escape}')

    await user.click(screen.getByRole('combobox', { name: '技能' }))
    await waitFor(() => expect(listEnvironmentSkills).toHaveBeenCalledTimes(1))
    expect(listEnvironmentSkills).toHaveBeenCalledWith(environment.id, expect.any(AbortSignal))
    await user.click(await screen.findByRole('option', { name: /review/ }))
    expect(screen.getByText('review')).toBeInTheDocument()
  })

  it('requires confirmation before rebinding an existing Local Agent and before clearing skills', async () => {
    const user = userEvent.setup()
    render(<Harness
      mode="edit"
      environments={[environment, secondEnvironment]}
      initial={{ ...emptyAgentDraft(), name: 'existing', driver: 'local', environmentId: environment.id, runtime: 'claude', skills: ['review'] }}
    />)

    await user.click(screen.getByRole('button', { name: '环境' }))
    await user.click(screen.getByRole('option', { name: 'Second host' }))
    expect(screen.getByRole('alertdialog', { name: '更改绑定的环境？' })).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '取消' }))
    expect(screen.getByRole('button', { name: '环境' })).toHaveTextContent('Build host')

    await user.click(screen.getByRole('button', { name: '环境' }))
    await user.click(screen.getByRole('option', { name: 'Second host' }))
    await user.click(screen.getByRole('button', { name: '更改环境' }))
    expect(screen.getByRole('button', { name: '环境' })).toHaveTextContent('Second host')

    await waitFor(() => expect(listLocalRuntimes).toHaveBeenCalledWith(secondEnvironment.id, expect.any(AbortSignal)))
    await user.click(screen.getByRole('button', { name: '运行时' }))
    await user.click(screen.getByRole('option', { name: /^codebuddy/ }))
    expect(screen.getByRole('alertdialog', { name: '清空技能并切换运行时？' })).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '取消' }))
    expect(screen.getByRole('button', { name: '运行时' })).toHaveTextContent('claude')
    expect(screen.getByText('review')).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: '运行时' }))
    await user.click(screen.getByRole('option', { name: /^codebuddy/ }))
    await user.click(screen.getByRole('button', { name: '清空并切换' }))
    expect(screen.getByRole('button', { name: '运行时' })).toHaveTextContent('codebuddy')
    expect(screen.getByRole('status')).toHaveTextContent('当前运行时不支持 KK Skills')
    expect(screen.queryByRole('combobox', { name: '技能' })).not.toBeInTheDocument()
  })

  it('selects default Models by stable UUID and edits the override', async () => {
    const user = userEvent.setup()
    render(<Harness />)
    expect(screen.getByRole('button', { name: '默认模型' })).toHaveAttribute('data-value', modelId)
    await user.click(screen.getByLabelText('模型预设覆盖'))
    await user.click(screen.getByRole('option', { name: 'standard' }))
    expect(screen.getByLabelText('模型预设覆盖')).toHaveAttribute('data-value', 'standard')
    await user.click(screen.getByRole('button', { name: '默认模型' }))
    expect(screen.getByRole('option', { name: '不设置默认模型' })).toBeInTheDocument()
  })

  it('shows only active Agent candidates and stores UUIDs for subagents', async () => {
    const user = userEvent.setup()
    render(<Harness />)
    await user.click(screen.getByRole('checkbox', { name: /read/ }))
    expect(screen.getByRole('checkbox', { name: /read/ })).toBeChecked()
    expect(screen.getByRole('group', { name: /子 Agent/ })).toBeInTheDocument()
    expect(screen.getByRole('checkbox', { name: /helper/ })).toBeInTheDocument()
  })
})
