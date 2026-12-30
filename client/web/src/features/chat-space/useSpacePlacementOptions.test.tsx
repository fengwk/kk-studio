import type { PropsWithChildren } from 'react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, renderHook, waitFor } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { ApiError } from '@/shared/api/client'
import type { ChatSpaceEnvironmentDTO } from '@/shared/api/generated/contracts'
import * as api from './chat-space-api'
import { chatSpaceKeys } from './queries'
import { useSpacePlacementOptions } from './useSpacePlacementOptions'

function setup() {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const rendered = renderHook(() => useSpacePlacementOptions('room', 'me'), {
    wrapper: ({ children }: PropsWithChildren) => <QueryClientProvider client={client}>{children}</QueryClientProvider>,
  })
  return { ...rendered, client }
}

afterEach(() => vi.restoreAllMocks())

it('keeps the known Agent choices when the host list is pending or fails', async () => {
  let reject!: (reason: Error) => void
  vi.spyOn(api, 'listUsableEnvironments').mockReturnValue(new Promise<ChatSpaceEnvironmentDTO[]>((_, fail) => { reject = fail }))
  vi.spyOn(api, 'listUsableAgents').mockResolvedValue([
    { id: 'shared', name: 'Reviewer', driver: 'builtin', ownerId: 'other', cliAvailable: false, cliPermissions: [] },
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

it('uses the Agent owner ID from the workbench catalog', async () => {
  vi.spyOn(api, 'listUsableEnvironments').mockResolvedValue([])
  vi.spyOn(api, 'listUsableAgents').mockResolvedValue([
    { id: 'new', name: 'Coder', driver: 'builtin', ownerId: 'me', cliAvailable: false, cliPermissions: [] },
  ])
  const { result } = setup()
  await waitFor(() => expect(result.current.agents.status).toBe('success'))
  expect(result.current.agents.options).toEqual([{ value: 'new', label: 'Coder', triggerLabel: 'Coder', group: { id: 'builtin', label: '内置', ready: null } }])
})

it('maps Local Agents to their pinned Environment and Builtin Agents to null', async () => {
  vi.spyOn(api, 'listUsableEnvironments').mockResolvedValue([
    { id: 'env-a', name: 'A', ownerId: 'me', status: 'READY', capabilities: [] },
    { id: 'env-b', name: 'B', ownerId: 'other', status: 'READY', capabilities: [] },
    { id: 'env-offline', name: 'Offline', ownerId: 'me', status: 'OFFLINE', capabilities: [] },
  ])
  const base = { ownerId: 'me', cliAvailable: false, cliPermissions: [] }
  vi.spyOn(api, 'listUsableAgents').mockResolvedValue([
    { ...base, id: 'builtin', name: 'Builtin', driver: 'builtin', environmentId: null },
    { ...base, id: 'local', name: 'Local', driver: 'local', environmentId: 'env-a', runtime: 'claude' },
    { id: 'shared', name: 'Shared', driver: 'local', ownerId: 'other', cliAvailable: false, cliPermissions: [], environmentId: 'env-b' },
  ])
  const { result } = setup()
  await waitFor(() => expect(result.current.agents.status).toBe('success'))
  expect(result.current.agents.environmentByAgent).toEqual(new Map<string, string | null>([
    ['builtin', null], ['local', 'env-a'], ['shared', 'env-b'],
  ]))
  expect(result.current.environments.options.map(item => item.value)).toEqual(['env-a', 'env-b'])
})

it('cancels both outstanding placement reads when their last observer leaves', () => {
  const shared = vi.spyOn(api, 'listUsableAgents').mockImplementation(() => new Promise(() => {}))
  const hosts = vi.spyOn(api, 'listUsableEnvironments').mockImplementation(() => new Promise(() => {}))
  const { unmount } = setup()
  const signals = [shared.mock.calls[0]?.[0], hosts.mock.calls[0]?.[0]]
  for (const signal of signals) expect(signal?.aborted).toBe(false)
  unmount()
  for (const signal of signals) expect(signal?.aborted).toBe(true)
})

it('keeps loaded placement choices when a background refetch fails', async () => {
  vi.spyOn(api, 'listUsableEnvironments').mockResolvedValue([
    { id: 'env-a', name: 'A', ownerId: 'me', status: 'READY', capabilities: [] },
  ])
  vi.spyOn(api, 'listUsableAgents').mockResolvedValue([
    { id: 'shared', name: 'Shared', driver: 'builtin', ownerId: 'other', cliAvailable: false, cliPermissions: [] },
    { id: 'personal', name: 'Personal', driver: 'builtin', ownerId: 'me', cliAvailable: false, cliPermissions: [] },
  ])
  const { result, client } = setup()
  await waitFor(() => expect(result.current.agents.status).toBe('success'))
  await waitFor(() => expect(result.current.environments.status).toBe('success'))

  vi.spyOn(api, 'listUsableEnvironments').mockRejectedValue(new Error('offline'))
  vi.spyOn(api, 'listUsableAgents').mockRejectedValue(new Error('offline'))
  await act(async () => {
    await client.refetchQueries({ queryKey: chatSpaceKeys.agents('room') })
    await client.refetchQueries({ queryKey: chatSpaceKeys.environments('room') })
  })
  await waitFor(() => expect(client.getQueryCache()
    .find({ queryKey: chatSpaceKeys.agents('room') })?.state.status).toBe('error'))

  expect(result.current.agents.status).toBe('success')
  expect(result.current.environments.status).toBe('success')
  expect(result.current.pending).toBe(false)
  expect(result.current.failed).toBe(false)
  expect(result.current.agents.options.map(item => item.value).sort()).toEqual(['personal', 'shared'])
  expect(result.current.agents.environmentByAgent).toBeInstanceOf(Map)
  expect(result.current.environments.options.map(item => item.value)).toEqual(['env-a'])
})

it('drops placement choices once the server rejects access to their lists', async () => {
  vi.spyOn(api, 'listUsableEnvironments').mockResolvedValue([
    { id: 'env-a', name: 'A', ownerId: 'me', status: 'READY', capabilities: [] },
  ])
  vi.spyOn(api, 'listUsableAgents').mockResolvedValue([
    { id: 'shared', name: 'Shared', driver: 'builtin', ownerId: 'other', cliAvailable: false, cliPermissions: [] },
  ])
  const { result, client } = setup()
  await waitFor(() => expect(result.current.agents.options.map(item => item.value)).toEqual(['shared']))
  await waitFor(() => expect(result.current.environments.options.map(item => item.value)).toEqual(['env-a']))

  vi.spyOn(api, 'listUsableEnvironments').mockRejectedValue(new ApiError('not found', 404))
  vi.spyOn(api, 'listUsableAgents').mockRejectedValue(new ApiError('forbidden', 403))
  await act(async () => { await client.refetchQueries() })

  await waitFor(() => expect(result.current.agents).toEqual({ status: 'error', options: [] }))
  expect(result.current.environments).toEqual({ status: 'error', options: [] })
  expect(result.current.failed).toBe(true)
})
