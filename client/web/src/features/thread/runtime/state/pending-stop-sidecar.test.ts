import { describe, expect, it } from 'vitest'
import {
  clearPendingStop,
  loadPendingStop,
  pendingStopStorageKey,
  storePendingStop,
} from '@/features/thread/runtime/state/pending-stop-sidecar'

class MemoryStorage implements Storage {
  private readonly values = new Map<string, string>()

  get length(): number {
    return this.values.size
  }

  clear(): void {
    this.values.clear()
  }

  getItem(key: string): string | null {
    return this.values.get(key) ?? null
  }

  key(index: number): string | null {
    return Array.from(this.values.keys())[index] ?? null
  }

  removeItem(key: string): void {
    this.values.delete(key)
  }

  setItem(key: string, value: string): void {
    this.values.set(key, value)
  }
}

describe('pending Stop sidecar', () => {
  it('round-trips one operation per user and Thread and clears explicitly', () => {
    const storage = new MemoryStorage()
    const operation = {
      stopRequestId: 'stop-1',
      expectedVersion: '7',
      requestHeadEntryId: '9007199254740992',
      basisVersion: '7',
      controlId: '9007199254740993',
    }

    storePendingStop('u-1', 'thread-1', operation, storage)
    expect(loadPendingStop('u-1', 'thread-1', storage)).toEqual(operation)
    expect(loadPendingStop('u-2', 'thread-1', storage)).toBeNull()
    expect(loadPendingStop('u-1', 'thread-2', storage)).toBeNull()

    clearPendingStop('u-2', 'thread-1', storage)
    expect(loadPendingStop('u-1', 'thread-1', storage)).toEqual(operation)

    clearPendingStop('u-1', 'thread-1', storage)
    expect(loadPendingStop('u-1', 'thread-1', storage)).toBeNull()
  })

  it('fails closed and removes malformed data', () => {
    const storage = new MemoryStorage()
    storage.setItem(
      pendingStopStorageKey('u-1', 'thread-1'),
      '{"stopRequestId":"stop-1","expectedVersion":"7","requestHeadEntryId":"","basisVersion":"7"}',
    )

    expect(loadPendingStop('u-1', 'thread-1', storage)).toBeNull()
    expect(storage.getItem(pendingStopStorageKey('u-1', 'thread-1'))).toBeNull()
  })

  it('drops legacy or mixed turnId stop sidecars only and preserves unrelated stored entries', () => {
    const storage = new MemoryStorage()
    const draftKey = 'kk-studio.thread-drafts:unrelated'
    storage.setItem(draftKey, 'keep-draft')
    const base = {
      stopRequestId: 'stop-1',
      expectedVersion: '7',
      requestHeadEntryId: '9007199254740992',
      basisVersion: '7',
    }
    for (const legacy of [{ ...base, turnId: 'turn-1' }, { ...base, turnId: 'turn-1', controlId: 'control-1' }]) {
      storage.setItem(pendingStopStorageKey('u-1', 'thread-1'), JSON.stringify(legacy))
      expect(loadPendingStop('u-1', 'thread-1', storage)).toBeNull()
      expect(storage.getItem(pendingStopStorageKey('u-1', 'thread-1'))).toBeNull()
      expect(storage.getItem(draftKey)).toBe('keep-draft')
    }
  })
})
