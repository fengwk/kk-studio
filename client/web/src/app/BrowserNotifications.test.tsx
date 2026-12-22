import { act, render, waitFor } from '@testing-library/react'
import { beforeEach, expect, it, vi } from 'vitest'
import { BrowserNotifications } from './BrowserNotifications'
const mocks = vi.hoisted(() => ({
  executions: {} as Record<string, (...args: never[]) => void>,
  listeners: {} as Record<string, (...args: never[]) => void>,
  connection: (_state: { status: string }) => {},
  list: vi.fn(), request: vi.fn(), show: vi.fn(), navigate: vi.fn(), enabled: true,
}))
const manager = {
  subscribe: (resource: { kind: string }, listener: typeof mocks.listeners) => { if (resource.kind === 'interactions') mocks.listeners = listener; else mocks.executions = listener; return vi.fn() },
  subscribeConnectionState: (listener: typeof mocks.connection) => { mocks.connection = listener; return vi.fn() },
}
const user = { id: 'me' }
const t = (key: string) => key
vi.mock('@/features/account/account-context', () => ({ useAccount: () => ({ user }) }))
vi.mock('@/platform/app-events', () => ({ useApplicationEvents: () => manager }))
vi.mock('react-router', () => ({ useNavigate: () => mocks.navigate }))
vi.mock('@/shared/i18n', () => ({ useI18n: () => ({ t }) }))
vi.mock('@/shared/api/client', () => ({ request: mocks.request }))
vi.mock('@/shared/api/interaction-service', () => ({ interactionService: { listInteractions: mocks.list } }))
vi.mock('@/shared/lib/browser-notifications', async importOriginal => ({
  ...await importOriginal<object>(), notificationEnabled: () => mocks.enabled, showBrowserNotification: mocks.show,
}))
beforeEach(() => {
  mocks.enabled = true
  mocks.show.mockReset()
  mocks.request.mockResolvedValue([{ threadId: 'root', currentActorId: 'me', name: 'Title', chatSpaceId: 'space' }])
  mocks.list.mockReset()
  mocks.list.mockResolvedValueOnce({ items: [], freshnessAt: 10 })
  mocks.list.mockResolvedValue({ items: [{ type: 'APPROVAL', threadId: 'root', rootThreadId: 'root', createdAt: Date.now() + 100, toolInvocationId: 'id', toolName: 'read' }] })
})
const changed = () => mocks.listeners.onEvent('changed' as never)
it('ignores initial/recovery snapshots; sends fresh hints once and navigates', async () => {
  render(<BrowserNotifications />)
  act(() => {
    mocks.listeners.onSubscribed(); mocks.listeners.onResync(); mocks.listeners.onError()
    window.dispatchEvent(new Event('notification-preference-changed'))
    window.dispatchEvent(new StorageEvent('storage', { key: 'unrelated' }))
    window.dispatchEvent(new StorageEvent('storage', { key: 'kk-studio:notifications:me' }))
    window.dispatchEvent(new StorageEvent('storage', { key: null }))
  })
  await act(async () => {})
  expect(mocks.show).not.toHaveBeenCalled()
  act(changed)
  await waitFor(() => expect(mocks.show).toHaveBeenCalledOnce())
  mocks.show.mock.calls[0][4]()
  expect(mocks.navigate).toHaveBeenCalledWith('/spaces/space?thread=root')
  act(changed)
  await act(async () => {})
  expect(mocks.show).toHaveBeenCalledOnce()
  mocks.list.mockResolvedValue({ items: [{ type: 'INPUT', threadId: 'root', rootThreadId: 'root', createdAt: 1, toolInvocationId: 'old' }] })
  act(() => { mocks.connection({ status: 'backoff' }); mocks.listeners.onSubscribed(); changed() })
  await act(async () => {})
  expect(mocks.show).toHaveBeenCalledOnce()
})
it('does not fetch while disabled and invalidates in-flight responses on reconnect', async () => {
  mocks.enabled = false
  mocks.list.mockClear()
  render(<BrowserNotifications />)
  act(changed)
  await act(async () => {})
  expect(mocks.list).not.toHaveBeenCalled()
  mocks.enabled = true
  let resolve!: (value: { items: [] }) => void
  mocks.list.mockReturnValue(new Promise(r => { resolve = r }))
  act(changed)
  await act(async () => {})
  act(() => mocks.listeners.onResync())
  await act(async () => { resolve({ items: [] }) })
  expect(mocks.show).not.toHaveBeenCalled()
})
it('renders question status and resets after failed reads', async () => {
  render(<BrowserNotifications />)
  act(() => { mocks.connection({ status: 'ready' }); mocks.listeners.onEvent('other' as never); mocks.listeners.onSubscribed() })
  await act(async () => {})
  mocks.list.mockResolvedValue({ items: [{ type: 'INPUT', threadId: 'root', rootThreadId: 'root', createdAt: Date.now() + 100, toolInvocationId: 'question' }] })
  act(changed)
  await waitFor(() => expect(mocks.show).toHaveBeenCalledOnce())
  expect(mocks.show.mock.calls[0][3]).toBe('settings.notifications.question')
  const error = vi.spyOn(console, 'error').mockImplementation(() => {})
  mocks.list.mockRejectedValue(Error('offline'))
  act(changed)
  await waitFor(() => expect(error).toHaveBeenCalled())
  error.mockRestore()
})

it('notifies changed execution ends, suppresses recovery, and shares simultaneous thread reads', async () => {
  let rows = [{ threadId: 'root', chatSpaceId: 'space', name: 'Title', status: 'RUNNING', currentActorId: 'me', updatedAt: 0, lastExecution: null as null | { turnId: string; endEntryId: string; outcome: string; endedAt: number } }]
  mocks.request.mockImplementation(async () => rows)
  render(<BrowserNotifications />)
  act(() => mocks.executions.onSubscribed())
  await act(async () => {})
  rows = [{ ...rows[0], status: 'COMPLETED', lastExecution: { turnId: 'turn', endEntryId: 'end', outcome: 'COMPLETED', endedAt: 1 } }]
  act(() => mocks.executions.onEvent('changed' as never))
  await waitFor(() => expect(mocks.show).toHaveBeenCalledOnce())
  expect(mocks.show.mock.calls[0][1]).toBe('execution:end')
  rows = [{ ...rows[0], lastExecution: { turnId: 'turn', endEntryId: 'end2', outcome: 'FAILED', endedAt: 2 } }]
  act(() => { mocks.executions.onResync(); mocks.executions.onEvent('changed' as never) })
  await act(async () => {})
  expect(mocks.show).toHaveBeenCalledOnce()
  mocks.request.mockClear()
  act(() => { changed(); mocks.executions.onEvent('changed' as never) })
  await act(async () => {})
  expect(mocks.request).toHaveBeenCalledOnce()
  rows = [{ ...rows[0], lastExecution: { turnId: 'turn', endEntryId: 'end3', outcome: 'FAILED', endedAt: 3 } }]
  act(() => mocks.executions.onEvent('changed' as never))
  await waitFor(() => expect(mocks.show).toHaveBeenCalledTimes(2))
  expect(mocks.show.mock.calls[1][3]).toBe('settings.notifications.failed')
  mocks.show.mock.calls[1][4]()
  expect(mocks.navigate).toHaveBeenCalledWith('/spaces/space?thread=root')
})
