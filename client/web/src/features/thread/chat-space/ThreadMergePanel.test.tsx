import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
import type {
  ChatSpaceMergeDTO,
  ChatSpaceMergeStateDTO,
  ChatSpaceMergeStatus,
} from '@/shared/api/generated/contracts'
import { ThreadMergePanel } from './ThreadMergePanel'
import {
  THREAD_MERGE_POLL_MS,
  threadMergeKey,
  threadMergePollInterval,
  useThreadMerge,
} from './thread-merge'

const SPACE = '10000000-0000-4000-8000-000000000001'
const TARGET = '10000000-0000-4000-8000-00000000000a'
const SOURCE = '10000000-0000-4000-8000-00000000000b'
const OTHER = '10000000-0000-4000-8000-00000000000c'
const TARGET_HEAD = '20000000-0000-4000-8000-00000000000a'
const SOURCE_HEAD = '20000000-0000-4000-8000-00000000000b'
const OTHER_HEAD = '20000000-0000-4000-8000-00000000000c'

const THREADS = [
  { id: TARGET, title: 'Main A' },
  { id: SOURCE, title: 'Experiment B' },
  { id: OTHER, title: 'Spike C' },
]

function mergeRecord(overrides: Partial<ChatSpaceMergeDTO> = {}): ChatSpaceMergeDTO {
  return {
    id: 'merge-1',
    sourceThreadId: SOURCE,
    targetThreadId: TARGET,
    status: 'EXECUTING',
    sourceCommit: 'source-commit',
    targetBefore: 'before-commit',
    targetAfter: null,
    reason: null,
    ...overrides,
  }
}

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), {
  status,
  headers: { 'Content-Type': status >= 400 ? 'application/problem+json' : 'application/json' },
})

let queryClient: QueryClient

function Harness({
  workspaceMode = 'MANAGED',
  canMerge = true,
  threads = THREADS,
}: {
  workspaceMode?: 'MANAGED' | 'EXISTING'
  canMerge?: boolean
  threads?: readonly { id: string; title: string }[]
}) {
  const query = useThreadMerge(SPACE, TARGET)
  return <ThreadMergePanel
    spaceId={SPACE}
    targetThreadId={TARGET}
    targetTitle="Main A"
    targetAgentName="Builder Agent"
    targetHeadEntryId={TARGET_HEAD}
    threads={threads}
    workspaceMode={workspaceMode}
    canMerge={canMerge}
    merge={query.data}
    mergeError={query.isError && !query.data}
    onRefreshMerge={() => void query.refetch()}
  />
}

function setupMergeFetch(initial: ChatSpaceMergeStateDTO = { active: null, last: null }) {
  let mergeState = initial
  const heads: Record<string, string> = { [SOURCE]: SOURCE_HEAD, [OTHER]: OTHER_HEAD }
  const postBodies: unknown[] = []
  const postKeys: string[] = []
  let onPost: ((call: number) => Promise<Response>) | undefined

  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = new URL(String(input), 'http://localhost')
    const method = init?.method ?? 'GET'
    if (method === 'GET' && url.pathname.endsWith('/workspace/merge')) return json(mergeState)
    if (method === 'GET' && url.pathname.startsWith('/api/harness/threads/')) {
      const threadId = url.pathname.split('/').pop()!
      return json({ thread: { threadId, headEntryId: heads[threadId] } })
    }
    if (method === 'POST' && url.pathname === `/api/chat-spaces/${SPACE}/threads/${TARGET}/workspace/merge`) {
      postBodies.push(JSON.parse(String(init?.body)))
      postKeys.push(new Headers(init?.headers).get('Idempotency-Key') ?? '')
      if (onPost) return onPost(postBodies.length)
      const body = postBodies.at(-1) as { sourceThreadId: string }
      const merge = mergeRecord({ sourceThreadId: body.sourceThreadId, status: 'EXECUTING' })
      mergeState = { active: merge, last: null }
      return json(merge)
    }
    throw new Error(`Unexpected fetch: ${method} ${url.pathname}`)
  })
  vi.stubGlobal('fetch', fetchMock)
  return {
    fetchMock,
    postBodies,
    postKeys,
    setMergeState: (next: ChatSpaceMergeStateDTO) => { mergeState = next },
    setSourceHead: (threadId: string, head: string) => { heads[threadId] = head },
    setOnPost: (handler: ((call: number) => Promise<Response>) | undefined) => { onPost = handler },
  }
}

async function openDialog() {
  const user = userEvent.setup()
  await user.click(await screen.findByRole('button', { name: 'Merge a thread…' }))
  const dialog = await screen.findByRole('dialog', { name: 'Merge into Main A' })
  return { user, dialog }
}

beforeEach(() => {
  localStorage.clear()
  setLocale('en-US')
  queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity } } })
})

afterEach(() => {
  cleanup()
  queryClient.clear()
  vi.useRealTimers()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  setLocale('zh-CN')
})

