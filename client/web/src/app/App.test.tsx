import { QueryClient, QueryClientProvider, useQuery, useQueryClient } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { createMemoryRouter, RouterProvider } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import App from '@/app/App'
import { AppProviders } from '@/app/providers'
import { ChatSpaceRoute } from '@/app/ChatSpaceRoute'
import { AccountContext } from '@/features/account/account-context'
import { serializePaneState } from '@/features/chat-space/panes/usePaneState'
import { chatSpaceKeys } from '@/features/chat-space/queries'
import type { ChatSpaceDTO, ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { sessionExpiry } from '@/shared/api/session-expiry'
import { ideSessionStorageKey } from '@/features/environment/ide/ide-session-state'
import { ApplicationEventProvider } from '@/platform/app-events'
import { setLocale } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import { FakeApplicationEventChannel, FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { testChatSpaceEnvironment } from '@/test-support/environment-test-fixtures'

const id = String
const clientId = (n: number) => `780cbbd3-a765-45df-aec6-${String(n).padStart(12, '0')}`
const first = id(1), recent = id(2), thread = id(3)
const listResource = { kind: 'chat-spaces' } as const
const listChanged = { type: 'event', resource: listResource, name: 'changed', data: {} } as const
const chatSpaceResource = { kind: 'chat-space', id: first } as const
const chatSpaceTreeResource = { kind: 'chat-space-tree', id: first } as const
const emptyTree: ChatSpaceTreeDTO = { treeVersion: '0', groups: [], sessions: [] }
let tree: ChatSpaceTreeDTO
let scopedClient: QueryClient | undefined
vi.mock('@/features/thread/chat-space', () => ({ ThreadPaneRenderer: function Probe() {
  scopedClient = useQueryClient()
  const snapshot = useQuery({ queryKey: queryKeys.threads.snapshot(thread), queryFn: async () => 'Old thread content' })
  const entries = useQuery({ queryKey: queryKeys.threads.entries(thread), queryFn: async () => 'Old entries' })
  return <div>{snapshot.data}{entries.data}</div>
} }))

const json = (body: unknown) => new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } })
const summary = (id: string, title: string): ChatSpaceDTO => ({ id, title, version: '0', treeVersion: '0', defaultForUserId: null })

function renderApp(path: string, channels = fakeChannels(), beforeConnect?: (socket: FakeApplicationEventChannel) => void) {
  const router = createMemoryRouter([{
    path: '*',
    element: <AppProviders channelFactory={eventChannelFactory(channels, beforeConnect)}><App /></AppProviders>,
  }], { initialEntries: [path] })
  render(<RouterProvider router={router} />)
  return router
}

function fakeChannels() {
  return new FakeApplicationEventChannelHarness()
}

const connectedSockets = new WeakSet<FakeApplicationEventChannel>()
const treeBaselines = new WeakMap<FakeApplicationEventChannel, Set<string>>()

function eventChannelFactory(channels: FakeApplicationEventChannelHarness, beforeConnect?: (socket: FakeApplicationEventChannel) => void) {
  return (url: string, handlers: Parameters<typeof channels.factory>[1]) => {
    const socket = channels.factory(url, handlers) as FakeApplicationEventChannel
    beforeConnect?.(socket)
    if (channels.channels.length === 1) setTimeout(() => connect(socket), 10)
    return socket
  }
}

function connect(socket: FakeApplicationEventChannel, connectionId = clientId(2)) {
  if (connectedSockets.has(socket)) return
  connectedSockets.add(socket)
  // Buffer replies until the connected frame: it is always the first server frame on the wire.
  let handshaken = false
  const baselines = new Set<string>()
  treeBaselines.set(socket, baselines)
  const replyToSubscription = (message: ReturnType<FakeApplicationEventChannel['sentMessages']>[number]) => {
    if (!handshaken || message.type !== 'subscribe') return
    const resource = message.resource
    if (resource.kind === 'chat-spaces') {
      socket.emitServer({ type: 'subscribed', resource, cursor: '0' })
    } else if (resource.kind === 'chat-space-tree' && message.subscriptionId != null) {
      const { groups, sessions } = resource.id === chatSpaceTreeResource.id ? tree : emptyTree
      const subscription = { resource, subscriptionId: message.subscriptionId }
      socket.emitServer({ type: 'subscribed', ...subscription })
      socket.emitServer({ type: 'event', ...subscription, name: 'snapshot', data: { groups, sessions } })
      baselines.add(resource.id)
    }
  }
  const previousOnSend = socket.onSend
  socket.onSend = message => {
    previousOnSend?.(message)
    replyToSubscription(message)
  }
  act(() => {
    socket.open()
    socket.emitServer({ type: 'connected', eventNodeId: clientId(1), connectionId, heartbeatIntervalMillis: '60000' })
    handshaken = true
    socket.sentMessages().forEach(replyToSubscription)
  })
}

