import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { MemoryRouter } from 'react-router'
import { ApplicationEventProvider } from '@/shared/app-events'
import { setLocale } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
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
  render(<MemoryRouter><QueryClientProvider client={client}><ApplicationEventProvider channelFactory={sockets.factory}>
    {content}
  </ApplicationEventProvider></QueryClientProvider></MemoryRouter>)
  return client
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

// Archiving does not pause tasks, including tasks created by other members.
it.each([
  { schedules: [{ id: 'nightly', title: 'Nightly build', enabled: true, createdByUserId: 'sam' },
    { id: 'disabled', title: 'Paused checks', enabled: false, createdByUserId: 'alex' }], warning: 'Nightly build' },
  { schedules: [], warning: 'No scheduled tasks are enabled.' },
])('shows the enabled schedules before archive: $warning', async ({ schedules, warning }) => {
  const fetcher = vi.fn<typeof fetch>(async (input, init) => {
    const path = String(input)
    if (path === `${base}/schedules`) return json(schedules)
    if (path === `${base}/members`) return json([owner, member])
    if (path === `${base}/archive` && init?.method === 'PUT') return empty()
    return json([])
  })
  mount(memberView('alex'), fetcher)
  fireEvent.click(await screen.findByRole('button', { name: 'Archive space' }))
  const confirm = screen.getByRole('alertdialog', { name: 'Archive space' })
  expect(await within(confirm).findByText(warning)).toBeVisible()
  expect(within(confirm).queryByText('Paused checks')).not.toBeInTheDocument()
  expect(fetcher.mock.calls.some(([, init]) => init?.method === 'PUT')).toBe(false)
  fireEvent.click(within(confirm).getByRole('button', { name: 'Archive space' }))
  await waitFor(() => expect(fetcher).toHaveBeenCalledWith(`${base}/archive`, expect.objectContaining({ method: 'PUT' })))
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
      { id: 'local', name: 'Dev', ownerId: 'alex', sharedInSpace: environmentShared, status: 'READY', ready: true, statusExpiresAt: null },
      { id: 'remote', name: 'Build', ownerId: 'sam', sharedInSpace: true, status: 'OFFLINE', ready: false, statusExpiresAt: null },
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
  expect(within(screen.getByText('Build').closest('li')!).getByText('Offline')).toBeVisible()
})

it('links to Environment settings when empty and always shows the Shared Agents empty state', async () => {
  const fetcher = vi.fn(async (input: RequestInfo | URL) => String(input).endsWith('/environments') ? json([]) : json([]))
  mount(<SpaceEnvironments spaceId="room" userId="alex" />, fetcher)
  expect(await screen.findByText('No environments in this space')).toBeVisible()
  expect(screen.getByRole('link', { name: 'Open environment settings' })).toHaveAttribute('href', '/settings/environments')
  expect(screen.getByRole('heading', { name: 'Shared agents' })).toBeVisible()
  expect(screen.getByText(/No Agents are shared with this space/)).toBeVisible()
  expect(screen.getByRole('button', { name: 'Share my Agent' })).toBeVisible()
})

it('shows the specific unavailable-asset conflict in the environment share confirmation', async () => {
  const fetcher = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input)
    if (path === `${base}/environments`) return json([{ id: 'local', name: 'Dev', ownerId: 'alex', sharedInSpace: false, status: 'READY', ready: true, statusExpiresAt: null }])
    if (path === `${base}/agents`) return json([])
    if (path === '/api/platform/agents') return json([])
    expect(path).toBe(`${base}/environments/local`)
    expect(init?.method).toBe('PUT')
    return new Response(JSON.stringify({ title: 'Conflict', code: 'conflict', reason: 'ASSET_UNAVAILABLE' }),
      { status: 409, headers: { 'Content-Type': 'application/problem+json' } })
  })
  mount(<SpaceEnvironments spaceId="room" userId="alex" />, fetcher)
  fireEvent.click(await screen.findByRole('button', { name: 'Actions for Dev' }))
  fireEvent.click(screen.getByRole('menuitem', { name: 'Share' }))
  const confirm = screen.getByRole('alertdialog', { name: 'Share Dev?' })
  fireEvent.click(within(confirm).getByRole('button', { name: 'Share' }))
  expect(await within(confirm).findByRole('alert')).toHaveTextContent('Resource unavailable')
})

