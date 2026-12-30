import { afterEach, describe, expect, it, vi } from 'vitest'
import type { HarnessActorThreadDTO, InteractionDTO } from '@/shared/api/generated/contracts'
import { newExecutionNotifications, newNotificationInteractions, notificationEnabled, notificationSupport, setNotificationEnabled, showBrowserNotification } from './browser-notifications'

const thread = { threadId: 'root', status: 'IDLE', currentActorId: 'me', updatedAt: 0, lastExecution: null } as HarnessActorThreadDTO
const item = { type: 'APPROVAL', threadId: 'root', rootThreadId: 'root', toolInvocationId: 'tool', createdAt: 20 } as InteractionDTO
function browser(permission = 'granted') {
  const close = vi.fn()
  const create = vi.fn(function () { return { close, onclick: null } })
  Object.assign(create, { permission })
  vi.stubGlobal('Notification', create)
  Object.defineProperty(navigator, 'locks', { configurable: true, value: { request: async (_: string, run: () => void) => run() } })
  vi.spyOn(document, 'hasFocus').mockReturnValue(false)
  vi.spyOn(window, 'focus').mockImplementation(() => {})
  return create
}
const locks = Object.getOwnPropertyDescriptor(navigator, 'locks')
afterEach(() => {
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  if (locks) Object.defineProperty(navigator, 'locks', locks)
  else Reflect.deleteProperty(navigator, 'locks')
})
describe('notification eligibility', () => {
  it('requires a fresh root interaction belonging to the current actor', () => {
    const select = (items = [item], threads = [thread], since = 10, seen = new Set<string>()) => newNotificationInteractions(seen, items, threads, 'me', since)
    expect(select()).toHaveLength(1)
    expect(select([item], [thread], 21)).toEqual([])
    expect(select([item], [thread], 20, new Set(['invocation:tool']))).toEqual([])
    expect(select([item], [{ ...thread, currentActorId: 'other' }])).toEqual([])
    expect(select([{ ...item, threadId: 'child' } as InteractionDTO])).toEqual([])
    expect(select([{ type: 'ENVIRONMENT_WAIT' } as InteractionDTO])).toEqual([])
    expect(select([{ ...item, type: 'LOCAL_QUESTION', answerStatus: 'PENDING' } as InteractionDTO])).toEqual([])
    expect(select([{ ...item, type: 'LOCAL_QUESTION', answerStatus: 'UNANSWERED' } as InteractionDTO])).toHaveLength(1)
  })
  it('defaults off and fails closed without storage or browser support', () => {
    expect(notificationEnabled('me')).toBe(false)
    expect(setNotificationEnabled('me', true)).toBe(true)
    expect(notificationEnabled('me')).toBe(true)
    vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => { throw Error('blocked') })
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw Error('blocked') })
    expect(notificationEnabled('me')).toBe(false)
    expect(setNotificationEnabled('me', true)).toBe(false)
    vi.stubGlobal('Notification', undefined)
    expect(notificationSupport()).toBe('unsupported')
  })
  it('deduplicates serialized claims and focuses/navigates on click', async () => {
    const create = browser()
    setNotificationEnabled('me', true)
    const open = vi.fn()
    await Promise.all([showBrowserNotification('me', 'event', 'Title', 'Body', open), showBrowserNotification('me', 'event', 'Title', 'Body', open)])
    expect(create).toHaveBeenCalledTimes(1)
    const notification = create.mock.results[0].value
    notification.onclick()
    expect(notification.close).toHaveBeenCalled()
    expect(window.focus).toHaveBeenCalled()
    expect(open).toHaveBeenCalledOnce()
  })
  it('does not claim or display an observation invalidated while waiting for the browser lock', async () => {
    const create = browser()
    setNotificationEnabled('me', true)
    let acquire!: () => void
    const lock = vi.spyOn(navigator.locks, 'request').mockImplementationOnce((_name, callback) => new Promise(resolve => {
      acquire = () => resolve((callback as LockGrantedCallback)(null))
    }))
    let current = true
    const send = () => showBrowserNotification('me', 'event', 'Title', 'Body', vi.fn(), () => current)
    const pending = send()
    current = false
    acquire()
    await pending
    expect(create).not.toHaveBeenCalled()
    lock.mockRestore()
    current = true
    await send()
    expect(create).toHaveBeenCalledOnce()
  })
  it('only sends outside a focused visible page with permission and preference', async () => {
    const create = browser()
    const send = () => showBrowserNotification('me', 'event', 'Title', 'Body', vi.fn())
    await send()
    setNotificationEnabled('me', true)
    vi.spyOn(document, 'hasFocus').mockReturnValue(true)
    vi.spyOn(document, 'hidden', 'get').mockReturnValue(false)
    await send()
    expect(create).not.toHaveBeenCalled()
    vi.spyOn(document, 'hidden', 'get').mockReturnValue(true)
    await send()
    expect(create).toHaveBeenCalledOnce()
  })
  it.each(['denied', 'default'])('does not claim a fresh event while permission is %s', async permission => {
    const create = browser(permission)
    setNotificationEnabled('1', true)
    vi.spyOn(document, 'hidden', 'get').mockReturnValue(true)
    const id = permission === 'denied' ? 'invocation:2' : 'invocation:3'
    const send = () => showBrowserNotification('1', id, 'Title', 'Body', vi.fn())
    await send()
    expect(create).not.toHaveBeenCalled()
    Object.assign(create, { permission: 'granted' })
    await send()
    expect(create).toHaveBeenCalledOnce()
    await send()
    expect(create).toHaveBeenCalledOnce()
  })
})

