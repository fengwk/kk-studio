import { QueryClient, QueryClientProvider, useQuery, useQueryClient } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { createMemoryRouter, RouterProvider } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import App from '@/app/App'
import { AppProviders } from '@/app/providers'
import { WorkspaceRoute } from '@/app/WorkspaceRoute'
import { AccountContext } from '@/features/account/account-context'
import { restoreComposerDraft, storeComposerDraft } from '@/features/thread/composer/composer-draft'
import { createTextPart } from '@/features/thread/composer/composer-parts'
import { serializePaneState } from '@/features/workspace/panes/usePaneState'
import { workspaceKeys } from '@/features/workspace/queries'
import type { WorkspaceDTO } from '@/shared/api/generated/contracts'
import { sessionExpiry } from '@/shared/api/session-expiry'
import { ApplicationEventProvider } from '@/shared/app-events'
import { setLocale } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import { FakeApplicationEventChannel, FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'

const id = (n: number) => `780cbbd3-a765-45df-aec6-${String(n).padStart(12, '0')}`
const first = id(1), recent = id(2), thread = id(3), canvas = id(4), blob = id(5)
const listResource = { kind: 'workspaces' } as const
const listChanged = { type: 'event', resource: listResource, name: 'changed', data: { change: 'workspaces' } } as const
const workspaceResource = { kind: 'workspace', id: first } as const
const debug = queryKeys.threads.modelRequestDebug(thread)
let scopedClient: QueryClient | undefined
let debugSignal: AbortSignal | undefined
let completeDebug: ((value: string) => void) | undefined

// Probe the pane boundary with domain keys, including a response that ignores cancellation.
vi.mock('@/features/thread/workspace', async importOriginal => ({ ...await importOriginal<object>(), ThreadPaneRenderer: function Probe() {
  scopedClient = useQueryClient()
  const snapshot = useQuery({ queryKey: queryKeys.threads.snapshot(thread), queryFn: async () => 'Old thread content', staleTime: Infinity })
  const late = useQuery({ queryKey: debug, queryFn: ({ signal }) => {
    debugSignal = signal
    return new Promise<string>(resolve => { completeDebug = resolve })
  } })
  return <div>{snapshot.data}{late.data}</div>
} }))
vi.mock('@/features/canvas/CanvasWorkbench', () => ({ CanvasWorkbench: function Probe() {
  const snapshot = useQuery({ queryKey: queryKeys.studio.canvas(canvas), queryFn: async () => 'Old canvas content' })
  const attachment = useQuery({ queryKey: queryKeys.studio.canvasResourcePreview(canvas, blob), queryFn: async () => 'Old signed URL' })
  return <div>{snapshot.data}{attachment.data}</div>
} }))

const json = (body: unknown) => new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } })
const summary = (id: string, title: string): WorkspaceDTO => ({ id, title, version: '0', defaultYoloEnabled: false })

function renderApp(path: string, channels = new FakeApplicationEventChannelHarness()) {
  const router = createMemoryRouter([{
    path: '*',
    element: <AppProviders channelFactory={channels.factory}><App /></AppProviders>,
  }], { initialEntries: [path] })
  render(<RouterProvider router={router} />)
  return router
}

function fakeChannels() {
  return new FakeApplicationEventChannelHarness()
}

function connect(socket: FakeApplicationEventChannel, connectionId = recent) {
  act(() => {
    socket.open()
    socket.emitServer({ type: 'connected', eventNodeId: first, connectionId, heartbeatIntervalMillis: '60000' })
    expect(socket.sentMessages()).toContainEqual({ type: 'subscribe', resource: listResource })
    socket.emitServer({ type: 'subscribed', resource: listResource, cursor: '0' })
  })
}

