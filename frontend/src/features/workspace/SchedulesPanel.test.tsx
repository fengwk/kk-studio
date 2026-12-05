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
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Title' }), { target: { value: 'Morning check' } })
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Message' }), { target: { value: 'Review updates' } })
    await waitFor(() => expect(screen.getByRole('button', { name: 'Agent' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Agent' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Assistant (Yours)' }))
    await waitFor(() => expect(screen.getByRole('button', { name: 'Environment' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: 'Environment' }))
    fireEvent.click(await screen.findByRole('option', { name: 'Local (Yours)' }))
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'Working directory' }), { target: { value: '/project' } })
    fireEvent.click(within(dialog).getAllByRole('button', { name: 'Create schedule' }).at(-1)!)

    await waitFor(() => expect(fetchMock.mock.calls.some(([, init]) => init?.method === 'POST')).toBe(true))
    const call = fetchMock.mock.calls.find(([input, init]) => String(input).includes('/schedules') && init?.method === 'POST')
    expect(JSON.parse(String(call?.[1]?.body))).toMatchObject({
      title: 'Morning check', message: 'Review updates', agentId,
      trigger: { type: 'REPEAT', frequency: 'DAILY', time: '09:00' },
      target: { type: 'NEW_SESSION', environmentId, cwd: '/project' },
    })
    expect(new Headers(call?.[1]?.headers).get('Idempotency-Key')).toBeTruthy()
  })
})
