import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
import { CreateBranchDialog, type BranchCut } from './CreateBranchDialog'

function setup({ cut, workspaceMode = 'MANAGED', checkpoint, post }: {
  cut: BranchCut
  workspaceMode?: 'MANAGED' | 'EXISTING'
  checkpoint?: { commit: string | null; unavailableReason: string | null }
  post: (attempt: number, init?: RequestInit) => Promise<Response> | Response
}) {
  const requests: { path: string; method: string; key: string | null; body?: unknown }[] = []
  let postCount = 0
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = new URL(String(input), 'http://localhost')
    const method = init?.method ?? 'GET'
    if (method === 'GET' && url.pathname.endsWith('/checkpoints/end')) {
      requests.push({ path: url.pathname, method, key: null })
      return Response.json(checkpoint ?? { commit: 'commit-1', unavailableReason: null })
    }
    if (method === 'POST' && url.pathname === '/api/chat-spaces/space/threads/source/branches') {
      postCount += 1
      requests.push({
        path: url.pathname, method, key: new Headers(init?.headers).get('Idempotency-Key'),
        body: JSON.parse(String(init?.body)),
      })
      return post(postCount, init)
    }
    throw new Error(`Unexpected request: ${method} ${url.pathname}`)
  }))
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const onCreated = vi.fn()
  const onClose = vi.fn()
  render(<QueryClientProvider client={client}>
    <CreateBranchDialog spaceId="space" sourceThreadId="source" cut={cut} title="Branch title"
      agentOptions={[{ value: 'agent', label: 'Agent' }]} agentId="agent" workspaceMode={workspaceMode}
      onCreated={onCreated} onClose={onClose} />
  </QueryClientProvider>)
  return { requests, onCreated, onClose }
}

describe('CreateBranchDialog workspace versions', () => {
  beforeEach(() => setLocale('en-US'))
  afterEach(() => { cleanup(); vi.unstubAllGlobals() })

  it('branches in a non-managed session with a shared-files notice and no version lookup or useCurrentFiles flag', async () => {
    const { requests, onCreated } = setup({ cut: { turnEndEntryId: 'end' }, workspaceMode: 'EXISTING', post: () => Response.json({ threadId: 'created' }) })
    expect(screen.getByText('Independent conversation; files are still shared.')).toBeInTheDocument()
    const user = userEvent.setup()
    await user.type(screen.getByLabelText('First message'), 'Start from shared files')
    const create = screen.getByRole('button', { name: 'Create' })
    await waitFor(() => expect(create).toBeEnabled())
    await user.click(create)
    await waitFor(() => expect(onCreated).toHaveBeenCalledWith('created'))
    expect(requests).toHaveLength(1)
    expect(requests[0]).toMatchObject({
      key: expect.any(String),
      body: {
        title: 'Branch title', turnEndEntryId: 'end', agentId: 'agent',
        contents: [{ type: 'TEXT', text: 'Start from shared files' }],
      },
    })
    expect('useCurrentFiles' in (requests[0]!.body as object)).toBe(false)
  })

  it('shows a missing historical version explicitly and sends useCurrentFiles only after confirmation', async () => {
    const onCloseNeeded = setup({
      cut: { turnEndEntryId: 'end' },
      checkpoint: { commit: null, unavailableReason: 'CAPTURE_UNAVAILABLE' },
      post: () => Response.json({ threadId: 'created' }),
    })
    const user = userEvent.setup()
    await user.type(screen.getByLabelText('First message'), 'Branch anyway')
    expect(await screen.findByText(/This turn has no saved file version/)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Create' })).toBeDisabled()
    await user.click(screen.getByRole('button', { name: 'Choose another position' }))
    expect(onCloseNeeded.onClose).toHaveBeenCalledTimes(1)
    expect(onCloseNeeded.requests.filter(item => item.method === 'POST')).toHaveLength(0)

    cleanup()
    const confirmed = setup({
      cut: { turnEndEntryId: 'end' },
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
    expect(confirmed.requests[1]).toMatchObject({
      method: 'POST', key: expect.any(String),
      body: { turnEndEntryId: 'end', useCurrentFiles: true },
    })
  })

  it('omits useCurrentFiles when the selected turn already has a saved checkpoint', async () => {
    const { requests, onCreated } = setup({ cut: { turnEndEntryId: 'end' }, post: () => Response.json({ threadId: 'created' }) })
    const user = userEvent.setup()
    await user.type(screen.getByLabelText('First message'), 'Normal branch')
    const create = screen.getByRole('button', { name: 'Create' })
    await waitFor(() => expect(create).toBeEnabled())
    await user.click(create)
    await waitFor(() => expect(onCreated).toHaveBeenCalledWith('created'))
    const post = requests.find(item => item.method === 'POST')!
    expect('useCurrentFiles' in (post.body as object)).toBe(false)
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
      cut: { expectedHeadEntryId: 'head' },
      post: attempt => outcomes[attempt - 1]!(),
    })
    const user = userEvent.setup()
    await user.type(screen.getByLabelText('First message'), 'Try current head')
    await user.click(screen.getByRole('button', { name: 'Create' }))
    expect(await screen.findByText(/This turn has no saved file version/)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Create' })).toBeDisabled()
    expect(requests).toHaveLength(1)
    expect('useCurrentFiles' in (requests[0]!.body as object)).toBe(false)

    await user.click(screen.getByRole('checkbox', { name: 'Use current files for this branch' }))
    await user.click(screen.getByRole('button', { name: 'Create' }))
    const retry = await screen.findByRole('button', { name: 'Retry creation' })
    expect(requests).toHaveLength(2)
    expect(requests[1]!.body).toMatchObject({ expectedHeadEntryId: 'head', useCurrentFiles: true })
    expect(requests[1]!.key).toBeTruthy()
    expect(requests[1]!.key).not.toBe(requests[0]!.key)

    await user.click(retry)
    await waitFor(() => expect(onCreated).toHaveBeenCalledWith('created'))
    expect(requests).toHaveLength(3)
    expect(requests[2]!.body).toEqual(requests[1]!.body)
    expect(requests[2]!.key).toBe(requests[1]!.key)
  })
})
