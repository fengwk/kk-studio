import { QueryClient, QueryClientProvider, focusManager } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
import type { InteractionDTO } from '@/shared/api/generated/contracts'
import { StatusPanel } from './StatusPanel'

const interactionState = vi.hoisted(() => ({
  items: [] as InteractionDTO[], hasMore: false, isFetchingMore: false,
  loadMore: vi.fn(), removeItem: vi.fn(),
}))
vi.mock('@/features/thread/runtime/interactions/useInteractionsController', () => ({
  useInteractionsController: () => ({ ...interactionState }),
}))
vi.mock('@/features/thread/runtime/interactions/InteractionCardBody', () => ({
  InteractionCardBody: ({ item }: { item: InteractionDTO }) => <div>Card: {item.type}</div>,
}))

const json = (body: unknown) => new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } })
const space = { id: 'other-space', title: 'Other space', version: '1', treeVersion: '1' }
const source = { kind: 'CHAT_SPACE', id: space.id, title: 'Chat space', link: `/spaces/${space.id}` }
const thread = (threadId: string, status: string) => ({
  threadId, sessionId: 'session', name: threadId, headEntryId: 'head', status,
  chatSpaceId: space.id, chatSpaceName: space.title,
  currentActorId: 'actor', version: '1', updatedAt: 1767225600000,
})

describe('StatusPanel', () => {
  beforeEach(() => {
    setLocale('en-US')
    vi.unstubAllGlobals()
    interactionState.items = []
    interactionState.hasMore = false
    interactionState.isFetchingMore = false
    interactionState.loadMore.mockClear()
    interactionState.removeItem.mockClear()
  })

  it('groups recent actor threads, opens a selected thread and renders actionable waits but not environment waits', async () => {
    const fetchMock = vi.fn<typeof fetch>(async () => json([
      thread('running-thread', 'RUNNING'),
      thread('failed-thread', 'FAILED'),
      thread('done-thread', 'COMPLETED'),
      thread('waiting-thread', 'RUNNING'),
    ]))
    vi.stubGlobal('fetch', fetchMock)
    interactionState.items = [
      { type: 'LOCAL_QUESTION', interactionId: 'q', threadId: 'wait-thread', source, rootThreadId: 'waiting-thread' } as InteractionDTO,
      { type: 'ENVIRONMENT_WAIT', rootThreadId: 'running-thread' } as InteractionDTO,
    ]
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const onOpenThread = vi.fn()
    render(<QueryClientProvider client={query}><StatusPanel spaces={[space]} onOpenThread={onOpenThread} /></QueryClientProvider>)

    const runningRow = await screen.findByRole('button', { name: /running-thread/ })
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

  it('offers a retry from the error state and disables refresh while retrying', async () => {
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
    expect(screen.getByRole('button', { name: 'Refresh status' })).toBeDisabled()

    await act(async () => { resolveRetry(json([])) })
    expect(await screen.findByText('Nothing needs your attention right now.')).toBeInTheDocument()
    query.clear()
  })

  it('refreshes on demand and disables the refresh control while the request is in flight', async () => {
    let resolveRefresh!: (response: Response) => void
    const fetchMock = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(json([]))
      .mockImplementationOnce(() => new Promise(resolve => { resolveRefresh = resolve }))
    vi.stubGlobal('fetch', fetchMock)
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    render(<QueryClientProvider client={query}><StatusPanel spaces={[space]} onOpenThread={vi.fn()} /></QueryClientProvider>)

    const refresh = screen.getByRole('button', { name: 'Refresh status' })
    await waitFor(() => expect(refresh).toBeEnabled())
    expect(fetchMock).toHaveBeenCalledTimes(1)
    fireEvent.click(refresh)
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(2))
    expect(refresh).toBeDisabled()
    await act(async () => { resolveRefresh(json([])) })
    await waitFor(() => expect(refresh).toBeEnabled())
    query.clear()
  })

  it('refetches stale status when refocused and when the panel remounts', async () => {
    const fetchMock = vi.fn<typeof fetch>(async () => json([]))
    vi.stubGlobal('fetch', fetchMock)
    const query = new QueryClient({ defaultOptions: { queries: { retry: false, refetchOnWindowFocus: false } } })
    const panel = () => <QueryClientProvider client={query}><StatusPanel spaces={[space]} onOpenThread={vi.fn()} /></QueryClientProvider>
    const view = render(panel())
    await screen.findByText('Nothing needs your attention right now.')
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(1))

    act(() => { focusManager.setFocused(false) })
    act(() => { focusManager.setFocused(true) })
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(2))

    view.unmount()
    render(panel())
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(3))
    query.clear()
  })

  it('loads another actionable-interaction page and disables pagination while loading', async () => {
    const fetchMock = vi.fn<typeof fetch>(async () => json([]))
    vi.stubGlobal('fetch', fetchMock)
    interactionState.items = [
      { type: 'LOCAL_QUESTION', interactionId: 'q', threadId: 'wait-thread', source, rootThreadId: 'root' } as InteractionDTO,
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
