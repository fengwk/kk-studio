import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { ApplicationEventProvider } from '@/shared/app-events'
import { setLocale } from '@/shared/i18n'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { SpaceMembersDialog } from './SpaceMembersDialog'
import { SpaceEnvironments } from './SpaceEnvironments'

const space = { id: 'room', title: 'Research', version: '3', treeVersion: '7' }
const owner = { userId: 'alex', username: 'Alex', role: 'OWNER' }
const member = { userId: 'sam', username: 'Sam', role: 'MEMBER' }
const base = '/api/chat-spaces/room'
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
const empty = () => new Response(null, { status: 204 })

function mount(content: React.ReactNode, fetcher: typeof fetch) {
  vi.stubGlobal('fetch', fetcher)
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const sockets = new FakeApplicationEventChannelHarness()
  render(<QueryClientProvider client={client}><ApplicationEventProvider channelFactory={sockets.factory}>
    {content}
  </ApplicationEventProvider></QueryClientProvider>)
}
function memberView(userId: string, props?: { onLeft?: () => void; personalSpace?: boolean }) {
  return <SpaceMembersDialog space={{ ...space, defaultForUserId: props?.personalSpace ? userId : null }} userId={userId}
    refreshSpaces={async () => {}} close={() => {}} onLeft={props?.onLeft ?? (() => {})} />
}

beforeEach(() => setLocale('en-US'))
afterEach(() => vi.unstubAllGlobals())

// The app's global role does not grant space-management rights.
it('allows an ordinary member to see roles and leave, without fetching the account directory', async () => {
  const left = vi.fn()
  const fetcher = vi.fn(async (input: RequestInfo | URL) => String(input).endsWith('/members') ? json([owner, member]) : empty())
  mount(memberView('sam', { onLeft: left }), fetcher)
  expect(await screen.findByText('Owner')).toBeVisible()
  expect(screen.getByText('Member')).toBeVisible()
  expect(screen.queryByRole('button', { name: 'Add member' })).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Rename space' })).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Remove Alex' })).not.toBeInTheDocument()
  fireEvent.click(screen.getByRole('button', { name: 'Leave space' }))
  fireEvent.click(within(screen.getByRole('alertdialog')).getByRole('button', { name: 'Leave space' }))
  await waitFor(() => expect(left).toHaveBeenCalledOnce())
  expect(fetcher).toHaveBeenCalledWith(`${base}/membership`, expect.objectContaining({ method: 'DELETE' }))
  expect(fetcher.mock.calls.some(([input]) => String(input).endsWith('/user-directory'))).toBe(false)
})

// The last owner's restrictions are visible before any write, including on a default space.
it('shows the last-owner restriction and does not offer archiving the default space', async () => {
  mount(memberView('alex', { personalSpace: true }), async (input: RequestInfo | URL) => String(input).endsWith('/members') ? json([owner, member]) : json([]))
  expect(await screen.findByText(/Assign another owner/)).toBeVisible()
  expect(screen.getByRole('button', { name: 'Leave space' })).toBeDisabled()
  expect(screen.queryByRole('button', { name: 'Role for Alex' })).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Archive space' })).not.toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Remove Sam' })).toBeEnabled()
})

// Another owner can leave between rendering and the submitted role update.
it('refreshes and explains a concurrent last-owner rejection', async () => {
  let members = [owner, { ...member, role: 'OWNER' }]
  const fetcher = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input)
    if (path.endsWith('/members/alex') && init?.method === 'PUT') {
      members = [owner]
      return new Response(JSON.stringify({ code: 'conflict', reason: 'LAST_OWNER' }),
        { status: 409, headers: { 'Content-Type': 'application/problem+json' } })
    }
    return json(path.endsWith('/members') ? members : [])
  })
  mount(memberView('alex'), fetcher)
  fireEvent.click(await screen.findByRole('button', { name: 'Role for Alex' }))
  fireEvent.click(screen.getByRole('option', { name: 'Member' }))
  expect(await screen.findByRole('alert')).toHaveTextContent(/Assign another owner/)
  expect(screen.getByRole('button', { name: 'Leave space' })).toBeDisabled()
})

