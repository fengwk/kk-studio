import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import type { ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
import { SchedulesPanel } from './SchedulesPanel'

const id = (n: number) => `10000000-0000-4000-8000-${String(n).padStart(12, '0')}`
const spaceId = id(10), userId = id(11), agentId = id(12), environmentId = id(13)
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })

function renderPanel(tree: ChatSpaceTreeDTO) {
  const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  return render(<MemoryRouter initialEntries={[`/spaces/${spaceId}`]}>
    <QueryClientProvider client={query}><SchedulesPanel spaceId={spaceId} userId={userId} tree={tree} /></QueryClientProvider>
  </MemoryRouter>)
}

describe('SchedulesPanel', () => {
  beforeEach(() => { setLocale('en-US') })
  afterEach(() => { vi.unstubAllGlobals() })

  it('offers setup only for confirmed empty placement lists', async () => {
    let finish!: (response: Response) => void
    const agents = new Promise<Response>(resolve => { finish = resolve })
    vi.stubGlobal('fetch', vi.fn<typeof fetch>(async input => {
      const path = new URL(String(input), 'http://localhost').pathname
      if (path === '/api/platform/agents') return agents
      if (['agents', 'environments', 'schedules', 'members'].some(resource => path === `/api/chat-spaces/${spaceId}/${resource}`)) return json([])
      throw new Error('Unexpected read: ' + path)
    }))
    renderPanel({ treeVersion: '0', groups: [], items: [] })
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
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules` && init?.method === 'POST') return json({})
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules`) return json([])
      if (url.pathname === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments`) return json([{ id: environmentId, name: 'Local', ownerId: userId, sharedInSpace: false, status: 'READY', ready: true, statusExpiresAt: null }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/agents`) return json([])
      if (url.pathname === '/api/platform/agents') return json([{ id: agentId, name: 'Assistant', archived: false }])
      return json({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)
    renderPanel({ treeVersion: '0', groups: [{ id: groupId, name: 'Reports', position: 0 }], items: [] })

    fireEvent.click(screen.getByRole('button', { name: 'Create schedule' }))
    const dialog = await screen.findByRole('dialog', { name: 'Create schedule' })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Title' }), { target: { value: 'Morning check' } })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Message' }), { target: { value: 'Review updates' } })
    await waitFor(() => expect(screen.getByRole('button', { name: 'Agent' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Agent' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Assistant (Yours)' }))
    await waitFor(() => expect(screen.getByRole('button', { name: 'Environment' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Environment' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Local (Yours)' }))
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
      target: { type: 'NEW_SESSION', environmentId, cwd: '/project', groupId },
    })
    expect(new Headers(call?.[1]?.headers).get('Idempotency-Key')).toBeTruthy()
  })

  it('creates a one-time schedule with its local date and time', async () => {
    const fetchMock = vi.fn<typeof fetch>(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments/${environmentId}/directories`) return json({ path: '/project', parent: '/', roots: ['/'], directories: [], hasMore: false })
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules` && init?.method === 'POST') return json({})
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules`) return json([])
      if (url.pathname === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments`) return json([{ id: environmentId, name: 'Local', ownerId: userId, sharedInSpace: false, status: 'READY', ready: true, statusExpiresAt: null }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/agents`) return json([])
      if (url.pathname === '/api/platform/agents') return json([{ id: agentId, name: 'Assistant', archived: false }])
      return json({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)
    renderPanel({ treeVersion: '0', groups: [], items: [] })

    fireEvent.click(screen.getByRole('button', { name: 'Create schedule' }))
    const dialog = await screen.findByRole('dialog', { name: 'Create schedule' })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Title' }), { target: { value: 'One time' } })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Message' }), { target: { value: 'Check once' } })
    await waitFor(() => expect(screen.getByRole('button', { name: 'Agent' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Agent' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Assistant (Yours)' }))
    await waitFor(() => expect(screen.getByRole('button', { name: 'Environment' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Environment' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Local (Yours)' }))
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
      if (url.pathname === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments` || url.pathname === `/api/chat-spaces/${spaceId}/agents`) return json([])
      if (url.pathname === '/api/platform/agents') return json([])
      return json({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)
    renderPanel({ treeVersion: '0', groups: [], items: [{ id: id(14), position: 0, kind: 'SESSION', createdByUserId: userId, sessionTitle: 'Source', branches: [{ id: id(15), title: 'main' }] }] })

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
    fireEvent.click(screen.getByRole('button', { name: 'Source branch' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Source / main' }))
    expect(screen.getByRole('button', { name: 'Source branch' })).toHaveAttribute('data-value', id(15))
    fireEvent.click(screen.getByRole('button', { name: 'Target' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Branch thread' }))
    fireEvent.click(screen.getByRole('button', { name: 'Source branch' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Source / main' }))
    expect(screen.getByRole('button', { name: 'Source branch' })).toHaveAttribute('data-value', id(15))
  })

  it('displays complete run records and loads older pages', async () => {
    const schedule = {
      id: id(20), chatSpaceId: spaceId, title: 'Daily', message: 'Check', enabled: true,
      trigger: { type: 'REPEAT', frequency: 'DAILY', time: '09:00' }, timeZone: 'UTC',
      ownerUserId: userId, agentId, target: { type: 'NEW_SESSION', environmentId, cwd: '/' }, version: '1',
    }
    const fetchMock = vi.fn<typeof fetch>(async (input: RequestInfo | URL) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules/${schedule.id}/runs`) {
        const before = url.searchParams.get('before')
        return json(before ? { items: [{ id: id(22), scheduledAt: 1700000000000, timeZone: 'UTC', actorUserId: userId, result: 'SKIPPED', reason: 'BUSY' }], olderCursor: null } : {
          items: [{ id: id(21), scheduledAt: 1700000000000, startedAt: 1700000001000, timeZone: 'UTC', actorUserId: userId, result: 'SUBMITTED', reason: null, outputThreadId: id(23) }], olderCursor: 'older-cursor',
        })
      }
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules`) return json([schedule])
      if (url.pathname === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
      return json({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)
    renderPanel({ treeVersion: '0', groups: [], items: [] })

    const history = await screen.findByRole('button', { name: 'History' })
    fireEvent.click(history)
    const submitted = await screen.findByText('SUBMITTED')
    expect(submitted.parentElement?.textContent).toContain(userId)
    expect(submitted.parentElement?.textContent).toContain(id(21))
    expect(submitted.parentElement?.textContent).toContain(id(23))
    fireEvent.click(screen.getByRole('button', { name: 'Older' }))
    const skipped = await screen.findByText('SKIPPED')
    expect(skipped.parentElement?.textContent).toContain(userId)
    expect(skipped.parentElement?.textContent).toContain('BUSY')
    await waitFor(() => expect(fetchMock.mock.calls.some(([input]) => new URL(String(input), 'http://localhost').searchParams.get('before') === 'older-cursor')).toBe(true))
  })

  it.each([
    [403, undefined, 'You do not have permission to perform this action.'],
    [404, undefined, 'The resource does not exist or has been deleted.'],
    [409, undefined, 'Schedule conflict. Review the list and try again.'],
    [409, 'STALE_VERSION', 'This schedule changed. Review the latest version and try again.'],
    [500, undefined, 'The service is temporarily unavailable. Please try again later.'],
    [503, 'transport', 'Network error. Please try again later.'],
  ] as const)('shows the classified mutation error for %s %s', async (status, reason, expected) => {
    const schedule = {
      id: id(30), chatSpaceId: spaceId, title: 'Morning', message: 'Check', enabled: true,
      trigger: { type: 'REPEAT', frequency: 'DAILY', time: '09:00' }, timeZone: 'UTC',
      ownerUserId: userId, agentId, target: { type: 'NEW_SESSION', environmentId, cwd: '/' }, version: '1',
    }
    let scheduleReads = 0
    const fetchMock = vi.fn<typeof fetch>(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules/${schedule.id}` && init?.method === 'PATCH') {
        if (reason === 'transport') throw new TypeError('offline')
        return new Response(JSON.stringify({ title: 'Conflict', reason }), { status, headers: { 'Content-Type': 'application/problem+json' } })
      }
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules`) { scheduleReads += 1; return json([schedule]) }
      if (url.pathname === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments`) return json([])
      if (url.pathname === `/api/chat-spaces/${spaceId}/agents` || url.pathname === '/api/platform/agents') return json([])
      return json({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)
    renderPanel({ treeVersion: '0', groups: [], items: [] })

    const pause = await screen.findByRole('button', { name: 'Pause' })
    fireEvent.click(pause)
    expect(await screen.findByText(expected)).toBeInTheDocument()
    if (status === 409) await waitFor(() => expect(scheduleReads).toBeGreaterThan(1))
  })

  it('refreshes schedules after a stale edit conflict without discarding the draft', async () => {
    const schedule = {
      id: id(31), chatSpaceId: spaceId, title: 'Morning', message: 'Check', enabled: true,
      trigger: { type: 'REPEAT', frequency: 'DAILY', time: '09:00', catchUpMinutes: 10 }, timeZone: 'UTC',
      ownerUserId: userId, agentId, target: { type: 'NEW_SESSION', environmentId, cwd: '/' }, version: '2',
    }
    let scheduleReads = 0
    const fetchMock = vi.fn<typeof fetch>(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules/${schedule.id}` && init?.method === 'PATCH') {
        return new Response(JSON.stringify({ title: 'Conflict', reason: 'STALE_VERSION' }), { status: 409, headers: { 'Content-Type': 'application/problem+json' } })
      }
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules`) { scheduleReads += 1; return json([schedule]) }
      if (url.pathname === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments`) return json([{ id: environmentId, name: 'Local', ownerId: userId, sharedInSpace: false, status: 'READY', ready: true, statusExpiresAt: null }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/agents`) return json([])
      if (url.pathname === '/api/platform/agents') return json([{ id: agentId, name: 'Assistant', archived: false }])
      return json({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)
    renderPanel({ treeVersion: '0', groups: [], items: [] })

    fireEvent.click(await screen.findByRole('button', { name: 'Edit schedule' }))
    const title = screen.getByRole('textbox', { name: 'Title' })
    fireEvent.change(title, { target: { value: 'My unsaved edit' } })
    await waitFor(() => expect(screen.getByRole('button', { name: 'Save' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Environment' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Local (Yours)' }))
    expect(screen.getByRole('combobox', { name: 'Working directory' })).toHaveValue('/')
    fireEvent.click(screen.getByRole('button', { name: 'Save' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('Your edits are still here.')
    expect(screen.getAllByRole('alert')).toHaveLength(1)
    expect(screen.getByRole('textbox', { name: 'Title' })).toHaveValue('My unsaved edit')
    await waitFor(() => expect(scheduleReads).toBeGreaterThan(1))
  })
})
