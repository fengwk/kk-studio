import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ActiveThreadTree } from '@/features/thread/runtime/panes/ActiveThreadTree'
import { useActiveThreadTree } from '@/features/thread/runtime/queries/useActiveThreadTree'
import { ThreadNavigationContext } from '@/features/thread/runtime/panes/thread-navigation-context'
import { ApplicationEventProvider } from '@/platform/app-events'
import type { HarnessThreadTreeNodeDTO } from '@/shared/api/generated/contracts'
import { setLocale } from '@/shared/i18n'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'

const ROOT_ID = '00000000-0000-4000-8000-000000000001'
const WORKER_ID = '00000000-0000-4000-8000-000000000002'
const IDLE_ID = '00000000-0000-4000-8000-000000000003'
const EXIT_ID = '00000000-0000-4000-8000-000000000004'
const CURSOR = 'c'.repeat(64)

function treeNode(
  threadId: string,
  parentThreadId: string | null,
  active: boolean,
  name: string,
  status: 'RUNNING' | 'WAITING' | 'EXIT_PENDING' | 'IDLE' = active ? 'RUNNING' : 'IDLE',
  executionControl: 'RUNNABLE' | 'STOPPED' = 'RUNNABLE',
): HarnessThreadTreeNodeDTO {
  return {
    threadId,
    headEntryId: '10000000-0000-4000-8000-000000000001',
    version: '1',
    currentActorId: null,
    kind: parentThreadId == null ? 'USER' : 'SUBAGENT',
    parentThreadId,
    name,
    agentId: '00000000-0000-4000-8000-000000000021',
    agentName: 'assistant',
    driver: 'builtin',
    execution: {
      driver: 'builtin',
      settings: { modelId: '11111111-1111-4111-8111-111111111111', variant: 'default' },
      modelName: 'MiniMax',
    },
    modelName: 'MiniMax',
    variant: 'default',
    status,
    executionControl,
    turnCount: 1,
    toolCallCount: 0,
    outcome: null,
    updatedAt: 1774958400000,
  }
}

function TreeHarness({ threadId, currentThreadId }: { threadId: string; currentThreadId?: string }) {
  const tree = useActiveThreadTree(threadId)
  return <ActiveThreadTree tree={tree} currentThreadId={currentThreadId} />
}

function renderTree(threadId: string, currentThreadId?: string, onOpenThread = vi.fn()) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const sockets = new FakeApplicationEventChannelHarness()
  const view = render(
    <QueryClientProvider client={queryClient}>
      <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
        <ThreadNavigationContext.Provider value={onOpenThread}>
          <TreeHarness threadId={threadId} currentThreadId={currentThreadId} />
        </ThreadNavigationContext.Provider>
      </ApplicationEventProvider>
    </QueryClientProvider>,
  )
  return { ...view, queryClient, sockets, onOpenThread }
}

async function openTreeSubscription(sockets: FakeApplicationEventChannelHarness, threadId: string) {
  const socket = sockets.openLatest()
  await waitFor(() => expect(socket.sentMessages()).toEqual([
    { type: 'subscribe', resource: { kind: 'thread-tree', id: threadId } },
  ]))
  return socket
}

function emitAckAndSnapshot(
  socket: ReturnType<FakeApplicationEventChannelHarness['openLatest']>,
  threadId: string,
  nodes: HarnessThreadTreeNodeDTO[],
) {
  const resource = { kind: 'thread-tree', id: threadId } as const
  act(() => {
    socket.emitServer({ type: 'subscribed', resource, cursor: CURSOR })
    socket.emitServer({
      type: 'event', resource, name: 'snapshot', cursor: CURSOR, data: { nodes },
    })
  })
}

function initialTree() {
  return [
    treeNode(ROOT_ID, null, false, 'root'),
    treeNode(WORKER_ID, ROOT_ID, true, 'worker'),
  ]
}

beforeEach(() => setLocale('zh-CN'))

