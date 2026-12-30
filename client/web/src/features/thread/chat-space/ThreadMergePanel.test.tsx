import { QueryClient, QueryClientProvider, useQuery } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  THREAD_MERGE_POLL_MS,
  chatSpaceKeys,
  threadMergePollInterval,
  threadMergeQuery,
} from '@/features/chat-space/queries'
import type { ThreadMergeDraftState } from '@/features/chat-space/queries'
import { setLocale } from '@/shared/i18n'
import type {
  ChatSpaceMergeCreateDTO,
  ChatSpaceMergeDTO,
  ChatSpaceMergeStateDTO,
} from '@/shared/api/generated/contracts'
import { MERGE_INSTRUCTIONS_MAX, ThreadMergePanel } from './ThreadMergePanel'

const SPACE = '268435456000000001'
const TARGET = '268435456000000002'
const SOURCE = '268435456000000003'
const OTHER = '268435456000000004'
const SECOND_TARGET = '268435456000000005'
const TARGET_HEAD = '536870912000000010'
const SOURCE_HEAD = '536870912000000011'
const OTHER_HEAD = '536870912000000012'
const SECOND_TARGET_HEAD = '536870912000000013'

const THREADS = [
  { id: TARGET, title: 'Main A' },
  { id: SOURCE, title: 'Experiment B' },
  { id: OTHER, title: 'Spike C' },
]
const SECOND_THREADS = [
  { id: SECOND_TARGET, title: 'Main D' },
  { id: TARGET, title: 'Main A' },
  { id: SOURCE, title: 'Experiment B' },
]

