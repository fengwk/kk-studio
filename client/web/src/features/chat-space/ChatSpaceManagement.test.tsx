import { useState } from 'react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { MemoryRouter } from 'react-router'
import { ApplicationEventProvider } from '@/platform/app-events'
import { setLocale } from '@/shared/i18n'
import { testChatSpaceEnvironment } from '@/test-support/environment-test-fixtures'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { SpaceMembersDialog } from './SpaceMembersDialog'
import { chatSpaceKeys } from './queries'
import { SpaceEnvironments } from '@/features/environment/SpaceEnvironments'

const space = { id: '31', ownerUserId: '32', title: 'Research', version: '3' }
const owner = { userId: '32', username: 'Alex' }
const member = { userId: '33', username: 'Sam' }
const base = `/api/chat-spaces/${space.id}`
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
function memberView(userId: string, props?: { onLeft?: () => void; emptySpace?: boolean }) {
  return <SpaceMembersDialog space={space} empty={props?.emptySpace ?? true} userId={userId}
    refreshSpaces={async () => {}} close={() => {}} onLeft={props?.onLeft ?? (() => {})} />
}

beforeEach(() => setLocale('en-US'))
afterEach(() => vi.unstubAllGlobals())

it('adds without a role and removes only after confirmation', async () => {
  let present = false
  const writes: RequestInit[] = []
  mount(memberView(owner.userId), async (input, init) => {
    if (String(input) === `${base}/members`) return json(present ? [owner, member] : [owner])
    if (String(input) === `${base}/user-directory`) return json([{ id: member.userId, username: member.username }])
    if (String(input) !== `${base}/members/${member.userId}` || !init) return json({}, 404)
    writes.push(init)
    present = init.method === 'PUT'
    return empty()
  })
  fireEvent.click(await screen.findByLabelText('Choose account'))
  fireEvent.click(await screen.findByRole('option', { name: 'Sam' }))
  fireEvent.click(screen.getByRole('button', { name: 'Add member' }))
  const remove = await screen.findByRole('button', { name: 'Remove Sam' })
  await waitFor(() => expect(remove).toBeEnabled())
  fireEvent.click(remove)
  expect(writes.map(item => item.method)).toEqual(['PUT'])
  expect(writes[0]?.body).toBeUndefined()
  fireEvent.click(within(screen.getByRole('alertdialog')).getByRole('button', { name: 'Remove member' }))
  await screen.findByRole('button', { name: 'Add member' })
  expect(writes.map(item => item.method)).toEqual(['PUT', 'DELETE'])
})

it('transfers ownership only to an enabled member after confirmation', async () => {
  const fetcher = vi.fn(async (input: RequestInfo | URL) => String(input).endsWith('/members')
    ? json([owner, member, { userId: '35', username: 'Disabled' }])
    : String(input).endsWith('/owner') ? json({ ...space, ownerUserId: member.userId }) : json([{ id: member.userId, username: member.username }]))
  mount(memberView(owner.userId), fetcher)
  fireEvent.click(await screen.findByRole('button', { name: 'Transfer ownership to Sam' }))
  expect(screen.queryByRole('button', { name: 'Transfer ownership to Disabled' })).toBeNull()
  expect(screen.queryByRole('button', { name: 'Leave space' })).toBeNull()
  fireEvent.click(within(screen.getByRole('alertdialog')).getByRole('button', { name: 'Transfer ownership' }))
  await waitFor(() => expect(fetcher).toHaveBeenCalledWith(`${base}/owner`, expect.objectContaining({
    method: 'PUT', body: JSON.stringify({ userId: member.userId, expectedVersion: space.version }),
  })))
})

