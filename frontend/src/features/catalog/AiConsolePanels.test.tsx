import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it, vi } from 'vitest'
import { AgentsPanel, ModelsPanel, ProvidersPanel } from '@/features/catalog/AiConsolePanels'
import type { ModelConfigDTO, ModelDTO } from '@/shared/api/generated/contracts'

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
    id: '00000000-0000-4000-8000-000000000001',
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
  it('renders agent/model/provider cards and action hooks', async () => {
    const user = userEvent.setup()
    const onCreate = vi.fn()
    const onEdit = vi.fn()
    const onDelete = vi.fn()
    const onRestore = vi.fn()
    const model = modelWithProvider()
    render(
      <>
        <AgentsPanel
          agents={[
            {
              id: '00000000-0000-4000-8000-000000000002',
              name: 'assistant', description: 'd', driver: 'builtin', systemPrompt: null,
              defaultModelId: '00000000-0000-4000-8000-000000000001', variant: 'default',
              tools: ['shell'], skills: [], subagentIds: [], runtime: null, model: null,
              effort: null, nativeAgent: null, launchArgs: [], archived: false,
              sharedSpaceCount: 2,
              version: '1',
              createdAt: 0,
              updatedAt: 0,
            },
            {
              id: '00000000-0000-4000-8000-000000000004',
              name: 'old-assistant', driver: 'local', runtime: 'pi', tools: [], skills: [],
              subagentIds: [], launchArgs: [], archived: true, sharedSpaceCount: 0,
              version: '4', createdAt: 0, updatedAt: 0,
            },
          ]}
          models={[model]}
          restorePending={false}
          onRestore={onRestore}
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
              id: '00000000-0000-4000-8000-000000000003',
              name: 'minimax',
              description: null,
              providerType: 'openai',
              promptCacheRetentions: ['NONE', 'SHORT', 'LONG'],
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
    expect(screen.getAllByText('已共享空间数')).toHaveLength(2)
    expect(screen.getByText('2')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '恢复 assistant' })).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '恢复 old-assistant' }))
    expect(onRestore).toHaveBeenCalledWith(expect.objectContaining({ name: 'old-assistant', version: '4' }))
    // Model 卡片使用全局唯一逻辑名。
    expect(screen.getAllByText('MiniMax').length).toBeGreaterThan(0)
    expect(screen.getByText('上下文 128000 · 输出 8192')).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '编辑 assistant' }))
    expect(onEdit).toHaveBeenCalled()
  })
})
