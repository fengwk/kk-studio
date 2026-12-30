import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
import { CreateBranchDialog, type BranchCut } from './CreateBranchDialog'

type SetupOptions = {
  cut: BranchCut
  workspaceMode?: 'MANAGED' | 'EXISTING'
  environmentId?: string
  checkpoint?: { commit: string | null; unavailableReason: string | null }
  post: (attempt: number, init?: RequestInit) => Promise<Response> | Response
}

function setup(initial: SetupOptions) {
  const requests: { path: string; method: string; key: string | null; body?: unknown }[] = []
  let postCount = 0
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = new URL(String(input), 'http://localhost')
    const method = init?.method ?? 'GET'
    if (method === 'GET' && url.pathname.includes('/workspace/checkpoints/')) {
      requests.push({ path: url.pathname, method, key: null })
      return Response.json(initial.checkpoint ?? { commit: 'commit-1', unavailableReason: null })
    }
    if (method === 'POST' && url.pathname.endsWith('/branches')) {
      postCount += 1
      requests.push({
        path: url.pathname, method, key: new Headers(init?.headers).get('Idempotency-Key'),
        body: JSON.parse(String(init?.body)),
      })
      return initial.post(postCount, init)
    }
    throw new Error(`Unexpected request: ${method} ${url.pathname}`)
  }))
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const onCreated = vi.fn()
  const onClose = vi.fn()
  const element = (overrides: { cut?: BranchCut; workspaceMode?: 'MANAGED' | 'EXISTING'; environmentId?: string; sourceThreadId?: string } = {}) =>
    <QueryClientProvider client={client}>
      <CreateBranchDialog spaceId="space" sourceThreadId={overrides.sourceThreadId ?? 'source'} cut={overrides.cut ?? initial.cut}
        title="Branch title" agentOptions={[{ value: 'agent', label: 'Agent' }]} agentId="agent"
        workspaceMode={'workspaceMode' in overrides ? overrides.workspaceMode : initial.workspaceMode}
        environmentId={overrides.environmentId ?? initial.environmentId}
        onCreated={onCreated} onClose={onClose} />
    </QueryClientProvider>
  const view = render(element())
  return { requests, onCreated, onClose, rerenderWith: (overrides: Parameters<typeof element>[0]) => view.rerender(element(overrides)) }
}