it.each([true, false])('requires an empty space and exact title before deletion (empty=%s)', async emptySpace => {
  const fetcher = vi.fn(async (input: RequestInfo | URL) => String(input).endsWith('/members') ? json([owner]) : String(input) === base ? empty() : json([]))
  mount(memberView(owner.userId, { emptySpace }), fetcher)
  const button = await screen.findByRole('button', { name: 'Delete space' })
  if (!emptySpace) {
    expect(button).toBeDisabled()
    return
  }
  fireEvent.click(button)
  const dialog = within(screen.getByRole('alertdialog'))
  const submit = dialog.getByRole('button', { name: 'Delete' })
  fireEvent.change(dialog.getByRole('textbox'), { target: { value: 'research' } })
  expect(submit).toBeDisabled()
  fireEvent.change(dialog.getByRole('textbox'), { target: { value: space.title } })
  fireEvent.click(submit)
  await waitFor(() => expect(fetcher).toHaveBeenCalledWith(base, expect.objectContaining({
    method: 'DELETE', body: JSON.stringify({ name: space.title, expectedVersion: space.version }),
  })))
})

it('allows an ordinary member to see the owner and leave, without fetching the account directory', async () => {
  const left = vi.fn()
  const fetcher = vi.fn(async (input: RequestInfo | URL) => String(input).endsWith('/members') ? json([owner, member]) : empty())
  mount(memberView(member.userId, { onLeft: left }), fetcher)
  expect(await screen.findByText('Owner')).toBeVisible()
  expect(screen.getByText('Sam')).toBeVisible()
  expect(screen.queryByRole('button', { name: 'Add member' })).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Rename space' })).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Remove Alex' })).not.toBeInTheDocument()
  fireEvent.click(screen.getByRole('button', { name: 'Leave space' }))
  fireEvent.click(within(screen.getByRole('alertdialog')).getByRole('button', { name: 'Leave space' }))
  await waitFor(() => expect(left).toHaveBeenCalledOnce())
  expect(fetcher).toHaveBeenCalledWith(`${base}/membership`, expect.objectContaining({ method: 'DELETE' }))
  expect(fetcher.mock.calls.some(([input]) => String(input).endsWith('/user-directory'))).toBe(false)
})

it.each(['Dev', 'Build helper'])('revokes pending sharing of %s when the space becomes read-only', async name => {
  const fetcher = vi.fn<typeof fetch>(async input => {
    if (String(input) === `${base}/environments`) return json([
      testChatSpaceEnvironment({ id: '34', name: 'Dev', ownerId: owner.userId }),
      testChatSpaceEnvironment({ id: '35', name: 'Build', ownerId: owner.userId, sharedInSpace: true }),
    ])
    if (String(input) === `${base}/agents`) return json([
      { id: '36', name: 'Build helper', driver: 'local', ownerId: owner.userId, sharedInSpace: false },
      { id: '37', name: 'Reviewer', driver: 'builtin', ownerId: owner.userId, sharedInSpace: true },
    ])
    return json([])
  })
  let update: (value: boolean) => void
  function Panel() {
    const [writable, setWritable] = useState(true)
    update = setWritable
    return <SpaceEnvironments writable={writable} spaceId={space.id} userId={owner.userId} />
  }
  mount(<Panel />, fetcher)
  fireEvent.click(await screen.findByRole('button', { name: `Actions for ${name}` }))
  fireEvent.click(screen.getByRole('menuitem', { name: 'Share' }))
  expect(screen.getByRole('alertdialog')).toBeVisible()
  act(() => update(false))
  expect(screen.queryByRole('alertdialog')).toBeNull()
  for (const label of ['Dev', 'Build', 'Build helper', 'Reviewer']) expect(screen.getByText(label)).toBeVisible()
  expect(screen.queryByRole('button', { name: /^Actions for/ })).toBeNull()
  act(() => update(true))
  expect(screen.queryByRole('alertdialog')).toBeNull()
  expect(screen.getByRole('button', { name: `Actions for ${name}` })).toBeEnabled()
  expect(fetcher.mock.calls.every(([, init]) => (init?.method ?? 'GET') === 'GET')).toBe(true)
})

