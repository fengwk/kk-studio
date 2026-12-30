import { describe, expect, it } from 'vitest'
import {
  ideSessionStorageKey,
  initializeIdeSession,
  saveIdeSession,
  saveIdeRecovery,
  type IdeRecovery,
  type IdeSessionStorage,
} from '@/features/environment/ide/ide-session-state'

class MemoryStorage implements IdeSessionStorage {
  sessionStorage = this
  values = new Map<string, string>()
  getItem(key: string) { return this.values.get(key) ?? null }
  setItem(key: string, value: string) { this.values.set(key, value) }
}
const ENV = '2701131776000000001'
const VIEW = 'c1000000-0000-4000-8000-000000000001'
const DAEMON = 'd1000000-0000-4000-8000-000000000001'
const CLAIM = 'e1000000-0000-4000-8000-000000000001'
const ORIG_CLAIM = 'e2000000-0000-4000-8000-000000000002'
const NODE = 'f1000000-0000-4000-8000-000000000001'
const CONN = 'f2000000-0000-4000-8000-000000000002'
const BROWSER = 'b1000000-0000-4000-8000-000000000001'
const BROWSER_OTHER = 'b2000000-0000-4000-8000-000000000002'
const USER_A = '101'
const USER_B = '102'

describe('IDE session recovery', () => {
  it('persists only session identity and recovery scoped by userId; rejects malformed pending claims', () => {
    const storage = new MemoryStorage()
    const recovery: IdeRecovery = {
      environmentId: ENV,
      viewId: VIEW,
      daemonInstanceId: DAEMON,
      bindingEpoch: '1',
      pending: {
        action: 'resume',
        viewId: VIEW,
        claimId: CLAIM,
        eventNodeId: NODE,
        connectionId: CONN,
        intentRevision: '7',
        expectedBindingEpoch: '1',
        expectedDaemonInstanceId: DAEMON,
      },
    }
    expect(saveIdeSession(USER_A, BROWSER, { [VIEW]: recovery }, storage)).toBe(true)
    const keyA = ideSessionStorageKey(USER_A)
    const raw = JSON.parse(storage.getItem(keyA)!)
    expect(Object.keys(raw).sort()).toEqual(['browserSessionId', 'recoveryByView'])
    expect(initializeIdeSession(USER_A, storage)).toMatchObject({
      browserSessionId: BROWSER,
      recoveryByView: { [VIEW]: recovery },
      recoveryError: false,
    })

    // 同一标签页切换为另一账号时互不读取对方的 browserSessionId 与恢复视图
    const userBSession = initializeIdeSession(USER_B, storage)
    expect(userBSession.browserSessionId).not.toBe(BROWSER)
    expect(userBSession.recoveryByView).toEqual({})
    expect(userBSession.recoveryError).toBe(false)

    raw.recoveryByView[VIEW].pending.expectedBindingEpoch = '01'
    storage.setItem(keyA, JSON.stringify(raw))
    expect(initializeIdeSession(USER_A, storage)).toMatchObject({ recoveryByView: {}, recoveryError: true, sessionSaved: false })
    expect(JSON.parse(storage.getItem(keyA)!)).toEqual(raw)
  })

  it('persists create and recover with optional daemon identity and result epoch', () => {
    const storage = new MemoryStorage()
    const createPending: IdeRecovery = {
      environmentId: ENV,
      viewId: VIEW,
      directory: '/srv/project',
      pending: {
        action: 'create',
        viewId: VIEW,
        claimId: CLAIM,
        eventNodeId: NODE,
        connectionId: CONN,
        intentRevision: '3',
        directory: '/srv/project',
      },
    }
    expect(saveIdeSession(USER_A, BROWSER, { [VIEW]: createPending }, storage)).toBe(true)
    expect(initializeIdeSession(USER_A, storage)).toMatchObject({
      browserSessionId: BROWSER,
      recoveryByView: { [VIEW]: createPending },
      recoveryError: false,
    })

    const recoverIntent: Extract<NonNullable<IdeRecovery['pending']>, { action: 'recover' }> = {
      action: 'recover',
      viewId: VIEW,
      claimId: CLAIM,
      eventNodeId: NODE,
      connectionId: CONN,
      originalClaimId: ORIG_CLAIM,
      originalEventNodeId: NODE,
      originalConnectionId: CONN,
    }
    const recoverPending: IdeRecovery = {
      environmentId: ENV,
      viewId: VIEW,
      pending: recoverIntent,
    }
    expect(saveIdeSession(USER_A, BROWSER, { [VIEW]: recoverPending }, storage)).toBe(true)
    expect(initializeIdeSession(USER_A, storage)).toMatchObject({
      recoveryByView: { [VIEW]: recoverPending },
      recoveryError: false,
    })
    const keyA = ideSessionStorageKey(USER_A)
    const omitted = JSON.parse(storage.getItem(keyA)!)
    expect(omitted.recoveryByView[VIEW].pending.expectedDaemonInstanceId).toBeNull()
    expect(omitted.recoveryByView[VIEW].pending.expectedBindingEpoch).toBeNull()

    const instanceOnly: IdeRecovery = {
      ...recoverPending,
      pending: { ...recoverIntent, expectedDaemonInstanceId: DAEMON },
    }
    expect(saveIdeSession(USER_A, BROWSER, { [VIEW]: instanceOnly }, storage)).toBe(true)
    expect(initializeIdeSession(USER_A, storage)).toMatchObject({
      recoveryByView: { [VIEW]: instanceOnly },
      recoveryError: false,
    })

    const paired: IdeRecovery = {
      ...recoverPending,
      pending: { ...recoverIntent, expectedDaemonInstanceId: DAEMON, expectedBindingEpoch: '8' },
    }
    expect(saveIdeSession(USER_A, BROWSER, { [VIEW]: paired }, storage)).toBe(true)
    expect(initializeIdeSession(USER_A, storage)).toMatchObject({
      recoveryByView: { [VIEW]: paired },
      recoveryError: false,
    })

    const epochOnly = JSON.parse(storage.getItem(keyA)!)
    epochOnly.recoveryByView[VIEW].pending.expectedDaemonInstanceId = null
    storage.setItem(keyA, JSON.stringify(epochOnly))
    expect(initializeIdeSession(USER_A, storage)).toMatchObject({
      recoveryByView: {},
      recoveryError: true,
    })
  })

  it('replaces the whole user snapshot and refuses malformed or replaced sessions', () => {
    const storage = new MemoryStorage()
    const viewB = 'c2000000-0000-4000-8000-000000000002'
    const recoveryA: IdeRecovery = { environmentId: ENV, viewId: VIEW, daemonInstanceId: DAEMON }
    const recoveryB: IdeRecovery = { environmentId: ENV, viewId: viewB, daemonInstanceId: DAEMON }
    expect(saveIdeSession(USER_A, BROWSER, { [VIEW]: recoveryA, [viewB]: recoveryB }, storage)).toBe(true)

    const updatedA: IdeRecovery = { ...recoveryA, directory: '/srv/new' }
    expect(saveIdeRecovery(USER_A, BROWSER, { [VIEW]: updatedA }, storage)).toBe(true)
    expect(initializeIdeSession(USER_A, storage).recoveryByView).toEqual({ [VIEW]: updatedA })
    expect(saveIdeRecovery(USER_A, BROWSER_OTHER, { [VIEW]: recoveryA }, storage)).toBe(false)
    expect(saveIdeRecovery(USER_A, BROWSER, { [VIEW]: recoveryB }, storage)).toBe(false)
    expect(initializeIdeSession(USER_A, storage).recoveryByView).toEqual({ [VIEW]: updatedA })

    const key = ideSessionStorageKey(USER_A)
    storage.setItem(key, '{malformed')
    expect(saveIdeRecovery(USER_A, BROWSER, {}, storage)).toBe(false)
    expect(storage.getItem(key)).toBe('{malformed')
  })
})