describe('workspace routes', () => {
  let spaces: WorkspaceDTO[]
  let role: 'ADMIN' | 'USER'
  let tree: unknown
  beforeEach(() => {
    localStorage.clear()
    setLocale('en-US')
    scopedClient = undefined
    debugSignal = undefined
    completeDebug = undefined
    role = 'USER'
    tree = { treeVersion: '0', folders: [] }
    spaces = [summary(first, 'First'), summary(recent, 'Recent')]
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path === '/api/auth/me') return json({ id: 'member', username: 'member', role, profile: {} })
      if (path === '/api/workspaces') return json(spaces)
      if (path === `/api/workspaces/${first}/tree`) return json(tree)
      if (path === `/api/workspaces/${recent}/tree`) return json({ treeVersion: '0', folders: [] })
      if (path === `/api/workspaces/${first}/threads/${thread}`) return json({ id: thread, workspaceId: first, title: 'Thread' })
      if (path.startsWith('/api/harness/interactions')) return json({ items: [] })
      return json([])
    }))
    vi.stubGlobal('ResizeObserver', class { observe() {} disconnect() {} })
  })
  afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); localStorage.clear() })

  it('restores the last assigned active workspace without creating a resource', async () => {
    localStorage.setItem('workspace-last-active:member', recent)
    const router = renderApp('/')
    await screen.findByRole('button', { name: 'Recent' })
    expect(router.state.location.pathname).toBe(`/workspaces/${recent}`)
    expect(vi.mocked(fetch).mock.calls.every(([, init]) => !init?.method || init.method === 'GET')).toBe(true)
  })

  it('syncs assignments, rename and archive without reloading the active tree', async () => {
    spaces = []
    const sockets = fakeChannels()
    const router = renderApp(`/workspaces/${first}`, sockets)
    await waitFor(() => expect(sockets.channels).toHaveLength(1))
    const socket = sockets.openLatest()
    connect(socket)
    const changes = () => socket.emitServer(listChanged)
    const countTreeGets = () => vi.mocked(fetch).mock.calls.filter(([path]) => String(path).endsWith('/tree')).length
    expect(await screen.findByRole('alert')).toHaveTextContent('Resource unavailable')
    expect(countTreeGets()).toBe(0)

    spaces = [summary(first, 'Assigned elsewhere')]
    act(changes)
    await screen.findByRole('button', { name: 'Assigned elsewhere' })
    expect(router.state.location.pathname).toBe(`/workspaces/${first}`)
    const baseline = countTreeGets()

    spaces = [{ ...spaces[0], title: 'Renamed elsewhere', version: '1' }, summary(recent, 'Another workspace')]
    act(changes)
    fireEvent.click(await screen.findByRole('button', { name: 'Renamed elsewhere' }))
    expect(screen.getByRole('menuitem', { name: 'Another workspace' })).toBeInTheDocument()

    spaces = [spaces[0], { ...spaces[1], archivedAt: 123, version: '1' }]
    act(changes)
    await screen.findByRole('menuitem', { name: 'Archived' })
    expect(screen.queryByRole('menuitem', { name: 'Another workspace' })).not.toBeInTheDocument()
    expect(countTreeGets()).toBe(baseline)
    expect(sockets.channels).toHaveLength(1)
  })

  it.each(['/interactions', `/chat-spaces/${first}`])('does not mount the old route %s', async path => {
    renderApp(path)
    expect(await screen.findByRole('alert')).toHaveTextContent('Resource unavailable')
    expect(fetch).not.toHaveBeenCalledWith('/api/workspaces', expect.anything())
  })

  it.each([['USER', '/settings/preferences'], ['ADMIN', '/settings/workspaces']] as const)('lets a %s without assignments reach settings', async (accountRole, path) => {
    spaces = []
    role = accountRole
    renderApp('/')
    expect(await screen.findByText('No workspaces assigned')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Settings' })).toHaveAttribute('href', path)
    expect(screen.queryByRole('button', { name: /New workspace/i })).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'member' }))
    expect(screen.getByRole('menuitem', { name: 'Sign out' })).toBeVisible()
  })

  it('opens an archived assignment explicitly without making it the default', async () => {
    spaces = [{ ...spaces[0], archivedAt: 123 }]
    const router = renderApp('/')
    expect(await screen.findByText('No active workspaces')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Archived' }))
    fireEvent.click(screen.getByRole('link', { name: 'First' }))
    await screen.findByRole('button', { name: 'First' })
    expect(router.state.location.pathname).toBe(`/workspaces/${first}`)
    expect(localStorage.getItem('workspace-last-active:member')).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: 'member' }))
    expect(screen.getByRole('menuitem', { name: 'Change password' })).toBeVisible()
  })

  it.each(['resource error', 'membership list'])('purges protected panes and rejects late results after revocation by %s, preserving personal drafts', async source => {
    const sockets = fakeChannels()
    tree = { treeVersion: '0', folders: [{ id: id(6), name: 'Root', children: [], resources: [
      { kind: 'SESSION', id: id(7), title: 'Session', threads: [{ id: thread, title: 'Thread', state: 'IDLE', version: '0', lastActivityAt: 1 }] },
      { kind: 'CANVAS', id: canvas, title: 'Canvas' },
    ] }] }
    const paneA = id(8), paneB = id(9), draft = id(10)
    localStorage.setItem(`workspace-panes:${JSON.stringify(['member', first])}`, serializePaneState({
      layout: { splitId: id(11), axis: 'X', ratio: 0.5, first: { paneId: paneA }, second: { paneId: paneB } },
      focusedPaneId: paneA,
      bindings: { [paneA]: { kind: 'thread', threadId: thread }, [paneB]: { kind: 'canvas', canvasId: canvas, viewSlot: 0 } },
    }))
    const draftScope = (workspace: string) => `workspace-draft:${JSON.stringify(['member', workspace, draft])}`
    const draftText = 'Unsent content'
    const personalDraft = createTextPart(draftText)
    storeComposerDraft(draftScope(first), [personalDraft])
    storeComposerDraft(draftScope(recent), [personalDraft])
    const router = renderApp(`/workspaces/${first}`, sockets)
    await screen.findByText('Old thread content')
    expect(await screen.findByText('Old canvas contentOld signed URL')).toBeInTheDocument()
    const old = scopedClient!
    const signal = debugSignal!
    const resolve = completeDebug!
    expect(signal.aborted).toBe(false)
    const socket = sockets.openLatest()
    connect(socket)
    await waitFor(() => expect(socket.sentMessages()).toContainEqual({ type: 'subscribe', resource: workspaceResource }))

    spaces = [summary(recent, 'Recent')]
    act(() => socket.emitServer(source === 'resource error'
      ? { type: 'error', resource: workspaceResource, code: 'RESOURCE_NOT_FOUND', message: 'Not found' }
      : listChanged))
    await screen.findByRole('button', { name: 'Recent' })
    expect(router.state.location.pathname).toBe(`/workspaces/${recent}`)
    expect(socket.sentMessages()).toContainEqual({ type: 'unsubscribe', resource: workspaceResource })
    expect(signal.aborted).toBe(true)
    await act(async () => resolve('Late debug result'))
    expect(old.getQueryCache().getAll()).toEqual([])
    expect(screen.queryByText(/Old thread content|Old signed URL|Late debug result/)).not.toBeInTheDocument()
    expect(restoreComposerDraft(draftScope(first), [])).toMatchObject([{ type: 'text', text: draftText }])
    expect(restoreComposerDraft(draftScope(recent), [])).toMatchObject([{ type: 'text', text: draftText }])
  })

  // A list owned by this same actor may still be cached after leaving the workbench.
  it('does not open a cached workspace when the initial membership read fails', async () => {
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    query.setQueryData(workspaceKeys.spaces('member'), [summary(first, 'Previous workspace title')])
    const sockets = new FakeApplicationEventChannelHarness()
    const router = createMemoryRouter([{ path: '/workspaces/:workspaceId', element: <WorkspaceRoute /> }], { initialEntries: [`/workspaces/${first}?thread=${thread}`] })
    const fetchCurrent = vi.mocked(fetch).getMockImplementation()!
    let failing = true
    vi.mocked(fetch).mockImplementation((path, init) => path === '/api/workspaces' && failing
      ? Promise.resolve(new Response(null, { status: 503 }))
      : fetchCurrent(path, init))
    render(<QueryClientProvider client={query}>
      <AccountContext.Provider value={{ user: { id: 'member', username: 'member', role: 'USER', profile: {} }, refresh: async () => undefined, signOut: async () => undefined }}>
        <ApplicationEventProvider channelFactory={sockets.factory}><RouterProvider router={router} /></ApplicationEventProvider>
      </AccountContext.Provider>
    </QueryClientProvider>)

    expect(await screen.findByRole('alert')).toHaveTextContent('Resource unavailable')
    expect(screen.queryByText('Previous workspace title')).not.toBeInTheDocument()
    expect(vi.mocked(fetch).mock.calls.map(([path]) => path)).toEqual(['/api/workspaces'])
    expect(router.state.location.search).toBe(`?thread=${thread}`)

    failing = false
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
    expect(await screen.findByRole('button', { name: 'First' })).toBeVisible()
  })

  async function openWorkspaceIde(revalidateClaim?: () => Response) {
    const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible')
    vi.stubGlobal('navigator', Object.assign(Object.create(navigator), { locks: {
      request: async (name: string, _options: LockOptions, callback: LockGrantedCallback) => callback({ name, mode: 'exclusive' }),
    } }))
    const sockets = fakeChannels()
    const env = id(6), view = id(7), pane = id(8)
    localStorage.setItem(`workspace-panes:${JSON.stringify(['member', first])}`, serializePaneState({
      layout: { paneId: pane }, focusedPaneId: pane, bindings: { [pane]: { kind: 'vscode', environmentId: env, viewId: view } },
    }))
    const baseFetch = vi.mocked(fetch).getMockImplementation()!
    vi.mocked(fetch).mockImplementation(async (path, init) => {
      if (path === '/api/platform/environment-summaries') return json([{ id: env, name: 'Dev', status: 'READY', ready: true, capabilities: [] }])
      if (path === `/api/ide/environments/${env}/views/${view}`) {
        const claim = JSON.parse(String(init?.body))
        if (revalidateClaim && claim.action === 'resume') return revalidateClaim()
        return json({ ...claim, environmentId: env, viewId: view, daemonInstanceId: id(9),
          bindingEpoch: '1', directory: null, workspacePath: '/workspace.code-workspace', state: 'OPEN', requiresResume: false,
          entryUrl: `/ide/${env}/${view}/__ide/bootstrap?token=test` })
      }
      return baseFetch(path, init)
    })
    renderApp(`/workspaces/${first}`, sockets)
    await screen.findByRole('button', { name: 'First' })
    const connectIde = (socket: FakeApplicationEventChannel, connectionId = recent) => {
      socket.onSend = (message) => {
        if (message.type === 'ide-use') socket.emitServer({ type: 'ide-use-accepted', revision: message.revision,
          intents: message.views.filter((view) => 'action' in view).map((view) => ({
            viewId: view.viewId, claimId: view.claimId, intentRevision: message.revision,
          })) })
      }
      connect(socket, connectionId)
    }
    const initialChannel = sockets.openLatest()
    connectIde(initialChannel)
    const iframe = await screen.findByTestId('ide-iframe') as HTMLIFrameElement
    const workbenchReady = () => act(() => window.dispatchEvent(new MessageEvent('message', {
      origin: window.location.origin, source: iframe.contentWindow,
      data: { type: 'kk-studio.ide.workbench-ready', viewId: view, bindingEpoch: '1' },
    })))
    const setVisibility = (value: DocumentVisibilityState) => act(() => {
      visibility.mockReturnValue(value)
      document.dispatchEvent(new Event('visibilitychange'))
    })
    return { iframe, workbenchReady, setVisibility, reconnect: async () => {
      act(() => {
        initialChannel.closeWith()
        window.dispatchEvent(new Event('online'))
      })
      await waitFor(() => expect(sockets.channels).toHaveLength(2))
      connectIde(sockets.openLatest(), id(10))
    } }
  }

  // Keep the actual IDE frame through Activity hiding and a pending read, but not a confirmed revocation.
  it.each(['revoked', 'retained'] as const)('rechecks membership before revealing the same IDE iframe (%s)', async outcome => {
    const { iframe, workbenchReady, setVisibility } = await openWorkspaceIde()
    if (outcome === 'revoked') {
      workbenchReady()
      expect(iframe).toHaveAttribute('data-ready', 'true')
      expect(iframe).not.toHaveAttribute('inert')
      iframe.focus()
      expect(iframe).toHaveFocus()
    }
    let finish: ((value: Response) => void) | undefined
    const baseFetch = vi.mocked(fetch).getMockImplementation()!
    vi.mocked(fetch).mockImplementation((path, init) => path === '/api/workspaces'
      ? new Promise(resolve => { finish = resolve })
      : baseFetch(path, init))
    setVisibility('hidden')
    expect(screen.queryByRole('button', { name: 'First' })).not.toBeInTheDocument()
    expect(screen.getByTestId('ide-iframe')).toBe(iframe)
    expect(iframe).not.toBeVisible()
    expect(iframe).toHaveAttribute('inert')
    expect(iframe).not.toHaveFocus()
    // The retained view may finish bootstrapping while Activity has paused its effects.
    if (outcome === 'retained') workbenchReady()
    setVisibility('visible')
    await waitFor(() => expect(finish).toBeDefined())
    expect(screen.getByTestId('ide-iframe')).toBe(iframe)
    expect(iframe).not.toBeVisible()

    expect(iframe).toHaveAttribute('inert')
    await act(async () => finish!(json(outcome === 'retained' ? spaces : [])))
    if (outcome === 'retained') {
      expect(await screen.findByRole('button', { name: 'First' })).toBeVisible()
      expect(screen.getByTestId('ide-iframe')).toBe(iframe)
      expect(iframe).toHaveAttribute('data-ready', 'true')
      expect(iframe).not.toHaveAttribute('inert')
    } else {
      expect(await screen.findByText('No workspaces assigned')).toBeVisible()
      expect(iframe).not.toBeInTheDocument()
    }
  })

  // Only an authoritative IDE reply may discard the frame on claim revalidation.
  it.each([undefined, 'VIEW_GONE'])('distinguishes an ordinary 404 from confirmed view loss (%s)', async reason => {
    const revalidate = vi.fn(() => new Response(JSON.stringify({ status: 404, reason }), {
      status: 404, headers: { 'Content-Type': 'application/problem+json' },
    }))
    const { iframe, workbenchReady, reconnect } = await openWorkspaceIde(revalidate)
    workbenchReady()
    expect(iframe).not.toHaveAttribute('inert')
    await reconnect()
    if (reason == null) {
      await screen.findByTestId('ide-error-banner')
      expect(revalidate).toHaveBeenCalledTimes(2)
      expect(screen.getByTestId('ide-iframe')).toBe(iframe)
      expect(iframe).toHaveAttribute('inert')
    } else {
      await screen.findByTestId('ide-view-gone')
      expect(revalidate).toHaveBeenCalledTimes(1)
      expect(iframe).not.toBeInTheDocument()
    }
  })

  // A failed background check hides the old title and editor without discarding in-memory edits.
  it('preserves the mounted editor until a failed membership check can be retried', async () => {
    const sockets = fakeChannels()
    renderApp(`/workspaces/${first}`, sockets)
    const editor = await screen.findByRole('textbox')
    await userEvent.setup().type(editor, 'Unsent draft')
    connect(sockets.openLatest())
    await waitFor(() => expect(vi.mocked(fetch).mock.calls.filter(([path]) => path === '/api/workspaces')).toHaveLength(2))
    const fetchCurrent = vi.mocked(fetch).getMockImplementation()!
    vi.mocked(fetch).mockImplementation((path, init) => path === '/api/workspaces'
      ? Promise.resolve(new Response(null, { status: 503 }))
      : fetchCurrent(path, init))
    act(() => sockets.openLatest().emitServer(listChanged))
    expect(await screen.findByRole('alert')).toHaveTextContent('Resource unavailable')
    expect(screen.queryByRole('button', { name: 'First' })).not.toBeInTheDocument()
    expect(editor).toBeInTheDocument()
    expect(editor).not.toBeVisible()

    spaces = [{ ...spaces[0], title: 'Verified again' }, spaces[1]]
    vi.mocked(fetch).mockImplementation(fetchCurrent)
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
    expect(await screen.findByRole('button', { name: 'Verified again' })).toBeVisible()
    expect(screen.getByRole('textbox')).toBe(editor)
    expect(editor).toHaveTextContent('Unsent draft')
  })

  it('does not reuse another account’s workspace or issue placement reads for an unassigned deep link', async () => {
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const socket = new FakeApplicationEventChannelHarness()
    const router = createMemoryRouter([{ path: '/workspaces/:workspaceId', element: <WorkspaceRoute /> }], { initialEntries: [`/workspaces/${first}?thread=${thread}`] })
    const wrap = (user: string) => <QueryClientProvider client={query}>
      <AccountContext.Provider value={{ user: { id: user, username: user, role: 'USER', profile: {} }, refresh: async () => undefined, signOut: async () => undefined }}>
        <ApplicationEventProvider channelFactory={socket.factory}><RouterProvider router={router} /></ApplicationEventProvider>
      </AccountContext.Provider>
    </QueryClientProvider>
    const view = render(wrap('member'))
    await screen.findByRole('button', { name: 'First' })
    spaces = [summary(recent, 'Recent')]
    vi.mocked(fetch).mockClear()
    view.rerender(wrap('unassigned'))
    expect(screen.queryByRole('button', { name: 'First' })).not.toBeInTheDocument()
    expect(await screen.findByRole('alert')).toHaveTextContent('Resource unavailable')
    expect(router.state.location.pathname).toBe(`/workspaces/${first}`)
    expect(vi.mocked(fetch).mock.calls.map(([path]) => path)).toEqual(['/api/workspaces'])
  })

  // Test intent: real AccountProvider expiry must synchronously mask protected workspace UI via Activity,
  // ignore late pre-expiry membership replies, verify fresh /api/workspaces on same-account relogin
  // without relying on WebSocket or focus, and either unmount/clear cache on [] or resume in place.
  it.each(['revoked', 'retained'] as const)(
    'gates workspace during expiry and re-verifies fresh membership on same-account relogin (%s)',
    async (outcome) => {
      const user = userEvent.setup()
      const sockets = fakeChannels()
      tree = {
        treeVersion: '0',
        folders: [{
          id: id(6),
          name: 'Root',
          children: [],
          resources: [
            { kind: 'SESSION', id: id(7), title: 'Session', threads: [{ id: thread, title: 'Thread', state: 'IDLE', version: '0', lastActivityAt: 1 }] },
          ],
        }],
      }
      const paneA = id(8), paneB = id(9), draft = id(10)
      localStorage.setItem(`workspace-panes:${JSON.stringify(['member', first])}`, serializePaneState({
        layout: { splitId: id(11), axis: 'X', ratio: 0.5, first: { paneId: paneA }, second: { paneId: paneB } },
        focusedPaneId: paneA,
        bindings: { [paneA]: { kind: 'draft', draftId: draft }, [paneB]: { kind: 'thread', threadId: thread } },
      }))
      const draftScope = `workspace-draft:${JSON.stringify(['member', first, draft])}`
      storeComposerDraft(draftScope, [createTextPart('Personal draft')])

      const router = renderApp(`/workspaces/${first}`, sockets)
      await screen.findByRole('button', { name: 'First' })
      expect(await screen.findByText('Old thread content')).toBeVisible()
      const editor = await screen.findByRole('textbox')
      await user.type(editor, 'Unsent:')
      const draftText = editor.textContent ?? ''
      expect(draftText).toContain('Personal draft')
      expect(draftText).toContain('Unsent:')
      const oldClient = scopedClient!

      // Trigger an in-flight membership check right before expiry to prove late replies stay gated.
      const baseFetch = vi.mocked(fetch).getMockImplementation()!
      let resolvePreExpirySpaces!: (value: Response) => void
      vi.mocked(fetch).mockImplementation((path, init) => path === '/api/workspaces'
        ? new Promise(resolve => { resolvePreExpirySpaces = resolve })
        : baseFetch(path, init))
      vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible')
      act(() => { document.dispatchEvent(new Event('visibilitychange')) })
      await waitFor(() => expect(resolvePreExpirySpaces).toBeDefined())

      // Expiry must immediately hide protected content in Activity while preserving editor DOM/state.
      vi.mocked(fetch).mockClear()
      act(() => { sessionExpiry.dispatchEvent(new Event('expired')) })
      const relogin = within(await screen.findByRole('dialog', { name: 'Session expired' }))
      expect(screen.queryByRole('button', { name: 'First' })).not.toBeInTheDocument()
      expect(editor).toBeInTheDocument()
      expect(editor).not.toBeVisible()
      expect(screen.getByText('Old thread content')).not.toBeVisible()

      // Late pre-expiry membership reply must be ignored; expired state must not issue new membership reads.
      await act(async () => resolvePreExpirySpaces(json(spaces)))
      expect(screen.queryByRole('button', { name: 'First' })).not.toBeInTheDocument()
      expect(editor).not.toBeVisible()
      expect(vi.mocked(fetch)).not.toHaveBeenCalledWith('/api/workspaces', expect.anything())

      // Same-account relogin with pending /api/workspaces and no WS must keep old content hidden until verified.
      let resolveReauthSpaces!: (value: Response) => void
      let workspaceReads = 0
      vi.mocked(fetch).mockImplementation((path, init) => {
        if (path === '/api/auth/login') return Promise.resolve(new Response(null, { status: 204 }))
        if (path === '/api/workspaces') {
          workspaceReads += 1
          return new Promise(resolve => { resolveReauthSpaces = resolve })
        }
        return baseFetch(path, init)
      })
      await user.type(relogin.getByLabelText('Password'), 'password123')
      await user.click(relogin.getByRole('button', { name: 'Sign in' }))
      await waitFor(() => expect(screen.queryByRole('dialog', { name: 'Session expired' })).toBeNull())
      await waitFor(() => expect(workspaceReads).toBe(1))
      expect(sockets.channels.every(channel => channel.sent.length === 0)).toBe(true)
      expect(screen.queryByRole('button', { name: 'First' })).not.toBeInTheDocument()
      expect(editor).toBeInTheDocument()
      expect(editor).not.toBeVisible()
      expect(screen.getByText('Old thread content')).not.toBeVisible()

      const nextSpaces = outcome === 'revoked' ? [] : spaces
      await act(async () => resolveReauthSpaces(json(nextSpaces)))

      if (outcome === 'revoked') {
        expect(await screen.findByText('No workspaces assigned')).toBeVisible()
        expect(router.state.location.pathname).toBe('/')
        expect(editor).not.toBeInTheDocument()
        expect(screen.queryByText('Old thread content')).not.toBeInTheDocument()
        expect(oldClient.getQueryCache().getAll()).toEqual([])
        expect(restoreComposerDraft(draftScope, [])).toMatchObject([{ type: 'text', text: draftText }])
      } else {
        expect(await screen.findByRole('button', { name: 'First' })).toBeVisible()
        expect(screen.getByRole('textbox')).toBe(editor)
        expect(editor).toBeVisible()
        expect(editor).toHaveTextContent(draftText)
        expect(screen.getByText('Old thread content')).toBeVisible()
        expect(scopedClient).toBe(oldClient)
        expect(vi.mocked(fetch).mock.calls.filter(([path]) => String(path).endsWith('/tree'))).toHaveLength(0)
      }
    },
  )

  // 意图：SpaceMenu 切换工作区触发 keyed WorkspaceSelection 重挂载时，保持同一 WS 与同一 browserSessionId/恢复记录并隔离旧工作区 QueryClient。
  it('preserves browserSessionId, recovery state and single WS across SpaceMenu workspace switches', async () => {
    const user = userEvent.setup()
    const sockets = fakeChannels()
    const heldLocks = new Set<string>()
    const originalLocks = Object.getOwnPropertyDescriptor(navigator, 'locks')
    Object.defineProperty(navigator, 'locks', {
      configurable: true,
      value: {
        request: vi.fn(async (name: string, _opts: LockOptions, cb: (lock: Lock | null) => Promise<unknown>) => {
          if (heldLocks.has(name)) { await cb(null); return }
          heldLocks.add(name)
          try { await cb({ name } as Lock) } finally { heldLocks.delete(name) }
        }),
      } as unknown as LockManager,
    })

    const envId = id(20), viewId = id(21), daemonId = id(22), sessionKey = 'kk-studio.tab-state:vscode:member'
    const browserSessionId = id(23)
    sessionStorage.setItem(sessionKey, JSON.stringify({
      browserSessionId,
      recoveryByView: { [viewId]: { environmentId: envId, viewId, daemonInstanceId: daemonId, bindingEpoch: '1' } },
    }))
    const pane = id(24)
    tree = { treeVersion: '0', folders: [{ id: id(6), name: 'Root', children: [], resources: [{ kind: 'SESSION', id: id(7), title: 'Session', threads: [{ id: thread, title: 'Thread', state: 'IDLE', version: '0', lastActivityAt: 1 }] }] }] }
    localStorage.setItem(`workspace-panes:${JSON.stringify(['member', first])}`, serializePaneState({
      layout: { paneId: pane }, focusedPaneId: pane, bindings: { [pane]: { kind: 'thread', threadId: thread } },
    }))

    try {
      const router = renderApp(`/workspaces/${first}`, sockets)
      await screen.findByText('Old thread content')
      const oldClient = scopedClient!
      await waitFor(() => expect(sockets.channels).toHaveLength(1))
      await waitFor(() => expect(heldLocks.size).toBe(1))
      connect(sockets.openLatest())

      await user.click(await screen.findByRole('button', { name: 'First' }))
      await user.click(await screen.findByRole('menuitem', { name: 'Recent' }))
      await screen.findByRole('button', { name: 'Recent' })

      expect(router.state.location.pathname).toBe(`/workspaces/${recent}`)
      expect(oldClient.getQueryCache().getAll()).toEqual([])
      expect(sockets.channels).toHaveLength(1)
      await waitFor(() => expect(navigator.locks.request).toHaveBeenCalledTimes(2))
      await waitFor(() => expect(heldLocks.size).toBe(1))
      expect(JSON.parse(sessionStorage.getItem(sessionKey) ?? 'null')).toMatchObject({
        browserSessionId,
        recoveryByView: { [viewId]: { environmentId: envId, viewId, daemonInstanceId: daemonId, bindingEpoch: '1' } },
      })
    } finally {
      if (originalLocks == null) Reflect.deleteProperty(navigator, 'locks')
      else Object.defineProperty(navigator, 'locks', originalLocks)
      sessionStorage.clear()
    }
  })
})
