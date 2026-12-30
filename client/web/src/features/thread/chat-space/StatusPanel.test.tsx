import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
import type { InteractionDTO } from '@/shared/api/generated/contracts'
import type { ApplicationEventManager } from '@/platform/app-events/manager'
import { StatusPanel } from './StatusPanel'

type Listener = Parameters<ApplicationEventManager['subscribe']>[1]
const listeners = new Map<string, Listener>()
const events = {
  subscribe(resource: { kind: string }, listener: Listener) {
    listeners.set(resource.kind, listener)
    return () => { listeners.delete(resource.kind) }
  },
}
vi.mock('@/platform/app-events', () => ({ useApplicationEvents: () => events }))

const interactionState = vi.hoisted(() => ({
  items: [] as InteractionDTO[], hasMore: false, isFetchingMore: false,
  loadMore: vi.fn(), removeItem: vi.fn(), refresh: vi.fn(),
}))
vi.mock('@/features/thread/runtime/interactions/useInteractionsController', () => ({
  useInteractionsController: () => ({ ...interactionState }),
}))
vi.mock('@/features/thread/runtime/interactions/InteractionCardBody', () => ({
  InteractionCardBody: ({ item }: { item: InteractionDTO }) => <div>Card: {item.type}</div>,
}))

const json = (body: unknown) => new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } })
const space = { id: 'other-space', title: 'Other space', ownerUserId: 'u-test', version: '1' }
const thread = (threadId: string, status: string, outcome: 'COMPLETED' | 'FAILED' | 'STOPPED' | 'CANCELLED' | null = null) => ({
  threadId, name: threadId, status,
  chatSpaceId: space.id, chatSpaceName: space.title,
  currentActorId: status === 'IDLE' ? null : 'actor', updatedAt: 1767225600000,
  lastExecution: outcome == null ? null : {
    turnStartEntryId: `${threadId}-start`, endEntryId: `${threadId}-end`, outcome, endedAt: 1767225600000,
  },
})