describe('ThreadMergePanel', () => {
  it('limits entry to managed multi-thread sessions and disables start while target is busy', async () => {
    setupMergeFetch()
    const { unmount } = render(<QueryClientProvider client={queryClient}>
      <Harness workspaceMode="EXISTING" />
    </QueryClientProvider>)
    expect(screen.queryByRole('button', { name: 'Merge a thread…' })).toBeNull()
    unmount()

    render(<QueryClientProvider client={queryClient}><Harness threads={[THREADS[0]!]} /></QueryClientProvider>)
    expect(screen.queryByRole('button', { name: 'Merge a thread…' })).toBeNull()
    cleanup()

    render(<QueryClientProvider client={queryClient}><Harness canMerge={false} /></QueryClientProvider>)
    expect(await screen.findByRole('button', { name: 'Merge a thread…' })).toBeDisabled()
  })

  it('confirms direction, fixed heads and target executor without client agent selection, then locks both ends', async () => {
    const api = setupMergeFetch()
    render(<QueryClientProvider client={queryClient}><Harness /></QueryClientProvider>)
    const { user, dialog } = await openDialog()

    expect(within(dialog).getByText(/Direction: source → target/)).toBeInTheDocument()
    expect(within(dialog).getByText('Main A · Builder Agent')).toBeInTheDocument()
    expect(await within(dialog).findByText(SOURCE_HEAD)).toBeVisible()
    expect(within(dialog).getByText(TARGET_HEAD)).toBeVisible()
    expect(within(dialog).queryByRole('button', { name: /Agent/ })).toBeNull()
    expect(within(dialog).getByRole('button', { name: 'Source thread' })).toHaveAttribute('aria-haspopup', 'listbox')

    await user.click(within(dialog).getByRole('button', { name: 'Source thread' }))
    expect(screen.queryByRole('option', { name: 'Main A' })).toBeNull()
    await user.click(screen.getByRole('option', { name: 'Spike C' }))
    expect(await within(dialog).findByText(OTHER_HEAD)).toBeVisible()

    const textarea = within(dialog).getByRole('textbox', { name: 'Merge instructions' })
    const start = within(dialog).getByRole('button', { name: 'Start merge' })
    expect(start).toBeDisabled()
    fireEvent.change(textarea, { target: { value: '   ' } })
    expect(start).toBeDisabled()
    fireEvent.change(textarea, { target: { value: '  Adopt verified fixes only  ' } })
    expect(start).toBeEnabled()
    await user.click(start)

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(api.postBodies).toEqual([{
      sourceThreadId: OTHER,
      sourceHeadEntryId: OTHER_HEAD,
      targetHeadEntryId: TARGET_HEAD,
      instructions: 'Adopt verified fixes only',
    }])
    expect(api.postKeys[0]).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/)
    expect(await screen.findByRole('status', { name: 'Merge in progress' })).toHaveTextContent('Spike C → Main A')
    expect(queryClient.getQueryData<ChatSpaceMergeStateDTO>(threadMergeKey(SPACE, OTHER))?.active?.id).toBe('merge-1')
    expect(queryClient.getQueryData<ChatSpaceMergeStateDTO>(threadMergeKey(SPACE, TARGET))?.active?.id).toBe('merge-1')
  })

  it('enforces 8192 UTF-16 code units on instructions', async () => {
    setupMergeFetch()
    render(<QueryClientProvider client={queryClient}><Harness /></QueryClientProvider>)
    const { dialog } = await openDialog()
    const textarea = within(dialog).getByRole('textbox', { name: 'Merge instructions' })
    await within(dialog).findByText(SOURCE_HEAD)
    const start = within(dialog).getByRole('button', { name: 'Start merge' })

    fireEvent.change(textarea, { target: { value: '😀'.repeat(4097) } })
    expect(within(dialog).getByRole('alert')).toHaveTextContent('8192')
    expect(start).toBeDisabled()

    fireEvent.change(textarea, { target: { value: '😀'.repeat(4096) } })
    expect(start).toBeEnabled()
  })

  it('checks merge status on unknown outcome and accepts existing active merge without a second POST', async () => {
    const api = setupMergeFetch()
    api.setOnPost(async () => { throw new TypeError('connection lost after write') })
    render(<QueryClientProvider client={queryClient}><Harness /></QueryClientProvider>)
    const { user, dialog } = await openDialog()
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Merge instructions' }), { target: { value: 'Merge carefully' } })
    await user.click(await within(dialog).findByRole('button', { name: 'Start merge' }))

    expect(await within(dialog).findByRole('alert')).toHaveTextContent('original request key')
    await waitFor(() => expect(api.postBodies).toHaveLength(1))
    expect(within(dialog).getByRole('textbox', { name: 'Merge instructions' })).toBeDisabled()

    // Server actually started before the response was lost.
    api.setMergeState({ active: mergeRecord(), last: null })
    await user.click(within(dialog).getByRole('button', { name: 'Check and retry' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(screen.getByRole('status', { name: 'Merge in progress' })).toBeVisible()
    expect(api.postBodies).toHaveLength(1)
  })

  it('replays an unresolved request with identical key and body only after querying status', async () => {
    const api = setupMergeFetch()
    api.setOnPost(async call => {
      if (call === 1) return json({ title: 'Bad gateway' }, 502)
      const completed = mergeRecord({ status: 'COMPLETED' })
      api.setMergeState({ active: null, last: completed })
      return json(completed)
    })
    render(<QueryClientProvider client={queryClient}><Harness /></QueryClientProvider>)
    const { user, dialog } = await openDialog()
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Merge instructions' }), { target: { value: 'Keep release notes' } })
    await user.click(await within(dialog).findByRole('button', { name: 'Start merge' }))
    await within(dialog).findByRole('alert')
    await waitFor(() => expect(api.postBodies).toHaveLength(1))

    await user.click(within(dialog).getByRole('button', { name: 'Check and retry' }))
    await waitFor(() => expect(api.postBodies).toHaveLength(2))
    expect(api.postKeys[1]).toBe(api.postKeys[0])
    expect(api.postBodies[1]).toEqual(api.postBodies[0])

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(screen.getByText('Experiment B → Main A · Execution completed')).toBeVisible()
    expect(screen.getByText('Execution outcome only; does not mean everything was adopted.')).toBeVisible()
  })

  it('refreshes heads on 409 conflict and creates a new key only for a new confirmed attempt', async () => {
    const api = setupMergeFetch()
    let conflicts = 0
    api.setOnPost(async call => {
      if (call === 1) {
        conflicts += 1
        api.setSourceHead(SOURCE, OTHER_HEAD)
        return json({ title: 'Conflict', reason: 'HEAD_CHANGED' }, 409)
      }
      return json(mergeRecord({ status: 'PREPARING' }))
    })
    render(<QueryClientProvider client={queryClient}><Harness /></QueryClientProvider>)
    const { user, dialog } = await openDialog()
    const textarea = within(dialog).getByRole('textbox', { name: 'Merge instructions' })
    await within(dialog).findByText(SOURCE_HEAD)
    fireEvent.change(textarea, { target: { value: 'First instruction' } })
    await user.click(within(dialog).getByRole('button', { name: 'Start merge' }))

    expect(await within(dialog).findByRole('alert')).toHaveTextContent('Merge rejected')
    await waitFor(() => expect(within(dialog).getByText(OTHER_HEAD)).toBeVisible())
    expect(textarea).toBeEnabled()
    fireEvent.change(textarea, { target: { value: 'Adjusted instruction' } })
    await user.click(within(dialog).getByRole('button', { name: 'Start merge' }))
    await waitFor(() => expect(api.postBodies).toHaveLength(2))
    expect(conflicts).toBe(1)
    expect(api.postKeys[1]).not.toBe(api.postKeys[0])
    expect((api.postBodies[1] as { sourceHeadEntryId: string }).sourceHeadEntryId).toBe(OTHER_HEAD)
  })

  it('shows stable terminal reason codes and hints before repeating a previously merged source', async () => {
    setupMergeFetch({
      active: null,
      last: mergeRecord({ status: 'FAILED', reason: 'TARGET_AGENT_UNAVAILABLE' }),
    })
    render(<QueryClientProvider client={queryClient}><Harness /></QueryClientProvider>)
    expect(await screen.findByText('TARGET_AGENT_UNAVAILABLE')).toBeVisible()
    const { user, dialog } = await openDialog()
    expect(within(dialog).getByText(/does not auto-skip unadopted content/)).toBeVisible()
    await user.click(within(dialog).getByRole('button', { name: 'Cancel' }))
  })

  it('polls only while active, refreshes on completion, and exposes bounded poll intervals', async () => {
    const activeMerge = mergeRecord({ status: 'EXECUTING' })
    let state: ChatSpaceMergeStateDTO = { active: activeMerge, last: null }
    let mergeGets = 0
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname.endsWith('/workspace/merge')) {
        mergeGets += 1
        return json(state)
      }
      throw new Error(`Unexpected GET ${url.pathname}`)
    })
    vi.stubGlobal('fetch', fetchMock)
    expect(threadMergePollInterval({ active: activeMerge, last: null })).toBe(THREAD_MERGE_POLL_MS)
    expect(threadMergePollInterval({ active: null, last: mergeRecord({ status: 'STOPPED' }) })).toBe(false)

    vi.useFakeTimers()
    render(<QueryClientProvider client={queryClient}><Harness /></QueryClientProvider>)
    await act(async () => { await vi.advanceTimersByTimeAsync(0) })
    expect(screen.getByRole('status', { name: 'Merge in progress' })).toBeVisible()
    expect(mergeGets).toBe(1)

    state = { active: null, last: { ...activeMerge, status: 'STOPPED' as ChatSpaceMergeStatus } }
    await act(async () => { await vi.advanceTimersByTimeAsync(THREAD_MERGE_POLL_MS + 50) })
    expect(screen.getByText('Experiment B → Main A · Stopped')).toBeVisible()
    const settledGets = mergeGets

    await act(async () => { await vi.advanceTimersByTimeAsync(THREAD_MERGE_POLL_MS * 5) })
    expect(mergeGets).toBe(settledGets)
  })
})
