import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { chatSpaceKeys } from '@/features/chat-space/queries'
import { parseIdeTabIntent } from '@/features/environment/ide/ide-tab-link'
import { IdeWorkspaceContext, type VsCodeTarget } from '@/features/environment/ide/ide-workspace-context'
import type { ChatSpaceThreadWorkspaceDTO, ChatSpaceWorkspaceRebuildPreviewDTO } from '@/shared/api/generated/contracts'
import { setLocale } from '@/shared/i18n'
import { WorkspacePanel } from './WorkspacePanel'

const SPACE = '101'
const SESSION = '201'
const ENVIRONMENT = '301'
const THREAD = '9007199254740993'
const OTHER_THREAD = '9007199254740994'
const CONFIRMATION = 'a1000000-0000-4000-8000-000000000001'
const NEXT_CONFIRMATION = 'a1000000-0000-4000-8000-000000000002'
const INVALIDATED: ChatSpaceThreadWorkspaceDTO = {
  mode: 'MANAGED', cwd: '/srv/managed/root', commit: null, unavailableReason: 'REPOSITORY_CORRUPT', rebuildable: true,
}
const REBUILT: ChatSpaceThreadWorkspaceDTO = {
  ...INVALIDATED, commit: 'b'.repeat(40), unavailableReason: null, rebuildable: false,
}
const workspacePath = (threadId = THREAD, spaceId = SPACE) => `/api/chat-spaces/${spaceId}/threads/${threadId}/workspace`

function problem(status: number, reason: string, detail = '') {
  return Response.json({ reason, detail }, { status, headers: { 'Content-Type': 'application/problem+json' } })
}

function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>(done => { resolve = done })
  return { promise, resolve }
}

function setup(initial = INVALIDATED) {
  const workspaces = new Map([[workspacePath(), initial]])
  const state: {
    preview?: (scope: ChatSpaceWorkspaceRebuildPreviewDTO) => Response | Promise<Response>
    rebuild?: (path: string) => Response | Promise<Response>
    readFailure?: number
  } = {}
  const calls: { path: string; method: string; body?: unknown }[] = []
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const { pathname } = new URL(String(input), 'http://localhost')
    const method = init?.method ?? 'GET'
    const body: unknown = init?.body ? JSON.parse(String(init.body)) : undefined
    calls.push({ path: pathname, method, ...(body !== undefined ? { body } : {}) })
    if (method === 'POST' && pathname.endsWith('/workspace/rebuild-confirmation')) {
      const path = pathname.slice(0, -'/rebuild-confirmation'.length)
      const threadId = path.split('/').at(-2)!
      const scope = {
        confirmation: CONFIRMATION, threadId, sessionId: SESSION, environmentId: ENVIRONMENT,
        cwd: workspaces.get(path)!.cwd, reason: 'REPOSITORY_CORRUPT', threads: [THREAD, OTHER_THREAD],
      }
      return state.preview ? state.preview(scope) : Response.json(scope)
    }
    if (method === 'POST' && pathname.endsWith('/workspace/rebuild')) {
      const path = pathname.slice(0, -'/rebuild'.length)
      if (state.rebuild) return state.rebuild(path)
      workspaces.set(path, REBUILT)
      return Response.json(REBUILT)
    }
    if (method === 'GET' && pathname.endsWith('/workspace') && workspaces.has(pathname)) {
      if (state.readFailure) return problem(state.readFailure, 'WORKSPACE_UNAVAILABLE')
      return Response.json(workspaces.get(pathname))
    }
    throw new Error(`Unexpected request: ${method} ${pathname}`)
  }))
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  type PanelProps = Parameters<typeof WorkspacePanel>[0]
  const element = (props: Partial<PanelProps> & { workspace?: React.ContextType<typeof IdeWorkspaceContext> } = {}) =>
    <QueryClientProvider client={client}>
      <IdeWorkspaceContext.Provider value={props.workspace ?? null}>
        <WorkspacePanel spaceId={SPACE} threadId={THREAD} canRebuild {...props} />
      </IdeWorkspaceContext.Provider>
    </QueryClientProvider>
  const view = render(element())
  const pushStatus = async (next: ChatSpaceThreadWorkspaceDTO) => {
    workspaces.set(workspacePath(), next)
    await act(async () => { client.setQueryData(chatSpaceKeys.threadWorkspace(SPACE, THREAD), next) })
  }
  const posts = () => calls.filter(call => call.method === 'POST')
  const reads = () => calls.filter(call => call.method === 'GET')
  return { posts, reads, workspaces, state, client, pushStatus, rerender: (props: Parameters<typeof element>[0]) => view.rerender(element(props)) }
}

