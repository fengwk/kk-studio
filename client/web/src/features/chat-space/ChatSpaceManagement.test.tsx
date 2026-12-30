import { useState } from 'react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { MemoryRouter } from 'react-router'
import { ApplicationEventProvider } from '@/platform/app-events'
import { setLocale } from '@/shared/i18n'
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
