import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import type { ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
import { testChatSpaceEnvironment } from '@/test-support/environment-test-fixtures'
import { chatSpaceKeys } from './queries'
import { SchedulesPanel } from './SchedulesPanel'

const id = (n: number) => `10000000-0000-4000-8000-${String(n).padStart(12, '0')}`
const spaceId = id(10), userId = id(11), agentId = id(12), environmentId = id(13)
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })

function renderPanel(tree: ChatSpaceTreeDTO, onOpenThread = vi.fn()) {
  const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const panel = (id = spaceId, collapsed = false) => <MemoryRouter initialEntries={[`/spaces/${spaceId}`]}>
    <QueryClientProvider client={query}><SchedulesPanel writable spaceId={id} userId={userId} tree={tree} collapsed={collapsed} drawerOpen={false} onOpenThread={onOpenThread} /></QueryClientProvider>
  </MemoryRouter>
  return { ...render(panel()), panel, query }
}

const emptyTree = { groups: [], sessions: [] }
const dailySchedule = {
  id: id(20), chatSpaceId: spaceId, title: 'Daily', message: 'Check', enabled: true,
  trigger: { type: 'REPEAT', frequency: 'DAILY', time: '09:00' }, timeZone: 'UTC',
  ownerUserId: userId, agentId, target: { type: 'NEW_SESSION', environmentId, workspaceMode: 'EXISTING', cwd: '/' }, version: '1',
}
const advance = (ms: number) => act(() => vi.advanceTimersByTimeAsync(ms))
const problem = (status: number, reason: string) => new Response(JSON.stringify({ title: 'Rejected', reason }), {
  status, headers: { 'Content-Type': 'application/problem+json' },
})
const keyOf = (init?: RequestInit) => new Headers(init?.headers).get('Idempotency-Key')

