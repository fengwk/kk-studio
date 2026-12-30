import { useState } from 'react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { MemoryRouter } from 'react-router'
import { ApplicationEventProvider } from '@/platform/app-events'
import { setLocale } from '@/shared/i18n'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { SpaceMembersDialog } from './SpaceMembersDialog'
import { TrashDialog } from './TrashDialog'
import { SpaceMenu } from './SpaceMenu'
import { chatSpaceKeys } from './queries'
import { SpaceEnvironments } from '@/features/environment/SpaceEnvironments'

const space = { id: '31', title: 'Research', version: '3' }
const owner = { userId: '32', username: 'Alex', role: 'OWNER' }
const member = { userId: '33', username: 'Sam', role: 'MEMBER' }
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
function memberView(userId: string, props?: { onLeft?: () => void; personalSpace?: boolean }) {
  return <SpaceMembersDialog space={{ ...space, defaultForUserId: props?.personalSpace ? userId : null }} userId={userId}
    refreshSpaces={async () => {}} close={() => {}} onLeft={props?.onLeft ?? (() => {})} />
}

beforeEach(() => setLocale('en-US'))
afterEach(() => vi.unstubAllGlobals())

function mountArchivable(view: (current: typeof space & { archivedAt?: number }) => React.ReactNode, fetcher: typeof fetch) {
  let update!: (value: boolean) => void
  function Host() {
    const [archived, setArchived] = useState(false)
    update = setArchived
    return view(archived ? { ...space, archivedAt: 10 } : space)
  }
  mount(<Host />, fetcher)
  return (value: boolean) => act(() => update(value))
}

it.each(['Remove Sam', 'Archive space', 'Rename space', 'Leave space'])('revokes %s on archive', async name => {
  const fetcher = vi.fn<typeof fetch>(async input => String(input).endsWith('/members') ? json([owner, member]) : json([]))
  const archive = mountArchivable(current => <SpaceMembersDialog space={current} userId={name === 'Leave space' ? member.userId : owner.userId}
    refreshSpaces={async () => {}} close={vi.fn()} onLeft={vi.fn()} />, fetcher)
  await screen.findByText('Sam')
  fireEvent.click(screen.getByRole('button', { name }))
  const nested = name === 'Rename space' ? screen.getByRole('dialog', { name }) : screen.getByRole('alertdialog')
  archive(true)
  expect(nested).not.toBeInTheDocument()
  archive(false)
  expect(screen.queryByRole('alertdialog')).toBeNull()
  expect(screen.queryByRole('dialog', { name: 'Rename space' })).toBeNull()
  expect(fetcher.mock.calls.every(([, init]) => (init?.method ?? 'GET') === 'GET')).toBe(true)
})

it('keeps the reopened rename draft when an earlier save succeeds across archive', async () => {
  let finish!: (response: Response) => void
  const pending = new Promise<Response>(resolve => { finish = resolve })
  const refreshSpaces = vi.fn(async () => {})
  const fetcher = vi.fn<typeof fetch>(async (input, init) => {
    if (String(input) === base && init?.method === 'PATCH') return pending
    return String(input).endsWith('/members') ? json([owner]) : json([])
  })
  const archive = mountArchivable(current => <SpaceMembersDialog space={current} userId={owner.userId}
    refreshSpaces={refreshSpaces} close={vi.fn()} onLeft={vi.fn()} />, fetcher)
  const rename = async (value: string) => {
    fireEvent.click(await screen.findByRole('button', { name: 'Rename space' }))
    const dialog = screen.getByRole('dialog', { name: 'Rename space' })
    fireEvent.change(within(dialog).getByRole('textbox'), { target: { value } })
    return dialog
  }
  const first = await rename('Submitted')
  fireEvent.click(within(first).getByRole('button', { name: 'Save' }))
  expect(fetcher).toHaveBeenCalledWith(base, expect.objectContaining({ method: 'PATCH' }))
  archive(true)
  expect(first).not.toBeInTheDocument()
  archive(false)
  const reopened = await rename('New draft')
  await act(async () => finish(json({ ...space, title: 'Submitted', version: '4' })))
  expect(refreshSpaces).toHaveBeenCalledOnce()
  expect(reopened).toBeVisible()
  expect(within(reopened).getByRole('textbox')).toHaveValue('New draft')
  fireEvent.click(within(reopened).getByRole('button', { name: 'Cancel' }))
  expect(reopened).not.toBeInTheDocument()
})

