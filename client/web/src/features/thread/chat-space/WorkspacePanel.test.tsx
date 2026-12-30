import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { chatSpaceKeys } from '@/features/chat-space/queries'
import { setLocale } from '@/shared/i18n'
import { WorkspacePanel } from './WorkspacePanel'
import { IdeWorkspaceContext, type VsCodeTarget } from '@/features/environment/ide/ide-workspace-context'
import { parseIdeTabIntent } from '@/features/environment/ide/ide-tab-link'

type Status = { mode: 'MANAGED' | 'EXISTING'; cwd: string; commit: string | null; unavailableReason: string | null; rebuildable: boolean }

function setup(initial: Status, rebuilt?: Status) {
  const state = { current: initial as Status, rebuilt: rebuilt ?? initial, failReads: false, postGate: undefined as Promise<void> | undefined }
  const calls: { path: string; method: string; body?: unknown }[] = []
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = new URL(String(input), 'http://localhost')
    const method = init?.method ?? 'GET'
    const body = init?.body ? JSON.parse(String(init.body)) : undefined
    calls.push({ path: url.pathname, method, ...(body !== undefined ? { body } : {}) })
    if (method === 'POST' && url.pathname.endsWith('/workspace/rebuild')) {
      if (state.postGate) await state.postGate
      state.current = state.rebuilt
      return Response.json(state.current)
    }
    if (method === 'GET' && url.pathname.endsWith('/workspace')) {
      if (state.failReads) return Response.json({ title: 'Unavailable' }, { status: 503, headers: { 'Content-Type': 'application/problem+json' } })
      return Response.json(state.current)
    }
    throw new Error(`Unexpected request: ${method} ${url.pathname}`)
  }))
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  type PanelProps = Parameters<typeof WorkspacePanel>[0]
  const element = (props: Partial<PanelProps> & { workspace?: React.ContextType<typeof IdeWorkspaceContext> } = {}) =>
    <QueryClientProvider client={client}>
      <IdeWorkspaceContext.Provider value={props.workspace ?? null}>
        <WorkspacePanel spaceId="space" threadId="thread" canRebuild {...props} />
      </IdeWorkspaceContext.Provider>
    </QueryClientProvider>
  const view = render(element())
  const pushStatus = async (next: Status) => {
    state.current = next
    await act(async () => { client.setQueryData(chatSpaceKeys.threadWorkspace('space', 'thread'), next) })
  }
  return { calls, state, client, pushStatus, rerender: (props: Parameters<typeof element>[0]) => view.rerender(element(props)) }
}