describe('ActiveThreadTree', () => {
  it('subscribes immediately by the requested bound thread and renders the WS baseline', async () => {
    const { sockets, queryClient } = renderTree(ROOT_ID)
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(document.querySelector('.thread-widget-panel')).toBeNull()

    const socket = await openTreeSubscription(sockets, ROOT_ID)
    const nodes = initialTree()
    emitAckAndSnapshot(socket, ROOT_ID, nodes)

    const link = await screen.findByRole('button', { name: /worker/ })
    expect(link).toHaveTextContent('轮次：1 · 工具：0')
    expect(queryClient.getQueryData(['threads', 'tree', ROOT_ID])).toEqual(nodes)
    expect(socket.sentMessages()).toEqual([
      { type: 'subscribe', resource: { kind: 'thread-tree', id: ROOT_ID } },
    ])
  })

  it('subscribes by a bound child ID and accepts the server-resolved execution-root snapshot', async () => {
    const { sockets, queryClient } = renderTree(WORKER_ID, WORKER_ID)
    const socket = await openTreeSubscription(sockets, WORKER_ID)
    const worker = {
      ...treeNode(WORKER_ID, ROOT_ID, true, 'main'),
      agentId: '00000000-0000-4000-8000-000000000022',
      agentName: 'Explorer',
      turnCount: 7,
      toolCallCount: 12,
    }
    const nodes = [
      treeNode(ROOT_ID, null, false, 'root'),
      worker,
      { ...treeNode(IDLE_ID, WORKER_ID, true, 'review'), agentId: '00000000-0000-4000-8000-000000000023', agentName: 'Reviewer', status: 'WAITING' as const },
    ]
    emitAckAndSnapshot(socket, WORKER_ID, nodes)

    const link = await screen.findByRole('button', { name: /Explorer/ })
    expect(link).toHaveTextContent('轮次：7 · 工具：12')
    expect(screen.getByRole('button', { name: /Reviewer/ })).toBeInTheDocument()
    expect(link.closest('li')).toHaveAttribute('aria-current', 'true')
    expect(queryClient.getQueryData(['threads', 'tree', WORKER_ID])).toEqual(nodes)
    expect(queryClient.getQueryData(['threads', 'tree', ROOT_ID])).toBeUndefined()
  })

  it('keeps active rows when a malformed snapshot is rejected', async () => {
    const { sockets } = renderTree(ROOT_ID)
    const socket = await openTreeSubscription(sockets, ROOT_ID)
    emitAckAndSnapshot(socket, ROOT_ID, initialTree())
    await screen.findByRole('button', { name: /worker/ })

    const conflicting = [
      ...initialTree(),
      { ...treeNode(WORKER_ID, ROOT_ID, true, 'conflict'), turnCount: 99 },
    ]
    act(() => socket.emitServer({
      type: 'event', resource: { kind: 'thread-tree', id: ROOT_ID }, name: 'snapshot',
      cursor: 'd'.repeat(64), data: { nodes: conflicting },
    }))

    expect(await screen.findByRole('alert')).toHaveTextContent('刷新失败')
    expect(screen.getByRole('button', { name: /worker/ })).toHaveTextContent('轮次：1')
  })

  it('stays hidden with no active descendants and recovers explicitly over WS', async () => {
    const { container, sockets } = renderTree(ROOT_ID)
    const socket = await openTreeSubscription(sockets, ROOT_ID)
    emitAckAndSnapshot(socket, ROOT_ID, [
      treeNode(ROOT_ID, null, true, 'root'),
      treeNode(IDLE_ID, ROOT_ID, false, 'idle-child'),
    ])
    await waitFor(() => expect(container.querySelector('.thread-widget-panel')).toBeNull())
    expect(socket.sentMessages()).toEqual([
      { type: 'subscribe', resource: { kind: 'thread-tree', id: ROOT_ID } },
    ])

    act(() => socket.emitServer({
      type: 'error', resource: { kind: 'thread-tree', id: ROOT_ID },
      code: 'TREE_SNAPSHOT_FAILED', message: 'snapshot failed',
    }))
    expect(await screen.findByRole('alert')).toHaveTextContent('Agent 关系刷新失败')
    fireEvent.click(screen.getByRole('button', { name: '重试' }))
    expect(socket.sentMessages().at(-1)).toEqual({
      type: 'refresh', resource: { kind: 'thread-tree', id: ROOT_ID },
    })
    const restored = [treeNode(ROOT_ID, null, false, 'root'), treeNode(WORKER_ID, ROOT_ID, true, 'worker')]
    act(() => socket.emitServer({
      type: 'event', resource: { kind: 'thread-tree', id: ROOT_ID }, name: 'snapshot',
      cursor: 'e'.repeat(64), data: { nodes: restored },
    }))
    expect(await screen.findByRole('button', { name: /worker/ })).toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it('intercepts row clicks through the pane navigation provider', async () => {
    const observe = vi.fn()
    const { sockets } = renderTree(ROOT_ID, WORKER_ID, observe)
    const socket = await openTreeSubscription(sockets, ROOT_ID)
    emitAckAndSnapshot(socket, ROOT_ID, initialTree())
    const button = await screen.findByRole('button', { name: /worker/ })
    expect(button.closest('li')).toHaveAttribute('aria-current', 'true')
    fireEvent.click(button)
    expect(observe).toHaveBeenCalledWith(WORKER_ID)
  })

  it('renders running, waiting, stopped, and exit-pending states accessibly', async () => {
    const { sockets } = renderTree(ROOT_ID)
    const socket = await openTreeSubscription(sockets, ROOT_ID)
    emitAckAndSnapshot(socket, ROOT_ID, [
      treeNode(ROOT_ID, null, false, 'root'),
      treeNode(WORKER_ID, ROOT_ID, true, 'running-worker', 'RUNNING', 'STOPPED'),
      treeNode(IDLE_ID, ROOT_ID, true, 'waiting-worker', 'WAITING'),
      treeNode(EXIT_ID, ROOT_ID, true, 'closing-worker', 'EXIT_PENDING'),
    ])

    const running = await screen.findByRole('button', { name: /running-worker/ })
    const runningStatus = running.querySelector('.thread-tree-status')
    expect(runningStatus).toHaveTextContent('')
    expect(runningStatus).toHaveAttribute('aria-label', '运行中')
    expect(runningStatus).toHaveClass('is-running')
    expect(running.querySelector('.thread-tree-control.is-stopped')).toHaveTextContent('已停止')

    const waitingStatus = screen.getByRole('button', { name: /waiting-worker/ }).querySelector('.thread-tree-status')
    expect(waitingStatus).toHaveTextContent('')
    expect(waitingStatus).toHaveAttribute('aria-label', '等待异步结果')
    expect(waitingStatus).toHaveClass('is-waiting')
    const exitStatus = screen.getByRole('button', { name: /closing-worker/ }).querySelector('.thread-tree-status')
    expect(exitStatus).toHaveAttribute('aria-label', '等待退出确认')
    expect(exitStatus?.querySelector('svg')).not.toHaveClass('thread-tree-status-running-icon')
  })

  it('suppresses false COMPLETED outcomes on active nodes', async () => {
    const { sockets } = renderTree(ROOT_ID)
    const socket = await openTreeSubscription(sockets, ROOT_ID)
    const worker = { ...treeNode(WORKER_ID, ROOT_ID, true, 'worker'), outcome: 'COMPLETED' as const }
    emitAckAndSnapshot(socket, ROOT_ID, [treeNode(ROOT_ID, null, false, 'root'), worker])

    const link = await screen.findByRole('button', { name: /worker/ })
    expect(link.querySelector('.thread-tree-status')).toHaveAttribute('aria-label', '运行中')
    expect(link).not.toHaveTextContent('已完成')
  })
})
