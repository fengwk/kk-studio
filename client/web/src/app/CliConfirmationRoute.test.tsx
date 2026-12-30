import { act, fireEvent, render, screen } from '@testing-library/react'
import { createMemoryRouter, RouterProvider } from 'react-router'
import { afterEach, expect, it, vi } from 'vitest'
import { AppRouter } from './router'
import { setLocale } from '@/shared/i18n'

vi.mock('@/features/account/account-context', () => ({ useAccount: () => ({ user: { id: '1' } }) }))
const id = '11111111-1111-4111-8111-111111111111'
const code = '22222222-2222-4222-8222-222222222222'
const name = 'Demo/main'
function openRequest(operation: string, lastBranch?: boolean | null, recipientId?: string | null) {
  setLocale('en-US')
  const fetch = vi.fn().mockResolvedValueOnce(Response.json({ operation, targetId: '21', name, lastBranch, recipientId, expiresAt: Date.now() + 300000 }))
    .mockResolvedValueOnce(Response.json({ confirmation: code }))
  vi.stubGlobal('fetch', fetch)
  const router = createMemoryRouter([{ path: '*', element: <AppRouter /> }], { initialEntries: [`/confirm-cli/${id}`] })
  render(<RouterProvider router={router} />)
  return { fetch, router }
}
afterEach(() => { vi.unstubAllGlobals() })

it('requires an exact name and a separate explicit action, then clears the one-time code on pagehide', async () => {
  const { fetch } = openRequest('thread.delete', true, null)
  const input = await screen.findByRole('textbox')
  expect(screen.getByText(/last public branch/i)).toBeVisible()
  const button = screen.getByRole('button')
  for (const value of [name.toLowerCase(), name + ' ']) {
    fireEvent.change(input, { target: { value } })
    expect(button).toBeDisabled()
  }
  fireEvent.change(input, { target: { value: name } })
  expect(fetch).toHaveBeenCalledTimes(1)
  fireEvent.click(button)
  expect(await screen.findByText(code)).toBeVisible()
  expect(fetch).toHaveBeenCalledTimes(2)
  expect(fetch).toHaveBeenLastCalledWith(`/api/me/cli-confirmations/${id}`, expect.objectContaining({ method: 'POST', cache: 'no-store', body: JSON.stringify({ name }) }))
  fireEvent(window, new Event('pagehide'))
  expect(screen.queryByText(code)).toBeNull()
})

it('shows the deletion warning when both optional fields are omitted', async () => {
  const { fetch } = openRequest('space.delete')
  expect(await screen.findByText('Deletion cannot be undone.')).toBeVisible()
  expect(fetch).toHaveBeenCalledWith(`/api/me/cli-confirmations/${id}`, expect.objectContaining({ method: 'GET', cache: 'no-store' }))
})

it('shows the recipient and discards input on request changes', async () => {
  const { router } = openRequest('space.transfer', null, '42')
  const input = await screen.findByRole('textbox')
  expect(screen.getByText(/Recipient.*42/)).toBeVisible()
  fireEvent.change(input, { target: { value: name } })
  await act(() => router.navigate('/confirm-cli/invalid'))
  expect(screen.queryByRole('textbox')).toBeNull()
})

it.each(['unknown', 'space.transfer', 'thread.delete'])('rejects incomplete or unsupported %s', async operation => {
  openRequest(operation, null)
  expect(await screen.findByRole('alert')).toBeVisible()
  expect(screen.queryByRole('button')).toBeNull()
})
