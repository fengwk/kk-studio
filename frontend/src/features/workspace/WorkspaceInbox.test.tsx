import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApplicationEventProvider } from '@/shared/app-events'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { setLocale } from '@/shared/i18n'
import { WorkspaceInbox } from './WorkspaceInbox'

const id = (suffix: number) => `10000000-0000-4000-8000-${String(suffix).padStart(12, '0')}`
const spaceA = id(1), spaceB = id(2), rootA = id(11), rootB = id(12), bgRoot = id(13)

describe('WorkspaceInbox', () => {
  beforeEach(() => {
    setLocale('en-US')
    vi.stubGlobal('fetch', vi.fn())
  })
  afterEach(() => {
    setLocale('zh-CN')
    vi.unstubAllGlobals()
  })

  it('deduplicates roots, excludes ENVIRONMENT_WAIT, refreshes via WebSocket and opens target space thread', async () => {
    let phase = 1
    vi.mocked(fetch).mockImplementation(async (input) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === '/api/harness/interactions') {
        expect(url.searchParams.has('rootThreadId')).toBe(false)
        if (phase === 1 && !url.searchParams.get('cursor')) {
          return new Response(JSON.stringify({
            items: [
              {
                type: 'ENVIRONMENT_WAIT',
                rootThreadId: id(99),
                environmentId: id(98),
                environmentName: 'dev',
                waitingCount: 1,
                createdAt: 99,
                source: { kind: 'WORKSPACE', id: spaceA, title: 'Studio' },
              },
              {
                type: 'INPUT',
                toolInvocationId: id(21),
                threadId: rootA,
                rootThreadId: rootA,
                sessionId: id(31),
                toolCallId: 'c1',
                toolName: 'question',
                argumentsJson: '{}',
                createdAt: 10,
                source: { kind: 'WORKSPACE', id: spaceA, title: 'Studio' },
              },
            ],
            nextCursor: 'next-page',
            total: 3,
          }), { headers: { 'Content-Type': 'application/json' } })
        }
        if (phase === 1 && url.searchParams.get('cursor') === 'next-page') {
          return new Response(JSON.stringify({
            items: [
              {
                type: 'APPROVAL',
                toolInvocationId: id(22),
                threadId: rootA,
                rootThreadId: rootA,
                sessionId: id(31),
                toolCallId: 'c2',
                toolName: 'shell',
                argumentsJson: '{}',
                queuedSameFileCount: 0,
                createdAt: 20,
                source: { kind: 'WORKSPACE', id: spaceA, title: 'Studio' },
              },
              {
                type: 'INPUT',
                toolInvocationId: id(23),
                threadId: bgRoot,
                rootThreadId: bgRoot,
                sessionId: id(33),
                toolCallId: 'c3',
                toolName: 'question',
                argumentsJson: '{}',
                createdAt: 50,
                source: { kind: 'AGENT_TASK', id: id(40), title: '' },
              },
            ],
            nextCursor: null,
            total: 3,
          }), { headers: { 'Content-Type': 'application/json' } })
        }
        return new Response(JSON.stringify({
          items: [
            {
              type: 'INPUT',
              toolInvocationId: id(24),
              threadId: rootB,
              rootThreadId: rootB,
              sessionId: id(32),
              toolCallId: 'c4',
              toolName: 'question',
              argumentsJson: '{}',
              createdAt: 60,
              source: { kind: 'WORKSPACE', id: spaceB, title: 'Support' },
            },
          ],
          nextCursor: null,
          total: 1,
        }), { headers: { 'Content-Type': 'application/json' } })
      }
      if (url.pathname === `/api/workspaces/${spaceB}/threads/${rootB}`) {
        return new Response(JSON.stringify({
          sessionId: id(32),
          sessionTitle: 'Incident',
          folderId: id(50),
          title: 'Root cause thread',
          state: 'NEEDS_YOU',
          version: '0',
        }), { headers: { 'Content-Type': 'application/json' } })
      }
      return new Response('{}', { status: 404 })
    })

    const sockets = new FakeApplicationEventChannelHarness()
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const onOpen = vi.fn()
    const inbox = (ids: string[]) => <QueryClientProvider client={client}>
      <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
        <WorkspaceInbox userId="user-1" spaces={ids.map(id => ({ id }))} onOpen={onOpen} />
      </ApplicationEventProvider>
    </QueryClientProvider>
    const view = render(inbox([spaceA, spaceB]))

    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toContainEqual({ type: 'subscribe', resource: { kind: 'interactions' } }))

    // Initial badge shows 2 deduplicated roots (rootA + bgRoot), excluding ENVIRONMENT_WAIT
    const trigger = await screen.findByRole('button', { name: 'Pending interactions' })
    await waitFor(() => expect(trigger).toHaveTextContent('2'))

    // WS changed refreshes the list
    phase = 2
    act(() => {
      socket.emitServer({ type: 'subscribed', resource: { kind: 'interactions' }, cursor: '0' })
      socket.emitServer({
        type: 'event',
        resource: { kind: 'interactions' },
        name: 'changed',
        data: { rootThreadId: rootB },
      })
    })

    await waitFor(() => expect(trigger).toHaveTextContent('1'))
    fireEvent.click(trigger)
    const item = await screen.findByRole('button', { name: /Root cause thread/ })
    expect(item).toHaveTextContent('Support')
    fireEvent.click(item)
    expect(onOpen).toHaveBeenCalledWith(spaceB, rootB)

    // Revoking another assigned Workspace removes its rows immediately, even if an Inbox reply still includes them.
    fireEvent.click(trigger)
    view.rerender(inbox([spaceA]))
    expect(screen.queryByRole('button', { name: /Support/ })).not.toBeInTheDocument()
    expect(await screen.findByText('No pending interactions')).toBeInTheDocument()
    await waitFor(() => expect(client.getQueryCache().findAll({ queryKey: ['workspace-inbox', 'user-1', [spaceA, spaceB]] })).toEqual([]))
  })

  it('shows loading, error, empty, disabled non-space rows, and closes on Escape or outside pointerdown', async () => {
    let resolvePending!: (res: Response) => void
    vi.mocked(fetch).mockImplementationOnce(() => new Promise(resolve => { resolvePending = resolve }))

    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const onOpen = vi.fn()
    render(
      <QueryClientProvider client={client}>
        <ApplicationEventProvider url="ws://test/ws/client" channelFactory={new FakeApplicationEventChannelHarness().factory}>
          <WorkspaceInbox userId="user-2" spaces={[]} onOpen={onOpen} />
        </ApplicationEventProvider>
      </QueryClientProvider>,
    )

    const trigger = screen.getByRole('button', { name: 'Pending interactions' })
    fireEvent.click(trigger)
    expect(screen.getByText('Loading workspace')).toBeInTheDocument()

    // Escape closes popup and returns focus
    const region = screen.getByRole('region', { name: 'Pending interactions' })
    fireEvent.keyDown(region, { key: 'Escape' })
    expect(screen.queryByRole('region', { name: 'Pending interactions' })).toBeNull()
    expect(trigger).toHaveFocus()

    // Resolve with empty list
    resolvePending(new Response(JSON.stringify({ items: [], nextCursor: null, total: 0 }), { headers: { 'Content-Type': 'application/json' } }))
    fireEvent.click(trigger)
    expect(await screen.findByText('No pending interactions')).toBeInTheDocument()

    // Outside pointerdown dismisses
    fireEvent.pointerDown(document.body)
    expect(screen.queryByRole('region', { name: 'Pending interactions' })).toBeNull()

    // Agent-task item is disabled without inventing a Workspace placement
    vi.mocked(fetch).mockResolvedValueOnce(new Response(JSON.stringify({
      items: [{
        type: 'INPUT',
        toolInvocationId: id(90),
        threadId: bgRoot,
        rootThreadId: bgRoot,
        sessionId: id(91),
        toolCallId: 'c9',
        toolName: 'question',
        argumentsJson: '{}',
        createdAt: 100,
        source: { kind: 'AGENT_TASK', id: id(92), title: '' },
      }],
      nextCursor: null,
      total: 1,
    }), { headers: { 'Content-Type': 'application/json' } }))
    await client.invalidateQueries({ queryKey: ['workspace-inbox', 'user-2'] })
    fireEvent.click(trigger)
    const bgRow = await screen.findByRole('button', { name: /Background task/ })
    expect(bgRow).toBeDisabled()

    // Error state on fresh query without prior data
    vi.mocked(fetch).mockResolvedValueOnce(new Response(JSON.stringify({ detail: 'fail' }), { status: 500, headers: { 'Content-Type': 'application/problem+json' } }))
    await client.resetQueries({ queryKey: ['workspace-inbox', 'user-2'] })
    expect(await screen.findByText('Request failed')).toBeInTheDocument()
  })
})
