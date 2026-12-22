import { afterEach, describe, expect, it, vi } from 'vitest'
import type { HarnessActorThreadDTO, InteractionDTO } from '@/shared/api/generated/contracts'
import { newExecutionNotifications, newNotificationInteractions, notificationEnabled, notificationSupport, setNotificationEnabled, showBrowserNotification } from './browser-notifications'

const thread = { threadId: 'root', currentActorId: 'me', updatedAt: 0, lastExecution: null } as HarnessActorThreadDTO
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
afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks() })
describe('notification eligibility', () => {
  it('requires a fresh root interaction belonging to the current actor', () => {
    const select = (items = [item], threads = [thread], since = 10, seen = new Set<string>()) => newNotificationInteractions(seen, items, threads, 'me', since)
    expect(select()).toHaveLength(1)
    expect(select([item], [thread], 20)).toEqual([])
    expect(select([item], [thread], 10, new Set(['invocation:tool']))).toEqual([])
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
    for (const permission of ['denied', 'default']) {
      Object.assign(create, { permission })
      await send()
    }
    expect(create).toHaveBeenCalledOnce()
  })
})

it('selects new terminal entries, not steps, stops, cancellations, or initial rows', () => {
  const previous = new Map([['root', thread]])
  const row = (outcome: 'COMPLETED' | 'FAILED' | 'STOPPED' | 'CANCELLED', endEntryId = 'end') => ({ ...thread, lastExecution: { turnId: 'turn', endEntryId, outcome, endedAt: 1 } })
  expect(newExecutionNotifications(previous, [row('COMPLETED'), row('FAILED')])).toHaveLength(2)
  expect(newExecutionNotifications(previous, [row('STOPPED'), row('CANCELLED'), { ...thread, lastExecution: null }])).toEqual([])
  expect(newExecutionNotifications(new Map(), [row('COMPLETED')])).toEqual([])
  expect(newExecutionNotifications(new Map([['root', { ...thread, updatedAt: 2 }]]), [row('COMPLETED')])).toEqual([])
  expect(newExecutionNotifications(new Map([['root', row('COMPLETED')]]), [row('COMPLETED')])).toEqual([])
  expect(newExecutionNotifications(new Map([['root', row('COMPLETED')]]), [row('COMPLETED', 'resumed-end')])).toHaveLength(1)
})
it('bounds claims to 200 and tolerates damaged records', async () => {
  const create = browser()
  setNotificationEnabled('me', true)
  const key = 'kk-studio:notifications:me:events'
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