it('categorizes server failures from stopping Environment sharing in the inline error', async () => {
  const fetcher = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input)
    if (path === `${base}/environments`) return json([{ id: 'local', name: 'Dev', ownerId: 'alex', sharedInSpace: true, status: 'READY', ready: true, statusExpiresAt: null }])
    if (path === `${base}/agents`) return json([])
    if (path === '/api/platform/agents') return json([])
    expect(path).toBe(`${base}/environments/local`)
    expect(init?.method).toBe('DELETE')
    return new Response(JSON.stringify({ title: 'Unavailable', code: 'internal' }),
      { status: 503, headers: { 'Content-Type': 'application/problem+json' } })
  })
  mount(<SpaceEnvironments spaceId="room" userId="alex" />, fetcher)
  fireEvent.click(await screen.findByRole('button', { name: 'Actions for Dev' }))
  fireEvent.click(screen.getByRole('menuitem', { name: 'Stop sharing' }))
  expect(await screen.findByRole('alert')).toHaveTextContent('The service is temporarily unavailable. Please try again later.')
})

it('shows no other accounts only after the owner directory successfully returns no candidates', async () => {
  let directoryCalls = 0
  const fetcher = vi.fn(async (input: RequestInfo | URL) => {
    const path = String(input)
    if (path.endsWith('/members')) return json([owner])
    if (path.endsWith('/user-directory')) {
      directoryCalls += 1
      return directoryCalls === 1 ? new Response(null, { status: 500 }) : json([])
    }
    return empty()
  })
  mount(memberView('alex'), fetcher)
  expect(await screen.findByRole('alert')).toHaveTextContent('Request failed')
  expect(screen.queryByText('There are no other accounts to add.')).not.toBeInTheDocument()
  fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
  expect(await screen.findByText('There are no other accounts to add.')).toBeVisible()
  expect(screen.queryByRole('button', { name: 'Add member' })).not.toBeInTheDocument()
})

// Only active, unshared Agents from the current user's personal directory are offered.
it('offers only the current user’s unarchived Agents not already shared', async () => {
  const shared = [{ id: 'already-shared', name: 'Shared helper', driver: 'builtin' }]
  const fetcher = vi.fn(async (input: RequestInfo | URL) => {
    const path = String(input)
    if (path === `${base}/environments`) return json([])
    if (path === `${base}/agents`) return json(shared)
    if (path === '/api/platform/agents') return json([
      { id: 'builtin', name: 'Research helper', driver: 'builtin', archived: false },
      { id: 'local', name: 'Build helper', driver: 'local', archived: false },
      { id: 'archived', name: 'Old helper', driver: 'local', archived: true },
      { id: 'already-shared', name: 'Shared helper', driver: 'builtin', archived: false },
    ])
    return empty()
  })
  mount(<SpaceEnvironments spaceId="room" userId="alex" />, fetcher)
  expect(await screen.findByText('Shared helper')).toBeVisible()
  expect(screen.getByRole('button', { name: 'Share my Agent' })).toBeVisible()
  fireEvent.click(screen.getByRole('button', { name: 'Share my Agent' }))
  const chooser = screen.getByRole('dialog', { name: 'Share my Agent' })
  expect(await within(chooser).findByRole('button', { name: 'Research helper' })).toBeVisible()
  expect(within(chooser).getByRole('button', { name: 'Build helper' })).toBeVisible()
  expect(within(chooser).queryByRole('button', { name: 'Old helper' })).not.toBeInTheDocument()
  expect(within(chooser).queryByRole('button', { name: 'Shared helper' })).not.toBeInTheDocument()
  expect(fetcher.mock.calls.some(([input]) => String(input) === '/api/platform/agents')).toBe(true)
})

it('links to Agent settings from an empty share chooser', async () => {
  const fetcher = vi.fn(async (input: RequestInfo | URL) => {
    const path = String(input)
    if (path === `${base}/environments` || path === `${base}/agents`) return json([])
    if (path === '/api/platform/agents') return json([])
    return empty()
  })
  mount(<SpaceEnvironments spaceId="room" userId="alex" />, fetcher)
  fireEvent.click(await screen.findByRole('button', { name: 'Share my Agent' }))
  const chooser = screen.getByRole('dialog', { name: 'Share my Agent' })
  expect(await within(chooser).findByText('No Agents available to share')).toBeVisible()
  expect(within(chooser).getByRole('link', { name: 'Open Agent settings' })).toHaveAttribute('href', '/settings/agents')
})