describe('CreateBranchDialog workspace versions', () => {
  beforeEach(() => setLocale('en-US'))
  afterEach(() => { cleanup(); vi.unstubAllGlobals() })

  it('branches in a non-managed session with a shared-files notice and explicit useCurrentFiles false', async () => {
    const { requests, onCreated } = setup({ cut: { turnEndEntryId: 'end' }, workspaceMode: 'EXISTING', post: () => Response.json({ threadId: 'created' }) })
    expect(screen.getByText('Independent conversation; files are still shared.')).toBeInTheDocument()
    const user = userEvent.setup()
    await user.type(screen.getByLabelText('First message'), 'Start from shared files')
    const create = screen.getByRole('button', { name: 'Create' })
    await waitFor(() => expect(create).toBeEnabled())
    await user.click(create)
    await waitFor(() => expect(onCreated).toHaveBeenCalledWith('created'))
    expect(requests).toHaveLength(1)
    expect(requests[0]!.body).toEqual({
      title: 'Branch title', turnEndEntryId: 'end', agentId: 'agent',
      contents: [{ type: 'TEXT', text: 'Start from shared files' }], useCurrentFiles: false,
    })
  })

  it('shows a missing historical version explicitly and sends useCurrentFiles true only after confirmation', async () => {
    const first = setup({
      cut: { turnEndEntryId: 'end' }, workspaceMode: 'MANAGED',
      checkpoint: { commit: null, unavailableReason: 'CAPTURE_UNAVAILABLE' },
      post: () => Response.json({ threadId: 'created' }),
    })
    const user = userEvent.setup()
    await user.type(screen.getByLabelText('First message'), 'Branch anyway')
    expect(await screen.findByText(/This turn has no saved file version/)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Create' })).toBeDisabled()
    await user.click(screen.getByRole('button', { name: 'Choose another position' }))
    expect(first.onClose).toHaveBeenCalledTimes(1)
    expect(first.requests.filter(item => item.method === 'POST')).toHaveLength(0)

    cleanup()
    const confirmed = setup({
      cut: { turnEndEntryId: 'end' }, workspaceMode: 'MANAGED',
      checkpoint: { commit: null, unavailableReason: 'CAPTURE_UNAVAILABLE' },
      post: () => Response.json({ threadId: 'created' }),
    })
    await user.type(screen.getByLabelText('First message'), 'Branch anyway')
    await screen.findByText(/This turn has no saved file version/)
    await user.click(screen.getByRole('checkbox', { name: 'Use current files for this branch' }))
    const create = screen.getByRole('button', { name: 'Create' })
    expect(create).toBeEnabled()
    await user.click(create)
    await waitFor(() => expect(confirmed.onCreated).toHaveBeenCalledWith('created'))
    const post = confirmed.requests.find(item => item.method === 'POST')!
    expect(post).toMatchObject({ method: 'POST', key: expect.any(String) })
    expect(post.body).toMatchObject({ turnEndEntryId: 'end', useCurrentFiles: true })
  })

  it('sends explicit useCurrentFiles false when the selected turn already has a saved checkpoint', async () => {
    const { requests, onCreated } = setup({ cut: { turnEndEntryId: 'end' }, workspaceMode: 'MANAGED', post: () => Response.json({ threadId: 'created' }) })
    const user = userEvent.setup()
    await user.type(screen.getByLabelText('First message'), 'Normal branch')
    const create = screen.getByRole('button', { name: 'Create' })
    await waitFor(() => expect(create).toBeEnabled())
    await user.click(create)
    await waitFor(() => expect(onCreated).toHaveBeenCalledWith('created'))
    const post = requests.find(item => item.method === 'POST')!
    expect(post.body).toEqual({
      title: 'Branch title', turnEndEntryId: 'end', agentId: 'agent',
      contents: [{ type: 'TEXT', text: 'Normal branch' }], useCurrentFiles: false,
    })
  })

  it('handles a 409 WORKSPACE_COMMIT_UNAVAILABLE and keeps confirmed retries on the same idempotent request', async () => {
    const outcomes = [
      () => new Response(JSON.stringify({ title: 'Missing commit', reason: 'WORKSPACE_COMMIT_UNAVAILABLE' }), {
        status: 409, headers: { 'Content-Type': 'application/problem+json' },
      }),
      () => { throw new TypeError('response lost') },
      () => Response.json({ threadId: 'created' }),
    ]
    const { requests, onCreated } = setup({
      cut: { turnEndEntryId: 'end' }, workspaceMode: 'MANAGED', checkpoint: { commit: 'precheck-ok', unavailableReason: null },
      post: attempt => outcomes[attempt - 1]!(),
    })
    const user = userEvent.setup()
    await user.type(screen.getByLabelText('First message'), 'Try historical cut')
    await user.click(screen.getByRole('button', { name: 'Create' }))
    expect(await screen.findByText(/This turn has no saved file version/)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Create' })).toBeDisabled()
    const posts = () => requests.filter(item => item.method === 'POST')
    expect(posts()).toHaveLength(1)
    expect((posts()[0]!.body as { useCurrentFiles: boolean }).useCurrentFiles).toBe(false)
    expect(Object.hasOwn(posts()[0]!.body as object, 'useCurrentFiles')).toBe(true)

    await user.click(screen.getByRole('checkbox', { name: 'Use current files for this branch' }))
    await user.click(screen.getByRole('button', { name: 'Create' }))
    const retry = await screen.findByRole('button', { name: 'Retry creation' })
    expect(posts()).toHaveLength(2)
    expect(posts()[1]!.body).toMatchObject({ turnEndEntryId: 'end', useCurrentFiles: true })
    expect(posts()[1]!.key).toBeTruthy()
    expect(posts()[1]!.key).not.toBe(posts()[0]!.key)

    await user.click(retry)
    await waitFor(() => expect(onCreated).toHaveBeenCalledWith('created'))
    expect(posts()).toHaveLength(3)
    expect(posts()[2]!.body).toEqual(posts()[1]!.body)
    expect(posts()[2]!.key).toBe(posts()[1]!.key)
  })

  it.each(['environment', 'thread', 'cut'] as const)('clears current-files authorization when %s changes', async scope => {
    const { rerenderWith } = setup({
      cut: { turnEndEntryId: 'end' }, workspaceMode: 'MANAGED', environmentId: 'env-1',
      checkpoint: { commit: null, unavailableReason: 'NO_COMMIT' },
      post: () => Response.json({ threadId: 'created' }),
    })
    const user = userEvent.setup()
    await user.type(screen.getByLabelText('First message'), 'Need explicit opt-in')
    const checkbox = await screen.findByRole('checkbox', { name: 'Use current files for this branch' })
    await user.click(checkbox)
    expect(checkbox).toBeChecked()
    expect(screen.getByRole('button', { name: 'Create' })).toBeEnabled()

    if (scope === 'environment') rerenderWith({ environmentId: 'env-2' })
    if (scope === 'thread') rerenderWith({ sourceThreadId: 'other-thread' })
    if (scope === 'cut') rerenderWith({ cut: { turnEndEntryId: 'end-2' } })
    await waitFor(() => expect(screen.getByRole('checkbox', { name: 'Use current files for this branch' })).not.toBeChecked())
    expect(screen.getByRole('button', { name: 'Create' })).toBeDisabled()

    // A→B→A must not restore the consumed confirmation from A.
    if (scope === 'environment') rerenderWith({ environmentId: 'env-1' })
    if (scope === 'thread') rerenderWith({ sourceThreadId: 'source' })
    if (scope === 'cut') rerenderWith({ cut: { turnEndEntryId: 'end' } })
    expect(screen.getByRole('checkbox', { name: 'Use current files for this branch' })).not.toBeChecked()
    expect(screen.getByRole('button', { name: 'Create' })).toBeDisabled()
  })

  it('clears stale missing-version errors and confirmation when cut type switches with the same entry id', async () => {
    const outcomes = [
      () => new Response(JSON.stringify({ title: 'Missing commit', detail: 'No stored version', reason: 'WORKSPACE_COMMIT_UNAVAILABLE' }), {
        status: 409, headers: { 'Content-Type': 'application/problem+json' },
      }),
      () => Response.json({ threadId: 'created-second' }),
    ]
    const { requests, onCreated, rerenderWith } = setup({
      cut: { turnEndEntryId: 'same-id' }, workspaceMode: 'MANAGED', checkpoint: { commit: 'ok', unavailableReason: null },
      post: attempt => outcomes[attempt - 1]!(),
    })
    const user = userEvent.setup()
    await user.type(screen.getByLabelText('First message'), 'Keep message only')
    await user.click(screen.getByRole('button', { name: 'Create' }))
    await user.click(await screen.findByRole('checkbox', { name: 'Use current files for this branch' }))
    expect(screen.getByRole('button', { name: 'Create' })).toBeEnabled()

    rerenderWith({ cut: { expectedHeadEntryId: 'same-id' } })
    await waitFor(() => expect(screen.queryByRole('checkbox')).not.toBeInTheDocument())
    expect(screen.queryByText(/This turn has no saved file version/)).not.toBeInTheDocument()
    const create = screen.getByRole('button', { name: 'Create' })
    expect(create).toBeEnabled()
    await user.click(create)
    await waitFor(() => expect(onCreated).toHaveBeenCalledWith('created-second'))
    expect(requests.filter(item => item.method === 'POST')[1]!.body).toEqual({
      title: 'Branch title', expectedHeadEntryId: 'same-id', agentId: 'agent',
      contents: [{ type: 'TEXT', text: 'Keep message only' }], useCurrentFiles: false,
    })
  })

  it.each([
    { label: 'non-history cut', cut: { expectedHeadEntryId: 'head' } as BranchCut, workspaceMode: 'MANAGED' as const },
    { label: 'EXISTING session historical cut', cut: { turnEndEntryId: 'end' } as BranchCut, workspaceMode: 'EXISTING' as const },
  ])('never offers or sends useCurrentFiles true for $label even on WORKSPACE_COMMIT_UNAVAILABLE', async ({ cut, workspaceMode }) => {
    const { requests } = setup({
      cut, workspaceMode,
      post: () => new Response(JSON.stringify({ title: 'Missing commit', detail: 'No stored version', reason: 'WORKSPACE_COMMIT_UNAVAILABLE' }), {
        status: 409, headers: { 'Content-Type': 'application/problem+json' },
      }),
    })
    const user = userEvent.setup()
    await user.type(screen.getByLabelText('First message'), 'Try rejected mode')
    await user.click(screen.getByRole('button', { name: 'Create' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('No stored version')
    expect(screen.queryByRole('checkbox')).not.toBeInTheDocument()
    expect(screen.queryByText(/This turn has no saved file version/)).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'Create' }))
    await waitFor(() => expect(requests.filter(item => item.method === 'POST')).toHaveLength(2))
    for (const item of requests.filter(entry => entry.method === 'POST')) {
      expect((item.body as { useCurrentFiles: boolean }).useCurrentFiles).toBe(false)
    }
  })

  it('does not assume MANAGED or pre-check checkpoints when workspaceMode is undefined', async () => {
    const { requests, onCreated } = setup({
      cut: { turnEndEntryId: 'end' }, workspaceMode: undefined,
      post: () => Response.json({ threadId: 'created' }),
    })
    const user = userEvent.setup()
    await user.type(screen.getByLabelText('First message'), 'Unknown mode here')
    expect(screen.queryByRole('checkbox')).not.toBeInTheDocument()
    expect(requests.filter(item => item.method === 'GET')).toHaveLength(0)
    await user.click(screen.getByRole('button', { name: 'Create' }))
    await waitFor(() => expect(onCreated).toHaveBeenCalledWith('created'))
    expect((requests[0]!.body as { useCurrentFiles: boolean }).useCurrentFiles).toBe(false)
    expect(Object.hasOwn(requests[0]!.body as object, 'useCurrentFiles')).toBe(true)
  })
})
