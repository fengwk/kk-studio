import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { NotificationPreference } from './NotificationPreference'
vi.mock('@/features/account/account-context', () => ({ useAccount: () => ({ user: { id: 'me' } }) }))
vi.mock('@/shared/i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))
afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks() })
it.each(['granted', 'denied', 'default'])('requests permission only on enable: %s', async permission => {
  const requestPermission = vi.fn().mockResolvedValue(permission)
  vi.stubGlobal('Notification', { permission: 'default', requestPermission })
  Object.defineProperty(navigator, 'locks', { configurable: true, value: {} })
  render(<NotificationPreference />)
  expect(requestPermission).not.toHaveBeenCalled()
  fireEvent.click(screen.getByRole('switch'))
  await waitFor(() => expect(screen.getByRole('switch')).toHaveAttribute('aria-checked', String(permission === 'granted')))
  expect(requestPermission).toHaveBeenCalledOnce()
  if (permission === 'granted') {
    fireEvent.click(screen.getByRole('switch'))
    await waitFor(() => expect(screen.getByRole('switch')).toHaveAttribute('aria-checked', 'false'))
    expect(requestPermission).toHaveBeenCalledOnce()
  }
})
it('keeps disabled when requesting permission fails', async () => {
  vi.stubGlobal('Notification', { permission: 'default', requestPermission: vi.fn().mockRejectedValue(Error('blocked')) })
  Object.defineProperty(navigator, 'locks', { configurable: true, value: {} })
  render(<NotificationPreference />)
  fireEvent.click(screen.getByRole('switch'))
  await waitFor(() => expect(screen.getByText('settings.notifications.requestFailed')).toBeVisible())
  expect(screen.getByRole('switch')).toHaveAttribute('aria-checked', 'false')
})
it('explains unavailable storage', async () => {
  vi.stubGlobal('Notification', { permission: 'granted', requestPermission: vi.fn().mockResolvedValue('granted') })
  Object.defineProperty(navigator, 'locks', { configurable: true, value: {} })
  vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw Error('blocked') })
  render(<NotificationPreference />)
  fireEvent.click(screen.getByRole('switch'))
  await waitFor(() => expect(screen.getByText('settings.notifications.storage')).toBeVisible())
  expect(screen.getByRole('switch')).toHaveAttribute('aria-checked', 'false')
})
it('explains unsupported and denied states', () => {
  vi.stubGlobal('Notification', undefined)
  const view = render(<NotificationPreference />)
  expect(screen.getByRole('switch')).toBeDisabled()
  expect(screen.getByText('settings.notifications.unsupported')).toBeVisible()
  vi.stubGlobal('Notification', { permission: 'denied' })
  view.unmount()
  render(<NotificationPreference />)
  expect(screen.getByText('settings.notifications.denied')).toBeVisible()
})
