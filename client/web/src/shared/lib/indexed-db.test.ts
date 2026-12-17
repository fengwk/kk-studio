import { describe, expect, it, vi } from 'vitest'

import { openSharedDatabase } from '@/shared/lib/indexed-db'
import { createMockIDBFactory } from '@/test-support/mock-idb'

const DB = 'test-db'

function upgrade(db: IDBDatabase): void {
  if (!db.objectStoreNames.contains('items')) {
    db.createObjectStore('items', { keyPath: 'id' })
  }
}

describe('openSharedDatabase', () => {
  it('reuses one lazily opened connection per database', async () => {
    // 测试意图：多次读写复用同一连接，不为每次操作新开连接。
    const factory = createMockIDBFactory()
    const upgradeSpy = vi.fn(upgrade)

    const [first, second] = await Promise.all([
      openSharedDatabase(factory, DB, 1, upgradeSpy),
      openSharedDatabase(factory, DB, 1, upgradeSpy),
    ])
    const third = await openSharedDatabase(factory, DB, 1, upgradeSpy)

    expect(second).toBe(first)
    expect(third).toBe(first)
    expect(factory.openCount(DB)).toBe(1)
    expect(upgradeSpy).toHaveBeenCalledTimes(1)
  })

  it('closes the connection on versionchange and reopens on next use', async () => {
    // 测试意图：其他标签页升级版本时立即释放连接，不阻塞对方；之后的调用重新打开。
    const factory = createMockIDBFactory()
    const stale = await openSharedDatabase(factory, DB, 1, upgrade)

    factory.fireVersionChange(DB)

    expect(factory.liveConnectionCount(DB)).toBe(0)
    expect(() => stale.transaction('items', 'readonly')).toThrow()
    const reopened = await openSharedDatabase(factory, DB, 1, upgrade)
    expect(reopened).not.toBe(stale)
    expect(factory.openCount(DB)).toBe(2)
    expect(factory.liveConnectionCount(DB)).toBe(1)
  })

  it('reopens after the browser closes the connection unexpectedly', async () => {
    const factory = createMockIDBFactory()
    const closed = await openSharedDatabase(factory, DB, 1, upgrade)

    factory.fireClose(DB)

    const reopened = await openSharedDatabase(factory, DB, 1, upgrade)
    expect(reopened).not.toBe(closed)
    expect(factory.openCount(DB)).toBe(2)
  })

  it('does not cache a failed open', async () => {
    // 测试意图：打开失败（请求 error 或同步抛错）只影响本次调用，下一次调用重新打开。
    const healthy = createMockIDBFactory()
    const failing = createMockIDBFactory({ shouldFailOpen: true })
    const open = vi.fn<IDBFactory['open']>()
      .mockImplementationOnce((name, version) => failing.open(name, version))
      .mockImplementationOnce(() => {
        throw new Error('open threw')
      })
      .mockImplementation((name, version) => healthy.open(name, version))
    const factory = { open } as unknown as IDBFactory

    await expect(openSharedDatabase(factory, DB, 1, upgrade)).rejects.toThrow('Mock open error')
    await expect(openSharedDatabase(factory, DB, 1, upgrade)).rejects.toThrow('open threw')
    const db = await openSharedDatabase(factory, DB, 1, upgrade)

    expect(db).toBeTruthy()
    expect(await openSharedDatabase(factory, DB, 1, upgrade)).toBe(db)
    expect(open).toHaveBeenCalledTimes(3)
  })

  it('does not cache upgrade error or aborted upgrade transaction and allows retry', async () => {
    // 测试意图：升级回调抛错或升级事务中止均不得缓存失败 Promise，也不得遗留打开的连接；下次调用可重试成功。
    const aborted = createMockIDBFactory({ shouldAbortUpgrade: true })
    const healthy = createMockIDBFactory()
    const open = vi.fn<IDBFactory['open']>()
      .mockImplementationOnce((name, version) => healthy.open(name, version))
      .mockImplementationOnce((name, version) => aborted.open(name, version))
      .mockImplementation((name, version) => healthy.open(name, version))
    const factory = { open } as unknown as IDBFactory

    await expect(openSharedDatabase(factory, DB, 1, () => {
      throw new Error('upgrade blew up')
    })).rejects.toThrow('upgrade blew up')
    expect(healthy.liveConnectionCount(DB)).toBe(0)

    await expect(openSharedDatabase(factory, DB, 1, upgrade)).rejects.toThrow('Mock upgrade transaction aborted')
    expect(aborted.liveConnectionCount(DB)).toBe(0)

    const db = await openSharedDatabase(factory, DB, 1, upgrade)
    expect(db.objectStoreNames.contains('items')).toBe(true)
    expect(healthy.liveConnectionCount(DB)).toBe(1)
    expect(open).toHaveBeenCalledTimes(3)
  })

  it('does not cache blocked open and closes a late-arriving connection', async () => {
    // 测试意图：open 触发 blocked 时立即失败且不缓存以便重试；若该旧请求后续意外完成，必须立刻关闭以免泄露连接。
    const healthy = createMockIDBFactory()
    const lateClose = vi.fn()
    const blockedReq: {
      result: { close: () => void }
      error: Error | null
      onsuccess: (() => void) | null
      onerror: (() => void) | null
      onupgradeneeded: (() => void) | null
      onblocked: (() => void) | null
      transaction: IDBTransaction | null
    } = {
      result: { close: lateClose },
      error: null,
      onsuccess: null,
      onerror: null,
      onupgradeneeded: null,
      onblocked: null,
      transaction: null,
    }
    const open = vi.fn<IDBFactory['open']>()
      .mockImplementationOnce(() => {
        setTimeout(() => {
          blockedReq.onblocked?.()
        }, 0)
        return blockedReq as unknown as IDBOpenDBRequest
      })
      .mockImplementation((name, version) => healthy.open(name, version))
    const factory = { open } as unknown as IDBFactory

    await expect(openSharedDatabase(factory, DB, 1, upgrade)).rejects.toThrow('blocked')

    // 模拟原 blocked 请求随后迟到触发 onsuccess：必须立即关闭，不能泄露孤儿连接。
    blockedReq.onsuccess?.()
    expect(lateClose).toHaveBeenCalledTimes(1)

    const db = await openSharedDatabase(factory, DB, 1, upgrade)
    expect(db).toBeTruthy()
    expect(await openSharedDatabase(factory, DB, 1, upgrade)).toBe(db)
    expect(open).toHaveBeenCalledTimes(2)
  })

  it('ignores a stale connection close after a newer connection is cached', async () => {
    // 测试意图：旧连接被替换后才触发的 onclose 不得误删新连接缓存。
    const factory = createMockIDBFactory()
    const first = await openSharedDatabase(factory, DB, 1, upgrade)
    factory.fireVersionChange(DB)

    const second = await openSharedDatabase(factory, DB, 1, upgrade)
    first.onclose?.call(first, {} as Event)

    expect(await openSharedDatabase(factory, DB, 1, upgrade)).toBe(second)
    expect(factory.openCount(DB)).toBe(2)
  })

  it('keeps connections of different databases independent', async () => {
    // 测试意图：按用户划分的库各自持有连接，一个库的 versionchange 不影响另一个库。
    const factory = createMockIDBFactory()
    const alice = await openSharedDatabase(factory, 'db:alice', 1, upgrade)
    const bob = await openSharedDatabase(factory, 'db:bob', 1, upgrade)
    expect(bob).not.toBe(alice)

    factory.fireVersionChange('db:alice')

    expect(await openSharedDatabase(factory, 'db:bob', 1, upgrade)).toBe(bob)
    expect(factory.openCount('db:bob')).toBe(1)
    expect(factory.liveConnectionCount('db:bob')).toBe(1)
  })
})
