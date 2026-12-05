import { QueryClient, QueryClientProvider, useQuery } from '@tanstack/react-query'
import { act, cleanup, render, waitFor } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import type { ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { ApplicationEventProvider } from '@/shared/app-events'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { workspaceKeys } from './queries'
import { useWorkspaceRealtime } from './useWorkspaceRealtime'
import { workspaceTreeQuery } from './workspace-tree-query'

const id = (n: number) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`
const resource = { kind: 'chat-space', id: id(1) } as const
const treeKey = workspaceKeys.tree(resource.id)
const flatTree: ChatSpaceTreeDTO = { treeVersion: '10', groups: [{ id: id(2), parentId: null, name: 'Root', position: 0 }], items: [] }
const response = (body: unknown) => new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } })

function setup(onAccessLost = vi.fn()) {
  const channels = new FakeApplicationEventChannelHarness()
  const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const fetchMock = vi.fn(async () => response(flatTree))
  vi.stubGlobal('fetch', fetchMock)
  function Workspace() {
    useWorkspaceRealtime(resource.id, onAccessLost)
    useQuery(workspaceTreeQuery(query, resource.id))
    return null
  }
  render(<QueryClientProvider client={query}><ApplicationEventProvider channelFactory={channels.factory}><Workspace /></ApplicationEventProvider></QueryClientProvider>)
  return { channels, fetchMock, onAccessLost, query }
}

function connect(channels: FakeApplicationEventChannelHarness) {
  const socket = channels.latest!
  act(() => {
    socket.open()
    socket.emitServer({ type: 'connected', eventNodeId: id(8), connectionId: id(9), heartbeatIntervalMillis: '60000' })
    expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource }])
    socket.emitServer({ type: 'subscribed', resource, cursor: '0' })
  })
  return socket
}

afterEach(() => { cleanup(); vi.unstubAllGlobals() })

it('subscribes to ChatSpace and refreshes its directory on changed', async () => {
  const { channels, fetchMock, query } = setup()
  await waitFor(() => expect(query.getQueryData<ChatSpaceTreeDTO>(treeKey)?.groups[0]?.name).toBe('Root'))
  const socket = connect(channels)
  fetchMock.mockResolvedValueOnce(response({ ...flatTree, treeVersion: '11', groups: [{ ...flatTree.groups[0]!, name: 'Renamed' }] }))
  act(() => socket.emitServer({ type: 'event', resource, name: 'changed', data: {} }))
  await waitFor(() => expect(query.getQueryData<ChatSpaceTreeDTO>(treeKey)?.groups[0]?.name).toBe('Renamed'))
  expect(fetchMock.mock.calls.length).toBeGreaterThanOrEqual(2)
})

it('reports lost membership on a per-space resource error', async () => {
  const { channels, onAccessLost } = setup()
  const socket = connect(channels)
  act(() => socket.emitServer({ type: 'error', resource, code: 'RESOURCE_NOT_FOUND', message: 'Not found' }))
  expect(onAccessLost).toHaveBeenCalledOnce()
})
