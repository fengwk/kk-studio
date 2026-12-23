import { useState } from 'react'
import { act, renderHook, waitFor } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import {
  isNodeDirty,
  overlayNodeWithDraft,
  removeDraftField,
  type CanvasNodeDraft,
} from '@/features/canvas/canvas-drafts'
import { useCanvasScope } from '@/features/canvas/canvas-controller-scope'
import { createInitialCanvasState } from '@/features/canvas/canvas-local-state'
import {
  ackCanvasDrafts,
  deleteCanvasDraft,
  loadCanvasDrafts,
  saveCanvasDraft,
} from '@/features/canvas/canvas-draft-storage'
import { onCanvasStorageError } from '@/features/canvas/canvas-local-store'
import { useCanvasDraftPersistence } from '@/features/canvas/useCanvasDraftPersistence'
import { createMockIDBFactory } from '@/test-support/mock-idb'
import type { ResourceNode } from '@/features/canvas/domain'

const CANVAS_ID = '8d3b8a2e-4b9f-4c5d-9e6f-1a2b3c4d5e6f'
const NODE_A = 'aaaaaaaa-1111-4111-8111-111111111111'
const NODE_B = 'aaaaaaaa-2222-4222-8222-222222222222'
const USER_ID = 'user-1'

function sampleNode(id: string): ResourceNode {
  return {
    id,
    canvasId: CANVAS_ID,
    name: 'Sample Node',
    transform: { x: 10, y: 20, width: 320, height: 260 },
    groupId: null,
    resources: [{
      id: 'res-1',
      canvasId: CANVAS_ID,
      ownerNodeId: id,
      resourceIndex: 0,
      blobId: null,
      name: 'text.md',
      textContent: 'original text',
      kind: 'TEXT',
      mediaType: 'text/markdown',
      sizeBytes: null,
      width: null,
      height: null,
      durationMs: null,
      createdAt: 1786291200000,
    }],
    function: null,
    run: null,
  }
}

