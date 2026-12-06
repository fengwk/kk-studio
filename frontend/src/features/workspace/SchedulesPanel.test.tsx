import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
import { SchedulesPanel } from './SchedulesPanel'

const id = (n: number) => `10000000-0000-4000-8000-${String(n).padStart(12, '0')}`
const spaceId = id(10), userId = id(11), agentId = id(12), environmentId = id(13)
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })

describe('SchedulesPanel', () => {
  beforeEach(() => { setLocale('en-US') })
  afterEach(() => { vi.unstubAllGlobals() })

  it('creates a daily schedule with the selected new-session target', async () => {
    const groupId = id(14)
    const fetchMock = vi.fn<typeof fetch>(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost')
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules` && init?.method === 'POST') return json({})
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules`) return json([])
      if (url.pathname === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments`) return json([{ id: environmentId, name: 'Local', ownerId: userId, online: true }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/agents`) return json([])
      if (url.pathname === '/api/platform/agents') return json([{ id: agentId, name: 'Assistant', archived: false }])
      return json({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    render(<QueryClientProvider client={query}><SchedulesPanel spaceId={spaceId} userId={userId} tree={{ treeVersion: '0', groups: [{ id: groupId, name: 'Reports', position: 0 }], items: [] }} /></QueryClientProvider>)

    fireEvent.click(screen.getByRole('button', { name: 'Schedules' }))
    const dialog = await screen.findByRole('dialog', { name: 'Schedules' })
    fireEvent.click(within(dialog).getByRole('button', { name: 'Create schedule' }))
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Title' }), { target: { value: 'Morning check' } })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Message' }), { target: { value: 'Review updates' } })
    await waitFor(() => expect(screen.getByRole('button', { name: 'Agent' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Agent' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Assistant (Yours)' }))
    await waitFor(() => expect(screen.getByRole('button', { name: 'Environment' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Environment' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Local (Yours)' }))
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Working directory' }), { target: { value: '/project' } })
    fireEvent.click(screen.getByRole('button', { name: 'Folder' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Reports' }))
    fireEvent.click(within(dialog).getAllByRole('button', { name: 'Create schedule' }).at(-1)!)

    await waitFor(() => expect(fetchMock.mock.calls.some(([, init]) => init?.method === 'POST')).toBe(true))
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
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules` && init?.method === 'POST') return json({})
      if (url.pathname === `/api/chat-spaces/${spaceId}/schedules`) return json([])
      if (url.pathname === `/api/chat-spaces/${spaceId}/members`) return json([{ userId, username: 'Alex', role: 'OWNER' }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/environments`) return json([{ id: environmentId, name: 'Local', ownerId: userId, online: true }])
      if (url.pathname === `/api/chat-spaces/${spaceId}/agents`) return json([])
      if (url.pathname === '/api/platform/agents') return json([{ id: agentId, name: 'Assistant', archived: false }])
      return json({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    render(<QueryClientProvider client={query}><SchedulesPanel spaceId={spaceId} userId={userId} tree={{ treeVersion: '0', groups: [], items: [] }} /></QueryClientProvider>)

    fireEvent.click(screen.getByRole('button', { name: 'Schedules' }))
    const dialog = await screen.findByRole('dialog', { name: 'Schedules' })
    fireEvent.click(within(dialog).getByRole('button', { name: 'Create schedule' }))
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Title' }), { target: { value: 'One time' } })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Message' }), { target: { value: 'Check once' } })
    await waitFor(() => expect(screen.getByRole('button', { name: 'Agent' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Agent' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Assistant (Yours)' }))
    await waitFor(() => expect(screen.getByRole('button', { name: 'Environment' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Environment' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Local (Yours)' }))
    fireEvent.click(screen.getByRole('button', { name: 'Trigger / 触发方式' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Once / 单次' }))
    fireEvent.change(screen.getByLabelText('Date / 日期'), { target: { value: '2026-12-25' } })
    fireEvent.change(screen.getByLabelText('Time / 时间'), { target: { value: '17:45' } })
    fireEvent.change(screen.getByLabelText('Catch-up window (minutes) / 补跑窗口（分钟）'), { target: { value: '45' } })
    fireEvent.click(within(dialog).getAllByRole('button', { name: 'Create schedule' }).at(-1)!)

    await waitFor(() => expect(fetchMock.mock.calls.some(([, init]) => init?.method === 'POST')).toBe(true))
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
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    render(<QueryClientProvider client={query}><SchedulesPanel spaceId={spaceId} userId={userId} tree={{ treeVersion: '0', groups: [], items: [{ id: id(14), position: 0, kind: 'SESSION', createdByUserId: userId, sessionTitle: 'Source', branches: [{ id: id(15), title: 'main' }] }] }} /></QueryClientProvider>)

    fireEvent.click(screen.getByRole('button', { name: 'Schedules' }))
    const dialog = await screen.findByRole('dialog', { name: 'Schedules' })
    fireEvent.click(within(dialog).getByRole('button', { name: 'Create schedule' }))
    fireEvent.change(screen.getByLabelText('Catch-up window (minutes) / 补跑窗口（分钟）'), { target: { value: '180' } })
    const chooseFrequency = async (frequency: string, option: string) => {
      fireEvent.click(screen.getByRole('button', { name: 'Frequency / 频率' }))
      fireEvent.click(await screen.findByRole('option', { name: option }))
      expect(screen.getByRole('button', { name: 'Frequency / 频率' })).toHaveAttribute('data-value', frequency)
      expect(screen.getByLabelText('Catch-up window (minutes) / 补跑窗口（分钟）')).toHaveValue(180)
    }

    await chooseFrequency('WEEKDAYS', 'Weekdays / 工作日')
    expect(screen.getByLabelText('Time / 时间')).toBeInTheDocument()
    expect(screen.queryByLabelText('Weekday / 星期')).not.toBeInTheDocument()
    await chooseFrequency('WEEKLY', 'Weekly / 每周')
    fireEvent.click(screen.getByRole('button', { name: 'Weekday / 星期' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Sunday / 星期日' }))
    expect(screen.getByRole('button', { name: 'Weekday / 星期' })).toHaveAttribute('data-value', 'SUNDAY')
    await chooseFrequency('HOURLY', 'Hourly / 每小时')
    expect(screen.getByLabelText('Minute (0–59) / 分钟 (0–59)')).toHaveValue(0)
    expect(screen.queryByLabelText('Time / 时间')).not.toBeInTheDocument()
    await chooseFrequency('CRON', 'Cron / Cron 表达式')
    expect(screen.getByLabelText('5-field cron / 五段 Cron')).toHaveValue('0 * * * *')
    expect(screen.queryByLabelText('Minute (0–59) / 分钟 (0–59)')).not.toBeInTheDocument()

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
    const query = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    render(<QueryClientProvider client={query}><SchedulesPanel spaceId={spaceId} userId={userId} tree={{ treeVersion: '0', groups: [], items: [] }} /></QueryClientProvider>)

    fireEvent.click(screen.getByRole('button', { name: 'Schedules' }))
    const history = await screen.findByRole('button', { name: 'History' })
    fireEvent.click(history)
    const submitted = await screen.findByText('SUBMITTED')
    expect(submitted.parentElement?.textContent).toContain(userId)
    expect(submitted.parentElement?.textContent).toContain(id(21))
    expect(submitted.parentElement?.textContent).toContain(id(23))
    fireEvent.click(screen.getByRole('button', { name: 'Older / 更早' }))
    const skipped = await screen.findByText('SKIPPED')
    expect(skipped.parentElement?.textContent).toContain(userId)
    expect(skipped.parentElement?.textContent).toContain('BUSY')
    await waitFor(() => expect(fetchMock.mock.calls.some(([input]) => new URL(String(input), 'http://localhost').searchParams.get('before') === 'older-cursor')).toBe(true))
  })
})