describe('execution observations', () => {
  const running = (actor = 'me'): HarnessActorThreadDTO => ({ ...thread, status: 'RUNNING' as const, currentActorId: actor, lastExecution: null })
  const ended = (id = 'end', outcome: 'COMPLETED' | 'FAILED' | 'STOPPED' | 'CANCELLED' = 'COMPLETED') => ({ ...thread, status: 'IDLE', currentActorId: null, lastExecution: { turnStartEntryId: 'turn-start', endEntryId: id, outcome, endedAt: 10 }, updatedAt: 10 }) as unknown as HarnessActorThreadDTO
  function observer() {
    let state: Parameters<typeof newExecutionNotifications>[0] = new Map()
    return (rows: HarnessActorThreadDTO[]) => {
      const result = newExecutionNotifications(state, rows, 'me')
      state = result.next
      return result
    }
  }
  it.each(['COMPLETED', 'FAILED'] as const)('notifies after local exit confirmation without comparing timestamps: %s', outcome => {
    const read = observer()
    expect(read([running()]).notify).toEqual([])
    const pending = { ...running(), currentActorId: null, updatedAt: 10 } as unknown as HarnessActorThreadDTO
    expect(read([pending]).next.get('root')?.ownRunObserved).toBe(true)
    const result = read([ended('end', outcome)])
    expect(result.notify).toHaveLength(1)
    expect(result.next.get('root')?.ownRunObserved).toBe(false)
    expect(read([ended('end', outcome)]).notify).toEqual([])
  })
  it('retains known ends across other actors and suppresses their reappearance', () => {
    const read = observer()
    expect(read([ended()]).notify).toEqual([])
    expect(read([running('other')]).next.get('root')?.lastKnownEndEntryId).toBe('end')
    expect(read([ended()]).notify).toEqual([])
  })
  it('does not notify historical personal facts when the baseline is another actor running', () => {
    const read = observer()
    expect(read([running('other')]).notify).toEqual([])
    expect(read([ended()]).notify).toEqual([])
  })
  it('notifies a new end for the same turn even when the entire run occurred between reads', () => {
    const read = observer()
    read([ended('first')])
    expect(read([ended('second')]).notify).toHaveLength(1)
  })
  it.each(['STOPPED', 'CANCELLED'] as const)('consumes %s without notifying or suppressing the next execution', outcome => {
    const read = observer()
    read([running()])
    const result = read([ended('stopped', outcome)])
    expect(result.notify).toEqual([])
    expect(result.next.get('root')).toEqual({ lastKnownEndEntryId: 'stopped', ownRunObserved: false })
    read([running()])
    expect(read([ended('next')]).notify).toHaveLength(1)
  })
  it('treats vanished and reappearing threads as new baselines', () => {
    const read = observer()
    read([ended('first')])
    expect(read([]).next.size).toBe(0)
    expect(read([ended('second')]).notify).toEqual([])
    read([])
    read([running()])
    expect(read([ended('third')]).notify).toHaveLength(1)
  })
})
it('bounds claims to 200 and tolerates damaged records', async () => {
  const create = browser()
  setNotificationEnabled('me', true)
  const key = 'kk-studio:abc00000-0000-4000-8000-000000000001:notifications:me:events'
  for (const damaged of ['invalid json', '{}', '[1]']) {
    localStorage.setItem(key, damaged)
    await showBrowserNotification('me', 'damaged', 'Title', 'Body', vi.fn())
    expect(JSON.parse(localStorage.getItem(key)!)).toEqual(['damaged'])
  }
  for (let index = 0; index < 201; index++) await showBrowserNotification('me', String(index), 'Title', 'Body', vi.fn())
  const claims = JSON.parse(localStorage.getItem(key)!)
  expect(claims).toHaveLength(200)
  expect(claims[0]).toBe('1')
  expect(claims.at(-1)).toBe('200')
  expect(create).toHaveBeenCalledTimes(204)
})

it('does not consume a closed step result until the Thread reaches IDLE', () => {
  const lastExecution = { turnStartEntryId: 'turn', endEntryId: 'step', outcome: 'COMPLETED' as const, endedAt: 10 }
  const observed = newExecutionNotifications(new Map(), [{ ...thread, status: 'RUNNING', lastExecution }], 'me')
  const waiting = newExecutionNotifications(observed.next, [{ ...thread, status: 'WAITING', lastExecution }], 'me')
  expect(waiting.notify).toEqual([])
  expect(waiting.next.get('root')?.lastKnownEndEntryId).toBeNull()
  const ended = newExecutionNotifications(waiting.next, [{ ...thread, status: 'IDLE', lastExecution }], 'me')
  expect(ended.notify).toHaveLength(1)
  expect(newExecutionNotifications(ended.next, [{ ...thread, status: 'IDLE', lastExecution }], 'me').notify).toEqual([])
})
