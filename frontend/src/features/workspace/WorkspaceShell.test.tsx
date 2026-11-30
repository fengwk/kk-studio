import { useState } from 'react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApplicationEventProvider } from '@/shared/app-events'
import type { ChatSpaceDTO, WorkspaceTreeDTO } from '@/shared/api/generated/contracts'
import { setLocale } from '@/shared/i18n'
import { FakeWebSocketHarness } from '@/test-support/fake-websocket'
import type { PaneOpenTarget, PaneRendererProps, PaneRenderers, PaneTarget } from './pane-target'
import { isPaneTarget } from './pane-target'
import { workspaceKeys } from './queries'
import type { TreeRow } from './resource-tree'
import { deleteTreeRow, moveTreeRow } from './workspace-api'
import { WorkspaceShell } from './WorkspaceShell'

const id = (n: number) => `10000000-0000-4000-8000-${String(n).padStart(12, '0')}`
const userId = id(1)
const spaceId = id(2)
const space2Id = id(3)
const archivedSpaceId = id(4)
const folder1Id = id(10)
const folder2Id = id(11)
const session1Id = id(20)
const thread1Id = id(21)
const thread2Id = id(22)
const session2Id = id(23)
const thread3Id = id(24)
const canvas1Id = id(30)
const env1Id = id(40)
const view1Id = id(41)
const view2Id = id(42)

const baseSpaces: ChatSpaceDTO[] = [
  {
    id: spaceId,
    title: 'Studio',
    defaultAgentName: 'Coder',
    defaultEnvironmentId: null,
    defaultYoloEnabled: false,
    archivedAt: null,
    version: '1',
  },
  {
    id: space2Id,
    title: 'Lab',
    defaultAgentName: null,
    defaultEnvironmentId: null,
    defaultYoloEnabled: false,
    archivedAt: null,
    version: '1',
  },
  {
    id: archivedSpaceId,
    title: 'Old Space',
    defaultAgentName: null,
    defaultEnvironmentId: null,
    defaultYoloEnabled: false,
    archivedAt: 1000,
    version: '1',
  },
]

function makeTree(): WorkspaceTreeDTO {
  return {
    treeVersion: '5',
    folders: [
      {
        id: folder1Id,
        name: 'General',
        children: [
          { id: folder2Id, name: 'Nested', children: [], resources: [] },
        ],
        resources: [
          {
            id: session1Id,
            title: 'Debug Session',
            kind: 'SESSION',
            threads: [
              { id: thread1Id, title: 'Main Thread', state: 'NEEDS_YOU', lastActivityAt: 10, version: '1' },
              { id: thread2Id, title: 'Worker Thread', state: 'RUNNING', lastActivityAt: 20, version: '2' },
            ],
          },
          {
            id: session2Id,
            title: 'Solo Session',
            kind: 'SESSION',
            threads: [
              { id: thread3Id, title: 'Only Thread', state: 'WAITING', lastActivityAt: 30, version: '1' },
            ],
          },
          {
            id: canvas1Id,
            title: 'Architecture Canvas',
            kind: 'CANVAS',
            threads: [],
          },
        ],
      },
    ],
  }
}

function jsonResponse(body: unknown, status = 200) {
  return new Response(body === undefined ? null : JSON.stringify(body), {
    status,
    headers: { 'Content-Type': status >= 400 ? 'application/problem+json' : 'application/json' },
  })
}

function createStubRenderers(): Partial<PaneRenderers> {
  return {
    draft: ({ target, active, openBeside, onUnsentChange, replace, openSpaceSettings }) => (
      <div data-testid={`draft-${target.draftId}`} data-active={String(active)}>
        <span>Draft {target.folderId ?? 'root'}</span>
        <button type="button" onClick={() => onUnsentChange(true)}>mark-unsent</button>
        <button type="button" onClick={() => onUnsentChange(false)}>clear-unsent</button>
        <button type="button" onClick={() => openBeside({ kind: 'canvas', canvasId: canvas1Id })}>open-beside-canvas</button>
        <button type="button" onClick={() => replace({ kind: 'thread', threadId: thread1Id })}>replace-thread</button>
        <button type="button" onClick={() => replace({ kind: 'vscode', environmentId: env1Id, viewId: view1Id })}>replace-vscode</button>
        <button type="button" onClick={openSpaceSettings}>open-settings</button>
      </div>
    ),
    thread: ({ target }) => <div data-testid={`thread-${target.threadId}`}>Thread {target.threadId}</div>,
    canvas: ({ target }) => <div data-testid={`canvas-${target.canvasId}`}>Canvas {target.canvasId}</div>,
    vscode: ({ target, onTitleChange }) => (
      <div data-testid={`vscode-${target.viewId}`}>
        <span>VSCode {target.viewId}</span>
        <button type="button" onClick={() => onTitleChange?.(`VS Code · Dev · ${target.viewId.slice(-4)}`)}>set-vscode-title</button>
        <button type="button" onClick={() => onTitleChange?.(undefined)}>clear-vscode-title</button>
      </div>
    ),
  }
}

describe('pane-target and workspace-api', () => {
  it('validates PaneTarget shapes strictly', () => {
    expect(isPaneTarget(null)).toBe(false)
    expect(isPaneTarget({ kind: 'unknown' })).toBe(false)
    expect(isPaneTarget({ kind: 'draft', draftId: id(1) })).toBe(true)
    expect(isPaneTarget({ kind: 'draft', draftId: id(1), folderId: id(2) })).toBe(true)
    expect(isPaneTarget({ kind: 'draft', draftId: id(1), extra: 1 })).toBe(false)
    expect(isPaneTarget({ kind: 'draft', draftId: 'bad' })).toBe(false)
    expect(isPaneTarget({ kind: 'thread', threadId: id(1) })).toBe(true)
    expect(isPaneTarget({ kind: 'thread', threadId: id(1), extra: 1 })).toBe(false)
    expect(isPaneTarget({ kind: 'canvas', canvasId: id(1), viewSlot: 0 })).toBe(true)
    expect(isPaneTarget({ kind: 'vscode', environmentId: id(1), viewId: id(2) })).toBe(true)
    expect(isPaneTarget({ kind: 'vscode', environmentId: id(1), viewId: 'nope' })).toBe(false)
  })

  it('dispatches moveTreeRow and deleteTreeRow requests correctly and rejects moving threads', async () => {
    const fetchMock = vi.fn(async () => jsonResponse({}))
    vi.stubGlobal('fetch', fetchMock)

    const folderRow: TreeRow = { kind: 'folder', id: folder1Id, name: 'General', parentId: null, level: 1, children: [] }
    const sessionRow: TreeRow = { kind: 'session', id: session1Id, name: 'Sess', parentId: folder1Id, level: 2, children: [] }
    const canvasRow: TreeRow = { kind: 'canvas', id: canvas1Id, name: 'Canv', parentId: folder1Id, level: 2, children: [] }
    const threadRow: TreeRow = {
      kind: 'thread',
      id: thread1Id,
      name: 'Main',
      parentId: session1Id,
      level: 3,
      children: [],
      thread: { id: thread1Id, title: 'Main', state: 'IDLE', lastActivityAt: 1, version: '2' },
    }

    await moveTreeRow(spaceId, folderRow, { parentId: folder2Id, beforeId: null, position: 'into' }, '5')
    await moveTreeRow(spaceId, sessionRow, { parentId: folder2Id, beforeId: null, position: 'into' }, '5')
    await moveTreeRow(spaceId, canvasRow, { parentId: folder2Id, beforeId: null, position: 'into' }, '5')
    expect(() => moveTreeRow(spaceId, threadRow, { parentId: folder2Id, beforeId: null, position: 'into' }, '5')).toThrow('Threads cannot be moved')

    await deleteTreeRow(spaceId, { kind: 'folder', id: folder1Id, expectedTreeVersion: '5' })
    await deleteTreeRow(spaceId, { kind: 'session', id: session1Id, expectedTreeVersion: '5' })
    await deleteTreeRow(spaceId, { kind: 'thread', id: thread1Id, expectedTreeVersion: '5', expectedVersion: '2' })
    await deleteTreeRow(spaceId, { kind: 'canvas', id: canvas1Id, expectedTreeVersion: '5', expectedRevision: '9' })

    expect(fetchMock).toHaveBeenCalledTimes(7)
    vi.unstubAllGlobals()
  })
})