// Confirmation text distinguishes credential-backed Builtin Agents from Local Agents.
it('confirms Builtin and Local sharing before writing, and invalidates all affected Agent queries', async () => {
  let shared: { id: string; name: string; driver: string }[] = []
  const fetcher = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input)
    if (path === `${base}/environments`) return json([])
    if (path === `${base}/agents`) return json(shared)
    if (path === '/api/platform/agents') return json([
      { id: 'builtin', name: 'Research helper', driver: 'builtin', archived: false },
      { id: 'local', name: 'Build helper', driver: 'local', archived: false, sharedSpaceCount: shared.length },
    ])
    if (path === `${base}/agents/builtin` || path === `${base}/agents/local`) {
      expect(init?.method).toBe('PUT')
      const id = path.split('/').at(-1)!
      shared = [...shared, { id, name: id === 'builtin' ? 'Research helper' : 'Build helper', driver: id === 'builtin' ? 'builtin' : 'local' }]
      return empty()
    }
    return empty()
  })
  const client = mount(<SpaceEnvironments spaceId="room" userId="alex" />, fetcher)
  client.setQueryData(queryKeys.agents.list, [{ id: 'local', sharedSpaceCount: 0 }])
  fireEvent.click(await screen.findByRole('button', { name: 'Share my Agent' }))
  const chooser = screen.getByRole('dialog', { name: 'Share my Agent' })

  fireEvent.click(await within(chooser).findByRole('button', { name: 'Research helper' }))
  let confirmation = screen.getByRole('alertdialog', { name: 'Share Research helper?' })
  expect(confirmation).toHaveAccessibleDescription('Space members can use this Builtin Agent. Model calls use your Provider credentials and count toward your quota. Members cannot see its system prompt or model settings.')
  expect(fetcher.mock.calls.some(([, init]) => init?.method === 'PUT')).toBe(false)
  fireEvent.click(within(confirmation).getByRole('button', { name: 'Cancel' }))
  await waitFor(() => expect(screen.getByRole('dialog', { name: 'Share my Agent' })).toBeVisible())

  fireEvent.click(within(screen.getByRole('dialog', { name: 'Share my Agent' })).getByRole('button', { name: 'Build helper' }))
  confirmation = screen.getByRole('alertdialog', { name: 'Share Build helper?' })
  expect(confirmation).toHaveAccessibleDescription('Space members can run this Local Agent on Environments they can use.')
  expect(fetcher.mock.calls.some(([, init]) => init?.method === 'PUT')).toBe(false)
  fireEvent.click(within(confirmation).getByRole('button', { name: 'Share' }))
  const withdraw = await screen.findByRole('button', { name: 'Stop sharing' })
  await waitFor(() => expect(withdraw).toBeEnabled())
  expect(fetcher).toHaveBeenCalledWith(`${base}/agents/local`, expect.objectContaining({ method: 'PUT' }))
  expect(screen.getByText('Build helper', { exact: true })).toBeVisible()
  expect(client.getQueryState(queryKeys.agents.list)?.isInvalidated).toBe(true)
  expect(client.getQueryData(['catalog-agents', 'alex'])).toEqual(expect.arrayContaining([
    expect.objectContaining({ id: 'local', sharedSpaceCount: 1 }),
  ]))
})

it('shows the specific unavailable-Agent conflict in the share confirmation', async () => {
  const fetcher = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input)
    if (path === `${base}/environments`) return json([])
    if (path === `${base}/agents`) return json([])
    if (path === '/api/platform/agents') return json([{ id: 'local', name: 'Build helper', driver: 'local', archived: false }])
    expect(path).toBe(`${base}/agents/local`)
    expect(init?.method).toBe('PUT')
    return new Response(JSON.stringify({ title: 'Conflict', code: 'conflict', reason: 'ASSET_UNAVAILABLE' }),
      { status: 409, headers: { 'Content-Type': 'application/problem+json' } })
  })
  mount(<SpaceEnvironments spaceId="room" userId="alex" />, fetcher)
  fireEvent.click(await screen.findByRole('button', { name: 'Share my Agent' }))
  fireEvent.click(await screen.findByRole('button', { name: 'Build helper' }))
  const confirmation = screen.getByRole('alertdialog', { name: 'Share Build helper?' })
  fireEvent.click(within(confirmation).getByRole('button', { name: 'Share' }))
  expect(await within(confirmation).findByRole('alert')).toHaveTextContent('Resource unavailable')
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