// The warning precedes the share write; rows owned by another member have no share controls.
it('confirms sharing an owned environment and can stop sharing it', async () => {
  let environmentShared = false
  const fetcher = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input)
    if (path === `${base}/environments`) return json([
      testChatSpaceEnvironment({ id: '34', name: 'Dev', ownerId: owner.userId, sharedInSpace: environmentShared }),
      testChatSpaceEnvironment({ id: '35', name: 'Build', ownerId: member.userId, sharedInSpace: true, status: 'OFFLINE' }),
    ])
    if (path === `${base}/agents`) return json([])
    if (path === '/api/platform/agents') return json([])
    expect(path).toBe(`${base}/environments/34`)
    expect(['PUT', 'DELETE']).toContain(init?.method)
    environmentShared = init?.method === 'PUT'
    return empty()
  })
  mount(<SpaceEnvironments writable spaceId={space.id} userId={owner.userId} />, fetcher)
  expect(await screen.findByText('Not shared')).toBeVisible()
  fireEvent.click(screen.getByRole('button', { name: 'Actions for Dev' }))
  expect(screen.queryByRole('menuitem', { name: 'Stop sharing' })).not.toBeInTheDocument()
  fireEvent.click(screen.getByRole('menuitem', { name: 'Share' }))
  const confirm = screen.getByRole('alertdialog', { name: 'Share Dev?' })
  expect(confirm).toHaveTextContent(/permissions of the account running this environment/)
  expect(fetcher.mock.calls.some(([, init]) => init?.method === 'PUT')).toBe(false)
  fireEvent.click(within(confirm).getByRole('button', { name: 'Share' }))
  await waitFor(() => expect(confirm).not.toBeInTheDocument())
  expect(fetcher).toHaveBeenCalledWith(`${base}/environments/34`, expect.objectContaining({ method: 'PUT' }))
  const actions = screen.getByRole('button', { name: 'Actions for Dev' })
  await waitFor(() => expect(actions).toBeEnabled())
  fireEvent.click(actions)
  expect(screen.queryByRole('menuitem', { name: 'Share' })).not.toBeInTheDocument()
  fireEvent.click(screen.getByRole('menuitem', { name: 'Stop sharing' }))
  await waitFor(() => expect(fetcher).toHaveBeenCalledWith(`${base}/environments/34`, expect.objectContaining({ method: 'DELETE' })))
  expect(screen.queryByRole('button', { name: 'Actions for Build' })).not.toBeInTheDocument()
  expect(screen.getByText('Shared')).toBeVisible()
  expect(screen.getByText('Not shared')).toBeVisible()
  expect(within(screen.getByText('Build').closest('li')!).getByText('Offline')).toBeVisible()
})

it('links to Environment settings when empty and shows the Agents empty state', async () => {
  const fetcher = vi.fn(async (input: RequestInfo | URL) => String(input).endsWith('/environments') ? json([]) : json([]))
  mount(<SpaceEnvironments writable spaceId={space.id} userId={owner.userId} />, fetcher)
  const empty = await screen.findByText('No environments in this space')
  expect(empty).toBeVisible()
  const toggle = screen.getByRole('button', { name: 'Environments' })
  fireEvent.click(toggle)
  expect(empty).not.toBeVisible()
  expect(screen.getByText('No Agents in this space')).toBeVisible()
  fireEvent.click(toggle)
  expect(screen.getByRole('link', { name: 'Open environment settings' })).toHaveAttribute('href', '/settings/environments')
  expect(screen.getByRole('heading', { name: 'Agents' })).toBeVisible()
  expect(screen.getByText('No Agents in this space')).toBeVisible()
  expect(screen.getByRole('link', { name: 'Open Agent settings' })).toHaveAttribute('href', '/settings/agents')
})

