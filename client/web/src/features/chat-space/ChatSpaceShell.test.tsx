import * as workbenchApi from '@/features/chat-space/workbench/api'
import { mockTabs } from '@/test-support/workbench'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { MemoryRouter } from 'react-router'
import { ApplicationEventProvider } from '@/platform/app-events'
import type { ChatSpaceDTO, ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { setLocale } from '@/shared/i18n'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { testChatSpaceEnvironment } from '@/test-support/environment-test-fixtures'
import { isPaneTarget, type PaneRenderers } from './pane-target'
import { chatSpaceKeys } from './queries'
import type { TreeRow } from './resource-tree'
import { deleteTreeRow, moveTreeRow } from './chat-space-api'
import { ChatSpaceShell } from './ChatSpaceShell'

const id = String
const clientId = (n: number) => `10000000-0000-4000-8000-${String(n).padStart(12, '0')}`
const spaceId = id(2), groupId = id(10), architectureId = id(30), architectureThreadId = id(31)
const space: ChatSpaceDTO = { id: spaceId, title: 'Studio', version: '0' }
const tree: ChatSpaceTreeDTO = {
  groups: [{ id: groupId, parentId: null, name: 'General', position: 0 }],
  sessions: [{ workspaceMode: 'EXISTING', id: architectureId, groupId, position: 0, title: 'Architecture', threads: [{ id: architectureThreadId, title: 'Design', cwd: '/work' }], environmentId: id(90), cwd: '/work', createdByUserId: id(1) }],
}
const initialThreadId = id(51), reviewThreadId = id(52), sessionId = id(53)
const publicThreadsTree: ChatSpaceTreeDTO = { ...tree, sessions: [...tree.sessions, {
  workspaceMode: 'EXISTING' as const,
  id: sessionId, environmentId: id(90), cwd: '/work', groupId, position: 1, createdByUserId: id(1), title: 'Planning', threads: [{ id: initialThreadId, title: '', cwd: '/work' }, { id: reviewThreadId, title: 'Review', cwd: '/work' }],
}] }
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })

function chooseRootAction(name: string) {
  fireEvent.click(screen.getByRole('button', { name: 'New item' }))
  fireEvent.click(screen.getByRole('menuitem', { name }))
}

function subscriptionId(socket: ReturnType<FakeApplicationEventChannelHarness['openLatest']>) {
  const frame = [...socket.sent].reverse().find(item => item.type === 'subscribe' && item.resource.kind === 'chat-space-tree')
  if (frame?.type !== 'subscribe' || !frame.subscriptionId) throw new Error('Missing directory subscription')
  return frame.subscriptionId
}

function setupWithoutTree() {
  const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const sockets = new FakeApplicationEventChannelHarness()
  render(<QueryClientProvider client={query}><ApplicationEventProvider channelFactory={sockets.factory}><MemoryRouter>
    <ChatSpaceShell userId={id(1)} space={space} spaces={[space]} selectSpace={vi.fn()}
      goToSettings={vi.fn()} renderers={{}} account={() => null} status={() => null} environments={() => null} closeView={async () => true}
      wrapPanes={content => content} link={{ search: '', consume: vi.fn() }} />
  </MemoryRouter></ApplicationEventProvider></QueryClientProvider>)
  return { query, sockets }
}

function setup(fetchImpl: typeof fetch = vi.fn(async () => json(tree)), search = '', spaces: ChatSpaceDTO[] = [space], snapshot = tree) {
  vi.stubGlobal('fetch', fetchImpl)
  const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const sockets = new FakeApplicationEventChannelHarness()
  const consume = vi.fn()
  const selectSpace = vi.fn()
  const renderers: Partial<PaneRenderers> = {
    thread: ({ target, openBeside, space }) => <div data-space={space.id} data-testid={`thread-${target.threadId}`}>Thread view
      <button type="button" onClick={() => openBeside({ kind: 'vscode', environmentId: id(40), viewId: clientId(42) })}>Open VS Code beside</button>
    </div>,
    vscode: ({ target }) => <div data-testid={`vscode-${target.viewId}`}>VS Code view</div>,
  }
  const shell = (current: ChatSpaceDTO, userId = id(1)) => <QueryClientProvider client={query}><ApplicationEventProvider channelFactory={sockets.factory}><MemoryRouter>
    <ChatSpaceShell userId={userId} space={current} spaces={spaces} selectSpace={selectSpace}
      goToSettings={vi.fn()} renderers={renderers} account={() => null} status={() => null} closeView={async () => true}
      environments={({ open }) => <>
        <button type="button" onClick={() => open({ kind: 'vscode', environmentId: id(40), viewId: clientId(41) })}>Open VS Code</button>
        <button type="button" onClick={() => open({ kind: 'vscode', environmentId: id(40), viewId: clientId(42) })}>Open another VS Code</button>
        <button type="button" onClick={() => open({ kind: 'vscode', environmentId: id(40), viewId: clientId(42) })}>Open existing VS Code</button>
      </>}
      wrapPanes={content => content} link={{ search, consume }} />
  </MemoryRouter></ApplicationEventProvider></QueryClientProvider>
  const { rerender } = render(shell(space))
  const updateSpace = (current: ChatSpaceDTO, userId?: string) => rerender(shell(current, userId))
  const socket = sockets.latest!
  act(() => {
    socket.open()
    socket.emitServer({ type: 'connected', eventNodeId: clientId(8), connectionId: clientId(9), heartbeatIntervalMillis: '60000' })
    socket.emitServer({ type: 'subscribed', resource: { kind: 'chat-space', id: spaceId }, cursor: '0' })
    socket.emitServer({ type: 'subscribed', resource: { kind: 'chat-space-tree', id: spaceId }, subscriptionId: subscriptionId(socket) })
    socket.emitServer({ type: 'event', resource: { kind: 'chat-space-tree', id: spaceId }, name: 'snapshot', subscriptionId: subscriptionId(socket), data: snapshot })
  })
  let previous = snapshot
  const publishSnapshot = (next: ChatSpaceTreeDTO) => act(() => {
    socket.emitServer({ type: 'event', resource: { kind: 'chat-space-tree', id: spaceId }, name: 'delta', subscriptionId: subscriptionId(socket), data: {
      ...next,
      removedGroupIds: previous.groups.filter(g => !next.groups.some(item => item.id === g.id)).map(g => g.id),
      removedSessionIds: previous.sessions.filter(s => !next.sessions.some(item => item.id === s.id)).map(s => s.id),
    } })
    previous = next
  })
  return { query, sockets, consume, selectSpace, publishSnapshot, updateSpace }
}

afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks() })
beforeEach(() => {
  localStorage.clear()
  sessionStorage.clear()
  setLocale('en-US')
  mockTabs()
  vi.spyOn(workbenchApi, 'resolveThread').mockImplementation(async threadId => ({
    spaceId, sessionId: publicThreadsTree.sessions.find(session => session.threads.some(item => item.id === threadId))?.id ?? '1',
  }))
})

