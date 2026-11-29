import { describe, expect, it, vi } from 'vitest'
import { createMockIDBFactory } from '@/test-support/mock-idb'
import {
  buildPendingOperation,
  createCanvasOperationStore,
  deleteCanvasOperation,
  loadCanvasOperations,
  resetCanvasOperationStorage,
  saveCanvasOperation,
  type CanvasPendingOperation,
} from '@/features/canvas/canvas-operation-storage'
import {
  CanvasStorageUnavailableError,
  onCanvasStorageError,
} from '@/features/canvas/canvas-local-store'
import {
  handlePageshow,
  resetEditingSessionForTests,
} from '@/features/canvas/canvas-editing-session'
import type { CanvasCommandDTO } from '@/shared/api/generated/contracts'

const CANVAS_ID = '8d3b8a2e-4b9f-4c5d-9e6f-1a2b3c4d5e6f'
const NODE_ID = 'c9e3b7f1-2a4d-4e6f-8a9b-0c1d2e3f4a5b'
const KEY_1: string = '11111111-1111-4000-8000-000000000001'
const KEY_2: string = '22222222-2222-4000-8000-000000000002'
const KEY_LATER: string = '33333333-3333-4000-8000-000000000003'
const KEY_EARLIER: string = '44444444-4444-4000-8000-000000000004'
const KEY_PERSISTED_1: string = '55555555-5555-4000-8000-000000000005'
const KEY_PERSISTED_2: string = '66666666-6666-4000-8000-000000000006'

function renameCommand(name: string): CanvasCommandDTO {
  return { type: 'RENAME_NODE', nodeId: NODE_ID, expectedName: 'before', name }
}

function operation(
  sequence: number,
  idempotencyKey: string,
  name: string,
  viewSlot: number,
  editingSessionId = 'tab-1',
): CanvasPendingOperation {
  return buildPendingOperation({
    canvasId: CANVAS_ID,
    viewSlot,
    userId: 'user-1',
    editingSessionId,
    idempotencyKey,
    commands: [renameCommand(name)],
    ack: [{ nodeId: NODE_ID, field: 'text', generation: sequence }],
    sequence,
    createdAt: 1_700_000_000_000 + sequence,
  })
}