it('shows the specific unavailable-asset conflict in the environment share confirmation', async () => {
  const fetcher = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input)
    if (path === `${base}/environments`) return json([testChatSpaceEnvironment({ id: '34', name: 'Dev', ownerId: owner.userId })])
    if (path === `${base}/agents`) return json([])
    if (path === '/api/platform/agents') return json([])
    expect(path).toBe(`${base}/environments/34`)
    expect(init?.method).toBe('PUT')
    return new Response(JSON.stringify({ title: 'Conflict', code: 'conflict', reason: 'ASSET_UNAVAILABLE' }),
      { status: 409, headers: { 'Content-Type': 'application/problem+json' } })
  })
  mount(<SpaceEnvironments writable spaceId={space.id} userId={owner.userId} />, fetcher)
  fireEvent.click(await screen.findByRole('button', { name: 'Actions for Dev' }))
  fireEvent.click(screen.getByRole('menuitem', { name: 'Share' }))
  const confirm = screen.getByRole('alertdialog', { name: 'Share Dev?' })
  fireEvent.click(within(confirm).getByRole('button', { name: 'Share' }))
  expect(await within(confirm).findByRole('alert')).toHaveTextContent('Resource unavailable')
})

it('categorizes server failures from stopping Environment sharing in the inline error', async () => {
  const fetcher = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input)
    if (path === `${base}/environments`) return json([testChatSpaceEnvironment({ id: '34', name: 'Dev', ownerId: owner.userId, sharedInSpace: true })])
    if (path === `${base}/agents`) return json([])
    if (path === '/api/platform/agents') return json([])
    expect(path).toBe(`${base}/environments/34`)
    expect(init?.method).toBe('DELETE')
    return new Response(JSON.stringify({ title: 'Unavailable', code: 'internal' }),
      { status: 503, headers: { 'Content-Type': 'application/problem+json' } })
  })
  mount(<SpaceEnvironments writable spaceId={space.id} userId={owner.userId} />, fetcher)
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
  mount(memberView(owner.userId), fetcher)
  expect(await screen.findByRole('alert')).toHaveTextContent('Request failed')
  expect(screen.queryByText('There are no other accounts to add.')).not.toBeInTheDocument()
  fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
  expect(await screen.findByText('There are no other accounts to add.')).toBeVisible()
  expect(screen.queryByRole('button', { name: 'Add member' })).not.toBeInTheDocument()
})

// Only owned Agents expose share controls in the space list.
it('stops offering loaded accounts once the server rejects the directory read', async () => {
  let rejected = false
  const client = mount(memberView(owner.userId), async (input: RequestInfo | URL) => {
    const path = String(input)
    if (path.endsWith('/members')) return json([owner, member])
    if (path.endsWith('/user-directory')) return rejected ? json({}, 403) : json([{ id: '40', username: 'Kim' }])
    return empty()
  })
  await screen.findByRole('button', { name: 'Add member' })

  rejected = true
  await act(() => client.invalidateQueries({ queryKey: chatSpaceKeys.space(space.id) }))
  expect(await screen.findByRole('alert')).toHaveTextContent('Request failed')
  expect(screen.queryByRole('button', { name: 'Add member' })).not.toBeInTheDocument()
  expect(screen.getByText('Sam')).toBeVisible()
})