describe('Canvas Drafts & IndexedDB Architecture', () => {
  it('saves and loads drafts with editing baseline across sessions', async () => {
    const idbFactory = createMockIDBFactory()
    const draft: CanvasNodeDraft = {
      generation: 1,
      updatedAt: Date.now(),
      text: { name: 'Sample Node', markdown: 'draft text' },
      baseline: { name: 'Sample Node', resourceIds: ['resource-1'] },
    }

    await saveCanvasDraft(CANVAS_ID, NODE_A, draft, {
      idbFactory,
      viewSlot: 0,
      userId: USER_ID,
      editingSessionId: 'tab-1',
    })

    // 同一编辑会话可以读取到保存的草稿
    const loadedSession1 = await loadCanvasDrafts(CANVAS_ID, {
      idbFactory,
      viewSlot: 0,
      userId: USER_ID,
      editingSessionId: 'tab-1',
    })
    expect(loadedSession1[NODE_A]).toBeDefined()
    expect(loadedSession1[NODE_A]?.text?.markdown).toBe('draft text')
    expect(loadedSession1[NODE_A]?.baseline).toEqual({ name: 'Sample Node', resourceIds: ['resource-1'] })

    // 不同编辑会话（另一标签页）相互隔离，不相互覆盖
    const loadedSession2 = await loadCanvasDrafts(CANVAS_ID, {
      idbFactory,
      viewSlot: 0,
      userId: USER_ID,
      editingSessionId: 'tab-2',
    })
    expect(loadedSession2[NODE_A]).toBeUndefined()
  })

  it('isolates drafts by explicit view slot and userId', async () => {
    const idbFactory = createMockIDBFactory()
    const draft: CanvasNodeDraft = {
      generation: 1,
      updatedAt: Date.now(),
      position: { x: 50, y: 60 },
    }

    await saveCanvasDraft(CANVAS_ID, NODE_A, draft, { userId: USER_ID, viewSlot: 0, idbFactory })

    expect((await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0, idbFactory }))[NODE_A]).toEqual(draft)
    expect((await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 1, idbFactory }))[NODE_A]).toBeUndefined()
    expect((await loadCanvasDrafts(CANVAS_ID, { userId: 'user-2', viewSlot: 0, idbFactory }))[NODE_A]).toBeUndefined()
  })

  it('reuses one drafts database connection and reopens it after versionchange or close', async () => {
    // 测试意图：草稿读写复用同一连接；其他标签页升级或浏览器意外关闭时释放连接，后续读写自动重开且数据仍在。
    const idbFactory = createMockIDBFactory()
    const options = { userId: USER_ID, viewSlot: 0, idbFactory }
    const draft: CanvasNodeDraft = { generation: 1, updatedAt: 1000, position: { x: 1, y: 2 } }

    await saveCanvasDraft(CANVAS_ID, NODE_A, draft, options)
    await saveCanvasDraft(CANVAS_ID, NODE_B, draft, options)
    await loadCanvasDrafts(CANVAS_ID, options)
    expect(idbFactory.openCount('kk-studio.canvas.drafts')).toBe(1)

    idbFactory.fireVersionChange('kk-studio.canvas.drafts')
    expect(idbFactory.liveConnectionCount('kk-studio.canvas.drafts')).toBe(0)

    await deleteCanvasDraft(CANVAS_ID, NODE_B, options)
    expect(Object.keys(await loadCanvasDrafts(CANVAS_ID, options))).toEqual([NODE_A])
    expect(idbFactory.openCount('kk-studio.canvas.drafts')).toBe(2)

    idbFactory.fireClose('kk-studio.canvas.drafts')
    expect(Object.keys(await loadCanvasDrafts(CANVAS_ID, options))).toEqual([NODE_A])
    expect(idbFactory.openCount('kk-studio.canvas.drafts')).toBe(3)
  })

  it('applies every ACK for the same node in one batch while preserving newer generations', async () => {
    // 测试意图：同一批 ACK 中同一节点的多个字段都要清除，后一个字段的写入不能覆盖前一个字段的清除结果；
    // 同批内过旧 generation 的 ACK 跳过，匹配 generation 的 ACK 仍生效。
    const idbFactory = createMockIDBFactory()
    const options = { userId: USER_ID, viewSlot: 0, idbFactory }
    await saveCanvasDraft(CANVAS_ID, NODE_A, {
      generation: 2,
      updatedAt: 1000,
      position: { x: 1, y: 2 },
      text: { name: 'A', markdown: 'text' },
      function: { name: 'fn', args: {} },
    }, options)
    await saveCanvasDraft(CANVAS_ID, NODE_B, {
      generation: 1,
      updatedAt: 1000,
      position: { x: 3, y: 4 },
      text: { name: 'B', markdown: 'text' },
    }, options)

    await ackCanvasDrafts(CANVAS_ID, [
      { nodeId: NODE_A, field: 'text', generation: 2 },
      { nodeId: NODE_B, field: 'position', generation: 1 },
      { nodeId: NODE_A, field: 'position', generation: 2 },
      { nodeId: NODE_A, field: 'function', generation: 1 },
      { nodeId: NODE_B, field: 'text', generation: 1 },
    ], options)

    const persisted = await loadCanvasDrafts(CANVAS_ID, options)
    expect(persisted[NODE_A]?.position).toBeUndefined()
    expect(persisted[NODE_A]?.text).toBeUndefined()
    expect(persisted[NODE_A]?.function).toEqual({ name: 'fn', args: {} })
    expect(persisted[NODE_B]).toBeUndefined()
  })

  it('applies grouped ACKs consistently in memory fallback mode', async () => {
    // 测试意图：IndexedDB 不可用时的内存回退路径同样按节点合并同批多字段 ACK，并跳过过旧 generation。
    Object.defineProperty(window, 'indexedDB', { configurable: true, writable: true, value: undefined })
    const options = { userId: USER_ID, viewSlot: 0 }
    await saveCanvasDraft(CANVAS_ID, NODE_A, {
      generation: 2,
      updatedAt: 1000,
      position: { x: 1, y: 2 },
      text: { name: 'A', markdown: 'text' },
      function: { name: 'fn', args: {} },
    }, options)
    await saveCanvasDraft(CANVAS_ID, NODE_B, {
      generation: 1,
      updatedAt: 1000,
      position: { x: 3, y: 4 },
      text: { name: 'B', markdown: 'text' },
    }, options)

    await ackCanvasDrafts(CANVAS_ID, [
      { nodeId: NODE_A, field: 'text', generation: 2 },
      { nodeId: NODE_A, field: 'position', generation: 2 },
      { nodeId: NODE_A, field: 'function', generation: 1 },
      { nodeId: NODE_B, field: 'position', generation: 1 },
      { nodeId: NODE_B, field: 'text', generation: 1 },
    ], options)

    const persisted = await loadCanvasDrafts(CANVAS_ID, options)
    expect(persisted[NODE_A]?.text).toBeUndefined()
    expect(persisted[NODE_A]?.position).toBeUndefined()
    expect(persisted[NODE_A]?.function).toEqual({ name: 'fn', args: {} })
    expect(persisted[NODE_B]).toBeUndefined()
  })

  it('notifies storage error listeners when IndexedDB transaction fails', async () => {
    const idbFactory = createMockIDBFactory({ shouldAbortTransaction: true })
    const onError = vi.fn()
    const unsubscribe = onCanvasStorageError(onError)

    const draft: CanvasNodeDraft = {
      generation: 1,
      updatedAt: Date.now(),
      position: { x: 50, y: 60 },
    }

    await expect(saveCanvasDraft(CANVAS_ID, NODE_A, draft, { userId: USER_ID, viewSlot: 0, idbFactory }))
      .rejects.toThrow()

    expect(onError).toHaveBeenCalled()
    unsubscribe()
  })

  it('protects newer local generation when receiving ACK of an older generation', () => {
    const draftGen1: CanvasNodeDraft = {
      generation: 1,
      updatedAt: 1000,
      text: { markdown: 'edit 1' },
    }

    // 用户在在途请求等待期间键入了新字符，本地递增为 generation 2
    const draftGen2: CanvasNodeDraft = {
      ...draftGen1,
      generation: 2,
      updatedAt: 2000,
      text: { markdown: 'edit 1 + new edit' },
    }

    // 旧请求的 ACK（对应 generation 1）到达，绝不清除较新的输入
    const afterOldAck = removeDraftField(draftGen2, 'text', 1)
    expect(afterOldAck).not.toBeNull()
    expect(afterOldAck?.text?.markdown).toBe('edit 1 + new edit')
    expect(afterOldAck?.generation).toBe(2)

    // 匹配的 ACK（对应 generation 2）到达，正确清除草稿字段
    const afterMatchingAck = removeDraftField(draftGen2, 'text', 2)
    expect(afterMatchingAck).toBeNull()
  })

  it('purely overlays drafts onto server nodes without mutating server snapshot', () => {
    const serverNode = sampleNode(NODE_A)
    const draft: CanvasNodeDraft = {
      generation: 1,
      updatedAt: Date.now(),
      position: { x: 200, y: 300 },
      text: { name: 'Renamed Node', markdown: 'modified text' },
    }

    const projected = overlayNodeWithDraft(serverNode, draft)

    // 投影节点体现草稿变更
    expect(projected.transform.x).toBe(200)
    expect(projected.transform.y).toBe(300)
    expect(projected.name).toBe('Renamed Node')
    expect(projected.resources[0]?.textContent).toBe('modified text')

    // 原服务端节点不可变，完全不受污染
    expect(serverNode.transform.x).toBe(10)
    expect(serverNode.transform.y).toBe(20)
    expect(serverNode.name).toBe('Sample Node')
    expect(serverNode.resources[0]?.textContent).toBe('original text')
  })

  it('manages dirty checks and draft content state', () => {
    const emptyDraft: CanvasNodeDraft = {
      generation: 0,
      updatedAt: Date.now(),
    }
    expect(isNodeDirty(emptyDraft)).toBe(false)

    const dirtyDraft: CanvasNodeDraft = {
      generation: 1,
      updatedAt: Date.now(),
      function: {
        name: 'test-fn',
        args: { prompt: 'generate' },
      },
    }
    expect(isNodeDirty(dirtyDraft)).toBe(true)
    expect(isNodeDirty(dirtyDraft, 'function')).toBe(true)
    expect(isNodeDirty(dirtyDraft, 'text')).toBe(false)
  })

  it('deletes draft and clears session drafts from storage cleanly', async () => {
    const idbFactory = createMockIDBFactory()
    await saveCanvasDraft(CANVAS_ID, NODE_A, { generation: 1, updatedAt: Date.now(), position: { x: 1, y: 1 } }, { userId: USER_ID, viewSlot: 0, idbFactory })
    await saveCanvasDraft(CANVAS_ID, NODE_B, { generation: 1, updatedAt: Date.now(), position: { x: 2, y: 2 } }, { userId: USER_ID, viewSlot: 0, idbFactory })

    let loaded = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0, idbFactory })
    expect(Object.keys(loaded)).toHaveLength(2)

    await deleteCanvasDraft(CANVAS_ID, NODE_A, { userId: USER_ID, viewSlot: 0, idbFactory })
    loaded = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0, idbFactory })
    expect(loaded[NODE_A]).toBeUndefined()
    expect(loaded[NODE_B]).toBeDefined()

    await deleteCanvasDraft(CANVAS_ID, NODE_B, { userId: USER_ID, viewSlot: 0, idbFactory })
    loaded = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0, idbFactory })
    expect(Object.keys(loaded)).toHaveLength(0)
  })

  it('IndexedDB 不可用时草稿回退到内存并明确告警，且删除 / 清空仍然一致', async () => {
    Object.defineProperty(window, 'indexedDB', { configurable: true, writable: true, value: undefined })
    const onError = vi.fn()
    const unsubscribe = onCanvasStorageError(onError)

    await saveCanvasDraft(CANVAS_ID, NODE_A, { generation: 1, updatedAt: Date.now(), position: { x: 1, y: 1 } }, { userId: USER_ID, viewSlot: 0 })
    await saveCanvasDraft(CANVAS_ID, NODE_B, { generation: 1, updatedAt: Date.now(), position: { x: 2, y: 2 } }, { userId: USER_ID, viewSlot: 0 })

    // 同一会话只告警一次，明确表示未落盘。
    expect(onError).toHaveBeenCalledTimes(1)
    expect((onError.mock.calls[0]?.[0] as Error).name).toBe('CanvasStorageUnavailableError')

    let loaded = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
    expect(Object.keys(loaded).sort()).toEqual([NODE_A, NODE_B].sort())

    await deleteCanvasDraft(CANVAS_ID, NODE_A, { userId: USER_ID, viewSlot: 0 })
    loaded = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
    expect(Object.keys(loaded)).toEqual([NODE_B])

    await deleteCanvasDraft(CANVAS_ID, NODE_B, { userId: USER_ID, viewSlot: 0 })
    loaded = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
    expect(Object.keys(loaded)).toHaveLength(0)
    unsubscribe()
  })

  it('打开数据库 / 读取 / 删除失败时 reject 并上报存储异常', async () => {
    const openFailure = createMockIDBFactory({ shouldFailOpen: true })
    const onError = vi.fn()
    const unsubscribe = onCanvasStorageError(onError)

    await expect(loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0, idbFactory: openFailure })).rejects.toThrow()
    await expect(deleteCanvasDraft(CANVAS_ID, NODE_A, { userId: USER_ID, viewSlot: 0, idbFactory: openFailure })).rejects.toThrow()
    expect(onError).toHaveBeenCalled()

    const readFailure = createMockIDBFactory({ shouldFailGetAll: true })
    await expect(loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0, idbFactory: readFailure })).rejects.toThrow()

    const deleteFailure = createMockIDBFactory({ shouldFailDelete: true })
    await expect(deleteCanvasDraft(CANVAS_ID, NODE_A, { userId: USER_ID, viewSlot: 0, idbFactory: deleteFailure })).rejects.toThrow()

    // 会话内多条草稿的读取失败（getAll）同样 reject 并上报。
    const getAllFailure = createMockIDBFactory({ shouldFailGetAll: true })
    await expect(loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0, idbFactory: getAllFailure })).rejects.toThrow()

    const putFailure = createMockIDBFactory({ shouldFailRequest: true })
    await expect(saveCanvasDraft(
      CANVAS_ID,
      NODE_A,
      { generation: 1, updatedAt: Date.now(), position: { x: 1, y: 1 } },
      { userId: USER_ID, viewSlot: 0, idbFactory: putFailure },
    )).rejects.toThrow()
    unsubscribe()
  })

  it('事务 error / abort 与事务创建失败都 reject 并上报，绝不断言已落盘', async () => {
    const onError = vi.fn()
    const unsubscribe = onCanvasStorageError(onError)
    const draft = { generation: 1, updatedAt: Date.now(), position: { x: 1, y: 1 } }

    const txError = createMockIDBFactory({ shouldFailTransaction: true })
    await expect(saveCanvasDraft(CANVAS_ID, NODE_A, draft, { userId: USER_ID, viewSlot: 0, idbFactory: txError })).rejects.toThrow()
    await expect(deleteCanvasDraft(CANVAS_ID, NODE_A, { userId: USER_ID, viewSlot: 0, idbFactory: txError })).rejects.toThrow()
    // 加载在 request.onsuccess 时已 resolve；随后的 tx.onerror 只负责上报，不应产生未处理拒绝。
    await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0, idbFactory: txError })

    const abortFactory = createMockIDBFactory({ shouldAbortTransaction: true })
    await expect(deleteCanvasDraft(CANVAS_ID, NODE_A, { userId: USER_ID, viewSlot: 0, idbFactory: abortFactory })).rejects.toThrow()

    const createFailure = createMockIDBFactory({ shouldFailTransactionCreate: true })
    await expect(saveCanvasDraft(CANVAS_ID, NODE_A, draft, { userId: USER_ID, viewSlot: 0, idbFactory: createFailure })).rejects.toThrow()
    await expect(deleteCanvasDraft(CANVAS_ID, NODE_A, { userId: USER_ID, viewSlot: 0, idbFactory: createFailure })).rejects.toThrow()
    await expect(loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0, idbFactory: createFailure })).rejects.toThrow()

    expect(onError).toHaveBeenCalled()
    // 等待 mock 事务的延迟回调，确保错误分支确实执行。
    await new Promise((resolve) => setTimeout(resolve, 30))
    unsubscribe()
  })

  it('setPositionDrafts 清理已移除节点的位置草稿，且保留更新一代的其他字段草稿与新坐标', async () => {
    const NODE_C = 'aaaaaaaa-3333-4333-8333-333333333333'
    const NODE_D = 'aaaaaaaa-4444-4444-8444-444444444444'
    const { result } = renderHook(() => {
      const [state, setState] = useState(() => createInitialCanvasState(`${USER_ID}:${CANVAS_ID}/0`))
      const scope = useCanvasScope(setState, CANVAS_ID)
      const persistence = useCanvasDraftPersistence({
        scope,
        canvasId: CANVAS_ID,
        viewSlot: 0,
        userId: USER_ID,
        drafts: state.drafts,
        snapshot: undefined,
      })
      return { state, scope, ...persistence }
    })

    // 等待初始草稿加载完成并建立持久基线
    await waitFor(() => expect(result.current.scope.draftBaselineRef.current.canvasId).toBe(CANVAS_ID))

    act(() => {
      result.current.setPositionDrafts(() => ({
        [NODE_A]: { x: 100, y: 200 },
        [NODE_B]: { x: 300, y: 400 },
        [NODE_C]: { x: 50, y: 60 },
        [NODE_D]: { x: 70, y: 80 },
      }))
    })
    expect(result.current.state.drafts[NODE_A]?.position).toEqual({ x: 100, y: 200 })
    expect(result.current.state.drafts[NODE_B]?.generation).toBe(1)

    // 模拟在途提交期间：
    // - NODE_B 新增了更新一代（generation: 3）的 text 与 function 草稿，位置仍为旧坐标；
    // - NODE_C 已被替换为无 position 的更新一代（generation: 4）文本草稿；
    // - NODE_D 的权威草稿坐标已推进到新坐标（generation: 5）。
    const pureTextDraft: CanvasNodeDraft = {
      generation: 4,
      updatedAt: 4000,
      text: { name: 'Pure Text', markdown: 'keep me untouched' },
    }
    const newerPositionDraft: CanvasNodeDraft = {
      generation: 5,
      updatedAt: 5000,
      position: { x: 700, y: 800 },
    }
    act(() => {
      const nextDrafts: Record<string, CanvasNodeDraft> = {
        ...result.current.scope.draftsRef.current,
        [NODE_B]: {
          ...result.current.scope.draftsRef.current[NODE_B]!,
          generation: 3,
          updatedAt: 3000,
          text: { name: 'Edited', markdown: 'newer text' },
          function: { name: 'fn-1', args: { prompt: 'hi' } },
        },
        [NODE_C]: pureTextDraft,
        [NODE_D]: newerPositionDraft,
      }
      result.current.scope.draftsRef.current = nextDrafts
      result.current.scope.targetDraftsRef.current = nextDrafts
      result.current.scope.setState((cur) => ({ ...cur, drafts: nextDrafts }))
    })

    // 移除全部旧位置键：
    // - NODE_A 仅含旧位置草稿，整条草稿应被清理；
    // - NODE_B 仅清理 position 字段，保留 generation: 3 及 text/function 草稿；
    // - NODE_C 无 position 字段，保持原引用不被改写；
    // - NODE_D 权威草稿已是新坐标，不被旧位置键清理误删。
    act(() => {
      result.current.setPositionDrafts(() => ({}))
    })

    expect(result.current.state.positionDrafts).toEqual({})
    expect(result.current.state.drafts[NODE_A]).toBeUndefined()
    expect(result.current.state.drafts[NODE_B]).toMatchObject({
      generation: 3,
      text: { name: 'Edited', markdown: 'newer text' },
      function: { name: 'fn-1', args: { prompt: 'hi' } },
    })
    expect(result.current.state.drafts[NODE_B]?.position).toBeUndefined()
    expect(result.current.state.drafts[NODE_C]).toBe(pureTextDraft)
    expect(result.current.state.drafts[NODE_D]).toBe(newerPositionDraft)

    await waitFor(async () => {
      const persisted = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
      expect(persisted[NODE_A]).toBeUndefined()
      expect(persisted[NODE_B]?.position).toBeUndefined()
      expect(persisted[NODE_B]?.text).toEqual({ name: 'Edited', markdown: 'newer text' })
      expect(persisted[NODE_C]?.text).toEqual({ name: 'Pure Text', markdown: 'keep me untouched' })
    })
  })
})
