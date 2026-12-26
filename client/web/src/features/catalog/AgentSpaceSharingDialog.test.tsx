import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { chatSpaceKeys } from '@/features/chat-space/queries'
import { ApplicationEventProvider } from '@/platform/app-events'
import { setLocale } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import { AgentSpaceSharingDialog } from './AgentSpaceSharingDialog'

vi.mock('@/features/account/account-context', () => ({ useAccount: () => ({ user: { id: 'alex' } }) }))

beforeEach(() => setLocale('en-US'))
afterEach(() => vi.unstubAllGlobals())

function openSharing({ shared = false, archived = false, conflict = false, driver = 'local', from = '/spaces/room', skillIds = [] as string[], subagentSkillIds = [] as string[] } = {}) {
  const agent = { id: 'mine', name: 'Build helper', driver, skillIds, subagentIds: ['child'] }
  const child = { id: 'child', name: 'Child', driver, skillIds: subagentSkillIds, subagentIds: ['mine'] }
  const spaceAgent = { ...agent, ownerId: 'alex', sharedInSpace: shared }
  const spaces = [{ id: 'room', title: 'Research', archivedAt: archived ? 1 : null }, { id: 'other', title: 'Other space' }]
  const writes = vi.fn()
  const agentReads = vi.fn()
  const onClose = vi.fn()
  vi.stubGlobal('fetch', async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input)
    if (path === '/api/chat-spaces') return Response.json(spaces)
    if (path === '/api/platform/agents') {
      agentReads()
      return Response.json([agent, child])
    }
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
  client.setQueryData(queryKeys.agents.list, [agent, child])
  render(<QueryClientProvider client={client}><ApplicationEventProvider enabled={false}>
    <MemoryRouter initialEntries={[{ pathname: '/settings/agents', state: { from } }]}>
      <AgentSpaceSharingDialog agent={agent} onClose={onClose} />
    </MemoryRouter>
  </ApplicationEventProvider></QueryClientProvider>)
  return { writes, onClose, agentReads, archiveRoom: () => {
    spaces[0].archivedAt = 1
    return client.invalidateQueries({ queryKey: chatSpaceKeys.spaces('alex') })
  } }
}

it('excludes an archived source space from preselection and the available choices', async () => {
  const { writes } = openSharing({ archived: true })
  const picker = screen.getByRole('button', { name: 'Space' })
  await waitFor(() => expect(picker).toBeEnabled())
  expect(picker).not.toHaveTextContent('Research')
  expect(screen.getByRole('button', { name: 'Share' })).toBeDisabled()
  fireEvent.click(picker)
  expect(await screen.findByRole('option', { name: 'Other space' })).toBeVisible()
  expect(screen.queryByRole('option', { name: 'Research' })).not.toBeInTheDocument()
  expect(writes).not.toHaveBeenCalled()
})

it('drops a shared destination when a refresh marks it archived', async () => {
  const { writes, archiveRoom } = openSharing({ shared: true })
  const action = await screen.findByRole('button', { name: 'Stop sharing' })
  await waitFor(() => expect(action).toBeEnabled())
  await archiveRoom()
  await waitFor(() => expect(screen.getByRole('button', { name: 'Space' })).not.toHaveTextContent('Research'))
  expect(screen.getByRole('button', { name: 'Share' })).toBeDisabled()
  fireEvent.click(action)
  expect(writes).not.toHaveBeenCalled()
})

it('confirms Local Agent host access when the owned Agent is present but not shared', async () => {
  const { writes, onClose, agentReads } = openSharing({ from: '/spaces/room?pane=2#thread' })
  const share = screen.getByRole('button', { name: 'Share' })
  await waitFor(() => expect(share).toBeEnabled())
  expect(screen.getByRole('alertdialog')).toHaveAccessibleDescription('Space members can run this Local Agent on Environments they can use.')
  expect(writes).not.toHaveBeenCalled()
  const readsBeforeShare = agentReads.mock.calls.length
  fireEvent.click(share)
  await waitFor(() => expect(onClose).toHaveBeenCalledOnce())
  expect(writes).toHaveBeenCalledWith('PUT')
  // 共享改变了 Agent 的共享空间数，个人目录随之重读。
  expect(agentReads.mock.calls.length).toBeGreaterThan(readsBeforeShare)
})

it('shows the Builtin Agent consent for an owned Agent that is present but not shared', async () => {
  openSharing({ driver: 'builtin' })
  const share = screen.getByRole('button', { name: 'Share' })
  await waitFor(() => expect(share).toBeEnabled())
  expect(screen.getByRole('alertdialog')).toHaveAccessibleDescription(
    'Space members can use this Builtin Agent. Model calls use your Provider credentials and count toward your quota. Members cannot see its system prompt or model settings.')
})

it('allows unsharing an already shared Agent from a space', async () => {
  const { writes, onClose } = openSharing({ shared: true })
  const remove = await screen.findByRole('button', { name: 'Stop sharing' })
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

it('warns that the skills of a shared Agent are installed on the space Environments', async () => {
  openSharing({ skillIds: ['skill'] })
  await waitFor(() => expect(screen.getByRole('button', { name: 'Share' })).toBeEnabled())
  expect(screen.getByRole('alertdialog')).toHaveAccessibleDescription(/Skills selected by it or its sub-Agents will be installed as needed on the environments space members use to run it, including environments not shared in this space\.$/)
})

// 子 Agent 选用的技能同样会安装到成员的环境。
it('warns about skills selected only by a sub-Agent', async () => {
  openSharing({ subagentSkillIds: ['skill'] })
  await waitFor(() => expect(screen.getByRole('button', { name: 'Share' })).toBeEnabled())
  expect(screen.getByRole('alertdialog')).toHaveAccessibleDescription(/including environments not shared in this space\.$/)
})
