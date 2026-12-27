import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import type { ReactNode } from 'react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { HarnessThreadTreeNodeDTO } from '@/shared/api/generated/contracts'
import { ApplicationEventProvider } from '@/platform/app-events'
import { useResourceSync } from '@/platform/app-events/useResourceSync'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { ActiveThreadTree } from '../panes/ActiveThreadTree'
import { useActiveThreadTree } from './useActiveThreadTree'

const transport = vi.fn()
let environmentsChanged = 0
const ROOT = '00000000-0000-4000-8000-000000000001'
const CHILD = '00000000-0000-4000-8000-000000000002'
const OTHER_ROOT = '00000000-0000-4000-8000-000000000003'
const CURSOR_1 = '1'.repeat(64)
const CURSOR_2 = '2'.repeat(64)
const CURSOR_3 = '3'.repeat(64)
const resource = { kind: 'thread-tree', id: CHILD } as const

function node(threadId: string, parentThreadId: string | null): HarnessThreadTreeNodeDTO {
  return {
    threadId,
    kind: parentThreadId == null ? 'USER' : 'SUBAGENT',
    parentThreadId,
    name: 'main',
    agentId: '00000000-0000-4000-8000-000000000020',
    agentName: 'Explorer',
    driver: 'builtin',
    execution: null,
    modelName: null,
    variant: null,
    updatedAt: 1774958400.125,
    executionControl: 'RUNNABLE',
    status: 'RUNNING',
    turnCount: 3,
    toolCallCount: 5,
    outcome: null,
  }
}
const initial = [node(ROOT, null), node(CHILD, ROOT)]

function response(nodes: unknown[]) {
  return new Response(JSON.stringify(nodes), { headers: { 'Content-Type': 'application/json' } })
}
function ActiveTree() {
  const tree = useActiveThreadTree(CHILD)
  return (
    <>
      <ActiveThreadTree tree={tree} currentThreadId={CHILD} />
      <button onClick={tree.refetch}>refresh tree</button>
      <output data-testid="tree-state">{tree.isError ? 'error' : tree.isLoading ? 'loading' : `ready:${tree.activeCount}`}</output>
    </>
  )
}
function EnvironmentsHint() {
  useResourceSync({ kind: 'environments' }, {
    sync: () => {},
    syncOnSubscribed: false,
    onEvent: () => { environmentsChanged += 1 },
  })
  return null
}
function BoundActiveTree({ threadId }: { threadId: string | null }) {
  const tree = useActiveThreadTree(threadId)
  return threadId == null ? null : <ActiveThreadTree tree={tree} currentThreadId={threadId} />
}
function eventHost(client: QueryClient, sockets: FakeApplicationEventChannelHarness) {
  return (children: ReactNode) => (
    <QueryClientProvider client={client}>
      <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
        {children}
      </ApplicationEventProvider>
    </QueryClientProvider>
  )
}
async function findChildRow(): Promise<HTMLElement> {
  const row = await screen.findByRole('listitem')
  expect(row).toHaveAttribute('data-thread-id', CHILD)
  return row
}
function renderActiveTree({ withEnvironmentsHint = false }: { withEnvironmentsHint?: boolean } = {}) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const sockets = new FakeApplicationEventChannelHarness()
  render(eventHost(client, sockets)(
    <>
      <ActiveTree />
      {withEnvironmentsHint ? <EnvironmentsHint /> : null}
    </>,
  ))
  return { client, sockets }
}
function subscribe(socket: ReturnType<FakeApplicationEventChannelHarness['openLatest']>) {
  act(() => socket.emitServer({ type: 'subscribed', resource, cursor: CURSOR_1 }))
}
function snapshot(
  socket: ReturnType<FakeApplicationEventChannelHarness['openLatest']>,
  nodes: HarnessThreadTreeNodeDTO[],
  cursor = CURSOR_2,
) {
  act(() => socket.emitServer({ type: 'event', resource, name: 'snapshot', cursor, data: { nodes } }))
}
async function prime(socket: ReturnType<FakeApplicationEventChannelHarness['openLatest']>, nodes = initial) {
  subscribe(socket)
  snapshot(socket, nodes)
  await findChildRow()
}