function stubScheduleRequests(postPath: string, schedules: unknown[], rejection?: () => Response) {
  const post = vi.fn<(init: RequestInit) => Response>()
    .mockImplementationOnce(() => { throw new TypeError('response lost') })
  if (rejection) post.mockImplementationOnce(rejection)
  post.mockImplementation(() => json({}))
  const schedulesPath = `/api/chat-spaces/${spaceId}/schedules`
  vi.stubGlobal('fetch', vi.fn<typeof fetch>(async (input, init) => {
    const { pathname } = new URL(String(input), 'http://localhost')
    if (pathname === postPath && init?.method === 'POST') return post(init)
    if (pathname === schedulesPath) return json(schedules)
    if (pathname === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
    if (pathname.endsWith('/workspace-capability')) return json({ available: true })
    if (pathname === `/api/chat-spaces/${spaceId}/environments` || pathname === `/api/chat-spaces/${spaceId}/agents`) return json([])
    if (pathname === '/api/platform/agents') return json([{ id: agentId, name: 'Assistant' }])
    throw new Error('Unexpected request: ' + pathname)
  }))
  return post
}

describe('SchedulesPanel', () => {
  beforeEach(() => { setLocale('en-US') })
  afterEach(() => { vi.useRealTimers(); vi.restoreAllMocks(); vi.unstubAllGlobals() })

  it.each([200, 503])('rechecks the earliest enabled schedule, throttling an unchanged or failed read (%s)', async status => {
    vi.useFakeTimers()
    const due = Date.now() + 10_000
    const earliest = { ...dailySchedule, title: 'Earliest', nextDueAt: due }
    const listing = vi.fn()
      .mockImplementationOnce(() => json([
        { ...dailySchedule, id: id(21), nextDueAt: due + 60_000 },
        { ...dailySchedule, id: id(22), enabled: false, nextDueAt: due - 8_000 },
        { ...dailySchedule, id: id(23), nextDueAt: 'invalid' },
        earliest,
      ]))
      .mockImplementationOnce(() => status === 200 ? json([earliest]) : json({}, status))
      .mockImplementation(() => json([{ ...earliest, nextDueAt: null }]))
    const history = vi.fn(() => json({ items: [] }))
    vi.stubGlobal('fetch', vi.fn(async input => {
      const path = new URL(String(input), 'http://localhost').pathname
      if (path.endsWith('/runs')) return history()
      return path.endsWith('/schedules') ? listing() : json([])
    }))
    renderPanel(emptyTree)
    await advance(1)
    const row = within(screen.getByText('Earliest').closest('article')!)
    fireEvent.click(row.getByRole('button', { name: 'History' }))
    fireEvent.click(row.getByRole('button', { name: 'Edit schedule' }))
    fireEvent.change(screen.getByRole('textbox', { name: 'Title' }), { target: { value: 'Unsaved title' } })
    await advance(10_248)
    expect(listing).toHaveBeenCalledTimes(1)
    await advance(2)
    expect(listing).toHaveBeenCalledTimes(2)
    await advance(4_998)
    expect(listing).toHaveBeenCalledTimes(2)
    await advance(3)
    expect(listing).toHaveBeenCalledTimes(3)
    expect(screen.queryByText(new Date(due).toLocaleString(), { exact: false })).not.toBeInTheDocument()
    expect(screen.getByRole('textbox', { name: 'Title' })).toHaveValue('Unsaved title')
    expect(screen.getByText('No runs')).toBeInTheDocument()
    expect(history).toHaveBeenCalledTimes(1)
    await advance(60_000)
    expect(listing).toHaveBeenCalledTimes(3)
  })

  it('waits through a long timer, pauses while hidden, and drops old timers on space switch or unmount', async () => {
    vi.useFakeTimers()
    const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible')
    const longDelay = 2 ** 31 - 1
    const firstList = vi.fn(() => json([{ ...dailySchedule, nextDueAt: due }]))
    const secondList = vi.fn(() => json([{ ...dailySchedule, nextDueAt: Date.now() + 8_000 }]))
    const due = Date.now() + longDelay + 1_000
    const otherSpace = id(30)
    vi.stubGlobal('fetch', vi.fn(async input => {
      const path = new URL(String(input), 'http://localhost').pathname
      if (path === `/api/chat-spaces/${spaceId}/schedules`) return firstList()
      if (path === `/api/chat-spaces/${otherSpace}/schedules`) return secondList()
      return json([])
    }))
    const { panel, rerender, unmount } = renderPanel(emptyTree)
    await advance(1)
    await advance(longDelay)
    expect(firstList).toHaveBeenCalledTimes(1)
    visibility.mockReturnValue('hidden')
    fireEvent(document, new Event('visibilitychange'))
    await advance(2_000)
    expect(firstList).toHaveBeenCalledTimes(1)
    rerender(panel(spaceId, true))
    visibility.mockReturnValue('visible')
    fireEvent(document, new Event('visibilitychange'))
    await advance(1_000)
    expect(firstList).toHaveBeenCalledTimes(1)
    rerender(panel())
    await advance(2)
    expect(firstList).toHaveBeenCalledTimes(2)
    rerender(panel(otherSpace))
    await advance(6_000)
    expect(firstList).toHaveBeenCalledTimes(2)
    expect(secondList).toHaveBeenCalledTimes(1)
    unmount()
    await advance(10_000)
    expect(secondList).toHaveBeenCalledTimes(1)
  })

  it('offers setup only for confirmed empty placement lists', async () => {
    let finish!: (response: Response) => void
    const agents = new Promise<Response>(resolve => { finish = resolve })
    vi.stubGlobal('fetch', vi.fn<typeof fetch>(async input => {
      const path = new URL(String(input), 'http://localhost').pathname
      if (path === '/api/platform/agents') return agents
      if (['agents', 'environments', 'schedules', 'members'].some(resource => path === `/api/chat-spaces/${spaceId}/${resource}`)) return json([])
      throw new Error('Unexpected read: ' + path)
    }))
    renderPanel({ groups: [], sessions: [] })
    fireEvent.click(screen.getByRole('button', { name: 'Create schedule' }))
    const dialog = within(await screen.findByRole('dialog', { name: 'Create schedule' }))

    expect(await dialog.findByRole('link', { name: 'Open environment settings' })).toHaveAttribute('href', '/settings/environments')
    expect(dialog.queryByRole('link', { name: 'Open Agent settings' })).toBeNull()
    finish(json({ title: 'Service unavailable' }, 503))
    expect(await dialog.findByRole('alert')).toHaveTextContent('Request failed')
    expect(dialog.queryByRole('link', { name: 'Open Agent settings' })).toBeNull()
    expect(dialog.getByRole('button', { name: 'Create schedule' })).toBeDisabled()
  })

  it('creates a daily schedule with the selected new-session target', async () => {
    const groupId = id(14)
    const fetchMock = vi.fn<typeof fetch>(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments/${environmentId}/directories`) return json({ path: '/project', parent: '/', roots: ['/'], directories: [], hasMore: false })
      if (url.pathname.endsWith('/workspace-capability')) return json({ available: true })
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules` && init?.method === 'POST') return json({})
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules`) return json([])
      if (url.pathname.endsWith('/workspace-capability')) return json({ available: true })
      if (url.pathname === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments`) return json([testChatSpaceEnvironment({ id: environmentId, name: 'Local', ownerId: userId })])
      if (url.pathname === `/api/chat-spaces/${spaceId}/agents`) return json([])
      if (url.pathname === '/api/platform/agents') return json([{ id: agentId, name: 'Assistant' }])
      return json({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)
    renderPanel({ groups: [{ id: groupId, name: 'Reports', position: 0 }], sessions: [] })

    fireEvent.click(screen.getByRole('button', { name: 'Create schedule' }))
    const dialog = await screen.findByRole('dialog', { name: 'Create schedule' })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Title' }), { target: { value: 'Morning check' } })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Message' }), { target: { value: 'Review updates' } })
    await waitFor(() => expect(screen.getByRole('button', { name: 'Agent' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Agent' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Assistant' }))
    await waitFor(() => expect(screen.getByRole('button', { name: 'Environment' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Environment' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Local (Yours)' }))
    fireEvent.click(within(dialog).getByRole('button', { name: 'Directory type' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Use existing directory' }))
    fireEvent.change(within(dialog).getByRole('combobox', { name: 'Working directory' }), { target: { value: '/project/' } })
    await screen.findByText('No subfolders')
    fireEvent.click(screen.getByRole('button', { name: 'Folder' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Reports' }))
    fireEvent.click(within(dialog).getByRole('button', { name: 'Create schedule' }))

    await waitFor(() => expect(fetchMock.mock.calls.some(([url, init]) => String(url).endsWith('/schedules') && init?.method === 'POST')).toBe(true))
    const call = fetchMock.mock.calls.find(([input, init]) => String(input).includes('/schedules') && init?.method === 'POST')
    expect(JSON.parse(String(call?.[1]?.body))).toMatchObject({
      title: 'Morning check', message: 'Review updates', agentId,
      trigger: { type: 'REPEAT', frequency: 'DAILY', time: '09:00' },
      target: { type: 'NEW_SESSION', environmentId, workspaceMode: 'EXISTING', cwd: '/project', groupId },
    })
    expect(new Headers(call?.[1]?.headers).get('Idempotency-Key')).toBeTruthy()
  })

  // A lost creation response freezes the original POST until success or a definitive rejection.
  it.each(['success', 'rejection'])('retries a frozen creation until %s', async outcome => {
    const rejected = outcome === 'rejection'
    const post = stubScheduleRequests(`/api/chat-spaces/${spaceId}/schedules`, [],
      rejected ? () => problem(409, 'IDEMPOTENCY_KEY_REUSED') : undefined)
    renderPanel({ ...emptyTree, sessions: [{ workspaceMode: 'EXISTING', id: id(14), position: 0, environmentId: id(90), cwd: '/work', createdByUserId: userId, title: 'Source', threads: [{ id: id(15), title: 'main', cwd: '/work' }] }] })

    fireEvent.click(screen.getByRole('button', { name: 'Create schedule' }))
    const dialog = within(screen.getByRole('dialog', { name: 'Create schedule' }))
    const title = dialog.getByRole('textbox', { name: 'Title' })
    fireEvent.change(title, { target: { value: 'Morning check' } })
    fireEvent.change(dialog.getByRole('textbox', { name: 'Message' }), { target: { value: 'Review updates' } })
    await waitFor(() => expect(dialog.getByRole('button', { name: 'Agent' })).toBeEnabled())
    fireEvent.click(dialog.getByRole('button', { name: 'Agent' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Assistant' }))
    fireEvent.click(dialog.getByRole('button', { name: 'Target' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Continue thread' }))
    fireEvent.click(dialog.getByRole('button', { name: 'Source thread' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Source / main' }))
    fireEvent.click(dialog.getByRole('button', { name: 'Create schedule' }))

    const retry = await dialog.findByRole('button', { name: 'Retry creation' })
    expect(dialog.getByRole('alert')).toHaveTextContent('No confirmation received. Retry the original request, or cancel.')
    expect(title).toBeDisabled()
    expect(dialog.getByRole('button', { name: 'Target' })).toBeDisabled()
    fireEvent.click(retry)
    await waitFor(() => expect(post).toHaveBeenCalledTimes(2))
    const [[first], [second]] = post.mock.calls
    expect(keyOf(first)).toBeTruthy()
    expect(keyOf(second)).toBe(keyOf(first))
    expect(second.body).toBe(first.body)

    if (rejected) {
      const create = await dialog.findByRole('button', { name: 'Create schedule' })
      await waitFor(() => expect(create).toBeEnabled())
      expect(dialog.getByRole('alert')).toHaveTextContent('Schedule conflict')
      expect(title).toBeEnabled()
      fireEvent.change(title, { target: { value: 'Updated title' } })
      fireEvent.click(create)
      await waitFor(() => expect(post).toHaveBeenCalledTimes(3))
      const [third] = post.mock.calls[2]
      expect(keyOf(third)).toBeTruthy()
      expect(keyOf(third)).not.toBe(keyOf(first))
      expect(JSON.parse(String(third.body))).toMatchObject({ title: 'Updated title' })
    }
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  })

  // Manual run retries are scoped to the affected schedule and release the key on a known outcome.
  it.each(['success', 'rejection'])('retries a manual run until %s', async outcome => {
    const other = { ...dailySchedule, id: id(21), title: 'Other schedule' }
    const post = stubScheduleRequests(`/api/chat-spaces/${spaceId}/schedules/${dailySchedule.id}/runs`, [dailySchedule, other],
      outcome === 'rejection' ? () => problem(403, 'SCHEDULE_OWNER_REQUIRED') : undefined)
    const { panel, rerender } = renderPanel(emptyTree)

    const findRow = async () => within((await screen.findByText(dailySchedule.title)).closest('article')!)
    const row = await findRow()
    fireEvent.click(row.getByRole('button', { name: 'Run now' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('Network error')

    // Leaving and reopening the sidebar tab remounts the panel in the same space.
    rerender(null)
    rerender(panel())
    const reopenedRow = await findRow()
    const otherRow = within(screen.getByText(other.title).closest('article')!)
    expect(otherRow.getByRole('button', { name: 'Run now' })).toBeEnabled()
    fireEvent.click(reopenedRow.getByRole('button', { name: 'Retry run' }))

    const run = await reopenedRow.findByRole('button', { name: 'Run now' })
    await waitFor(() => expect(run).toBeEnabled())
    fireEvent.click(run)
    await waitFor(() => expect(post).toHaveBeenCalledTimes(3))
    const [[first], [second], [third]] = post.mock.calls
    expect(keyOf(first)).toBeTruthy()
    expect(keyOf(second)).toBe(keyOf(first))
    expect(keyOf(third)).toBeTruthy()
    expect(keyOf(third)).not.toBe(keyOf(first))
  })

  const threadTree: ChatSpaceTreeDTO = {
    groups: [],
    sessions: [{ workspaceMode: 'EXISTING', id: id(14), position: 0, environmentId: id(90), cwd: '/work', createdByUserId: userId, title: 'Source', threads: [{ id: id(15), title: 'main', cwd: '/work' }] }],
  }

  function stubCreate(rejection?: Response) {
    const bodies: string[] = []
    vi.stubGlobal('fetch', vi.fn<typeof fetch>(async (input, init) => {
      const path = new URL(String(input), 'http://localhost').pathname
      if (path === `/api/chat-spaces/${spaceId}/schedules` && init?.method === 'POST') {
        bodies.push(String(init.body))
        return rejection ?? json({ ...dailySchedule, id: id(21) })
      }
      if (path === `/api/chat-spaces/${spaceId}/schedules`) return json([])
      if (path === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
      if (path === `/api/chat-spaces/${spaceId}/environments` || path === `/api/chat-spaces/${spaceId}/agents`) return json([])
      if (path === '/api/platform/agents') return json([{ id: agentId, name: 'Assistant' }])
      throw new Error('Unexpected request: ' + path)
    }))
    return bodies
  }

  async function openValidCreateForm() {
    renderPanel(threadTree)
    fireEvent.click(screen.getByRole('button', { name: 'Create schedule' }))
    const dialog = within(await screen.findByRole('dialog', { name: 'Create schedule' }))
    const titleInput = dialog.getByRole('textbox', { name: 'Title' })
    fireEvent.change(titleInput, { target: { value: 'Morning check' } })
    fireEvent.change(dialog.getByRole('textbox', { name: 'Message' }), { target: { value: 'Review updates' } })
    await waitFor(() => expect(dialog.getByRole('button', { name: 'Agent' })).toBeEnabled())
    fireEvent.click(dialog.getByRole('button', { name: 'Agent' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Assistant' }))
    fireEvent.click(dialog.getByRole('button', { name: 'Target' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Continue thread' }))
    fireEvent.click(dialog.getByRole('button', { name: 'Source thread' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Source / main' }))
    return { dialog, titleInput }
  }

  // 标题与服务端一致限制 256 字符且不含 ISO 控制字符，CRON 必须恰好五段。
  it('limits title to 256 characters without control characters and requires five cron fields', async () => {
    const bodies = stubCreate()
    const { dialog, titleInput } = await openValidCreateForm()
    expect(titleInput).toHaveAttribute('maxlength', '256')

    for (const badTitle of ['a'.repeat(257), 'Morning\u0007check', 'Morning\tcheck']) {
      fireEvent.change(titleInput, { target: { value: badTitle } })
      fireEvent.click(dialog.getByRole('button', { name: 'Create schedule' }))
      expect(await dialog.findByRole('alert')).toHaveTextContent('Title must be 1–256 characters without control characters')
    }
    expect(bodies).toHaveLength(0)

    fireEvent.change(titleInput, { target: { value: 'Morning check' } })
    fireEvent.click(dialog.getByRole('button', { name: 'Frequency' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Cron' }))
    const cronInput = dialog.getByRole('textbox', { name: '5-field cron' })
    for (const badCron of ['*/5 * * *', '0 */5 * * * *', '*/5 * *', '']) {
      fireEvent.change(cronInput, { target: { value: badCron } })
      fireEvent.click(dialog.getByRole('button', { name: 'Create schedule' }))
      expect(await dialog.findByRole('alert')).toHaveTextContent('Enter a five-field cron expression')
    }
    expect(bodies).toHaveLength(0)

    fireEvent.change(cronInput, { target: { value: '*/5 * * * *' } })
    fireEvent.click(dialog.getByRole('button', { name: 'Create schedule' }))
    await waitFor(() => expect(bodies).toHaveLength(1))
    expect(JSON.parse(bodies[0]!)).toMatchObject({ title: 'Morning check', trigger: { frequency: 'CRON', cron: '*/5 * * * *' } })
  })

  // 服务端拒绝字段内容（reason INVALID_SCHEDULE）时显示明确校验提示而非通用请求失败。
  it('explains INVALID_SCHEDULE server rejections with a localized schedule message', async () => {
    const bodies = stubCreate(new Response(JSON.stringify({ title: 'Invalid resource request.', reason: 'INVALID_SCHEDULE' }), {
      status: 400, headers: { 'Content-Type': 'application/problem+json' },
    }))
    const { dialog } = await openValidCreateForm()
    fireEvent.click(dialog.getByRole('button', { name: 'Frequency' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Cron' }))
    fireEvent.change(dialog.getByRole('textbox', { name: '5-field cron' }), { target: { value: '99 * * * *' } })
    fireEvent.click(dialog.getByRole('button', { name: 'Create schedule' }))

    await waitFor(() => expect(bodies).toHaveLength(1))
    const alert = await dialog.findByRole('alert')
    expect(alert).toHaveTextContent('Invalid schedule settings. Check the cron fields (minute hour day month weekday) and time zone.')
    expect(alert).not.toHaveTextContent('Request failed')
    // 400 INVALID_SCHEDULE 是确定的创建拒绝，不冻结重试。
    expect(dialog.getByRole('button', { name: 'Create schedule' })).toBeEnabled()
  })

  it('creates a one-time schedule with its local date and time', async () => {
    const fetchMock = vi.fn<typeof fetch>(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments/${environmentId}/directories`) return json({ path: '/project', parent: '/', roots: ['/'], directories: [], hasMore: false })
      if (url.pathname.endsWith('/workspace-capability')) return json({ available: true })
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules` && init?.method === 'POST') return json({})
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules`) return json([])
      if (url.pathname.endsWith('/workspace-capability')) return json({ available: true })
      if (url.pathname === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments`) return json([testChatSpaceEnvironment({ id: environmentId, name: 'Local', ownerId: userId })])
      if (url.pathname === `/api/chat-spaces/${spaceId}/agents`) return json([])
      if (url.pathname === '/api/platform/agents') return json([{ id: agentId, name: 'Assistant' }])
      return json({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)
    renderPanel({ groups: [], sessions: [] })

    fireEvent.click(screen.getByRole('button', { name: 'Create schedule' }))
    const dialog = await screen.findByRole('dialog', { name: 'Create schedule' })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Title' }), { target: { value: 'One time' } })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Message' }), { target: { value: 'Check once' } })
    await waitFor(() => expect(screen.getByRole('button', { name: 'Agent' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Agent' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Assistant' }))
    await waitFor(() => expect(screen.getByRole('button', { name: 'Environment' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Environment' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Local (Yours)' }))
    fireEvent.click(within(dialog).getByRole('button', { name: 'Directory type' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Use existing directory' }))
    fireEvent.change(within(dialog).getByRole('combobox', { name: 'Working directory' }), { target: { value: '/project/' } })
    await screen.findByText('No subfolders')
    fireEvent.click(screen.getByRole('button', { name: 'Trigger' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Once' }))
    fireEvent.change(screen.getByLabelText('Date'), { target: { value: '2026-12-25' } })
    fireEvent.change(screen.getByLabelText('Time'), { target: { value: '17:45' } })
    fireEvent.change(screen.getByLabelText('Catch-up window (minutes)'), { target: { value: '45' } })
    fireEvent.click(within(dialog).getByRole('button', { name: 'Create schedule' }))

    await waitFor(() => expect(fetchMock.mock.calls.some(([url, init]) => String(url).endsWith('/schedules') && init?.method === 'POST')).toBe(true))
    const call = fetchMock.mock.calls.find(([input, init]) => String(input).includes('/schedules') && init?.method === 'POST')
    expect(JSON.parse(String(call?.[1]?.body))).toMatchObject({
      trigger: { type: 'ONCE', localDate: '2026-12-25', time: '17:45', catchUpMinutes: 45 },
      timeZone: expect.any(String),
    })
  })

  it('offers all repeat schedules with only the fields each timing variant needs', async () => {
    const fetchMock = vi.fn<typeof fetch>(async (input: RequestInfo | URL) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules`) return json([])
      if (url.pathname.endsWith('/workspace-capability')) return json({ available: true })
      if (url.pathname === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments` || url.pathname === `/api/chat-spaces/${spaceId}/agents`) return json([])
      if (url.pathname === '/api/platform/agents') return json([])
      return json({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)
    renderPanel({ groups: [], sessions: [{ workspaceMode: 'EXISTING', id: id(14), position: 0, environmentId: id(90), cwd: '/work', createdByUserId: userId, title: 'Source', threads: [{ id: id(15), title: 'main', cwd: '/work' }] }] })

    fireEvent.click(screen.getByRole('button', { name: 'Create schedule' }))
    const dialog = await screen.findByRole('dialog', { name: 'Create schedule' })
    expect(await within(dialog).findByRole('link', { name: 'Open Agent settings' })).toHaveAttribute('href', '/settings/agents')
    fireEvent.change(within(dialog).getByLabelText('Catch-up window (minutes)'), { target: { value: '180' } })
    const chooseFrequency = async (frequency: string, option: string) => {
      fireEvent.click(screen.getByRole('button', { name: 'Frequency' }))
      fireEvent.click(await screen.findByRole('option', { name: option }))
      expect(screen.getByRole('button', { name: 'Frequency' })).toHaveAttribute('data-value', frequency)
      expect(screen.getByLabelText('Catch-up window (minutes)')).toHaveValue(180)
    }

    await chooseFrequency('WEEKDAYS', 'Weekdays')
    expect(screen.getByLabelText('Time')).toBeInTheDocument()
    expect(screen.queryByLabelText('Weekday')).not.toBeInTheDocument()
    await chooseFrequency('WEEKLY', 'Weekly')
    fireEvent.click(screen.getByRole('button', { name: 'Weekday' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Sunday' }))
    expect(screen.getByRole('button', { name: 'Weekday' })).toHaveAttribute('data-value', 'SUNDAY')
    await chooseFrequency('HOURLY', 'Hourly')
    expect(screen.getByLabelText('Minute (0–59)')).toHaveValue(0)
    expect(screen.queryByLabelText('Time')).not.toBeInTheDocument()
    await chooseFrequency('CRON', 'Cron')
    expect(screen.getByLabelText('5-field cron')).toHaveValue('0 * * * *')
    expect(screen.queryByLabelText('Minute (0–59)')).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Target' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Continue thread' }))
    fireEvent.click(screen.getByRole('button', { name: 'Source thread' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Source / main' }))
    expect(screen.getByRole('button', { name: 'Source thread' })).toHaveAttribute('data-value', id(15))
    fireEvent.click(screen.getByRole('button', { name: 'Target' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Branch thread' }))
    fireEvent.click(screen.getByRole('button', { name: 'Source thread' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Source / main' }))
    expect(screen.getByRole('button', { name: 'Source thread' })).toHaveAttribute('data-value', id(15))
  })

  it.each([
    ['schedules', 404, 'Daily', false],
    ['schedules', 503, 'Daily', true],
    ['runs', 404, 'Skipped', false],
    ['runs', 503, 'Skipped', true],
  ] as const)('after rereading %s fails with %s, keeps loaded rows only when the failure is temporary', async (list, status, row, kept) => {
    let failing = false
    vi.stubGlobal('fetch', vi.fn<typeof fetch>(async input => {
      const { pathname } = new URL(String(input), 'http://localhost')
      if (failing && pathname.endsWith(`/${list}`)) return json({}, status)
      if (pathname.endsWith('/schedules')) return json([dailySchedule])
      if (pathname.endsWith('/runs')) {
        return json({ items: [{ id: id(21), scheduledAt: 1700000000000, actorUserId: userId, result: 'SKIPPED', reason: 'BUSY' }] })
      }
      return json([])
    }))
    const { query } = renderPanel(emptyTree)
    fireEvent.click(await screen.findByRole('button', { name: 'History' }))
    await screen.findByText('Skipped')

    failing = true
    await act(() => query.invalidateQueries({ queryKey: chatSpaceKeys.schedules(spaceId) }))
    expect(await screen.findByRole('alert')).toHaveTextContent('Request failed')
    expect(screen.queryAllByText(row)).toHaveLength(kept ? 1 : 0)

    failing = false
    if (list === 'schedules') {
      fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
    } else {
      await act(() => query.invalidateQueries({ queryKey: chatSpaceKeys.schedules(spaceId) }))
    }
    await waitFor(() => expect(screen.queryByRole('alert')).not.toBeInTheDocument())
    expect(screen.getByText('Daily')).toBeVisible()
  })

  it('explains runs without internal codes, opens their session and loads older pages', async () => {
    const schedule = dailySchedule
    const fetchMock = vi.fn<typeof fetch>(async (input: RequestInfo | URL) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules/${schedule.id}/runs`) {
        const before = url.searchParams.get('before')
        return json(before ? { items: [{ id: id(22), scheduledAt: 1700000000000, actorUserId: userId, result: 'SKIPPED', reason: 'BUSY' }], olderCursor: null } : {
          items: [{ id: id(21), scheduledAt: 1700000000000, startedAt: 1700000001000, actorUserId: userId, result: 'SUBMITTED', reason: null, outputThreadId: id(23) }], olderCursor: 'older-cursor',
        })
      }
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules`) return json([schedule])
      if (url.pathname === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
      return json({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)
    const onOpenThread = vi.fn()
    renderPanel({ groups: [], sessions: [] }, onOpenThread)

    const history = await screen.findByRole('button', { name: 'History' })
    fireEvent.click(history)
    await screen.findByText('Submitted')
    fireEvent.click(screen.getByRole('button', { name: 'Open session' }))
    expect(onOpenThread).toHaveBeenCalledWith(id(23))
    fireEvent.click(screen.getByRole('button', { name: 'Older' }))
    const skipped = await screen.findByText('Skipped')
    expect(skipped.parentElement).toHaveTextContent(/the session was still running$/)
    for (const internal of [userId, id(21), id(22), id(23), 'BUSY', 'SKIPPED']) {
      expect(screen.getByLabelText('Run records')).not.toHaveTextContent(internal)
    }
    await waitFor(() => expect(fetchMock.mock.calls.some(([input]) => new URL(String(input), 'http://localhost').searchParams.get('before') === 'older-cursor')).toBe(true))
  })

  it.each([
    [403, undefined, 'You do not have permission to perform this action.'],
    [404, undefined, 'The resource does not exist or has been deleted.'],
    [409, undefined, 'Schedule conflict. Review the list and try again.'],
    [409, 'version_conflict', 'This schedule changed. Review the latest version and try again.'],
    [500, undefined, 'The service is temporarily unavailable. Please try again later.'],
    [503, 'transport', 'Network error. Please try again later.'],
  ] as const)('shows the classified mutation error for %s %s', async (status, code, expected) => {
    const schedule = {
      id: id(30), chatSpaceId: spaceId, title: 'Morning', message: 'Check', enabled: true,
      trigger: { type: 'REPEAT', frequency: 'DAILY', time: '09:00' }, timeZone: 'UTC',
      ownerUserId: userId, agentId, target: { type: 'NEW_SESSION', environmentId, workspaceMode: 'EXISTING', cwd: '/' }, version: '1',
    }
    let scheduleReads = 0
    const fetchMock = vi.fn<typeof fetch>(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules/${schedule.id}` && init?.method === 'PATCH') {
        if (code === 'transport') throw new TypeError('offline')
        return new Response(JSON.stringify({ title: 'Conflict', code }), { status, headers: { 'Content-Type': 'application/problem+json' } })
      }
      if (url.pathname.endsWith('/workspace-capability')) return json({ available: true })
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules`) { scheduleReads += 1; return json([schedule]) }
      if (url.pathname === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments`) return json([])
      if (url.pathname === `/api/chat-spaces/${spaceId}/agents` || url.pathname === '/api/platform/agents') return json([])
      return json({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)
    renderPanel({ groups: [], sessions: [] })

    const pause = await screen.findByRole('button', { name: 'Pause' })
    fireEvent.click(pause)
    expect(await screen.findByText(expected)).toBeInTheDocument()
    if (status === 409) await waitFor(() => expect(scheduleReads).toBeGreaterThan(1))
  })

  it.each([false, true])('refreshes schedules after a stale edit conflict without discarding the draft (earlier GET pending: %s)', async earlierRead => {
    const schedule = {
      id: id(31), chatSpaceId: spaceId, title: 'Morning', message: 'Check', enabled: true,
      trigger: { type: 'REPEAT', frequency: 'DAILY', time: '09:00', catchUpMinutes: 10 }, timeZone: 'UTC',
      ownerUserId: userId, agentId, target: { type: 'NEW_SESSION', environmentId, workspaceMode: 'EXISTING', cwd: '/' }, version: '2',
    }
    const reads: number[] = []
    let earlierSignal: AbortSignal | null | undefined
    let respondConflict!: () => void
    const conflict = new Promise<void>(resolve => { respondConflict = resolve })
    let releaseEarlier!: () => void
    const earlier = new Promise<void>(resolve => { releaseEarlier = resolve })
    const patches: unknown[] = []
    let finish!: () => void
    const pending = new Promise<void>(resolve => { finish = resolve })
    const fetchMock = vi.fn<typeof fetch>(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules/${schedule.id}` && init?.method === 'PATCH') {
        patches.push(JSON.parse(String(init.body)))
        if (patches.length > 1) {
          await pending
          schedule.version = '4'
          schedule.title = 'Reviewed'
          return json(schedule)
        }
        await conflict
        schedule.version = '3'
        schedule.title = 'Updated elsewhere'
        return new Response(JSON.stringify({ title: 'Conflict', code: 'version_conflict' }), { status: 409, headers: { 'Content-Type': 'application/problem+json' } })
      }
      if (url.pathname.endsWith('/workspace-capability')) return json({ available: true })
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules`) {
        reads.push(patches.length)
        const snapshot = json([schedule])
        if (earlierRead && reads.length === 2) {
          earlierSignal = init?.signal
          await earlier
        }
        return snapshot
      }
      if (url.pathname === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments`) return json([testChatSpaceEnvironment({ id: environmentId, name: 'Local', ownerId: userId })])
      if (url.pathname === `/api/chat-spaces/${spaceId}/agents`) return json([])
      if (url.pathname === '/api/platform/agents') return json([{ id: agentId, name: 'Assistant' }])
      return json({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)
    const { query } = renderPanel({ groups: [], sessions: [] })

    fireEvent.click(await screen.findByRole('button', { name: 'Edit schedule' }))
    const title = screen.getByRole('textbox', { name: 'Title' })
    fireEvent.change(title, { target: { value: 'My unsaved edit' } })
    await waitFor(() => expect(screen.getByRole('button', { name: 'Save' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Environment' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Local (Yours)' }))
    expect(screen.getByRole('combobox', { name: 'Working directory' })).toHaveValue('/')
    const key = chatSpaceKeys.schedules(spaceId)
    if (earlierRead) {
      // Model A's metadata invalidation without waiting for its list response.
      act(() => { void query.invalidateQueries({ queryKey: chatSpaceKeys.space(spaceId) }) })
      expect(reads).toEqual([0, 0])
      expect(query.getQueryState(key)?.fetchStatus).toBe('fetching')
    }
    fireEvent.click(screen.getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(patches).toHaveLength(1))
    expect(reads).toEqual(earlierRead ? [0, 0] : [0])
    if (earlierRead) expect(earlierSignal?.aborted).toBe(false)
    await act(async () => respondConflict())

    expect(await screen.findByRole('alert')).toHaveTextContent('Your edits are still here.')
    expect(screen.getAllByRole('alert')).toHaveLength(1)
    expect(screen.getByRole('textbox', { name: 'Title' })).toHaveValue('My unsaved edit')
    await waitFor(() => expect(title).toBeEnabled())
    expect(reads).toEqual(earlierRead ? [0, 0, 1] : [0, 1])
    expect(query.getQueryData(key)).toEqual([schedule])
    if (earlierRead) {
      expect(earlierSignal?.aborted).toBe(true)
      await act(async () => releaseEarlier())
      expect(query.getQueryData(key)).toEqual([schedule])
      expect(title).toHaveValue('My unsaved edit')
    }
    fireEvent.click(screen.getByRole('button', { name: 'Cancel' }))
    await screen.findByText('Updated elsewhere')
    fireEvent.click(screen.getByRole('button', { name: 'Edit schedule' }))
    const reopened = screen.getByRole('textbox', { name: 'Title' })
    expect(reopened).toHaveValue('Updated elsewhere')
    fireEvent.change(reopened, { target: { value: 'Reviewed' } })
    await waitFor(() => expect(screen.getByRole('button', { name: 'Save' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(patches).toEqual([
      expect.objectContaining({ expectedVersion: '2', title: 'My unsaved edit' }),
      expect.objectContaining({ expectedVersion: '3', title: 'Reviewed' }),
    ]))
    expect(reopened).toBeDisabled()
    expect(screen.getByRole('textbox', { name: 'Message' })).toBeDisabled()
    expect(screen.getByRole('spinbutton')).toBeDisabled()
    await act(async () => finish())
    await waitFor(() => expect(reopened).not.toBeInTheDocument())
    expect(await screen.findByText('Reviewed')).toBeVisible()
  })

  it('sends workspaceMode without cwd for managed NEW_SESSION schedules', async () => {
    const bodies: unknown[] = []
    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname.endsWith('/workspace-capability')) return json({ available: true })
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules` && init?.method === 'POST') {
        bodies.push(JSON.parse(String(init.body)))
        return json({})
      }
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules`) return json([])
      if (url.pathname === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments`) return json([testChatSpaceEnvironment({ id: environmentId, name: 'Local', ownerId: userId })])
      if (url.pathname === `/api/chat-spaces/${spaceId}/agents`) return json([])
      if (url.pathname === '/api/platform/agents') return json([{ id: agentId, name: 'Assistant' }])
      return json({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)
    const { query } = renderPanel({ groups: [], sessions: [] })

    fireEvent.click(screen.getByRole('button', { name: 'Create schedule' }))
    const dialog = await screen.findByRole('dialog', { name: 'Create schedule' })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Title' }), { target: { value: 'Managed run' } })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Message' }), { target: { value: 'Run in managed workspace' } })
    await waitFor(() => expect(screen.getByRole('button', { name: 'Agent' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Agent' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Assistant' }))
    await waitFor(() => expect(screen.getByRole('button', { name: 'Environment' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Environment' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Local (Yours)' }))
    await waitFor(() => expect(screen.getByRole('button', { name: 'Directory type' })).toHaveAttribute('data-value', 'MANAGED'))
    await waitFor(() => expect(query.getQueryData(chatSpaceKeys.workspaceCapability(spaceId, environmentId))).toEqual({ available: true }))
    expect(within(dialog).queryByRole('combobox', { name: 'Working directory' })).not.toBeInTheDocument()
    fireEvent.click(within(dialog).getByRole('button', { name: 'Create schedule' }))

    await waitFor(() => expect(bodies).toHaveLength(1))
    expect((bodies[0] as { target: unknown }).target).toEqual({
      type: 'NEW_SESSION', environmentId, workspaceMode: 'MANAGED',
    })
  })

  it.each(['CONTINUE', 'BRANCH'] as const)('never sends directory mode or cwd for %s schedule targets', async type => {
    const branchId = id(15)
    const schedule = {
      ...dailySchedule, title: 'Continue run',
      target: { type, threadId: branchId, workspaceMode: 'EXISTING', cwd: '/stale-path' },
    }
    const patches: { target?: unknown }[] = []
    vi.stubGlobal('fetch', vi.fn<typeof fetch>(async (input, init) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules/${schedule.id}` && init?.method === 'PATCH') {
        const body = JSON.parse(String(init.body)) as { target: unknown }
        patches.push(body)
        return json({ ...schedule, ...body })
      }
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules`) return json([schedule])
      if (url.pathname === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments` || url.pathname === `/api/chat-spaces/${spaceId}/agents`) return json([])
      if (url.pathname === '/api/platform/agents') return json([{ id: agentId, name: 'Assistant' }])
      return json({}, 404)
    }))
    renderPanel({ ...emptyTree, sessions: [{ workspaceMode: 'EXISTING', id: id(14), position: 0, environmentId: id(90), cwd: '/work', createdByUserId: userId, title: 'Source', threads: [{ id: branchId, title: 'main', cwd: '/work' }] }] })

    fireEvent.click(await screen.findByRole('button', { name: 'Edit schedule' }))
    const save = await screen.findByRole('button', { name: 'Save' })
    await waitFor(() => expect(save).toBeEnabled())
    fireEvent.click(save)
    await waitFor(() => expect(patches).toHaveLength(1))
    expect(patches[0]?.target).toEqual({ type, threadId: branchId })
  })

  it('does not assume MANAGED or overwrite the old cwd when editing a NEW_SESSION target without workspaceMode', async () => {
    const schedule = {
      ...dailySchedule,
      target: { type: 'NEW_SESSION', environmentId, cwd: '/existing-kept' },
    }
    const patches: Array<{ target?: unknown }> = []
    vi.stubGlobal('fetch', vi.fn<typeof fetch>(async (input, init) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname.endsWith('/workspace-capability')) return json({ available: true })
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules/${schedule.id}` && init?.method === 'PATCH') {
        const body = JSON.parse(String(init.body)) as { target: unknown }
        patches.push(body)
        return json({ ...schedule, ...body })
      }
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules`) return json([schedule])
      if (url.pathname === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments`) return json([testChatSpaceEnvironment({ id: environmentId, name: 'Local', ownerId: userId })])
      if (url.pathname === `/api/chat-spaces/${spaceId}/agents`) return json([])
      if (url.pathname === '/api/platform/agents') return json([{ id: agentId, name: 'Assistant' }])
      return json({}, 404)
    }))
    renderPanel(emptyTree)

    fireEvent.click(await screen.findByRole('button', { name: 'Edit schedule' }))
    await waitFor(() => expect(screen.getByRole('button', { name: 'Save' })).toBeEnabled())
    const modeButton = screen.getByRole('button', { name: 'Directory type' })
    expect(modeButton).toHaveAttribute('data-value', '')
    expect(modeButton).toHaveTextContent('Choose directory type')
    expect(screen.queryByRole('combobox', { name: 'Working directory' })).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(await screen.findByRole('alert')).toBeInTheDocument()
    expect(patches).toHaveLength(0)

    fireEvent.click(modeButton)
    fireEvent.click(await screen.findByRole('option', { name: 'Use existing directory' }))
    expect(screen.getByRole('combobox', { name: 'Working directory' })).toHaveValue('/existing-kept')
    fireEvent.click(screen.getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(patches).toHaveLength(1))
    expect(patches[0]?.target).toEqual({
      type: 'NEW_SESSION', environmentId, workspaceMode: 'EXISTING', cwd: '/existing-kept',
    })
  })
})
