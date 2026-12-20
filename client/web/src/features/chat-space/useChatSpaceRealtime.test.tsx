import { QueryClient, QueryClientProvider, useQuery } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import type { ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { ApplicationEventProvider } from '@/platform/app-events'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { chatSpaceKeys } from './queries'
import { useChatSpaceRealtime } from './useChatSpaceRealtime'
import { chatSpaceTreeQuery } from './chat-space-tree-query'

const id = (n: number) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`
const spaceId = id(1)
const treeResource = { kind: 'chat-space-tree', id: spaceId } as const
const chatSpaceResource = { kind: 'chat-space', id: spaceId } as const
const treeKey = chatSpaceKeys.tree(spaceId)
const baseline: ChatSpaceTreeDTO = {
  treeVersion: '10',
  groups: [{ id: id(2), parentId: null, name: 'Root', position: 0 }],
  items: [],
}
const response = (body: unknown) => new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } })

function setup(onAccessLost = vi.fn()) {
  const channels = new FakeApplicationEventChannelHarness()
  const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const fetchMock = vi.fn(async () => response(baseline))
  vi.stubGlobal('fetch', fetchMock)
  function ChatSpace({ activeSpaceId }: { activeSpaceId: string }) {
    const realtime = useChatSpaceRealtime(activeSpaceId, onAccessLost)
    const tree = useQuery(chatSpaceTreeQuery(activeSpaceId))
    return <><div>{tree.data?.groups[0]?.name}</div>{realtime.snapshotRecoveryFailed && <button type="button" onClick={realtime.retrySnapshotRecovery}>Retry snapshot</button>}</>
  }
  const view = (activeSpaceId: string) => <QueryClientProvider client={query}><ApplicationEventProvider channelFactory={channels.factory}><ChatSpace activeSpaceId={activeSpaceId} /></ApplicationEventProvider></QueryClientProvider>
  const { rerender } = render(view(spaceId))
  return { channels, fetchMock, onAccessLost, query, switchSpace: (nextSpaceId: string) => rerender(view(nextSpaceId)) }
}

function connect(channels: FakeApplicationEventChannelHarness) {
  const socket = channels.latest!
  act(() => {
    socket.open()
    socket.emitServer({ type: 'connected', eventNodeId: id(8), connectionId: id(9), heartbeatIntervalMillis: '60000' })
    expect(socket.sentMessages()).toContainEqual({ type: 'subscribe', resource: chatSpaceResource })
    expect(socket.sentMessages()).toContainEqual({ type: 'subscribe', resource: treeResource })
    socket.emitServer({ type: 'subscribed', resource: chatSpaceResource, cursor: '0' })
    socket.emitServer({ type: 'subscribed', resource: treeResource, cursor: '10' })
    socket.emitServer({ type: 'event', resource: treeResource, name: 'snapshot', cursor: '10', data: baseline })
  })
  return socket
}

function emitDelta(socket: ReturnType<FakeApplicationEventChannelHarness['openLatest']>, cursor: string, fromCursor: string, name: string) {
  socket.emitRawServer(JSON.stringify({
    type: 'event', resource: treeResource, name: 'delta', cursor,
    data: { fromCursor, groups: [{ ...baseline.groups[0]!, name }], items: [], removedGroupIds: [], removedItemIds: [] },
  }))
}

afterEach(() => { cleanup(); vi.useRealTimers(); vi.unstubAllGlobals() })

it('keeps a one-minute idle directory on its baseline and applies deltas without tree GETs', async () => {
  vi.useFakeTimers()
  const { channels, fetchMock, query } = setup()
  const socket = connect(channels)
  expect(query.getQueryData<ChatSpaceTreeDTO>(treeKey)).toEqual(baseline)
  expect(fetchMock).not.toHaveBeenCalled()

  await act(async () => { await vi.advanceTimersByTimeAsync(60_000) })
  expect(fetchMock).not.toHaveBeenCalled()

  act(() => emitDelta(socket, '11', '10', 'Renamed'))
  expect(query.getQueryData<ChatSpaceTreeDTO>(treeKey)).toEqual({
    ...baseline, treeVersion: '11', groups: [{ ...baseline.groups[0]!, name: 'Renamed' }],
  })
  expect(fetchMock).not.toHaveBeenCalled()
})

it('restarts from a cursorless subscription when a delta does not continue the local cursor', () => {
  const { channels, fetchMock } = setup()
  const socket = connect(channels)
  act(() => emitDelta(socket, '12', '8', 'Must not apply'))
  expect(socket.sentMessages()).toContainEqual({ type: 'unsubscribe', resource: treeResource })
  const subscriptions = socket.sentMessages().filter(message => message.type === 'subscribe' && message.resource.kind === 'chat-space-tree')
  expect(subscriptions).toHaveLength(2)
  expect(subscriptions.at(-1)).toEqual({ type: 'subscribe', resource: treeResource })
  expect(fetchMock).not.toHaveBeenCalled()
})

// Keep the first GET open so both versionless hints arrive before it settles.
it('coalesces two in-flight snapshot refs into one follow-up GET', async () => {
  const { channels, fetchMock, query } = setup()
  const socket = connect(channels)
  const first = { ...baseline, treeVersion: '11' }
  const newest = { ...baseline, treeVersion: '12' }
  let resolveRead!: (response: Response) => void
  fetchMock.mockImplementationOnce(() => new Promise<Response>(resolve => { resolveRead = resolve }))
    .mockResolvedValueOnce(response(newest))

  act(() => {
    socket.emitServer({ type: 'snapshot-ref', resource: treeResource })
    socket.emitServer({ type: 'snapshot-ref', resource: treeResource })
    socket.emitServer({ type: 'snapshot-ref', resource: treeResource })
  })
  expect(fetchMock).toHaveBeenCalledTimes(1)
  await act(async () => { resolveRead(response(first)) })

  expect(fetchMock).toHaveBeenCalledTimes(2)
  expect(query.getQueryData<ChatSpaceTreeDTO>(treeKey)).toEqual(newest)
})

// Let the mock resolve after cancellation to exercise the guard against stale writes and queued reads.
it('discards an in-flight snapshot and queued hint when switching spaces', async () => {
  const { channels, fetchMock, query, switchSpace } = setup()
  const socket = connect(channels)
  let resolveRead!: (response: Response) => void
  fetchMock.mockImplementationOnce(() => new Promise<Response>(resolve => { resolveRead = resolve }))

  act(() => {
    socket.emitServer({ type: 'snapshot-ref', resource: treeResource })
    socket.emitServer({ type: 'snapshot-ref', resource: treeResource })
  })
  expect(fetchMock).toHaveBeenCalledTimes(1)
  const nextSpaceId = id(3)
  switchSpace(nextSpaceId)
  await act(async () => { resolveRead(response({ ...baseline, treeVersion: '11' })) })

  expect(fetchMock).toHaveBeenCalledTimes(1)
  expect(query.getQueryData<ChatSpaceTreeDTO>(treeKey)).toEqual(baseline)
  expect(query.getQueryData(chatSpaceKeys.tree(nextSpaceId))).toBeUndefined()
})

// Queue a hint during the manual retry to verify a WebSocket snapshot cancels both reads.
it('surfaces snapshot-ref HTTP failures, retries the read, and never replaces a newer snapshot', async () => {
  const { channels, fetchMock, query } = setup()
  const socket = connect(channels)
  fetchMock.mockRejectedValueOnce(new Error('HTTP recovery failed'))
  act(() => socket.emitServer({ type: 'snapshot-ref', resource: treeResource }))
  await waitFor(() => expect(screen.getByRole('button', { name: 'Retry snapshot' })).toBeInTheDocument())
  expect(fetchMock).toHaveBeenCalledTimes(1)

  let resolveRead: ((response: Response) => void) | undefined
  fetchMock.mockImplementationOnce(() => new Promise<Response>(resolve => { resolveRead = resolve }))
  fireEvent.click(screen.getByRole('button', { name: 'Retry snapshot' }))
  await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(2))
  const newest: ChatSpaceTreeDTO = { ...baseline, treeVersion: '12', groups: [{ ...baseline.groups[0]!, name: 'Newest' }] }
  act(() => {
    socket.emitServer({ type: 'snapshot-ref', resource: treeResource })
    socket.emitServer({ type: 'event', resource: treeResource, name: 'snapshot', cursor: '12', data: newest })
  })
  await act(async () => { resolveRead?.(response(baseline)) })

  await waitFor(() => expect(query.getQueryData<ChatSpaceTreeDTO>(treeKey)).toEqual(newest))
  expect(screen.queryByRole('button', { name: 'Retry snapshot' })).toBeNull()
  expect(fetchMock).toHaveBeenCalledTimes(2)
})

it('reports lost membership on a per-space resource error', () => {
  const { channels, onAccessLost } = setup()
  const socket = channels.latest!
  act(() => {
    socket.open()
    socket.emitServer({ type: 'connected', eventNodeId: id(8), connectionId: id(9), heartbeatIntervalMillis: '60000' })
    socket.emitServer({ type: 'error', resource: chatSpaceResource, code: 'RESOURCE_NOT_FOUND', message: 'Not found' })
  })
  expect(onAccessLost).toHaveBeenCalledOnce()
})