describe('Canvas 待确认操作持久化 (operation store)', () => {
  it('按冻结顺序持久化与加载，并与草稿记录完全分离', async () => {
    const idbFactory = createMockIDBFactory()
    await saveCanvasOperation(operation(2, KEY_2, 'second', 0), {
      viewSlot: 0,
      idbFactory,
      userId: 'user-1',
      editingSessionId: 'tab-1',
    })
    await saveCanvasOperation(operation(1, KEY_1, 'first', 0), {
      viewSlot: 0,
      idbFactory,
      userId: 'user-1',
      editingSessionId: 'tab-1',
    })

    const loaded = await loadCanvasOperations(CANVAS_ID, {
      viewSlot: 0,
      idbFactory,
      userId: 'user-1',
      editingSessionId: 'tab-1',
    })

    // 与写入顺序无关，严格按 sequence 升序恢复，保证重放顺序确定。
    expect(loaded.map((item) => item.idempotencyKey)).toEqual([KEY_1, KEY_2])
    expect(loaded[0]?.commands).toEqual([renameCommand('first')])
    expect(loaded[0]?.ack).toEqual([{ nodeId: NODE_ID, field: 'text', generation: 1 }])
  })

  it('删除单个待确认操作后恢复结果为空', async () => {
    const idbFactory = createMockIDBFactory()
    const saved = operation(1, KEY_1, 'first', 0)
    await saveCanvasOperation(saved, { viewSlot: 0, idbFactory, userId: 'user-1', editingSessionId: 'tab-1' })
    await deleteCanvasOperation(saved.id, { viewSlot: 0, idbFactory, userId: 'user-1', editingSessionId: 'tab-1' })

    const loaded = await loadCanvasOperations(CANVAS_ID, {
      viewSlot: 0,
      idbFactory,
      userId: 'user-1',
      editingSessionId: 'tab-1',
    })
    expect(loaded).toHaveLength(0)
  })

  it('不同编辑会话（标签页）严格隔离待确认操作', async () => {
    const idbFactory = createMockIDBFactory()
    await saveCanvasOperation(operation(1, KEY_1, 'first', 0, 'tab-1'), {
      viewSlot: 0,
      idbFactory,
      userId: 'user-1',
      editingSessionId: 'tab-1',
    })

    const otherTab = await loadCanvasOperations(CANVAS_ID, {
      viewSlot: 0,
      idbFactory,
      userId: 'user-1',
      editingSessionId: 'tab-2',
    })
    expect(otherTab).toHaveLength(0)
  })

  it('不同 view slot 严格隔离待确认操作', async () => {
    const idbFactory = createMockIDBFactory()
    const saved = operation(1, KEY_1, 'first', 0, 'tab-1')
    await saveCanvasOperation(saved, { viewSlot: 0, idbFactory, userId: 'user-1', editingSessionId: 'tab-1' })

    expect(await loadCanvasOperations(CANVAS_ID, { viewSlot: 0, idbFactory, userId: 'user-1', editingSessionId: 'tab-1' }))
      .toEqual([saved])
    expect(await loadCanvasOperations(CANVAS_ID, { viewSlot: 1, idbFactory, userId: 'user-1', editingSessionId: 'tab-1' }))
      .toEqual([])
  })

  it('复用共享连接并在 versionchange / close 后自动重开', async () => {
    // 测试意图：待确认操作库共享单连接；收到 versionchange 或浏览器关闭后释放并自动重开，已存记录不丢失。
    const idbFactory = createMockIDBFactory()
    const scoped = { viewSlot: 0, idbFactory, userId: 'user-1', editingSessionId: 'tab-1' }
    const saved = operation(1, KEY_1, 'first', 0, 'tab-1')

    await saveCanvasOperation(saved, scoped)
    await loadCanvasOperations(CANVAS_ID, scoped)
    expect(idbFactory.openCount('kk-studio.canvas.operations')).toBe(1)

    idbFactory.fireVersionChange('kk-studio.canvas.operations')
    expect(idbFactory.liveConnectionCount('kk-studio.canvas.operations')).toBe(0)
    expect(await loadCanvasOperations(CANVAS_ID, scoped)).toEqual([saved])
    expect(idbFactory.openCount('kk-studio.canvas.operations')).toBe(2)

    idbFactory.fireClose('kk-studio.canvas.operations')
    await deleteCanvasOperation(saved.id, scoped)
    expect(await loadCanvasOperations(CANVAS_ID, scoped)).toEqual([])
    expect(idbFactory.openCount('kk-studio.canvas.operations')).toBe(3)
  })

  it('事务 abort 时 reject 并上报存储异常，绝不假装落盘成功', async () => {
    const idbFactory = createMockIDBFactory({ shouldAbortTransaction: true })
    const onError = vi.fn()
    const unsubscribe = onCanvasStorageError(onError)

    await expect(saveCanvasOperation(operation(1, KEY_1, 'first', 0), {
      viewSlot: 0,
      idbFactory,
      userId: 'user-1',
      editingSessionId: 'tab-1',
    })).rejects.toThrow()

    expect(onError).toHaveBeenCalled()
    unsubscribe()
  })

  it('IndexedDB 不可用时明确 reject 并告警，绝不让调用方误以为已落盘', async () => {
    Object.defineProperty(window, 'indexedDB', { configurable: true, writable: true, value: undefined })
    resetCanvasOperationStorage()
    const onError = vi.fn()
    const unsubscribe = onCanvasStorageError(onError)

    await expect(saveCanvasOperation(operation(1, KEY_1, 'first', 0), {
      viewSlot: 0,
      userId: 'user-1',
      editingSessionId: 'tab-1',
    })).rejects.toMatchObject({ name: 'CanvasStorageUnavailableError' })

    // 同一会话内只告警一次，避免刷屏。
    await expect(loadCanvasOperations(CANVAS_ID, {
      viewSlot: 0,
      userId: 'user-1',
      editingSessionId: 'tab-1',
    })).rejects.toMatchObject({ name: 'CanvasStorageUnavailableError' })

    expect(onError).toHaveBeenCalledTimes(1)
    expect((onError.mock.calls[0]?.[0] as Error).name).toBe('CanvasStorageUnavailableError')
    unsubscribe()
  })

  it('打开 / 读取 / 删除失败时 reject 并上报，删除在不可用时为幂等空操作', async () => {
    const onError = vi.fn()
    const unsubscribe = onCanvasStorageError(onError)

    const openFailure = createMockIDBFactory({ shouldFailOpen: true })
    await expect(saveCanvasOperation(operation(1, KEY_1, 'first', 0), {
      idbFactory: openFailure,
      viewSlot: 0,
      userId: 'user-1',
      editingSessionId: 'tab-1',
    })).rejects.toThrow()
    await expect(loadCanvasOperations(CANVAS_ID, {
      idbFactory: openFailure,
      viewSlot: 0,
      userId: 'user-1',
      editingSessionId: 'tab-1',
    })).rejects.toThrow()
    expect(onError).toHaveBeenCalled()

    const readFailure = createMockIDBFactory({ shouldFailGetAll: true })
    await expect(loadCanvasOperations(CANVAS_ID, {
      idbFactory: readFailure,
      viewSlot: 0,
      userId: 'user-1',
      editingSessionId: 'tab-1',
    })).rejects.toThrow()

    const deleteFailure = createMockIDBFactory({ shouldFailDelete: true })
    await expect(deleteCanvasOperation('missing-id', {
      idbFactory: deleteFailure,
      viewSlot: 0,
      userId: 'user-1',
      editingSessionId: 'tab-1',
    })).rejects.toThrow()

    // 不可用时没有可落盘内容，删除是幂等空操作。
    Object.defineProperty(window, 'indexedDB', { configurable: true, writable: true, value: undefined })
    await expect(deleteCanvasOperation('missing-id', {
      viewSlot: 0,
      userId: 'user-1',
      editingSessionId: 'tab-1',
    })).resolves.toBeUndefined()
    unsubscribe()
  })

  it('事务 error / abort、事务创建失败与提交失败都 reject 并上报', async () => {
    const onError = vi.fn()
    const unsubscribe = onCanvasStorageError(onError)
    const scoped = { viewSlot: 0, userId: 'user-1', editingSessionId: 'tab-1' }

    const txError = createMockIDBFactory({ shouldFailTransaction: true })
    await expect(saveCanvasOperation(operation(1, KEY_1, 'first', 0), { ...scoped, idbFactory: txError }))
      .rejects.toThrow()
    await expect(deleteCanvasOperation('op-1', { ...scoped, idbFactory: txError })).rejects.toThrow()
    await loadCanvasOperations(CANVAS_ID, { ...scoped, idbFactory: txError })

    const abortFactory = createMockIDBFactory({ shouldAbortTransaction: true })
    await expect(deleteCanvasOperation('op-1', { ...scoped, idbFactory: abortFactory })).rejects.toThrow()

    const createFailure = createMockIDBFactory({ shouldFailTransactionCreate: true })
    await expect(saveCanvasOperation(operation(1, KEY_1, 'first', 0), { ...scoped, idbFactory: createFailure }))
      .rejects.toThrow()
    await expect(deleteCanvasOperation('op-1', { ...scoped, idbFactory: createFailure })).rejects.toThrow()
    await expect(loadCanvasOperations(CANVAS_ID, { ...scoped, idbFactory: createFailure })).rejects.toThrow()

    const putFailure = createMockIDBFactory({ shouldFailRequest: true })
    await expect(saveCanvasOperation(operation(1, KEY_1, 'first', 0), { ...scoped, idbFactory: putFailure }))
      .rejects.toThrow()

    expect(onError).toHaveBeenCalled()
    await new Promise((resolve) => setTimeout(resolve, 30))
    unsubscribe()
  })

  it('sequence 相同时按 createdAt 稳定排序，未显式指定 ack 时为空数组', async () => {
    const idbFactory = createMockIDBFactory()
    const scoped = { viewSlot: 0, idbFactory, userId: 'user-1', editingSessionId: 'tab-1' }

    const later = buildPendingOperation({
      canvasId: CANVAS_ID,
      viewSlot: 0,
      userId: 'user-1',
      editingSessionId: 'tab-1',
      idempotencyKey: KEY_LATER,
      commands: [renameCommand('later')],
      sequence: 1,
      createdAt: 300,
    })
    const earlier = buildPendingOperation({
      canvasId: CANVAS_ID,
      viewSlot: 0,
      userId: 'user-1',
      editingSessionId: 'tab-1',
      idempotencyKey: KEY_EARLIER,
      commands: [renameCommand('earlier')],
      sequence: 1,
      createdAt: 100,
    })

    await saveCanvasOperation(later, scoped)
    await saveCanvasOperation(earlier, scoped)

    const loaded = await loadCanvasOperations(CANVAS_ID, scoped)
    expect(loaded.map((item) => item.createdAt)).toEqual([100, 300])
    expect(loaded[0]?.ack).toEqual([])
  })

  it('未知字段不影响读取与重放', async () => {
    const idbFactory = createMockIDBFactory()
    const scoped = { viewSlot: 0, idbFactory, userId: 'user-1', editingSessionId: 'tab-1' }
    const recordWithUnknownFields = {
      id: `user-1:${CANVAS_ID}/0:tab-1:record-key`,
      userId: 'user-1',
      canvasId: CANVAS_ID,
      editingSessionId: 'tab-1',
      sessionKey: `user-1:${CANVAS_ID}/0:tab-1`,
      idempotencyKey: 'record-key',
      commands: [renameCommand('node-1')],
      unknownExtraField: 'ignored-value',
      ack: [{ nodeId: NODE_ID, field: 'name', generation: 1 }],
      sequence: 1,
      createdAt: 1_700_000_000_000,
    } as unknown as CanvasPendingOperation
    await saveCanvasOperation(recordWithUnknownFields, scoped)

    const loaded = await loadCanvasOperations(CANVAS_ID, scoped)
    expect(loaded).toHaveLength(1)
    expect(loaded[0]?.idempotencyKey).toBe('record-key')
    expect(loaded[0]?.commands).toEqual([renameCommand('node-1')])
    expect(loaded[0]?.ack).toEqual([{ nodeId: NODE_ID, field: 'name', generation: 1 }])
    expect(loaded[0]?.sequence).toBe(1)
  })

  it('I10: sessionReloading 期间 operation store 各入口（save/remove/list）全部 fail-closed 拒写，且不污染已持久化的其他 session 记录', async () => {
    // 测试意图：bfcache 重载时存储入口全部拒绝，并保留原会话已存记录。
    resetEditingSessionForTests()
    const idbFactory = createMockIDBFactory()
    const validOp = operation(1, KEY_PERSISTED_1, 'initial-state', 0, 'tab-1')

    // 1. 在正常状态下预先写入一条合法记录
    await saveCanvasOperation(validOp, { viewSlot: 0, idbFactory, userId: 'user-1', editingSessionId: 'tab-1' })
    const initialList = await loadCanvasOperations(CANVAS_ID, {
      viewSlot: 0,
      idbFactory,
      userId: 'user-1',
      editingSessionId: 'tab-1',
    })
    expect(initialList).toHaveLength(1)
    expect(initialList[0].idempotencyKey).toBe(KEY_PERSISTED_1)

    // 2. 在正常状态下创建 store 实例
    const store = createCanvasOperationStore(CANVAS_ID, {
      viewSlot: 0,
      idbFactory,
      userId: 'user-1',
      editingSessionId: 'tab-1',
    })

    // 3. 模拟 bfcache 冲突触发 sessionReloading = true
    const OWNER_STORAGE_KEY = 'kk-studio.canvas.editingSessionOwner'
    const SESSION_STORAGE_KEY = 'kk-studio.canvas.editingSessionId'
    window.sessionStorage.setItem(SESSION_STORAGE_KEY, 'tab-1')
    window.localStorage.setItem(
      OWNER_STORAGE_KEY,
      JSON.stringify({ 'tab-1': { pageId: 'another-live-page', at: Date.now() } }),
    )
    Object.defineProperty(window, 'location', {
      configurable: true,
      writable: true,
      value: { ...window.location, reload: vi.fn() },
    })
    handlePageshow({ persisted: true })

    // 4. 测试已建 store 调用 save/remove/list 均拒绝
    const newOp = operation(2, KEY_PERSISTED_2, 'polluting-state', 0, 'tab-1')

    await expect(store.save(newOp)).rejects.toThrow(CanvasStorageUnavailableError)
    await expect(store.remove(validOp.id)).rejects.toThrow(CanvasStorageUnavailableError)
    await expect(store.list()).rejects.toThrow(CanvasStorageUnavailableError)

    // 5. 测试 sessionReloading 期间新建 store 亦直接拒创
    expect(() =>
      createCanvasOperationStore(CANVAS_ID, {
        viewSlot: 0,
        idbFactory,
        userId: 'user-1',
        editingSessionId: 'tab-1',
      }),
    ).toThrow(CanvasStorageUnavailableError)

    // 6. 测试独立函数 saveCanvasOperation / deleteCanvasOperation / loadCanvasOperations 亦全部 fail-closed
    await expect(saveCanvasOperation(newOp, { viewSlot: 0, idbFactory, userId: 'user-1', editingSessionId: 'tab-1' }))
      .rejects.toThrow(CanvasStorageUnavailableError)
    await expect(deleteCanvasOperation(validOp.id, { viewSlot: 0, idbFactory, userId: 'user-1', editingSessionId: 'tab-1' }))
      .rejects.toThrow(CanvasStorageUnavailableError)
    await expect(loadCanvasOperations(CANVAS_ID, { viewSlot: 0, idbFactory, userId: 'user-1', editingSessionId: 'tab-1' }))
      .rejects.toThrow(CanvasStorageUnavailableError)

    // 7. 恢复会话后验证旧记录未被污染或误删除
    resetEditingSessionForTests()
    const verifyList = await loadCanvasOperations(CANVAS_ID, {
      viewSlot: 0,
      idbFactory,
      userId: 'user-1',
      editingSessionId: 'tab-1',
    })
    expect(verifyList).toHaveLength(1)
    expect(verifyList[0].idempotencyKey).toBe(KEY_PERSISTED_1)
    expect(verifyList[0].commands).toEqual([renameCommand('initial-state')])
  })
})