describe('StatusPanel', () => {
  beforeEach(() => {
    setLocale('en-US')
    vi.unstubAllGlobals()
    interactionState.items = []
    interactionState.hasMore = false
    interactionState.isFetchingMore = false
    interactionState.refresh.mockClear()
    interactionState.loadMore.mockClear()
    interactionState.removeItem.mockClear()
  })

  it('groups recent actor threads, opens a selected thread and renders actionable waits but not environment waits', async () => {
    const fetchMock = vi.fn<typeof fetch>(async () => json([
      thread('running-thread', 'RUNNING'),
      thread('failed-thread', 'IDLE', 'FAILED'),
      thread('done-thread', 'IDLE', 'COMPLETED'),
      thread('waiting-thread', 'RUNNING'),
    ]))
    vi.stubGlobal('fetch', fetchMock)
    interactionState.items = [
      { type: 'LOCAL_QUESTION', interactionId: 'q', threadId: 'wait-thread', spaceId: space.id, rootThreadId: 'waiting-thread' } as InteractionDTO,
      { type: 'ENVIRONMENT_WAIT', rootThreadId: 'running-thread' } as InteractionDTO,
    ]
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const onOpenThread = vi.fn()
    render(<QueryClientProvider client={query}><StatusPanel spaces={[space]} onOpenThread={onOpenThread} /></QueryClientProvider>)

    const runningRow = await screen.findByRole('button', { name: /running-thread/ })
    expect(screen.queryByRole('heading', { name: 'Status' })).not.toBeInTheDocument()
    const runningGroup = screen.getByRole('button', { name: 'Running' })
    fireEvent.click(runningGroup)
    expect(runningGroup).toHaveAttribute('aria-expanded', 'false')
    expect(runningRow).not.toBeVisible()
    expect(screen.getByRole('button', { name: /failed-thread/ })).toBeVisible()
    fireEvent.click(runningGroup)
    fireEvent.click(runningRow)
    // Status rows identify the destination space; a child interaction opens its execution root.
    expect(runningRow).toHaveTextContent('Other space')
    expect(onOpenThread).toHaveBeenCalledWith(space.id, 'running-thread')
    fireEvent.click(screen.getByRole('button', { name: 'Other space' }))
    expect(onOpenThread).toHaveBeenLastCalledWith(space.id, 'waiting-thread')
    const time = runningRow.querySelector('time')!
    expect(time).toHaveAttribute('datetime', '2026-01-01T00:00:00.000Z')
    expect(time.textContent).toMatch(/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}$/)
    expect(screen.getByRole('heading', { name: 'Waiting for me' })).toBeInTheDocument()
    expect(screen.getByText('Card: LOCAL_QUESTION')).toBeInTheDocument()
    expect(screen.queryByText('Card: ENVIRONMENT_WAIT')).not.toBeInTheDocument()
    expect(screen.getByRole('heading', { name: 'Failed' })).toBeInTheDocument()
    expect(screen.getByRole('heading', { name: 'Completed' })).toBeInTheDocument()
    expect(fetchMock).toHaveBeenCalledWith('/api/harness/actor-threads', expect.any(Object))
    query.clear()
  })

  it('separates four-state runtime status from nullable last own turn outcome', async () => {
    vi.stubGlobal('fetch', vi.fn<typeof fetch>(async () => json([
      thread('active-old-fail', 'RUNNING', 'FAILED'),
      thread('exit-pending', 'EXIT_PENDING', 'COMPLETED'),
      thread('stopped-turn', 'IDLE', 'STOPPED'),
      thread('cancelled-turn', 'IDLE', 'CANCELLED'),
      thread('no-history', 'IDLE'),
      thread('completed', 'IDLE', 'COMPLETED'),
    ])))
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    render(<QueryClientProvider client={query}><StatusPanel spaces={[space]} onOpenThread={vi.fn()} /></QueryClientProvider>)

    await screen.findByRole('button', { name: /active-old-fail/ })
    const group = (name: string) => screen.getByRole('heading', { name }).closest('section')!
    expect(within(group('Running')).getByRole('button', { name: /active-old-fail/ })).toBeVisible()
    expect(within(group('Running')).getByRole('button', { name: /exit-pending/ })).toBeVisible()
    expect(within(group('Failed')).queryByRole('button', { name: /active-old-fail/ })).toBeNull()
    expect(within(group('Completed')).queryByRole('button', { name: /exit-pending/ })).toBeNull()
    for (const id of ['stopped-turn', 'cancelled-turn', 'no-history']) {
      expect(within(group('Idle')).getByRole('button', { name: new RegExp(id) })).toBeVisible()
    }
    expect(within(group('Completed')).getByRole('button', { name: /completed/ })).toBeVisible()
    query.clear()
  })

  // Empty groups stay expanded too, and Completed sits above Failed.
  it('starts with every group expanded in waiting, running, completed, failed order', async () => {
    vi.stubGlobal('fetch', vi.fn<typeof fetch>(async () => json([])))
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    render(<QueryClientProvider client={query}><StatusPanel spaces={[space]} onOpenThread={vi.fn()} /></QueryClientProvider>)

    await screen.findByRole('button', { name: 'Completed' })
    const groups = screen.getAllByRole('heading').map(heading => heading.textContent?.replace(/\d+$/, ''))
    expect(groups).toEqual(['Waiting for me', 'Running', 'Completed', 'Failed'])
    for (const name of ['Waiting for me', 'Running', 'Completed', 'Failed']) {
      expect(screen.getByRole('button', { name })).toHaveAttribute('aria-expanded', 'true')
    }
    query.clear()
  })

  it('keeps waits actionable and pageable when thread status fails', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('offline')))
    interactionState.items = [
      { type: 'LOCAL_QUESTION', interactionId: 'q', threadId: 'child', spaceId: space.id, rootThreadId: 'root' } as InteractionDTO,
    ]
    interactionState.hasMore = true
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const open = vi.fn()
    render(<QueryClientProvider client={query}><StatusPanel spaces={[space]} onOpenThread={open} /></QueryClientProvider>)
    expect(await screen.findByRole('alert')).toHaveTextContent('Status is unavailable')
    expect(screen.getByText('Card: LOCAL_QUESTION')).toBeVisible()
    fireEvent.click(screen.getByRole('button', { name: 'Other space' }))
    expect(open).toHaveBeenCalledWith(space.id, 'root')
    fireEvent.click(screen.getByRole('button', { name: 'Load more' }))
    expect(interactionState.loadMore).toHaveBeenCalledOnce()
    query.clear()
  })

  it('offers a retry only when the initial status read fails', async () => {
    let resolveRetry!: (response: Response) => void
    const fetchMock = vi.fn<typeof fetch>()
      .mockRejectedValueOnce(new Error('network unavailable'))
      .mockImplementationOnce(() => new Promise(resolve => { resolveRetry = resolve }))
    vi.stubGlobal('fetch', fetchMock)
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    render(<QueryClientProvider client={query}><StatusPanel spaces={[space]} onOpenThread={vi.fn()} /></QueryClientProvider>)

    expect(await screen.findByRole('alert')).toHaveTextContent('Status is unavailable')
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(2))
    expect(screen.queryByRole('button', { name: 'Retry' })).not.toBeInTheDocument()

    await act(async () => { resolveRetry(json([])) })
    expect(await screen.findByRole('heading', { name: 'Completed' })).toBeVisible()
    expect(await screen.findByText('Nothing needs your attention right now.')).toBeInTheDocument()
    query.clear()
  })

  it('catches a change during the initial read, then recovers the latest state on reconnect', async () => {
    let finishInitial!: (response: Response) => void
    const fetchMock = vi.fn<typeof fetch>()
      .mockImplementationOnce(() => new Promise(resolve => { finishInitial = resolve }))
      .mockResolvedValueOnce(json([thread('analysis', 'RUNNING')]))
      .mockResolvedValueOnce(json([thread('analysis', 'IDLE', 'COMPLETED')]))
    vi.stubGlobal('fetch', fetchMock)
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    render(<QueryClientProvider client={query}><StatusPanel spaces={[space]} onOpenThread={vi.fn()} /></QueryClientProvider>)
    const events = listeners.get('actor-threads')!
    act(() => { events.onEvent?.('changed', {}, undefined) })
    await act(async () => { finishInitial(json([])) })
    await waitFor(() => expect(screen.getByRole('button', { name: 'Running' })).toHaveTextContent('1'))
    expect(screen.queryByRole('button', { name: 'Refresh status' })).not.toBeInTheDocument()

    act(() => { events.onSubscribed?.('0') })
    await waitFor(() => expect(screen.getByRole('button', { name: 'Completed' })).toHaveTextContent('1'))
    expect(screen.getByRole('button', { name: 'Running' })).toHaveTextContent('0')
    query.clear()
  })

  it('rereads both lists when space access changes, including removal of the last visible row', async () => {
    vi.stubGlobal('fetch', vi.fn<typeof fetch>()
      .mockResolvedValueOnce(json([thread('former-thread', 'RUNNING')]))
      .mockResolvedValueOnce(json([])))
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    render(<QueryClientProvider client={query}><StatusPanel spaces={[space]} onOpenThread={vi.fn()} /></QueryClientProvider>)
    await screen.findByRole('button', { name: /former-thread/ })
    act(() => { listeners.get('chat-spaces')!.onEvent?.('changed', {}, undefined) })
    await waitFor(() => expect(screen.queryByRole('button', { name: /former-thread/ })).not.toBeInTheDocument())
    expect(interactionState.refresh).toHaveBeenCalledOnce()
    query.clear()
  })

  it('includes actionable waits across spaces while keeping the running thread accessible', async () => {
    vi.stubGlobal('fetch', vi.fn<typeof fetch>(async () => json([thread('root', 'WAITING')])))
    interactionState.items = [
      { type: 'LOCAL_QUESTION', interactionId: 'q', threadId: 'child', spaceId: space.id, rootThreadId: 'root' } as InteractionDTO,
      { type: 'INPUT', toolInvocationId: 'i', threadId: 'active', spaceId: 'active', rootThreadId: 'active' } as InteractionDTO,
    ]
    const query = new QueryClient()
    const onOpenThread = vi.fn()
    render(<QueryClientProvider client={query}><StatusPanel spaces={[space, { ...space, id: 'active', title: 'Active space' }]}
      onOpenThread={onOpenThread} /></QueryClientProvider>)
    expect(await screen.findByText('Card: INPUT')).toBeVisible()
    expect(screen.getByText('Card: LOCAL_QUESTION')).toBeVisible()
    fireEvent.click(screen.getByRole('button', { name: 'Active space' }))
    expect(onOpenThread).toHaveBeenCalledWith('active', 'active')
    fireEvent.click(await screen.findByRole('button', { name: /root/ }))
    expect(onOpenThread).toHaveBeenCalledWith(space.id, 'root')
    query.clear()
  })

  it('falls back to the default space label when the interaction space is not loaded', async () => {
    vi.stubGlobal('fetch', vi.fn<typeof fetch>(async () => json([])))
    interactionState.items = [
      { type: 'LOCAL_QUESTION', interactionId: 'q', threadId: 'wait-thread', spaceId: 'missing-space', rootThreadId: 'missing-root' } as InteractionDTO,
    ]
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const onOpenThread = vi.fn()
    render(<QueryClientProvider client={query}><StatusPanel spaces={[space]} onOpenThread={onOpenThread} /></QueryClientProvider>)

    const button = await screen.findByRole('button', { name: 'Chat Space' })
    fireEvent.click(button)
    expect(onOpenThread).toHaveBeenCalledWith('missing-space', 'missing-root')
    query.clear()
  })

  it('loads another actionable-interaction page and disables pagination while loading', async () => {
    const fetchMock = vi.fn<typeof fetch>(async () => json([]))
    vi.stubGlobal('fetch', fetchMock)
    interactionState.items = [
      { type: 'LOCAL_QUESTION', interactionId: 'q', threadId: 'wait-thread', spaceId: space.id, rootThreadId: 'root' } as InteractionDTO,
    ]
    interactionState.hasMore = true
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const onOpenThread = vi.fn()
    const panel = () => <QueryClientProvider client={query}><StatusPanel spaces={[space]} onOpenThread={onOpenThread} /></QueryClientProvider>
    const view = render(panel())

    const loadMore = await screen.findByRole('button', { name: 'Load more' })
    expect(loadMore).toBeEnabled()
    fireEvent.click(loadMore)
    expect(interactionState.loadMore).toHaveBeenCalledOnce()

    interactionState.isFetchingMore = true
    view.rerender(panel())
    expect(screen.getByRole('button', { name: 'Load more' })).toBeDisabled()
    query.clear()
  })
})
