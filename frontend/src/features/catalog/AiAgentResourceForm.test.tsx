import { useState } from 'react'
import { fireEvent, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it } from 'vitest'
import { AgentForm } from '@/features/catalog/AiAgentResourceForm'
import { emptyAgentDraft } from '@/features/catalog/ai-agent-draft-codec'
import type { AgentDraft } from '@/features/catalog/ai-console-types'
import type { ModelDTO, ToolCatalogEntryDTO } from '@/shared/api/generated/contracts'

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
  model: null, effort: null, nativeAgent: null, launchArgs: [], archived: false,
  sharedSpaceCount: 0, version: '1', createdAt: 0, updatedAt: 0,
}

const tool: ToolCatalogEntryDTO = {
  name: 'read', description: 'Read files', provider: { kind: 'BUILTIN', id: 'builtin', name: 'Built-in' },
}

function Harness({ initial = emptyAgentDraft(model()) }: { initial?: AgentDraft }) {
  const [draft, setDraft] = useState(initial)
  return <AgentForm draft={draft} models={[model()]} agents={[agent]} toolCatalog={[tool]} onChange={setDraft} />
}

describe('AgentForm flat catalog contract', () => {
  it('switches between built-in and local controls and hides incompatible fields', async () => {
    const user = userEvent.setup()
    render(<Harness />)
    expect(screen.queryByRole('textbox', { name: '运行时模型' })).not.toBeInTheDocument()
    expect(screen.queryByRole('textbox', { name: '启动参数' })).not.toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: '驱动' }))
    await user.click(screen.getByRole('option', { name: '本地运行时' }))
    await user.click(screen.getByRole('button', { name: '运行时' }))
    await user.click(screen.getByRole('option', { name: 'codex' }))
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
    await user.click(screen.getByRole('option', { name: 'claude' }))
    expect(screen.getByLabelText('原生 Agent')).toBeInTheDocument()
    await user.type(screen.getByLabelText('原生 Agent'), 'helper')
    await user.click(screen.getByRole('button', { name: '运行时' }))
    await user.click(screen.getByRole('option', { name: 'pi' }))
    expect(screen.queryByLabelText('原生 Agent')).not.toBeInTheDocument()
    expect(screen.queryByLabelText('启动参数')).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '运行时' }))
    await user.click(screen.getByRole('option', { name: 'claude' }))
    expect(screen.getByLabelText('原生 Agent')).toHaveValue('')
    expect(screen.getByLabelText('启动参数')).toHaveValue('')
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
