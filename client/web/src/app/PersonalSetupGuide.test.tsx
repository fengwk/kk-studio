import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '@/shared/api/client'
import { agentService } from '@/shared/api/agent-service'
import { queryKeys } from '@/shared/lib/query-keys'
import { PersonalSetupGuide } from './PersonalSetupGuide'

vi.mock('@/shared/api/agent-service', () => ({
  agentService: {
    listProviders: vi.fn(),
    listModels: vi.fn(),
    listAgents: vi.fn(),
  },
}))

const offline = () => new ApiError('offline', undefined, 'network_error')

function renderGuide() {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  render(
    <QueryClientProvider client={client}>
      <MemoryRouter>
        <PersonalSetupGuide />
      </MemoryRouter>
    </QueryClientProvider>,
  )
  return client
}

beforeEach(() => {
  vi.clearAllMocks()
  vi.mocked(agentService.listProviders).mockResolvedValue([])
  vi.mocked(agentService.listModels).mockResolvedValue([])
  vi.mocked(agentService.listAgents).mockResolvedValue([])
})

describe('PersonalSetupGuide', () => {
  it('keeps the guide and create actions when the catalogs fail a background refetch', async () => {
    const client = renderGuide()
    await screen.findByRole('heading', { name: '配置你的第一个 Agent' })
    expect(screen.getByRole('link', { name: '新建提供商' })).toBeInTheDocument()

    vi.mocked(agentService.listProviders).mockRejectedValue(offline())
    vi.mocked(agentService.listAgents).mockRejectedValue(offline())
    await act(async () => {
      await client.refetchQueries({ queryKey: queryKeys.providers.list })
      await client.refetchQueries({ queryKey: queryKeys.agents.list })
    })
    await waitFor(() => expect(client.getQueryCache().find({ queryKey: queryKeys.agents.list })?.state.status).toBe('error'))
    expect(client.getQueryCache().find({ queryKey: queryKeys.providers.list })?.state.data).toEqual([])

    expect(screen.getByRole('heading', { name: '配置你的第一个 Agent' })).toBeInTheDocument()
    expect(screen.getByRole('link', { name: '新建提供商' })).toBeInTheDocument()
  })

  it('keeps the model action when the model catalog fails a background refetch', async () => {
    vi.mocked(agentService.listProviders).mockResolvedValue([{ name: 'provider' }] as never)
    const client = renderGuide()
    await screen.findByRole('link', { name: '新建模型' })

    vi.mocked(agentService.listModels).mockRejectedValue(offline())
    await act(async () => {
      await client.refetchQueries({ queryKey: queryKeys.models.list })
    })
    await waitFor(() => expect(client.getQueryCache().find({ queryKey: queryKeys.models.list })?.state.status).toBe('error'))
    expect(client.getQueryCache().find({ queryKey: queryKeys.models.list })?.state.data).toEqual([])

    expect(screen.getByRole('link', { name: '新建模型' })).toBeInTheDocument()
  })
})
