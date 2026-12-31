import { QueryClient, QueryClientProvider, useQuery } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import type { SpaceTreeSnapshot } from '@/platform/app-events/space-protocol'
import { ApplicationEventProvider } from '@/platform/app-events'
import { useResourceSync } from '@/platform/app-events/useResourceSync'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { spaceKeys } from './queries'
import { useSpaceRealtime } from './useSpaceRealtime'
import { spaceTreeQuery } from './space-tree-query'

const id = String
const clientId = (n: number) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`
const spaceId = id(1)
const treeResource = { kind: 'space-tree', id: spaceId } as const
const spaceResource = { kind: 'space', id: spaceId } as const
const treeKey = spaceKeys.tree(spaceId)
const baseline: SpaceTreeSnapshot = {
  folders: [{ id: id(2), parentId: null, name: 'Root', position: 0 }],
  sessions: [],
}
const named = (name: string) => ({ ...baseline, folders: [{ ...baseline.folders[0]!, name }] })
const response = (body: unknown) => new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } })

type Channel = ReturnType<FakeApplicationEventChannelHarness['openLatest']>

function setup(sharedAssets = false) {
  const onAccessLost = vi.fn()
  let sequence = 0
  vi.spyOn(crypto, 'randomUUID').mockImplementation(() => clientId(++sequence) as ReturnType<Crypto['randomUUID']>)
  const channels = new FakeApplicationEventChannelHarness()
  const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const fetchMock = vi.fn(async () => response(baseline))
  vi.stubGlobal('fetch', fetchMock)
  function Space({ activeSpaceId }: { activeSpaceId: string }) {
    const realtime = useSpaceRealtime(activeSpaceId, onAccessLost)
    const tree = useQuery(spaceTreeQuery(activeSpaceId))
    return <><div>{tree.data?.folders[0]?.name}</div>{realtime.snapshotRecoveryFailed && <button type="button" aria-busy={realtime.snapshotRecoveryLoading || undefined} onClick={realtime.retrySnapshotRecovery}>Retry snapshot</button>}</>
  }
  function Page({ activeSpaceId }: { activeSpaceId: string }) {
    useResourceSync({ kind: 'assets' }, { sync: () => undefined })
    return <Space key={activeSpaceId} activeSpaceId={activeSpaceId} />
  }
  const Target = sharedAssets ? Page : Space
  const view = (activeSpaceId: string) => <QueryClientProvider client={query}>
    <ApplicationEventProvider channelFactory={channels.factory}><Target activeSpaceId={activeSpaceId} /></ApplicationEventProvider>
  </QueryClientProvider>
  const { rerender } = render(view(spaceId))
  return { channels, fetchMock, onAccessLost, query, switchSpace: (nextSpaceId: string) => rerender(view(nextSpaceId)) }
}

function open(channels: FakeApplicationEventChannelHarness) {
  const socket = channels.latest!
  act(() => {
    socket.open()
    socket.emitServer({ type: 'connected', eventNodeId: clientId(8), connectionId: clientId(9), heartbeatIntervalMillis: '60000' })
    socket.emitServer({ type: 'subscribed', resource: spaceResource, cursor: '0' })
  })
  return socket
}

const subscription = (socket: Channel) => socket.sentMessages()
  .filter(message => message.type === 'subscribe' && message.resource.kind === 'space-tree').at(-1)
const scope = (subscriptionId: string) => ({ resource: treeResource, subscriptionId: clientId(Number(subscriptionId)) })
const ack = (socket: Channel, subscriptionId: string) => socket.emitServer({ type: 'subscribed', ...scope(subscriptionId) })
const snapshot = (socket: Channel, subscriptionId: string, data = baseline) =>
  socket.emitServer({ type: 'event', ...scope(subscriptionId), name: 'snapshot', data })
const ref = (socket: Channel, subscriptionId: string) => socket.emitServer({ type: 'snapshot-ref', ...scope(subscriptionId) })
const delta = (socket: Channel, subscriptionId: string, name: string) => socket.emitServer({
  type: 'event', ...scope(subscriptionId), name: 'delta', data: { ...named(name), removedFolderIds: [], removedSessionIds: [] },
})

function connect(channels: FakeApplicationEventChannelHarness) {
  const socket = open(channels)
  expect(subscription(socket)).toEqual({ type: 'subscribe', ...scope('2') })
  act(() => { ack(socket, '2'); snapshot(socket, '2') })
  return socket
}

afterEach(() => { cleanup(); vi.restoreAllMocks(); vi.useRealTimers(); vi.unstubAllGlobals() })

it('refreshes the directory on asset changes but not the initial assets ACK', () => {
  const { channels, query } = setup()
  const socket = connect(channels)
  const resource = { kind: 'assets' } as const
  act(() => socket.emitServer({ type: 'subscribed', resource, cursor: '0' }))
  expect(subscription(socket)).toEqual({ type: 'subscribe', ...scope('2') })
  act(() => socket.emitServer({ type: 'event', resource, name: 'changed', data: {} }))
  expect(subscription(socket)).toEqual({ type: 'subscribe', ...scope('3') })
  act(() => { ack(socket, '3'); snapshot(socket, '3', named('Updated projection')) })
  expect(query.getQueryData(treeKey)).toEqual(named('Updated projection'))
})

it('keeps the reconnect subscription through the initial assets hint and refreshes on later changes', async () => {
  vi.useFakeTimers()
  const { channels, fetchMock, query } = setup()
  const first = connect(channels)
  act(() => first.fail())
  await act(async () => { await vi.advanceTimersByTimeAsync(2000) })
  const socket = open(channels)
  const resource = { kind: 'assets' } as const
  const changed = () => socket.emitServer({ type: 'event', resource, name: 'changed', data: {} })
  const order = socket.sentMessages().flatMap(message => message.type === 'subscribe' ? [message.resource.kind] : [])
  act(() => {
    for (const kind of order) {
      if (kind === 'assets') {
        socket.emitServer({ type: 'subscribed', resource, cursor: '0' })
        changed()
      } else if (kind === 'space-tree') {
        ack(socket, '3')
        snapshot(socket, '3')
      }
    }
    delta(socket, '3', 'After recovery')
  })
  expect(subscription(socket)).toEqual({ type: 'subscribe', ...scope('3') })
  expect(query.getQueryData(treeKey)).toEqual(named('After recovery'))
  expect(fetchMock).not.toHaveBeenCalled()
  act(changed)
  expect(subscription(socket)).toEqual({ type: 'subscribe', ...scope('4') })
})

it('does not drop the first live change after a shared assets ACK without an initial hint', () => {
  const { channels, switchSpace } = setup(true)
  const socket = open(channels)
  const resource = { kind: 'assets' } as const
  act(() => {
    socket.emitServer({ type: 'subscribed', resource, cursor: '0' })
    socket.emitServer({ type: 'event', resource, name: 'changed', data: {} })
  })
  switchSpace(id(3))
  // A grant can change while the new directory projection is in flight.
  act(() => socket.emitServer({ type: 'event', resource, name: 'changed', data: {} }))
  expect(subscription(socket)).toEqual({ type: 'subscribe', resource: { kind: 'space-tree', id: id(3) }, subscriptionId: clientId(4) })
})

it('only restarts the directory for assets resync, not an assets error', () => {
  const { channels } = setup()
  const socket = connect(channels)
  const resource = { kind: 'assets' } as const
  act(() => socket.emitServer({ type: 'error', resource, code: 'RESOURCE_NOT_SUBSCRIBED', message: 'Not subscribed' }))
  expect(subscription(socket)).toEqual({ type: 'subscribe', ...scope('2') })
  act(() => socket.emitServer({ type: 'resync', resource }))
  expect(subscription(socket)).toEqual({ type: 'subscribe', ...scope('3') })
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
  expect(query.getQueryData(spaceKeys.tree(id(3)))).toBeUndefined()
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
      type: 'error', ...(kind === 'directory' ? scope('2') : { resource: spaceResource }),
      code: 'RESOURCE_NOT_FOUND', message: 'Not found',
    })
  })
  expect(query.getQueryData(treeKey)).toBeUndefined()
  await act(async () => { resolveRead(response(named('Late HTTP'))) })
  expect(onAccessLost).toHaveBeenCalledOnce()
  expect(query.getQueryData(treeKey)).toBeUndefined()
})
