import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { beforeEach, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
import { WorkbenchClients } from './workbench-assets'
import { BorrowedAsset, SharingDialog } from './DirectSharing'

const request = vi.hoisted(() => vi.fn())
vi.mock('@/shared/api/client', () => ({ request }))
beforeEach(() => {
  setLocale('en-US')
  request.mockReset()
})

function mount(content: React.ReactNode, client = new QueryClient()) {
  render(<QueryClientProvider client={client}>{content}</QueryClientProvider>)
}

it.each(['agents', 'environments'] as const)('confirms a specific recipient before granting %s and supports revocation', async kind => {
  const base = `/api/platform/${kind}/{id}/shares`
  const path = { id: '3', userId: '9007199254740993' }
  request.mockResolvedValueOnce([]).mockResolvedValueOnce(undefined)
    .mockResolvedValueOnce([{ userId: path.userId, username: 'Lee', disabled: true }]).mockResolvedValue([])
  mount(<SharingDialog kind={kind} id="3" name="Build" onClose={vi.fn()} />)
  fireEvent.change(await screen.findByRole('textbox'), { target: { value: path.userId } })
  fireEvent.click(screen.getByRole('button', { name: 'Share' }))
  expect(screen.getByRole('alertdialog')).toHaveTextContent(path.userId)
  if (kind === 'environments') expect(screen.getByRole('alertdialog')).toHaveTextContent('MCP')
  expect(request).toHaveBeenCalledTimes(1)
  fireEvent.click(screen.getByRole('button', { name: 'Confirm' }))
  await screen.findByText(/Lee/)
  expect(request).toHaveBeenCalledWith(`PUT ${base}/{userId}`, { path })
  fireEvent.click(screen.getByRole('button', { name: /Stop sharing/ }))
  await waitFor(() => expect(request).toHaveBeenCalledWith(`DELETE ${base}/{userId}`, { path }))
})

it('never grants host access on invalid input or cancellation', async () => {
  request.mockResolvedValue([])
  mount(<SharingDialog kind="environments" id="3" name="Build" onClose={vi.fn()} />)
  const input = await screen.findByRole('textbox')
  for (const value of ['0', '2/3', '9223372036854775808']) {
    fireEvent.change(input, { target: { value } })
    expect(screen.getByRole('button', { name: 'Share' })).toBeDisabled()
  }
  fireEvent.change(input, { target: { value: '42' } })
  fireEvent.click(screen.getByRole('button', { name: 'Share' }))
  fireEvent.click(screen.getByRole('button', { name: 'Cancel' }))
  expect(screen.queryByRole('alertdialog')).toBeNull()
  expect(request).toHaveBeenCalledTimes(1)
})

it('limits personal CLI grants to the owner ceiling, without implicitly adding read', async () => {
  request.mockResolvedValue({ cliPermissions: ['READ', 'DELETE'] })
  mount(<BorrowedAsset kind="agents" id="5" name="Review" ownerId="2" ceiling={['READ', 'SHARE']} />)
  fireEvent.click(screen.getByRole('button'))
  expect(await screen.findByRole('checkbox', { name: 'READ' })).toBeChecked()
  expect(screen.queryByRole('checkbox', { name: 'DELETE' })).toBeNull()
  fireEvent.click(screen.getByRole('checkbox', { name: 'READ' }))
  fireEvent.click(screen.getByRole('checkbox', { name: 'SHARE' }))
  fireEvent.click(screen.getByRole('button', { name: 'Save' }))
  await waitFor(() => expect(request).toHaveBeenCalledWith('PUT /api/platform/agents/{id}/shares/me/cli-permissions',
    { path: { id: '5' }, body: { cliPermissions: ['SHARE'] } }))
})

it.each(['agents', 'environments'] as const)('leaves borrowed %s only after confirmation', async kind => {
  request.mockResolvedValue({ cliPermissions: [] })
  const client = new QueryClient()
  const keys = ['space-a', 'space-b', undefined].map(space => ['workbench-assets', kind, space])
  const other = ['workbench-assets', kind === 'agents' ? 'environments' : 'agents', 'space-a']
  for (const key of [...keys, other]) client.setQueryData(key, [])
  const scoped = new QueryClient()
  const scopedKey = ['workbench-assets', kind, 'space-c']
  scoped.setQueryData(scopedKey, [])
  mount(<WorkbenchClients value={() => [client, scoped]}>
    <BorrowedAsset kind={kind} id="6" name="Build" ownerId="2" ceiling={[]} />
  </WorkbenchClients>, client)
  fireEvent.click(screen.getByRole('button'))
  fireEvent.click(screen.getByRole('button', { name: 'Give up access' }))
  expect(request).not.toHaveBeenCalledWith(expect.stringMatching(/^DELETE/), expect.anything())
  fireEvent.click(screen.getByRole('button', { name: 'Confirm' }))
  await waitFor(() => expect(request).toHaveBeenCalledWith(`DELETE /api/platform/${kind}/{id}/shares/me`, { path: { id: '6' } }))
  await waitFor(() => expect(screen.queryByRole('alertdialog')).toBeNull())
  for (const key of keys) expect(client.getQueryState(key)?.isInvalidated).toBe(true)
  expect(scoped.getQueryState(scopedKey)?.isInvalidated).toBe(true)
  // A Local Agent can become unusable when its borrowed environment disappears.
  expect(client.getQueryState(other)?.isInvalidated).toBe(kind === 'environments')
})
