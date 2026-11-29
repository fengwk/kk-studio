import { describe, expect, it, vi } from 'vitest'
import {
  buildSessionKey,
  onCanvasStorageError,
  openCanvasDatabase,
  resolveIdbFactory,
} from '@/features/canvas/canvas-local-store'
import { createMockIDBFactory } from '@/test-support/mock-idb'

describe('Canvas 本地持久化公共基座', () => {
  it('解析 IDBFactory：优先显式传入，其次 window.indexedDB，缺失时为 null', () => {
    const explicit = createMockIDBFactory()
    expect(resolveIdbFactory({ userId: 'user-1', viewSlot: 0, idbFactory: explicit })).toBe(explicit)

    const globalFactory = createMockIDBFactory()
    Object.defineProperty(window, 'indexedDB', { configurable: true, writable: true, value: globalFactory })
    expect(resolveIdbFactory()).toBe(globalFactory)

    Object.defineProperty(window, 'indexedDB', { configurable: true, writable: true, value: undefined })
    expect(resolveIdbFactory()).toBeNull()
  })

  it('打开数据库成功时执行升级回调、复用共享连接，并在 versionchange / close 后自动重开', async () => {
    const factory = createMockIDBFactory()
    const upgrade = vi.fn()
    const first = await openCanvasDatabase(factory, 'test-db', 1, upgrade)
    const second = await openCanvasDatabase(factory, 'test-db', 1, upgrade)
    expect(first).toBeTruthy()
    expect(second).toBe(first)
    expect(upgrade).toHaveBeenCalledTimes(1)
    expect(factory.openCount('test-db')).toBe(1)

    factory.fireVersionChange('test-db')
    expect(factory.liveConnectionCount('test-db')).toBe(0)
    const afterVersionChange = await openCanvasDatabase(factory, 'test-db', 1, upgrade)
    expect(afterVersionChange).not.toBe(first)
    expect(factory.openCount('test-db')).toBe(2)

    factory.fireClose('test-db')
    const afterClose = await openCanvasDatabase(factory, 'test-db', 1, upgrade)
    expect(afterClose).not.toBe(afterVersionChange)
    expect(factory.openCount('test-db')).toBe(3)
  })

  it('打开失败（同步抛异常 / 请求 error / blocked）时 reject、上报存储异常且不缓存失败连接', async () => {
    const onError = vi.fn()
    const unsubscribe = onCanvasStorageError(onError)

    const healthy = createMockIDBFactory()
    const blocked = createMockIDBFactory({ shouldBlockOpen: true })
    const openFailure = createMockIDBFactory({ shouldFailOpen: true })
    const open = vi.fn<IDBFactory['open']>()
      .mockImplementationOnce(() => {
        throw new Error('open threw')
      })
      .mockImplementationOnce((name, version) => openFailure.open(name, version))
      .mockImplementationOnce((name, version) => blocked.open(name, version))
      .mockImplementation((name, version) => healthy.open(name, version))
    const flakyFactory = { open } as unknown as IDBFactory

    await expect(openCanvasDatabase(flakyFactory, 'test-db', 1, () => undefined)).rejects.toThrow('open threw')
    await expect(openCanvasDatabase(flakyFactory, 'test-db', 1, () => undefined)).rejects.toThrow('Mock open error')
    await expect(openCanvasDatabase(flakyFactory, 'test-db', 1, () => undefined)).rejects.toThrow('blocked')
    expect(onError).toHaveBeenCalledTimes(3)

    const recovered = await openCanvasDatabase(flakyFactory, 'test-db', 1, () => undefined)
    expect(recovered).toBeTruthy()
    expect(await openCanvasDatabase(flakyFactory, 'test-db', 1, () => undefined)).toBe(recovered)
    expect(open).toHaveBeenCalledTimes(4)
    unsubscribe()
  })

  it('会话键包含登录身份、画布、view slot 与编辑会话，且不保留旧命名空间', () => {
    expect(buildSessionKey('user-1', 'canvas-1', 'tab-1', 0)).toBe('user-1:canvas-1/0:tab-1')
    expect(buildSessionKey('user-1', 'canvas-1', 'tab-1', 1)).toBe('user-1:canvas-1/1:tab-1')
    expect(buildSessionKey('user-1', 'canvas-1', 'tab-1', 0)).not.toBe('user-1:canvas-1:tab-1')
    expect(buildSessionKey('user-1', 'canvas-1', 'tab-1', 0)).not.toBe(buildSessionKey('user-1', 'canvas-1', 'tab-1', 1))
  })
})
