import type { PropsWithChildren } from 'react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { renderHook, waitFor } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { agentService } from '@/shared/api/agent-service'
import type { ChatSpaceEnvironmentDTO } from '@/shared/api/generated/contracts'
import * as api from './chat-space-api'
import { useSpacePlacementOptions } from './useSpacePlacementOptions'

function setup() {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  return renderHook(() => useSpacePlacementOptions('room', 'me'), {
    wrapper: ({ children }: PropsWithChildren) => <QueryClientProvider client={client}>{children}</QueryClientProvider>,
  })
}

afterEach(() => vi.restoreAllMocks())

it('keeps the known Agent choices when the host list is pending or fails', async () => {
  let reject!: (reason: Error) => void
  vi.spyOn(api, 'listChatSpaceEnvironments').mockReturnValue(new Promise<ChatSpaceEnvironmentDTO[]>((_, fail) => { reject = fail }))
  vi.spyOn(agentService, 'listAgents').mockResolvedValue([])
  vi.spyOn(api, 'listChatSpaceAgents').mockResolvedValue([
    { id: 'shared', name: 'Reviewer', driver: 'builtin', ownerId: 'other', sharedInSpace: true },
  ])
  const { result } = setup()
  await waitFor(() => expect(result.current.agents.status).toBe('success'))
  expect(result.current.agents.options.map(item => item.value)).toEqual(['shared'])
  expect(result.current.environments).toEqual({ status: 'pending', options: [] })
  expect(result.current.pending).toBe(true)
  reject(new Error('Host list unavailable'))
  await waitFor(() => expect(result.current.environments).toEqual({ status: 'error', options: [] }))
  expect(result.current.failed).toBe(true)
  expect(result.current.pending).toBe(false)
  expect(result.current.agents.status).toBe('success')
})

it('uses the Agent owner ID when a new personal Agent is not in the catalog snapshot yet', async () => {
  vi.spyOn(api, 'listChatSpaceEnvironments').mockResolvedValue([])
  vi.spyOn(agentService, 'listAgents').mockResolvedValue([])
  vi.spyOn(api, 'listChatSpaceAgents').mockResolvedValue([
    { id: 'new', name: 'Coder', driver: 'builtin', ownerId: 'me', sharedInSpace: true },
  ])
  const { result } = setup()
  await waitFor(() => expect(result.current.agents.status).toBe('success'))
  expect(result.current.agents.options).toEqual([{ value: 'new', label: 'Coder', triggerLabel: 'Coder', group: { id: 'builtin', label: '内置', ready: null } }])
})

it('maps Local Agents to their pinned Environment and Builtin Agents to null', async () => {
  vi.spyOn(api, 'listChatSpaceEnvironments').mockResolvedValue([
    { id: 'env-a', name: 'A', ownerId: 'me', sharedInSpace: false, status: 'READY', ready: true, capabilities: [] },
    { id: 'env-b', name: 'B', ownerId: 'other', sharedInSpace: true, status: 'READY', ready: true, capabilities: [] },
    { id: 'env-offline', name: 'Offline', ownerId: 'me', sharedInSpace: false, status: 'OFFLINE', ready: false, capabilities: [] },
  ])
  const base = { sharedSpaceCount: 0, tools: [], skillIds: [], useProjectSkills: false, subagentIds: [], launchArgs: [], version: '1', createdAt: 0, updatedAt: 0 }
  vi.spyOn(agentService, 'listAgents').mockResolvedValue([
    { ...base, id: 'builtin', name: 'Builtin', driver: 'builtin', environmentId: null },
    { ...base, id: 'local', name: 'Local', driver: 'local', environmentId: 'env-a', runtime: 'claude' },
  ])
  vi.spyOn(api, 'listChatSpaceAgents').mockResolvedValue([
    { id: 'shared', name: 'Shared', driver: 'local', ownerId: 'other', sharedInSpace: true, environmentId: 'env-b' },
  ])
  const { result } = setup()
  await waitFor(() => expect(result.current.agents.status).toBe('success'))
  expect(result.current.agents.environmentByAgent).toEqual(new Map<string, string | null>([
    ['builtin', null], ['local', 'env-a'], ['shared', 'env-b'],
  ]))
  expect(result.current.environments.options.map(item => item.value)).toEqual(['env-a', 'env-b'])
})

it('cancels all three outstanding placement reads when their last observer leaves', () => {
  const personal = vi.spyOn(agentService, 'listAgents').mockImplementation(() => new Promise(() => {}))
  const shared = vi.spyOn(api, 'listChatSpaceAgents').mockImplementation(() => new Promise(() => {}))
  const hosts = vi.spyOn(api, 'listChatSpaceEnvironments').mockImplementation(() => new Promise(() => {}))
  const { unmount } = setup()
  const signals = [personal.mock.calls[0]?.[0], shared.mock.calls[0]?.[1], hosts.mock.calls[0]?.[1]]
  for (const signal of signals) expect(signal?.aborted).toBe(false)
  unmount()
  for (const signal of signals) expect(signal?.aborted).toBe(true)
})