async function previewButton() {
  const button = await screen.findByRole('button', { name: 'Preview rebuild' })
  await waitFor(() => expect(button).toBeEnabled())
  return button
}

async function openReview() {
  fireEvent.click(await previewButton())
  return screen.findByRole('dialog', { name: 'Rebuild workspace baseline?' })
}

function confirmButton(dialog: HTMLElement) {
  return within(dialog).getByRole('button', { name: 'Rebuild baseline' })
}

async function readyToConfirm() {
  const button = confirmButton(await openReview())
  await waitFor(() => expect(button).toBeEnabled())
  return button
}

const PREVIEW_POST = { path: `${workspacePath()}/rebuild-confirmation`, method: 'POST' }
const rebuildPost = (confirmation = CONFIRMATION) => ({ path: `${workspacePath()}/rebuild`, method: 'POST', body: { confirmation } })

describe('WorkspacePanel', () => {
  beforeEach(() => setLocale('en-US'))
  afterEach(() => { cleanup(); vi.useRealTimers(); vi.unstubAllGlobals(); vi.restoreAllMocks() })

  it('opens the live Thread workspace directory in a new pane or browser tab', async () => {
    const cwd = '/srv/projects/thread #1'
    const viewId = '8b1d4808-3cc2-4977-9c47-2a436b9f0001'
    const target: VsCodeTarget = { kind: 'vscode', environmentId: ENVIRONMENT, viewId }
    const resolveTarget = vi.fn(() => target)
    const openBeside = vi.fn()
    const openTab = vi.spyOn(window, 'open').mockImplementation(() => null)
    const view = setup({ ...REBUILT, cwd })
    view.rerender({ fallbackCwd: '/stale', ide: { environmentId: ENVIRONMENT, open: vi.fn(), openBeside },
      workspace: { environments: [{ id: ENVIRONMENT, name: 'Dev', status: 'READY' }], resolveTarget } as never })
    fireEvent.click(await screen.findByRole('button', { name: 'Open in new pane' }))
    expect(resolveTarget).toHaveBeenCalledWith(ENVIRONMENT, cwd)
    expect(openBeside).toHaveBeenCalledWith(target)
    fireEvent.click(screen.getByRole('button', { name: 'Open in new browser tab' }))
    expect(parseIdeTabIntent(new URL(String(openTab.mock.calls[0]?.[0]), 'http://localhost').hash)).toEqual({ environmentId: ENVIRONMENT, directory: cwd })
  })

  it('requires a server preview and a separate confirmation, then updates the baseline without exposing the token or hash', async () => {
    const preview = deferred<void>()
    const { posts, reads, state, rerender } = setup()
    state.preview = async scope => { await preview.promise; return Response.json(scope) }
    rerender({
      placement: { id: SESSION, environmentId: ENVIRONMENT, title: 'Project', threads: [{ id: THREAD, title: 'Main', headEntryId: '1', canCompare: false, cwd: INVALIDATED.cwd }] },
      ide: { environmentId: ENVIRONMENT, environmentName: 'Dev host', open: vi.fn(), openBeside: vi.fn() },
    })
    const dialog = await openReview()
    expect(confirmButton(dialog)).toBeDisabled()
    expect(posts()).toEqual([PREVIEW_POST])
    await act(async () => { preview.resolve() })

    expect(within(dialog).getByText(INVALIDATED.cwd)).toBeVisible()
    expect(within(dialog).getByText('Dev host')).toHaveAttribute('title', ENVIRONMENT)
    expect(within(dialog).getByText('Project')).toHaveAttribute('title', SESSION)
    expect(within(within(dialog).getByRole('list')).getAllByRole('listitem').map(item => item.textContent)).toEqual(['Main', OTHER_THREAD])
    expect(within(dialog).getByText('The workspace repository is corrupt.')).toBeVisible()
    expect(within(dialog).getByText('Confirm within 5 minutes.')).toBeVisible()
    expect(within(dialog).getByText(/missing files are not restored/)).toBeVisible()
    expect(dialog).not.toHaveTextContent(CONFIRMATION)
    expect(confirmButton(dialog)).toBeEnabled()
    expect(posts()).toEqual([PREVIEW_POST])

    await userEvent.click(confirmButton(dialog))
    expect(await screen.findByText('File version available')).toBeVisible()
    expect(screen.getByText('Managed directory')).toBeVisible()
    expect(screen.queryByText(REBUILT.commit!)).not.toBeInTheDocument()
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(posts()).toEqual([PREVIEW_POST, rebuildPost()])
    expect(reads()).toHaveLength(2)
  })

  it('only offers a rebuild for eligible, authorized workspace status and discards the scope when the read fails', async () => {
    const view = setup(REBUILT)
    const key = chatSpaceKeys.threadWorkspace(SPACE, THREAD)
    expect(await screen.findByText('File version available')).toBeVisible()
    expect(screen.queryByRole('button', { name: 'Preview rebuild' })).not.toBeInTheDocument()

    await view.pushStatus(INVALIDATED)
    await readyToConfirm()
    view.rerender({ canRebuild: false })
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Preview rebuild' })).not.toBeInTheDocument()
    view.rerender({ canRebuild: true })
    await readyToConfirm()

    view.state.readFailure = 503
    await act(async () => { await view.client.invalidateQueries({ queryKey: key }) })
    expect(await screen.findByText('Workspace status unavailable')).toBeVisible()
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Preview rebuild' })).not.toBeInTheDocument()

    view.state.readFailure = undefined
    fireEvent.click(screen.getByRole('button', { name: 'Retry workspace status' }))
    await previewButton()
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(view.posts()).toEqual([PREVIEW_POST, PREVIEW_POST])
  })

  it('does not reopen a late preview after switching away and back, or keep a preview through a cwd change', async () => {
    const preview = deferred<void>()
    const view = setup()
    view.workspaces.set(workspacePath(OTHER_THREAD), { ...INVALIDATED, cwd: '/srv/other' })
    view.state.preview = async scope => { await preview.promise; return Response.json(scope) }
    const dialog = await openReview()
    expect(confirmButton(dialog)).toBeDisabled()
    view.rerender({ threadId: OTHER_THREAD })
    expect(await screen.findByText('/srv/other')).toBeVisible()
    view.rerender({ threadId: THREAD })
    await act(async () => { preview.resolve() })
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(view.posts()).toEqual([PREVIEW_POST])

    await readyToConfirm()
    await view.pushStatus({ ...INVALIDATED, cwd: '/srv/new' })
    expect(await screen.findByText('/srv/new')).toBeVisible()
    await view.pushStatus(INVALIDATED)
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(view.posts()).toEqual([PREVIEW_POST, PREVIEW_POST])
  })

  it('shows the placement change instead of accepting a preview for a different environment', async () => {
    const view = setup()
    view.rerender({ ide: { environmentId: ENVIRONMENT, open: vi.fn(), openBeside: vi.fn() } })
    view.state.preview = scope => Response.json({ ...scope, environmentId: '302' })
    const dialog = await openReview()
    expect(await within(dialog).findByRole('alert')).toHaveTextContent('This preview is no longer valid')
    expect(confirmButton(dialog)).toBeDisabled()
    expect(view.posts()).toEqual([PREVIEW_POST])
  })

  it('discards a preview at the local five-minute bound without submitting it', async () => {
    const view = setup()
    const opener = await previewButton()
    vi.useFakeTimers({ toFake: ['Date', 'setTimeout', 'clearTimeout'] })
    await act(async () => { fireEvent.click(opener) })
    const dialog = screen.getByRole('dialog')
    expect(confirmButton(dialog)).toBeEnabled()
    await act(async () => { await vi.advanceTimersByTimeAsync(5 * 60_000) })
    expect(within(dialog).getByRole('alert')).toHaveTextContent('This preview is no longer valid')
    expect(confirmButton(dialog)).toBeDisabled()
    expect(view.posts()).toEqual([PREVIEW_POST])
  })

  it('requires a new explicit preview and confirmation after the server rejects the scope', async () => {
    const { state, workspaces, posts } = setup()
    state.rebuild = () => problem(409, 'WORKSPACE_CONFIRMATION_REQUIRED')
    fireEvent.click(await readyToConfirm())
    expect(await screen.findByRole('alert')).toHaveTextContent('Preview the workspace again before rebuilding')
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(posts()).toEqual([PREVIEW_POST, rebuildPost()])

    state.preview = scope => Response.json({ ...scope, confirmation: NEXT_CONFIRMATION })
    state.rebuild = path => { workspaces.set(path, REBUILT); return Response.json(REBUILT) }
    const nextConfirm = await readyToConfirm()
    expect(posts()).toEqual([PREVIEW_POST, rebuildPost(), PREVIEW_POST])
    fireEvent.click(nextConfirm)
    expect(await screen.findByText('File version available')).toBeVisible()
    expect(posts()).toEqual([PREVIEW_POST, rebuildPost(), PREVIEW_POST, rebuildPost(NEXT_CONFIRMATION)])
  })

  it('reports that a busy session cannot be previewed without sending a rebuild', async () => {
    const view = setup()
    view.state.preview = () => problem(409, 'WORKSPACE_THREAD_BUSY', 'Session has a non-idle public root')
    fireEvent.click(await previewButton())
    expect(await screen.findByRole('alert')).toHaveTextContent('Session has a non-idle public root')
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(view.posts()).toEqual([PREVIEW_POST])
  })

  it.each([
    { status: 403, reason: 'OWNER_REQUIRED', message: 'You no longer have permission', visible: true },
    { status: 404, reason: 'RESOURCE_NOT_FOUND', message: 'Workspace access was lost', visible: false },
  ])('discards the scope on $status $reason and offers only a read-only status check', async ({ status, reason, message, visible }) => {
    const { state, workspaces, posts, reads } = setup()
    state.rebuild = path => {
      if (visible) workspaces.set(path, { ...INVALIDATED, rebuildable: false })
      else state.readFailure = 404
      return problem(status, reason)
    }
    fireEvent.click(await readyToConfirm())
    expect(await screen.findByRole('alert')).toHaveTextContent(message)
    const check = screen.getByRole('button', { name: 'Check workspace status' })
    await waitFor(() => expect(check).toBeEnabled())
    if (visible) expect(screen.getByText(INVALIDATED.cwd)).toBeVisible()
    else expect(screen.queryByText(INVALIDATED.cwd)).not.toBeInTheDocument()
    const before = reads().length
    fireEvent.click(check)
    await waitFor(() => expect(reads()).toHaveLength(before + 1))
    expect(screen.queryByRole('button', { name: 'Preview rebuild' })).not.toBeInTheDocument()
    expect(posts()).toEqual([PREVIEW_POST, rebuildPost()])
  })

  it.each([
    { failure: 'lost response', response: () => { throw new TypeError('Network disconnected') } },
    { failure: 'ambiguous host change', response: () => problem(409, 'HOST_PREPARATION_STALE') },
  ])('blocks any replay after $failure even if status still looks rebuildable', async ({ response }) => {
    const view = setup()
    view.state.rebuild = response
    fireEvent.click(await readyToConfirm())
    expect(await screen.findByRole('alert')).toHaveTextContent('The rebuild outcome is unknown')
    const check = screen.getByRole('button', { name: 'Check workspace status' })
    await waitFor(() => expect(check).toBeEnabled())
    const before = view.reads().length
    fireEvent.click(check)
    await waitFor(() => expect(view.reads()).toHaveLength(before + 1))
    expect(screen.queryByRole('button', { name: 'Preview rebuild' })).not.toBeInTheDocument()
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(view.posts()).toEqual([PREVIEW_POST, rebuildPost()])
  })

  it('submits at most once, and a late receipt only updates the originally confirmed target', async () => {
    const rebuild = deferred<Response>()
    const view = setup()
    view.state.rebuild = () => rebuild.promise
    const other = { ...INVALIDATED, cwd: '/srv/other' }
    view.workspaces.set(workspacePath(OTHER_THREAD), other)
    const confirm = await readyToConfirm()
    fireEvent.click(confirm)
    fireEvent.click(confirm)
    expect(confirm).toBeDisabled()
    view.rerender({ threadId: OTHER_THREAD })
    expect(await screen.findByText(other.cwd)).toBeVisible()
    await act(async () => { rebuild.resolve(Response.json(REBUILT)) })

    expect(view.client.getQueryData(chatSpaceKeys.threadWorkspace(SPACE, THREAD))).toEqual(REBUILT)
    expect(view.client.getQueryData(chatSpaceKeys.threadWorkspace(SPACE, OTHER_THREAD))).toEqual(other)
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(view.posts()).toEqual([PREVIEW_POST, rebuildPost()])
  })
})
