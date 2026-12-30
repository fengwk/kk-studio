import { QueryClient, QueryClientProvider, useQuery } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import type { ChatSpaceTreeSnapshot } from '@/platform/app-events/chat-space-protocol'
import { ApplicationEventProvider } from '@/platform/app-events'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { chatSpaceKeys } from './queries'
import { useChatSpaceRealtime, useChatSpaceTrashRealtime } from './useChatSpaceRealtime'
import { chatSpaceTreeQuery } from './chat-space-tree-query'

const id = String
const clientId = (n: number) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`
const spaceId = id(1)
const treeResource = { kind: 'chat-space-tree', id: spaceId } as const
const chatSpaceResource = { kind: 'chat-space', id: spaceId } as const
const treeKey = chatSpaceKeys.tree(spaceId)
const baseline: ChatSpaceTreeSnapshot = {
  groups: [{ id: id(2), parentId: null, name: 'Root', position: 0 }],
  sessions: [],
}
const named = (name: string) => ({ ...baseline, groups: [{ ...baseline.groups[0]!, name }] })
const response = (body: unknown) => new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } })

type Channel = ReturnType<FakeApplicationEventChannelHarness['openLatest']>

function setup(onAccessLost = vi.fn(), trashOpen = false) {
  let sequence = 0
  vi.spyOn(crypto, 'randomUUID').mockImplementation(() => clientId(++sequence) as ReturnType<Crypto['randomUUID']>)
  const channels = new FakeApplicationEventChannelHarness()
  const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const fetchMock = vi.fn(async () => response(baseline))
  vi.stubGlobal('fetch', fetchMock)
  function ChatSpace({ activeSpaceId }: { activeSpaceId: string }) {
    const realtime = useChatSpaceRealtime(activeSpaceId, onAccessLost)
    useChatSpaceTrashRealtime(activeSpaceId, trashOpen, onAccessLost)
    const tree = useQuery(chatSpaceTreeQuery(activeSpaceId))
    return <><div>{tree.data?.groups[0]?.name}</div>{realtime.snapshotRecoveryFailed && <button type="button" aria-busy={realtime.snapshotRecoveryLoading || undefined} onClick={realtime.retrySnapshotRecovery}>Retry snapshot</button>}</>
  }
  const view = (activeSpaceId: string) => <QueryClientProvider client={query}><ApplicationEventProvider channelFactory={channels.factory}><ChatSpace activeSpaceId={activeSpaceId} /></ApplicationEventProvider></QueryClientProvider>
  const { rerender } = render(view(spaceId))
  return { channels, fetchMock, onAccessLost, query, switchSpace: (nextSpaceId: string) => rerender(view(nextSpaceId)) }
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

const subscription = (socket: Channel) => socket.sentMessages()
  .filter(message => message.type === 'subscribe' && message.resource.kind === 'chat-space-tree').at(-1)
const scope = (subscriptionId: string) => ({ resource: treeResource, subscriptionId: clientId(Number(subscriptionId)) })
const ack = (socket: Channel, subscriptionId: string) => socket.emitServer({ type: 'subscribed', ...scope(subscriptionId) })
const snapshot = (socket: Channel, subscriptionId: string, data = baseline) =>
  socket.emitServer({ type: 'event', ...scope(subscriptionId), name: 'snapshot', data })
const ref = (socket: Channel, subscriptionId: string) => socket.emitServer({ type: 'snapshot-ref', ...scope(subscriptionId) })
const delta = (socket: Channel, subscriptionId: string, name: string) => socket.emitServer({
  type: 'event', ...scope(subscriptionId), name: 'delta', data: { ...named(name), removedGroupIds: [], removedSessionIds: [] },
})

function connect(channels: FakeApplicationEventChannelHarness) {
  const socket = open(channels)
  expect(subscription(socket)).toEqual({ type: 'subscribe', ...scope('2') })
  act(() => { ack(socket, '2'); snapshot(socket, '2') })
  return socket
}

afterEach(() => { cleanup(); vi.restoreAllMocks(); vi.useRealTimers(); vi.unstubAllGlobals() })

it('only invalidates open trash on its own hints and removes cached trash on demotion', () => {
  const { channels, query, onAccessLost } = setup(vi.fn(), true)
  const socket = connect(channels)
  const resource = { kind: 'chat-space-trash', id: spaceId } as const
  const key = [...chatSpaceKeys.space(spaceId), 'trash']
  expect(socket.sentMessages()).toContainEqual({ type: 'subscribe', resource })
  query.setQueryData(key, ['sensitive'])
  act(() => socket.emitServer({ type: 'event', resource: chatSpaceResource, name: 'changed', data: {} }))
  expect(query.getQueryState(key)?.isInvalidated).toBe(false)
  act(() => socket.emitServer({ type: 'event', resource, name: 'changed', data: {} }))
  expect(query.getQueryState(key)?.isInvalidated).toBe(true)
  act(() => socket.emitServer({ type: 'error', resource, code: 'RESOURCE_NOT_FOUND', message: 'Not found' }))
  expect(query.getQueryData(key)).toBeUndefined()
  expect(query.getQueryData(treeKey)).toEqual(baseline)
  expect(onAccessLost).toHaveBeenCalledOnce()
})

it('keeps an idle baseline and applies active ID deltas without HTTP', async () => {
  vi.useFakeTimers()
  const { channels, fetchMock, query } = setup()
  const socket = connect(channels)
  expect(query.getQueryData(treeKey)).toEqual(baseline)
  await act(async () => { await vi.advanceTimersByTimeAsync(60_000) })
  act(() => delta(socket, '2', 'Renamed'))
  expect(query.getQueryData(treeKey)).toEqual(named('Renamed'))
  expect(fetchMock).not.toHaveBeenCalled()
})

it('resubscribes when the local baseline is lost, and rejects stale ack, snapshot and delta frames', () => {
  const { channels, fetchMock, query } = setup()
  const socket = connect(channels)
  act(() => {
    query.removeQueries({ queryKey: treeKey })
    delta(socket, '2', 'No baseline')
  })
  expect(socket.sentMessages()).toContainEqual({ type: 'unsubscribe', resource: treeResource })
  expect(subscription(socket)).toEqual({ type: 'subscribe', ...scope('3') })
  act(() => { ack(socket, '2'); snapshot(socket, '2', named('Old')) })
  expect(query.getQueryData(treeKey)).toBeUndefined()
  act(() => {
    ack(socket, '3')
    snapshot(socket, '3', named('Fresh'))
    delta(socket, '2', 'Old delta')
  })
  expect(query.getQueryData(treeKey)).toEqual(named('Fresh'))
  expect(fetchMock).not.toHaveBeenCalled()
})

it('coalesces snapshot refs into one follow-up GET and does not apply deltas in HTTP mode', async () => {
  const { channels, fetchMock, query } = setup()
  const socket = connect(channels)
  let resolveRead!: (response: Response) => void
  fetchMock.mockImplementationOnce(() => new Promise<Response>(resolve => { resolveRead = resolve }))
    .mockResolvedValueOnce(response(named('Newest')))
  act(() => { ref(socket, '2'); ref(socket, '2'); ref(socket, '2'); delta(socket, '2', 'Must ignore') })
  expect(fetchMock).toHaveBeenCalledTimes(1)
  expect(query.getQueryData(treeKey)).toEqual(baseline)
  await act(async () => { resolveRead(response(named('Stale'))) })
  expect(fetchMock).toHaveBeenCalledTimes(2)
  expect(query.getQueryData(treeKey)).toEqual(named('Newest'))
})

it('aborts and ignores a late HTTP read across same-connection resubscribe', async () => {
  const { channels, fetchMock, query } = setup()
  const socket = connect(channels)
  let resolveRead!: (response: Response) => void
  fetchMock.mockImplementationOnce(() => new Promise<Response>(resolve => { resolveRead = resolve }))
  act(() => {
    ref(socket, '2')
    ref(socket, '2')
    socket.emitServer({ type: 'resync', ...scope('2') })
    ack(socket, '3')
    snapshot(socket, '3', named('Fresh'))
  })
  await act(async () => { resolveRead(response(named('Late HTTP'))) })
  expect(fetchMock).toHaveBeenCalledTimes(1)
  expect(query.getQueryData(treeKey)).toEqual(named('Fresh'))
})

it('rejects a late HTTP read immediately on disconnect, then takes the full snapshot on reconnect', async () => {
  vi.useFakeTimers()
  const { channels, fetchMock, query } = setup()
  const socket = connect(channels)
  let resolveRead!: (response: Response) => void
  fetchMock.mockImplementationOnce(() => new Promise<Response>(resolve => { resolveRead = resolve }))
  act(() => { ref(socket, '2'); socket.fail() })
  await act(async () => { resolveRead(response(named('Late HTTP'))) })
  expect(query.getQueryData(treeKey)).toEqual(baseline)
  await act(async () => { await vi.advanceTimersByTimeAsync(2000) })
  const next = open(channels)
  expect(next).not.toBe(socket)
  expect(subscription(next)).toEqual({ type: 'subscribe', ...scope('3') })
  act(() => { ack(next, '3'); snapshot(next, '3', named('Reconnected')) })
  expect(query.getQueryData(treeKey)).toEqual(named('Reconnected'))
})

it('discards in-flight and queued reads on space switch', async () => {
  const { channels, fetchMock, query, switchSpace } = setup()
  const socket = connect(channels)
  let resolveRead!: (response: Response) => void
  fetchMock.mockImplementationOnce(() => new Promise<Response>(resolve => { resolveRead = resolve }))
  act(() => { ref(socket, '2'); ref(socket, '2') })
  switchSpace(id(3))
  await act(async () => { resolveRead(response(named('Late HTTP'))) })
  expect(fetchMock).toHaveBeenCalledTimes(1)
  expect(query.getQueryData(treeKey)).toEqual(baseline)
  expect(query.getQueryData(chatSpaceKeys.tree(id(3)))).toBeUndefined()
})

it.each(['projection', 'HTTP'] as const)('recovers from %s snapshot failure by resubscribing', async failure => {
  const { channels, fetchMock, query } = setup()
  const socket = failure === 'projection' ? open(channels) : connect(channels)
  if (failure === 'projection') {
    act(() => socket.emitServer({ type: 'error', ...scope('2'), code: 'TREE_SNAPSHOT_FAILED', message: 'Failed' }))
  } else {
    fetchMock.mockRejectedValueOnce(new Error('HTTP recovery failed'))
    act(() => ref(socket, '2'))
  }
  const retry = await screen.findByRole('button', { name: 'Retry snapshot' })
  expect(query.getQueryData(treeKey)).toBeUndefined()
  fireEvent.click(retry)
  expect(retry).toHaveAttribute('aria-busy', 'true')
  expect(subscription(socket)).toEqual({ type: 'subscribe', ...scope('3') })
  act(() => { ack(socket, '3'); snapshot(socket, '3') })
  await waitFor(() => expect(screen.queryByRole('button', { name: 'Retry snapshot' })).toBeNull())
  expect(query.getQueryData(treeKey)).toEqual(baseline)
})

it.each(['directory', 'metadata'] as const)('clears the directory and discards late reads on %s access loss', async kind => {
  const { channels, fetchMock, query, onAccessLost } = setup()
  const socket = connect(channels)
  let resolveRead!: (response: Response) => void
  fetchMock.mockImplementationOnce(() => new Promise<Response>(resolve => { resolveRead = resolve }))
  act(() => {
    ref(socket, '2')
    socket.emitServer({
      type: 'error', ...(kind === 'directory' ? scope('2') : { resource: chatSpaceResource }),
      code: 'RESOURCE_NOT_FOUND', message: 'Not found',
    })
  })
  expect(query.getQueryData(treeKey)).toBeUndefined()
  await act(async () => { resolveRead(response(named('Late HTTP'))) })
  expect(onAccessLost).toHaveBeenCalledOnce()
  expect(query.getQueryData(treeKey)).toBeUndefined()
})
