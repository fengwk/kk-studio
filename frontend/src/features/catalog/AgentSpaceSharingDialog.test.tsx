import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { ApplicationEventProvider } from '@/shared/app-events'
import { setLocale } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import { AgentSpaceSharingDialog } from './AgentSpaceSharingDialog'

vi.mock('@/features/account/account-context', () => ({ useAccount: () => ({ user: { id: 'alex' } }) }))

beforeEach(() => setLocale('en-US'))
afterEach(() => vi.unstubAllGlobals())

function openSharing({ archived = false, shared = false, conflict = false, driver = 'local', from = '/spaces/room' } = {}) {
  const agent = { id: 'mine', name: 'Build helper', driver, archived }
  const spaceAgent = { ...agent, ownerId: 'alex', sharedInSpace: shared }
  const spaces = [{ id: 'room', title: 'Research' }, { id: 'other', title: 'Other space' }]
  const writes = vi.fn()
  const onClose = vi.fn()
  vi.stubGlobal('fetch', async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input)
    if (path === '/api/chat-spaces') return Response.json(spaces)
    if (path === '/api/chat-spaces/room/agents') return Response.json([spaceAgent])
    if (path === '/api/chat-spaces/other/agents') return Response.json([])
    if (path !== '/api/chat-spaces/room/agents/mine') throw new Error('Unexpected request: ' + path)
    writes(init?.method)
    if (conflict) return Response.json({ title: 'Conflict', code: 'conflict', reason: 'ASSET_UNAVAILABLE' },
      { status: 409, headers: { 'Content-Type': 'application/problem+json' } })
    shared = init?.method === 'PUT'
    return new Response(null, { status: 204 })
  })
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  client.setQueryData(queryKeys.agents.list, [agent])
  render(<QueryClientProvider client={client}><ApplicationEventProvider enabled={false}>
    <MemoryRouter initialEntries={[{ pathname: '/settings/agents', state: { from } }]}>
      <AgentSpaceSharingDialog agent={agent} onClose={onClose} />
    </MemoryRouter>
  </ApplicationEventProvider></QueryClientProvider>)
  return { writes, onClose, client }
}

it('confirms Local Agent host access when the owned Agent is present but not shared', async () => {
  const { writes, onClose, client } = openSharing({ from: '/spaces/room?pane=2#thread' })
  const share = screen.getByRole('button', { name: 'Share' })
  await waitFor(() => expect(share).toBeEnabled())
  expect(screen.getByRole('alertdialog')).toHaveAccessibleDescription('Space members can run this Local Agent on Environments they can use.')
  expect(writes).not.toHaveBeenCalled()
  fireEvent.click(share)
  await waitFor(() => expect(onClose).toHaveBeenCalledOnce())
  expect(writes).toHaveBeenCalledWith('PUT')
  expect(client.getQueryState(queryKeys.agents.list)?.isInvalidated).toBe(true)
})

it('shows the Builtin Agent consent for an owned Agent that is present but not shared', async () => {
  openSharing({ driver: 'builtin' })
  const share = screen.getByRole('button', { name: 'Share' })
  await waitFor(() => expect(share).toBeEnabled())
  expect(screen.getByRole('alertdialog')).toHaveAccessibleDescription(
    'Space members can use this Builtin Agent. Model calls use your Provider credentials and count toward your quota. Members cannot see its system prompt or model settings.')
})

it('allows revoking an archived Agent but not granting it to a new space', async () => {
  const { writes, onClose } = openSharing({ archived: true, shared: true })
  const remove = await screen.findByRole('button', { name: 'Stop sharing' })
  fireEvent.click(screen.getByRole('button', { name: 'Space' }))
  fireEvent.click(screen.getByRole('option', { name: 'Other space' }))
  await waitFor(() => expect(screen.getByRole('button', { name: 'Share' })).toBeDisabled())
  expect(writes).not.toHaveBeenCalled()
  fireEvent.click(screen.getByRole('button', { name: 'Space' }))
  fireEvent.click(screen.getByRole('option', { name: 'Research' }))
  await waitFor(() => expect(remove).toBeEnabled())
  fireEvent.click(remove)
  await waitFor(() => expect(onClose).toHaveBeenCalledOnce())
  expect(writes).toHaveBeenCalledWith('DELETE')
})

it('keeps an unavailable-Agent conflict in the settings dialog', async () => {
  const { onClose } = openSharing({ conflict: true })
  const share = screen.getByRole('button', { name: 'Share' })
  await waitFor(() => expect(share).toBeEnabled())
  fireEvent.click(share)
  expect(await screen.findByRole('alert')).toHaveTextContent('Resource unavailable')
  expect(onClose).not.toHaveBeenCalled()
})