describe('WorkspacePanel', () => {
  beforeEach(() => setLocale('en-US'))
  afterEach(() => { cleanup(); vi.unstubAllGlobals(); vi.restoreAllMocks() })

  it('opens the live Thread workspace directory in a new pane or browser tab', async () => {
    const cwd = '/srv/projects/thread #1'
    const environmentId = 'a1000000-0000-4000-8000-000000000001'
    const target: VsCodeTarget = { kind: 'vscode', environmentId, viewId: 'view' }
    const resolveTarget = vi.fn(() => target)
    const openBeside = vi.fn()
    const openTab = vi.spyOn(window, 'open').mockImplementation(() => null)
    const view = setup({ mode: 'MANAGED', cwd, commit: null, unavailableReason: null, rebuildable: false })
    view.rerender({ fallbackCwd: '/stale', ide: { environmentId, open: vi.fn(), openBeside },
      workspace: { environments: [{ id: environmentId, name: 'Dev', status: 'READY' }], resolveTarget } as never })
    fireEvent.click(await screen.findByRole('button', { name: 'Open in new pane' }))
    expect(resolveTarget).toHaveBeenCalledWith(environmentId, cwd)
    expect(openBeside).toHaveBeenCalledWith(target)
    fireEvent.click(screen.getByRole('button', { name: 'Open in new browser tab' }))
    expect(parseIdeTabIntent(new URL(String(openTab.mock.calls[0]?.[0]), 'http://localhost').hash)).toEqual({ environmentId, directory: cwd })
  })

  it('shows cwd, mode and version without Git hashes, and rebuilds with fixed snapshot body only after confirmation', async () => {
    const { calls, state, client } = setup(
      { mode: 'MANAGED', cwd: '/srv/managed/root', commit: 'a'.repeat(40), unavailableReason: null, rebuildable: true },
      { mode: 'MANAGED', cwd: '/srv/managed/root', commit: 'b'.repeat(40), unavailableReason: null, rebuildable: true },
    )
    expect(await screen.findByText('/srv/managed/root')).toBeInTheDocument()
    expect(screen.getByText('Managed directory')).toBeInTheDocument()
    expect(screen.getByText('File version available')).toBeInTheDocument()
    expect(screen.queryByText(new RegExp('a'.repeat(40)))).not.toBeInTheDocument()

    const user = userEvent.setup()
    await user.click(screen.getByRole('button', { name: 'Rebuild baseline' }))
    const dialog = await screen.findByRole('dialog', { name: 'Rebuild workspace baseline?' })
    expect(calls.filter(call => call.method === 'POST')).toHaveLength(0)
    expect(within(dialog).getByText(/Earlier records are not rewritten/)).toHaveTextContent('/srv/managed/root')

    const postsBefore = calls.filter(call => call.method === 'POST').length
    expect(postsBefore).toBe(0)
    await user.click(within(dialog).getByRole('button', { name: 'Rebuild baseline' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    expect(calls.filter(call => call.method === 'POST')).toEqual([
      { path: '/api/chat-spaces/space/threads/thread/workspace/rebuild', method: 'POST', body: { confirm: true } },
    ])
    await waitFor(() => expect(calls.filter(call => call.method === 'GET').length).toBeGreaterThanOrEqual(2))
    expect(client.getQueryData(chatSpaceKeys.threadWorkspace('space', 'thread'))).toEqual(state.current)
  })

  it('shows rebuild only when rebuildable is true, canRebuild is true, and status is fresh (not failed/stale)', async () => {
    const healthy: Status = { mode: 'MANAGED', cwd: '/srv/managed', commit: null, unavailableReason: 'old baseline gone', rebuildable: false }
    const view = setup(healthy)
    expect(await screen.findByText('/srv/managed')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Rebuild baseline' })).not.toBeInTheDocument()

    // Even an existing commit does not make a branch rebuildable unless the server says so.
    await view.pushStatus({ ...healthy, commit: 'abc123', rebuildable: false })
    expect(screen.queryByRole('button', { name: 'Rebuild baseline' })).not.toBeInTheDocument()

    // Server opts in, but canRebuild=false suppresses the button; then refetch failure (stale data) suppresses it too.
    await view.pushStatus({ ...healthy, rebuildable: true })
    expect(await screen.findByRole('button', { name: 'Rebuild baseline' })).toBeEnabled()
    view.rerender({ canRebuild: false })
    expect(screen.queryByRole('button', { name: 'Rebuild baseline' })).not.toBeInTheDocument()
    view.rerender({ canRebuild: true })
    expect(await screen.findByRole('button', { name: 'Rebuild baseline' })).toBeEnabled()

    view.state.failReads = true
    await act(async () => { await view.client.invalidateQueries({ queryKey: chatSpaceKeys.threadWorkspace('space', 'thread') }) })
    await waitFor(() => expect(screen.queryByRole('button', { name: 'Rebuild baseline' })).not.toBeInTheDocument())
    expect(screen.getByText('Workspace status unavailable')).toBeInTheDocument()

    view.state.failReads = false
    fireEvent.click(screen.getByRole('button', { name: 'Retry workspace status' }))
    await waitFor(() => expect(screen.getByRole('button', { name: 'Rebuild baseline' })).toBeEnabled())
  })

  it('binds confirmation to space/thread/cwd snapshot, cancels on switch, and blocks duplicate confirm clicks', async () => {
    let release!: () => void
    const gate = new Promise<void>(resolve => { release = resolve })
    const view = setup({ mode: 'MANAGED', cwd: '/srv/one', commit: 'c1', unavailableReason: null, rebuildable: true })

    expect(await screen.findByRole('button', { name: 'Rebuild baseline' })).toBeEnabled()
    fireEvent.click(screen.getByRole('button', { name: 'Rebuild baseline' }))
    expect(await screen.findByRole('dialog', { name: 'Rebuild workspace baseline?' })).toBeInTheDocument()

    // Switching thread cancels the open confirmation permanently.
    view.rerender({ threadId: 'other-thread' })
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    expect(view.calls.filter(call => call.method === 'POST')).toHaveLength(0)

    // Switching cwd also cancels an open confirmation; returning to the old cwd must not reopen it.
    view.rerender({ threadId: 'thread' })
    fireEvent.click(await screen.findByRole('button', { name: 'Rebuild baseline' }))
    await screen.findByRole('dialog', { name: 'Rebuild workspace baseline?' })
    await view.pushStatus({ ...view.state.current, cwd: '/srv/two' })
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    await view.pushStatus({ ...view.state.current, cwd: '/srv/one' })
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(view.calls.filter(call => call.method === 'POST')).toHaveLength(0)

    // Rapid repeated clicks send exactly one POST while the first one is pending.
    await waitFor(() => expect(document.querySelector('.thread-workspace-cwd')).toHaveTextContent('/srv/one'))
    fireEvent.click(screen.getByRole('button', { name: 'Rebuild baseline' }))
    const dialog = await screen.findByRole('dialog', { name: 'Rebuild workspace baseline?' })
    const confirm = within(dialog).getByRole('button', { name: 'Rebuild baseline' })
    view.state.postGate = gate
    fireEvent.click(confirm)
    fireEvent.click(confirm)
    await waitFor(() => expect(view.calls.filter(call => call.method === 'POST')).toHaveLength(1))
    expect(confirm).toBeDisabled()
    // The pending POST still belongs to the first branch after navigation.
    const other = { ...view.state.current, cwd: '/srv/other', commit: 'other' }
    view.state.current = other
    view.state.rebuilt = { ...view.state.rebuilt, commit: 'rebuilt', rebuildable: false }
    view.rerender({ threadId: 'other-thread' })
    await screen.findByText('/srv/other')
    release()
    await waitFor(() => expect(view.client.isMutating()).toBe(0))
    expect(view.client.getQueryData(chatSpaceKeys.threadWorkspace('space', 'thread'))).toEqual(view.state.rebuilt)
    expect(view.client.getQueryData(chatSpaceKeys.threadWorkspace('space', 'other-thread'))).toEqual(other)
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(view.calls.filter(call => call.method === 'POST')).toEqual([
      { path: '/api/chat-spaces/space/threads/thread/workspace/rebuild', method: 'POST', body: { confirm: true } },
    ])
  })
})
