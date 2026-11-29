import { describe, expect, it } from 'vitest'
import { ideSessionStorageKey, initializeIdeSession, saveIdeSession, type IdeRecovery } from '@/features/environment/ide/ide-session-state'
import type { TabStorage } from '@/shared/lib/tab-storage'

class MemoryStorage implements TabStorage {
  sessionStorage = this
  localStorage = this
  values = new Map<string, string>()
  getItem(key: string) { return this.values.get(key) ?? null }
  setItem(key: string, value: string) { this.values.set(key, value) }
}
const id = '123e4567-e89b-42d3-a456-426614174000'
const USER_A = 'u-alice'
const USER_B = 'u-bob'
describe('IDE session recovery', () => {
  it('persists only session identity and recovery scoped by userId; rejects malformed pending claims', () => {
    const storage = new MemoryStorage()
    const recovery: IdeRecovery = { environmentId: id, viewId: id, daemonInstanceId: id, bindingEpoch: '1', pending: {
      mode: 'resume', viewId: id, claimId: id, expectedBindingEpoch: '1', expectedDaemonInstanceId: id,
    } }
    expect(saveIdeSession(USER_A, id, { [id]: recovery }, storage)).toBe(true)
    const keyA = ideSessionStorageKey(USER_A)
    const raw = JSON.parse(storage.getItem(keyA)!)
    expect(Object.keys(raw).sort()).toEqual(['browserSessionId', 'recoveryByView'])
    expect(initializeIdeSession(USER_A, storage)).toMatchObject({ browserSessionId: id, recoveryByView: { [id]: recovery }, recoveryError: false })

    // 同一标签页切换为另一账号时互不读取对方的 browserSessionId 与恢复视图
    const userBSession = initializeIdeSession(USER_B, storage)
    expect(userBSession.browserSessionId).not.toBe(id)
    expect(userBSession.recoveryByView).toEqual({})
    expect(userBSession.recoveryError).toBe(false)

    raw.recoveryByView[id].pending.expectedBindingEpoch = '01'
    storage.setItem(keyA, JSON.stringify(raw))
    expect(initializeIdeSession(USER_A, storage)).toMatchObject({ recoveryByView: {}, recoveryError: true, sessionSaved: false })
    expect(JSON.parse(storage.getItem(keyA)!)).toEqual(raw)
  })
})
