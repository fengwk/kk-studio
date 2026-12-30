import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render as renderBare, screen } from '@testing-library/react'
import type { ReactElement, ReactNode } from 'react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it, vi } from 'vitest'
import { AgentsPanel, ModelsPanel, ProvidersPanel } from '@/features/catalog/AiConsolePanels'
import type { ModelConfigDTO, ModelDTO } from '@/shared/api/generated/contracts'

function render(ui: ReactElement) {
  const client = new QueryClient()
  return renderBare(ui, {
    wrapper: ({ children }: { children: ReactNode }) => (
      <QueryClientProvider client={client}>{children}</QueryClientProvider>
    ),
  })
}

const baseConfig: ModelConfigDTO = {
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

function modelWithProvider(): ModelDTO {
  return {
    id: '1',
    providerName: 'minimax',
    type: 'MODEL',
    name: 'MiniMax',
    modelId: 'minimax',
    description: null,
    config: baseConfig,
    version: '1',
    createdAt: 0,
    updatedAt: 0,
  }
}

describe('AiConsolePanels', () => {
  it('renders resource cards and routes edit and delete clicks to the target resource', async () => {
    const user = userEvent.setup()
    const onCreate = vi.fn()
    const onEdit = vi.fn()
    const onDelete = vi.fn()
    const model = modelWithProvider()
    render(
      <>
        <AgentsPanel
          agents={[
            {
              id: '2',
              name: 'assistant', description: 'd', driver: 'builtin', systemPrompt: null,
              defaultModelId: '1', variant: 'default',
              tools: ['shell'], skillIds: [], useProjectSkills: false, allowDelegation: false, subagentIds: [], runtime: null, model: null,
              effort: null, nativeAgent: null, launchArgs: [],
              sharedSpaceCount: 2,
              version: '1',
              createdAt: 0,
              updatedAt: 0,
            },
          ]}
          models={[model]}
          deletePending={false}
          onCreate={onCreate}
          onEdit={onEdit}
          onDelete={onDelete}
        />
        <ModelsPanel
          models={[model]}
          deletePending={false}
          onCreate={onCreate}
          onEdit={onEdit}
          onDelete={onDelete}
        />
        <ProvidersPanel
          providers={[
            {
              id: '3',
              name: 'minimax',
              description: null,
              providerType: 'openai',
              baseUrl: null,
              credential: { configured: true },
              modelCallTimeoutMillis: '1',
              modelCallIdleTimeoutMillis: '1',
              version: '1',
              createdAt: 0,
              updatedAt: 0,
              modelHttpRetryStatusCodes: null,
            },
          ]}
          deletePending={false}
          onCreate={onCreate}
          onEdit={onEdit}
          onDelete={onDelete}
        />
      </>,
    )
    expect(screen.getByText('assistant')).toBeInTheDocument()
    expect(screen.getAllByText('已共享空间数')).toHaveLength(1)
    expect(screen.getByText('2')).toBeInTheDocument()
    // Model 卡片使用全局唯一逻辑名。
    expect(screen.getAllByText('MiniMax').length).toBeGreaterThan(0)
    expect(screen.getByText('上下文 128000 · 输出 8192')).toBeInTheDocument()
    const targets = [{ id: '2', name: 'assistant' }, model, { id: '3', name: 'minimax' }]
    for (const target of targets) {
      onEdit.mockClear()
      onDelete.mockClear()
      await user.click(screen.getByRole('button', { name: `编辑 ${target.name}` }))
      expect(onEdit.mock.calls).toEqual([[expect.objectContaining(target)]])
      expect(onDelete).not.toHaveBeenCalled()
      await user.click(screen.getByRole('button', { name: `删除 ${target.name}` }))
      expect(onDelete.mock.calls).toEqual([[expect.objectContaining(target)]])
      expect(onEdit).toHaveBeenCalledTimes(1)
    }
  })
})
