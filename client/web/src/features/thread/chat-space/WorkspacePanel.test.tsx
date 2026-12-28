import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
import { WorkspacePanel } from './WorkspacePanel'

function setup(initial: Record<string, unknown>, rebuilt?: Record<string, unknown>) {
  const calls: { path: string; method: string; body?: unknown }[] = []
  let current = initial
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = new URL(String(input), 'http://localhost')
    const method = init?.method ?? 'GET'
    const body = init?.body ? JSON.parse(String(init.body)) : undefined
    calls.push({ path: url.pathname, method, ...(body !== undefined ? { body } : {}) })
    if (method === 'POST' && url.pathname.endsWith('/workspace/rebuild')) {
      current = rebuilt ?? initial
      return Response.json(current)
    }
    if (method === 'GET' && url.pathname.endsWith('/workspace')) return Response.json(current)
    throw new Error(`Unexpected request: ${method} ${url.pathname}`)
  }))
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  render(<QueryClientProvider client={client}>
    <WorkspacePanel spaceId="space" threadId="thread" canRebuild />
  </QueryClientProvider>)
  return calls
}

describe('WorkspacePanel', () => {
  beforeEach(() => setLocale('en-US'))
  afterEach(() => { cleanup(); vi.unstubAllGlobals() })

  it('shows the real directory, managed status, and version availability without exposing Git hashes, and rebuilds only after confirmation', async () => {
    const calls = setup(
      { mode: 'MANAGED', cwd: '/srv/managed/root', commit: 'a'.repeat(40), unavailableReason: null },
      { mode: 'MANAGED', cwd: '/srv/managed/root', commit: 'b'.repeat(40), unavailableReason: null },
    )
    expect(await screen.findByText('/srv/managed/root')).toBeInTheDocument()
    expect(screen.getByText('Managed directory')).toBeInTheDocument()
    expect(screen.getByText('File version available')).toBeInTheDocument()
    expect(screen.queryByText(new RegExp('a'.repeat(40)))).not.toBeInTheDocument()

    const user = userEvent.setup()
    await user.click(screen.getByRole('button', { name: 'Rebuild baseline' }))
    const dialog = await screen.findByRole('dialog', { name: 'Rebuild workspace baseline?' })
    expect(calls.filter(call => call.method === 'POST')).toHaveLength(0)
    expect(within(dialog).getByText(/Earlier records are not rewritten/)).toBeInTheDocument()

    await user.click(within(dialog).getByRole('button', { name: 'Rebuild baseline' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    expect(calls.filter(call => call.method === 'POST')).toEqual([
      { path: '/api/chat-spaces/space/threads/thread/workspace/rebuild', method: 'POST', body: { confirm: true } },
    ])
    await waitFor(() => expect(calls.filter(call => call.method === 'GET').length).toBeGreaterThanOrEqual(2))
  })

  it('shows explicit unavailable reasons for managed directories and never offers Git rebuild for existing directories', async () => {
    const first = setup({ mode: 'MANAGED', cwd: '/srv/managed', commit: null, unavailableReason: 'Git metadata is missing' })
    expect(await screen.findByText('Git metadata is missing')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Rebuild baseline' })).toBeEnabled()
    expect(first).toHaveLength(1)

    cleanup()
    setup({ mode: 'EXISTING', cwd: '/shared/project', commit: null, unavailableReason: null })
    expect(await screen.findByText('/shared/project')).toBeInTheDocument()
    expect(screen.getByText('Existing directory')).toBeInTheDocument()
    expect(screen.getByText('File versions not tracked')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Rebuild baseline' })).not.toBeInTheDocument()
  })
})
