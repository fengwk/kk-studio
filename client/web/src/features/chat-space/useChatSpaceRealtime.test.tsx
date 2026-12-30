import { QueryClient, QueryClientProvider, useQuery } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import type { ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { ApplicationEventProvider } from '@/platform/app-events'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { chatSpaceKeys } from './queries'
import { useChatSpaceRealtime } from './useChatSpaceRealtime'
import { chatSpaceTreeQuery } from './chat-space-tree-query'

const id = String
const clientId = (n: number) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`
const spaceId = id(1)
const treeResource = { kind: 'chat-space-tree', id: spaceId } as const
const chatSpaceResource = { kind: 'chat-space', id: spaceId } as const
const treeKey = chatSpaceKeys.tree(spaceId)
const baseline: ChatSpaceTreeDTO = {
  treeVersion: '10',
  groups: [{ id: id(2), parentId: null, name: 'Root', position: 0 }],
  sessions: [],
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
    return <><div>{tree.data?.groups[0]?.name}</div>{realtime.snapshotRecoveryFailed && <button type="button" aria-busy={realtime.snapshotRecoveryLoading || undefined} onClick={realtime.retrySnapshotRecovery}>Retry snapshot</button>}</>
  }
  const view = (activeSpaceId: string) => <QueryClientProvider client={query}><ApplicationEventProvider channelFactory={channels.factory}><ChatSpace activeSpaceId={activeSpaceId} /></ApplicationEventProvider></QueryClientProvider>
  const { rerender } = render(view(spaceId))
  return { channels, fetchMock, onAccessLost, query, switchSpace: (nextSpaceId: string) => rerender(view(nextSpaceId)) }
}

function connect(channels: FakeApplicationEventChannelHarness) {
  const socket = channels.latest!
  act(() => {
    socket.open()
    socket.emitServer({ type: 'connected', eventNodeId: clientId(8), connectionId: clientId(9), heartbeatIntervalMillis: '60000' })
    expect(socket.sentMessages()).toContainEqual({ type: 'subscribe', resource: chatSpaceResource })
    expect(socket.sentMessages()).toContainEqual({ type: 'subscribe', resource: treeResource })
    socket.emitServer({ type: 'subscribed', resource: chatSpaceResource, cursor: '0' })
    socket.emitServer({ type: 'subscribed', resource: treeResource, cursor: '10' })
    socket.emitServer({ type: 'event', resource: treeResource, name: 'snapshot', cursor: '10', data: baseline })
  })
  return socket
}

function open(channels: FakeApplicationEventChannelHarness) {
  const socket = channels.latest!
  act(() => {
    socket.open()
    socket.emitServer({ type: 'connected', eventNodeId: clientId(8), connectionId: clientId(9), heartbeatIntervalMillis: '60000' })
    socket.emitServer({ type: 'subscribed', resource: chatSpaceResource, cursor: '0' })
  })
  return socket
}

const fail = { type: 'error', resource: treeResource, code: 'TREE_SNAPSHOT_FAILED', message: 'authoritative tree snapshot failed' } as const

function emitDelta(socket: ReturnType<FakeApplicationEventChannelHarness['openLatest']>, cursor: string, fromCursor: string, name: string) {
  socket.emitRawServer(JSON.stringify({
    type: 'event', resource: treeResource, name: 'delta', cursor,
    data: { fromCursor, groups: [{ ...baseline.groups[0]!, name }], sessions: [], removedGroupIds: [], removedSessionIds: [] },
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

// A WebSocket snapshot arriving during the retry read cancels it and stays authoritative.
it('surfaces snapshot-ref HTTP failures, retries by resubscribing, and never replaces a newer snapshot', async () => {
  const { channels, fetchMock, query } = setup()
  const socket = connect(channels)
  fetchMock.mockRejectedValueOnce(new Error('HTTP recovery failed'))
  act(() => socket.emitServer({ type: 'snapshot-ref', resource: treeResource }))
  await waitFor(() => expect(screen.getByRole('button', { name: 'Retry snapshot' })).toBeInTheDocument())
  expect(fetchMock).toHaveBeenCalledTimes(1)

  let resolveRead: ((response: Response) => void) | undefined
  fetchMock.mockImplementationOnce(() => new Promise<Response>(resolve => { resolveRead = resolve }))
  fireEvent.click(screen.getByRole('button', { name: 'Retry snapshot' }))
  expect(socket.sentMessages()).toContainEqual({ type: 'unsubscribe', resource: treeResource })
  expect(socket.sentMessages().filter(message => message.type === 'subscribe' && message.resource.kind === 'chat-space-tree').at(-1))
    .toEqual({ type: 'subscribe', resource: treeResource })
  const newest: ChatSpaceTreeDTO = { ...baseline, treeVersion: '12', groups: [{ ...baseline.groups[0]!, name: 'Newest' }] }
  act(() => {
    socket.emitServer({ type: 'subscribed', resource: treeResource, cursor: '12' })
    socket.emitServer({ type: 'snapshot-ref', resource: treeResource })
  })
  await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(2))
  act(() => {
    socket.emitServer({ type: 'event', resource: treeResource, name: 'snapshot', cursor: '12', data: newest })
  })
  await act(async () => { resolveRead?.(response(baseline)) })

  await waitFor(() => expect(query.getQueryData<ChatSpaceTreeDTO>(treeKey)).toEqual(newest))
  expect(screen.queryByRole('button', { name: 'Retry snapshot' })).toBeNull()
  expect(fetchMock).toHaveBeenCalledTimes(2)
})

it('recovers from a failed initial tree subscription by resubscribing without a stale cursor', async () => {
  const { channels, query } = setup()
  const socket = open(channels)
  act(() => socket.emitServer(fail))
  const retry = await screen.findByRole('button', { name: 'Retry snapshot' })
  fireEvent.click(retry)
  expect(retry).toHaveAttribute('aria-busy', 'true')
  expect(socket.sentMessages()).toContainEqual({ type: 'unsubscribe', resource: treeResource })
  const subscriptions = socket.sentMessages().filter(message => message.type === 'subscribe' && message.resource.kind === 'chat-space-tree')
  expect(subscriptions).toHaveLength(2)
  expect(subscriptions.at(-1)).toEqual({ type: 'subscribe', resource: treeResource })
  act(() => {
    socket.emitServer({ type: 'subscribed', resource: treeResource, cursor: '10' })
    socket.emitServer({ type: 'event', resource: treeResource, name: 'snapshot', cursor: '10', data: baseline })
  })
  await waitFor(() => expect(screen.queryByRole('button', { name: 'Retry snapshot' })).toBeNull())
  expect(query.getQueryData<ChatSpaceTreeDTO>(treeKey)).toEqual(baseline)
  expect(screen.getByText('Root')).toBeInTheDocument()
})

it('recovers from a failed gap restart by resubscribing without a stale cursor', async () => {
  const { channels, query } = setup()
  const socket = connect(channels)
  act(() => emitDelta(socket, '12', '8', 'gap'))
  const subscriptions = () => socket.sentMessages().filter(message => message.type === 'subscribe' && message.resource.kind === 'chat-space-tree')
  expect(subscriptions()).toHaveLength(2)
  act(() => socket.emitServer(fail))
  const retry = await screen.findByRole('button', { name: 'Retry snapshot' })
  fireEvent.click(retry)
  expect(retry).toHaveAttribute('aria-busy', 'true')
  expect(subscriptions()).toHaveLength(3)
  expect(subscriptions().at(-1)).toEqual({ type: 'subscribe', resource: treeResource })
  const next: ChatSpaceTreeDTO = { ...baseline, treeVersion: '14', groups: [{ ...baseline.groups[0]!, name: 'Recovered' }] }
  act(() => {
    socket.emitServer({ type: 'subscribed', resource: treeResource, cursor: '14' })
    socket.emitServer({ type: 'event', resource: treeResource, name: 'snapshot', cursor: '14', data: next })
  })
  await waitFor(() => expect(screen.queryByRole('button', { name: 'Retry snapshot' })).toBeNull())
  expect(query.getQueryData<ChatSpaceTreeDTO>(treeKey)).toEqual(next)
})

it('retries a failed oversized-snapshot HTTP read by resubscribing', async () => {
  const { channels, fetchMock, query } = setup()
  const socket = connect(channels)
  fetchMock.mockRejectedValueOnce(new Error('HTTP recovery failed'))
  act(() => socket.emitServer({ type: 'snapshot-ref', resource: treeResource }))
  const retry = await screen.findByRole('button', { name: 'Retry snapshot' })
  expect(fetchMock).toHaveBeenCalledTimes(1)
  const updated: ChatSpaceTreeDTO = { ...baseline, treeVersion: '12', groups: [{ ...baseline.groups[0]!, name: 'Refetched' }] }
  fetchMock.mockResolvedValueOnce(response(updated))
  fireEvent.click(retry)
  expect(retry).toHaveAttribute('aria-busy', 'true')
  expect(socket.sentMessages()).toContainEqual({ type: 'unsubscribe', resource: treeResource })
  expect(socket.sentMessages().filter(message => message.type === 'subscribe' && message.resource.kind === 'chat-space-tree').at(-1))
    .toEqual({ type: 'subscribe', resource: treeResource })
  act(() => {
    socket.emitServer({ type: 'subscribed', resource: treeResource, cursor: '12' })
    socket.emitServer({ type: 'snapshot-ref', resource: treeResource })
  })
  await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(2))
  await waitFor(() => expect(query.getQueryData<ChatSpaceTreeDTO>(treeKey)).toEqual(updated))
  expect(screen.queryByRole('button', { name: 'Retry snapshot' })).toBeNull()
  expect(screen.getByText('Refetched')).toBeInTheDocument()
})

it('clears a directory snapshot failure when reconnect subscription is acknowledged', async () => {
  const { channels, query } = setup()
  const socket = connect(channels)
  act(() => socket.emitServer(fail))
  await screen.findByRole('button', { name: 'Retry snapshot' })
  act(() => socket.fail())
  await waitFor(() => expect(channels.channels.length).toBe(2), { timeout: 2000 })
  const next = channels.latest!
  act(() => {
    next.open()
    next.emitServer({ type: 'connected', eventNodeId: clientId(8), connectionId: clientId(9), heartbeatIntervalMillis: '60000' })
    next.emitServer({ type: 'subscribed', resource: chatSpaceResource, cursor: '0' })
  })
  expect(next.sentMessages()).toContainEqual({ type: 'subscribe', resource: treeResource, afterTreeVersion: '10' })
  act(() => next.emitServer({ type: 'subscribed', resource: treeResource, cursor: '10' }))
  await waitFor(() => expect(screen.queryByRole('button', { name: 'Retry snapshot' })).toBeNull())
  expect(query.getQueryData<ChatSpaceTreeDTO>(treeKey)).toEqual(baseline)
})

it('reports lost membership on a per-space resource error', () => {
  const { channels, onAccessLost } = setup()
  const socket = channels.latest!
  act(() => {
    socket.open()
    socket.emitServer({ type: 'connected', eventNodeId: clientId(8), connectionId: clientId(9), heartbeatIntervalMillis: '60000' })
    socket.emitServer({ type: 'error', resource: chatSpaceResource, code: 'RESOURCE_NOT_FOUND', message: 'Not found' })
  })
  expect(onAccessLost).toHaveBeenCalledOnce()
})

it('keeps QueryCache authoritative when a confirmed write advances treeVersion ahead of an in-flight HTTP recovery', async () => {
  const { channels, fetchMock, query } = setup()
  const socket = connect(channels)
  let resolveStaleHttp!: (res: Response) => void
  fetchMock.mockImplementationOnce(() => new Promise<Response>(resolve => { resolveStaleHttp = resolve }))

  act(() => socket.emitServer({ type: 'snapshot-ref', resource: treeResource }))
  expect(fetchMock).toHaveBeenCalledTimes(1)

  // Confirmed rename advances QueryCache to version 11 before the in-flight v10 HTTP snapshot settles.
  const renamed: ChatSpaceTreeDTO = {
    ...baseline,
    treeVersion: '11',
    groups: [{ ...baseline.groups[0]!, name: 'Renamed' }],
  }
  act(() => { query.setQueryData(treeKey, renamed) })
  await act(async () => { resolveStaleHttp(response(baseline)) })
  expect(query.getQueryData<ChatSpaceTreeDTO>(treeKey)).toEqual(renamed)

  // The matching 10->11 delta is idempotently ignored, and 11->12 applies seamlessly without restarting the stream.
  act(() => emitDelta(socket, '11', '10', 'Renamed'))
  expect(query.getQueryData<ChatSpaceTreeDTO>(treeKey)).toEqual(renamed)
  act(() => emitDelta(socket, '12', '11', 'Renamed Again'))
  expect(query.getQueryData<ChatSpaceTreeDTO>(treeKey)).toEqual({
    ...baseline,
    treeVersion: '12',
    groups: [{ ...baseline.groups[0]!, name: 'Renamed Again' }],
  })
  expect(socket.sentMessages().filter(m => m.type === 'unsubscribe')).toHaveLength(0)

  // Reconnect resumes from the authoritative QueryCache version ('12').
  act(() => socket.fail())
  await waitFor(() => expect(channels.channels.length).toBe(2), { timeout: 2000 })
  const reconnected = channels.latest!
  act(() => {
    reconnected.open()
    reconnected.emitServer({ type: 'connected', eventNodeId: clientId(8), connectionId: clientId(10), heartbeatIntervalMillis: '60000' })
  })
  expect(reconnected.sentMessages()).toContainEqual({ type: 'subscribe', resource: treeResource, afterTreeVersion: '12' })
})

it('accepts an older baseline snapshot only after an explicit gap restart when cache has not advanced', () => {
  const { channels, query } = setup()
  const socket = connect(channels)
  act(() => emitDelta(socket, '13', '8', 'gap'))
  const subscriptions = socket.sentMessages().filter(m => m.type === 'subscribe' && m.resource.kind === 'chat-space-tree')
  expect(subscriptions).toHaveLength(2)
  expect(subscriptions.at(-1)).toEqual({ type: 'subscribe', resource: treeResource })

  const rebuilt: ChatSpaceTreeDTO = {
    ...baseline,
    treeVersion: '4',
    groups: [{ ...baseline.groups[0]!, name: 'Rebuilt' }],
  }
  act(() => {
    socket.emitServer({ type: 'subscribed', resource: treeResource, cursor: '4' })
    socket.emitServer({ type: 'event', resource: treeResource, name: 'snapshot', cursor: '4', data: rebuilt })
  })
  expect(query.getQueryData<ChatSpaceTreeDTO>(treeKey)).toEqual(rebuilt)
})