it('renders owned and shared Agent metadata and manages an owned Agent share with confirmation and invalidation', async () => {
  let agentShared = false
  let agentListCalls = 0
  const fetcher = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input)
    if (path === `${base}/agents`) {
      agentListCalls += 1
      return json([
        { id: '36', name: 'Build helper', driver: 'local', ownerId: owner.userId, sharedInSpace: agentShared },
        { id: '38', name: 'Review helper', driver: 'builtin', ownerId: member.userId, sharedInSpace: true },
      ])
    }
    if (path === `${base}/environments`) return json([])
    if (path === `${base}/agents/36`) {
      expect(['PUT', 'DELETE']).toContain(init?.method)
      agentShared = init?.method === 'PUT'
      return empty()
    }
    return json([])
  })
  mount(<SpaceEnvironments writable spaceId={space.id} userId={owner.userId} />, fetcher)
  expect(await screen.findByText('Build helper')).toBeVisible()
  const ownRow = screen.getByText('Build helper').closest('li')!
  expect(within(ownRow).getByText('Yours')).toBeVisible()
  expect(within(ownRow).getByText('Not shared')).toBeVisible()
  expect(within(ownRow).getByRole('button', { name: 'Actions for Build helper' })).toBeEnabled()
  const sharedRow = screen.getByText('Review helper').closest('li')!
  expect(within(sharedRow).getByText('Shared')).toBeVisible()
  expect(within(sharedRow).queryByRole('button', { name: 'Actions for Review helper' })).not.toBeInTheDocument()
  fireEvent.click(within(ownRow).getByRole('button', { name: 'Actions for Build helper' }))
  fireEvent.click(screen.getByRole('menuitem', { name: 'Share' }))
  const confirm = screen.getByRole('alertdialog', { name: 'Share Build helper?' })
  expect(confirm).toHaveTextContent('Space members can run this Local Agent')
  expect(fetcher.mock.calls.some(([, request]) => request?.method === 'PUT')).toBe(false)
  await waitFor(() => expect(within(confirm).getByRole('button', { name: 'Share' })).toBeEnabled())
  fireEvent.click(within(confirm).getByRole('button', { name: 'Share' }))
  await waitFor(() => expect(confirm).not.toBeInTheDocument())
  expect(fetcher).toHaveBeenCalledWith(`${base}/agents/36`, expect.objectContaining({ method: 'PUT' }))
  await waitFor(() => expect(agentListCalls).toBeGreaterThanOrEqual(2))
  expect(await screen.findByText('Shared: Build helper')).toHaveAttribute('role', 'status')
  const refreshedOwnRow = screen.getByText('Build helper').closest('li')!
  fireEvent.click(within(refreshedOwnRow).getByRole('button', { name: 'Actions for Build helper' }))
  fireEvent.click(screen.getByRole('menuitem', { name: 'Stop sharing' }))
  await waitFor(() => expect(fetcher).toHaveBeenCalledWith(`${base}/agents/36`, expect.objectContaining({ method: 'DELETE' })))
  expect(await screen.findByText('Sharing stopped: Build helper')).toHaveAttribute('role', 'status')
})

it('shows Agent unshare failures as an inline error', async () => {
  const fetcher = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input)
    if (path === `${base}/agents`) return json([
      { id: '36', name: 'Build helper', driver: 'local', ownerId: owner.userId, sharedInSpace: true },
    ])
    if (path === `${base}/environments`) return json([])
    expect(path).toBe(`${base}/agents/36`)
    expect(init?.method).toBe('DELETE')
    return new Response(JSON.stringify({ title: 'Unavailable', code: 'internal' }),
      { status: 503, headers: { 'Content-Type': 'application/problem+json' } })
  })
  mount(<SpaceEnvironments writable spaceId={space.id} userId={owner.userId} />, fetcher)
  fireEvent.click(await screen.findByRole('button', { name: 'Actions for Build helper' }))
  fireEvent.click(screen.getByRole('menuitem', { name: 'Stop sharing' }))
  expect(await screen.findByRole('alert')).toHaveTextContent('The service is temporarily unavailable. Please try again later.')
})

// 空间入口与设置页使用同一技能提示：空间目录不含技能，结论来自个人 Agent 目录。
it('warns about skill installation when sharing an Agent from the space list', async () => {
  const fetcher = vi.fn(async (input: RequestInfo | URL) => {
    const path = String(input)
    if (path === `${base}/agents`) return json([{ id: '36', name: 'Build helper', driver: 'builtin', ownerId: owner.userId, sharedInSpace: false }])
    if (path === '/api/platform/agents') return json([{ id: '36', name: 'Build helper', driver: 'builtin', skillIds: ['skill'], subagentIds: [] }])
    return json([])
  })
  mount(<SpaceEnvironments writable spaceId={space.id} userId={owner.userId} />, fetcher)
  fireEvent.click(await screen.findByRole('button', { name: 'Actions for Build helper' }))
  fireEvent.click(screen.getByRole('menuitem', { name: 'Share' }))
  const confirm = screen.getByRole('alertdialog', { name: 'Share Build helper?' })
  await waitFor(() => expect(confirm).toHaveAccessibleDescription(/Skills selected by it or its sub-Agents/))
})