describe('ChatSpace routes', () => {
  let spaces: ChatSpaceDTO[]
  let role: 'ADMIN' | 'USER'
  beforeEach(() => {
    localStorage.clear()
    sessionStorage.clear()
    setLocale('en-US')
    vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible')
    scopedClient = undefined
    role = 'USER'
    tree = { treeVersion: '0', groups: [], sessions: [] }
    spaces = [summary(first, 'First'), summary(recent, 'Recent')]
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path === '/api/auth/deployment') return json({ deploymentId: 'abc00000-0000-4000-8000-000000000001' })
      if (path === '/api/auth/me') return json({ id: '11', username: 'member', role })
      if (path === '/api/chat-spaces') return json(spaces)
      if (path === `/api/chat-spaces/${first}/tree`) return json(tree)
      if (path === `/api/chat-spaces/${recent}/tree`) return json({ treeVersion: '0', groups: [], sessions: [] })
      if (path.startsWith('/api/harness/interactions')) return json({ items: [] })
      return json([])
    }))
    vi.stubGlobal('ResizeObserver', class { observe() {} disconnect() {} })
  })
  afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); localStorage.clear() })

  it('shows a sticky refresh prompt after the Studio build mismatch closes events', async () => {
    const sockets = fakeChannels()
    renderApp('/', sockets)
    await waitFor(() => expect(sockets.channels).toHaveLength(1))

    act(() => sockets.latest?.closeWith(4000, 'STUDIO_VERSION_CHANGED'))
    expect(await screen.findByRole('alert')).toHaveTextContent(
      'A new Studio version is available. Refresh this page to continue.',
    )
    expect(screen.getByRole('button', { name: 'Refresh' })).toBeInTheDocument()
    expect(sockets.channels).toHaveLength(1)
  })

  it('restores the last assigned active space without creating a resource', async () => {
    localStorage.setItem('kk-studio:abc00000-0000-4000-8000-000000000001:chat-space-last-active:11', recent)
    const router = renderApp('/')
    await screen.findByRole('button', { name: 'Recent' })
    expect(router.state.location.pathname).toBe(`/spaces/${recent}`)
    expect(vi.mocked(fetch).mock.calls.every(([, init]) => !init?.method || init.method === 'GET')).toBe(true)
  })

  // A stale or foreign link is not a waiting state: it opens the account's own default space.
  it('replaces an unavailable space link with the default space without a notice', async () => {
    spaces = [summary(first, 'First'), { ...summary(recent, 'Home'), defaultForUserId: '11' }]
    const router = renderApp(`/spaces/${id(20)}`)
    await screen.findByRole('button', { name: 'Home' })
    expect(router.state.location.pathname).toBe(`/spaces/${recent}`)
    expect(router.state.historyAction).toBe('REPLACE')
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })

  it('syncs assignments, rename and archive without reloading the active tree', async () => {
    spaces = []
    const sockets = fakeChannels()
    const router = renderApp(`/spaces/${first}`, sockets)
    await waitFor(() => expect(sockets.channels).toHaveLength(1))
    const socket = sockets.latest!
    connect(socket)
    expect(socket.sentMessages()).toContainEqual({ type: 'subscribe', resource: listResource })
    const changes = () => socket.emitServer(listChanged)
    const countTreeGets = () => vi.mocked(fetch).mock.calls.filter(([path]) => String(path).endsWith('/tree')).length
    expect(await screen.findByText('No spaces assigned')).toBeInTheDocument()
    expect(router.state.location.pathname).toBe('/')
    expect(countTreeGets()).toBe(0)

    spaces = [summary(first, 'Assigned elsewhere')]
    act(changes)
    await screen.findByRole('button', { name: 'Assigned elsewhere' })
    expect(socket.sentMessages()).toContainEqual(expect.objectContaining({ type: 'subscribe', resource: chatSpaceTreeResource }))
    expect(treeBaselines.get(socket)).toContain(first)
    expect(router.state.location.pathname).toBe(`/spaces/${first}`)
    const baseline = countTreeGets()

    spaces = [{ ...spaces[0], title: 'Renamed elsewhere', version: '1' }, summary(recent, 'Another space')]
    act(changes)
    fireEvent.click(await screen.findByRole('button', { name: 'Renamed elsewhere' }))
    expect(screen.getByRole('menuitem', { name: 'Another space' })).toBeInTheDocument()

    spaces = [spaces[0], { ...spaces[1], archivedAt: 123, version: '1' }]
    act(changes)
    await screen.findByRole('menuitem', { name: 'Archived' })
    expect(screen.queryByRole('menuitem', { name: 'Another space' })).not.toBeInTheDocument()
    expect(countTreeGets()).toBe(baseline)
    expect(sockets.channels).toHaveLength(1)
  })

  it('creates, renames, archives and restores a space with the current metadata version', async () => {
    const created = id(12)
    const defaultFetch = vi.mocked(fetch).getMockImplementation()!
    vi.mocked(fetch).mockImplementation(async (path, init) => {
      if (path === '/api/chat-spaces' && init?.method === 'POST') {
        const space = summary(created, JSON.parse(String(init.body)).title)
        spaces = [...spaces, space]
        return json(space)
      }
      if (path === `/api/chat-spaces/${created}/tree`) return json(tree)
      if (path === `/api/chat-spaces/${created}/members`) return json([{ userId: '11', role: 'OWNER', username: 'member' }])
      if (path === `/api/chat-spaces/${created}` || path === `/api/chat-spaces/${created}/archive`) {
        const body = JSON.parse(String(init?.body))
        const space = spaces.find(item => item.id === created)!
        expect(body.expectedVersion).toBe(space.version)
        const next = { ...space, title: body.title ?? space.title, version: String(Number(space.version) + 1), archivedAt: body.archived ? 123 : null }
        spaces = spaces.map(item => item.id === created ? next : item)
        return json(next)
      }
      return defaultFetch(path, init)
    })
    const router = renderApp(`/spaces/${first}`)
    fireEvent.click(await screen.findByRole('button', { name: 'First' }))
    fireEvent.click(screen.getByRole('menuitem', { name: 'New space' }))
    const create = within(screen.getByRole('dialog', { name: 'New space' }))
    fireEvent.change(create.getByRole('textbox', { name: 'Name' }), { target: { value: 'Ideas' } })
    fireEvent.click(create.getByRole('button', { name: 'Save' }))
    async function openMembers(title: string) {
      fireEvent.click(await screen.findByRole('button', { name: title }))
      fireEvent.click(screen.getByRole('menuitem', { name: 'Space members' }))
      return within(screen.getByRole('dialog', { name: 'Space members' }))
    }
    const members = await openMembers('Ideas')
    expect(router.state.location.pathname).toBe(`/spaces/${created}`)
    fireEvent.click(await members.findByRole('button', { name: 'Rename space' }))
    const rename = within(screen.getByRole('dialog', { name: 'Rename space' }))
    fireEvent.change(rename.getByRole('textbox', { name: 'Name' }), { target: { value: 'Workshop' } })
    fireEvent.click(rename.getByRole('button', { name: 'Save' }))
    await screen.findByRole('button', { name: 'Workshop' })
    fireEvent.click(await members.findByRole('button', { name: 'Archive space' }))
    const archive = within(screen.getByRole('alertdialog', { name: 'Archive space' }))
    expect(archive.getByText(/The space moves to Archived/)).toBeVisible()
    expect(archive.getByRole('button', { name: 'Archive space' })).toBeEnabled()
    fireEvent.click(archive.getByRole('button', { name: 'Archive space' }))
    const notice = await screen.findByRole('dialog', { name: 'This space was archived.' })
    fireEvent.click(within(notice).getByRole('button', { name: 'Close' }))
    fireEvent.click(await screen.findByRole('button', { name: 'First' }))
    fireEvent.click(screen.getByRole('menuitem', { name: 'Archived' }))
    fireEvent.click(screen.getByRole('menuitem', { name: 'Workshop' }))
    const archived = await openMembers('Workshop')
    fireEvent.click(await archived.findByRole('button', { name: 'Restore space' }))
    expect(await archived.findByRole('button', { name: 'Archive space' })).toBeVisible()
    expect(router.state.location.pathname).toBe(`/spaces/${created}`)
  })

  // A live space becoming archived is different from choosing an archived space explicitly.
  it('switches away from the current space on archive and allows reopening from Archived', async () => {
    const sockets = fakeChannels()
    const router = renderApp(`/spaces/${first}`, sockets)
    await screen.findByRole('button', { name: 'First' })
    const socket = sockets.latest!
    connect(socket)
    spaces = [{ ...spaces[0]!, archivedAt: 123, version: '1' }, spaces[1]!]
    act(() => socket.emitServer(listChanged))
    const notice = await screen.findByRole('dialog', { name: 'This space was archived.' })
    expect(router.state.location.pathname).toBe(`/spaces/${recent}`)
    fireEvent.click(within(notice).getByRole('button', { name: 'Close' }))
    fireEvent.click(await screen.findByRole('button', { name: 'Recent' }))
    fireEvent.click(screen.getByRole('menuitem', { name: 'Archived' }))
    fireEvent.click(screen.getByRole('menuitem', { name: 'First' }))
    await screen.findByRole('button', { name: 'First' })
    expect(router.state.location.pathname).toBe(`/spaces/${first}`)
  })

  it.each(['/interactions', `/chat-spaces/${first}`])('does not mount the old route %s', async path => {
    renderApp(path)
    expect(await screen.findByRole('alert')).toHaveTextContent('Resource unavailable')
    expect(fetch).not.toHaveBeenCalledWith('/api/chat-spaces', expect.anything())
  })

  async function renderSpaceList() {
    const sockets = fakeChannels()
    const router = renderApp('/', sockets)
    // The fake ACKs subscribe synchronously. That recheck replaces the first HTTP empty state.
    await waitFor(() => expect(sockets.latest?.sentMessages()).toContainEqual({ type: 'subscribe', resource: listResource }))
    return router
  }

  it.each(['USER', 'ADMIN'] as const)('lets a %s without assignments reach settings', async (accountRole) => {
    spaces = []
    role = accountRole
    await renderSpaceList()
    expect(await screen.findByText('No spaces assigned')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Settings' })).toHaveAttribute('href', '/settings/preferences')
    expect(screen.getByRole('button', { name: 'New space' })).toBeVisible()
    fireEvent.click(screen.getByRole('button', { name: 'member' }))
    expect(screen.getByRole('menuitem', { name: 'Sign out' })).toBeVisible()
  })

  it('opens an archived assignment explicitly without making it the default', async () => {
    spaces = [{ ...spaces[0], archivedAt: 123 }]
    const router = await renderSpaceList()
    expect(await screen.findByText('No active spaces')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Archived' }))
    fireEvent.click(screen.getByRole('link', { name: 'First' }))
    await screen.findByRole('button', { name: 'First' })
    expect(router.state.location.pathname).toBe(`/spaces/${first}`)
    expect(localStorage.getItem('kk-studio:abc00000-0000-4000-8000-000000000001:chat-space-last-active:11')).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: 'member' }))
    expect(screen.getByRole('menuitem', { name: 'Change password' })).toBeVisible()
  })

  it.each(['per-space error', 'membership list'])('purges Thread pane queries on ChatSpace revocation by %s', async source => {
    const sockets = fakeChannels()
    const groupId = id(6), sessionId = id(7), pane = clientId(8)
    tree = { treeVersion: '1', groups: [{ id: groupId, parentId: null, name: 'Root', position: 0 }], sessions: [
      { workspaceMode: 'EXISTING', id: sessionId, groupId, position: 0, title: 'Session', threads: [{ id: thread, title: 'Main', cwd: '/work' }], environmentId: id(90), cwd: '/work', createdByUserId: id(11) },
    ] }
    sessionStorage.setItem(`kk-studio:abc00000-0000-4000-8000-000000000001:chat-space-panes:${JSON.stringify(['11', first])}`, serializePaneState({
      layout: { paneId: pane }, focusedPaneId: pane,
      bindings: { [pane]: { kind: 'thread', threadId: thread } },
    }))
    const router = renderApp(`/spaces/${first}`, sockets)
    expect(await screen.findByText('Old thread contentOld entries')).toBeInTheDocument()
    const oldClient = scopedClient!
    const socket = sockets.latest!
    connect(socket)
    await waitFor(() => expect(socket.sentMessages()).toContainEqual({ type: 'subscribe', resource: chatSpaceResource }))

    spaces = [summary(recent, 'Recent')]
    act(() => socket.emitServer(source === 'per-space error'
      ? { type: 'error', resource: chatSpaceResource, code: 'RESOURCE_NOT_FOUND', message: 'Not found' }
      : listChanged))
    await screen.findByRole('dialog', { name: 'You no longer have access to this space.' })
    await screen.findByRole('button', { name: 'Recent' })
    expect(router.state.location.pathname).toBe(`/spaces/${recent}`)
    expect(socket.sentMessages()).toContainEqual({ type: 'unsubscribe', resource: chatSpaceResource })
    expect(oldClient.getQueryCache().getAll()).toEqual([])
    expect(screen.queryByText(/Old thread content|Old entries/)).not.toBeInTheDocument()
  })

  // A same-actor list may be cached. Drive the socket only after HTTP membership verification.
  it('does not open a cached space when the initial membership read fails', async () => {
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    query.setQueryData(chatSpaceKeys.spaces('11'), [summary(first, 'Previous space title')])
    const sockets = fakeChannels()
    const router = createMemoryRouter([{ path: '/spaces/:spaceId', element: <ChatSpaceRoute /> }], { initialEntries: [`/spaces/${first}?thread=${thread}`] })
    const fetchCurrent = vi.mocked(fetch).getMockImplementation()!
    let failing = true
    vi.mocked(fetch).mockImplementation((path, init) => path === '/api/chat-spaces' && failing
      ? Promise.resolve(new Response(null, { status: 503 }))
      : fetchCurrent(path, init))
    render(<QueryClientProvider client={query}>
      <AccountContext.Provider value={{ user: { id: '11', username: 'member', role: 'USER' }, refresh: async () => undefined, signOut: async () => undefined }}>
        <ApplicationEventProvider channelFactory={sockets.factory}><RouterProvider router={router} /></ApplicationEventProvider>
      </AccountContext.Provider>
    </QueryClientProvider>)

    expect(await screen.findByRole('alert')).toHaveTextContent('Resource unavailable')
    expect(screen.queryByText('Previous space title')).not.toBeInTheDocument()
    expect(vi.mocked(fetch).mock.calls.map(([path]) => path)).toEqual(['/api/chat-spaces'])
    expect(router.state.location.search).toBe(`?thread=${thread}`)

    failing = false
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
    // Wait for the retry to authorize the space before the subscription ACK can trigger another read.
    await waitFor(() => expect(localStorage.getItem('kk-studio:abc00000-0000-4000-8000-000000000001:chat-space-last-active:11')).toBe(first))
    expect(vi.mocked(fetch).mock.calls.filter(([path]) => path === '/api/chat-spaces')).toHaveLength(2)
    connect(sockets.latest!)
    expect(await screen.findByRole('button', { name: 'First' })).toBeVisible()
  })

  async function openSpaceIde(revalidateClaim?: () => Response) {
    const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible')
    vi.stubGlobal('navigator', Object.assign(Object.create(navigator), { locks: {
      request: async (name: string, _options: LockOptions, callback: LockGrantedCallback) => callback({ name, mode: 'exclusive' }),
    } }))
    const sockets = fakeChannels()
    const env = id(6), pane = clientId(8)
    const ideOrigin = `${window.location.protocol}//ide.example.test`
    let view = ''
    sessionStorage.setItem(`kk-studio:abc00000-0000-4000-8000-000000000001:chat-space-panes:${JSON.stringify(['11', first])}`, serializePaneState({
      layout: { paneId: pane }, focusedPaneId: pane, bindings: {},
    }))
    const baseFetch = vi.mocked(fetch).getMockImplementation()!
    vi.mocked(fetch).mockImplementation(async (path, init) => {
      const url = String(path)
      if (path === `/api/chat-spaces/${first}/environments`) return json([testChatSpaceEnvironment({ id: env, name: 'Dev', ownerId: '11' })])
      if (url.startsWith(`/api/ide/environments/${env}/views/`)) {
        view = url.slice(`/api/ide/environments/${env}/views/`.length)
        const claim = JSON.parse(String(init?.body))
        if (revalidateClaim && claim.action !== 'create') return revalidateClaim()
        return json({ ...claim, environmentId: env, viewId: view, daemonInstanceId: clientId(9),
          daemonPublicKey: null, p2p: null,
          bindingEpoch: '1', directory: null, workspacePath: '/workspace.code-workspace', state: 'OPEN', requiresResume: false,
          entryUrl: `${ideOrigin}/ide/${env}/${view}/__ide/bootstrap?token=test` })
      }
      return baseFetch(path, init)
    })
    const respondToIdeUse = (socket: FakeApplicationEventChannel) => {
      socket.onSend = message => {
        if (message.type === 'ide-use') socket.emitServer({ type: 'ide-use-accepted', revision: message.revision,
          intents: message.views.filter(view => 'action' in view).map(view => ({
            viewId: view.viewId, claimId: view.claimId, intentRevision: message.revision,
          })) })
      }
    }
    renderApp(`/spaces/${first}`, sockets, respondToIdeUse)
    await screen.findByRole('button', { name: 'First' })
    fireEvent.click(await screen.findByRole('tab', { name: 'Environments' }))
    fireEvent.click(await screen.findByRole('button', { name: 'Open VS Code in Dev' }))
    const connectIde = (socket: FakeApplicationEventChannel, connectionId = clientId(2)) => {
      respondToIdeUse(socket)
      connect(socket, connectionId)
    }
    const initialChannel = sockets.latest!
    connectIde(initialChannel)
    const iframe = await screen.findByTestId('ide-iframe') as HTMLIFrameElement
    const workbenchReady = () => act(() => window.dispatchEvent(new MessageEvent('message', {
      origin: ideOrigin, source: iframe.contentWindow,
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
      connectIde(sockets.openLatest(), clientId(10))
    } }
  }

  // Keep the actual IDE frame through Activity hiding and a pending read, but not a confirmed revocation.
  it.each(['revoked', 'retained'] as const)('rechecks membership before revealing the same IDE iframe (%s)', async outcome => {
    const { iframe, workbenchReady, setVisibility } = await openSpaceIde()
    if (outcome === 'revoked') {
      workbenchReady()
      expect(iframe).toHaveAttribute('data-ready', 'true')
      expect(iframe).not.toHaveAttribute('inert')
      iframe.focus()
      expect(iframe).toHaveFocus()
    }
    let finish: ((value: Response) => void) | undefined
    const baseFetch = vi.mocked(fetch).getMockImplementation()!
    vi.mocked(fetch).mockImplementation((path, init) => path === '/api/chat-spaces'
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
      expect(await screen.findByText('No spaces assigned')).toBeVisible()
      expect(iframe).not.toBeInTheDocument()
    }
  })

  // Only an authoritative IDE reply may discard the frame on claim revalidation.
  it.each([undefined, 'VIEW_GONE'])('distinguishes an ordinary 404 from confirmed view loss (%s)', async reason => {
    const revalidate = vi.fn(() => new Response(JSON.stringify({ status: 404, reason }), {
      status: 404, headers: { 'Content-Type': 'application/problem+json' },
    }))
    const { iframe, workbenchReady, reconnect } = await openSpaceIde(revalidate)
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

  // A failed background membership check masks protected Thread content until the user retries.
  it('keeps the ChatSpace Thread mounted but hidden until membership can be reverified', async () => {
    const sockets = fakeChannels()
    const groupId = id(60), sessionId = id(61), pane = clientId(62)
    tree = { treeVersion: '1', groups: [{ id: groupId, parentId: null, name: 'Root', position: 0 }], sessions: [
      { workspaceMode: 'EXISTING', id: sessionId, groupId, position: 0, title: 'Session', threads: [{ id: thread, title: 'Main', cwd: '/work' }], environmentId: id(90), cwd: '/work', createdByUserId: id(63) },
    ] }
    sessionStorage.setItem(`kk-studio:abc00000-0000-4000-8000-000000000001:chat-space-panes:${JSON.stringify(['11', first])}`, serializePaneState({
      layout: { paneId: pane }, focusedPaneId: pane, bindings: { [pane]: { kind: 'thread', threadId: thread } },
    }))
    renderApp(`/spaces/${first}`, sockets)
    const threadView = await screen.findByText('Old thread contentOld entries')
    connect(sockets.latest!)
    await waitFor(() => expect(vi.mocked(fetch).mock.calls.filter(([path]) => path === '/api/chat-spaces')).toHaveLength(2))
    const fetchCurrent = vi.mocked(fetch).getMockImplementation()!
    vi.mocked(fetch).mockImplementation((path, init) => path === '/api/chat-spaces'
      ? Promise.resolve(new Response(null, { status: 503 }))
      : fetchCurrent(path, init))
    act(() => sockets.latest!.emitServer(listChanged))
    expect(await screen.findByRole('alert')).toHaveTextContent('Resource unavailable')
    expect(threadView).toBeInTheDocument()
    expect(threadView).not.toBeVisible()

    spaces = [{ ...spaces[0], title: 'Verified again' }, spaces[1]]
    vi.mocked(fetch).mockImplementation(fetchCurrent)
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
    expect(await screen.findByRole('button', { name: 'Verified again' })).toBeVisible()
    expect(await screen.findByText('Old thread contentOld entries')).toBeVisible()
  })

  it('does not reuse another account’s space or issue placement reads for an unassigned deep link', async () => {
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const sockets = fakeChannels()
    const router = createMemoryRouter([{ path: '/spaces/:spaceId', element: <ChatSpaceRoute /> }], { initialEntries: [`/spaces/${first}?thread=${thread}`] })
    const wrap = (user: string) => <QueryClientProvider client={query}>
      <AccountContext.Provider value={{ user: { id: user, username: user, role: 'USER' }, refresh: async () => undefined, signOut: async () => undefined }}>
        <ApplicationEventProvider channelFactory={sockets.factory}><RouterProvider router={router} /></ApplicationEventProvider>
      </AccountContext.Provider>
    </QueryClientProvider>
    const view = render(wrap('11'))
    connect(sockets.latest!)
    await screen.findByRole('button', { name: 'First' })
    // Drop the previous account's subscriptions before measuring the new account's initial read.
    act(() => sockets.latest!.closeWith())
    spaces = [summary(recent, 'Recent')]
    vi.mocked(fetch).mockClear()
    view.rerender(wrap('unassigned'))
    expect(screen.queryByRole('button', { name: 'First' })).not.toBeInTheDocument()
    // Without a default space of its own, the account leaves the link for the space index.
    await waitFor(() => expect(router.state.location.pathname).toBe('/'))
    expect(vi.mocked(fetch).mock.calls.map(([path]) => path)).toEqual(['/api/chat-spaces'])
  })

  // Expiry masks a real Thread route, ignores an old membership reply, then resumes only after fresh verification.
  it.each(['revoked', 'retained'] as const)('gates ChatSpace Thread during expiry and re-verifies membership (%s)', async outcome => {
    const user = userEvent.setup()
    const sockets = fakeChannels()
    const groupId = id(6), sessionId = id(7), pane = clientId(8)
    tree = { treeVersion: '1', groups: [{ id: groupId, parentId: null, name: 'Root', position: 0 }], sessions: [
      { workspaceMode: 'EXISTING', id: sessionId, groupId, position: 0, title: 'Session', threads: [{ id: thread, title: 'Main', cwd: '/work' }], environmentId: id(90), cwd: '/work', createdByUserId: id(9) },
    ] }
    sessionStorage.setItem(`kk-studio:abc00000-0000-4000-8000-000000000001:chat-space-panes:${JSON.stringify(['11', first])}`, serializePaneState({
      layout: { paneId: pane }, focusedPaneId: pane, bindings: { [pane]: { kind: 'thread', threadId: thread } },
    }))
    const router = renderApp(`/spaces/${first}`, sockets)
    const threadView = await screen.findByText('Old thread contentOld entries')
    const oldClient = scopedClient!

    const baseFetch = vi.mocked(fetch).getMockImplementation()!
    let resolvePreExpirySpaces!: (value: Response) => void
    vi.mocked(fetch).mockImplementation((path, init) => path === '/api/chat-spaces'
      ? new Promise(resolve => { resolvePreExpirySpaces = resolve })
      : baseFetch(path, init))
    vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible')
    act(() => { document.dispatchEvent(new Event('visibilitychange')) })
    await waitFor(() => expect(resolvePreExpirySpaces).toBeDefined())

    vi.mocked(fetch).mockClear()
    act(() => { sessionExpiry.dispatchEvent(new Event('expired')) })
    const relogin = within(await screen.findByRole('dialog', { name: 'Session expired' }))
    expect(threadView).toBeInTheDocument()
    expect(threadView).not.toBeVisible()
    await act(async () => resolvePreExpirySpaces(json(spaces)))
    expect(threadView).not.toBeVisible()
    expect(vi.mocked(fetch)).not.toHaveBeenCalledWith('/api/chat-spaces', expect.anything())

    let resolveReauthSpaces!: (value: Response) => void
    let spaceReads = 0
    vi.mocked(fetch).mockImplementation((path, init) => {
      if (path === '/api/auth/login') return Promise.resolve(new Response(null, { status: 204 }))
      if (path === '/api/chat-spaces') {
        spaceReads += 1
        return new Promise(resolve => { resolveReauthSpaces = resolve })
      }
      return baseFetch(path, init)
    })
    await user.type(relogin.getByLabelText('Password'), 'password123')
    await user.click(relogin.getByRole('button', { name: 'Sign in' }))
    await waitFor(() => expect(spaceReads).toBe(1))
    expect(threadView).not.toBeVisible()

    await act(async () => resolveReauthSpaces(json(outcome === 'revoked' ? [] : spaces)))
    if (outcome === 'revoked') {
      expect(await screen.findByText('No spaces assigned')).toBeVisible()
      expect(router.state.location.pathname).toBe('/')
      expect(threadView).not.toBeInTheDocument()
      expect(oldClient.getQueryCache().getAll()).toEqual([])
    } else {
      expect(await screen.findByRole('button', { name: 'First' })).toBeVisible()
      expect(await screen.findByText('Old thread contentOld entries')).toBeVisible()
      expect(scopedClient).toBe(oldClient)
    }
  })

  // 意图：SpaceMenu 切换工作区触发 keyed ChatSpaceSelection 重挂载时，保持同一 WS 与同一 browserSessionId/恢复记录并隔离旧工作区 QueryClient。
  it('preserves browserSessionId, recovery state and single WS across SpaceMenu ChatSpace switches', async () => {
    const user = userEvent.setup()
    const sockets = fakeChannels()
    const envId = id(20), viewId = clientId(21), daemonId = clientId(22), sessionKey = ideSessionStorageKey('11')
    const browserSessionId = clientId(23)
    sessionStorage.setItem(sessionKey, JSON.stringify({
      browserSessionId,
      recoveryByView: { [viewId]: { environmentId: envId, viewId, chatSpaceId: first, daemonInstanceId: daemonId, bindingEpoch: '1' } },
    }))
    const pane = clientId(24)
    const groupId = id(25), sessionId = id(26)
    tree = { treeVersion: '1', groups: [{ id: groupId, parentId: null, name: 'Root', position: 0 }], sessions: [
      { workspaceMode: 'EXISTING', id: sessionId, groupId, position: 0, title: 'Session', threads: [{ id: thread, title: 'Main', cwd: '/work' }], environmentId: id(90), cwd: '/work', createdByUserId: id(27) },
    ] }
    sessionStorage.setItem(`kk-studio:abc00000-0000-4000-8000-000000000001:chat-space-panes:${JSON.stringify(['11', first])}`, serializePaneState({
      layout: { paneId: pane }, focusedPaneId: pane, bindings: { [pane]: { kind: 'thread', threadId: thread } },
    }))

    try {
      const router = renderApp(`/spaces/${first}`, sockets)
      await screen.findByText('Old thread contentOld entries')
      const oldClient = scopedClient!
      await waitFor(() => expect(sockets.channels).toHaveLength(1))
      connect(sockets.latest!)

      await user.click(await screen.findByRole('button', { name: 'First' }))
      await user.click(await screen.findByRole('menuitem', { name: 'Recent' }))
      await screen.findByRole('button', { name: 'Recent' })

      expect(router.state.location.pathname).toBe(`/spaces/${recent}`)
      expect(oldClient.getQueryCache().getAll()).toEqual([])
      expect(sockets.channels).toHaveLength(1)
      expect(JSON.parse(sessionStorage.getItem(sessionKey) ?? 'null')).toMatchObject({
        browserSessionId,
        recoveryByView: { [viewId]: { environmentId: envId, viewId, chatSpaceId: first, daemonInstanceId: daemonId, bindingEpoch: '1' } },
      })
    } finally {
      sessionStorage.clear()
    }
  })
})