describe('ChatSpaceShell with ChatSpace data', () => {
  it('keeps a new deletion open after an earlier deletion completes across archive', async () => {
    let finish!: (response: Response) => void
    const pending = new Promise<Response>(resolve => { finish = resolve })
    const remove = vi.fn(() => pending)
    const { updateSpace } = setup(async (_, init) => init?.method === 'DELETE' ? remove() : json(tree), '', [space], {
      groups: ['First', 'Second'].map((name, position) => ({ id: id(71 + position), parentId: null, name, position })), sessions: [],
    })
    fireEvent.keyDown(await screen.findByRole('treeitem', { name: 'First' }), { key: 'Delete' })
    fireEvent.click(screen.getByRole('button', { name: 'Confirm' }))
    expect(remove).toHaveBeenCalledOnce()
    updateSpace({ ...space, archivedAt: 10 })
    expect(screen.queryByRole('alertdialog')).toBeNull()
    updateSpace(space)
    fireEvent.keyDown(screen.getByRole('treeitem', { name: 'Second' }), { key: 'Delete' })
    const next = screen.getByRole('alertdialog', { name: 'Delete Second?' })
    await act(async () => finish(new Response(null, { status: 204 })))
    expect(next).toBeVisible()
  })

  it.each(['F2', 'Delete', 'ContextMenu'])('revokes open directory actions on archive (%s) without blocking navigation', async key => {
    const { updateSpace } = setup()
    const folder = await screen.findByRole('treeitem', { name: 'General' })
    fireEvent.keyDown(folder, { key })
    const role = key === 'ContextMenu' ? 'menu' : key === 'Delete' ? 'alertdialog' : 'dialog'
    expect(screen.getByRole(role)).toBeVisible()
    updateSpace({ ...space, archivedAt: 10 })
    expect(screen.queryByRole(role)).toBeNull()
    expect(screen.queryByRole('button', { name: 'New item' })).toBeNull()
    fireEvent.keyDown(folder, { key: 'ArrowRight' })
    const session = screen.getByRole('treeitem', { name: 'Architecture' })
    for (const row of [folder, session]) {
      expect(row.draggable).toBe(false)
      expect(within(row).queryByRole('button')).toBeNull()
      for (const key of ['r', 'F2', 'Delete', 'd', 'ContextMenu', 'F10']) {
        fireEvent.keyDown(row, { key, shiftKey: key === 'F10' })
        expect(screen.queryByRole('alertdialog')).toBeNull()
        expect(screen.queryByRole('menu')).toBeNull()
        expect(screen.queryByRole('dialog')).toBeNull()
      }
    }
    updateSpace(space)
    expect(screen.queryByRole(role)).toBeNull()
    expect(folder.draggable).toBe(true)
  })

  it.each(['retry', 'account', 'space', '401', '403', '404'])('isolates unsaved schedule edits during snapshot failure: %s', async scenario => {
    const writes = vi.fn()
    const { sockets, query, updateSpace } = setup(async (input, init) => {
      if (init?.method && init.method !== 'GET') writes()
      const url = String(input)
      if (url.endsWith('/tree')) return json({}, Number(scenario) || 503)
      if (url.endsWith('/schedules')) return json([{ id: id(77), title: 'Daily', message: 'Original', ownerUserId: id(1), enabled: false,
        trigger: { type: 'REPEAT', frequency: 'DAILY', time: '09:00' }, timeZone: 'UTC', target: { type: 'NEW_SESSION', cwd: '/' } }])
      return json([])
    })
    fireEvent.click(await screen.findByRole('tab', { name: 'Schedules' }))
    fireEvent.click(await screen.findByRole('button', { name: 'Edit schedule' }))
    fireEvent.change(screen.getByDisplayValue('Daily'), { target: { value: 'Unsubmitted' } })
    const socket = sockets.latest!
    const resource = { kind: 'chat-space-tree', id: spaceId } as const
    act(() => socket.emitServer({ type: 'snapshot-ref', resource, subscriptionId: subscriptionId(socket) }))
    await waitFor(() => expect(query.getQueryData(chatSpaceKeys.tree(spaceId))).toBeUndefined())
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(screen.queryByRole('tab', { name: 'Schedules' })).toBeNull()
    if (Number(scenario)) {
      expect(await screen.findByText('Resource unavailable')).toBeVisible()
      await act(async () => { query.setQueryData(chatSpaceKeys.tree(spaceId), tree) })
      expect(screen.getByText('Resource unavailable')).toBeVisible()
      expect(screen.queryByRole('button', { name: 'Retry loading' })).toBeNull()
    } else {
      if (scenario === 'retry') fireEvent.click(await screen.findByRole('button', { name: 'Retry loading' }))
      else if (scenario === 'space') updateSpace({ ...space, id: id(3) })
      else updateSpace(space, id(9))
      updateSpace(space)
      const scope = { resource, subscriptionId: subscriptionId(socket) }
      act(() => {
        socket.emitServer({ type: 'subscribed', ...scope })
        socket.emitServer({ type: 'event', name: 'snapshot', ...scope, data: tree })
      })
      if (scenario === 'retry') expect(await screen.findByDisplayValue('Unsubmitted')).toBeVisible()
      else {
        fireEvent.click(await screen.findByRole('tab', { name: 'Schedules' }))
        await screen.findByRole('button', { name: 'Edit schedule' })
      }
    }
    if (scenario !== 'retry') expect(screen.queryByDisplayValue('Unsubmitted')).toBeNull()
    expect(writes).not.toHaveBeenCalled()
  })

  it('closes schedule editing on archive and keeps history accessible', async () => {
    const { updateSpace } = setup(async input => {
      const url = String(input)
      if (url.endsWith('/schedules')) return json([{ id: id(77), title: 'Daily', ownerUserId: id(1), enabled: false,
        trigger: { type: 'REPEAT', frequency: 'DAILY', time: '09:00' }, timeZone: 'UTC', target: { type: 'NEW_SESSION', cwd: '/' } }])
      return json(url.includes('/runs') ? { items: [] } : [])
    })
    fireEvent.click(await screen.findByRole('tab', { name: 'Schedules' }))
    fireEvent.click(await screen.findByRole('button', { name: 'Edit schedule' }))
    expect(screen.getByRole('dialog')).toBeVisible()
    updateSpace({ ...space, archivedAt: 10 })
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(screen.getByRole('button', { name: 'Create schedule' })).toBeDisabled()
    const row = within(screen.getByText('Daily').closest('article')!)
    const history = row.getByRole('button', { name: 'History' })
    for (const button of row.getAllByRole('button')) if (button !== history) expect(button).toBeDisabled()
    expect(history).toBeEnabled()
    updateSpace(space)
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(row.getByRole('button', { name: 'Run now' })).toBeEnabled()
  })

  it('shows reconnecting while the event connection backs off before the first tree snapshot', () => {
    const { sockets } = setupWithoutTree()
    const socket = sockets.latest!
    act(() => { socket.open(); socket.fail() })
    expect(screen.getByText('Live updates interrupted. Reconnecting…')).toBeVisible()
  })

  it('shows interrupted when the event connection is terminal before the first tree snapshot', () => {
    const { sockets } = setupWithoutTree()
    const socket = sockets.latest!
    act(() => { socket.open(); socket.closeWith(1008) })
    expect(screen.getByText('Live space updates are interrupted.')).toBeVisible()
  })

  it('validates persisted empty, Thread, and VS Code pane target shapes', () => {
    // Unbound panes hold no draft identity; session creation uses the dialog instead.
    expect(isPaneTarget({ kind: 'empty' })).toBe(true)
    expect(isPaneTarget({ kind: 'draft', draftId: clientId(43) })).toBe(false)
    expect(isPaneTarget({ kind: 'vscode', environmentId: id(40), viewId: clientId(41) })).toBe(true)
    expect(isPaneTarget({ kind: 'thread', threadId: id(42) })).toBe(true)
    expect(isPaneTarget({ kind: 'thread', threadId: 'invalid' })).toBe(false)
  })

  it('translates UI sibling positions to ChatSpace group/session position endpoints', async () => {
    const fetchMock = vi.fn<typeof fetch>(async () => json({}))
    vi.stubGlobal('fetch', fetchMock)
    const sessionRow: TreeRow = { kind: 'session', id: architectureId, name: 'Architecture', parentId: groupId, level: 2, children: [] }
    const nested: TreeRow = { kind: 'folder', id: id(33), name: 'Nested', parentId: groupId, level: 2, children: [sessionRow] }
    const root: TreeRow = { kind: 'folder', id: groupId, name: 'General', parentId: null, level: 1, children: [nested, sessionRow] }
    await moveTreeRow(spaceId, root, { parentId: null, beforeId: id(38), position: 'before' })
    expect(JSON.parse(String(fetchMock.mock.calls[0]?.[1]?.body))).toEqual({ parentId: null, expectedParentId: null, beforeId: id(38) })
    await moveTreeRow(spaceId, sessionRow, { parentId: null, beforeId: null, afterId: id(39), position: 'after' })
    expect(JSON.parse(String(fetchMock.mock.calls[1]?.[1]?.body))).toEqual({ groupId: null, expectedGroupId: groupId, afterId: id(39) })
    await deleteTreeRow(spaceId, { kind: 'folder', id: groupId, parentId: null })
    await deleteTreeRow(spaceId, { kind: 'session', id: architectureId, parentId: groupId })
    expect(fetchMock.mock.calls.map(([path]) => path)).toEqual([
      `/api/chat-spaces/${spaceId}/groups/${groupId}/position`,
      `/api/chat-spaces/${spaceId}/sessions/${architectureId}/position`,
      `/api/chat-spaces/${spaceId}/groups/${groupId}`,
      `/api/chat-spaces/${spaceId}/sessions/${architectureId}?expectedGroupId=${groupId}`,
    ])
  })

  it('renders the flat ChatSpace session directory and only supported navigation', async () => {
    setup()
    const directory = await screen.findByRole('tree', { name: 'Directory' })
    expect(within(directory).getByRole('treeitem', { name: 'General' })).toBeInTheDocument()
    const sessionRow = within(directory).getByRole('treeitem', { name: 'Architecture' })
    expect(sessionRow.querySelector('.lucide-message-circle')).not.toBeNull()
    expect(screen.getByRole('tab', { name: 'Status' })).toBeInTheDocument()
    expect(screen.getByRole('tab', { name: 'Schedules' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Schedules' })).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'New tab' })).toBeEnabled()
  })

  it('creates a session from the root action, retries the identical request, refreshes the directory, and opens its thread', async () => {
    const sessionId = id(70), threadId = id(71), environmentId = id(73), agentId = id(74)
    let current = tree
    let sessionAttempts = 0
    let publish = (_snapshot: ChatSpaceTreeDTO) => {}
    const fetchMock = vi.fn<typeof fetch>(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/tree`) return json(current)
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments/${environmentId}/directories`) {
        return json({ path: '/project', parent: '/', roots: ['/'], directories: [], hasMore: false })
      }
      if (url.pathname.endsWith('/workspace-capability')) return json({ available: false })
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments`) {
        return json([testChatSpaceEnvironment({ id: environmentId, name: 'Local', ownerId: id(1) })])
      }
      if (url.pathname === `/api/chat-spaces/${spaceId}/agents`) {
        return json([{ id: agentId, name: 'Shared Agent', description: null, driver: 'local', runtime: null,
          ownerId: id(1), sharedInSpace: true }])
      }
      if (url.pathname === '/api/platform/agents') {
        return json([{ id: id(75), name: 'Own Agent' }])
      }
      if (url.pathname === `/api/chat-spaces/${spaceId}/sessions` && init?.method === 'POST') {
        sessionAttempts++
        expect(JSON.parse(String(init.body))).toEqual({
          title: 'Planning', environmentId, workspaceMode: 'EXISTING', cwd: '/project', agentId: id(75),
        })
        const key = new Headers(init.headers).get('Idempotency-Key')
        expect(key).toBeTruthy()
        if (sessionAttempts === 1) return json({ code: 'unavailable' }, 503)
        current = { ...tree, sessions: [...tree.sessions, {
      workspaceMode: 'EXISTING' as const,
          id: sessionId, groupId: null, position: 0, title: 'Planning', threads: [{ id: threadId, title: 'Main', cwd: '/project' }],
          environmentId, cwd: '/project', createdByUserId: id(1),
        }] }
        publish(current)
        vi.mocked(workbenchApi.resolveThread).mockResolvedValue({ spaceId, sessionId })
        return json({ sessionId, threadId }, 201)
      }
      return json({}, 404)
    })
    publish = setup(fetchMock).publishSnapshot
    await screen.findByRole('tree', { name: 'Directory' })
    chooseRootAction('New session')
    const dialog = await screen.findByRole('dialog', { name: 'New session' })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Title' }), { target: { value: 'Planning' } })
    await screen.findByText(/Managed directories are unavailable/)
    expect(within(dialog).getByRole('button', { name: 'Directory type' })).toHaveAttribute('data-value', 'MANAGED')
    fireEvent.click(within(dialog).getByRole('button', { name: 'Directory type' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Use existing directory' }))
    const cwdField = await within(dialog).findByRole('combobox', { name: 'Working directory' })
    expect(cwdField).toBeEnabled()
    fireEvent.focus(cwdField)
    fireEvent.click(await within(dialog).findByRole('option', { name: '/project' }))
    await waitFor(() => expect(within(dialog).getByRole('button', { name: 'Create session' })).toBeEnabled())
    fireEvent.click(within(dialog).getByRole('button', { name: 'Create session' }))
    fireEvent.click(await within(dialog).findByRole('button', { name: 'Retry creation' }))
    expect(await screen.findByTestId(`thread-${threadId}`)).toBeInTheDocument()
    expect(sessionAttempts).toBe(2)
    const requests = fetchMock.mock.calls.filter(([input, init]) => String(input).includes('/sessions') && init?.method === 'POST')
    expect(requests).toHaveLength(2)
    expect(new Headers(requests[0]?.[1]?.headers).get('Idempotency-Key'))
      .toBe(new Headers(requests[1]?.[1]?.headers).get('Idempotency-Key'))
    expect(fetchMock.mock.calls.filter(([input]) => String(input).endsWith('/tree'))).toHaveLength(0)
    expect(await screen.findByRole('treeitem', { name: 'Planning' })).toBeInTheDocument()
  })

  it('cancels a new folder dialog without sending a mutation', async () => {
    const fetchMock = vi.fn<typeof fetch>(async () => json(tree))
    setup(fetchMock)
    await screen.findByRole('tree', { name: 'Directory' })
    chooseRootAction('New folder')
    const dialog = await screen.findByRole('dialog', { name: 'New folder' })
    fireEvent.click(within(dialog).getByRole('button', { name: 'Cancel' }))
    await waitFor(() => expect(dialog).not.toBeInTheDocument())
    expect(fetchMock.mock.calls.some(([path]) => String(path).includes('/groups'))).toBe(false)
  })

  it('cancels a group rename dialog without sending a PATCH mutation', async () => {
    const fetchMock = vi.fn<typeof fetch>(async () => json(tree))
    setup(fetchMock)
    const directory = await screen.findByRole('tree', { name: 'Directory' })
    fireEvent.keyDown(within(directory).getByRole('treeitem', { name: 'General' }), { key: 'F2' })
    const dialog = screen.getByRole('dialog', { name: 'Rename General' })
    const input = within(dialog).getByRole('textbox', { name: 'Name' })
    fireEvent.change(input, { target: { value: 'Not saved' } })
    fireEvent.click(within(dialog).getByRole('button', { name: 'Cancel' }))
    await waitFor(() => expect(screen.queryByRole('dialog', { name: 'Rename General' })).not.toBeInTheDocument())
    expect(within(directory).getByRole('treeitem', { name: 'General' })).toBeInTheDocument()
    expect(fetchMock.mock.calls.some(([, init]) => init?.method === 'PATCH')).toBe(false)
  })

  it('opens and closes the narrow sidebar drawer from the ChatSpace directory', async () => {
    vi.stubGlobal('matchMedia', () => ({ matches: true }))
    setup()
    const trigger = await screen.findByRole('button', { name: 'Open sidebar' })
    fireEvent.click(trigger)
    const shell = document.querySelector('.chat-space-shell')!
    expect(shell).toHaveAttribute('data-drawer', 'true')
    fireEvent.keyDown(screen.getByRole('tree', { name: 'Directory' }), { key: 'Escape' })
    await waitFor(() => expect(shell).not.toHaveAttribute('data-drawer'))
  })

  it('opens a Thread deep link', async () => {
    const { consume } = setup(vi.fn(async () => json(tree)), `?thread=${architectureThreadId}`)
    expect(await screen.findByTestId(`thread-${architectureThreadId}`)).toBeInTheDocument()
    expect(consume).toHaveBeenCalledOnce()
  })

  it('opens a second pane beside Thread without losing the Thread binding', async () => {
    const directory = (setup(), await screen.findByRole('tree', { name: 'Directory' }))
    fireEvent.click(within(directory).getByRole('treeitem', { name: 'Architecture' }))
    fireEvent.click(within(directory).getByRole('treeitem', { name: 'Design' }))
    expect(await screen.findByTestId(`thread-${architectureThreadId}`)).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Open VS Code beside' }))
    expect(await screen.findByTestId(`vscode-${clientId(42)}`)).toBeInTheDocument()
    expect(screen.getByTestId(`thread-${architectureThreadId}`)).toBeInTheDocument()
  })

  // 已在本页另一窗格显示的 IDE 视图：打开时直接聚焦该窗格，不弹出窗格选择器，也不重复挂载。
  it('focuses the pane already showing a VS Code view instead of opening it again', async () => {
    const directory = (setup(), await screen.findByRole('tree', { name: 'Directory' }))
    fireEvent.click(within(directory).getByRole('treeitem', { name: 'Architecture' }))
    fireEvent.click(within(directory).getByRole('treeitem', { name: 'Design' }))
    const threadPane = await screen.findByTestId(`thread-${architectureThreadId}`)
    fireEvent.click(screen.getByRole('button', { name: 'Open VS Code beside' }))
    expect(await screen.findByTestId(`vscode-${clientId(42)}`)).toBeInTheDocument()
    fireEvent.pointerDown(threadPane)

    fireEvent.click(screen.getByRole('tab', { name: 'Environments' }))

    fireEvent.click(screen.getByRole('button', { name: 'Open existing VS Code' }))
    expect(document.querySelector('dialog.ws-pane-picker')).toBeNull()
    expect(screen.getAllByTestId(`vscode-${clientId(42)}`)).toHaveLength(1)
    expect(screen.getByTestId(`thread-${architectureThreadId}`)).toBeInTheDocument()
  })

  it('opens a new VS Code target into the focused empty pane', async () => {
    setup()
    fireEvent.click(await screen.findByRole('tab', { name: 'Environments' }))
    fireEvent.click(screen.getByRole('button', { name: 'Open VS Code' }))
    const first = await screen.findByTestId(`vscode-${clientId(41)}`)
    const firstPane = first.closest<HTMLElement>('section[data-pane-id]')!
    fireEvent.click(within(firstPane).getByRole('button', { name: 'Split right' }))
    const emptyPane = document.querySelector<HTMLElement>('section[data-pane-active]')!
    expect(emptyPane.querySelector('.ws-empty-pane')).toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Open another VS Code' }))
    const second = await screen.findByTestId(`vscode-${clientId(42)}`)
    expect(first).toBeInTheDocument()
    expect(second.closest('section[data-pane-id]')).toHaveAttribute('data-pane-active', 'true')
    expect(first.closest('section[data-pane-id]')).not.toHaveAttribute('data-pane-active')
    expect(document.querySelector('dialog.ws-pane-picker')).toBeNull()
  })

  it('opens a VS Code pane from the environment picker', async () => {
    setup()
    fireEvent.click(await screen.findByRole('tab', { name: 'Environments' }))
    fireEvent.click(await screen.findByRole('button', { name: 'Open VS Code' }))
    expect(await screen.findByTestId(`vscode-${clientId(41)}`)).toBeInTheDocument()
  })

  it('resolves each pane of a restored split against its own space', async () => {
    const other = { ...space, id: '99', title: 'Other' }
    const a = clientId(70), b = clientId(71)
    mockTabs({
      layout: { splitId: clientId(72), axis: 'X', ratio: 0.5, first: { paneId: a }, second: { paneId: b } },
      bindings: { [a]: { kind: 'thread', threadId: architectureThreadId }, [b]: { kind: 'thread', threadId: reviewThreadId } },
    })
    vi.mocked(workbenchApi.resolveThread).mockImplementation(async threadId => threadId === reviewThreadId
      ? { spaceId: other.id, sessionId } : { spaceId, sessionId: architectureId })
    const { updateSpace } = setup(undefined, '', [space, other], publicThreadsTree)
    const first = await screen.findByTestId(`thread-${architectureThreadId}`)
    const second = await screen.findByTestId(`thread-${reviewThreadId}`)
    updateSpace(other)
    expect(first).toHaveAttribute('data-space', spaceId)
    expect(second).toHaveAttribute('data-space', other.id)
    expect(first).toBeInTheDocument()
    expect(second).toBeInTheDocument()
  })

  it('keeps restored panes mounted across directory and tab switches without rewriting bindings', async () => {
    const other = { ...space, id: '99', title: 'Other' }
    const paneId = clientId(34)
    const tabs = mockTabs({ layout: { paneId }, bindings: { [paneId]: { kind: 'thread', threadId: architectureThreadId } } },
      { layout: { paneId }, bindings: { [paneId]: { kind: 'vscode', environmentId: '40', directory: '/project' } } })
    const { updateSpace } = setup(undefined, '', [space, other])
    const thread = await screen.findByTestId(`thread-${architectureThreadId}`)
    updateSpace(other)
    expect(thread).toBeVisible()
    expect(thread).toHaveAttribute('data-space', spaceId)
    const buttons = screen.getAllByRole('tab', { name: /^Tab / })
    fireEvent.click(buttons[1]!)
    const ide = await screen.findByText('VS Code view')
    expect(thread).not.toBeVisible()
    fireEvent.click(buttons[0]!)
    expect(ide).toBeInTheDocument()
    expect(thread).toBeVisible()
    expect(tabs.map(tab => tab.version)).toEqual(['0', '0'])
  })
  it('restores a saved Thread pane and resolves its title by Thread ID', async () => {
    const paneId = clientId(34)
    mockTabs({
      layout: { paneId },
      bindings: { [paneId]: { kind: 'thread', threadId: reviewThreadId } },
    })
    setup(undefined, '', undefined, publicThreadsTree)
    expect(await screen.findByTestId(`thread-${reviewThreadId}`)).toBeVisible()
    expect(screen.getByRole('banner', { name: 'Review' })).toBeVisible()
  })

  it('restores independent local IDE views for repeated environment bindings', async () => {
    const first = clientId(34)
    const focused = clientId(35)
    const target = { kind: 'vscode' as const, environmentId: id(40) }
    mockTabs({
      layout: { splitId: clientId(36), axis: 'X', ratio: 0.5, first: { paneId: first }, second: { paneId: focused } },
      bindings: { [first]: target, [focused]: target },
    })
    setup()
    const views = await screen.findAllByText('VS Code view')
    expect(new Set(views.map(view => view.dataset.testid)).size).toBe(2)
  })

  // A stale binding keeps its slot and uses an unavailable header instead of a generic title.
  it('renders an unavailable pane for a saved Thread absent from this space', async () => {
    const paneId = clientId(34)
    mockTabs({
      layout: { paneId },
      bindings: { [paneId]: { kind: 'thread', threadId: reviewThreadId } },
    })
    setup()
    expect(await screen.findByRole('banner', { name: 'Resource unavailable' })).toBeVisible()
  })

  // The Thread row, not its parent session, is the navigation target.
  it('expands a session to show all public Threads and opens the second Thread', async () => {
    setup(undefined, '', undefined, publicThreadsTree)
    const directory = await screen.findByRole('tree', { name: 'Directory' })
    const session = within(directory).getByRole('treeitem', { name: 'Planning' })
    expect(session).toHaveAttribute('aria-expanded', 'false')
    fireEvent.click(session)
    expect(within(directory).getAllByRole('treeitem').filter(row => row.getAttribute('aria-level') === '3')
      .map(row => row.getAttribute('aria-label'))).toEqual(['Planning', 'Review'])
    fireEvent.click(within(directory).getByRole('treeitem', { name: 'Review' }))
    expect(await screen.findByTestId(`thread-${reviewThreadId}`)).toBeVisible()
    expect(screen.getByRole('banner', { name: 'Review' })).toBeVisible()
    expect(screen.queryByTestId(`thread-${initialThreadId}`)).not.toBeInTheDocument()
  })

  // The deep link selects the exact Thread, using the session title only when the Thread title is empty.
  it('opens a visible Thread deep link with its session title fallback', async () => {
    const { consume } = setup(undefined, `?thread=${initialThreadId}`, undefined, publicThreadsTree)
    expect(await screen.findByTestId(`thread-${initialThreadId}`)).toBeVisible()
    expect(screen.getByRole('banner', { name: 'Planning' })).toBeVisible()
    expect(consume).toHaveBeenCalledOnce()
  })

  // An ID missing from the authorized directory must not open a Thread from another space.
  it('rejects a deep link to a Thread absent from the space', async () => {
    const fetchMock = vi.fn<typeof fetch>(async () => json(tree))
    const { consume } = setup(fetchMock, `?thread=${id(50)}`)
    expect(await screen.findByRole('dialog', { name: 'Resource unavailable' })).toBeInTheDocument()
    expect(consume).toHaveBeenCalledOnce()
    expect(fetchMock).not.toHaveBeenCalled()
  })

  it('filters the ChatSpace directory rows by group or session title', async () => {
    setup()
    const directory = await screen.findByRole('tree', { name: 'Directory' })
    const filter = screen.getByRole('searchbox', { name: 'Search directory' })
    fireEvent.change(filter, { target: { value: 'Architecture' } })
    expect(within(directory).getByRole('treeitem', { name: 'Architecture' })).toBeInTheDocument()
    expect(within(directory).getByRole('treeitem', { name: 'General' })).toBeInTheDocument()
    fireEvent.change(filter, { target: { value: 'missing' } })
    expect(within(directory).queryByRole('treeitem', { name: 'Architecture' })).not.toBeInTheDocument()
    expect(screen.getByText('No matching items')).toBeVisible()
  })

  it.each([0, 10])('restores and selects an archived ChatSpace from SpaceMenu (archivedAt=%i)', async archivedAt => {
    const archived: ChatSpaceDTO = { ...space, id: id(52), title: 'Archived', archivedAt }
    const { selectSpace } = setup(vi.fn(async () => json(tree)), '', [space, archived])
    await screen.findByRole('tree', { name: 'Directory' })
    fireEvent.click(screen.getByRole('button', { name: 'Studio' }))
    const menu = screen.getByRole('menu')
    fireEvent.click(within(menu).getAllByRole('menuitem', { name: 'Archived' })[0]!)
    fireEvent.click(within(menu).getAllByRole('menuitem', { name: 'Archived' })[1]!)
    expect(selectSpace).toHaveBeenCalledWith(archived.id)
  })

  it('renames a group with the original name', async () => {
    let current = tree
    let publish = (_snapshot: ChatSpaceTreeDTO) => {}
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/tree`) return json(current)
      if (url.pathname === `/api/chat-spaces/${spaceId}/groups/${groupId}` && init?.method === 'PATCH') {
        expect(JSON.parse(String(init.body))).toEqual({ name: 'Reference', expectedName: 'General' })
        current = { ...tree, groups: [{ ...tree.groups[0]!, name: 'Reference' }] }
        publish(current)
        return new Response(null, { status: 204 })
      }
      return json({}, 404)
    })
    publish = setup(fetchMock).publishSnapshot
    const directory = await screen.findByRole('tree', { name: 'Directory' })
    fireEvent.keyDown(within(directory).getByRole('treeitem', { name: 'General' }), { key: 'F2' })
    const dialog = screen.getByRole('dialog', { name: 'Rename General' })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Name' }), { target: { value: 'Reference' } })
    fireEvent.click(within(dialog).getByRole('button', { name: 'Save' }))
    expect(await within(directory).findByRole('treeitem', { name: 'Reference' })).toBeInTheDocument()
    await waitFor(() => expect(screen.queryByRole('dialog', { name: 'Rename General' })).not.toBeInTheDocument())
  })

  it('renames and deletes a session through the session endpoints', async () => {
    const sessionId = id(60)
    let current: ChatSpaceTreeDTO = { ...tree, sessions: [...tree.sessions, {
      workspaceMode: 'EXISTING' as const,
      id: sessionId, groupId, position: 1, title: 'Before',
      threads: [], environmentId: id(90), cwd: '/project', createdByUserId: id(1),
    }] }
    let publish = (_snapshot: ChatSpaceTreeDTO) => {}
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/tree`) return json(current)
      if (url.pathname === `/api/chat-spaces/${spaceId}/sessions/${sessionId}` && init?.method === 'PATCH') {
        expect(JSON.parse(String(init.body))).toEqual({ title: 'After', expectedTitle: 'Before' })
        current = { ...current, sessions: current.sessions.map(item => item.id === sessionId ? { ...item, title: 'After' } : item) }
        publish(current)
        return new Response(null, { status: 204 })
      }
      if (url.pathname === `/api/chat-spaces/${spaceId}/sessions/${sessionId}` && init?.method === 'DELETE') {
        expect(url.searchParams.get('expectedGroupId')).toBe(groupId)
        current = { ...current, sessions: current.sessions.filter(item => item.id !== sessionId) }
        publish(current)
        return new Response(null, { status: 204 })
      }
      return json({}, 404)
    })
    publish = setup(fetchMock).publishSnapshot
    publish(current)
    const directory = await screen.findByRole('tree', { name: 'Directory' })
    const row = within(directory).getByRole('treeitem', { name: 'Before' })
    fireEvent.keyDown(row, { key: 'F2' })
    const dialog = screen.getByRole('dialog', { name: 'Rename Before' })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Name' }), { target: { value: 'After' } })
    fireEvent.click(within(dialog).getByRole('button', { name: 'Save' }))
    expect(await within(directory).findByRole('treeitem', { name: 'After' })).toBeInTheDocument()
    const renamed = within(directory).getByRole('treeitem', { name: 'After' })
    fireEvent.click(within(renamed).getByRole('button', { name: 'Actions for After' }))
    fireEvent.click(screen.getByRole('menuitem', { name: 'Move to trash' }))
    const confirmation = await screen.findByRole('alertdialog', { name: 'Move After to trash?' })
    fireEvent.click(within(confirmation).getByRole('button', { name: 'Confirm' }))
    await waitFor(() => expect(within(directory).queryByRole('treeitem', { name: 'After' })).not.toBeInTheDocument())
    expect(fetchMock.mock.calls.map(([input, init]) => [String(input), init?.method ?? 'GET']).filter(([path]) => String(path).includes('/sessions/')))
      .toEqual([[`/api/chat-spaces/${spaceId}/sessions/${sessionId}`, 'PATCH'], [`/api/chat-spaces/${spaceId}/sessions/${sessionId}?expectedGroupId=${groupId}`, 'DELETE']])
  })

  it('reports a duplicate folder name and lets the user submit a different name', async () => {
    let current = tree
    let publish = (_snapshot: ChatSpaceTreeDTO) => {}
    const names: string[] = []
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/tree`) return json(current)
      if (url.pathname === `/api/chat-spaces/${spaceId}/groups` && init?.method === 'POST') {
        const body = JSON.parse(String(init.body)) as { name: string }
        names.push(body.name)
        if (body.name === 'General') {
          return new Response(JSON.stringify({
            title: 'A group with this sibling name already exists',
            status: 409, code: 'duplicate', detail: 'A group with this sibling name already exists',
          }), { status: 409, headers: { 'Content-Type': 'application/problem+json' } })
        }
        current = { groups: [...tree.groups, { id: id(41), parentId: null, name: body.name, position: 1 }], sessions: tree.sessions }
        publish(current)
        return json({ id: id(41) }, 201)
      }
      return json({}, 404)
    })
    publish = setup(fetchMock).publishSnapshot
    await screen.findByRole('tree', { name: 'Directory' })
    chooseRootAction('New folder')
    const dialog = await screen.findByRole('dialog', { name: 'New folder' })
    const input = within(dialog).getByRole('textbox', { name: 'Name' })
    fireEvent.change(input, { target: { value: 'General' } })
    fireEvent.click(within(dialog).getByRole('button', { name: 'Create folder' }))
    expect(await within(dialog).findByRole('alert')).toHaveTextContent('This name already exists.')
    expect(input).not.toHaveAttribute('readonly')
    fireEvent.change(input, { target: { value: 'Plans' } })
    fireEvent.click(within(dialog).getByRole('button', { name: 'Create folder' }))
    expect(await screen.findByRole('treeitem', { name: 'Plans' })).toBeInTheDocument()
    expect(names).toEqual(['General', 'Plans'])
  })

  it('explains in the dialog that a folder with content cannot be deleted', async () => {
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/tree`) return json(tree)
      if (url.pathname === `/api/chat-spaces/${spaceId}/groups/${groupId}` && init?.method === 'DELETE') {
        return new Response(JSON.stringify({
          title: 'Conflict', status: 409, code: 'conflict', reason: 'GROUP_NOT_EMPTY',
          detail: 'The group still contains directory entries or schedule targets',
        }), { status: 409, headers: { 'Content-Type': 'application/problem+json' } })
      }
      return json({}, 404)
    })
    setup(fetchMock)
    const directory = await screen.findByRole('tree', { name: 'Directory' })
    fireEvent.click(within(directory).getByRole('button', { name: 'Actions for General' }))
    fireEvent.click(screen.getByRole('menuitem', { name: 'Delete' }))
    const confirmation = await screen.findByRole('alertdialog', { name: 'Delete General?' })
    fireEvent.click(within(confirmation).getByRole('button', { name: 'Confirm' }))
    expect(await within(confirmation).findByRole('alert')).toHaveTextContent('The folder is not empty.')
    expect(within(directory).getByRole('treeitem', { name: 'General' })).toBeInTheDocument()
  })

  it('creates a group through the ChatSpace group endpoint', async () => {
    let current = tree
    let publish = (_snapshot: ChatSpaceTreeDTO) => {}
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/tree`) return json(current)
      if (url.pathname === `/api/chat-spaces/${spaceId}/groups` && init?.method === 'POST') {
        const body = JSON.parse(String(init.body))
        expect(body).toEqual({ parentId: null, name: 'Plans' })
        current = { groups: [...tree.groups, { id: id(40), parentId: null, name: 'Plans', position: 1 }], sessions: tree.sessions }
        publish(current)
        return json({ id: id(40) }, 201)
      }
      return json({}, 404)
    })
    publish = setup(fetchMock).publishSnapshot
    await screen.findByRole('tree', { name: 'Directory' })
    chooseRootAction('New folder')
    const dialog = await screen.findByRole('dialog', { name: 'New folder' })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Name' }), { target: { value: 'Plans' } })
    fireEvent.click(within(dialog).getByRole('button', { name: 'Create folder' }))
    // The dialog closes and the folder is selected once the directory snapshot lists it.
    await waitFor(() => expect(screen.getByRole('treeitem', { name: 'Plans' })).toHaveAttribute('aria-selected', 'true'))
    expect(dialog).not.toBeInTheDocument()
    expect(fetchMock.mock.calls.some(([input]) => String(input).includes(`/api/chat-spaces/${spaceId}/groups`))).toBe(true)
    expect(fetchMock.mock.calls.filter(([input]) => String(input).endsWith('/tree'))).toHaveLength(0)
  })

  // DnD submits placement IDs in content order, and a stale drop must not overwrite a concurrent edit.
  it('refreshes a conflicting session drag and uses the same sibling anchor for a subsequent drop', async () => {
    const sessionId = id(60)
    let snapshot: ChatSpaceTreeDTO = { ...tree, sessions: [...tree.sessions, {
      workspaceMode: 'EXISTING' as const,
      id: sessionId, groupId, position: 1, title: '',
      threads: [], environmentId: id(90), cwd: '/project', createdByUserId: id(1),
    }] }
    let publish = (_snapshot: ChatSpaceTreeDTO) => {}
    const anchors: string[] = []
    const fetchMock = vi.fn(async (path: RequestInfo | URL, init?: RequestInit) => {
      if (String(path).endsWith('/tree')) return json(snapshot)
      expect(path).toBe(`/api/chat-spaces/${spaceId}/sessions/${sessionId}/position`)
      const body = JSON.parse(String(init?.body))
      anchors.push(body.beforeId)
      expect(body).toEqual({ groupId, expectedGroupId: groupId, beforeId: architectureId })
      if (anchors.length === 1) {
        snapshot = { ...snapshot, sessions: snapshot.sessions.map(item => item.id === architectureId ? { ...item, title: 'Updated session' } : item) }
        publish(snapshot)
        return new Response(JSON.stringify({ code: 'conflict', reason: 'DIRECTORY_CHANGED' }), { status: 409, headers: { 'Content-Type': 'application/problem+json' } })
      }
      snapshot = { ...snapshot, sessions: snapshot.sessions.map(item => ({ ...item, position: item.id === sessionId ? 0 : 1 })) }
      publish(snapshot)
      return new Response(null, { status: 204 })
    })
    const { sockets, publishSnapshot } = setup(fetchMock)
    publish = publishSnapshot
    publish(snapshot)
    const directory = await screen.findByRole('tree')
    const source = within(directory).getByRole('treeitem', { name: '/project' })
    let target = within(directory).getByRole('treeitem', { name: 'Architecture' })
    const hitTest = Object.getOwnPropertyDescriptor(document, 'elementFromPoint')
    Object.defineProperty(document, 'elementFromPoint', { configurable: true, value: () => target })
    function dropBeforeTarget() {
      vi.spyOn(target, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 0, 100, 20))
      fireEvent(source, Object.assign(new Event('dragstart', { bubbles: true, cancelable: true }), { dataTransfer: { setData: vi.fn() } }))
      fireEvent(target, Object.assign(new Event('drop', { bubbles: true, cancelable: true }), { clientX: 10, clientY: 2 }))
    }
    try {
      dropBeforeTarget()
      const conflict = await screen.findByRole('dialog', { name: /The space changed/ })
      act(() => {
        const socket = sockets.latest!
        const resource = { kind: 'chat-space-tree' as const, id: spaceId }
        socket.emitServer({ type: 'subscribed', resource, subscriptionId: subscriptionId(socket) })
        socket.emitServer({ type: 'event', resource, subscriptionId: subscriptionId(socket), name: 'snapshot', data: snapshot })
      })
      target = within(directory).getByRole('treeitem', { name: 'Updated session' })
      fireEvent.click(within(conflict).getByRole('button', { name: 'Close' }))
      dropBeforeTarget()
      await waitFor(() => expect(within(directory).getAllByRole('treeitem').map(row => row.getAttribute('aria-label')))
        .toEqual(['General', '/project', 'Updated session']))
      expect(anchors).toEqual([architectureId, architectureId])
    } finally {
      if (hitTest) Object.defineProperty(document, 'elementFromPoint', hitTest)
      else Reflect.deleteProperty(document, 'elementFromPoint')
    }
  })

  it.each([
    ['unrelated', null],
    ['source removed', 'the dragged item is no longer available'],
    ['source moved', 'the dragged item has already moved'],
    ['target removed', 'the drop target is no longer available'],
    ['target moved', 'the drop target has moved'],
    ['reordered', 'the order around the dragged item or drop target changed'],
  ] as const)('revalidates a marked drop after a %s snapshot', async (change, message) => {
    const fetchMock = vi.fn<typeof fetch>(async () => new Response(null, { status: 204 }))
    const { publishSnapshot } = setup(fetchMock, '', [space], publicThreadsTree)
    const directory = await screen.findByRole('tree')
    const source = within(directory).getByRole('treeitem', { name: 'Planning' })
    const target = within(directory).getByRole('treeitem', { name: 'Architecture' })
    let hit: HTMLElement = target
    const hitTest = Object.getOwnPropertyDescriptor(document, 'elementFromPoint')
    Object.defineProperty(document, 'elementFromPoint', { configurable: true, value: () => hit })
    const drag = (element: HTMLElement, type: string) => fireEvent(element, Object.assign(new Event(type, { bubbles: true, cancelable: true }), {
      clientX: 10, clientY: 10, dataTransfer: { setData: vi.fn() },
    }))
    try {
      vi.spyOn(target, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 0, 200, 40))
      drag(source, 'dragstart')
      drag(target, 'dragover')
      expect(target).toHaveAttribute('data-tree-drop', 'before')
      publishSnapshot({ ...publicThreadsTree,
        groups: [...tree.groups, { id: id(88), name: 'Added folder', parentId: null, position: 1 }],
        sessions: publicThreadsTree.sessions.filter(item => !(change === 'source removed' && item.id === sessionId)
          && !(change === 'target removed' && item.id === architectureId)).map(item =>
          (change === 'source moved' && item.id === sessionId) || (change === 'target moved' && item.id === architectureId)
            ? { ...item, groupId: null } : change === 'reordered' ? { ...item, position: 1 - item.position } : item),
      })
      hit = await within(directory).findByRole('treeitem', { name: 'Added folder' })
      vi.spyOn(hit, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 0, 200, 40))
      if (message) {
        expect(await screen.findByRole('dialog', { name: `Move canceled: ${message}.` })).toBeInTheDocument()
        expect(source).not.toHaveAttribute('data-tree-dragging')
      } else expect(target).toHaveAttribute('data-tree-drop', 'before')
      drag(hit, 'drop')
      if (message) expect(fetchMock).not.toHaveBeenCalled()
      else {
        expect(fetchMock).toHaveBeenCalledTimes(1)
        expect(JSON.parse(String(fetchMock.mock.calls[0]?.[1]?.body))).toEqual({ groupId, expectedGroupId: groupId, beforeId: architectureId })
      }
    } finally {
      if (hitTest) Object.defineProperty(document, 'elementFromPoint', hitTest)
      else Reflect.deleteProperty(document, 'elementFromPoint')
    }
  })

  it('keeps ChatSpace metadata events separate from the pushed directory tree', () => {
    const fetchMock = vi.fn(async () => json(tree))
    const { sockets, query } = setup(fetchMock)
    const socket = sockets.latest!
    act(() => socket.emitServer({ type: 'event', resource: { kind: 'chat-space', id: spaceId }, name: 'changed', data: {} }))
    expect(query.getQueryData(chatSpaceKeys.tree(spaceId))).toEqual(tree)
    expect(fetchMock).not.toHaveBeenCalled()
  })

  it('skips unchanged rename and waits for the live delta before showing a new name', async () => {
    const sessionItem = {
      workspaceMode: 'EXISTING' as const,
      id: sessionId, groupId, position: 1, title: 'Planning',
      threads: [], environmentId: id(90), cwd: '/project', createdByUserId: id(1),
    }
    const initial: ChatSpaceTreeDTO = { ...tree, sessions: [...tree.sessions, sessionItem] }
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      if (String(input) === `/api/chat-spaces/${spaceId}/sessions/${sessionId}` && init?.method === 'PATCH') {
        expect(JSON.parse(String(init.body))).toEqual({ title: 'Launch', expectedTitle: 'Planning' })
        return new Response(null, { status: 204 })
      }
      return json({}, 404)
    })
    const { sockets } = setup(fetchMock, '', [space], initial)
    const directory = await screen.findByRole('tree', { name: 'Directory' })

    // 未改动名称提交：直接关弹窗，不发起请求。
    fireEvent.keyDown(within(directory).getByRole('treeitem', { name: 'Planning' }), { key: 'F2' })
    const unchangedDialog = screen.getByRole('dialog', { name: 'Rename Planning' })
    fireEvent.click(within(unchangedDialog).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    expect(fetchMock).not.toHaveBeenCalled()

    fireEvent.keyDown(within(directory).getByRole('treeitem', { name: 'Planning' }), { key: 'r' })
    const dialog = screen.getByRole('dialog', { name: 'Rename Planning' })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Name' }), { target: { value: 'Launch' } })
    fireEvent.click(within(dialog).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(dialog).not.toBeInTheDocument())
    expect(within(directory).getByRole('treeitem', { name: 'Planning' })).toBeInTheDocument()
    const socket = sockets.latest!
    const sentBefore = socket.sent.length
    act(() => {
      socket.emitServer({
        type: 'event',
        resource: { kind: 'chat-space-tree', id: spaceId },
        name: 'delta',
        subscriptionId: subscriptionId(socket),
        data: {
          groups: [],
          removedGroupIds: [],
          sessions: [{ ...sessionItem, title: 'Launch' }],
          removedSessionIds: [],
        },
      })
    })
    expect(await within(directory).findByRole('treeitem', { name: 'Launch' })).toBeInTheDocument()
    expect(socket.sent.slice(sentBefore)).toEqual([])
  })

  it('submits the original title once after an unrelated live change', async () => {
    const sessionItem = {
      workspaceMode: 'EXISTING' as const,
      id: sessionId, groupId, position: 1, title: 'Before',
      threads: [], environmentId: id(90), cwd: '/project', createdByUserId: id(1),
    }
    const initial: ChatSpaceTreeDTO = { ...tree, sessions: [...tree.sessions, sessionItem] }
    const latestSnapshot: ChatSpaceTreeDTO = { ...initial, groups: [{ ...tree.groups[0]!, name: 'Updated folder' }] }
    const titles: string[] = []
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const path = String(input)
      if (path === `/api/chat-spaces/${spaceId}/tree`) return json(latestSnapshot)
      if (path === `/api/chat-spaces/${spaceId}/sessions/${sessionId}` && init?.method === 'PATCH') {
        const body = JSON.parse(String(init.body))
        titles.push(body.expectedTitle)
        publishSnapshot({ ...latestSnapshot, sessions: [...tree.sessions, { ...sessionItem, title: body.title }] })
        return new Response(null, { status: 204 })
      }
      return json({}, 404)
    })
    const { publishSnapshot } = setup(fetchMock, '', [space], initial)
    const directory = await screen.findByRole('tree', { name: 'Directory' })

    fireEvent.keyDown(within(directory).getByRole('treeitem', { name: 'Before' }), { key: 'F2' })
    const dialog = screen.getByRole('dialog', { name: 'Rename Before' })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Name' }), { target: { value: 'Recovered' } })
    publishSnapshot(latestSnapshot)
    await within(directory).findByRole('treeitem', { name: 'Updated folder' })
    fireEvent.click(within(dialog).getByRole('button', { name: 'Save' }))

    expect(await within(directory).findByRole('treeitem', { name: 'Recovered' })).toBeInTheDocument()
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    expect(titles).toEqual(['Before'])
  })

  // 冲突后同一目标已被改名或删除时不重试；已是所需名称则在弹窗内说明。
  it.each([
    { currentName: 'Other', message: 'This item was renamed to “Other”.' },
    { currentName: null, message: 'This item is no longer available. You can still copy your draft.' },
    { currentName: 'Recovered', message: null },
  ])('does not retry after a conflict when the target name is $currentName', async ({ currentName, message }) => {
    const latest: ChatSpaceTreeDTO = currentName === null
      ? { sessions: [], groups: [] }
      : { ...tree, groups: [{ ...tree.groups[0]!, name: currentName }] }
    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      if (String(input) === `/api/chat-spaces/${spaceId}/groups/${groupId}` && init?.method === 'PATCH') {
        return new Response(JSON.stringify({ code: 'conflict', reason: 'DIRECTORY_CHANGED' }), { status: 409, headers: { 'Content-Type': 'application/problem+json' } })
      }
      if (String(input) === `/api/chat-spaces/${spaceId}/tree`) return json(latest)
      return json({}, 404)
    })
    const { sockets } = setup(fetchMock)
    const directory = await screen.findByRole('tree', { name: 'Directory' })

    fireEvent.keyDown(within(directory).getByRole('treeitem', { name: 'General' }), { key: 'F2' })
    const dialog = screen.getByRole('dialog', { name: 'Rename General' })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Name' }), { target: { value: 'Recovered' } })
    fireEvent.click(within(dialog).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(sockets.latest!.sent).toContainEqual({ type: 'unsubscribe', resource: { kind: 'chat-space-tree', id: spaceId } }))
    act(() => {
      const resource = { kind: 'chat-space-tree' as const, id: spaceId }
      sockets.latest!.emitServer({ type: 'subscribed', resource, subscriptionId: subscriptionId(sockets.latest!) })
      sockets.latest!.emitServer({ type: 'event', resource, subscriptionId: subscriptionId(sockets.latest!), name: 'snapshot', data: latest })
    })

    if (message) expect(await within(dialog).findByRole('alert')).toHaveTextContent(message)
    else expect(await within(dialog).findByRole('status')).toHaveTextContent('The current name is already “Recovered”.')
    expect(fetchMock.mock.calls.filter(([, init]) => init?.method === 'PATCH')).toHaveLength(1)
  })

  it.each(['use', 'keep'])('requires a choice to %s the draft after a live rename', async choice => {
    const fetchMock = vi.fn<typeof fetch>(async () => new Response(null, { status: 204 }))
    const { publishSnapshot } = setup(fetchMock)
    const directory = await screen.findByRole('tree', { name: 'Directory' })

    fireEvent.keyDown(within(directory).getByRole('treeitem', { name: 'Architecture' }), { key: 'F2' })
    const dialog = screen.getByRole('dialog', { name: 'Rename Architecture' })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Name' }), { target: { value: 'Recovered' } })
    publishSnapshot({ ...tree, sessions: [{ ...tree.sessions[0]!, title: 'Other' }] })
    expect(await within(directory).findByRole('treeitem', { name: 'Other' })).toBeInTheDocument()
    const save = within(dialog).getByRole('button', { name: 'Save' })
    expect(within(dialog).getByRole('alert')).toHaveTextContent('This item was renamed to “Other”.')
    expect(save).toBeDisabled()
    expect(fetchMock).not.toHaveBeenCalled()
    fireEvent.click(within(dialog).getByRole('button', { name: choice === 'keep' ? 'Keep my draft' : 'Use current name' }))
    expect(within(dialog).getByRole('textbox')).toHaveValue(choice === 'keep' ? 'Recovered' : 'Other')
    fireEvent.click(save)
    await waitFor(() => expect(dialog).not.toBeInTheDocument())
    if (choice === 'keep') {
      expect(fetchMock).toHaveBeenCalledTimes(1)
      expect(JSON.parse(String(fetchMock.mock.calls[0]?.[1]?.body))).toEqual({ title: 'Recovered', expectedTitle: 'Other' })
    } else expect(fetchMock).not.toHaveBeenCalled()
  })

  it.each(['unrelated', 'moved', 'removed'])('preserves the composing rename draft through a %s snapshot', async change => {
    const fetchMock = vi.fn<typeof fetch>(async () => new Response(null, { status: 204 }))
    const { publishSnapshot } = setup(fetchMock)
    const directory = await screen.findByRole('tree')
    fireEvent.keyDown(within(directory).getByRole('treeitem', { name: 'Architecture' }), { key: 'F2' })
    const dialog = screen.getByRole('dialog', { name: 'Rename Architecture' })
    const input = within(dialog).getByRole<HTMLInputElement>('textbox')
    const save = within(dialog).getByRole('button', { name: 'Save' })
    fireEvent.compositionStart(input)
    fireEvent.input(input, { target: { value: '中文名称草稿' } })
    input.setSelectionRange(1, 4)
    publishSnapshot({ ...tree, groups: [{ ...tree.groups[0]!, name: 'Updated folder' }],
      sessions: change === 'removed' ? [] : [{ ...tree.sessions[0]!, groupId: change === 'moved' ? null : groupId }],
    })
    await within(directory).findByRole('treeitem', { name: 'Updated folder' })
    expect(within(dialog).getByRole('textbox')).toBe(input)
    expect(input).toHaveValue('中文名称草稿')
    expect(input).toHaveFocus()
    expect([input.selectionStart, input.selectionEnd]).toEqual([1, 4])
    expect(save).toBeDisabled()
    fireEvent.compositionEnd(input)
    if (change === 'removed') {
      expect(within(dialog).getByRole('alert')).toHaveTextContent('You can still copy your draft.')
      expect(input).toHaveAttribute('readonly')
      expect(save).toBeDisabled()
      expect(fetchMock).not.toHaveBeenCalled()
    } else {
      expect(within(dialog).queryByRole('alert')).not.toBeInTheDocument()
      fireEvent.click(save)
      await waitFor(() => expect(dialog).not.toBeInTheDocument())
      expect(JSON.parse(String(fetchMock.mock.calls[0]?.[1]?.body))).toEqual({ title: '中文名称草稿', expectedTitle: 'Architecture' })
    }
  })

  it.each(['unrelated', 'moved', 'removed', 'contents'])('keeps deletion confirmation precise after a %s change', async change => {
    const fetchMock = vi.fn<typeof fetch>(async () => new Response(null, { status: 204 }))
    const { publishSnapshot } = setup(fetchMock)
    const directory = await screen.findByRole('tree')
    fireEvent.keyDown(within(directory).getByRole('treeitem', { name: 'Architecture' }), { key: 'Delete' })
    const dialog = screen.getByRole('alertdialog', { name: 'Move Architecture to trash?' })
    publishSnapshot({ ...tree, groups: [{ ...tree.groups[0]!, name: 'Updated folder' }],
      sessions: change === 'removed' ? [] : [{ ...tree.sessions[0]!, groupId: change === 'moved' ? null : groupId,
        threads: change === 'contents' ? [] : tree.sessions[0]!.threads }],
    })
    await within(directory).findByRole('treeitem', { name: 'Updated folder' })
    expect(screen.getByRole('alertdialog')).toBe(dialog)
    if (change === 'removed') {
      expect(within(dialog).getByRole('alert')).toHaveTextContent('This item is no longer available.')
      expect(within(dialog).getByRole('button', { name: 'Confirm' })).toBeDisabled()
      expect(fetchMock).not.toHaveBeenCalled()
      return
    }
    if (change !== 'unrelated') {
      expect(within(dialog).getByRole('alert')).toHaveTextContent(change === 'moved' ? 'This item has moved' : 'contents affected by this deletion have changed')
      fireEvent.click(within(dialog).getByRole('button', { name: 'Review changes' }))
      expect(fetchMock).not.toHaveBeenCalled()
    } else expect(within(dialog).queryByRole('alert')).not.toBeInTheDocument()
    fireEvent.click(within(dialog).getByRole('button', { name: 'Confirm' }))
    await waitFor(() => expect(dialog).not.toBeInTheDocument())
    expect(fetchMock).toHaveBeenCalledExactlyOnceWith(`/api/chat-spaces/${spaceId}/sessions/${architectureId}?expectedGroupId=${change === 'moved' ? 'root' : groupId}`,
      expect.objectContaining({ method: 'DELETE' }))
  })

  // 意图：验证空窗格不渲染「浏览目录」按钮，且在分屏 B 选择与窗格 A 相同的 Thread 时保留窗格 A 不变。
  it('hides Browse directory on empty panes and allows opening the same Thread in two panes', async () => {
    const first = clientId(71), second = clientId(72)
    mockTabs({
      layout: { splitId: clientId(73), axis: 'X', ratio: 0.5, first: { paneId: first }, second: { paneId: second } },

      bindings: { [first]: { kind: 'thread', threadId: initialThreadId }, [second]: { kind: 'empty' } },
    })
    setup(vi.fn(async () => json(publicThreadsTree)), '', [space], publicThreadsTree)
    const directory = await screen.findByRole('tree', { name: 'Directory' })
    expect(screen.queryByRole('button', { name: 'Browse directory' })).not.toBeInTheDocument()
    expect(await screen.findAllByTestId(`thread-${initialThreadId}`)).toHaveLength(1)
    fireEvent.pointerDown(document.querySelector(`[data-pane-id="${second}"] [data-pane-content]`)!)

    fireEvent.click(within(directory).getAllByRole('treeitem', { name: 'Planning' })[1]!)
    await waitFor(() => expect(screen.getAllByTestId(`thread-${initialThreadId}`)).toHaveLength(2))
  })

  it('discards a stale HTTP recovery when a fresh snapshot-ref follows a rename', async () => {
    let resolveStaleTree: ((res: Response) => void) | undefined
    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const path = String(input)
      if (path === `/api/chat-spaces/${spaceId}/tree`) {
        if (resolveStaleTree) return json({ ...tree, groups: [{ ...tree.groups[0]!, name: 'Reference' }] })
        return new Promise<Response>(resolve => { resolveStaleTree = resolve })
      }
      if (path === `/api/chat-spaces/${spaceId}/groups/${groupId}` && init?.method === 'PATCH') {
        expect(JSON.parse(String(init.body))).toEqual({ name: 'Reference', expectedName: 'General' })
        return new Response(null, { status: 204 })
      }
      return json({}, 404)
    })
    const { query, sockets } = setup(fetchMock)
    const directory = await screen.findByRole('tree', { name: 'Directory' })

    // Trigger an in-flight HTTP recovery before rename completes.
    act(() => {
      sockets.latest!.emitServer({ type: 'snapshot-ref', subscriptionId: subscriptionId(sockets.latest!), resource: { kind: 'chat-space-tree', id: spaceId } })
    })
    await waitFor(() => expect(fetchMock).toHaveBeenCalledWith(`/api/chat-spaces/${spaceId}/tree`, expect.anything()))

    fireEvent.keyDown(within(directory).getByRole('treeitem', { name: 'General' }), { key: 'F2' })
    const dialog = screen.getByRole('dialog', { name: 'Rename General' })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Name' }), { target: { value: 'Reference' } })
    fireEvent.click(within(dialog).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    act(() => sockets.latest!.emitServer({ type: 'snapshot-ref', subscriptionId: subscriptionId(sockets.latest!), resource: { kind: 'chat-space-tree', id: spaceId } }))
    await act(async () => { resolveStaleTree!(json(tree)) })
    expect(await within(directory).findByRole('treeitem', { name: 'Reference' })).toBeInTheDocument()
    expect(query.getQueryData<ChatSpaceTreeDTO>(chatSpaceKeys.tree(spaceId))?.groups[0]?.name).toBe('Reference')
  })

})
