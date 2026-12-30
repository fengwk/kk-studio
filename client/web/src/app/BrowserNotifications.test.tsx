import { act, render, waitFor } from '@testing-library/react'
import { beforeEach, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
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
const user = { id: '1' }

vi.mock('@/features/account/account-context', () => ({ useAccount: () => ({ user }) }))
vi.mock('@/platform/app-events', () => ({ useApplicationEvents: () => manager }))
vi.mock('react-router', () => ({ useNavigate: () => mocks.navigate }))
vi.mock('@/shared/api/client', () => ({ request: mocks.request }))
vi.mock('@/shared/api/interaction-service', () => ({ interactionService: { listInteractions: mocks.list } }))
vi.mock('@/app/browser-notifications', async importOriginal => ({
  ...await importOriginal<object>(), notificationEnabled: () => mocks.enabled, showBrowserNotification: mocks.show,
}))
beforeEach(() => {
  mocks.enabled = true
  mocks.show.mockReset()
  mocks.request.mockResolvedValue([{ threadId: 'root', currentActorId: '1', name: 'Title', chatSpaceId: 'space' }])
  mocks.list.mockReset()
  mocks.list.mockResolvedValueOnce({ items: [], freshnessAt: 10 })
  mocks.list.mockResolvedValue({ items: [{ type: 'APPROVAL', threadId: 'root', rootThreadId: 'root', createdAt: Date.now() + 100, toolInvocationId: 'id', toolName: 'read' }] })
})
const changed = () => mocks.listeners.onEvent('changed' as never)
it('keeps notification subscriptions and translates new events after switching language', async () => {
  render(<BrowserNotifications />)
  const { listeners, executions } = mocks
  await act(async () => { listeners.onSubscribed() })
  act(() => setLocale('en-US'))
  expect(mocks.listeners).toBe(listeners)
  expect(mocks.executions).toBe(executions)
  await act(async () => { changed() })
  expect(mocks.show.mock.calls[0][3]).toBe('Waiting for approval: read')
})
it('ignores initial/recovery snapshots; sends fresh hints once and navigates', async () => {
  render(<BrowserNotifications />)
  act(() => {
    mocks.listeners.onSubscribed(); mocks.listeners.onResync(); mocks.listeners.onError()
    window.dispatchEvent(new Event('notification-preference-changed'))
    window.dispatchEvent(new StorageEvent('storage', { key: 'unrelated' }))
    window.dispatchEvent(new StorageEvent('storage', { key: 'kk-studio:abc00000-0000-4000-8000-000000000001:notifications:1' }))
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
it('silently baselines a paged backlog and notifies new items beyond the first page', async () => {
  const approval = (id: number, createdAt = id) => ({ type: 'APPROVAL', threadId: 'root', rootThreadId: 'root', createdAt, toolInvocationId: `approval-${id}`, toolName: 'read' })
  const tail = [approval(101)]
  mocks.list.mockReset()
  mocks.list.mockImplementation(async (_root, cursor) => cursor === null
    ? { items: Array.from({ length: 100 }, (_, i) => approval(i + 1)), nextCursor: 'tail' }
    : { items: [...tail] })
  render(<BrowserNotifications />)
  await act(async () => { mocks.listeners.onSubscribed() })
  expect(mocks.show).not.toHaveBeenCalled()
  // Different cursor IDs can share the same millisecond as the baselined item.
  tail.push(approval(102, 101))
  await act(async () => { changed() })
  await act(async () => { changed() })
  expect(mocks.show).toHaveBeenCalledOnce()
  expect(mocks.show.mock.calls[0][1]).toContain('approval-102')
  expect(mocks.list.mock.calls.map(([, cursor]) => cursor)).toEqual([null, 'tail', 'tail', 'tail'])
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
it('discards pending actor data on resource access loss and baselines again', async () => {
  render(<BrowserNotifications />)
  await act(async () => { mocks.listeners.onSubscribed() })
  let resolveThreads!: (value: unknown[]) => void
  mocks.request.mockReturnValueOnce(new Promise(resolve => { resolveThreads = resolve }))
  await act(async () => { changed() })
  expect(resolveThreads).toBeTypeOf('function')
  await act(async () => {
    mocks.executions.onError('RESOURCE_NOT_FOUND' as never)
    resolveThreads([{ threadId: 'root', currentActorId: '1', name: 'Stale title', chatSpaceId: 'old' }])
  })
  expect(mocks.show).not.toHaveBeenCalled()
  mocks.list.mockResolvedValueOnce({ items: [] })
  await act(async () => { mocks.listeners.onSubscribed() })
  mocks.list.mockResolvedValueOnce({ items: [{
    type: 'APPROVAL', threadId: 'root', rootThreadId: 'root', createdAt: 200,
    toolInvocationId: 'new', toolName: 'read',
  }] })
  await act(async () => { changed() })
  expect(mocks.show).toHaveBeenCalledOnce()
  expect(mocks.show.mock.calls[0].slice(1, 3)).toEqual(['invocation:new', 'Title'])
})

it('renders question status and resets after failed reads', async () => {
  render(<BrowserNotifications />)
  act(() => { mocks.connection({ status: 'ready' }); mocks.listeners.onEvent('other' as never); mocks.listeners.onSubscribed() })
  await act(async () => {})
  mocks.list.mockResolvedValue({ items: [{ type: 'INPUT', threadId: 'root', rootThreadId: 'root', createdAt: Date.now() + 100, toolInvocationId: 'question' }] })
  act(changed)
  await waitFor(() => expect(mocks.show).toHaveBeenCalledOnce())
  expect(mocks.show.mock.calls[0][3]).toBe('等待回答问卷')
  const error = vi.spyOn(console, 'error').mockImplementation(() => {})
  mocks.list.mockRejectedValue(Error('offline'))
  act(changed)
  await waitFor(() => expect(error).toHaveBeenCalled())
  error.mockRestore()
})

it('notifies changed execution ends, suppresses recovery, and shares simultaneous thread reads', async () => {
  let rows = [{ threadId: 'root', chatSpaceId: 'space', name: 'Title', status: 'RUNNING', currentActorId: '1', updatedAt: 0, lastExecution: null as null | { turnStartEntryId: string; endEntryId: string; outcome: string; endedAt: number } }]
  mocks.request.mockImplementation(async () => rows)
  render(<BrowserNotifications />)
  act(() => mocks.executions.onSubscribed())
  await act(async () => {})
  rows = [{ ...rows[0], status: 'IDLE', lastExecution: { turnStartEntryId: 'turn', endEntryId: 'end', outcome: 'COMPLETED', endedAt: 1 } }]
  act(() => mocks.executions.onEvent('changed' as never))
  await waitFor(() => expect(mocks.show).toHaveBeenCalledOnce())
  expect(mocks.show.mock.calls[0][1]).toBe('execution:end')
  rows = [{ ...rows[0], lastExecution: { turnStartEntryId: 'turn', endEntryId: 'end2', outcome: 'FAILED', endedAt: 2 } }]
  act(() => { mocks.executions.onResync(); mocks.executions.onEvent('changed' as never) })
  await act(async () => {})
  expect(mocks.show).toHaveBeenCalledOnce()
  mocks.request.mockClear()
  act(() => { changed(); mocks.executions.onEvent('changed' as never) })
  await act(async () => {})
  expect(mocks.request).toHaveBeenCalledOnce()
  rows = [{ ...rows[0], lastExecution: { turnStartEntryId: 'turn', endEntryId: 'end3', outcome: 'FAILED', endedAt: 3 } }]
  act(() => mocks.executions.onEvent('changed' as never))
  await waitFor(() => expect(mocks.show).toHaveBeenCalledTimes(2))
  expect(mocks.show.mock.calls[1][3]).toBe('执行失败')
  mocks.show.mock.calls[1][4]()
  expect(mocks.navigate).toHaveBeenCalledWith('/spaces/space?thread=root')
})

it('does not trigger HTTP baseline reads while disconnected and rebuilds independently on reconnect', async () => {
  render(<BrowserNotifications />)
  act(() => { mocks.listeners.onSubscribed(); mocks.executions.onSubscribed() })
  await act(async () => {})
  mocks.list.mockClear()
  mocks.request.mockClear()

  await act(async () => {
    mocks.connection({ status: 'backoff' })
    mocks.connection({ status: 'connecting' })
    window.dispatchEvent(new StorageEvent('storage', { key: 'kk-studio:abc00000-0000-4000-8000-000000000001:notifications:1' }))
  })
  expect(mocks.list).not.toHaveBeenCalled()
  expect(mocks.request).not.toHaveBeenCalled()

  // Reconnecting rebuilds each resource independently without cancelling the other's baseline
  let resolveInteractions!: (value: { items: []; freshnessAt: number }) => void
  let resolveThreads!: (value: unknown[]) => void
  mocks.list.mockReturnValueOnce(new Promise(resolve => { resolveInteractions = resolve }))
  mocks.request.mockReturnValueOnce(new Promise(resolve => { resolveThreads = resolve }))

  act(() => {
    mocks.connection({ status: 'ready' })
    mocks.listeners.onSubscribed()
  })
  await act(async () => {})
  expect(mocks.list).toHaveBeenCalledOnce()

  act(() => {
    mocks.executions.onSubscribed()
  })
  await act(async () => {
    resolveInteractions({ items: [], freshnessAt: 20 })
    resolveThreads([{ threadId: 'root', chatSpaceId: 'space', name: 'Title', status: 'RUNNING', currentActorId: '1', updatedAt: 0, lastExecution: null }])
  })
  mocks.list.mockResolvedValueOnce({
    items: [{ type: 'APPROVAL', threadId: 'root', rootThreadId: 'root', createdAt: Date.now() + 100, toolInvocationId: 'after-reconnect', toolName: 'read' }],
  })
  mocks.request.mockResolvedValueOnce([{ threadId: 'root', chatSpaceId: 'space', name: 'Title', status: 'RUNNING', currentActorId: '1', updatedAt: 0, lastExecution: null }])
  act(changed)
  await waitFor(() => expect(mocks.show).toHaveBeenCalledOnce())
})

it.each(['interactions', 'executions'])('resyncs %s without waiting for a stale delta', async kind => {
  const interactions = kind === 'interactions'
  const thread = { threadId: '2', chatSpaceId: '3', name: 'Title', currentActorId: user.id, status: 'RUNNING', updatedAt: 1, lastExecution: null }
  const snapshot = (id: string) => interactions
    ? { items: [{ type: 'APPROVAL', threadId: '2', rootThreadId: '2', createdAt: 10, toolInvocationId: id, toolName: 'read' }] }
    : [{ ...thread, status: 'IDLE', updatedAt: Number(id), lastExecution: { turnStartEntryId: String(Number(id) - 1), endEntryId: id, outcome: 'COMPLETED', endedAt: Number(id) } }]
  mocks.request.mockResolvedValue([thread])
  const read = interactions ? mocks.list : mocks.request
  read.mockReset().mockResolvedValueOnce(snapshot('5'))
  render(<BrowserNotifications />)
  const listener = interactions ? mocks.listeners : mocks.executions
  const delta = () => listener.onEvent('changed' as never)
  await act(async () => { listener.onSubscribed() })
  let release!: () => void
  const stale = new Promise(resolve => { release = () => resolve(snapshot('7')) })
  read.mockReturnValueOnce(stale).mockResolvedValueOnce(snapshot('9')).mockResolvedValue(snapshot('11'))
  try {
    await act(async () => { delta() })
    expect(read).toHaveBeenCalledTimes(2)
    await act(async () => { listener.onResync() })
    expect(read).toHaveBeenCalledTimes(3)
    expect(mocks.show).not.toHaveBeenCalled()
    await act(async () => { delta() })
    expect(mocks.show).toHaveBeenCalledOnce()
    expect(mocks.show.mock.calls[0][1]).toBe(interactions ? 'invocation:11' : 'execution:11')
  } finally {
    await act(async () => { release() })
  }
  await act(async () => { delta() })
  expect(read).toHaveBeenCalledTimes(5)
  expect(mocks.show).toHaveBeenCalledOnce()
})

it('isolates interaction baseline failures from execution notifications', async () => {
  const errorSpy = vi.spyOn(console, 'error').mockImplementation(() => {})
  try {
    let rows = [{
      threadId: 'root',
      chatSpaceId: 'space',
      name: 'Title',
      status: 'RUNNING',
      currentActorId: '1',
      updatedAt: 0,
      lastExecution: null as null | { turnStartEntryId: string; endEntryId: string; outcome: string; endedAt: number },
    }]
    let resolveThreads!: (value: typeof rows) => void
    mocks.list.mockReset()
    mocks.request.mockReset()
    mocks.request.mockImplementationOnce(() => new Promise(resolve => { resolveThreads = resolve }))
    mocks.list.mockRejectedValueOnce(new Error('interactions offline'))

    render(<BrowserNotifications />)
    act(() => {
      mocks.listeners.onSubscribed()
      mocks.executions.onSubscribed()
    })
    await act(async () => {})
    await act(async () => {
      resolveThreads(rows)
    })

    rows = [{
      ...rows[0],
      status: 'IDLE',
      lastExecution: { turnStartEntryId: 'turn', endEntryId: 'end-after-interaction-fail', outcome: 'COMPLETED', endedAt: 1 },
    }]
    mocks.request.mockResolvedValueOnce(rows)
    act(() => mocks.executions.onEvent('changed' as never))
    await waitFor(() => expect(mocks.show).toHaveBeenCalledOnce())
    expect(mocks.show.mock.calls[0][1]).toBe('execution:end-after-interaction-fail')
  } finally {
    errorSpy.mockRestore()
  }
})

it('skips HTTP work while preference is disabled and restores baselines when enabled online', async () => {
  mocks.enabled = false
  mocks.list.mockClear()
  mocks.request.mockClear()

  let rows = [{
    threadId: 'root',
    chatSpaceId: 'space',
    name: 'Title',
    status: 'RUNNING',
    currentActorId: '1',
    updatedAt: 0,
    lastExecution: null as null | { turnStartEntryId: string; endEntryId: string; outcome: string; endedAt: number },
  }]
  mocks.request.mockImplementation(async () => rows)

  render(<BrowserNotifications />)
  await act(async () => {
    mocks.connection({ status: 'ready' })
    mocks.listeners.onSubscribed()
    mocks.executions.onSubscribed()
    changed()
    mocks.executions.onEvent('changed' as never)
    window.dispatchEvent(new Event('notification-preference-changed'))
  })
  expect(mocks.list).not.toHaveBeenCalled()
  expect(mocks.request).not.toHaveBeenCalled()

  // Enabling notifications while ready restores baselines immediately
  mocks.enabled = true
  await act(async () => {
    window.dispatchEvent(new Event('notification-preference-changed'))
  })
  await waitFor(() => expect(mocks.list).toHaveBeenCalledOnce())
  expect(mocks.request).toHaveBeenCalledOnce()

  rows = [{
    ...rows[0],
    status: 'IDLE',
    lastExecution: { turnStartEntryId: 'turn', endEntryId: 'end-reenabled', outcome: 'COMPLETED', endedAt: 2 },
  }]
  act(() => mocks.executions.onEvent('changed' as never))
  await waitFor(() => expect(mocks.show).toHaveBeenCalledOnce())
  expect(mocks.show.mock.calls[0][1]).toBe('execution:end-reenabled')
})