function mergeRecord(overrides: Partial<ChatSpaceMergeDTO> = {}): ChatSpaceMergeDTO {
  return {
    id: '268435456000000006',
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

const TARGET_HEADS: Record<string, string> = {
  [TARGET]: TARGET_HEAD,
  [SECOND_TARGET]: SECOND_TARGET_HEAD,
  [SOURCE]: SOURCE_HEAD,
  [OTHER]: OTHER_HEAD,
}

let queryClient: QueryClient

function Harness({
  targetId = TARGET,
  targetHead = TARGET_HEADS[targetId],
  workspaceMode = 'MANAGED',
  canMerge = true,
  threads = THREADS,
}: {
  targetId?: string
  targetHead?: string
  workspaceMode?: 'MANAGED' | 'EXISTING'
  canMerge?: boolean
  threads?: readonly { id: string; title: string }[]
}) {
  const query = useQuery(threadMergeQuery(SPACE, targetId))
  return <ThreadMergePanel
    spaceId={SPACE}
    targetThreadId={targetId}
    targetTitle={threads.find(item => item.id === targetId)?.title ?? 'Target'}
    targetAgentName="Builder Agent"
    targetHeadEntryId={targetHead}
    threads={threads}
    workspaceMode={workspaceMode}
    canMerge={canMerge}
    merge={query.data}
    mergeError={query.isError && !query.data}
    onRefreshMerge={() => void query.refetch()}
  />
}

function renderHarness(props: Parameters<typeof Harness>[0] = {}) {
  return render(<QueryClientProvider client={queryClient}><Harness {...props} /></QueryClientProvider>)
}

function setupMergeFetch(initial: ChatSpaceMergeStateDTO = { active: null, last: null }) {
  let mergeState: ChatSpaceMergeStateDTO | Promise<ChatSpaceMergeStateDTO> = initial
  const heads: Record<string, string> = { ...TARGET_HEADS }
  const failedSources = new Set<string>()
  const posts: Array<{ targetId: string; body: ChatSpaceMergeCreateDTO; key: string }> = []
  const mergeGets: string[] = []
  let onPost: ((info: { targetId: string; body: ChatSpaceMergeCreateDTO; key: string; call: number }) => Promise<Response | null>) | undefined

  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = new URL(String(input), 'http://localhost')
    const method = init?.method ?? 'GET'
    const mergeMatch = url.pathname.match(new RegExp(`^/api/chat-spaces/${SPACE}/threads/([^/]+)/workspace/merge$`))
    if (method === 'GET' && mergeMatch) {
      mergeGets.push(mergeMatch[1]!)
      return json(await mergeState)
    }
    if (method === 'GET' && url.pathname.startsWith('/api/harness/threads/')) {
      const threadId = url.pathname.split('/').pop()!
      if (failedSources.has(threadId)) return json({ title: 'Snapshot unavailable' }, 503)
      return json({ thread: { threadId, headEntryId: heads[threadId] } })
    }
    if (method === 'POST' && mergeMatch) {
      const targetId = mergeMatch[1]!
      const body = JSON.parse(String(init?.body)) as ChatSpaceMergeCreateDTO
      const key = new Headers(init?.headers).get('Idempotency-Key') ?? ''
      posts.push({ targetId, body, key })
      const custom = onPost ? await onPost({ targetId, body, key, call: posts.length }) : null
      if (custom) return custom
      const merge = mergeRecord({ sourceThreadId: body.sourceThreadId, targetThreadId: targetId, status: 'EXECUTING' })
      mergeState = { active: merge, last: null }
      return json(merge)
    }
    throw new Error(`Unexpected fetch: ${method} ${url.pathname}`)
  })
  vi.stubGlobal('fetch', fetchMock)
  return {
    posts,
    mergeGets,
    setMergeState: (next: typeof mergeState) => { mergeState = next },
    setSourceHead: (threadId: string, head: string) => { heads[threadId] = head },
    failSource: (threadId: string, failed: boolean) => {
      if (failed) failedSources.add(threadId)
      else failedSources.delete(threadId)
    },
    setOnPost: (handler: ((info: { targetId: string; body: ChatSpaceMergeCreateDTO; key: string; call: number }) => Promise<Response | null>) | undefined) => { onPost = handler },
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
    const { unmount } = renderHarness({ workspaceMode: 'EXISTING' })
    expect(screen.queryByRole('button', { name: 'Merge a thread…' })).toBeNull()
    unmount()

    renderHarness({ threads: [THREADS[0]!] })
    expect(screen.queryByRole('button', { name: 'Merge a thread…' })).toBeNull()
    cleanup()

    renderHarness({ canMerge: false })
    expect(await screen.findByRole('button', { name: 'Merge a thread…' })).toBeDisabled()
  })

  it('confirms direction, fixed heads and target executor without client agent selection, then locks both ends', async () => {
    const api = setupMergeFetch()
    renderHarness()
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
    expect(api.posts).toHaveLength(1)
    expect(api.posts[0]).toMatchObject({
      targetId: TARGET,
      body: {
        sourceThreadId: OTHER,
        sourceHeadEntryId: OTHER_HEAD,
        targetHeadEntryId: TARGET_HEAD,
        instructions: 'Adopt verified fixes only',
      },
    })
    expect(api.posts[0]!.key).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/)
    expect(await screen.findByRole('status', { name: 'Merge in progress' })).toHaveTextContent('Spike C → Main A')
    expect(queryClient.getQueryData<ChatSpaceMergeStateDTO>(chatSpaceKeys.threadMerge(SPACE, OTHER))?.active?.id).toBe('268435456000000006')
    expect(queryClient.getQueryData<ChatSpaceMergeStateDTO>(chatSpaceKeys.threadMerge(SPACE, TARGET))?.active?.id).toBe('268435456000000006')
  })

  it('enforces 8192 UTF-16 code units on instructions', async () => {
    setupMergeFetch()
    renderHarness()
    const { dialog } = await openDialog()
    const textarea = within(dialog).getByRole('textbox', { name: 'Merge instructions' })
    await within(dialog).findByText(SOURCE_HEAD)
    const start = within(dialog).getByRole('button', { name: 'Start merge' })

    fireEvent.change(textarea, { target: { value: '😀'.repeat(MERGE_INSTRUCTIONS_MAX / 2 + 1) } })
    expect(within(dialog).getByRole('alert')).toHaveTextContent('8192')
    expect(start).toBeDisabled()

    fireEvent.change(textarea, { target: { value: '😀'.repeat(MERGE_INSTRUCTIONS_MAX / 2) } })
    expect(start).toBeEnabled()
  })

  it.each([
    { case: 'another source merge occupies the threads', active: mergeRecord({ id: 'other-source-merge', sourceThreadId: OTHER, targetThreadId: TARGET }) },
    { case: 'a different caller ran the same source and target direction', active: mergeRecord({ id: 'other-caller-merge', sourceThreadId: SOURCE, targetThreadId: TARGET }) },
  ])('never proves an unknown attempt from GET active occupancy ($case); only same-key same-body POST receipt succeeds', async ({ active: otherActive }) => {
    const api = setupMergeFetch()
    api.setOnPost(async ({ call }) => {
      if (call === 1) return json({ title: 'Bad gateway' }, 502)
      const completed = mergeRecord({ id: 'our-receipt', status: 'COMPLETED', targetAfter: 'after' })
      api.setMergeState({ active: null, last: completed })
      return json(completed)
    })
    renderHarness()
    const { user, dialog } = await openDialog()
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Merge instructions' }), { target: { value: 'Merge carefully' } })
    await user.click(await within(dialog).findByRole('button', { name: 'Start merge' }))

    expect(await within(dialog).findByRole('alert')).toHaveTextContent('original request key')
    await waitFor(() => expect(api.posts).toHaveLength(1))
    const originalKey = api.posts[0]!.key
    const originalBody = api.posts[0]!.body

    // Another operation (even the same direction) is visible via GET; it must not be treated as our receipt or written over.
    api.setMergeState({ active: otherActive, last: null })
    await user.click(within(dialog).getByRole('button', { name: 'Check and retry' }))
    expect(await within(dialog).getByText(/Nothing new was sent/)).toBeVisible()
    expect(api.posts).toHaveLength(1)
    expect(queryClient.getQueryData<ThreadMergeDraftState>(chatSpaceKeys.threadMergeDraft(SPACE, TARGET))?.attempt).toEqual({
      key: originalKey, body: originalBody,
    })
    expect(within(dialog).getByRole('textbox', { name: 'Merge instructions' })).toHaveValue(originalBody.instructions)

    // Occupancy finishes: only now can the user explicitly replay the original key and body.
    api.setMergeState({ active: null, last: { ...otherActive, status: 'COMPLETED' } })
    await act(async () => { await queryClient.refetchQueries({ queryKey: chatSpaceKeys.threadMerge(SPACE, TARGET), exact: true }) })
    await waitFor(() => expect(within(dialog).getByRole('button', { name: 'Check and retry' })).toBeEnabled())
    await user.click(within(dialog).getByRole('button', { name: 'Check and retry' }))

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(api.posts).toHaveLength(2)
    expect(api.posts[1]).toEqual(api.posts[0])
    expect(screen.getByText('Experiment B → Main A · Execution completed')).toBeVisible()
    expect(screen.getByText('Execution outcome only; does not mean everything was adopted.')).toBeVisible()
    // Both sides' merge cache entries are updated from the terminal receipt; active queries refetch.
    expect(queryClient.getQueryData<ChatSpaceMergeStateDTO>(chatSpaceKeys.threadMerge(SPACE, SOURCE))?.last?.id).toBe('our-receipt')
    expect(queryClient.getQueryData<ChatSpaceMergeStateDTO>(chatSpaceKeys.threadMerge(SPACE, TARGET))?.last?.id).toBe('our-receipt')
  })

  it('blocks Cancel and Escape during the retry occupancy check before replaying once', async () => {
    const api = setupMergeFetch()
    api.setOnPost(async ({ call }) => call === 1 ? json({ title: 'Bad gateway' }, 502) : null)
    renderHarness()
    const { user, dialog } = await openDialog()
    await within(dialog).findByText(SOURCE_HEAD)
    fireEvent.change(within(dialog).getByRole('textbox'), { target: { value: 'Merge carefully' } })
    await user.click(within(dialog).getByRole('button', { name: 'Start merge' }))
    await within(dialog).findByText(/original request key/)
    await waitFor(() => expect(queryClient.isFetching()).toBe(0))
    let release!: (state: ChatSpaceMergeStateDTO) => void
    api.setMergeState(new Promise<ChatSpaceMergeStateDTO>(resolve => { release = resolve }))
    const before = api.mergeGets.length
    try {
      await user.click(within(dialog).getByRole('button', { name: 'Check and retry' }))
      expect(api.mergeGets.slice(before)).toEqual([TARGET])
      const cancel = within(dialog).getByRole('button', { name: 'Cancel' })
      await user.click(cancel)
      await user.keyboard('{Escape}')
      expect(cancel).toBeDisabled()
      expect(dialog).toBeVisible()
      expect(api.posts).toHaveLength(1)
    } finally {
      await act(async () => { release({ active: null, last: null }) })
    }
    await waitFor(() => expect(api.posts).toHaveLength(2))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(api.posts).toEqual([api.posts[0], api.posts[0]])
  })

  it('keeps an unconfirmed attempt and key bound to its target across dialog close and panel unmount', async () => {
    const api = setupMergeFetch()
    api.setOnPost(async ({ targetId, call }) => {
      if (targetId === TARGET && call === 1) return json({ title: 'Bad gateway' }, 503)
      if (targetId === SECOND_TARGET) {
        const merge = mergeRecord({ id: 'd-merge', sourceThreadId: TARGET, targetThreadId: SECOND_TARGET, status: 'PREPARING' })
        api.setMergeState({ active: merge, last: null })
        return json(merge)
      }
      const completed = mergeRecord({ id: 'a-final', status: 'COMPLETED', targetAfter: 'after' })
      api.setMergeState({ active: null, last: completed })
      return json(completed)
    })
    const first = renderHarness()
    const { user, dialog } = await openDialog()
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Merge instructions' }), { target: { value: 'Keep A instruction' } })
    await user.click(await within(dialog).findByRole('button', { name: 'Start merge' }))
    await within(dialog).findByText(/original request key/)
    const keyA = api.posts[0]!.key

    // Close dialog, then unmount and switch to another target.
    await user.click(within(dialog).getByRole('button', { name: 'Cancel' }))
    first.unmount()
    // A long-running merge can outlive the normal five-minute query cache window.
    expect(queryClient.getQueryCache().find({ queryKey: chatSpaceKeys.threadMergeDraft(SPACE, TARGET) })?.gcTime).toBe(Infinity)
    const second = renderHarness({ targetId: SECOND_TARGET, threads: SECOND_THREADS })
    await screen.findByRole('button', { name: 'Merge a thread…' })
    expect(screen.queryByText(/Unresolved merge request saved/)).toBeNull()
    const user2 = userEvent.setup()
    await user2.click(screen.getByRole('button', { name: 'Merge a thread…' }))
    const dialogD = await screen.findByRole('dialog', { name: 'Merge into Main D' })
    fireEvent.change(within(dialogD).getByRole('textbox', { name: 'Merge instructions' }), { target: { value: 'Instruction for D' } })
    await within(dialogD).findByText(TARGET_HEAD)
    await user2.click(within(dialogD).getByRole('button', { name: 'Start merge' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(api.posts).toHaveLength(2)
    expect(api.posts[1]!.targetId).toBe(SECOND_TARGET)
    expect(api.posts[1]!.key).not.toBe(keyA)

    second.unmount()
    api.setMergeState({ active: null, last: null })
    api.failSource(SOURCE, true)
    const movedTargetHead = '536870912000000014'
    renderHarness({ targetId: TARGET, targetHead: movedTargetHead, threads: THREADS.filter(thread => thread.id === TARGET) })
    expect(await screen.findByText(/Unresolved merge request saved/)).toBeVisible()
    const reopened = await openDialog()
    const reopenedTextarea = within(reopened.dialog).getByRole('textbox', { name: 'Merge instructions' })
    await waitFor(() => expect(reopenedTextarea).toHaveValue('Keep A instruction'))
    expect(within(reopened.dialog).getByText(SOURCE_HEAD)).toBeVisible()
    expect(within(reopened.dialog).getByText(TARGET_HEAD)).toBeVisible()
    expect(within(reopened.dialog).queryByText(movedTargetHead)).not.toBeInTheDocument()
    api.setMergeState({ active: null, last: null })
    await waitFor(() => expect(within(reopened.dialog).getByRole('button', { name: 'Check and retry' })).toBeEnabled())
    await reopened.user.click(within(reopened.dialog).getByRole('button', { name: 'Check and retry' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(api.posts).toHaveLength(3)
    expect(api.posts[2]).toEqual(api.posts[0])
  })

  it('blocks submission when canMerge turns false or the selected source disappears after opening', async () => {
    const api = setupMergeFetch()
    const view = renderHarness()
    const { user, dialog } = await openDialog()
    const textarea = within(dialog).getByRole('textbox', { name: 'Merge instructions' })
    await within(dialog).findByText(SOURCE_HEAD)
    fireEvent.change(textarea, { target: { value: 'Should not submit while busy' } })
    const start = () => within(dialog).getByRole('button', { name: 'Start merge' })
    expect(start()).toBeEnabled()

    view.rerender(<QueryClientProvider client={queryClient}><Harness canMerge={false} /></QueryClientProvider>)
    expect(start()).toBeDisabled()
    await user.click(start())
    expect(api.posts).toHaveLength(0)

    view.rerender(<QueryClientProvider client={queryClient}><Harness threads={THREADS.filter(item => item.id !== SOURCE)} /></QueryClientProvider>)
    expect(start()).toBeDisabled()
    expect(within(dialog).getByText('Source cut point unavailable.')).toBeVisible()
    expect(within(dialog).queryByText(SOURCE_HEAD)).toBeNull()
    await user.click(start())
    expect(api.posts).toHaveLength(0)
  })

  it('disables submission on failed source snapshot without stale head reuse', async () => {
    const api = setupMergeFetch()
    api.failSource(OTHER, true)
    renderHarness()
    const { user, dialog } = await openDialog()
    await within(dialog).findByText(SOURCE_HEAD)
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Merge instructions' }), { target: { value: 'Switch source' } })
    await user.click(within(dialog).getByRole('button', { name: 'Source thread' }))
    await user.click(screen.getByRole('option', { name: 'Spike C' }))
    expect(await within(dialog).findByText('Source cut point unavailable.')).toBeVisible()
    expect(within(dialog).queryByText(OTHER_HEAD)).toBeNull()
    expect(within(dialog).queryByText(SOURCE_HEAD)).toBeNull()
    expect(within(dialog).getByRole('button', { name: 'Start merge' })).toBeDisabled()
    expect(api.posts).toHaveLength(0)
  })

  it('refreshes heads on 409 conflict and creates a new key only for a new confirmed attempt', async () => {
    const api = setupMergeFetch()
    api.setOnPost(async ({ call }) => {
      if (call === 1) {
        api.setSourceHead(SOURCE, OTHER_HEAD)
        return json({ title: 'Conflict', reason: 'HEAD_CHANGED' }, 409)
      }
      return null
    })
    renderHarness()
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
    await waitFor(() => expect(api.posts).toHaveLength(2))
    expect(api.posts[1]!.key).not.toBe(api.posts[0]!.key)
    expect(api.posts[1]!.body.sourceHeadEntryId).toBe(OTHER_HEAD)
  })

  it('shows stable terminal reason codes and hints before repeating a previously merged source', async () => {
    setupMergeFetch({
      active: null,
      last: mergeRecord({ status: 'FAILED', reason: 'TARGET_AGENT_UNAVAILABLE' }),
    })
    renderHarness()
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
    renderHarness()
    await act(async () => { await vi.advanceTimersByTimeAsync(0) })
    expect(screen.getByRole('status', { name: 'Merge in progress' })).toBeVisible()
    expect(mergeGets).toBe(1)

    state = { active: null, last: { ...activeMerge, status: 'STOPPED' } }
    await act(async () => { await vi.advanceTimersByTimeAsync(THREAD_MERGE_POLL_MS + 50) })
    expect(screen.getByText('Experiment B → Main A · Stopped')).toBeVisible()
    const settledGets = mergeGets

    await act(async () => { await vi.advanceTimersByTimeAsync(THREAD_MERGE_POLL_MS * 5) })
    expect(mergeGets).toBe(settledGets)
  })
})