it.each(['ready', 'pending'])('discards a %s trash preview across archive', async state => {
  let finish!: () => void
  const pending = new Promise<void>(resolve => { finish = resolve })
  let previews = 0
  const archive = mountArchivable(current => <TrashDialog space={{ ...current, id: '7' }} groups={[]} close={vi.fn()} />, async input => {
    if (!String(input).endsWith('/delete-confirmation')) return json([{ sessionId: '9', title: 'Removed', position: 0 }])
    previews++
    if (state === 'pending') await pending
    return json({ confirmation: '10000000-0000-4000-8000-000000000001', sessions: [{ id: '9', title: `Scope ${previews}` }], threads: [] })
  })
  fireEvent.click(await screen.findByRole('button', { name: 'Delete permanently' }))
  if (state === 'ready') expect(await screen.findByRole('alertdialog')).toHaveTextContent('Scope 1')
  archive(true)
  expect(screen.queryByRole('alertdialog')).toBeNull()
  archive(false)
  await act(async () => finish())
  expect(screen.queryByRole('alertdialog')).toBeNull()
  fireEvent.click(screen.getByRole('button', { name: 'Delete permanently' }))
  expect(await screen.findByRole('alertdialog')).toHaveTextContent('Scope 2')
})

it('clears trash and the pending deletion scope when the owner loses their role', async () => {
  const current = { id: '7', title: 'Project', version: '1' }
  const client = mount(<SpaceMenu current={current} groups={[]} userId="8" spaces={[current]} select={vi.fn()} />, async input => {
    if (String(input).endsWith('/members')) return json([{ userId: '8', role: 'OWNER' }])
    if (String(input).endsWith('/delete-confirmation')) return json({
      confirmation: '10000000-0000-4000-8000-000000000001', sessions: [{ id: '9', title: 'Removed' }], threads: [],
    })
    return json([{ sessionId: '9', title: 'Removed', position: 0 }])
  })
  fireEvent.click(screen.getByRole('button', { name: 'Project' }))
  fireEvent.click(await screen.findByRole('menuitem', { name: 'Trash' }))
  fireEvent.click(await screen.findByRole('button', { name: 'Delete permanently' }))
  expect(await screen.findByRole('alertdialog')).toHaveTextContent('Removed')
  act(() => client.setQueryData(chatSpaceKeys.members('7'), [{ userId: '8', role: 'MEMBER' }]))
  await waitFor(() => expect(screen.queryByRole('alertdialog')).toBeNull())
  expect(screen.queryByText('Removed')).toBeNull()
  await waitFor(() => expect(client.getQueryData([...chatSpaceKeys.space('7'), 'trash'])).toBeUndefined())
})

// The app's global role does not grant space-management rights.
it('allows an ordinary member to see roles and leave, without fetching the account directory', async () => {
  const left = vi.fn()
  const fetcher = vi.fn(async (input: RequestInfo | URL) => String(input).endsWith('/members') ? json([owner, member]) : empty())
  mount(memberView(member.userId, { onLeft: left }), fetcher)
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

// 归档空间后端拒绝 lockRole 写入（含退出与重命名），只保留查看成员与恢复。
it('disables role, member, rename and leave writes in an archived space while allowing restore', async () => {
  const archived = { ...space, archivedAt: 100 }
  const fetcher = vi.fn(async (input: RequestInfo | URL) => String(input).endsWith('/members') ? json([owner, member]) : json([]))
  mount(<SpaceMembersDialog space={archived} userId={owner.userId} refreshSpaces={async () => {}} close={() => {}} onLeft={() => {}} />, fetcher)

  expect(await screen.findByText('Sam')).toBeVisible()
  expect(screen.getByText('Alex')).toBeVisible()
  expect(screen.getByRole('button', { name: 'Role for Sam' })).toBeDisabled()
  expect(screen.getByRole('button', { name: 'Remove Sam' })).toBeDisabled()
  expect(screen.getByRole('button', { name: 'Rename space' })).toBeDisabled()
  expect(screen.getByRole('button', { name: 'Leave space' })).toBeDisabled()
  expect(screen.getByRole('button', { name: 'Restore space' })).toBeEnabled()
  expect(screen.queryByRole('button', { name: 'Add member' })).not.toBeInTheDocument()
  expect(fetcher.mock.calls.some(([input]) => String(input).endsWith('/user-directory'))).toBe(false)
})

it('views an archived space members dialog opened from SpaceMenu without write controls enabled', async () => {
  const archived = { ...space, archivedAt: 100 }
  function Harness() {
    const [open, setOpen] = useState(false)
    return <>
      <SpaceMenu userId={owner.userId} groups={[]} current={archived} spaces={[archived]} select={() => {}} members={() => setOpen(true)} />
      {open && <SpaceMembersDialog space={archived} userId={owner.userId} refreshSpaces={async () => {}} close={() => setOpen(false)} onLeft={() => {}} />}
    </>
  }
  const fetcher = vi.fn(async (input: RequestInfo | URL) => String(input).endsWith('/members') ? json([owner, member]) : json([]))
  mount(<Harness />, fetcher)

  fireEvent.click(screen.getByRole('button', { name: 'Research' }))
  fireEvent.click(screen.getByRole('menuitem', { name: 'Space members' }))
  const dialog = within(await screen.findByRole('dialog', { name: 'Space members' }))
  expect(await dialog.findByText('Sam')).toBeVisible()
  expect(dialog.getByRole('button', { name: 'Role for Sam' })).toBeDisabled()
  expect(dialog.getByRole('button', { name: 'Remove Sam' })).toBeDisabled()
  expect(dialog.getByRole('button', { name: 'Rename space' })).toBeDisabled()
  expect(dialog.getByRole('button', { name: 'Restore space' })).toBeEnabled()
})

// The last owner's restrictions are visible before any write, including on a default space.
it('shows the last-owner restriction and does not offer archiving the default space', async () => {
  mount(memberView(owner.userId, { personalSpace: true }), async (input: RequestInfo | URL) => String(input).endsWith('/members') ? json([owner, member]) : json([]))
  expect(await screen.findByText(/Assign another owner/)).toBeVisible()
  expect(screen.getByRole('button', { name: 'Leave space' })).toBeDisabled()
  expect(screen.queryByRole('button', { name: 'Role for Alex' })).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Archive space' })).not.toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Remove Sam' })).toBeEnabled()
})

