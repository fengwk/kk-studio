import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render as renderBare, screen } from '@testing-library/react'
import type { ReactElement, ReactNode } from 'react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it, vi } from 'vitest'
import { AgentResourceCard } from '@/features/catalog/AiAgentResourceCard'
import { ModelResourceCard } from '@/features/catalog/AiModelResourceCard'
import { ProviderResourceCard } from '@/features/catalog/AiProviderResourceCard'
import type { AgentDTO, ProviderDTO, SingleModelDTO } from '@/shared/api/generated/contracts'

function render(ui: ReactElement) {
  const client = new QueryClient()
  return renderBare(ui, {
    wrapper: ({ children }: { children: ReactNode }) => (
      <QueryClientProvider client={client}>{children}</QueryClientProvider>
    ),
  })
}

vi.mock('@/features/catalog/AgentSpaceSharingDialog', () => ({
  AgentSpaceSharingDialog: ({ onClose }: { onClose: () => void }) => <button onClick={onClose}>Close sharing</button>,
}))

function model(overrides: Partial<SingleModelDTO> = {}): SingleModelDTO {
  return {
    id: '00000000-0000-4000-8000-000000000020',
    providerName: 'minimax',
    type: 'MODEL',
    name: 'MiniMax',
    modelId: 'minimax-upstream',
    description: 'model description',
    config: {
      limit: { context: 128000, output: 8192 },
      abilities: { tools: true, reasoning: true, midConversationSystemMessages: false, messageLevelEffort: false, inputModalities: ['TEXT', 'IMAGE', 'AUDIO', 'VIDEO'] },
      pricing: {
      base: { input: '0', output: '0', cacheRead: '0', cacheWrite: '0', cacheWriteByTtl: {}, reasoning: null },
      rules: [],
      changes: []
    },
      defaultVariant: 'quality',
      variants: [
        { id: 'quality', promptCacheRetention: 'NONE' },
        { id: 'fast', promptCacheRetention: 'NONE' },
        { id: 'cheap', promptCacheRetention: 'NONE' },
        { id: 'debug', promptCacheRetention: 'NONE' },
      ],
    },
    version: '1',
    createdAt: 0,
    updatedAt: 0,
    ...overrides,
  }
}

function agent(overrides: Partial<AgentDTO> = {}): AgentDTO {
  return {
    id: '00000000-0000-4000-8000-000000000010',
    name: 'assistant',
    description: 'agent description',
    driver: 'builtin',
    systemPrompt: 'prompt',
    defaultModelId: '00000000-0000-4000-8000-000000000020',
    variant: 'quality',
    tools: ['read', 'shell', 'grep'],
    skills: ['dev'],
    subagentIds: ['00000000-0000-4000-8000-000000000030'],
    runtime: null,
    model: null,
    effort: null,
    nativeAgent: null,
    launchArgs: [],
    version: '1',
    createdAt: 0,
    updatedAt: 0,
    ...overrides,
    sharedSpaceCount: overrides.sharedSpaceCount ?? 0,
  }
}

function provider(overrides: Partial<ProviderDTO> = {}): ProviderDTO {
  return {
    id: '00000000-0000-4000-8000-000000000040',
    name: 'minimax',
    description: null,
    providerType: 'openai',
    promptCacheRetentions: ['NONE', 'SHORT', 'LONG'],
    baseUrl: 'https://api.example.test',
    credential: { configured: true },
    modelCallTimeoutMillis: '180000',
    modelCallIdleTimeoutMillis: '1500',
    version: '1',
    createdAt: 0,
    updatedAt: 0,
    modelHttpRetryStatusCodes: null,
    ...overrides,
  }
}