describe('WorkspaceShell', () => {
  beforeEach(() => {
    setLocale('en-US')
    localStorage.clear()
    vi.stubGlobal('fetch', vi.fn())
  })

  afterEach(() => {
    setLocale('zh-CN')
    localStorage.clear()
    vi.unstubAllGlobals()
  })

  function renderShell(overrides: {
    search?: string
    consume?: () => void
    closeView?: (viewId: string) => Promise<boolean>
    selectSpace?: (id: string) => void
    openInteraction?: (spaceId: string, threadId: string) => void
    goToSettings?: () => void
    spaces?: ChatSpaceDTO[]
    renderers?: Partial<PaneRenderers>
  } = {}) {
    const sockets = new FakeWebSocketHarness()
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const selectSpace = overrides.selectSpace ?? vi.fn()
    const openInteraction = overrides.openInteraction ?? vi.fn()
    const goToSettings = overrides.goToSettings ?? vi.fn()
    const closeView = overrides.closeView ?? vi.fn(async () => true)
    const consume = overrides.consume ?? vi.fn()
    let removeViewFn: ((viewId: string) => void) | undefined
    let envHelpers: { open: (t: PaneOpenTarget) => void } | undefined

    const view = render(
      <QueryClientProvider client={queryClient}>
        <ApplicationEventProvider socketFactory={sockets.factory}>
          <WorkspaceShell
            userId={userId}
            space={(overrides.spaces ?? baseSpaces)[0]!}
            spaces={overrides.spaces ?? baseSpaces}
            selectSpace={selectSpace}
            openInteraction={openInteraction}
            goToSettings={goToSettings}
            renderers={overrides.renderers ?? createStubRenderers()}
            account={unsent => <span data-testid="account-unsent">{String(unsent)}</span>}
            environments={props => {
              envHelpers = props
              return (
                <div>
                  <button type="button" onClick={() => props.open({ kind: 'vscode', environmentId: env1Id, viewId: view1Id })}>open-env-vscode</button>
                  <button type="button" onClick={() => props.open({ kind: 'vscode', environmentId: env1Id, viewId: view2Id })}>open-env-vscode-2</button>
                </div>
              )
            }}
            closeView={closeView}
            wrapPanes={(content, remove) => {
              removeViewFn = remove
              return <div data-testid="pane-wrapper">{content}</div>
            }}
            link={{ search: overrides.search ?? '', consume }}
          />
        </ApplicationEventProvider>
      </QueryClientProvider>,
    )

    return {
      view,
      sockets,
      queryClient,
      selectSpace,
      openInteraction,
      goToSettings,
      closeView,
      consume,
      getRemoveView: () => removeViewFn,
      getEnvHelpers: () => envHelpers,
    }
  }

  it('does not render a second Canvas pane for a duplicate persisted scope', async () => {
    // Restore through the workspace, where bindings are reconciled before pane content mounts.
    const first = id(60), second = id(61)
    const target = { kind: 'canvas', canvasId: canvas1Id, viewSlot: 0 }
    localStorage.setItem(`workspace-panes:${JSON.stringify([userId, spaceId])}`, JSON.stringify({
      version: 1,
      layout: { splitId: id(62), axis: 'X', ratio: 0.5, first: { paneId: first }, second: { paneId: second } },
      focusedPaneId: first,
      bindings: { [first]: target, [second]: target },
    }))
    vi.mocked(fetch).mockImplementation(async input => {
      const path = new URL(String(input), 'http://localhost').pathname
      return path === `/api/chat-spaces/${spaceId}/tree` ? jsonResponse(makeTree()) : jsonResponse({}, 404)
    })

    renderShell()
    expect(await screen.findByTestId(`canvas-${canvas1Id}`)).toBeInTheDocument()
    expect(screen.getByText('Draft root')).toBeInTheDocument()
  })

  it('shows loading and error states before tree loads, and handles space menu, defaults, archive, and space creation', async () => {
    let failTree = true
    let failRename = true
    let failDefaults = true
    const createdSpaces: Array<{ title: string; rootFolderName: string }> = []
    const tree = makeTree()

    vi.mocked(fetch).mockImplementation(async (input, init) => {
      const url = new URL(String(input), 'http://localhost')
      const method = (init?.method ?? 'GET').toUpperCase()
      if (url.pathname === `/api/chat-spaces/${spaceId}/tree` && method === 'GET') {
        if (failTree) return jsonResponse({ detail: 'bad' }, 500)
        return jsonResponse(tree)
      }
      if (url.pathname === '/api/harness/interactions') {
        return jsonResponse({ items: [], nextCursor: null, total: 0 })
      }
      if (url.pathname === `/api/chat-spaces/${spaceId}` && method === 'PATCH') {
        const body = JSON.parse(String(init?.body)) as { title?: string; archived?: boolean }
        if (body.title !== undefined && failRename) {
          failRename = false
          return jsonResponse({ reason: 'CHAT_SPACE_TITLE_EXISTS', detail: 'exists' }, 409)
        }
        if (body.title === undefined && body.archived === undefined && failDefaults) {
          failDefaults = false
          return jsonResponse({ detail: 'save failed' }, 500)
        }
        return jsonResponse({ ...baseSpaces[0]!, ...body, version: '2' })
      }
      if (url.pathname === `/api/chat-spaces/${archivedSpaceId}` && method === 'PATCH') {
        return jsonResponse({ ...baseSpaces[2]!, archivedAt: null, version: '2' })
      }
      if (url.pathname === '/api/chat-spaces' && method === 'POST') {
        createdSpaces.push(JSON.parse(String(init?.body)) as { title: string; rootFolderName: string })
        return jsonResponse({
          id: id(99),
          title: 'Created Space',
          defaultAgentName: 'Coder',
          defaultEnvironmentId: null,
          defaultYoloEnabled: false,
          archivedAt: null,
          version: '1',
        }, 201)
      }
      if (url.pathname === '/api/platform/agent-summaries') {
        return jsonResponse([{ name: 'Coder', description: '' }, { name: 'Planner', description: '' }])
      }
      if (url.pathname === '/api/platform/environment-summaries') {
        return jsonResponse([{ id: env1Id, name: 'Dev Env', status: 'RUNNING' }])
      }
      return jsonResponse({}, 404)
    })

    const { queryClient, selectSpace, goToSettings } = renderShell()
    expect(screen.getByText('Loading workspace')).toBeInTheDocument()
    expect(await screen.findByText('Resource unavailable')).toBeInTheDocument()

    failTree = false
    await queryClient.resetQueries({ queryKey: workspaceKeys.tree(spaceId) })
    expect(await screen.findByRole('tree', { name: 'Directory' })).toBeInTheDocument()

    // Settings button
    fireEvent.click(screen.getByRole('button', { name: 'Settings' }))
    expect(goToSettings).toHaveBeenCalledTimes(1)

    // SpaceMenu: open, keyboard nav, inline rename empty error -> 409 error -> success
    const spaceBtn = screen.getByRole('button', { name: 'Studio' })
    fireEvent.click(spaceBtn)
    const menu = screen.getByRole('menu', { name: 'Chat Spaces' })
    const currentItem = within(menu).getByRole('menuitem', { name: 'Studio' })
    expect(currentItem).toHaveFocus()
    fireEvent.keyDown(currentItem, { key: 'ArrowDown' })
    const labItem = within(menu).getByRole('menuitem', { name: 'Lab' })
    expect(labItem).toHaveFocus()
    fireEvent.keyDown(labItem, { key: 'End' })
    const archivedItem = within(menu).getByRole('menuitem', { name: 'Archived' })
    expect(archivedItem).toHaveFocus()
    fireEvent.keyDown(archivedItem, { key: 'Home' })
    expect(currentItem).toHaveFocus()
    fireEvent.keyDown(currentItem, { key: 'ArrowUp' })
    expect(archivedItem).toHaveFocus()

    // Click current space to start inline rename
    fireEvent.click(within(menu).getByRole('menuitem', { name: 'Studio' }))
    const renameInput = within(menu).getByLabelText('Rename Studio')
    // Navigation keys must stay in the inline text field while editing.
    fireEvent.keyDown(renameInput, { key: 'Home' })
    expect(renameInput).toHaveFocus()
    fireEvent.change(renameInput, { target: { value: '   ' } })
    fireEvent.submit(renameInput.closest('form')!)
    expect(within(menu).getByRole('alert')).toHaveTextContent('Enter a name.')

    // Escape cancels inline edit, then F2 starts it again
    fireEvent.keyDown(renameInput, { key: 'Escape' })
    const studioItem = within(menu).getByRole('menuitem', { name: 'Studio' })
    await waitFor(() => expect(studioItem).toHaveFocus())
    fireEvent.keyDown(studioItem, { key: 'F2' })
    const renameInput2 = within(menu).getByLabelText('Rename Studio')
    fireEvent.change(renameInput2, { target: { value: 'Studio Renamed' } })
    fireEvent.submit(renameInput2.closest('form')!)
    expect(await within(menu).findByRole('alert')).toHaveTextContent('This name already exists.')

    fireEvent.submit(renameInput2.closest('form')!)
    await waitFor(() => expect(screen.queryByRole('menu', { name: 'Chat Spaces' })).toBeNull())

    // Select another space
    fireEvent.click(spaceBtn)
    fireEvent.click(screen.getByRole('menuitem', { name: 'Lab' }))
    expect(selectSpace).toHaveBeenCalledWith(space2Id)

    // Archived spaces toggle and restore
    fireEvent.click(spaceBtn)
    fireEvent.click(screen.getByRole('menuitem', { name: 'Archived' }))
    fireEvent.click(screen.getByRole('menuitem', { name: 'Old Space' }))
    await waitFor(() => expect(selectSpace).toHaveBeenCalledWith(archivedSpaceId))

    // Archive current space selects next active space
    fireEvent.click(spaceBtn)
    fireEvent.click(screen.getByRole('menuitem', { name: 'Archive current space' }))
    await waitFor(() => expect(selectSpace).toHaveBeenCalledWith(space2Id))

    // New Chat Space dialog
    fireEvent.click(spaceBtn)
    fireEvent.click(screen.getByRole('menuitem', { name: 'New Chat Space' }))
    const createDialog = await screen.findByRole('dialog', { name: 'New Chat Space' })
    fireEvent.change(within(createDialog).getByRole('textbox'), { target: { value: 'Created Space' } })
    fireEvent.click(within(createDialog).getByRole('button', { name: 'Confirm' }))
    await waitFor(() => expect(selectSpace).toHaveBeenCalledWith(id(99)))
    expect(createdSpaces).toEqual([
      expect.objectContaining({ title: 'Created Space', rootFolderName: 'Default' }),
    ])

    // SpaceDefaults dialog: error then success
    fireEvent.click(spaceBtn)
    fireEvent.click(screen.getByRole('menuitem', { name: 'Space defaults' }))
    const defaultsDialog = await screen.findByRole('dialog', { name: 'Space defaults' })
    await waitFor(() => expect(within(defaultsDialog).getByRole('button', { name: 'Confirm' })).toBeEnabled())

    fireEvent.click(within(defaultsDialog).getByLabelText('Default agent'))
    fireEvent.click(await screen.findByRole('option', { name: 'Planner' }))
    fireEvent.click(within(defaultsDialog).getByLabelText('Default environment'))
    fireEvent.click(await screen.findByRole('option', { name: 'Dev Env' }))
    const yoloCheckbox = within(defaultsDialog).getByRole('checkbox')
    expect(yoloCheckbox.closest('.ui-checkbox')).not.toBeNull()
    fireEvent.click(yoloCheckbox)

    fireEvent.click(within(defaultsDialog).getByRole('button', { name: 'Confirm' }))
    expect(await within(defaultsDialog).findByRole('alert')).toHaveTextContent('Request failed')
    fireEvent.click(within(defaultsDialog).getByRole('button', { name: 'Confirm' }))
    await waitFor(() => expect(screen.queryByRole('dialog', { name: 'Space defaults' })).toBeNull())

    // Outside pointerdown and Tab close SpaceMenu
    fireEvent.click(spaceBtn)
    expect(screen.getByRole('menu', { name: 'Chat Spaces' })).toBeInTheDocument()
    fireEvent.pointerDown(document.body)
    expect(screen.queryByRole('menu', { name: 'Chat Spaces' })).toBeNull()
    fireEvent.click(spaceBtn)
    fireEvent.keyDown(screen.getByRole('menu', { name: 'Chat Spaces' }), { key: 'Tab' })
    expect(screen.queryByRole('menu', { name: 'Chat Spaces' })).toBeNull()
  })

  it('drives tree navigation, filtering, CRUD, status tab, sidebar collapse/drawer/resize, and realtime sync', async () => {
    const tree = makeTree()
    let failFolderCreate = true
    let failCanvasRevision = true

    vi.mocked(fetch).mockImplementation(async (input, init) => {
      const url = new URL(String(input), 'http://localhost')
      const method = (init?.method ?? 'GET').toUpperCase()
      if (url.pathname === `/api/chat-spaces/${spaceId}/tree`) return jsonResponse(tree)
      if (url.pathname === '/api/harness/interactions') return jsonResponse({ items: [], nextCursor: null, total: 0 })
      if (url.pathname === `/api/chat-spaces/${spaceId}/folders` && method === 'POST') {
        if (failFolderCreate) {
          failFolderCreate = false
          return jsonResponse({ reason: 'FOLDER_NAME_EXISTS', detail: 'dup' }, 409)
        }
        const newFolderId = id(55)
        tree.folders.push({ id: newFolderId, name: 'NewDir', children: [], resources: [] })
        return jsonResponse({ id: newFolderId, name: 'NewDir' }, 201)
      }
      if (url.pathname === `/api/chat-spaces/${spaceId}/canvases` && method === 'POST') {
        const newCanvasId = id(56)
        tree.folders[0]!.resources.push({ id: newCanvasId, title: 'New Canvas', kind: 'CANVAS', threads: [] })
        return jsonResponse({ id: newCanvasId, title: 'New Canvas' }, 201)
      }
      if (url.pathname.includes('/folders/') && method === 'PATCH') return jsonResponse({ treeVersion: '6' })
      if (url.pathname.includes('/resources/') && method === 'PATCH') return jsonResponse({ treeVersion: '6' })
      if (url.pathname.includes('/threads/') && method === 'PATCH') return jsonResponse({ version: '3' })
      if (url.pathname === `/api/canvas/canvases/${canvas1Id}` && method === 'GET') {
        if (failCanvasRevision) {
          failCanvasRevision = false
          return jsonResponse({ detail: 'unavailable' }, 500)
        }
        return jsonResponse({ document: { id: canvas1Id, title: 'Architecture Canvas', revision: '7', content: '{}' } })
      }
      if (url.pathname.includes(`/canvases/${canvas1Id}`) && method === 'DELETE') {
        return jsonResponse({ reason: 'RESOURCE_IN_USE', detail: 'Target is used by schedules: Daily Summary, Weekly Report' }, 409)
      }
      if (url.pathname.includes(`/sessions/${session2Id}`) && method === 'DELETE') {
        return new Response(null, { status: 204 })
      }
      if (url.pathname.includes(`/threads/${thread2Id}`) && method === 'DELETE') {
        return new Response(null, { status: 204 })
      }
      return jsonResponse({}, 404)
    })

    const { sockets } = renderShell()
    const treeEl = await screen.findByRole('tree', { name: 'Directory' })

    // Tree filter
    const filterInput = screen.getByPlaceholderText('Filter by name')
    fireEvent.change(filterInput, { target: { value: 'Worker' } })
    expect(within(treeEl).getByRole('treeitem', { name: 'Worker Thread' })).toBeInTheDocument()
    fireEvent.change(filterInput, { target: { value: '' } })

    // Keyboard navigation across tree rows
    const generalRow = within(treeEl).getByRole('treeitem', { name: 'General' })
    generalRow.focus()
    fireEvent.keyDown(generalRow, { key: 'ArrowDown' })
    fireEvent.keyDown(generalRow, { key: 'ArrowRight' })
    fireEvent.keyDown(generalRow, { key: 'End' })
    fireEvent.keyDown(generalRow, { key: 'Home' })
    fireEvent.keyDown(generalRow, { key: 'ArrowLeft' })
    fireEvent.keyDown(generalRow, { key: 'ArrowRight' }) // re-expand

    // Inline create folder: empty error -> Escape -> create again -> 409 error -> success
    fireEvent.click(screen.getByRole('button', { name: 'New folder' }))
    const folderInput = within(treeEl).getByRole('textbox', { name: 'New folder' })
    fireEvent.submit(folderInput.closest('form')!)
    expect(within(treeEl).getByRole('alert')).toHaveTextContent('Enter a name.')
    fireEvent.keyDown(folderInput, { key: 'Escape' })
    expect(within(treeEl).queryByRole('textbox', { name: 'New folder' })).toBeNull()

    fireEvent.click(screen.getByRole('button', { name: 'New folder' }))
    const folderInput2 = within(treeEl).getByRole('textbox', { name: 'New folder' })
    fireEvent.change(folderInput2, { target: { value: 'NewDir' } })
    fireEvent.submit(folderInput2.closest('form')!)
    expect(await within(treeEl).findByRole('alert')).toHaveTextContent('This name already exists.')
    fireEvent.submit(folderInput2.closest('form')!)
    expect(await within(treeEl).findByRole('treeitem', { name: 'NewDir' })).toBeInTheDocument()

    // Context menu on General folder -> New canvas
    fireEvent.click(within(treeEl).getByRole('button', { name: 'Actions for General' }))
    fireEvent.click(screen.getByRole('menuitem', { name: 'New canvas' }))
    const canvasDialog = await screen.findByRole('dialog', { name: 'New canvas' })
    fireEvent.change(within(canvasDialog).getByRole('textbox'), { target: { value: 'New Canvas' } })
    fireEvent.click(within(canvasDialog).getByRole('button', { name: 'Confirm' }))
    expect(await screen.findByTestId(`canvas-${id(56)}`)).toBeInTheDocument()

    // Rename row via keyboard F2
    const canvasRow = within(treeEl).getByRole('treeitem', { name: 'Architecture Canvas' })
    fireEvent.keyDown(canvasRow, { key: 'F2' })
    const renameRowInput = within(treeEl).getByLabelText('Rename Architecture Canvas')
    fireEvent.change(renameRowInput, { target: { value: 'Renamed Canvas' } })
    fireEvent.submit(renameRowInput.closest('form')!)
    await waitFor(() => expect(within(treeEl).queryByLabelText('Rename Architecture Canvas')).toBeNull())

    // Preflight failure and an in-use refusal are notices, not destructive confirmations.
    fireEvent.keyDown(canvasRow, { key: 'Delete' })
    const failNotice = await screen.findByRole('dialog', { name: 'Request failed' })
    expect(within(failNotice).getAllByRole('button')).toHaveLength(1)
    fireEvent.click(within(failNotice).getByRole('button', { name: 'Close' }))

    fireEvent.keyDown(canvasRow, { key: 'Delete' })
    const delCanvasModal = await screen.findByRole('alertdialog', { name: 'Delete Architecture Canvas?' })
    fireEvent.click(within(delCanvasModal).getByRole('button', { name: 'Confirm' }))
    const inUse = await screen.findByRole('dialog', { name: 'This resource is still in use.' })
    expect(inUse).toHaveTextContent('Daily Summary, Weekly Report')
    expect(screen.queryByRole('alertdialog')).toBeNull()
    fireEvent.click(within(inUse).getByRole('button', { name: 'Close' }))

    // Delete single-thread session vs multi-thread thread (expand sessions first)
    fireEvent.click(within(treeEl).getByRole('treeitem', { name: 'Solo Session' }))
    const onlyThreadRow = within(treeEl).getByRole('treeitem', { name: 'Only Thread' })
    fireEvent.keyDown(onlyThreadRow, { key: 'Delete' })
    const delSessionModal = await screen.findByRole('alertdialog', { name: 'Delete Only Thread?' })
    fireEvent.click(within(delSessionModal).getByRole('button', { name: 'Confirm' }))
    await waitFor(() => expect(screen.queryByRole('alertdialog')).toBeNull())

    fireEvent.click(within(treeEl).getByRole('treeitem', { name: 'Debug Session' }))
    const workerRow = within(treeEl).getByRole('treeitem', { name: 'Worker Thread' })
    fireEvent.keyDown(workerRow, { key: 'Delete' })
    const delWorkerModal = await screen.findByRole('alertdialog', { name: 'Delete Worker Thread?' })
    fireEvent.click(within(delWorkerModal).getByRole('button', { name: 'Confirm' }))
    await waitFor(() => expect(screen.queryByRole('alertdialog')).toBeNull())

    // Status tab shows NEEDS_YOU thread and clicking opens it (via PanePicker since pane A holds New Canvas)
    fireEvent.click(screen.getByRole('tab', { name: 'Status' }))
    fireEvent.click(screen.getByRole('button', { name: 'Main Thread Debug Session' }))
    const statusPicker = await screen.findByRole('dialog', { name: 'Open in pane' })
    fireEvent.click(within(statusPicker).getByRole('button', { name: /^A:/ }))
    expect(await screen.findByTestId(`thread-${thread1Id}`)).toBeInTheDocument()

    // Collapse & expand desktop sidebar
    fireEvent.click(screen.getAllByRole('button', { name: 'Close sidebar' })[0]!)
    const openBtns = screen.getAllByRole('button', { name: 'Open sidebar' })
    expect(openBtns.length).toBeGreaterThanOrEqual(2)
    fireEvent.click(openBtns[0]!)

    // Resize sidebar with keyboard and double-click
    const separator = screen.getByRole('separator', { name: 'Resize sidebar' })
    fireEvent.keyDown(separator, { key: 'ArrowRight' })
    expect(separator).toHaveAttribute('aria-valuenow', '280')
    fireEvent.doubleClick(separator)
    expect(separator).toHaveAttribute('aria-valuenow', '264')

    // Mobile drawer open & Escape close
    const mobileTriggers = screen.getAllByRole('button', { name: 'Open sidebar' })
    fireEvent.click(mobileTriggers.at(-1)!)
    expect(document.querySelector('.workspace-shell')).toHaveAttribute('data-drawer', 'true')
    fireEvent.keyDown(document.querySelector('.workspace-shell')!, { key: 'Escape' })
    expect(document.querySelector('.workspace-shell')).not.toHaveAttribute('data-drawer')

    // Realtime WebSocket events
    await waitFor(() => expect(sockets.sockets.length).toBe(1))
    const sock = sockets.sockets[0]!
    act(() => {
      sock.open()
      sock.emitServer({ type: 'connected', eventNodeId: id(1), connectionId: id(2), heartbeatIntervalMillis: '60000' })
      sock.emitServer({ type: 'subscribed', resource: { kind: 'chat-space', id: spaceId }, cursor: '0' })
      sock.emitServer({ type: 'event', resource: { kind: 'chat-space', id: spaceId }, name: 'tree', data: { treeVersion: '2' } })
      sock.emitServer({ type: 'event', resource: { kind: 'chat-space', id: spaceId }, name: 'space', data: { version: '2' } })
      sock.emitServer({ type: 'event', resource: { kind: 'chat-space', id: spaceId }, name: 'schedules', data: {} })
    })
  })

  it('handles deep links, unsent confirmation, pane picker, openBeside, vscode closeView, and removeView', async () => {
    const tree = makeTree()
    const failPlacement = false
    const closeViewResult = false

    vi.mocked(fetch).mockImplementation(async (input) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/tree`) return jsonResponse(tree)
      if (url.pathname === '/api/harness/interactions') return jsonResponse({ items: [], nextCursor: null, total: 0 })
      if (url.pathname === `/api/chat-spaces/${spaceId}/threads/${thread1Id}`) {
        if (failPlacement) return jsonResponse({}, 404)
        return jsonResponse({ sessionId: session1Id, sessionTitle: 'Debug', folderId: folder1Id, title: 'Main Thread', state: 'IDLE', version: '1' })
      }
      return jsonResponse({}, 404)
    })

    const consume = vi.fn()
    const closeView = vi.fn(async () => closeViewResult)
    const { getEnvHelpers, getRemoveView } = renderShell({
      search: `?thread=${thread1Id}`,
      consume,
      closeView,
    })

    // Deep link opens thread1Id
    expect(await screen.findByTestId(`thread-${thread1Id}`)).toBeInTheDocument()
    expect(consume).toHaveBeenCalled()

    // Open beside adds a split pane with canvas1Id (or opens in empty pane)
    const treeEl = screen.getByRole('tree', { name: 'Directory' })
    fireEvent.click(within(treeEl).getByRole('button', { name: 'Actions for General' }))
    fireEvent.click(screen.getByRole('menuitem', { name: 'New session' }))

    // Now PanePicker appears because focused pane already shows thread1Id
    const picker = await screen.findByRole('dialog', { name: 'Open in pane' })
    fireEvent.click(within(picker).getByRole('button', { name: /^A:/ }))
    const draftNode = await screen.findByText(/Draft/)
    const draftCard = draftNode.closest('[data-testid^="draft-"]')!

    // Mark unsent -> trying to open canvas triggers PanePicker -> selecting occupied unsent pane triggers discard modal
    fireEvent.click(within(draftCard as HTMLElement).getByText('mark-unsent'))
    expect(screen.getByTestId('account-unsent')).toHaveTextContent('true')

    fireEvent.click(within(treeEl).getByRole('treeitem', { name: 'Architecture Canvas' }))
    const picker2 = await screen.findByRole('dialog', { name: 'Open in pane' })
    fireEvent.click(within(picker2).getByRole('button', { name: /^A:/ }))
    const discardModal = await screen.findByRole('alertdialog', { name: 'Discard unsent input?' })
    fireEvent.click(within(discardModal).getByRole('button', { name: 'Confirm' }))
    expect(await screen.findByTestId(`canvas-${canvas1Id}`)).toBeInTheDocument()

    // openBeside splits when room/count allows, opening canvas beside the draft
    fireEvent.click(within(treeEl).getByRole('button', { name: 'Actions for General' }))
    fireEvent.click(screen.getByRole('menuitem', { name: 'New session' }))
    const picker3 = await screen.findByRole('dialog', { name: 'Open in pane' })
    fireEvent.click(within(picker3).getByRole('button', { name: /^A:/ }))
    const draftCard2 = (await screen.findByText(/Draft/)).closest('[data-testid^="draft-"]')!
    fireEvent.click(within(draftCard2 as HTMLElement).getByText('open-beside-canvas'))
    expect(await screen.findByTestId(`canvas-${canvas1Id}`)).toBeInTheDocument()

    // Replace draft in pane A with vscode, update title, open second independent view into pane B without moving A,
    // attempt close when closeView fails (stays mounted), then removeView cleans up and resets title
    fireEvent.click(within(draftCard2 as HTMLElement).getByText('replace-vscode'))
    const vscodePane1 = await screen.findByTestId(`vscode-${view1Id}`)
    expect(vscodePane1).toBeInTheDocument()
    fireEvent.click(within(vscodePane1).getByText('set-vscode-title'))
    const pane1Header = vscodePane1.closest('[data-pane-id]')!.querySelector('[data-pane-header]')!
    expect(pane1Header).toHaveTextContent(`VS Code · Dev · ${view1Id.slice(-4)}`)

    // Opening a second independent VS Code view shows PanePicker; choosing B keeps A in place and leaves A's title intact
    expect(getEnvHelpers()).toBeDefined()
    fireEvent.click(screen.getByText('open-env-vscode-2'))
    const pickerVscode = await screen.findByRole('dialog', { name: 'Open in pane' })
    fireEvent.click(within(pickerVscode).getByRole('button', { name: /^B:/ }))
    expect(await screen.findByTestId(`vscode-${view2Id}`)).toBeInTheDocument()
    expect(screen.getByTestId(`vscode-${view1Id}`)).toBeInTheDocument()
    expect(pane1Header).toHaveTextContent(`VS Code · Dev · ${view1Id.slice(-4)}`)
    expect(screen.getByTestId(`vscode-${view2Id}`).closest('[data-pane-id]')!.querySelector('[data-pane-header]')!).toHaveTextContent('VS Code')

    // Attempt to open thread1Id into vscode pane A when closeView returns false -> stays vscode
    fireEvent.click(within(treeEl).getByRole('treeitem', { name: 'Debug Session' }))
    fireEvent.click(within(treeEl).getByRole('treeitem', { name: 'Main Thread' }))
    const picker4 = await screen.findByRole('dialog', { name: 'Open in pane' })
    fireEvent.click(within(picker4).getByRole('button', { name: new RegExp(`A: VS Code · Dev · ${view1Id.slice(-4)}`) }))
    await waitFor(() => expect(closeView).toHaveBeenCalledWith(view1Id))
    expect(screen.getByTestId(`vscode-${view1Id}`)).toBeInTheDocument()

    // removeView cleans up the vscode pane and resets stale title back to default draft title
    act(() => { getRemoveView()?.(view1Id) })
    await waitFor(() => expect(screen.queryByTestId(`vscode-${view1Id}`)).toBeNull())
    expect(screen.getByTestId(`vscode-${view2Id}`)).toBeInTheDocument()
  })

  // 意图：验证仅有一个空窗格时点击侧栏 VS Code 直接打开（无 picker），且替换 viewId 时旧标题立即清除。
  it('opens directly into a lone empty pane and clears stale vscode title when replaced by another viewId', async () => {
    const tree = makeTree()
    vi.mocked(fetch).mockImplementation(async (input) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/tree`) return jsonResponse(tree)
      if (url.pathname === '/api/harness/interactions') return jsonResponse({ items: [], nextCursor: null, total: 0 })
      return jsonResponse({}, 404)
    })

    const closeView = vi.fn(async () => true)
    renderShell({ closeView })
    await screen.findByRole('tree', { name: 'Directory' })

    // Lone empty pane opens VS Code directly without showing PanePicker
    fireEvent.click(screen.getByText('open-env-vscode'))
    expect(screen.queryByRole('dialog', { name: 'Open in pane' })).toBeNull()
    const view1El = await screen.findByTestId(`vscode-${view1Id}`)
    const headerEl = view1El.closest('[data-pane-id]')!.querySelector('[data-pane-header]')!
    fireEvent.click(within(view1El).getByText('set-vscode-title'))
    expect(headerEl).toHaveTextContent(`VS Code · Dev · ${view1Id.slice(-4)}`)

    // Opening another viewId shows PanePicker; selecting A replaces after closeView and clears stale title
    fireEvent.click(screen.getByText('open-env-vscode-2'))
    const picker = await screen.findByRole('dialog', { name: 'Open in pane' })
    fireEvent.click(within(picker).getByRole('button', { name: new RegExp(`A: VS Code · Dev · ${view1Id.slice(-4)}`) }))
    await waitFor(() => expect(closeView).toHaveBeenCalledWith(view1Id))
    expect(await screen.findByTestId(`vscode-${view2Id}`)).toBeInTheDocument()
    expect(headerEl).toHaveTextContent('VS Code')
    expect(headerEl).not.toHaveTextContent(view1Id.slice(-4))
  })

  // 测试意图：真实 WorkspaceShell 上下文中验证新目录始终显示「保存」「取消」，取消/Esc/外部点击不发 POST 且外部点击不抢回焦点，Save/Enter 只发一次请求。
  it('shows always-visible Save and Cancel for new folders, cancels without POST or focus stealing, and submits once on Save or Enter', async () => {
    const user = userEvent.setup()
    const tree = makeTree()
    const folderPosts: Array<{ key: string | null; body: { parentId?: string; name: string; expectedTreeVersion: string } }> = []
    let nextSeq = 70

    vi.mocked(fetch).mockImplementation(async (input, init) => {
      const url = new URL(String(input), 'http://localhost')
      const method = (init?.method ?? 'GET').toUpperCase()
      if (url.pathname === `/api/chat-spaces/${spaceId}/tree`) return jsonResponse(tree)
      if (url.pathname === '/api/harness/interactions') return jsonResponse({ items: [], nextCursor: null, total: 0 })
      if (url.pathname === `/api/chat-spaces/${spaceId}/folders` && method === 'POST') {
        const body = JSON.parse(String(init?.body)) as { parentId?: string; name: string; expectedTreeVersion: string }
        const headers = new Headers(init?.headers)
        folderPosts.push({ key: headers.get('Idempotency-Key'), body })
        const createdId = id(nextSeq++)
        const node = { id: createdId, name: body.name, children: [], resources: [] }
        if (body.parentId === folder1Id) tree.folders[0]!.children.push(node)
        else tree.folders.push(node)
        tree.treeVersion = String(Number(tree.treeVersion) + 1)
        return jsonResponse({ id: createdId, treeVersion: tree.treeVersion }, 201)
      }
      return jsonResponse({}, 404)
    })

    renderShell()
    const treeEl = await screen.findByRole('tree', { name: 'Directory' })
    const newFolderBtn = screen.getByRole('button', { name: 'New folder' })
    const filterInput = screen.getByPlaceholderText('Filter by name')

    // 1. 打开新建目录即刻显示可点击的「保存」「取消」，未提交前不发 POST；点取消恢复焦点且不发 POST
    await user.click(newFolderBtn)
    const input1 = within(treeEl).getByRole('textbox', { name: 'New folder' })
    const cancelBtn1 = within(treeEl).getByRole('button', { name: 'Cancel' })
    const saveBtn1 = within(treeEl).getByRole('button', { name: 'Save' })
    expect(input1).toHaveFocus()
    expect(cancelBtn1).toBeEnabled()
    expect(saveBtn1).toBeEnabled()
    expect(folderPosts).toHaveLength(0)

    await user.type(input1, 'DraftCancel')
    await user.click(cancelBtn1)
    expect(within(treeEl).queryByRole('textbox', { name: 'New folder' })).toBeNull()
    expect(folderPosts).toHaveLength(0)
    await waitFor(() => expect(newFolderBtn).toHaveFocus())

    // 2. 子目录新建：焦点在「保存」按钮上按 Escape 也可取消，不发 POST，焦点回到父目录行
    await user.click(within(treeEl).getByRole('button', { name: 'Actions for General' }))
    await user.click(screen.getByRole('menuitem', { name: 'New folder' }))
    const childSaveBtn = within(treeEl).getByRole('button', { name: 'Save' })
    childSaveBtn.focus()
    expect(childSaveBtn).toHaveFocus()
    await user.keyboard('{Escape}')
    expect(within(treeEl).queryByRole('textbox', { name: 'New folder' })).toBeNull()
    expect(folderPosts).toHaveLength(0)
    await waitFor(() => expect(within(treeEl).getByRole('treeitem', { name: 'General' })).toHaveFocus())

    // 3. 点击表单之外取消尚未提交的新建，且不会把焦点抢回 + 按钮或父目录
    await user.click(newFolderBtn)
    const input3 = within(treeEl).getByRole('textbox', { name: 'New folder' })
    await user.type(input3, 'DraftOutside')
    await user.click(filterInput)
    expect(within(treeEl).queryByRole('textbox', { name: 'New folder' })).toBeNull()
    expect(folderPosts).toHaveLength(0)
    await act(async () => {
      await new Promise(resolve => requestAnimationFrame(resolve))
    })
    expect(filterInput).toHaveFocus()

    // 4. 点击「保存」只发送一次 POST
    await user.click(newFolderBtn)
    const input4 = within(treeEl).getByRole('textbox', { name: 'New folder' })
    await user.type(input4, 'SavedByButton')
    await user.click(within(treeEl).getByRole('button', { name: 'Save' }))
    expect(await within(treeEl).findByRole('treeitem', { name: 'SavedByButton' })).toBeInTheDocument()
    expect(folderPosts).toHaveLength(1)
    expect(folderPosts[0]!.body).toEqual({ name: 'SavedByButton', expectedTreeVersion: '5' })

    // 5. 按 Enter 只发送一次 POST
    await user.click(newFolderBtn)
    const input5 = within(treeEl).getByRole('textbox', { name: 'New folder' })
    await user.type(input5, 'SavedByEnter{Enter}')
    expect(await within(treeEl).findByRole('treeitem', { name: 'SavedByEnter' })).toBeInTheDocument()
    expect(folderPosts).toHaveLength(2)
    expect(folderPosts[1]!.body).toEqual({ name: 'SavedByEnter', expectedTreeVersion: '6' })
  })

  // 测试意图：真实 WorkspaceShell 上下文中验证明确拒绝后外部点击取消、pending 不可被外部取消、结果未知冻结 payload/key 不因误点外部丢失且可原样重试或显式取消。
  it('dismisses rejected creation on outside click, protects pending and frozen requests across outside clicks, and retries with identical payload/key', async () => {
    const user = userEvent.setup()
    const tree = makeTree()
    let mode: 'reject' | 'defer' | 'uncertain' | 'succeed' = 'reject'
    let deferredResolve: ((response: Response) => void) | undefined
    const folderPosts: Array<{ key: string | null; body: { parentId?: string; name: string; expectedTreeVersion: string } }> = []

    vi.mocked(fetch).mockImplementation(async (input, init) => {
      const url = new URL(String(input), 'http://localhost')
      const method = (init?.method ?? 'GET').toUpperCase()
      if (url.pathname === `/api/chat-spaces/${spaceId}/tree`) return jsonResponse(tree)
      if (url.pathname === '/api/harness/interactions') return jsonResponse({ items: [], nextCursor: null, total: 0 })
      if (url.pathname === `/api/chat-spaces/${spaceId}/folders` && method === 'POST') {
        const body = JSON.parse(String(init?.body)) as { parentId?: string; name: string; expectedTreeVersion: string }
        const headers = new Headers(init?.headers)
        folderPosts.push({ key: headers.get('Idempotency-Key'), body })
        if (mode === 'reject') {
          return jsonResponse({ reason: 'FOLDER_NAME_EXISTS', detail: 'dup' }, 409)
        }
        if (mode === 'defer') {
          return new Promise<Response>(resolve => { deferredResolve = resolve })
        }
        if (mode === 'uncertain') {
          throw new TypeError('network down')
        }
        const createdId = id(88)
        tree.folders.push({ id: createdId, name: body.name, children: [], resources: [] })
        tree.treeVersion = '9'
        return jsonResponse({ id: createdId, treeVersion: '9' }, 201)
      }
      return jsonResponse({}, 404)
    })

    const { sockets } = renderShell()
    const treeEl = await screen.findByRole('tree', { name: 'Directory' })
    const newFolderBtn = screen.getByRole('button', { name: 'New folder' })
    const filterInput = screen.getByPlaceholderText('Filter by name')

    // 1. 明确拒绝（409 FOLDER_NAME_EXISTS）后，外部点击可取消，不发额外 POST 且不抢回焦点
    await user.click(newFolderBtn)
    await user.type(within(treeEl).getByRole('textbox', { name: 'New folder' }), 'General')
    await user.click(within(treeEl).getByRole('button', { name: 'Save' }))
    expect(await within(treeEl).findByRole('alert')).toHaveTextContent('This name already exists.')
    expect(folderPosts).toHaveLength(1)

    await user.click(filterInput)
    expect(within(treeEl).queryByRole('textbox', { name: 'New folder' })).toBeNull()
    expect(folderPosts).toHaveLength(1)
    await act(async () => {
      await new Promise(resolve => requestAnimationFrame(resolve))
    })
    expect(filterInput).toHaveFocus()

    // 2. pending 进行中：外部点击与 Esc 都不能取消，直到请求完成
    mode = 'defer'
    await user.click(newFolderBtn)
    const pendingInput = within(treeEl).getByRole('textbox', { name: 'New folder' })
    await user.type(pendingInput, 'PendingFolder')
    await user.click(within(treeEl).getByRole('button', { name: 'Save' }))

    expect(within(treeEl).getByRole('button', { name: 'Cancel' })).toBeDisabled()
    expect(within(treeEl).getByRole('button', { name: 'Save' })).toHaveAttribute('aria-busy', 'true')
    fireEvent.keyDown(pendingInput, { key: 'Escape' })
    fireEvent.pointerDown(filterInput)
    fireEvent.click(filterInput)
    expect(within(treeEl).getByRole('textbox', { name: 'New folder' })).toBeInTheDocument()

    tree.folders.push({ id: id(87), name: 'PendingFolder', children: [], resources: [] })
    tree.treeVersion = '6'
    await act(async () => {
      deferredResolve?.(jsonResponse({ id: id(87), treeVersion: '6' }, 201))
    })
    expect(await within(treeEl).findByRole('treeitem', { name: 'PendingFolder' })).toBeInTheDocument()

    // 3. 结果未知进入冻结：误点外部不取消、不抢焦点、不丢失冻结 payload/key，外部 treeVersion 变化后仍原样重试
    mode = 'uncertain'
    await user.click(newFolderBtn)
    await user.type(within(treeEl).getByRole('textbox', { name: 'New folder' }), 'FrozenFolder')
    await user.click(within(treeEl).getByRole('button', { name: 'Save' }))

    expect(await within(treeEl).findByRole('alert')).toHaveTextContent('No confirmation received.')
    const frozenInput = within(treeEl).getByRole('textbox', { name: 'New folder' })
    expect(frozenInput).toHaveAttribute('readonly')
    expect(within(treeEl).getByRole('button', { name: 'Retry creation' })).toBeEnabled()
    expect(within(treeEl).getByRole('button', { name: 'Cancel' })).toBeEnabled()

    // 误点外部（pointerDown + mouseDown + click）：保留冻结状态与焦点在点击处
    fireEvent.pointerDown(filterInput)
    fireEvent.mouseDown(filterInput)
    filterInput.focus()
    fireEvent.click(filterInput)
    expect(within(treeEl).getByRole('button', { name: 'Retry creation' })).toBeInTheDocument()
    expect(within(treeEl).getByRole('textbox', { name: 'New folder' })).toHaveValue('FrozenFolder')
    await act(async () => {
      await new Promise(resolve => requestAnimationFrame(resolve))
    })
    expect(filterInput).toHaveFocus()

    // 即便后台 treeVersion 推进到 '7'，点击「Retry creation」仍原样携带原 expectedTreeVersion 与原 Idempotency-Key
    tree.treeVersion = '7'
    await waitFor(() => expect(sockets.sockets.length).toBe(1))
    const sock = sockets.sockets[0]!
    act(() => {
      sock.open()
      sock.emitServer({ type: 'connected', eventNodeId: id(1), connectionId: id(2), heartbeatIntervalMillis: '60000' })
      sock.emitServer({ type: 'subscribed', resource: { kind: 'chat-space', id: spaceId }, cursor: '0' })
      sock.emitServer({ type: 'event', resource: { kind: 'chat-space', id: spaceId }, name: 'tree', data: { treeVersion: '7' } })
    })
    mode = 'succeed'
    await user.click(within(treeEl).getByRole('button', { name: 'Retry creation' }))
    expect(await within(treeEl).findByRole('treeitem', { name: 'FrozenFolder' })).toBeInTheDocument()

    const frozenAttempt = folderPosts[2]!
    const replayAttempt = folderPosts[3]!
    expect(replayAttempt.key).toBeTruthy()
    expect(replayAttempt.key).toBe(frozenAttempt.key)
    expect(replayAttempt.body).toEqual(frozenAttempt.body)
    expect(replayAttempt.body.expectedTreeVersion).toBe('6')

    // 4. 冻结状态下仍可显式点击「取消」放弃重试并恢复焦点
    mode = 'uncertain'
    await user.click(newFolderBtn)
    await user.type(within(treeEl).getByRole('textbox', { name: 'New folder' }), 'CancelFrozen')
    await user.click(within(treeEl).getByRole('button', { name: 'Save' }))
    expect(await within(treeEl).findByRole('button', { name: 'Retry creation' })).toBeInTheDocument()
    await user.click(within(treeEl).getByRole('button', { name: 'Cancel' }))
    expect(within(treeEl).queryByRole('textbox', { name: 'New folder' })).toBeNull()
    await waitFor(() => expect(newFolderBtn).toHaveFocus())
  })

  // 测试意图：行内改名保持既有行为（不显示保存/取消按钮，外部点击不取消，Enter 提交、Esc 取消）。
  it('keeps inline rename unchanged when clicking outside', async () => {
    const user = userEvent.setup()
    const tree = makeTree()
    const renamePatches: string[] = []

    vi.mocked(fetch).mockImplementation(async (input, init) => {
      const url = new URL(String(input), 'http://localhost')
      const method = (init?.method ?? 'GET').toUpperCase()
      if (url.pathname === `/api/chat-spaces/${spaceId}/tree`) return jsonResponse(tree)
      if (url.pathname === '/api/harness/interactions') return jsonResponse({ items: [], nextCursor: null, total: 0 })
      if (url.pathname.includes('/folders/') && method === 'PATCH') {
        renamePatches.push(String(init?.body))
        tree.folders[0]!.name = 'Renamed General'
        return jsonResponse({ treeVersion: '6' })
      }
      return jsonResponse({}, 404)
    })

    renderShell()
    const treeEl = await screen.findByRole('tree', { name: 'Directory' })
    const generalRow = within(treeEl).getByRole('treeitem', { name: 'General' })
    fireEvent.keyDown(generalRow, { key: 'F2' })
    const renameInput = within(treeEl).getByRole('textbox', { name: 'Rename General' })
    expect(within(treeEl).queryByRole('button', { name: 'Save' })).toBeNull()
    expect(within(treeEl).queryByRole('button', { name: 'Cancel' })).toBeNull()

    await user.click(screen.getByPlaceholderText('Filter by name'))
    expect(within(treeEl).getByRole('textbox', { name: 'Rename General' })).toBeInTheDocument()

    renameInput.focus()
    await user.clear(renameInput)
    await user.type(renameInput, 'Renamed General{Enter}')
    expect(await within(treeEl).findByRole('treeitem', { name: 'Renamed General' })).toBeInTheDocument()
    expect(renamePatches).toHaveLength(1)
  })

  // 测试意图：验证 zh-CN 下新建空间传入默认目录名「默认」，且不修改树中已有目录名。
  it('passes 默认 as rootFolderName in zh-CN when creating a space without modifying existing folders', async () => {
    setLocale('zh-CN')
    const tree = makeTree()
    const createdSpaces: Array<{ title: string; rootFolderName: string }> = []

    vi.mocked(fetch).mockImplementation(async (input, init) => {
      const url = new URL(String(input), 'http://localhost')
      const method = (init?.method ?? 'GET').toUpperCase()
      if (url.pathname === `/api/chat-spaces/${spaceId}/tree`) return jsonResponse(tree)
      if (url.pathname === '/api/harness/interactions') return jsonResponse({ items: [], nextCursor: null, total: 0 })
      if (url.pathname === '/api/chat-spaces' && method === 'POST') {
        createdSpaces.push(JSON.parse(String(init?.body)) as { title: string; rootFolderName: string })
        return jsonResponse({
          id: id(95),
          title: '新空间',
          defaultAgentName: null,
          defaultEnvironmentId: null,
          defaultYoloEnabled: false,
          archivedAt: null,
          version: '1',
        }, 201)
      }
      return jsonResponse({}, 404)
    })

    const { selectSpace } = renderShell()
    const treeEl = await screen.findByRole('tree', { name: '目录' })
    expect(within(treeEl).getByRole('treeitem', { name: 'General' })).toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Studio' }))
    fireEvent.click(screen.getByRole('menuitem', { name: '新建 Chat Space' }))
    const createDialog = await screen.findByRole('dialog', { name: '新建 Chat Space' })
    fireEvent.change(within(createDialog).getByRole('textbox'), { target: { value: '新空间' } })
    fireEvent.click(within(createDialog).getByRole('button', { name: '确认' }))
    await waitFor(() => expect(selectSpace).toHaveBeenCalledWith(id(95)))
    expect(createdSpaces).toEqual([
      expect.objectContaining({ title: '新空间', rootFolderName: '默认' }),
    ])
  })

  it('skips PanePicker and preserves binding/unsent draft when reopening the displayed Thread in a single pane, while keeping multi-pane picker', async () => {
    const tree = makeTree()
    vi.mocked(fetch).mockImplementation(async (input) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/tree`) return jsonResponse(tree)
      if (url.pathname === '/api/harness/interactions') return jsonResponse({ items: [], nextCursor: null, total: 0 })
      return jsonResponse({}, 404)
    })

    const baseRenderers = createStubRenderers()
    let threadMounts = 0
    function ThreadWithDraftAndFocus({
      target,
      onUnsentChange,
      focusIntent,
    }: PaneRendererProps<Extract<PaneTarget, { kind: 'thread' }>>) {
      const [mounts] = useState(() => ++threadMounts)
      return (
        <div data-testid={`thread-${target.threadId}`} data-mounts={mounts} data-focus-source={focusIntent?.source ?? 'none'}>
          Thread {target.threadId}
          <button type="button" onClick={() => onUnsentChange(true)}>mark-unsent</button>
        </div>
      )
    }

    renderShell({
      renderers: {
        ...baseRenderers,
        thread: props => <ThreadWithDraftAndFocus {...props} />,
      },
    })
    const treeEl = await screen.findByRole('tree', { name: 'Directory' })
    fireEvent.click(within(treeEl).getByRole('treeitem', { name: 'Debug Session' }))
    fireEvent.click(within(treeEl).getByRole('treeitem', { name: 'Main Thread' }))
    const threadCard = await screen.findByTestId(`thread-${thread1Id}`)
    expect(threadCard).toHaveAttribute('data-mounts', '1')
    expect(threadCard).toHaveAttribute('data-focus-source', 'open')
    fireEvent.click(within(threadCard).getByText('mark-unsent'))
    expect(screen.getByTestId('account-unsent')).toHaveTextContent('true')

    // Reopen same Thread in single pane from Directory and Status: no PanePicker, no discard confirm, no remount, draft kept.
    fireEvent.click(within(treeEl).getByRole('treeitem', { name: 'Main Thread' }))
    expect(screen.queryByRole('dialog', { name: 'Open in pane' })).toBeNull()
    expect(screen.queryByRole('alertdialog')).toBeNull()
    expect(screen.getByTestId(`thread-${thread1Id}`)).toHaveAttribute('data-mounts', '1')
    expect(screen.getByTestId('account-unsent')).toHaveTextContent('true')

    fireEvent.click(screen.getByRole('tab', { name: 'Status' }))
    fireEvent.click(screen.getByRole('button', { name: 'Main Thread Debug Session' }))
    expect(screen.queryByRole('dialog', { name: 'Open in pane' })).toBeNull()
    expect(screen.getByTestId(`thread-${thread1Id}`)).toHaveAttribute('data-mounts', '1')
    expect(screen.getByTestId('account-unsent')).toHaveTextContent('true')

    // Reopening a DIFFERENT thread in single pane STILL opens PanePicker.
    fireEvent.click(screen.getByRole('button', { name: 'Worker Thread Debug Session' }))
    const diffPicker = await screen.findByRole('dialog', { name: 'Open in pane' })
    fireEvent.keyDown(diffPicker, { key: 'Escape' })

    // Split into 2 panes (second pane starts as empty draft and takes Worker Thread directly) ->
    // once both panes are non-draft, reopening same Thread STILL shows PanePicker.
    fireEvent.click(screen.getByRole('button', { name: 'Split right' }))
    fireEvent.click(screen.getByRole('button', { name: 'Worker Thread Debug Session' }))
    fireEvent.click(screen.getByRole('button', { name: 'Main Thread Debug Session' }))
    expect(await screen.findByRole('dialog', { name: 'Open in pane' })).toBeInTheDocument()
  })
})