describe('execution tree transport contract', () => {
  beforeEach(() => {
    transport.mockReset()
    vi.stubGlobal('fetch', transport)
  })
  afterEach(() => {
    vi.useRealTimers()
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
  })

  it('cold-subscribes immediately by the bound child ID and waits for the server snapshot', async () => {
    const { client, sockets } = renderActiveTree()
    expect(screen.getByTestId('tree-state')).toHaveTextContent('loading')
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toEqual([
      { type: 'subscribe', resource },
    ]))
    expect(transport).not.toHaveBeenCalled()
    expect(client.getQueryData(['threads', 'tree', CHILD])).toBeUndefined()

    subscribe(socket)
    expect(transport).not.toHaveBeenCalled()
    snapshot(socket, initial)
    await findChildRow()
    expect(screen.getByRole('listitem')).toHaveTextContent('轮次：3 · 工具：5')
    expect(screen.getByTestId('tree-state')).toHaveTextContent('ready')
    expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(initial)
    expect(transport).not.toHaveBeenCalled()
  })

  it.each([
    ['empty', []],
    ['foreign', [node(ROOT, null)]],
    ['wrong root', [node(OTHER_ROOT, null), node(CHILD, OTHER_ROOT)]],
  ])('rejects a %s snapshot without replacing the current tree', async (_, badNodes) => {
    const { client, sockets } = renderActiveTree()
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource }]))
    subscribe(socket)
    snapshot(socket, initial)
    await findChildRow()
    snapshot(socket, badNodes as HarnessThreadTreeNodeDTO[], CURSOR_3)
    await screen.findByRole('alert')
    expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(initial)
    expect(transport).not.toHaveBeenCalled()
  })

  it('uses ACK cursor for explicit refresh and applies the returned snapshot without HTTP', async () => {
    const { client, sockets } = renderActiveTree()
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource }]))
    await prime(socket)
    fireEvent.click(screen.getByRole('button', { name: 'refresh tree' }))
    expect(socket.sentMessages()).toEqual([
      { type: 'subscribe', resource },
      { type: 'refresh', resource },
    ])
    const pushed = [node(ROOT, null), { ...node(CHILD, ROOT), name: 'pushed latest' }]
    snapshot(socket, pushed, CURSOR_3)
    await waitFor(() => expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(pushed))
    expect(screen.getByRole('listitem')).toHaveTextContent('pushed latest')
    expect(transport).not.toHaveBeenCalled()
  })

  it('rejects an invalid-scope snapshot and leaves a prior valid tree untouched', async () => {
    const { client, sockets } = renderActiveTree()
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource }]))
    await prime(socket)
    snapshot(socket, [node(OTHER_ROOT, null), node(CHILD, OTHER_ROOT)], CURSOR_3)
    await screen.findByRole('alert')
    expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(initial)
    expect(transport).not.toHaveBeenCalled()
  })

  it.each(['TREE_SNAPSHOT_FAILED', 'RESOURCE_NOT_FOUND'])('reports %s and recovers on explicit WS refresh', async (code) => {
    const { client, sockets } = renderActiveTree()
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource }]))
    await prime(socket)
    act(() => socket.emitServer({ type: 'error', resource, code, message: 'snapshot failed' }))
    await screen.findByRole('alert')
    expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(initial)
    expect(transport).not.toHaveBeenCalled()
    fireEvent.click(screen.getByRole('button', { name: 'refresh tree' }))
    expect(socket.sentMessages().at(-1)).toEqual(code === 'RESOURCE_NOT_FOUND'
      ? { type: 'subscribe', resource, afterTreeCursor: CURSOR_2 }
      : { type: 'refresh', resource })
    snapshot(socket, initial, CURSOR_3)
    await waitFor(() => expect(screen.queryByRole('alert')).not.toBeInTheDocument())
  })

  it('reconnects with the cached tree cursor and accepts the resumed snapshot without HTTP', async () => {
    const { client, sockets } = renderActiveTree()
    let socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource }]))
    await prime(socket)
    vi.useFakeTimers()
    vi.spyOn(Math, 'random').mockReturnValue(0)
    act(() => socket.fail())
    await act(async () => { vi.advanceTimersByTime(500); await Promise.resolve() })
    socket = sockets.openLatest()
    expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource, afterTreeCursor: CURSOR_2 }])
    subscribe(socket)
    const recovered = [node(ROOT, null), { ...node(CHILD, ROOT), name: 'reconnected' }]
    snapshot(socket, recovered, CURSOR_3)
    expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(recovered)
    expect(transport).not.toHaveBeenCalled()
  })

  it('lets the user retry a rejected gap refresh and resumes deltas on the new baseline', async () => {
    const { client, sockets } = renderActiveTree()
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource }]))
    await prime(socket)
    act(() => socket.emitServer({
      type: 'event', resource, name: 'delta', cursor: CURSOR_3,
      data: { fromCursor: CURSOR_1, nodes: initial, removedThreadIds: [] },
    }))
    await waitFor(() => expect(socket.sentMessages().at(-1)).toEqual({ type: 'refresh', resource }))
    act(() => socket.emitServer({ type: 'error', resource, code: 'TREE_SNAPSHOT_FAILED', message: 'busy' }))
    const alert = await screen.findByRole('alert')
    expect(socket.sentMessages()).toHaveLength(2)
    expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(initial)
    fireEvent.click(within(alert).getByRole('button'))
    expect(socket.sentMessages()).toHaveLength(3)
    expect(socket.sentMessages().at(-1)).toEqual({ type: 'refresh', resource })
    snapshot(socket, initial, CURSOR_3)
    await waitFor(() => expect(screen.queryByRole('alert')).not.toBeInTheDocument())
    expect(screen.getByTestId('tree-state')).toHaveTextContent('ready:1')
    const updated = { ...node(CHILD, ROOT), status: 'IDLE' } as const
    act(() => socket.emitServer({
      type: 'event', resource, name: 'delta', cursor: '4'.repeat(64),
      data: { fromCursor: CURSOR_3, nodes: [updated], removedThreadIds: [] },
    }))
    await waitFor(() => expect(screen.getByTestId('tree-state')).toHaveTextContent('ready:0'))
    expect(socket.sentMessages()).toHaveLength(3)
    expect(transport).not.toHaveBeenCalled()
  })

  it('keeps the tree current through 60 seconds of idle while heartbeats keep the socket healthy', async () => {
    const { client, sockets } = renderActiveTree()
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource }]))
    await prime(socket)
    vi.useFakeTimers()
    act(() => socket.emitServer({
      type: 'connected', eventNodeId: ROOT, connectionId: CHILD, heartbeatIntervalMillis: '10000',
    }))
    const live = [node(ROOT, null), { ...node(CHILD, ROOT), name: 'still current', status: 'IDLE' as const }]
    act(() => socket.emitServer({
      type: 'event', resource, name: 'delta', cursor: CURSOR_3,
      data: { fromCursor: CURSOR_2, nodes: live, removedThreadIds: [] },
    }))
    expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(live)
    expect(screen.getByTestId('tree-state')).toHaveTextContent('ready:1')
    expect(screen.queryByRole('listitem', { name: /still current/ })).not.toBeInTheDocument()
    await act(async () => {
      for (let elapsed = 0; elapsed < 60000; elapsed += 10000) {
        vi.advanceTimersByTime(10000)
        socket.emitServer({ type: 'heartbeat' })
        await Promise.resolve()
      }
    })
    expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(live)
    expect(screen.getByTestId('tree-state')).toHaveTextContent('ready:0')
    expect(screen.queryByRole('listitem')).not.toBeInTheDocument()
    expect(transport).not.toHaveBeenCalled()
    expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource }])
  })

  it('reads an oversized snapshot-ref over HTTP once and accepts later live snapshots', async () => {
    const { client, sockets } = renderActiveTree()
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource }]))
    await prime(socket)
    const oversized = [node(ROOT, null), { ...node(CHILD, ROOT), name: 'oversized' }]
    transport.mockResolvedValueOnce(response(oversized))
    act(() => socket.emitServer({ type: 'snapshot-ref', resource }))
    await waitFor(() => expect(transport).toHaveBeenCalledTimes(1))
    await waitFor(() => expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(oversized))
    expect(transport.mock.calls[0][0]).toBe(`/api/harness/threads/${CHILD}/tree`)
    const live = [node(ROOT, null), { ...node(CHILD, ROOT), name: 'live after overflow' }]
    snapshot(socket, live, CURSOR_3)
    await waitFor(() => expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(live))
    expect(transport).toHaveBeenCalledTimes(1)
  })

  it('coalesces repeated overflow notices into one trailing read', async () => {
    const { client, sockets } = renderActiveTree()
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource }]))
    await prime(socket)
    let resolveFirst!: (response: Response) => void
    transport.mockImplementationOnce(() => new Promise<Response>(resolve => { resolveFirst = resolve }))
    const notice = { type: 'snapshot-ref', resource } as const
    act(() => socket.emitServer(notice))
    await waitFor(() => expect(transport).toHaveBeenCalledTimes(1))
    act(() => { socket.emitServer(notice); socket.emitServer(notice) })
    expect(transport).toHaveBeenCalledTimes(1)
    const trailing = [node(ROOT, null), { ...node(CHILD, ROOT), name: 'trailing' }]
    transport.mockResolvedValueOnce(response(trailing))
    await act(async () => { resolveFirst(response(initial)); await Promise.resolve() })
    await waitFor(() => expect(transport).toHaveBeenCalledTimes(2))
    await waitFor(() => expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(trailing))
  })

  it('fences an in-flight overflow read when a newer live snapshot arrives', async () => {
    const { client, sockets } = renderActiveTree()
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource }]))
    await prime(socket)
    let resolveRead!: (response: Response) => void
    transport.mockImplementationOnce(() => new Promise<Response>(resolve => { resolveRead = resolve }))
    act(() => socket.emitServer({ type: 'snapshot-ref', resource }))
    await waitFor(() => expect(transport).toHaveBeenCalledTimes(1))
    const live = [node(ROOT, null), { ...node(CHILD, ROOT), name: 'live wins' }]
    snapshot(socket, live, CURSOR_3)
    await waitFor(() => expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(live))
    await act(async () => { resolveRead(response([node(ROOT, null), { ...node(CHILD, ROOT), name: 'stale' }])); await Promise.resolve() })
    expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(live)
    expect(transport).toHaveBeenCalledTimes(1)
  })

  it('fences an old overflow read at a new subscribe ACK before the next snapshot-ref', async () => {
    const { client, sockets } = renderActiveTree()
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource }]))
    await prime(socket)
    let resolveOld!: (response: Response) => void
    transport.mockImplementationOnce(() => new Promise<Response>(resolve => { resolveOld = resolve }))
    act(() => socket.emitServer({ type: 'snapshot-ref', resource }))
    await waitFor(() => expect(transport).toHaveBeenCalledTimes(1))

    const current = [node(ROOT, null), { ...node(CHILD, ROOT), name: 'new subscription' }]
    transport.mockResolvedValueOnce(response(current))
    act(() => {
      socket.emitServer({ type: 'subscribed', resource, cursor: CURSOR_3 })
      socket.emitServer({ type: 'snapshot-ref', resource })
    })
    await waitFor(() => expect(transport).toHaveBeenCalledTimes(2))
    await waitFor(() => expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(current))
    await act(async () => { resolveOld(new Response('late failure', { status: 500 })); await Promise.resolve() })
    expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(current)
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it('reports a failed overflow read, then recovers from an explicit server snapshot', async () => {
    const { client, sockets } = renderActiveTree()
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource }]))
    await prime(socket)
    transport.mockResolvedValueOnce(new Response('boom', { status: 503 }))
    act(() => socket.emitServer({ type: 'snapshot-ref', resource }))
    await screen.findByRole('alert')
    expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(initial)
    expect(transport).toHaveBeenCalledTimes(1)
    fireEvent.click(screen.getByRole('button', { name: 'refresh tree' }))
    expect(socket.sentMessages().at(-1)).toEqual({ type: 'refresh', resource })
    const recovered = [node(ROOT, null), { ...node(CHILD, ROOT), name: 'recovered' }]
    snapshot(socket, recovered, CURSOR_3)
    await waitFor(() => expect(screen.queryByRole('alert')).not.toBeInTheDocument())
    expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(recovered)
  })

  it('keeps another resource healthy during tree overflow recovery', async () => {
    environmentsChanged = 0
    const { client, sockets } = renderActiveTree({ withEnvironmentsHint: true })
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toHaveLength(2))
    await prime(socket)
    const oversized = [node(ROOT, null), { ...node(CHILD, ROOT), name: 'oversized shared' }]
    transport.mockResolvedValueOnce(response(oversized))
    act(() => socket.emitServer({ type: 'snapshot-ref', resource }))
    await waitFor(() => expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(oversized))
    act(() => socket.emitServer({ type: 'event', resource: { kind: 'environments' }, name: 'changed', data: {} }))
    expect(environmentsChanged).toBe(1)
    const live = [node(ROOT, null), { ...node(CHILD, ROOT), name: 'live shared' }]
    snapshot(socket, live, CURSOR_3)
    await waitFor(() => expect(client.getQueryData(['threads', 'tree', CHILD])).toEqual(live))
    expect(transport).toHaveBeenCalledTimes(1)
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it('resubscribes only to the newly bound target after target changes', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const sockets = new FakeApplicationEventChannelHarness()
    const host = eventHost(client, sockets)
    const { rerender } = render(host(<BoundActiveTree threadId={CHILD} />))
    const first = sockets.openLatest()
    await waitFor(() => expect(first.sentMessages()).toEqual([{ type: 'subscribe', resource }]))
    subscribe(first)
    snapshot(first, initial)
    await findChildRow()
    rerender(host(<BoundActiveTree threadId={null} />))
    rerender(host(<BoundActiveTree threadId={OTHER_ROOT} />))
    const second = sockets.latest
    expect(second).not.toBeNull()
    const otherResource = { kind: 'thread-tree', id: OTHER_ROOT } as const
    await waitFor(() => expect(second!.sentMessages()).toContainEqual({ type: 'subscribe', resource: otherResource }))
    expect(transport).not.toHaveBeenCalled()
  })
})
