import { describe, expect, it } from 'vitest'
import { createBuiltinExecution } from '@/shared/api/contracts/ai-runtime'
import {
  boundPendingStorageKey,
  clearBoundPendingMessage,
  loadBoundPendingMessage,
  saveBoundPendingMessage,
  samePendingRequestIdentity,
  type BoundPendingMessage,
} from './pending-request-store'

function memoryStorage(): Storage {
  const store = new Map<string, string>()
  return {
    getItem: (key: string) => store.get(key) ?? null,
    setItem: (key: string, value: string) => store.set(key, value),
    removeItem: (key: string) => { store.delete(key) },
    clear: () => store.clear(),
    key: (index: number) => Array.from(store.keys())[index] ?? null,
    get length() {
      return store.size
    },
  }
}

describe('pending-request-store', () => {
  const userId = 'u-alice'
  const otherUserId = 'u-bob'
  const threadId = '11111111-2222-4333-8444-555555555555'

  const boundPendingMessage: BoundPendingMessage = {
    threadId,
    turnRequest: {
      expectedHeadEntryId: 'head-1',
      agentId: 'agent-1',
      contents: [{ type: 'TEXT', text: 'bound message content' }],
    },
    idempotencyKey: 'turn-idempotency-1',
    targetDraft: {
      agentId: 'agent-1',
      execution: createBuiltinExecution('11111111-1111-4111-8111-111111111111', 'default', 'MiniMax'),
      yoloEnabled: false,
    },
    localDraft: [
      { partId: 'part-2', type: 'text', text: 'bound message content' },
    ],
    unknownOutcome: true,
  }

  it('bound message 槽位独立持久化、跨用户隔离、冲突防护与 unknown 重放恢复', () => {
    const storage = memoryStorage()
    saveBoundPendingMessage(userId, threadId, boundPendingMessage, storage)

    const loaded = loadBoundPendingMessage(userId, threadId, storage)
    expect(loaded).toEqual(boundPendingMessage)
    // 不同用户之间互不可见、互不冲突、互不清除
    expect(loadBoundPendingMessage(otherUserId, threadId, storage)).toBeNull()

    // 禁止同一用户不同 request 身份覆盖既有未决记录
    const conflictingBound: BoundPendingMessage = {
      ...boundPendingMessage,
      idempotencyKey: 'turn-idempotency-conflict',
      turnRequest: {
        expectedHeadEntryId: 'head-1',
        agentId: 'agent-1',
        contents: [{ type: 'TEXT', text: 'other' }],
      },
    }
    expect(() => saveBoundPendingMessage(userId, threadId, conflictingBound, storage)).toThrow(
      /Conflict: another pending message exists for this thread/,
    )
    expect(() => saveBoundPendingMessage(otherUserId, threadId, conflictingBound, storage)).not.toThrow()
    expect(loadBoundPendingMessage(otherUserId, threadId, storage)).toEqual(conflictingBound)

    // 刷新时未标 unknownOutcome 的记录自动补齐 unknownOutcome: true
    const unacknowledged: BoundPendingMessage = {
      ...boundPendingMessage,
      unknownOutcome: false,
    }
    storage.setItem(boundPendingStorageKey(userId, threadId), JSON.stringify(unacknowledged))
    const recovered = loadBoundPendingMessage(userId, threadId, storage)
    expect(recovered?.unknownOutcome).toBe(true)

    // 清除时比对 matchingRequest 且不影响其他用户
    expect(clearBoundPendingMessage(userId, threadId, conflictingBound.idempotencyKey, storage)).toBe(false)
    expect(loadBoundPendingMessage(userId, threadId, storage)).not.toBeNull()

    expect(clearBoundPendingMessage(userId, threadId, boundPendingMessage.idempotencyKey, storage)).toBe(true)
    expect(loadBoundPendingMessage(userId, threadId, storage)).toBeNull()
    expect(loadBoundPendingMessage(otherUserId, threadId, storage)).toEqual(conflictingBound)
  })

  it('recovers frozen Local and builtin overrides and rejects old shapes', () => {
    const storage = memoryStorage()
    const pending: BoundPendingMessage = {
      ...boundPendingMessage,
      turnRequest: {
        expectedHeadEntryId: 'head-1', agentId: 'agent-1',
        contents: [{ type: 'TEXT', text: 'bound message content' }],
        modelOverride: { type: 'LOCAL', effort: 'high' },
      },
    }
    saveBoundPendingMessage(userId, threadId, pending, storage)
    expect(loadBoundPendingMessage(userId, threadId, storage)).toEqual(pending)

    const key = boundPendingStorageKey(userId, threadId)
    const builtinPending: BoundPendingMessage = {
      ...boundPendingMessage,
      idempotencyKey: 'turn-idempotency-builtin',
      turnRequest: {
        expectedHeadEntryId: 'head-1', agentId: 'agent-1',
        contents: [{ type: 'TEXT', text: 'bound message content' }],
        modelOverride: { type: 'BUILTIN', modelId: '11111111-1111-4111-8111-111111111111', variant: 'high' },
      },
    }
    storage.setItem(key, JSON.stringify(builtinPending))
    expect(loadBoundPendingMessage(userId, threadId, storage)).toEqual(builtinPending)

    storage.setItem(key, JSON.stringify({
      ...pending,
      turnRequest: { ...pending.turnRequest, modelOverride: { type: 'BUILTIN', modelName: 'MiniMax' } },
    }))
    expect(loadBoundPendingMessage(userId, threadId, storage)).toBeNull()
    expect(storage.getItem(key)).toBeNull()

    storage.setItem(key, JSON.stringify({
      ...pending,
      targetDraft: { agentName: 'assistant', execution: null, yoloEnabled: false },
    }))
    expect(loadBoundPendingMessage(userId, threadId, storage)).toBeNull()
    expect(storage.getItem(key)).toBeNull()
  })

  it('同一 pending 请求禁止重复拥有 / 重复持久化验证', () => {
    const storage = memoryStorage()

    // 1. 同一 bound pending 请求重复保存同一 identity 是幂等的
    saveBoundPendingMessage(userId, threadId, boundPendingMessage, storage)
    expect(() => saveBoundPendingMessage(userId, threadId, boundPendingMessage, storage)).not.toThrow()

    // 2. 但异请求身份必须抛出 Conflict 错误
    const anotherRequest: BoundPendingMessage = {
      ...boundPendingMessage,
      idempotencyKey: 'turn-idempotency-2',
    }
    expect(() => saveBoundPendingMessage(userId, threadId, anotherRequest, storage)).toThrow(/Conflict/)

  })

  it('matches pending turns by their idempotency key', () => {
    expect(samePendingRequestIdentity('turn-1', 'turn-1')).toBe(true)
    expect(samePendingRequestIdentity('turn-1', 'turn-2')).toBe(false)
  })

  it('bound message 边界校验、损坏清理与回读验证', () => {
    const storage = memoryStorage()

    // 1. userId / threadId 为空或非法 shape
    expect(() => saveBoundPendingMessage('', threadId, boundPendingMessage, storage)).toThrow(/userId is required/)
    expect(() => saveBoundPendingMessage(userId, '', boundPendingMessage, storage)).toThrow(/threadId is required/)
    expect(() => saveBoundPendingMessage(userId, threadId, {} as unknown as BoundPendingMessage, storage)).toThrow(/Invalid bound pending message shape/)

    // 2. loadBoundPendingMessage 遇到非法 JSON 或不匹配数据自动清理
    const key = boundPendingStorageKey(userId, threadId)
    storage.setItem(key, JSON.stringify({ invalid: 'shape', threadId }))
    expect(loadBoundPendingMessage(userId, threadId, storage)).toBeNull()
    expect(storage.getItem(key)).toBeNull()

    // 3. 回读校验失败防护
    const faultyStorage: Storage = {
      ...storage,
      getItem: (k: string) => {
        if (k === key) return 'tampered'
        return storage.getItem(k)
      },
    }
    expect(() => saveBoundPendingMessage(userId, threadId, boundPendingMessage, faultyStorage)).toThrow(
      /Persistence verification failed/,
    )

    // 4. clear 遇到坏数据或存储异常
    storage.setItem(key, 'bad-json')
    expect(clearBoundPendingMessage(userId, threadId, boundPendingMessage.idempotencyKey, storage)).toBe(true)
    // key 不存在时 clear 匹配请求直接返回 true
    expect(clearBoundPendingMessage(userId, 'non-existent-thread', boundPendingMessage.idempotencyKey, storage)).toBe(true)

    const throwingStorage: Storage = {
      getItem: () => { throw new Error('SecurityError') },
      setItem: () => { throw new Error('SecurityError') },
      removeItem: () => { throw new Error('SecurityError') },
      clear: () => {},
      key: () => null,
      length: 0,
    }
    expect(clearBoundPendingMessage(userId, threadId, undefined, throwingStorage)).toBe(false)
  })

  it('默认 globalThis.localStorage 路径与空键防线', () => {
    localStorage.clear()

    // 默认 storage 路径
    saveBoundPendingMessage(userId, threadId, boundPendingMessage)
    expect(loadBoundPendingMessage(userId, threadId)).not.toBeNull()
    expect(clearBoundPendingMessage(userId, threadId)).toBe(true)

    // 空 userId / threadId
    expect(loadBoundPendingMessage('', threadId)).toBeNull()
    expect(loadBoundPendingMessage(userId, '')).toBeNull()
    expect(clearBoundPendingMessage('', threadId)).toBe(true)
    expect(clearBoundPendingMessage(userId, '')).toBe(true)

  })

  it('localStorage getter 抛安全异常时安全返回 false 或 null，绝不向外 throw', () => {
    const originalDescriptor = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
    try {
      Object.defineProperty(globalThis, 'localStorage', {
        get() {
          throw new DOMException('The operation is insecure', 'SecurityError')
        },
        configurable: true,
      })

      // 不传 storage 参数调用，resolveStorage 必须在内部安全兜底并返回 false / null / unavailable
      expect(loadBoundPendingMessage(userId, threadId)).toBeNull()
      expect(clearBoundPendingMessage(userId, threadId)).toBe(true)
      expect(() => saveBoundPendingMessage(userId, threadId, boundPendingMessage)).toThrow(/Storage is unavailable/)
    } finally {
      if (originalDescriptor) {
        Object.defineProperty(globalThis, 'localStorage', originalDescriptor)
      }
    }
  })
})