// The warning precedes the share write; rows owned by another member have no share controls.
it('confirms sharing an owned environment and can stop sharing it', async () => {
  let environmentShared = false
  const fetcher = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input)
    if (path === `${base}/environments`) return json([
      { id: 'local', name: 'Dev', ownerId: 'alex', online: true, sharedInSpace: environmentShared },
      { id: 'remote', name: 'Build', ownerId: 'sam', online: false, sharedInSpace: true },
    ])
    if (path === `${base}/agents`) return json([])
    if (path === '/api/platform/agents') return json([])
    expect(path).toBe(`${base}/environments/local`)
    expect(['PUT', 'DELETE']).toContain(init?.method)
    environmentShared = init?.method === 'PUT'
    return empty()
  })
  mount(<SpaceEnvironments spaceId="room" userId="alex" />, fetcher)
  expect(await screen.findByText('None')).toBeVisible()
  fireEvent.click(screen.getByRole('button', { name: 'Actions for Dev' }))
  expect(screen.queryByRole('menuitem', { name: 'Stop sharing' })).not.toBeInTheDocument()
  fireEvent.click(screen.getByRole('menuitem', { name: 'Share' }))
  const confirm = screen.getByRole('alertdialog', { name: 'Share Dev?' })
  expect(confirm).toHaveTextContent(/permissions of the account running this environment/)
  expect(fetcher.mock.calls.some(([, init]) => init?.method === 'PUT')).toBe(false)
  fireEvent.click(within(confirm).getByRole('button', { name: 'Share' }))
  await waitFor(() => expect(confirm).not.toBeInTheDocument())
  expect(fetcher).toHaveBeenCalledWith(`${base}/environments/local`, expect.objectContaining({ method: 'PUT' }))
  const actions = screen.getByRole('button', { name: 'Actions for Dev' })
  await waitFor(() => expect(actions).toBeEnabled())
  fireEvent.click(actions)
  expect(screen.queryByRole('menuitem', { name: 'Share' })).not.toBeInTheDocument()
  fireEvent.click(screen.getByRole('menuitem', { name: 'Stop sharing' }))
  await waitFor(() => expect(fetcher).toHaveBeenCalledWith(`${base}/environments/local`, expect.objectContaining({ method: 'DELETE' })))
  expect(screen.queryByRole('button', { name: 'Actions for Build' })).not.toBeInTheDocument()
  expect(screen.getByText('Shared')).toBeVisible()
  expect(screen.getByText('None')).toBeVisible()
  expect(screen.getByText('Offline')).toBeVisible()
})

// The personal catalog ID list, rather than space-directory origin metadata, determines which shares can be withdrawn.
it('shows shared Agent names and withdraws only IDs in the personal Agent directory', async () => {
  let shared = [
    { id: 'mine', name: 'Research helper', driver: 'builtin' },
    { id: 'theirs', name: 'Build helper', driver: 'local', runtime: 'claude' },
  ]
  const fetcher = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input)
    if (path === `${base}/environments`) return json([])
    if (path === `${base}/agents`) return json(shared)
    if (path === '/api/platform/agents') return json([{ id: 'mine', name: 'Research helper' }])
    expect(path).toBe(`${base}/agents/mine`)
    expect(init?.method).toBe('DELETE')
    shared = shared.filter(agent => agent.id !== 'mine')
    return empty()
  })
  mount(<SpaceEnvironments spaceId="room" userId="alex" />, fetcher)
  expect(await screen.findByText('Research helper')).toBeVisible()
  expect(screen.getByText('Build helper')).toBeVisible()
  const withdraw = await screen.findByRole('button', { name: 'Stop sharing' })
  fireEvent.click(withdraw)
  await waitFor(() => expect(screen.queryByText('Research helper')).not.toBeInTheDocument())
  expect(screen.getByText('Build helper')).toBeVisible()
  expect(screen.queryByRole('button', { name: 'Stop sharing' })).not.toBeInTheDocument()
})
