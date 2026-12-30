import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { NotificationPreference } from './NotificationPreference'
vi.mock('@/features/account/account-context', () => ({ useAccount: () => ({ user: { id: '1' } }) }))
vi.mock('@/shared/i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))
const locks = Object.getOwnPropertyDescriptor(navigator, 'locks')
beforeEach(() => {
  Object.defineProperty(navigator, 'locks', { configurable: true, value: {} })
})
afterEach(() => {
  if (locks) Object.defineProperty(navigator, 'locks', locks)
  else Reflect.deleteProperty(navigator, 'locks')
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})
it.each(['granted', 'denied', 'default'])('requests permission only on enable: %s', async permission => {
  const requestPermission = vi.fn().mockResolvedValue(permission)
  vi.stubGlobal('Notification', { permission: 'default', requestPermission })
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
  render(<NotificationPreference />)
  fireEvent.click(screen.getByRole('switch'))
  await waitFor(() => expect(screen.getByText('settings.notifications.requestFailed')).toBeVisible())
  expect(screen.getByRole('switch')).toHaveAttribute('aria-checked', 'false')
})
it('explains unavailable storage', async () => {
  vi.stubGlobal('Notification', { permission: 'granted', requestPermission: vi.fn().mockResolvedValue('granted') })
  vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw Error('blocked') })
  render(<NotificationPreference />)
  fireEvent.click(screen.getByRole('switch'))
  await waitFor(() => expect(screen.getByText('settings.notifications.storage')).toBeVisible())
  expect(screen.getByRole('switch')).toHaveAttribute('aria-checked', 'false')
})
it.each(['Notification', 'locks'])('explains unsupported when only %s is missing', missing => {
  vi.stubGlobal('Notification', missing === 'Notification' ? undefined : { permission: 'granted' })
  if (missing === 'locks') Object.defineProperty(navigator, 'locks', { value: undefined })
  render(<NotificationPreference />)
  expect(screen.getByRole('switch')).toBeDisabled()
  expect(screen.getByText('settings.notifications.unsupported')).toBeVisible()
})
it('explains denied with Web Locks available', () => {
  vi.stubGlobal('Notification', { permission: 'denied' })
  render(<NotificationPreference />)
  expect(screen.getByRole('switch')).toBeDisabled()
  expect(screen.getByText('settings.notifications.denied')).toBeVisible()
})