describe('AI resource cards', () => {
  it('opens and closes sharing from the agent card', async () => {
    const user = userEvent.setup()
    render(<AgentResourceCard agent={agent()} onEdit={vi.fn()} onDelete={vi.fn()} deletePending={false} />)
    await user.click(screen.getByRole('button', { name: /管理.*共享/ }))
    await user.click(screen.getByRole('button', { name: 'Close sharing' }))
    expect(screen.queryByRole('button', { name: 'Close sharing' })).not.toBeInTheDocument()
  })
  it('shows runtime default and only reports a last model when present for local agents', () => {
    const props = { onEdit: vi.fn(), onDelete: vi.fn(), deletePending: false }
    const { rerender } = render(<AgentResourceCard {...props} agent={agent({ driver: 'local', model: null, lastModel: null })} />)
    expect(screen.getByText('运行时默认')).toBeInTheDocument()
    expect(screen.queryByText('最近模型')).not.toBeInTheDocument()
    rerender(<AgentResourceCard {...props} agent={agent({ driver: 'local', model: null, lastModel: 'observed-model' })} />)
    expect(screen.getByText('运行时默认')).toBeInTheDocument()
    expect(screen.getByText('observed-model')).toBeInTheDocument()
    rerender(<AgentResourceCard {...props} agent={agent({ driver: 'local', model: 'configured-model', lastModel: null })} />)
    expect(screen.getByText('configured-model')).toBeInTheDocument()
    expect(screen.queryByText('运行时默认')).not.toBeInTheDocument()
    expect(screen.queryByText('最近模型')).not.toBeInTheDocument()
  })
  it('shows the flat driver and reports an unconfigured default Model', () => {
    render(<AgentResourceCard agent={agent({ driver: 'future', defaultModelId: null })}
      models={[]} onEdit={vi.fn()} onDelete={vi.fn()} deletePending={false} />)
    expect(screen.getByText('future')).toBeInTheDocument()
    expect(screen.getByText('驱动')).toBeInTheDocument()
    expect(screen.getByText('生效模型')).toBeInTheDocument()
    expect(screen.getByText('未配置')).toBeInTheDocument()
  })

  it('uses parentheses for inherited variants and explicit overrides on unresolved models', () => {
    const { rerender } = render(
      <AgentResourceCard
        agent={agent({ defaultModelId: '00000000-0000-4000-8000-000000000020', variant: null })}
        models={[model()]}
        onEdit={vi.fn()}
        onDelete={vi.fn()}
        deletePending={false}
      />,
    )
    expect(screen.getByText('MiniMax (quality) · 模型默认预设')).toBeInTheDocument()
    expect(screen.getByText('生效模型')).toBeInTheDocument()
    expect(screen.getByText('驱动')).toBeInTheDocument()
    rerender(
      <AgentResourceCard
        agent={agent({ defaultModelId: 'xai/grok-4.7', variant: 'xhigh' })}
        models={[]}
        onEdit={vi.fn()}
        onDelete={vi.fn()}
        deletePending={false}
      />,
    )
    expect(screen.getByText('xai/grok-4.7 (xhigh)')).toBeInTheDocument()
  })

  it('renders complete agent metadata and action states', async () => {
    const user = userEvent.setup()
    const onEdit = vi.fn()
    const onDelete = vi.fn()
    render(
      <AgentResourceCard
        agent={agent()}
        models={[model()]}
        onEdit={onEdit}
        onDelete={onDelete}
        deletePending={false}
      />,
    )

    expect(screen.getByText(/MiniMax \(quality\)/)).toBeInTheDocument()
    // 卡片对 tools 和 skills 做截断展示；超出部分（3 个中的 2 个）折叠为 +1。
    expect(screen.getByText('+1')).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '编辑 assistant' }))
    await user.click(screen.getByRole('button', { name: '删除 assistant' }))
    expect(onEdit).toHaveBeenCalledOnce()
    expect(onDelete).toHaveBeenCalledOnce()
  })

  it('offers Edit and direct Delete for active agents without archive/restore actions', async () => {
    const user = userEvent.setup()
    const onDelete = vi.fn()
    render(
      <AgentResourceCard agent={agent()} models={[]} onEdit={vi.fn()} onDelete={onDelete} deletePending={false} />,
    )
    expect(screen.queryByRole('button', { name: '归档 assistant' })).toBeNull()
    expect(screen.queryByRole('button', { name: '恢复 assistant' })).toBeNull()
    expect(screen.getByRole('button', { name: '编辑 assistant' })).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '删除 assistant' }))
    expect(onDelete).toHaveBeenCalledOnce()
  })

  it('projects skill names as tags on the agent card', () => {
    render(
      <AgentResourceCard
        agent={agent({
          tools: [], skills: ['skill-alpha', 'skill-beta', 'skill-gamma'], subagentIds: [],
        })}
        models={[]}
        onEdit={() => undefined}
        onDelete={() => undefined}
        deletePending={false}
      />,
    )
    expect(screen.getByText('skill-alpha')).toBeInTheDocument()
    expect(screen.getByText('skill-beta')).toBeInTheDocument()
    expect(screen.queryByText('skill-gamma')).not.toBeInTheDocument()
    expect(screen.getByText('+1')).toBeInTheDocument()
  })

  it('renders agent subagents as a tagged row with the same 2-item limit', () => {
    const { rerender } = render(
      <AgentResourceCard
        agent={agent({
          tools: [], skills: [], subagentIds: ['id1', 'id2', 'id3'],
        })}
        agentNames={new Map([['id1', 'helper'], ['id2', 'writer'], ['id3', 'architect']])}
        models={[]}
        onEdit={() => undefined}
        onDelete={() => undefined}
        deletePending={false}
      />,
    )

    // 子 Agent 标签沿用两项上限，第 3 项折叠为 +1。
    expect(screen.getByText('子 Agent')).toBeInTheDocument()
    expect(screen.getByText('helper')).toBeInTheDocument()
    expect(screen.getByText('writer')).toBeInTheDocument()
    expect(screen.queryByText('architect')).not.toBeInTheDocument()
    expect(screen.getByText('+1')).toBeInTheDocument()

    // 空 subagents 行保留标签，右侧为空。
    rerender(
      <AgentResourceCard
        agent={agent({
          tools: [], skills: [], subagentIds: [],
        })}
        models={[]}
        onEdit={() => undefined}
        onDelete={() => undefined}
        deletePending={false}
      />,
    )
    expect(screen.queryByText('子 Agent')).not.toBeInTheDocument()
    expect(screen.queryByText('helper')).not.toBeInTheDocument()
    expect(screen.queryByText('+1')).not.toBeInTheDocument()
  })

  it('renders missing agent references without inventing metadata', () => {
    const { rerender } = render(
      <AgentResourceCard
        agent={agent({
          description: null,
          defaultModelId: 'missing-model', variant: null, tools: [], skills: [], subagentIds: [],
        })}
        models={[]}
        onEdit={() => undefined}
        onDelete={() => undefined}
        deletePending
      />,
    )

    expect(screen.getByText(/missing-model · (未解析|unresolved)/)).toBeInTheDocument()
    expect(screen.getByText('prompt')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '删除 assistant' })).toBeDisabled()

    // 在运行时边界注入非法 providerName，验证回退展示。
    const orphanedModel = model()
    Reflect.set(orphanedModel, 'providerName', null)
    rerender(
      <AgentResourceCard
        agent={agent({ description: null, systemPrompt: null })}
        models={[orphanedModel]}
        onEdit={() => undefined}
        onDelete={() => undefined}
        deletePending={false}
      />,
    )
    expect(screen.getByText(/MiniMax \(quality\)/)).toBeInTheDocument()
    expect(screen.getAllByText('assistant')).toHaveLength(2)
  })

  it('renders model limits, abilities, variants, and strict empty values', () => {
    const { rerender } = render(
      <ModelResourceCard
        model={model()}
        onEdit={() => undefined}
        onDelete={() => undefined}
        deletePending={false}
      />,
    )

    expect(screen.getAllByText('MiniMax').length).toBeGreaterThanOrEqual(1)
    expect(screen.getByText('上下文 128000 · 输出 8192')).toBeInTheDocument()
    expect(screen.getByText('工具 · 推理 · TEXT, IMAGE, AUDIO +1')).toBeInTheDocument()
    expect(screen.getAllByText('quality')).toHaveLength(2)
    expect(screen.getByText('+1')).toBeInTheDocument()

    const orphanedModel = model({
      description: null,
      config: {
        ...model().config!,
        limit: { context: 0, output: 0 },
        abilities: { tools: false, reasoning: false, midConversationSystemMessages: false, messageLevelEffort: false, inputModalities: [] },
        defaultVariant: '',
        variants: [],
      },
    })
    // 在运行时边界注入非法 providerName，验证空值展示。
    Reflect.set(orphanedModel, 'providerName', null)
    rerender(
      <ModelResourceCard
        model={orphanedModel}
        onEdit={() => undefined}
        onDelete={() => undefined}
        deletePending={false}
      />,
    )
    // provider 已删除：仍保留全局唯一逻辑名
    expect(screen.getAllByText('MiniMax').length).toBeGreaterThanOrEqual(1)
    expect(screen.getAllByText('—').length).toBeGreaterThanOrEqual(3)
  })

  it('formats provider timeout variants and subtitle fallbacks', () => {
    const { rerender } = render(
      <ProviderResourceCard
        provider={provider()}
        onEdit={() => undefined}
        onDelete={() => undefined}
        deletePending={false}
      />,
    )
    expect(screen.getByText('180 秒')).toBeInTheDocument()
    expect(screen.getByText('1500 毫秒')).toBeInTheDocument()
    expect(screen.getByText('已配置')).toBeInTheDocument()
    // 端点标签复用表单字段文案，不再单独定义裸“URL”。
    expect(screen.getByText('基础 URL')).toBeInTheDocument()
    expect(screen.queryByText('URL')).toBeNull()

    // 超时与空闲与其它元信息一样各占一行，共用卡片标签列（不再是一行两项）。
    const card = screen.getByRole('heading', { level: 3 }).closest('article')
    expect(card?.querySelectorAll('.resource-card-pairs')).toHaveLength(0)
    expect(
      Array.from(card?.querySelectorAll('.resource-card-meta-row .resource-card-meta-label') ?? []).map(
        (label) => label.textContent,
      ),
    ).toEqual(['类型', '基础 URL', 'API Key', '超时', '空闲', 'HTTP 重试'])

    rerender(
      <ProviderResourceCard
        provider={provider({
          description: 'provider description',
          baseUrl: null,
          credential: { configured: false },
          modelCallTimeoutMillis: '',
          modelCallIdleTimeoutMillis: 'not-a-number',
        })}
        onEdit={() => undefined}
        onDelete={() => undefined}
        deletePending={false}
      />,
    )
    expect(screen.getByText('provider description')).toBeInTheDocument()
    expect(screen.getByText('not-a-number')).toBeInTheDocument()
    expect(screen.getByText('无 API Key，请求不认证')).toBeInTheDocument()
    expect(screen.getAllByText('—').length).toBeGreaterThan(0)
  })
})
