import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
import { CreateBranchDialog } from './CreateBranchDialog'
import { ForkSessionDialog } from './ForkSessionDialog'

afterEach(() => { vi.unstubAllGlobals() })

it.each(['fork', 'branch'])('replays the exact %s until a rejection permits edits with a fresh key', async kind => {
  setLocale('en-US')
  const user = userEvent.setup()
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const attempts: { path: string; key: string | null; body: string }[] = []
  const outcomes = [0, 429, 401, 408, 503, 409]
  vi.stubGlobal('fetch', async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = new URL(String(input), 'http://localhost').pathname
    if (path.endsWith('/tree')) return Response.json({ treeVersion: '1', sessions: [], groups: [] })
    if (path.endsWith('/environments')) return Response.json([{ id: 'env', name: 'Host', status: 'READY' }])
    if (path.endsWith('/workspace-capability')) return Response.json({ available: true })
    if (init?.method !== 'POST') throw new Error(path)
    attempts.push({ path, key: new Headers(init.headers).get('Idempotency-Key'), body: String(init.body) })
    const status = outcomes.shift()
    if (status === 0) throw new TypeError('network interrupted')
    if (status) return Response.json({ title: 'Failure' }, { status, headers: { 'Content-Type': 'application/problem+json' } })
    return Response.json({ threadId: 'created' })
  })
  const onCreated = vi.fn()
  const space = { id: 'space', title: 'Space', version: '1', treeVersion: '1' }
  const dialog = (sourceThreadId: string) => <QueryClientProvider client={client}>
    {kind === 'fork'
      ? <ForkSessionDialog space={space} sourceThreadId={sourceThreadId} sourceSessionId="session" title="Original"
          turnEndEntryId="end" placement={{ environmentId: 'env', cwd: '/work' }} hasUnsent={false} onCreated={onCreated} onClose={vi.fn()} />
      : <CreateBranchDialog spaceId={space.id} sourceThreadId={sourceThreadId} title="Original" cut={{ expectedHeadEntryId: 'head' }}
          agentId="agent" agentOptions={[{ value: 'agent', label: 'Agent' }]} onCreated={onCreated} onClose={vi.fn()} />}
  </QueryClientProvider>
  const view = render(dialog('thread'))
  if (kind === 'branch') fireEvent.change(screen.getByLabelText('First message'), { target: { value: 'Continue' } })
  const title = screen.getByDisplayValue('Original')
  const button = screen.getByRole('button', { name: 'Create' })
  await waitFor(() => expect(button).toBeEnabled())
  await user.click(button)
  view.rerender(dialog('changed'))
  for (let i = 1; i <= 5; i++) {
    await waitFor(() => expect(screen.getByRole('button', { name: 'Retry creation' })).toBeEnabled())
    expect(title).toBeDisabled()
    await user.click(screen.getByRole('button', { name: 'Retry creation' }))
  }
  await waitFor(() => expect(title).toBeEnabled())
  expect(attempts[0]?.key).toBeTruthy()
  expect(attempts[0]?.path).toBe(`/api/chat-spaces/space/${kind === 'fork' ? 'forks' : 'threads/thread/branches'}`)
  expect(attempts).toEqual(Array(6).fill(attempts[0]))
  fireEvent.change(title, { target: { value: 'Edited' } })
  await user.click(button)
  await waitFor(() => expect(onCreated).toHaveBeenCalledWith('created'))
  expect(attempts[6]?.key).toBeTruthy()
  expect(attempts[6]?.key).not.toBe(attempts[0]?.key)
  expect(JSON.parse(attempts[6]!.body)).toMatchObject({ title: 'Edited' })
})
