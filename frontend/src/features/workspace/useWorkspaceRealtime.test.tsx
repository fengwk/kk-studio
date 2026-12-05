import { QueryClient, QueryClientProvider, useQuery } from '@tanstack/react-query'
import { act, cleanup, render } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import type { WorkspaceThreadDTO, WorkspaceTreeDTO } from '@/shared/api/generated/contracts'
import { ApplicationEventProvider } from '@/shared/app-events'
import { queryKeys } from '@/shared/lib/query-keys'
import { FakeApplicationEventChannelHarness, type FakeApplicationEventChannel } from '@/test-support/fake-event-channel'
import { workspaceKeys } from './queries'
import { useWorkspaceRealtime } from './useWorkspaceRealtime'
import { workspaceTreeQuery } from './workspace-tree-query'

const id = (n: number) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`
const resource = { kind: 'workspace', id: id(1) } as const
const key = workspaceKeys.tree(resource.id)
const treeVersion = '9007199254740993'
const threadVersion = '9007199254741000'
const main: WorkspaceThreadDTO = { id: id(5), title: 'Main', version: threadVersion, state: 'IDLE', reason: null, lastActivityAt: 1 }
const spare: WorkspaceThreadDTO = { ...main, id: id(6), title: 'Spare' }
const other: WorkspaceThreadDTO = { ...main, id: id(10), title: 'Other' }
const snapshot: WorkspaceTreeDTO = { treeVersion, folders: [
  { id: id(2), name: 'Root', resources: [], children: [
    { id: id(3), name: 'Nested', children: [], resources: [{ kind: 'SESSION', id: id(4), title: 'Session', threads: [main, spare] }] },
  ] },
  { id: id(7), name: 'Other', children: [], resources: [{ kind: 'SESSION', id: id(11), title: 'Other session', threads: [other] }] },
] }
const threads = (tree: WorkspaceTreeDTO) => tree.folders[0].children[0].resources[0].threads!
const json = (tree: WorkspaceTreeDTO) => new Response(JSON.stringify(tree), { headers: { 'Content-Type': 'application/json' } })
const tick = (ms = 0) => act(async () => { await vi.advanceTimersByTimeAsync(ms) })

function emitThread(socket: FakeApplicationEventChannel, thread: WorkspaceThreadDTO, version = treeVersion) {
  socket.emitServer({ type: 'event', resource, name: 'threads', data: { change: 'threads', treeVersion: version, thread } })
}

async function setup(paneThreads: WorkspaceThreadDTO[] = []) {
  vi.useFakeTimers()
  const sockets = new FakeApplicationEventChannelHarness()
  const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const get = vi.fn(async () => json(snapshot))
  vi.stubGlobal('fetch', get)
  function Workspace() {
    useWorkspaceRealtime(resource.id)
    useQuery(workspaceTreeQuery(query, resource.id))
    return null
  }
  // Model open panes as active observers of their own snapshot queries.
  function PaneSnapshot({ threadId }: { threadId: string }) {
    useQuery({
      queryKey: queryKeys.threads.snapshot(threadId),
      initialData: { threadId },
      staleTime: Infinity,
      queryFn: async () => {
        await fetch(`/api/harness/threads/${threadId}`)
        return { threadId }
      },
    })
    return null
  }
  render(<QueryClientProvider client={query}>
    <ApplicationEventProvider channelFactory={sockets.factory}>
      <Workspace />
      {paneThreads.map(({ id }) => <PaneSnapshot key={id} threadId={id} />)}
    </ApplicationEventProvider>
  </QueryClientProvider>)
  const connect = async () => {
    const socket = sockets.latest!
    act(() => {
      socket.open()
      socket.emitServer({ type: 'connected', eventNodeId: id(8), connectionId: id(8 + sockets.channels.length), heartbeatIntervalMillis: '60000' })
      expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource }])
      socket.emitServer({ type: 'subscribed', resource, cursor: '0' })
    })
    await tick()
    return socket
  }
  await tick()
  const socket = await connect()
  const tree = () => query.getQueryData<WorkspaceTreeDTO>(key)!
  expect(tree()).toEqual(snapshot)
  get.mockClear()
  return { query, get, tree, socket, sockets, connect }
}

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

it('replaces one row across a large version jump without refetching the tree or two unrelated panes', async () => {
  const { query, socket, get, tree } = await setup([spare, other])
  const before = tree()
  const paneKeys = [spare, other].map(thread => queryKeys.threads.snapshot(thread.id))
  const beforePanes = paneKeys.map(key => query.getQueryState(key))
  // A complete row can replace the cached row even across a jump of 18 versions.
  const running = { ...main, state: 'RUNNING', version: '9007199254741018' } as const
  act(() => emitThread(socket, running))
  const patched = tree()
  expect(threads(patched)[0]).toEqual(running)
  expect(threads(patched)[1]).toBe(threads(before)[1])
  expect(patched.folders[1]).toBe(before.folders[1])

  act(() => {
    emitThread(socket, running)
    emitThread(socket, main)
    emitThread(socket, { ...running, state: 'FAILED' }, '9007199254740992')
    socket.emitServer({ type: 'event', resource, name: 'tree', data: { treeVersion } })
    socket.emitServer({ type: 'event', resource, name: 'tree', data: { treeVersion: '9007199254740992' } })
  })
  expect(tree()).toBe(patched)

  // A private descendant can change activity and then state without advancing the public root version.
  act(() => emitThread(socket, { ...running, lastActivityAt: 2 }))
  expect(threads(tree())[0]).toEqual({ ...running, lastActivityAt: 2 })
  act(() => emitThread(socket, { ...running, state: 'NEEDS_YOU', lastActivityAt: 2 }))
  await tick(500)
  expect(threads(tree())[0]).toEqual({ ...running, state: 'NEEDS_YOU', lastActivityAt: 2 })
  paneKeys.forEach((key, i) => expect(query.getQueryState(key)).toBe(beforePanes[i]))
  expect(get).not.toHaveBeenCalled()
})

it('keeps a same-version state patch applied during an older local refresh', async () => {
  const { query, socket, get, tree } = await setup()
  let respond!: (response: Response) => void
  get.mockImplementationOnce(() => new Promise(resolve => { respond = resolve }))
  const refresh = query.invalidateQueries({ queryKey: key, exact: true })
  act(() => emitThread(socket, { ...main, state: 'NEEDS_YOU' }))
  await act(async () => { respond(json(snapshot)); await refresh })
  expect(threads(tree())[0].state).toBe('NEEDS_YOU')
  expect(get).toHaveBeenCalledTimes(1)
})

it('joins a local topology refresh, then fully reconciles updates missed while disconnected', async () => {
  const { query, socket, get, tree, sockets, connect } = await setup()
  const next = { ...snapshot, treeVersion: '9007199254740994' }
  let respond!: (response: Response) => void
  get.mockImplementationOnce(() => new Promise(resolve => { respond = resolve }))
  const refresh = query.invalidateQueries({ queryKey: key, exact: true })
  act(() => {
    socket.emitServer({ type: 'event', resource, name: 'tree', data: { treeVersion: next.treeVersion } })
    emitThread(socket, main, next.treeVersion)
  })
  await tick(500)
  await act(async () => { respond(json(next)); await refresh })
  expect(tree().treeVersion).toBe(next.treeVersion)
  expect(get).toHaveBeenCalledTimes(1)

  // Simulate a commit with no delivered frame before the first reconnect ACK.
  get.mockResolvedValueOnce(json({ ...next, folders: [next.folders[0]] }))
  act(() => socket.closeWith())
  await tick(500)
  expect(sockets.channels).toHaveLength(2)
  await connect()
  expect(tree().folders).toHaveLength(1)
  expect(get).toHaveBeenCalledTimes(2)
})

it('recovers the full tree when a row event arrives without a structure baseline', async () => {
  const { query, socket, get, tree } = await setup()
  act(() => query.getQueryCache().find({ queryKey: key, exact: true })!.reset())
  expect(query.getQueryData(key)).toBeUndefined()
  act(() => emitThread(socket, main))
  expect(query.getQueryData(key)).toBeUndefined()
  await tick(500)
  expect(get).toHaveBeenCalledTimes(1)
  expect(tree()).toEqual(snapshot)
})

it.each([
  ['missing row', { ...main, id: id(99) }, treeVersion],
  ['ahead of the cached structure', main, '9007199254740994'],
] as const)('coalesces duplicate recovery hints for %s into one read', async (_, thread, version) => {
  const { socket, get } = await setup()
  act(() => {
    emitThread(socket, thread, version)
    emitThread(socket, thread, version)
  })
  await tick(500)
  expect(get).toHaveBeenCalledTimes(1)
})
