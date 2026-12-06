import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
import type { InteractionDTO } from '@/shared/api/generated/contracts'
import { StatusPanel } from './StatusPanel'

const interactionState = vi.hoisted(() => ({ items: [] as InteractionDTO[], removeItem: vi.fn() }))
vi.mock('@/features/thread/runtime/interactions/useInteractionsController', () => ({
  useInteractionsController: () => ({ items: interactionState.items, removeItem: interactionState.removeItem }),
}))
vi.mock('@/features/thread/runtime/interactions/InteractionCardBody', () => ({
  InteractionCardBody: ({ item }: { item: InteractionDTO }) => <div>Card: {item.type}</div>,
}))
vi.mock('@/features/thread/runtime/interactions/InteractionOwnerSource', () => ({
  InteractionOwnerSource: () => null,
}))

const json = (body: unknown) => new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } })
const thread = (threadId: string, status: string) => ({
  threadId, sessionId: 'session', name: threadId, headEntryId: 'head', status,
  currentActorId: null, version: 1, updatedAt: '2026-01-01T00:00:00Z',
})

describe('StatusPanel', () => {
  beforeEach(() => {
    setLocale('en-US')
    interactionState.items = []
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
      { type: 'LOCAL_QUESTION', interactionId: 'q', threadId: 'wait-thread', rootThreadId: 'waiting-thread' } as InteractionDTO,
      { type: 'ENVIRONMENT_WAIT', rootThreadId: 'running-thread' } as InteractionDTO,
    ]
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const onOpenThread = vi.fn()
    render(<QueryClientProvider client={query}><StatusPanel onOpenThread={onOpenThread} /></QueryClientProvider>)

    fireEvent.click(await screen.findByRole('button', { name: /running-thread/ }))
    expect(onOpenThread).toHaveBeenCalledWith('running-thread', 'session')
    expect(screen.getByRole('heading', { name: 'Waiting for me' })).toBeInTheDocument()
    expect(screen.getByText('Card: LOCAL_QUESTION')).toBeInTheDocument()
    expect(screen.queryByText('Card: ENVIRONMENT_WAIT')).not.toBeInTheDocument()
    expect(screen.getByRole('heading', { name: 'Failed' })).toBeInTheDocument()
    expect(screen.getByRole('heading', { name: 'Completed' })).toBeInTheDocument()
    query.clear()
  })
})