it('confirms archiving without loading or changing schedules', async () => {
  const fetcher = vi.fn<typeof fetch>(async (input, init) => {
    const path = String(input)
    if (path === `${base}/members`) return json([owner, member])
    if (path === `${base}/archive` && init?.method === 'PUT') return json({ ...space, archivedAt: 10, version: '4' })
    return json([])
  })
  const client = mount(memberView(owner.userId), fetcher)
  const schedulesKey = chatSpaceKeys.schedules(owner.userId)
  client.setQueryData(schedulesKey, [{ id: '39', title: 'Nightly build', enabled: true }])
  fireEvent.click(await screen.findByRole('button', { name: 'Archive space' }))
  const confirm = screen.getByRole('alertdialog', { name: 'Archive space' })
  expect(within(confirm).getByText('The space moves to Archived.')).toBeVisible()
  expect(within(confirm).queryByText('Nightly build')).not.toBeInTheDocument()
  expect(fetcher.mock.calls.some(([, init]) => init?.method === 'PUT')).toBe(false)
  const archive = within(confirm).getByRole('button', { name: 'Archive space' })
  expect(archive).toBeEnabled()
  fireEvent.click(archive)
  await waitFor(() => {
    expect(confirm).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Archive space' })).toBeEnabled()
  })
  expect(fetcher).toHaveBeenCalledWith(`${base}/archive`, expect.objectContaining({
    method: 'PUT', body: JSON.stringify({ archived: true, expectedVersion: space.version }),
  }))
  expect(fetcher.mock.calls.some(([input]) => String(input).includes('/schedules'))).toBe(false)
  expect(client.getQueryState(schedulesKey)?.isInvalidated).toBe(false)
})

// Another owner can leave between rendering and the submitted role update.
it('refreshes and explains a concurrent last-owner rejection', async () => {
  let members = [owner, { ...member, role: 'OWNER' }]
  const fetcher = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input)
    if (path.endsWith(`/members/${owner.userId}`) && init?.method === 'PUT') {
      members = [owner]
      return new Response(JSON.stringify({ code: 'conflict', reason: 'LAST_OWNER' }),
        { status: 409, headers: { 'Content-Type': 'application/problem+json' } })
    }
    return json(path.endsWith('/members') ? members : [])
  })
  mount(memberView(owner.userId), fetcher)
  fireEvent.click(await screen.findByRole('button', { name: 'Role for Alex' }))
  fireEvent.click(screen.getByRole('option', { name: 'Member' }))
  expect(await screen.findByRole('alert')).toHaveTextContent(/Assign another owner/)
  expect(screen.getByRole('button', { name: 'Leave space' })).toBeDisabled()
})

it('links to Environment settings when empty and shows the Agents empty state', async () => {
  const fetcher = vi.fn(async (input: RequestInfo | URL) => String(input).endsWith('/environments') ? json([]) : json([]))
  mount(<SpaceEnvironments spaceId={space.id} userId={owner.userId} />, fetcher)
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
