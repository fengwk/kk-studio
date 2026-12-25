import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, renderHook, waitFor } from '@testing-library/react'
import type { PropsWithChildren } from 'react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useCanvasController } from '@/features/canvas/useCanvasController'
import { loadPendingFunctionRun } from '@/features/canvas/function-run-pending'
import { loadCanvasDrafts, saveCanvasDraft } from '@/features/canvas/canvas-draft-storage'
import * as draftStorageModule from '@/features/canvas/canvas-draft-storage'
import { loadCanvasOperations } from '@/features/canvas/canvas-operation-storage'
import { loadCanvasViewport } from '@/features/canvas/viewport-storage'
import { createMockIDBFactory } from '@/test-support/mock-idb'
import type { CanvasNodeDraft } from '@/features/canvas/canvas-drafts'
import { projectCanvasSnapshot, readJsonObject } from '@/features/canvas/domain'
import { queryKeys } from '@/shared/lib/query-keys'
import {
  cancelCanvasFunctionRun,
  getCanvas,
  getCanvasFunctionRun,
  listCanvasFunctions,
  postCanvasCommands,
  startCanvasFunctionRun,
} from '@/features/canvas/canvas-api'
import { ApiError } from '@/shared/api/client'
import { LOCALE_STORAGE_KEY } from '@/shared/i18n'
import { storageService } from '@/shared/api/storage-service'
import type {
  ApplyCanvasCommandsRequestDTO,
  CanvasCommandDTO,
  CanvasFunctionRunDTO,
  CanvasPatchDTO,
  CanvasResourceDTO,
  CanvasResourceInputDTO,
  CanvasResourceNodeDTO,
  CanvasSnapshotDTO,
} from '@/shared/api/generated/contracts'

const CANVAS_ID = '8d3b8a2e-4b9f-4c5d-9e6f-1a2b3c4d5e6f'
const USER_ID = 'user-1'
const NODE_NOTE = 'aaaaaaaa-0000-4000-8000-000000000002'
const NODE_FN = 'aaaaaaaa-0000-4000-8000-000000000003'
const NODE_IMG = 'aaaaaaaa-0000-4000-8000-000000000005'
const GROUP_A = 'bbbbbbbb-0000-4000-8000-000000000004'
const RES_NOTE = 'cccccccc-0000-4000-8000-000000000020'
const RES_OUTPUT = 'cccccccc-0000-4000-8000-000000000030'
const RES_IMG = 'cccccccc-0000-4000-8000-000000000050'
const UPLOAD_ID = 'dddddddd-0000-4000-8000-000000000009'
const REQUEST_STARTED = 'eeeeeeee-0000-4000-8000-000000000001'
const REQUEST_CURRENT = 'eeeeeeee-0000-4000-8000-000000000002'
const REQUEST_OLD = 'eeeeeeee-0000-4000-8000-000000000003'
const REQUEST_NEW = 'eeeeeeee-0000-4000-8000-000000000004'
const BLOB_OUTPUT = 'ffffffff-0000-4000-8000-000000000001'
const BLOB_IMAGE = 'ffffffff-0000-4000-8000-000000000002'
const { FAKE_SHA256 } = vi.hoisted(() => ({ FAKE_SHA256: 'a'.repeat(64) }))

/** 目录版本夹具：同 epoch 下定义指纹不同，代表目录已推进到新版本。 */
const FUNCTION_VERSION_A = { definitionFingerprint: 'a'.repeat(64) }
const FUNCTION_VERSION_B = { definitionFingerprint: 'b'.repeat(64) }

const { fakeApplicationEvents, canvasEventSubscriptions } = vi.hoisted(() => {
  const subscriptions: Array<{
    resource: unknown
    onSubscribed?: (cursor: string) => void
    onEvent?: (name: string, data: unknown, cursor: string | undefined) => void
    onResync?: () => void
    onError?: (code: string, message: string) => void
  }> = []
  const manager = {
    subscribe: (
      resource: unknown,
      listener: {
        onSubscribed?: (cursor: string) => void
        onEvent?: (name: string, data: unknown, cursor: string | undefined) => void
        onResync?: () => void
        onError?: (code: string, message: string) => void
      },
    ) => {
      const entry = { ...listener, resource }
      subscriptions.push(entry)
      return () => {
        const index = subscriptions.indexOf(entry)
        if (index >= 0) {
          subscriptions.splice(index, 1)
        }
      }
    },
  }
  return {
    fakeApplicationEvents: { useApplicationEvents: () => manager },
    canvasEventSubscriptions: subscriptions,
  }
})
vi.mock('@/platform/app-events', () => ({
  useApplicationEvents: fakeApplicationEvents.useApplicationEvents,
}))

vi.mock('@/features/canvas/canvas-api', () => ({
  postCanvasCommands: vi.fn(),
  cancelCanvasFunctionRun: vi.fn(),
  getCanvas: vi.fn(),
  getCanvasFunctionRun: vi.fn(),
  listCanvasFunctions: vi.fn(),
  startCanvasFunctionRun: vi.fn(),
}))

vi.mock('@/shared/api/storage-service', () => ({
  storageService: {
    reserveUpload: vi.fn(),
    uploadFile: vi.fn(),
    completeUpload: vi.fn(),
    deleteUpload: vi.fn(),
  },
}))

vi.mock('@/shared/lib/upload-file', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/shared/lib/upload-file')>()
  return {
    ...actual,
    sharedWorkerHasher: () => async () => FAKE_SHA256,
    createWorkerHasher: () => async () => FAKE_SHA256,
  }
})

vi.mock('@/shared/lib/image-metadata', () => ({
  readOriginalImageMetadata: vi.fn(async (file: File) => {
    if (!file.type.startsWith('image/') || file.type === 'image/') {
      throw new Error('unsupported image media type')
    }
    return {
      originalWidth: 2,
      originalHeight: 3,
      storedWidth: 2,
      storedHeight: 3,
    }
  }),
}))

/** 模拟应用事件通道的 canvas revision 事件（携带 canonical 十进制 revision）。 */
function emitCanvasRevision(revision: string) {
  act(() => {
    for (const subscription of canvasEventSubscriptions) {
      subscription.onEvent?.('revision', { revision }, revision)
    }
  })
}

/** 模拟应用事件通道的 resync 事件。 */
function emitCanvasResync() {
  act(() => {
    for (const subscription of canvasEventSubscriptions) {
      subscription.onResync?.()
    }
  })
}

/** 模拟首次订阅或断线重连后的 subscribed ack。 */
function emitCanvasSubscribed(cursor: string) {
  act(() => {
    for (const subscription of canvasEventSubscriptions) {
      subscription.onSubscribed?.(cursor)
    }
  })
}

/** 记录视口键的存储写入，用于断言画布视口落盘的频率与位置。 */
function recordViewportWrites(): string[] {
  const writes: string[] = []
  const setItem = Storage.prototype.setItem
  vi.spyOn(Storage.prototype, 'setItem').mockImplementation(function record(
    this: Storage,
    key: string,
    value: string,
  ) {
    if (key.startsWith('kk-studio.canvas.viewport:')) {
      writes.push(key)
    }
    setItem.call(this, key, value)
  })
  return writes
}

/** 在权威快照上投影指定 FunctionRun（测试夹具便捷方法）。 */
function snapshotWithRun(
  revision: number | string,
  run: CanvasFunctionRunDTO,
): CanvasSnapshotDTO {
  const next = snapshot(revision)
  next.nodes = next.nodes.map((node) => (
    node.id === NODE_FN ? { ...node, run } : node
  ))
  return next
}

function snapshot(revision: number | string = 0): CanvasSnapshotDTO {
  return {
    document: {
      id: CANVAS_ID,
      title: 'Board',
      revision: String(revision),
      createdAt: 1786291200000,
      updatedAt: 1786291200000,
    },
    nodes: [{
      id: NODE_NOTE,
      canvasId: CANVAS_ID,
      name: 'Note',
      transform: { x: 20, y: 30, width: 320, height: 260 },
      groupId: null,
      resources: [{
        type: 'TEXT',
        id: RES_NOTE,
        canvasId: CANVAS_ID,
        ownerNodeId: NODE_NOTE,
        resourceIndex: 0,
        name: 'note.md',
        textContent: 'note',
        kind: 'TEXT',
        createdAt: 1786291200000,
      }],
      function: null,
      run: null,
    }, {
      id: NODE_FN,
      canvasId: CANVAS_ID,
      name: 'Function',
      transform: { x: 400, y: 30, width: 320, height: 260 },
      groupId: GROUP_A,
      resources: [{
        type: 'BLOB',
        id: RES_OUTPUT,
        canvasId: CANVAS_ID,
        ownerNodeId: NODE_FN,
        resourceIndex: 0,
        blobId: BLOB_OUTPUT,
        name: 'old-output.png',
        kind: 'IMAGE',
        mediaType: 'image/png',
        sizeBytes: '3',
        width: null,
        height: null,
        durationMs: null,
        createdAt: 1786291200000,
      }],
      function: {
        name: 'fake-image',
        args: {
          prompt: 'old prompt',
          ratio: 'AUTO',
          references: [],
        },
      },
      run: null,
    }, {
      id: NODE_IMG,
      canvasId: CANVAS_ID,
      name: 'Image',
      transform: { x: 60, y: 360, width: 320, height: 260 },
      groupId: GROUP_A,
      resources: [{
        type: 'BLOB',
        id: RES_IMG,
        canvasId: CANVAS_ID,
        ownerNodeId: NODE_IMG,
        resourceIndex: 0,
        blobId: BLOB_IMAGE,
        name: 'image.png',
        kind: 'IMAGE',
        mediaType: 'image/png',
        sizeBytes: '3',
        width: null,
        height: null,
        durationMs: null,
        createdAt: 1786291200000,
      }],
      function: null,
      run: null,
    }],
    groups: [{
      id: GROUP_A,
      canvasId: CANVAS_ID,
      title: 'Group',
      transform: { x: 0, y: 0, width: 800, height: 700 },
    }],
    references: [{
      canvasId: CANVAS_ID,
      sourceNodeId: NODE_NOTE,
      targetNodeId: NODE_FN,
      index: 0,
    }],
  }
}

/** 测试内版本前进：bigint-safe，避免 JS number 精度问题。 */
function nextRevision(revision: string): string {
  return String(BigInt(revision) + 1n)
}

/**
 * 全量 upsert patch：前进到 snapshot 的 revision。
 */
function diffPatch(snapshotValue: CanvasSnapshotDTO): CanvasPatchDTO {
  return {
    revision: snapshotValue.document.revision,
    groups: snapshotValue.groups.map((group) => ({ type: 'UPSERT', group })),
    nodes: snapshotValue.nodes.map((node) => ({ type: 'UPSERT', node })),
  }
}

function materializeResource(
  current: CanvasSnapshotDTO,
  nodeId: string,
  input: CanvasResourceInputDTO,
  index: number,
): CanvasResourceDTO {
  if (input.type === 'KEEP') {
    const existing = current.nodes.flatMap((node) => node.resources)
      .find((resource) => resource.id === input.resourceId)
    if (!existing) {
      throw new Error(`Missing fixture resource: ${input.resourceId}`)
    }
    return { ...existing, ownerNodeId: nodeId, resourceIndex: index }
  }
  const base = {
    canvasId: current.document.id,
    ownerNodeId: nodeId,
    resourceIndex: index,
    name: input.name,
    createdAt: 1786291200000,
  }
  if (input.type === 'TEXT') {
    return {
      ...base,
      type: 'TEXT',
      id: `00000000-0000-4000-8000-${String(index).padStart(12, '0')}`,
      textContent: input.textContent,
      kind: 'TEXT',
    }
  }
  return {
    ...base,
    type: 'BLOB',
    id: input.uploadId,
    blobId: input.uploadId,
    kind: 'IMAGE',
    mediaType: 'image/png',
    sizeBytes: '100',
    width: null,
    height: null,
    durationMs: null,
  }
}

/** 模拟服务端命令应用：创建节点 + 版本前进（与命令携带的客户端 UUID 保持一致）。 */
function applyCommandBatch(current: CanvasSnapshotDTO, commands: CanvasCommandDTO[]): CanvasSnapshotDTO {
  let nodes = current.nodes
  let groups = current.groups
  for (const command of commands) {
    if (command.type === 'CREATE_NODE') {
      nodes = [...nodes, {
        id: command.nodeId,
        canvasId: current.document.id,
        name: command.name,
        transform: command.transform,
        groupId: null,
        resources: command.resources.map((resource, index) =>
          materializeResource(current, command.nodeId, resource, index)),
        function: null,
        run: null,
      }]
    } else if (command.type === 'DELETE_NODE') {
      nodes = nodes.filter((n) => n.id !== command.nodeId)
    } else if (command.type === 'RENAME_NODE') {
      nodes = nodes.map((n) => n.id === command.nodeId ? { ...n, name: command.name } : n)
    } else if (command.type === 'SET_NODE_RESOURCES') {
      nodes = nodes.map((n) => n.id === command.nodeId ? {
        ...n,
        resources: command.resources.map((resource, index) =>
          materializeResource(current, command.nodeId, resource, index)),
      } : n)
    } else if (command.type === 'SET_NODE_FUNCTION') {
      nodes = nodes.map((n) => n.id === command.nodeId ? { ...n, function: command.function ?? null } : n)
    } else if (command.type === 'SET_NODE_GROUP') {
      nodes = nodes.map((n) => n.id === command.nodeId ? { ...n, groupId: command.groupId ?? null } : n)
    } else if (command.type === 'UPDATE_NODE_TRANSFORM') {
      nodes = nodes.map((n) => n.id === command.nodeId ? { ...n, transform: command.transform } : n)
    } else if (command.type === 'CREATE_GROUP') {
      groups = [...groups, {
        id: command.groupId,
        canvasId: current.document.id,
        title: command.title,
        transform: command.transform,
      }]
    } else if (command.type === 'RENAME_GROUP') {
      groups = groups.map((g) => g.id === command.groupId ? { ...g, title: command.title } : g)
    } else if (command.type === 'DELETE_GROUP') {
      groups = groups.filter((g) => g.id !== command.groupId)
    } else if (command.type === 'UPDATE_GROUP_TRANSFORM') {
      groups = groups.map((g) => g.id === command.groupId ? { ...g, transform: command.transform } : g)
    }
  }
  return {
    ...current,
    document: { ...current.document, revision: nextRevision(current.document.revision) },
    nodes,
    groups,
  }
}

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason?: unknown) => void
  const promise = new Promise<T>((nextResolve, nextReject) => {
    resolve = nextResolve
    reject = nextReject
  })
  return { promise, resolve, reject }
}


describe('useCanvasController real snapshot runtime', () => {
  let current: CanvasSnapshotDTO
  let commands: ApplyCanvasCommandsRequestDTO[]
  let queryClient: QueryClient

  // 切换画布只重挂载控制器；应用层 QueryClient 与真实宿主一样保持不变。
  function Wrapper({ children }: PropsWithChildren) {
    return <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
  }

  beforeEach(() => {
    queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
    })
    vi.clearAllMocks()
    canvasEventSubscriptions.splice(0)
    // 只清理画布存储；locale 偏好不属于被清对象，清掉会让后续提示切到默认语言。
    const locale = localStorage.getItem(LOCALE_STORAGE_KEY)
    localStorage.clear()
    if (locale !== null) {
      localStorage.setItem(LOCALE_STORAGE_KEY, locale)
    }
    current = snapshot()
    commands = []
    vi.mocked(getCanvas).mockImplementation(async () => current)
    vi.mocked(listCanvasFunctions).mockResolvedValue([{
      version: FUNCTION_VERSION_A,
      name: 'fake-image',
      description: 'Fake Image',
      outputs: [{ kind: 'IMAGE', name: null }],
      argsSchema: {
        type: 'object',
        properties: {
          prompt: { type: 'string' },
          ratio: { type: 'string', enum: ['AUTO'] },
          references: {
            type: 'array',
            items: { type: 'resourceReference' },
          },
        },
      },
      referencePolicy: { allowedKinds: ['IMAGE'], maxReferences: 1, maxByKind: {} },
      available: true,
      unavailableReason: null,
    }])
    vi.mocked(postCanvasCommands).mockImplementation(async (_canvasId, request) => {
      commands.push(request)
      current = applyCommandBatch(current, request.commands)
      return diffPatch(current)
    })
    vi.mocked(storageService.reserveUpload).mockResolvedValue({
      id: UPLOAD_ID,
      type: 'PENDING',
      presignedPut: {
        method: 'PUT',
        url: 'https://s3.example/upload',
        headers: { 'If-None-Match': '*' },
        expiresAt: 1786320900000,
        mediaType: null,
        sizeBytes: null,
      },
      expiresAt: 1786320900000,
      originalWidth: null,
      originalHeight: null,
      storedWidth: null,
      storedHeight: null,
    })
    vi.mocked(storageService.uploadFile).mockResolvedValue()
    vi.mocked(storageService.completeUpload).mockResolvedValue({
      id: UPLOAD_ID,
      type: 'READY',
      blobId: 'blob-upload',
      expiresAt: 1786320900000,
      originalWidth: null,
      originalHeight: null,
      storedWidth: null,
      storedHeight: null,
    })
    vi.mocked(startCanvasFunctionRun).mockResolvedValue({
      nodeId: NODE_FN,
      requestId: REQUEST_STARTED,
      status: 'RUNNING',
      stage: 'QUEUED',
      error: null,
      updatedAt: 1786291200000,
    })
    vi.mocked(getCanvasFunctionRun).mockResolvedValue({
      nodeId: NODE_FN,
      requestId: REQUEST_STARTED,
      status: 'FAILED',
      stage: 'FAILED',
      error: 'fake failure',
      updatedAt: 1786291201000,
    })
    vi.mocked(cancelCanvasFunctionRun).mockResolvedValue({
      nodeId: NODE_FN,
      requestId: REQUEST_STARTED,
      status: 'CANCELLED',
      stage: 'CANCELLED',
      error: null,
      updatedAt: 1786291202000,
    })
  })

  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('mounts the required canvas and queries its snapshot immediately', async () => {
    localStorage.removeItem(`kk-studio.canvas.viewport:${USER_ID}:${CANVAS_ID}/0`)
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })

    expect(result.current.initialFitPending).toBe(true)
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))
    expect(getCanvas).toHaveBeenCalledWith(CANVAS_ID, expect.objectContaining({
      signal: expect.any(AbortSignal),
    }))
  })

  it('restores the stored viewport without rewriting it when the canvas opens and isolates across users', async () => {
    localStorage.setItem(
      `kk-studio.canvas.viewport:${USER_ID}:${CANVAS_ID}/0`,
      JSON.stringify({ x: 30, y: -20, zoom: 0.7 }),
    )
    const viewportWrites = recordViewportWrites()
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    expect(result.current.state.viewport).toEqual({ x: 30, y: -20, zoom: 0.7 })
    // 有存档的视口直接恢复，既不需要首帧 fit，也不回写同一份存档。
    expect(result.current.initialFitPending).toBe(false)
    expect(viewportWrites).toHaveLength(0)

    // 另一用户不读取前一用户的视口存档
    const other = renderHook(() => useCanvasController(CANVAS_ID, 0, 'user-2'), { wrapper: Wrapper })
    expect(other.result.current.initialFitPending).toBe(true)
    expect(other.result.current.state.viewport).toEqual({ x: 0, y: 0, zoom: 1 })
    other.unmount()
  })

  it('coalesces viewport persistence instead of writing storage per move', async () => {
    const viewportWrites = recordViewportWrites()
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))
    viewportWrites.length = 0

    // 拖拽期间每帧都会回调 setViewport：状态逐次更新，存储写入按间隔合并。
    act(() => {
      for (let frame = 1; frame <= 60; frame += 1) {
        result.current.setViewport({ x: frame, y: -frame, zoom: 1 })
      }
    })
    expect(result.current.state.viewport).toEqual({ x: 60, y: -60, zoom: 1 })
    expect(viewportWrites.length).toBeLessThanOrEqual(1)
    await waitFor(() => expect(loadCanvasViewport(`${USER_ID}:${CANVAS_ID}/0`)).toEqual({ x: 60, y: -60, zoom: 1 }))
  })

  it('drives commands, local UI state, uploads, and keyboard actions from one server snapshot', async () => {
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))
    await waitFor(() => expect(result.current.models).toHaveLength(1))

    act(() => {
      result.current.setSelection([NODE_NOTE])
      result.current.renameNode(NODE_NOTE, ' Renamed ', 'Note')
    })
    await waitFor(() => expect(commands.some((request) => (
      request.commands[0]?.type === 'RENAME_NODE'
    ))).toBe(true))

    act(() => result.current.nodeCallbacks.editTextNode(
      result.current.snapshot ? {
        ...result.current.snapshot.nodes[0],
        resources: [{
          id: RES_NOTE,
          canvasId: CANVAS_ID,
          ownerNodeId: NODE_NOTE,
          resourceIndex: 0,
          blobId: null,
          name: 'note.md',
          textContent: 'note',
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
      } : (() => {
        throw new Error('missing snapshot')
      })(),
    ))
    act(() => {
      result.current.setTextEditorDraft({ markdown: 'updated' })
    })
    act(() => {
      result.current.saveTextEditor()
    })
    await waitFor(() => expect(commands.some((request) => (
      request.commands[0]?.type === 'SET_NODE_RESOURCES'
    ))).toBe(true))

    act(() => {
      result.current.createTextNode()
      result.current.createFunctionNode('IMAGE')
      result.current.createFunctionNode('VIDEO')
    })
    act(() => {
      result.current.saveTextEditor()
    })
    await waitFor(() => expect(commands.some((request) => (
      request.commands[0]?.type === 'CREATE_NODE'
    ))).toBe(true))
    expect(result.current.state.toast).toContain('没有可用的视频生成函数')

    act(() => {
      result.current.setSelection([])
    })
    act(() => {
      result.current.createGroup()
    })
    act(() => {
      result.current.setSelection([NODE_NOTE])
    })
    act(() => {
      result.current.createGroup()
    })
    await waitFor(() => expect(commands.some((request) => (
      request.commands[0]?.type === 'CREATE_GROUP'
    ))).toBe(true))

    await act(async () => {
      await result.current.uploadFiles([
        new File(['bad'], 'bad.bin', { type: 'application/octet-stream' }),
        new File(['png'], 'upload.png', { type: 'image/png' }),
      ])
    })
    expect(storageService.reserveUpload).toHaveBeenCalledOnce()
    expect(storageService.reserveUpload).toHaveBeenCalledWith({
      filename: 'upload.png',
      mediaType: 'image/png',
      sizeBytes: '3',
      sha256: FAKE_SHA256,
      originalWidth: 2,
      originalHeight: 3,
      storedWidth: 2,
      storedHeight: 3,
    })
    expect(storageService.uploadFile).toHaveBeenCalledOnce()
    expect(storageService.completeUpload).toHaveBeenCalledOnce()
    expect(storageService.completeUpload).toHaveBeenCalledWith(UPLOAD_ID)
    expect(commands.some((request) => (
      request.commands[0]?.type === 'CREATE_NODE'
      && request.commands[0]?.resources?.[0]?.type === 'BLOB'
    ))).toBe(true)
    const uploadedNode = commands
      .flatMap((request) => request.commands)
      .find((command) => command.type === 'CREATE_NODE' && command.resources?.[0]?.type === 'BLOB')
    expect(uploadedNode).toMatchObject({
      transform: { width: 320, height: 246 },
      resources: [{
        type: 'BLOB',
        name: 'upload.png',
        uploadId: UPLOAD_ID,
      }],
      nodeId: expect.stringMatching(/^[0-9a-f-]{36}$/i),
    })

    const deleteNodeCommandCount = commands.filter((request) => (
      request.commands.some((command) => command.type === 'DELETE_NODE')
    )).length
    await act(async () => result.current.deleteNode(NODE_NOTE))
    await waitFor(() => expect(commands.filter((request) => (
      request.commands.some((command) => command.type === 'DELETE_NODE')
    ))).toHaveLength(deleteNodeCommandCount + 1))

    act(() => {
      result.current.toggleAddMenu()
      result.current.closeAddMenu()
      result.current.setAddMenuIndex(2)
      result.current.setViewport({ x: 1, y: 2, zoom: 0.5 })
    })
    expect(result.current.state.viewport).toEqual({ x: 1, y: 2, zoom: 0.5 })

    const fit = vi.fn()
    const focus = vi.fn()
    const zoom = vi.fn()
    result.current.fitViewRef.current = fit
    result.current.focusSelectionRef.current = focus
    result.current.zoomRef.current = zoom
    act(() => {
      window.dispatchEvent(new KeyboardEvent('keydown', { key: '0' }))
      window.dispatchEvent(new KeyboardEvent('keydown', { key: '1' }))
      window.dispatchEvent(new KeyboardEvent('keydown', { key: 'f' }))
      window.dispatchEvent(new KeyboardEvent('keydown', { key: 't' }))
      window.dispatchEvent(new KeyboardEvent('keydown', { key: 'k', metaKey: true }))
      window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    })
    expect(fit).toHaveBeenCalledOnce()
    expect(focus).toHaveBeenCalledOnce()
    expect(zoom).toHaveBeenCalledWith(1)
    expect(result.current.state.selectedIds).toEqual([])
  })

  it('drives group context-menu commands with correct UNGROUP/DELETE_GROUP semantics', async () => {
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    act(() => result.current.ungroupGroup(GROUP_A))
    await waitFor(() => expect(commands.some((request) => (
      request.commands[0]?.type === 'SET_NODE_GROUP'
    ))).toBe(true))
    const ungroupBodies = commands.filter((request) => (
      request.commands[0]?.type === 'SET_NODE_GROUP'
    ))
    expect(ungroupBodies).toHaveLength(1)
    expect(ungroupBodies[0]?.commands).toEqual(expect.arrayContaining([
      { type: 'SET_NODE_GROUP', nodeId: NODE_FN, expectedGroupId: GROUP_A, groupId: null },
      { type: 'SET_NODE_GROUP', nodeId: NODE_IMG, expectedGroupId: GROUP_A, groupId: null },
    ]))
    expect(ungroupBodies[0]?.commands.some((command) => (
      command.type === 'DELETE_GROUP'
    ))).toBe(false)

    act(() => result.current.renameGroup(GROUP_A, '  新分组  ', 'Group'))
    await waitFor(() => expect(commands.some((request) => (
      request.commands[0]?.type === 'RENAME_GROUP'
    ))).toBe(true))
    expect(commands.find((request) => (
      request.commands[0]?.type === 'RENAME_GROUP'
    ))?.commands).toEqual([{ type: 'RENAME_GROUP', groupId: GROUP_A, expectedTitle: 'Group', title: '新分组' }])

    act(() => result.current.renameGroup(GROUP_A, '   ', 'Group'))
    expect(commands.filter((request) => (
      request.commands[0]?.type === 'RENAME_GROUP'
    ))).toHaveLength(1)
  })

  it('renameNode 发送冻结的 expectedName A 而非远端最新 B，且同名 no-op 仅对比 baseline', async () => {
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    // 1. 基线名称为 'Note' (A)
    const initialNode = result.current.snapshot?.nodes.find((n) => n.id === NODE_NOTE)
    expect(initialNode?.name).toBe('Note')

    // 2. 模拟远端更新到来，节点名称变为 'Remote Note B' (B)
    const remoteSnapshot: CanvasSnapshotDTO = {
      ...snapshot(2),
      nodes: snapshot(2).nodes.map((n) => (n.id === NODE_NOTE ? { ...n, name: 'Remote Note B' } : n)),
    }
    vi.mocked(getCanvas).mockResolvedValue(remoteSnapshot)
    emitCanvasRevision('2')
    await waitFor(() => {
      expect(result.current.snapshot?.nodes.find((n) => n.id === NODE_NOTE)?.name).toBe('Remote Note B')
    })

    const commandsCountBefore = commands.length

    // 3. 同名 no-op：用户输入与编辑起点 baseline 'Note' 相同，即使与远端最新 'Remote Note B' 不同，也绝不发命令
    act(() => {
      result.current.renameNode(NODE_NOTE, '  Note  ', 'Note')
    })
    expect(commands).toHaveLength(commandsCountBefore)

    // 4. 用户提交新名称：无论当前远端快照是 B，命令必须携带编辑起点 A 作为 expectedName
    act(() => {
      result.current.renameNode(NODE_NOTE, 'User Final Name', 'Note')
    })

    await waitFor(() => expect(commands.length).toBe(commandsCountBefore + 1))
    const lastCommand = commands.at(-1)
    expect(lastCommand?.commands).toEqual([
      {
        type: 'RENAME_NODE',
        nodeId: NODE_NOTE,
        expectedName: 'Note', // 严格为基线 A，绝非 'Remote Note B'
        name: 'User Final Name',
      },
    ])
  })

  it('renameGroup 发送冻结的 expectedTitle A 而非远端最新 B，且同名 no-op 仅对比 baseline', async () => {
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    // 1. 基线标题为 'Group' (A)
    const initialGroup = result.current.snapshot?.groups.find((g) => g.id === GROUP_A)
    expect(initialGroup?.title).toBe('Group')

    // 2. 模拟远端更新到来，分组标题变为 'Remote Group B' (B)
    const remoteSnapshot: CanvasSnapshotDTO = {
      ...snapshot(3),
      groups: snapshot(3).groups.map((g) => (g.id === GROUP_A ? { ...g, title: 'Remote Group B' } : g)),
    }
    vi.mocked(getCanvas).mockResolvedValue(remoteSnapshot)
    emitCanvasRevision('3')
    await waitFor(() => {
      expect(result.current.snapshot?.groups.find((g) => g.id === GROUP_A)?.title).toBe('Remote Group B')
    })

    const commandsCountBefore = commands.length

    // 3. 同名 no-op：输入与 baseline 'Group' 相同，不发命令
    act(() => {
      result.current.renameGroup(GROUP_A, '  Group  ', 'Group')
    })
    expect(commands).toHaveLength(commandsCountBefore)

    // 4. 用户提交新标题：命令必须携带编辑起点 A 作为 expectedTitle
    act(() => {
      result.current.renameGroup(GROUP_A, 'User Final Group', 'Group')
    })

    await waitFor(() => expect(commands.length).toBe(commandsCountBefore + 1))
    const lastCommand = commands.at(-1)
    expect(lastCommand?.commands).toEqual([
      {
        type: 'RENAME_GROUP',
        groupId: GROUP_A,
        expectedTitle: 'Group', // 严格为基线 A，绝非 'Remote Group B'
        title: 'User Final Group',
      },
    ])
  })

  it('ungroups a member only after its dragged bounds fully leave the Group body', async () => {
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    act(() => {
      result.current.moveNodes([{
        id: NODE_FN,
        kind: 'resource',
        transform: { x: 760, y: 100, width: 320, height: 260 },
      }])
      result.current.commitTransforms()
    })
    await waitFor(() => expect(commands.some((request) => (
      request.commands[0]?.type === 'UPDATE_NODE_TRANSFORM'
    ))).toBe(true))
    expect(commands.some((request) => (
      request.commands.some((command) => command.type === 'SET_NODE_GROUP')
    ))).toBe(false)

    act(() => {
      result.current.moveNodes([{
        id: NODE_FN,
        kind: 'resource',
        transform: { x: 800, y: 100, width: 320, height: 260 },
      }])
      result.current.commitTransforms()
    })
    await waitFor(() => expect(commands.some((request) => (
      request.commands.some((command) => command.type === 'SET_NODE_GROUP')
    ))).toBe(true))
    const detachBatch = commands.find((request) => (
      request.commands.some((command) => command.type === 'SET_NODE_GROUP')
    ))
    expect(detachBatch?.commands).toEqual([
      {
        type: 'UPDATE_NODE_TRANSFORM',
        nodeId: NODE_FN,
        transform: { x: 800, y: 100, width: 320, height: 260 },
      },
      {
        type: 'SET_NODE_GROUP',
        nodeId: NODE_FN,
        expectedGroupId: GROUP_A,
        groupId: null,
      },
    ])
  })

  it('persists a text-editor rename together with the markdown update', async () => {
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))
    const node = result.current.snapshot?.nodes.find((item) => item.id === NODE_NOTE)
    expect(node?.name).toBe('Note')

    act(() => result.current.nodeCallbacks.editTextNode(result.current.snapshot?.nodes[0] as never))
    act(() => result.current.setTextEditorDraft({ name: 'Note v2', markdown: 'updated' }))
    act(() => result.current.saveTextEditor())
    await waitFor(() => expect(commands.some((request) => (
      request.commands[0]?.type === 'SET_NODE_RESOURCES'
    ))).toBe(true))
    const body = commands.find((request) => (
      request.commands[0]?.type === 'SET_NODE_RESOURCES'
    ))
    expect(body?.commands).toEqual([
      {
        type: 'SET_NODE_RESOURCES',
        nodeId: NODE_NOTE,
        expectedResourceIds: [RES_NOTE],
        resources: [{ type: 'TEXT', name: 'text', textContent: 'updated' }],
      },
      { type: 'RENAME_NODE', nodeId: NODE_NOTE, expectedName: 'Note', name: 'Note v2' },
    ])

    await waitFor(() => expect(result.current.state.textEditor).toBeNull())
    act(() => result.current.nodeCallbacks.editTextNode(result.current.snapshot?.nodes[0] as never))
    act(() => result.current.setTextEditorDraft({ name: 'Note v2', markdown: 'again' }))
    act(() => result.current.saveTextEditor())
    await waitFor(() => expect(commands.filter((request) => (
      request.commands[0]?.type === 'SET_NODE_RESOURCES'
    ))).toHaveLength(2))
    const second = commands.filter((request) => (
      request.commands[0]?.type === 'SET_NODE_RESOURCES'
    ))[1]
    expect(second?.commands).toEqual([
      {
        type: 'SET_NODE_RESOURCES',
        nodeId: NODE_NOTE,
        expectedResourceIds: expect.any(Array),
        resources: [{ type: 'TEXT', name: 'text', textContent: 'again' }],
      },
    ])
  })

  it.each([false, true])('retains the text CAS basis after a peer saves (reopen draft: %s)', async (reopen) => {
    // Model atomic server CAS: reject a stale batch, rather than force a 409 regardless of its preconditions.
    vi.mocked(postCanvasCommands).mockImplementation(async (_canvasId, request) => {
      commands.push(request)
      const node = current.nodes.find(item => item.id === NODE_NOTE)!
      for (const command of request.commands) {
        const resources = command.type === 'SET_NODE_RESOURCES' && command.expectedResourceIds
        const staleResources = resources && (resources.length !== node.resources.length
          || resources.some((id, index) => id !== node.resources[index].id))
        const staleName = command.type === 'RENAME_NODE' && command.expectedName !== node.name
        if (staleResources || staleName) {
          throw new ApiError('stale', 409, 'CANVAS_CONFLICT', {
            conflicts: [{ type: 'STALE_NODE', nodeId: NODE_NOTE, group: 'RESOURCES', current: node }],
          })
        }
      }
      current = applyCommandBatch(current, request.commands)
      return diffPatch(current)
    })
    const mount = (viewSlot: number) => renderHook(() => useCanvasController(CANVAS_ID, viewSlot, USER_ID), { wrapper: Wrapper })
    const open = ({ result }: ReturnType<typeof mount>) => act(() => {
      result.current.editTextNode(projectCanvasSnapshot(result.current.snapshot!).resourceNodes.find(node => node.id === NODE_NOTE)!)
    })
    const a = mount(0)
    let b = mount(1)
    await waitFor(() => expect(b.result.current.snapshot?.document.id).toBe(CANVAS_ID))
    await waitFor(() => expect(a.result.current.snapshot?.document.id).toBe(CANVAS_ID))
    open(a)
    open(b)
    act(() => b.result.current.setTextEditorDraft({ name: 'B title', markdown: 'B text' }))
    await waitFor(async () => expect((await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 1 }))[NODE_NOTE]?.baseline)
      .toMatchObject({ name: 'Note', resourceIds: [RES_NOTE] }))
    if (reopen) b.unmount()

    act(() => a.result.current.setTextEditorDraft({ name: 'A title', markdown: 'A text' }))
    act(() => a.result.current.saveTextEditor())
    await waitFor(() => expect(a.result.current.state.textEditor).toBeNull())
    const aResource = current.nodes.find(node => node.id === NODE_NOTE)!.resources[0]
    expect(aResource.id).not.toBe(RES_NOTE)
    if (reopen) b = mount(1)
    await waitFor(() => {
      expect(b.result.current.snapshot?.nodes.find(node => node.id === NODE_NOTE)?.resources[0]).toEqual(aResource)
      expect(b.result.current.state.drafts[NODE_NOTE]?.text?.markdown).toBe('B text')
    })
    if (reopen) open(b)
    act(() => b.result.current.saveTextEditor())
    await waitFor(() => expect(b.result.current.state.conflictKind).toBe('terminal'))
    expect(commands[1].commands).toMatchObject([
      { type: 'SET_NODE_RESOURCES', expectedResourceIds: [RES_NOTE] },
      { type: 'RENAME_NODE', expectedName: 'Note', name: 'B title' },
    ])
    expect(current.nodes.find(node => node.id === NODE_NOTE)).toMatchObject({ name: 'A title', resources: [{ textContent: 'A text' }] })
    expect(b.result.current.state.textEditor).toMatchObject({ name: 'B title', markdown: 'B text' })
    expect(b.result.current.state.drafts[NODE_NOTE]?.text?.markdown).toBe('B text')
    expect(commands).toHaveLength(2)

    await act(async () => { await b.result.current.retryDraft(NODE_NOTE) })
    expect(commands[2].commands).toMatchObject([
      { type: 'SET_NODE_RESOURCES', expectedResourceIds: [aResource.id] },
      { type: 'RENAME_NODE', expectedName: 'A title', name: 'B title' },
    ])
    expect(current.nodes.find(node => node.id === NODE_NOTE)).toMatchObject({ name: 'B title', resources: [{ textContent: 'B text' }] })
    expect(b.result.current.state.textEditor).toBeNull()
  })

  it('does not publish a late patch over the newer shared snapshot', async () => {
    const late = deferred<CanvasPatchDTO>()
    let firstPatch!: CanvasPatchDTO
    vi.mocked(postCanvasCommands).mockImplementationOnce(async (_canvasId, request) => {
      commands.push(request)
      current = applyCommandBatch(current, request.commands)
      firstPatch = diffPatch(current)
      return late.promise
    })
    const a = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    const b = renderHook(() => useCanvasController(CANVAS_ID, 1, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(a.result.current.snapshot?.document.revision).toBe('0'))
    await waitFor(() => expect(b.result.current.snapshot?.document.revision).toBe('0'))
    act(() => a.result.current.renameNode(NODE_NOTE, 'First', 'Note'))
    await waitFor(() => expect(commands).toHaveLength(1))
    // Closing A leaves its in-flight ACK active, but its queue no longer observes newer snapshots.
    a.unmount()
    act(() => b.result.current.renameNode(NODE_NOTE, 'Second', 'First'))
    await waitFor(() => expect(b.result.current.snapshot?.document.revision).toBe('2'))

    const key = queryKeys.studio.canvas(CANVAS_ID)
    const revisions: string[] = []
    const unsubscribe = queryClient.getQueryCache().subscribe(() => {
      const snapshot = queryClient.getQueryData<CanvasSnapshotDTO>(key)
      if (snapshot) revisions.push(snapshot.document.revision)
    })
    try {
      await act(async () => { late.resolve(firstPatch) })
      await waitFor(async () => expect(await loadCanvasOperations(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })).toEqual([]))
      expect(revisions).not.toContain('1')
      expect(queryClient.getQueryData<CanvasSnapshotDTO>(key)?.document.revision).toBe('2')
    } finally {
      unsubscribe()
    }
  })

  it('allocates unique aliases from the command queue snapshot across rapid creates and uploads', async () => {
    vi.mocked(storageService.reserveUpload).mockResolvedValue({
      id: 'eeeeeeee-0000-4000-8000-000000000090',
      type: 'READY',
      blobId: 'blob-existing',
      expiresAt: 1786320900000,
      originalWidth: null,
      originalHeight: null,
      storedWidth: null,
      storedHeight: null,
    })
    vi.mocked(storageService.completeUpload).mockImplementation(async (uploadId) => ({
      id: uploadId,
      type: 'READY',
      blobId: 'blob-dedup',
      expiresAt: 1786320900000,
      originalWidth: null,
      originalHeight: null,
      storedWidth: null,
      storedHeight: null,
    }))

    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.models).toHaveLength(1))

    act(() => {
      result.current.createFunctionNode('IMAGE')
      result.current.createFunctionNode('IMAGE')
    })
    await waitFor(() => expect(commands.filter((request) => (
      request.commands[0]?.type === 'CREATE_NODE'
    ))).toHaveLength(2))

    act(() => {
      result.current.createTextNode()
      result.current.setTextEditorDraft({ name: '  图像函数  ' })
    })
    act(() => result.current.saveTextEditor())
    await waitFor(() => expect(commands.filter((request) => (
      request.commands[0]?.type === 'CREATE_NODE'
    ))).toHaveLength(3))

    await act(async () => {
      await result.current.uploadFiles([
        new File(['one'], 'same.heic'),
        new File(['two'], 'same.heic'),
      ])
    })

    const aliases = commands.flatMap((request) => request.commands.flatMap((command) => (
      command.type === 'CREATE_NODE'
        ? [command.name]
        : []
    )))
    expect(aliases).toEqual([
      '图像函数',
      '图像函数 2',
      '图像函数 3',
      'same.heic',
      'same.heic 2',
    ])
  })

  it('flushes config before start, projects RUNNING without polling, converges via version events, and cancels', async () => {
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    act(() => {
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', {
        prompt: 'new prompt',
        references: [],
        parameters: { ratio: 'AUTO' },
      })
    })
    await act(async () => {
      await result.current.startFunctionRun(NODE_FN)
    })

    expect(commands.at(-1)?.commands).toEqual([{
      type: 'SET_NODE_FUNCTION',
      nodeId: NODE_FN,
      expectedFunction: {
        name: 'fake-image',
        args: {
          prompt: 'old prompt',
          ratio: 'AUTO',
          references: [],
        },
      },
      function: {
        name: 'fake-image',
        args: {
          prompt: 'new prompt',
          ratio: 'AUTO',
          references: [],
        },
      },
    }])
    expect(startCanvasFunctionRun).toHaveBeenCalledWith(
      CANVAS_ID,
      NODE_FN,
      {
        requestId: expect.stringMatching(/^[0-9a-f-]{36}$/i),
        expectedVersion: FUNCTION_VERSION_A,
      },
    )
    expect(vi.mocked(postCanvasCommands).mock.invocationCallOrder[0]).toBeLessThan(
      vi.mocked(startCanvasFunctionRun).mock.invocationCallOrder[0] ?? Number.MAX_SAFE_INTEGER,
    )

    await waitFor(() => {
      expect(result.current.snapshot?.nodes.find((node) => node.id === NODE_FN)?.run?.status).toBe('RUNNING')
    })
    expect(getCanvasFunctionRun).not.toHaveBeenCalled()

    const steps: Record<string, CanvasFunctionRunDTO> = {
      '1': {
        nodeId: NODE_FN,
        requestId: REQUEST_STARTED,
        status: 'RUNNING',
        stage: 'QUEUED',
        error: null,
        updatedAt: 1786291201000,
      },
      '2': {
        nodeId: NODE_FN,
        requestId: REQUEST_STARTED,
        status: 'RUNNING',
        stage: 'CHECKPOINTED',
        error: null,
        updatedAt: 1786291202000,
      },
      '3': {
        nodeId: NODE_FN,
        requestId: REQUEST_STARTED,
        status: 'FAILED',
        stage: 'FAILED',
        error: 'fake failure',
        updatedAt: 1786291203000,
      },
    }

    current = snapshotWithRun(2, steps['2']!)
    emitCanvasRevision('2')
    await waitFor(() => {
      expect(result.current.snapshot?.nodes.find((node) => node.id === NODE_FN)?.run?.stage).toBe('CHECKPOINTED')
    })
    expect(getCanvasFunctionRun).not.toHaveBeenCalled()

    current = snapshotWithRun(3, steps['3']!)
    emitCanvasRevision('3')
    await waitFor(() => {
      expect(result.current.snapshot?.nodes.find((node) => node.id === NODE_FN)?.run?.status).toBe('FAILED')
    })
    expect(getCanvasFunctionRun).not.toHaveBeenCalled()

    await act(async () => {
      await result.current.cancelFunctionRun(NODE_FN, REQUEST_STARTED)
    })
    expect(cancelCanvasFunctionRun).toHaveBeenCalledWith(
      CANVAS_ID,
      NODE_FN,
      { requestId: REQUEST_STARTED },
    )
  })

  it('captures the clicked catalog version before flush and keeps it when the catalog is mutated in place mid-flush', async () => {
    // 测试意图：点击后 flush 阻塞期间，查询缓存里同一个 version 对象被原地改写（不是换目录数组），
    // 仍必须发送点击前看到的版本（A）；这不是「换一个目录数组」的弱化版本。
    // 目录项持有同一个 version 对象引用，测试在 flush 期间原地改写它。
    const catalogVersion = { ...FUNCTION_VERSION_A }
    vi.mocked(listCanvasFunctions).mockResolvedValue([{
      version: catalogVersion,
      name: 'fake-image',
      description: 'Fake Image',
      outputs: [{ kind: 'IMAGE', name: null }],
      argsSchema: {
        type: 'object',
        properties: {
          prompt: { type: 'string' },
          ratio: { type: 'string', enum: ['AUTO'] },
          references: { type: 'array', items: { type: 'resourceReference' } },
        },
      },
      referencePolicy: { allowedKinds: ['IMAGE'], maxReferences: 1, maxByKind: {} },
      available: true,
      unavailableReason: null,
    }])

    const flushGate = deferred<CanvasPatchDTO>()
    vi.mocked(postCanvasCommands).mockImplementation(async (_canvasId, request) => {
      commands.push(request)
      await flushGate.promise
      current = applyCommandBatch(current, request.commands)
      return diffPatch(current)
    })

    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))
    await waitFor(() => expect(result.current.models).toHaveLength(1))
    // 确认查询缓存持有的就是同一个对象引用（否则本用例不成立）
    expect(result.current.models[0]?.version).toBe(catalogVersion)

    act(() => {
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', {
        prompt: 'new prompt',
        references: [],
        parameters: { ratio: 'AUTO' },
      })
    })

    let startPromise: Promise<void> = Promise.resolve()
    act(() => {
      startPromise = result.current.startFunctionRun(NODE_FN)
    })
    // flush 已把配置命令发往服务端且仍被阻塞
    await waitFor(() => expect(postCanvasCommands).toHaveBeenCalled())

    // 阻塞期间原地换版：改写查询缓存里同一个 version 对象
    catalogVersion.definitionFingerprint = FUNCTION_VERSION_B.definitionFingerprint

    await act(async () => {
      flushGate.resolve(diffPatch(current))
      await startPromise
    })

    expect(startCanvasFunctionRun).toHaveBeenCalledTimes(1)
    expect(startCanvasFunctionRun).toHaveBeenCalledWith(CANVAS_ID, NODE_FN, {
      requestId: expect.stringMatching(/^[0-9a-f-]{36}$/i),
      expectedVersion: FUNCTION_VERSION_A,
    })
    expect(loadPendingFunctionRun(USER_ID, CANVAS_ID, NODE_FN)).toBeNull()
  })

  it('does not flush or POST when the node function has no catalog definition', async () => {
    // 测试意图：目录缺少该函数定义时，点击必须 0 flush、0 POST（不得凭空构造请求）。
    vi.mocked(listCanvasFunctions).mockResolvedValue([])
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(listCanvasFunctions).toHaveBeenCalled())
    await act(async () => {
      await Promise.resolve()
    })

    act(() => {
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', {
        prompt: 'new prompt',
        references: [],
        parameters: { ratio: 'AUTO' },
      })
    })
    await act(async () => {
      await result.current.startFunctionRun(NODE_FN)
    })

    expect(postCanvasCommands).not.toHaveBeenCalled()
    expect(startCanvasFunctionRun).not.toHaveBeenCalled()
    expect(result.current.state.toast).toContain('目录版本')
  })

  it('clears the pending attempt and asks for a catalog refresh on 409 without auto-retrying', async () => {
    // 测试意图：409 表示接纳被目录版本围栏拒绝——清 pending、提示手动刷新、绝不自动重提。
    vi.mocked(startCanvasFunctionRun).mockRejectedValueOnce(
      new ApiError('catalog changed', 409, 'CONFLICT'),
    )
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))
    await waitFor(() => expect(result.current.models).toHaveLength(1))

    await act(async () => {
      await result.current.startFunctionRun(NODE_FN)
    })

    expect(startCanvasFunctionRun).toHaveBeenCalledTimes(1)
    expect(getCanvasFunctionRun).not.toHaveBeenCalled()
    expect(loadPendingFunctionRun(USER_ID, CANVAS_ID, NODE_FN)).toBeNull()
    // 不武断断言 409 一定是「目录已变化」，但必须要求刷新目录后重新确认
    expect(result.current.state.toast).toContain('刷新函数目录后重新确认运行')
    expect(result.current.state.toast).not.toContain('目录已变化')
    // 目录被标记失效后重新拉取，用户能看到新目录
    await waitFor(() => expect(listCanvasFunctions).toHaveBeenCalledTimes(2))
  })

  it('does not poll RUNNING nodes loaded from the authoritative snapshot', async () => {
    current = snapshotWithRun(1, {
      nodeId: NODE_FN,
      requestId: REQUEST_STARTED,
      status: 'RUNNING',
      stage: 'QUEUED',
      error: null,
      updatedAt: 1786291201000,
    })
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    await new Promise((resolve) => setTimeout(resolve, 60))
    expect(getCanvasFunctionRun).not.toHaveBeenCalled()
  })

  it('replays the create/start/checkpoint/terminal version sequence and converges replaced output', async () => {
    current = snapshot(1)
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.revision).toBe('1'))

    await act(async () => {
      await result.current.startFunctionRun(NODE_FN)
    })
    await waitFor(() => {
      expect(result.current.snapshot?.nodes.find((node) => node.id === NODE_FN)?.run?.status).toBe('RUNNING')
    })
    expect(getCanvasFunctionRun).not.toHaveBeenCalled()

    const terminal = snapshotWithRun(4, {
      nodeId: NODE_FN,
      requestId: REQUEST_STARTED,
      status: 'SUCCEEDED',
      stage: 'SUCCEEDED',
      error: null,
      updatedAt: 1786291203000,
    })
    terminal.nodes = terminal.nodes.map((node) => node.id === NODE_FN ? {
      ...node,
      resources: [{
        type: 'BLOB',
        id: 'ffffffff-0000-4000-8000-000000000031',
        canvasId: CANVAS_ID,
        ownerNodeId: NODE_FN,
        resourceIndex: 0,
        blobId: 'blob-new-output',
        name: 'new-output.png',
        kind: 'IMAGE',
        mediaType: 'image/png',
        sizeBytes: '4',
        width: null,
        height: null,
        durationMs: null,
        createdAt: 1786291203000,
      }],
    } : node)

    current = terminal
    emitCanvasRevision('4')
    await waitFor(() => {
      expect(result.current.snapshot?.document.revision).toBe('4')
    })
    const node = result.current.snapshot?.nodes.find((item) => item.id === NODE_FN)
    expect(node?.resources).toHaveLength(1)
    expect(node?.resources[0]?.id).toBe('ffffffff-0000-4000-8000-000000000031')
  })

  it('ignores a stale local cancel response for an older request', async () => {
    current = snapshotWithRun(1, {
      nodeId: NODE_FN,
      requestId: REQUEST_CURRENT,
      status: 'RUNNING',
      stage: 'QUEUED',
      error: null,
      updatedAt: 1786291201000,
    })
    const cancelDeferred = deferred<CanvasFunctionRunDTO>()
    vi.mocked(cancelCanvasFunctionRun).mockImplementationOnce(() => cancelDeferred.promise)

    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    void result.current.cancelFunctionRun(NODE_FN, REQUEST_OLD)
    await waitFor(() => expect(cancelCanvasFunctionRun).toHaveBeenCalledTimes(1))

    act(() => {
      cancelDeferred.resolve({
        nodeId: NODE_FN,
        requestId: REQUEST_OLD,
        status: 'CANCELLED',
        stage: 'CANCELLED',
        error: null,
        updatedAt: 1786291200000,
      })
    })

    expect(result.current.snapshot?.nodes.find((node) => node.id === NODE_FN)?.run).toMatchObject({
      requestId: REQUEST_CURRENT,
      status: 'RUNNING',
    })
  })

  it('projects a fresh start B over the terminal run A (basis-CAS)', async () => {
    vi.mocked(getCanvas).mockResolvedValue(snapshotWithRun(1, {
      nodeId: NODE_FN,
      requestId: REQUEST_STARTED,
      status: 'SUCCEEDED',
      stage: 'SUCCEEDED',
      error: null,
      updatedAt: 1786291201000,
    }))
    vi.mocked(startCanvasFunctionRun).mockResolvedValue({
      nodeId: NODE_FN,
      requestId: REQUEST_NEW,
      status: 'RUNNING',
      stage: 'QUEUED',
      error: null,
      updatedAt: 1786291204000,
    })
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    await act(async () => {
      await result.current.startFunctionRun(NODE_FN)
    })

    await waitFor(() => {
      expect(result.current.snapshot?.nodes.find((node) => node.id === NODE_FN)?.run).toMatchObject({
        requestId: REQUEST_NEW,
        status: 'RUNNING',
        stage: 'QUEUED',
      })
    })
    expect(result.current.snapshot?.document.revision).toBe('1')
  })

  it('ignores an in-flight start B response once an authoritative C run arrived', async () => {
    current = snapshotWithRun(1, {
      nodeId: NODE_FN,
      requestId: REQUEST_STARTED,
      status: 'SUCCEEDED',
      stage: 'SUCCEEDED',
      error: null,
      updatedAt: 1786291201000,
    })
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    const startDeferred = deferred<CanvasFunctionRunDTO>()
    vi.mocked(startCanvasFunctionRun).mockImplementationOnce(() => startDeferred.promise)
    void result.current.startFunctionRun(NODE_FN)
    await waitFor(() => expect(startCanvasFunctionRun).toHaveBeenCalledTimes(1))

    current = snapshotWithRun(2, {
      nodeId: NODE_FN,
      requestId: REQUEST_CURRENT,
      status: 'RUNNING',
      stage: 'CHECKPOINTED',
      error: null,
      updatedAt: 1786291205000,
    })
    emitCanvasRevision('2')
    await waitFor(() => {
      expect(result.current.snapshot?.nodes.find((node) => node.id === NODE_FN)?.run?.requestId)
        .toBe(REQUEST_CURRENT)
    })

    await act(async () => {
      startDeferred.resolve({
        nodeId: NODE_FN,
        requestId: REQUEST_NEW,
        status: 'RUNNING',
        stage: 'QUEUED',
        error: null,
        updatedAt: 1786291440000,
      })
    })

    expect(result.current.snapshot?.nodes.find((node) => node.id === NODE_FN)?.run).toMatchObject({
      requestId: REQUEST_CURRENT,
      status: 'RUNNING',
      stage: 'CHECKPOINTED',
    })
    expect(result.current.snapshot?.document.revision).toBe('2')
  })

  it('skips the current version event and refreshes snapshots for newer versions, reconnect, and resync', async () => {
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))
    expect(getCanvas).toHaveBeenCalledTimes(1)

    emitCanvasRevision('0')
    await new Promise((resolve) => setTimeout(resolve, 30))
    expect(getCanvas).toHaveBeenCalledTimes(1)

    current = snapshot(2)
    emitCanvasRevision('2')
    await waitFor(() => expect(getCanvas).toHaveBeenCalledTimes(2))
    await waitFor(() => expect(result.current.snapshot?.document.revision).toBe('2'))

    current = snapshot(3)
    emitCanvasSubscribed('3')
    await waitFor(() => expect(getCanvas).toHaveBeenCalledTimes(3))

    current = snapshot(4)
    emitCanvasResync()
    await waitFor(() => expect(getCanvas).toHaveBeenCalledTimes(4))
  })

  it.each(['single', 'selection', 'in-flight'] as const)('uses only its own save ACK for %s deletion with no late save', async (mode) => {
    // Hold the delete ACK to exercise edits attempted while the target still renders.
    const deleteAck = deferred<CanvasPatchDTO>()
    vi.mocked(postCanvasCommands)
      .mockImplementationOnce(async (_id, request) => {
        commands.push(request)
        current = applyCommandBatch(current, request.commands)
        return diffPatch(current)
      })
      .mockImplementationOnce(async (_id, request) => {
        commands.push(request)
        return deleteAck.promise
      })
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))
    act(() => result.current.setSelection([NODE_FN, NODE_NOTE, `group:${GROUP_A}`]))

    const editedConfig = { prompt: 'local edit', references: [], parameters: { ratio: 'AUTO' } }
    const originalFunction = current.nodes.find((node) => node.id === NODE_FN)?.function
    let deletion: Promise<void> | undefined
    act(() => {
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', editedConfig)
      if (mode === 'in-flight') {
        void result.current.flushFunctionConfig(NODE_FN)
      }
      deletion = mode === 'selection' ? result.current.deleteSelection() : result.current.deleteNode(NODE_FN)
    })

    await waitFor(() => expect(commands).toHaveLength(2))
    const savedFunction = { name: 'fake-image', args: { prompt: 'local edit', references: [], ratio: 'AUTO' } }
    expect(commands[0]?.commands).toEqual([{
      type: 'SET_NODE_FUNCTION', nodeId: NODE_FN, expectedFunction: originalFunction, function: savedFunction,
    }])
    const deleteFunctionNode = {
      type: 'DELETE_NODE', nodeId: NODE_FN, expectedFunction: savedFunction, expectedResourceIds: [RES_OUTPUT],
    }
    expect(commands[1]?.commands).toEqual(mode === 'selection' ? [
      { type: 'DELETE_GROUP', groupId: GROUP_A, expectedMemberNodeIds: [NODE_FN, NODE_IMG] },
      deleteFunctionNode,
      { type: 'DELETE_NODE', nodeId: NODE_NOTE, expectedFunction: null, expectedResourceIds: [RES_NOTE] },
    ] : [deleteFunctionNode])

    act(() => result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', { ...editedConfig, prompt: 'too late' }))
    expect(result.current.state.drafts[NODE_FN]?.function).toBeUndefined()
    await act(async () => {
      deleteAck.resolve({
        revision: '2',
        nodes: (mode === 'selection' ? [NODE_FN, NODE_NOTE] : [NODE_FN]).map((nodeId) => ({ type: 'REMOVE', nodeId })),
        groups: mode === 'selection' ? [{ type: 'REMOVE', groupId: GROUP_A }] : [],
      })
      await deletion
      await expect(result.current.flushFunctionConfig(NODE_FN)).resolves.toBeUndefined()
    })
    expect(postCanvasCommands).toHaveBeenCalledTimes(2)
    expect(result.current.state.selectedIds).not.toContain(NODE_FN)
    await waitFor(() => expect(result.current.snapshot?.nodes.some((node) => node.id === NODE_FN)).toBe(false))
  })

  it.each(['function', 'null', 'in-flight'] as const)('keeps the %s click baseline when the queue has already seen a remote function', async (mode) => {
    const visible = mode === 'null' ? null : current.nodes.find((node) => node.id === NODE_FN)!.function
    const withFunction = (fn: CanvasResourceNodeDTO['function'], revision: string): CanvasSnapshotDTO => ({
      ...current,
      document: { ...current.document, revision },
      nodes: current.nodes.map((node) => node.id === NODE_FN ? { ...node, function: fn } : node),
    })
    current = withFunction(visible, '0')
    const saveAck = deferred<void>()
    vi.mocked(postCanvasCommands).mockImplementation(async (_id, request) => {
      commands.push(request)
      const remote = current.nodes.find((node) => node.id === NODE_FN)!
      const command = request.commands[0]
      if ((command?.type === 'SET_NODE_FUNCTION' || command?.type === 'DELETE_NODE')
        && JSON.stringify(command.expectedFunction) !== JSON.stringify(remote.function)) {
        throw new ApiError('Conflict', 409, 'CANVAS_CONFLICT', {
          conflicts: [{ type: 'STALE_NODE', group: 'FUNCTION', nodeId: NODE_FN, current: remote }],
        })
      }
      if (command?.type === 'SET_NODE_FUNCTION') {
        await saveAck.promise
      }
      current = applyCommandBatch(current, request.commands)
      return diffPatch(current)
    })
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.revision).toBe('0'))
    // The action held by the UI saw X; allow the queue to observe Y before invoking it.
    const clickedDelete = result.current.deleteNode
    const remoteFunction = { name: 'fake-image', args: { prompt: 'remote edit' } }
    current = withFunction(remoteFunction, '1')
    emitCanvasRevision('1')
    await waitFor(() => expect(result.current.snapshot?.document.revision).toBe('1'))
    act(() => result.current.setSelection([NODE_FN]))
    act(() => {
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', {
        prompt: 'local edit', references: [], parameters: { ratio: 'AUTO' },
      })
    })
    if (mode === 'in-flight') {
      // An ordinary flush had already sent a write based on Y. Its ACK cannot authorize deleting X.
      act(() => { void result.current.flushFunctionConfig(NODE_FN) })
      await waitFor(() => expect(commands).toHaveLength(1))
    }
    await act(async () => {
      const deletion = clickedDelete(NODE_FN)
      saveAck.resolve()
      await deletion
    })
    expect(commands.map((request) => request.commands[0])).toEqual(mode === 'in-flight' ? [
      expect.objectContaining({ type: 'SET_NODE_FUNCTION', expectedFunction: remoteFunction }),
      expect.objectContaining({ type: 'DELETE_NODE', expectedFunction: visible }),
    ] : [expect.objectContaining({ type: 'SET_NODE_FUNCTION', expectedFunction: visible })])
    expect(result.current.state.conflictKind).toBe('terminal')
    expect(result.current.state.conflictMessage).toContain('画布已在其他位置更新')
    expect(result.current.state.selectedIds).toEqual([NODE_FN])
    expect(current.nodes.find((node) => node.id === NODE_FN)?.function?.args)
      .toMatchObject({ prompt: mode === 'in-flight' ? 'local edit' : 'remote edit' })
  })

  it.each([
    ['FUNCTION', false], ['RESOURCES', false], ['FUNCTION', true],
  ] as const)('preserves CAS during remote %s advance (second draft: %s)', async (field, queuedDraft) => {
    const saveAck = deferred<CanvasPatchDTO>()
    vi.mocked(postCanvasCommands)
      .mockImplementationOnce(async (_id, request) => {
        current = applyCommandBatch(current, request.commands)
        return saveAck.promise
      })
      .mockImplementationOnce(async (_id, request) => {
        const remote = current.nodes.find((node) => node.id === NODE_FN)!
        const command = request.commands[0]
        expect(command?.type).toBe(queuedDraft ? 'SET_NODE_FUNCTION' : 'DELETE_NODE')
        if (command?.type !== 'DELETE_NODE' && command?.type !== 'SET_NODE_FUNCTION') {
          throw new Error('expected function save or node deletion')
        }
        if (field === 'FUNCTION') {
          expect(command.expectedFunction?.args).toMatchObject({ prompt: 'local edit' })
          expect(command.expectedFunction).not.toEqual(remote.function)
        } else {
          expect(command.expectedFunction).toEqual(remote.function)
          expect(command).toMatchObject({ expectedResourceIds: [RES_OUTPUT] })
          if (command.type !== 'DELETE_NODE') throw new Error('expected DELETE_NODE')
          expect(command.expectedResourceIds).not.toEqual(remote.resources.map((resource) => resource.id))
        }
        throw new ApiError('Conflict', 409, 'CANVAS_CONFLICT', {
          conflicts: [{ type: 'STALE_NODE', group: field, nodeId: NODE_FN, current: remote }],
        })
      })
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))
    act(() => result.current.setSelection([NODE_FN]))
    let deletion: Promise<void> | undefined
    act(() => {
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', {
        prompt: 'local edit', references: [], parameters: { ratio: 'AUTO' },
      })
      if (queuedDraft) {
        void result.current.flushFunctionConfig(NODE_FN).catch(() => undefined)
        result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', {
          prompt: 'second local edit', references: [], parameters: { ratio: 'AUTO' },
        })
      }
      deletion = result.current.deleteNode(NODE_FN)
    })
    await waitFor(() => expect(postCanvasCommands).toHaveBeenCalledTimes(1))
    const localPatch = diffPatch(current)
    current = {
      ...current,
      document: { ...current.document, revision: '2' },
      nodes: current.nodes.map((node) => node.id !== NODE_FN ? node : field === 'FUNCTION'
        ? { ...node, function: { name: 'fake-image', args: { prompt: 'remote edit' } } }
        : { ...node, resources: [] }),
    }
    // Deliver a newer authoritative snapshot before the response to our own write.
    emitCanvasRevision('2')
    await waitFor(() => expect(result.current.snapshot?.document.revision).toBe('2'))
    await act(async () => {
      saveAck.resolve(localPatch)
      await deletion
    })
    expect(postCanvasCommands).toHaveBeenCalledTimes(2)
    expect(result.current.state.conflictMessage).toContain('画布已在其他位置更新')
    expect(result.current.state.selectedIds).toEqual([NODE_FN])
  })

  it.each(['single', 'selection'] as const)('stops %s deletion if the function save fails', async (mode) => {
    vi.mocked(postCanvasCommands).mockRejectedValueOnce(new ApiError('save failed', 400))
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))
    act(() => result.current.setSelection([NODE_FN, NODE_NOTE]))
    await act(async () => {
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', {
        prompt: 'keep draft', references: [], parameters: { ratio: 'AUTO' },
      })
      await (mode === 'single' ? result.current.deleteNode(NODE_FN) : result.current.deleteSelection())
    })
    expect(postCanvasCommands).toHaveBeenCalledExactlyOnceWith(CANVAS_ID, expect.objectContaining({
      commands: [expect.objectContaining({ type: 'SET_NODE_FUNCTION', nodeId: NODE_FN })],
    }), expect.anything())
    expect(result.current.state.toast).toBe('画布操作失败，请重试。')
    expect(result.current.state.selectedIds).toEqual([NODE_FN, NODE_NOTE])
    expect(result.current.state.drafts[NODE_FN]?.function?.args).toMatchObject({ prompt: 'keep draft' })
  })

  it('does not continue deletion in a remounted canvas after the old save ACK', async () => {
    const nextCanvasId = '99999999-4b9f-4c5d-9e6f-1a2b3c4d5e6f'
    const saveAck = deferred<CanvasPatchDTO>()
    vi.mocked(postCanvasCommands).mockImplementationOnce(async (_id, request) => {
      current = applyCommandBatch(current, request.commands)
      return saveAck.promise
    })
    vi.mocked(getCanvas).mockImplementation(async (id) => id === nextCanvasId
      ? { ...snapshot(), document: { ...snapshot().document, id } }
      : current)
    const { result, unmount } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))
    let deletion: Promise<void> | undefined
    act(() => {
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', {
        prompt: 'old canvas only', references: [], parameters: { ratio: 'AUTO' },
      })
      deletion = result.current.deleteNode(NODE_FN)
    })
    await waitFor(() => expect(postCanvasCommands).toHaveBeenCalledTimes(1))
    unmount()
    const next = renderHook(() => useCanvasController(nextCanvasId, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(next.result.current.snapshot?.document.id).toBe(nextCanvasId))
    await act(async () => {
      saveAck.resolve(diffPatch(current))
      await deletion
    })
    expect(postCanvasCommands).toHaveBeenCalledTimes(1)
    expect(next.result.current.snapshot?.nodes.find((node) => node.id === NODE_FN)?.function?.args)
      .toMatchObject({ prompt: 'old prompt' })
  })

  it('retains a failed config draft so start retries the save before posting the run', async () => {
    vi.mocked(postCanvasCommands).mockRejectedValueOnce(new ApiError('save failed', 400))
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    act(() => {
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', {
        prompt: 'retry prompt',
        references: [],
        parameters: { ratio: 'AUTO' },
      })
    })
    await act(async () => {
      await expect(result.current.flushFunctionConfig(NODE_FN)).rejects.toThrow('save failed')
    })
    expect(startCanvasFunctionRun).not.toHaveBeenCalled()

    await act(async () => {
      await result.current.startFunctionRun(NODE_FN)
    })

    expect(postCanvasCommands).toHaveBeenCalledTimes(2)
    expect(commands.at(-1)?.commands).toEqual([{
      type: 'SET_NODE_FUNCTION',
      nodeId: NODE_FN,
      expectedFunction: {
        name: 'fake-image',
        args: {
          prompt: 'old prompt',
          ratio: 'AUTO',
          references: [],
        },
      },
      function: {
        name: 'fake-image',
        args: {
          prompt: 'retry prompt',
          ratio: 'AUTO',
          references: [],
        },
      },
    }])
    expect(vi.mocked(postCanvasCommands).mock.invocationCallOrder[1]).toBeLessThan(
      vi.mocked(startCanvasFunctionRun).mock.invocationCallOrder[0] ?? Number.MAX_SAFE_INTEGER,
    )
  })

  it('deduplicates concurrent flushes and drains a newer draft before start', async () => {
    const firstSave = deferred<CanvasPatchDTO>()
    const secondSave = deferred<CanvasPatchDTO>()
    vi.mocked(postCanvasCommands)
      .mockImplementationOnce(async (_canvasId, request) => {
        commands.push(request)
        return firstSave.promise
      })
      .mockImplementationOnce(async (_canvasId, request) => {
        commands.push(request)
        return secondSave.promise
      })
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    act(() => {
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', {
        prompt: 'first prompt',
        references: [],
        parameters: { ratio: 'AUTO' },
      })
    })

    let firstFlush!: Promise<unknown>
    let duplicateFlush!: Promise<unknown>
    let start!: Promise<unknown>
    act(() => {
      firstFlush = result.current.flushFunctionConfig(NODE_FN)
      duplicateFlush = result.current.flushFunctionConfig(NODE_FN)
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', {
        prompt: 'latest prompt',
        references: [],
        parameters: { ratio: 'AUTO' },
      })
      start = result.current.startFunctionRun(NODE_FN)
    })

    await waitFor(() => expect(postCanvasCommands).toHaveBeenCalledTimes(1))

    await act(async () => {
      firstSave.resolve(diffPatch(snapshot(1)))
      await firstSave.promise
    })
    await waitFor(() => expect(postCanvasCommands).toHaveBeenCalledTimes(2))
    expect(startCanvasFunctionRun).not.toHaveBeenCalled()
    expect(commands.map((request) => request.commands)).toEqual([
      [{
        type: 'SET_NODE_FUNCTION',
        nodeId: NODE_FN,
        expectedFunction: {
          name: 'fake-image',
          args: {
            prompt: 'old prompt',
            ratio: 'AUTO',
            references: [],
          },
        },
        function: {
          name: 'fake-image',
          args: {
            prompt: 'first prompt',
            ratio: 'AUTO',
            references: [],
          },
        },
      }],
      [{
        type: 'SET_NODE_FUNCTION',
        nodeId: NODE_FN,
        expectedFunction: {
          name: 'fake-image',
          args: {
            prompt: 'old prompt',
            ratio: 'AUTO',
            references: [],
          },
        },
        function: {
          name: 'fake-image',
          args: {
            prompt: 'latest prompt',
            ratio: 'AUTO',
            references: [],
          },
        },
      }],
    ])

    await act(async () => {
      secondSave.resolve(diffPatch(snapshot(2)))
      const [saved, duplicate] = await Promise.all([firstFlush, duplicateFlush, start])
      expect(duplicateFlush).toBe(firstFlush)
      expect(duplicate).toBe(saved)
      expect(saved).toMatchObject({ name: 'fake-image', args: { prompt: 'latest prompt' } })
    })
    expect(startCanvasFunctionRun).toHaveBeenCalledTimes(1)
  })

  it.each(['RUNNING', 'FAILED'] as const)(
    'recovers a lost start response from the matching server run in %s state',
    async (status) => {
      let submittedRequestId: string = REQUEST_STARTED
      vi.mocked(startCanvasFunctionRun).mockImplementation(async (_canvasId, _nodeId, request) => {
        submittedRequestId = request.requestId
        throw new Error('start response lost')
      })
      vi.mocked(getCanvasFunctionRun).mockImplementation(async () => ({
        nodeId: NODE_FN,
        requestId: submittedRequestId,
        status,
        stage: status === 'RUNNING' ? 'QUEUED' : 'FAILED',
        error: status === 'RUNNING' ? null : 'safe failure',
        updatedAt: 1786291201000,
      }))
      const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
      await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

      await act(async () => {
        await result.current.startFunctionRun(NODE_FN)
      })

      await waitFor(() => {
        expect(result.current.snapshot?.nodes.find((node) => node.id === NODE_FN)?.run).toEqual(
          expect.objectContaining({ requestId: submittedRequestId, status }),
        )
      })
      expect(submittedRequestId).toMatch(/^[0-9a-f-]{36}$/i)
      expect(result.current.state.toast).toBeNull()
    },
  )

  it('deletes selected nodes on deleteSelection', async () => {
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))
    act(() => {
      result.current.setSelection([NODE_NOTE])
    })
    act(() => {
      result.current.deleteSelection()
    })

    await waitFor(() => expect(commands.some((c) => c.commands.some((cmd) => cmd.type === 'DELETE_NODE'))).toBe(true))
    const delCmd = commands.flatMap((c) => c.commands).find((cmd) => cmd.type === 'DELETE_NODE')
    expect(delCmd).toMatchObject({
      type: 'DELETE_NODE',
      nodeId: NODE_NOTE,
    })
  })

  it('handles 409 conflict: preserves local draft alongside remote authoritative state, supports saveDraftAsNewNode and dismissDraft', async () => {
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    act(() => result.current.nodeCallbacks.editTextNode(result.current.snapshot?.nodes[0] as never))
    act(() => result.current.setTextEditorDraft({ name: 'Conflict Note', markdown: 'local text' }))

    const conflictError = new ApiError('Conflict', 409, 'CANVAS_CONFLICT', {
      conflicts: [{
        type: 'STALE_NODE',
        nodeId: NODE_NOTE,
        group: 'RESOURCES',
        current: result.current.snapshot?.nodes[0] as CanvasResourceNodeDTO,
      }],
    })
    vi.mocked(postCanvasCommands).mockRejectedValueOnce(conflictError)

    await act(async () => {
      result.current.saveTextEditor()
    })

    await waitFor(() => expect(result.current.state.conflictMessage).toContain('画布已在其他位置更新'))
    expect(result.current.state.drafts[NODE_NOTE]?.conflict).toBeDefined()
    expect(result.current.state.drafts[NODE_NOTE]?.conflict?.kind).toBe('STALE_NODE')

    await act(async () => {
      await result.current.saveDraftAsNewNode(NODE_NOTE)
    })

    const createNewCmd = commands.flatMap((c) => c.commands).find(
      (cmd): cmd is Extract<CanvasCommandDTO, { type: 'CREATE_NODE' }> =>
        cmd.type === 'CREATE_NODE' && cmd.name === 'Conflict Note',
    )
    expect(createNewCmd).toBeDefined()
    expect(createNewCmd?.nodeId).not.toBe(NODE_NOTE)
    expect(result.current.state.drafts[NODE_NOTE]).toBeUndefined()
  })

  describe('rejected moves', () => {
    const moved = { x: 700, y: 800, width: 320, height: 260 }
    const groupMoved = { x: 5, y: 6, width: 800, height: 700 }

    /** 一次拖拽同时移动节点与分组，整批因节点已在远端变化而被拒绝。 */
    async function rejectMove() {
      const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
      await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))
      current = {
        ...current,
        document: { ...current.document, revision: '1' },
        nodes: current.nodes.map((node) => node.id === NODE_NOTE
          ? { ...node, transform: { x: 90, y: 91, width: 400, height: 300 } } : node),
      }
      vi.mocked(postCanvasCommands).mockRejectedValueOnce(new ApiError('Conflict', 409, 'CANVAS_CONFLICT', {
        conflicts: [{ type: 'STALE_NODE', nodeId: NODE_NOTE, group: 'LAYOUT', current: current.nodes[0] }],
      }))
      act(() => {
        result.current.moveNodes([
          { id: NODE_NOTE, kind: 'resource', transform: moved },
          { id: `group:${GROUP_A}`, kind: 'group', transform: groupMoved },
        ])
        result.current.commitTransforms()
      })
      await waitFor(() => expect(result.current.state.drafts[NODE_NOTE]?.conflict?.kind).toBe('STALE_NODE'))
      await waitFor(() => expect(result.current.snapshot?.document.revision).toBe('1'))
      expect(commands).toEqual([])
      return result
    }

    it('resubmits the position against the latest node, then sends the rest of the batch', async () => {
      const result = await rejectMove()

      await act(async () => { await result.current.retryDraft(NODE_NOTE) })

      expect(commands[0].commands).toEqual([{
        type: 'UPDATE_NODE_TRANSFORM',
        nodeId: NODE_NOTE,
        expectedTransform: { x: 90, y: 91, width: 400, height: 300 },
        transform: { x: 700, y: 800, width: 400, height: 300 },
      }])
      expect(result.current.state.toast).toBe('重试成功')
      expect(result.current.state.drafts[NODE_NOTE]).toBeUndefined()
      await waitFor(() => expect(commands).toHaveLength(2))
      expect(commands[1].commands).toMatchObject([{ type: 'UPDATE_GROUP_TRANSFORM', groupId: GROUP_A }])
      await waitFor(() => expect(result.current.state.drafts).toEqual({}))
    })

    it('never resends a discarded move', async () => {
      const result = await rejectMove()

      act(() => result.current.dismissDraft(NODE_NOTE))

      await waitFor(() => expect(commands).toHaveLength(1))
      expect(commands[0].commands).toMatchObject([{ type: 'UPDATE_GROUP_TRANSFORM', groupId: GROUP_A }])
      expect(current.nodes[0].transform).toMatchObject({ x: 90, y: 91 })
    })

    it('keeps the draft and reports no success when the retry is rejected again', async () => {
      const result = await rejectMove()
      vi.mocked(postCanvasCommands).mockRejectedValueOnce(new ApiError('offline', undefined, 'bad_request'))

      await act(async () => { await result.current.retryDraft(NODE_NOTE) })

      expect(result.current.state.drafts[NODE_NOTE]?.position).toEqual({ x: 700, y: 800 })
      expect(result.current.state.toast).not.toBe('重试成功')
    })
  })

  it('does not report a moved group as deleted while its save is in flight', async () => {
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    act(() => result.current.moveNodes([{
      id: `group:${GROUP_A}`, kind: 'group', transform: { x: 5, y: 6, width: 800, height: 700 },
    }]))
    current = { ...current, document: { ...current.document, revision: '1' } }
    emitCanvasRevision('1')
    await waitFor(() => expect(result.current.snapshot?.document.revision).toBe('1'))

    expect(result.current.state.drafts[`group:${GROUP_A}`]).toMatchObject({ position: { x: 5, y: 6 } })
    expect(result.current.state.drafts[`group:${GROUP_A}`].conflict).toBeUndefined()
    expect(result.current.state.conflictMessage).toBeNull()
  })

  it('marks a rejected group on the group draft and retries it there', async () => {
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))
    const draftId = `group:${GROUP_A}`
    const remote = current.groups[0]
    vi.mocked(postCanvasCommands).mockRejectedValueOnce(new ApiError('Conflict', 409, 'CANVAS_CONFLICT', {
      conflicts: [{ type: 'STALE_GROUP', groupId: GROUP_A, current: remote }],
    }))
    act(() => {
      result.current.moveNodes([{ id: draftId, kind: 'group', transform: { ...remote.transform, x: 5, y: 6 } }])
      result.current.commitTransforms()
    })
    await waitFor(() => expect(result.current.state.drafts[draftId]?.conflict?.kind).toBe('STALE_GROUP'))
    expect(result.current.state.drafts[GROUP_A]).toBeUndefined()

    await act(async () => { await result.current.retryDraft(draftId) })

    expect(commands[0].commands).toEqual([{
      type: 'UPDATE_GROUP_TRANSFORM',
      groupId: GROUP_A,
      expectedTransform: remote.transform,
      transform: { ...remote.transform, x: 5, y: 6 },
    }])
    expect(result.current.state.drafts[draftId]).toBeUndefined()
  })

  it.each([
    ['and shows the canvas once a second read succeeds', 1, false],
    ['and reports the failed read when the second one fails too', 2, true],
  ])('keeps a rejected text draft in conflict when the snapshot refresh fails %s', async (_, failedReads, readFailed) => {
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))
    const remoteNode = snapshot(1).nodes[0] as CanvasResourceNodeDTO
    act(() => result.current.nodeCallbacks.editTextNode(result.current.snapshot?.nodes[0] as never))
    act(() => result.current.setTextEditorDraft({ name: 'Conflict Note', markdown: 'local text' }))
    vi.mocked(postCanvasCommands).mockRejectedValueOnce(new ApiError('Conflict', 409, 'conflict', {
      conflicts: [{ type: 'STALE_NODE', nodeId: NODE_NOTE, group: 'RESOURCES', current: remoteNode }],
    }))
    for (let read = 0; read < failedReads; read += 1) {
      vi.mocked(getCanvas).mockRejectedValueOnce(new ApiError('offline', undefined, 'network_error'))
    }

    await act(async () => { result.current.saveTextEditor() })

    await waitFor(() => expect(result.current.state.conflictKind).toBe('terminal'))
    // 首次加载、队列在冲突后的读取、快照查询的重新读取。
    await waitFor(() => expect(getCanvas).toHaveBeenCalledTimes(3))
    await waitFor(() => expect(result.current.snapshotQuery.isFetching).toBe(false))
    expect(result.current.snapshotQuery.isRefetchError).toBe(readFailed)
    expect(result.current.snapshot?.document.id).toBe(CANVAS_ID)
    expect(result.current.state.drafts[NODE_NOTE]).toMatchObject({
      text: { name: 'Conflict Note', markdown: 'local text' },
      conflict: { kind: 'STALE_NODE' },
    })
    expect(await loadCanvasOperations(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })).toEqual([])
    expect(postCanvasCommands).toHaveBeenCalledTimes(1)
  })

  it('dismisses a conflicted draft and clears conflictMessage', async () => {
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    act(() => result.current.nodeCallbacks.editTextNode(result.current.snapshot?.nodes[0] as never))
    act(() => result.current.setTextEditorDraft({ name: 'Dismiss Me', markdown: 'draft' }))

    const conflictError = new ApiError('Conflict', 409, 'CANVAS_CONFLICT', {
      conflicts: [{
        type: 'STALE_NODE',
        nodeId: NODE_NOTE,
        group: 'RESOURCES',
        current: result.current.snapshot?.nodes[0] as CanvasResourceNodeDTO,
      }],
    })
    vi.mocked(postCanvasCommands).mockRejectedValueOnce(conflictError)

    await act(async () => {
      result.current.saveTextEditor()
    })

    await waitFor(() => expect(result.current.state.conflictMessage).toBeDefined())
    expect(result.current.state.drafts[NODE_NOTE]).toBeDefined()

    act(() => {
      result.current.dismissDraft(NODE_NOTE)
    })

    expect(result.current.state.drafts[NODE_NOTE]).toBeUndefined()
    expect(result.current.state.conflictMessage).toBeNull()
  })

  it('初始草稿加载与保存 effect 不竞争：重挂载同一画布不会清掉已落盘草稿', async () => {
    const seeded: CanvasNodeDraft = {
      generation: 1,
      updatedAt: Date.now(),
      text: { name: 'Note', markdown: 'persisted draft' },
    }
    await saveCanvasDraft(CANVAS_ID, NODE_NOTE, seeded, { userId: USER_ID, viewSlot: 0 })

    const { result, unmount } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))
    await waitFor(() => expect(result.current.state.drafts[NODE_NOTE]?.text?.markdown).toBe('persisted draft'))

    // 卸载后重新挂载同一画布：从 IDB 恢复已落盘草稿。
    unmount()
    const { result: reopened } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(reopened.current.state.drafts[NODE_NOTE]?.text?.markdown).toBe('persisted draft'))

    // 关键回归：已落盘草稿没有被“空状态 diff”删除。
    const stored = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
    expect(stored[NODE_NOTE]?.text?.markdown).toBe('persisted draft')
    await waitFor(() => expect(reopened.current.snapshot?.document.id).toBe(CANVAS_ID))
    act(() => reopened.current.editTextNode(projectCanvasSnapshot(reopened.current.snapshot!).resourceNodes[0]))
    expect(reopened.current.state.textEditor).toMatchObject({
      markdown: 'persisted draft', baseline: { name: 'Note', resourceIds: [RES_NOTE] },
    })
  })

  it('旧 ACK 只按 operation/generation 清除匹配草稿，不清掉在途期间追加的新输入', async () => {
    const release = deferred<CanvasPatchDTO>()
    vi.mocked(postCanvasCommands).mockImplementationOnce(async (_canvasId, request) => {
      commands.push(request)
      return release.promise
    })
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    act(() => result.current.nodeCallbacks.editTextNode(result.current.snapshot?.nodes[0] as never))
    act(() => result.current.setTextEditorDraft({ name: 'Note', markdown: 'first' }))
    act(() => result.current.saveTextEditor())
    await waitFor(() => expect(commands).toHaveLength(1))

    // 在途请求返回前，用户继续输入：generation 前进。
    act(() => result.current.setTextEditorDraft({ markdown: 'second' }))

    await act(async () => {
      release.resolve(diffPatch(snapshot(1)))
      await release.promise
    })

    await waitFor(() => expect(result.current.state.drafts[NODE_NOTE]).toBeDefined())
    // ACK（对应 generation 1）不得清掉 generation 2 的新输入。
    expect(result.current.state.drafts[NODE_NOTE]?.text?.markdown).toBe('second')
  })

  it('恢复已落盘草稿时同步还原位置草稿，避免丢失未提交的拖拽', async () => {
    const seeded: CanvasNodeDraft = {
      generation: 1,
      updatedAt: Date.now(),
      position: { x: 12, y: 34 },
    }
    await saveCanvasDraft(CANVAS_ID, NODE_NOTE, seeded, { userId: USER_ID, viewSlot: 0 })

    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.state.positionDrafts[NODE_NOTE]).toEqual({ x: 12, y: 34 }))
  })

  it('本地存储不可用时明确告警：绝不假装已落盘，并暴露 storageError 与提示', async () => {
    Object.defineProperty(window, 'indexedDB', {
      configurable: true,
      writable: true,
      value: createMockIDBFactory({ shouldFailOpen: true }),
    })

    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })

    await waitFor(() => expect(result.current.state.storageError).toBeTruthy())
    expect(result.current.state.toast).toBeTruthy()
  })

  it('队列未知错误阻塞后提示恢复入口，点击 retryRecovery 成功重放并清除 conflictMessage', async () => {
    // 意图：验证当 controller 遇到未知错误使队列 blocked 时，conflictMessage 正确提示重试，
    // 调用 retryRecovery 能完成重放并清除提示。
    vi.mocked(postCanvasCommands)
      .mockRejectedValueOnce(new ApiError('network down', undefined, 'network_error'))
      .mockImplementationOnce(async () => diffPatch(snapshot(2)))

    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    act(() => result.current.nodeCallbacks.editTextNode(result.current.snapshot?.nodes[0] as never))
    act(() => result.current.setTextEditorDraft({ name: 'Blocked Note', markdown: 'draft' }))

    await act(async () => {
      result.current.saveTextEditor()
    })

    // 首次失败就显示恢复入口，不需要再次尝试保存。
    await waitFor(() => expect(result.current.state.conflictMessage).toContain('存在未确认操作阻塞队列'))
    expect(postCanvasCommands).toHaveBeenCalledTimes(1)

    // 触发 retryRecovery 恢复
    await act(async () => {
      await result.current.retryRecovery()
    })

    await waitFor(() => expect(result.current.state.conflictMessage).toBeNull())
  })

  it('I03 保存状态 fail-closed：草稿落盘失败时不推进基线，维持 dirty 状态与 storageError', async () => {
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    // 注入底层 IDB 失败
    Object.defineProperty(window, 'indexedDB', {
      configurable: true,
      writable: true,
      value: createMockIDBFactory({ shouldFailOpen: true }),
    })

    act(() => {
      result.current.moveNodes([{
        id: NODE_NOTE,
        kind: 'resource',
        transform: { x: 50, y: 60, width: 320, height: 260 },
      }])
    })

    await waitFor(() => expect(result.current.state.storageError).toBeTruthy())
    // 关键断言：草稿依然保留在内存 dirty 状态，绝不由于失败而丢弃
    expect(result.current.state.drafts[NODE_NOTE]?.position).toEqual({ x: 50, y: 60 })
    expect(result.current.state.draftPersistPending).toBe(false)
  })

  it('I04 变换批次递增世代并携带世代 ACK，落盘 ACK 只精准清除对应世代', async () => {
    const release = deferred<CanvasPatchDTO>()
    vi.mocked(postCanvasCommands).mockImplementationOnce(async (_canvasId, request) => {
      commands.push(request)
      return release.promise
    })

    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    // 第一次移动：世代 1
    act(() => {
      result.current.moveNodes([{
        id: NODE_NOTE,
        kind: 'resource',
        transform: { x: 100, y: 200, width: 320, height: 260 },
      }])
      result.current.commitTransforms()
    })
    expect(result.current.state.drafts[NODE_NOTE]?.generation).toBe(1)
    expect(result.current.state.positionDrafts[NODE_NOTE]).toEqual({ x: 100, y: 200 })

    await waitFor(() => expect(commands).toHaveLength(1))

    // 在途请求未返回前，用户再次移动：世代 2
    act(() => {
      result.current.moveNodes([{
        id: NODE_NOTE,
        kind: 'resource',
        transform: { x: 110, y: 210, width: 320, height: 260 },
      }])
    })
    expect(result.current.state.drafts[NODE_NOTE]?.generation).toBe(2)

    // 释放第一次请求：完成落盘与世代 1 的 ACK 清理
    await act(async () => {
      release.resolve(diffPatch(snapshot(1)))
      await release.promise
    })

    // 关键断言：在途期间的新修改（世代 2）未被世代 1 的 ACK 冲掉
    expect(result.current.state.drafts[NODE_NOTE]?.position).toEqual({ x: 110, y: 210 })
    expect(result.current.state.positionDrafts[NODE_NOTE]).toEqual({ x: 110, y: 210 })
  })

  it('函数配置编辑立即持久化草稿，防抖冲刷前即使崩溃也保留最新输入', async () => {
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    const newConfig = {
      prompt: 'sunset',
      references: [],
      parameters: { ratio: '16:9' },
    }

    // 调用 scheduleFunctionConfig（模拟面板输入）：立即写入本地草稿，无需等待 320ms 网络防抖
    act(() => {
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', newConfig)
    })

    // 立即断言内存草稿已就绪并分配了世代，草稿存储的是规范的扁平 wire args
    expect(result.current.state.drafts[NODE_FN]?.function?.name).toBe('fake-image')
    expect(result.current.state.drafts[NODE_FN]?.function?.args).toEqual({
      prompt: 'sunset',
      ratio: '16:9',
      references: [],
    })
    expect(result.current.state.drafts[NODE_FN]?.generation).toBeGreaterThanOrEqual(1)

    // 等待持久化落盘
    await waitFor(async () => {
      const stored = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
      expect(stored[NODE_FN]?.function?.name).toBe('fake-image')
    })
  })

  it('实例卸载边界安全：卸载后正在排队的异步 persist 任务绝不覆写或删除底层存储', async () => {
    const { result, unmount } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    // 产生草稿并立即卸载组件
    act(() => {
      result.current.moveNodes([{
        id: NODE_NOTE,
        kind: 'resource',
        transform: { x: 999, y: 888, width: 320, height: 260 },
      }])
    })
    unmount()

    // 卸载后等待异步微任务全部跑完，确认已卸载实例不会引发未捕获异常或非法状态写入
    await new Promise((resolve) => setTimeout(resolve, 50))
    expect(result.current.state.draftPersistPending).toBe(false)
  })

  it('rapid edits generations 同步性：连续快速修改同步自增世代，绝不因 React 延迟 updater 返回旧值', async () => {
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    act(() => {
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', { prompt: '1', references: [], parameters: {} })
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', { prompt: '2', references: [], parameters: {} })
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', { prompt: '3', references: [], parameters: {} })
    })

    expect(result.current.state.drafts[NODE_FN]?.generation).toBe(3)
    expect(readJsonObject(result.current.state.drafts[NODE_FN]?.function?.args).prompt).toBe('3')
  })

  it('卸载使尚未执行的草稿写入失效，且不会污染下一张画布', async () => {
    const CANVAS_2 = '99999999-9999-4000-8000-000000000099'
    const { result, unmount } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    act(() => {
      result.current.moveNodes([{
        id: NODE_NOTE,
        kind: 'resource',
        transform: { x: 555, y: 666, width: 320, height: 260 },
      }])
    })
    unmount()
    vi.mocked(getCanvas).mockResolvedValueOnce({
      document: { ...current.document, id: CANVAS_2 }, nodes: [], groups: [], references: [],
    })
    const next = renderHook(() => useCanvasController(CANVAS_2, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(next.result.current.snapshot?.document.id).toBe(CANVAS_2))

    // 写入在微任务中执行；同步卸载后，该任务不得写入任一画布。
    expect((await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 }))[NODE_NOTE]).toBeUndefined()
    expect((await loadCanvasDrafts(CANVAS_2, { userId: USER_ID, viewSlot: 0 }))[NODE_NOTE]).toBeUndefined()
  })

  it('定时器控制：宿主卸载后不发旧配置且保留持久草稿', async () => {
    const { result, unmount } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    act(() => {
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', {
        prompt: 'unmount-draft',
        references: [],
        parameters: {},
      })
    })

    // 确认内存草稿已就绪，并等待本地 IDB 草稿落盘
    expect(readJsonObject(result.current.state.drafts[NODE_FN]?.function?.args).prompt).toBe('unmount-draft')
    await waitFor(async () => {
      const stored = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
      expect(readJsonObject(stored[NODE_FN]?.function?.args).prompt).toBe('unmount-draft')
    })

    // 在防抖冲刷前卸载宿主，确保旧控制器定时器不提交配置。
    unmount()

    // 等待超过 320ms 防抖窗口（400ms）
    await new Promise((resolve) => setTimeout(resolve, 400))

    // 绝不向网络发送旧配置命令
    const functionCommands = commands.filter((req) =>
      req.commands.some((c) => c.type === 'SET_NODE_FUNCTION' && readJsonObject(c.function?.args).prompt === 'unmount-draft'),
    )
    expect(functionCommands).toHaveLength(0)

    // 本地持久草稿完好保留在底层存储中
    const stored = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
    expect(readJsonObject(stored[NODE_FN]?.function?.args).prompt).toBe('unmount-draft')
  })

  it('定时器控制：卸载并切换画布后不污染新 controller', async () => {
    const CANVAS_2 = '88888888-8888-4000-8000-000000000088'
    const { result, unmount } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    act(() => {
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', {
        prompt: 'canvas-1-pending-config',
        references: [],
        parameters: {},
      })
    })

    // 确认内存草稿就绪并等待本地 IDB 落盘
    expect(readJsonObject(result.current.state.drafts[NODE_FN]?.function?.args).prompt).toBe('canvas-1-pending-config')
    await waitFor(async () => {
      const drafts1 = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
      expect(readJsonObject(drafts1[NODE_FN]?.function?.args).prompt).toBe('canvas-1-pending-config')
    })

    // 在防抖冲刷前卸载旧宿主，再以画布 2 挂载新 controller。
    unmount()
    vi.mocked(getCanvas).mockResolvedValueOnce({
      document: { ...current.document, id: CANVAS_2 }, nodes: [], groups: [], references: [],
    })
    const next = renderHook(() => useCanvasController(CANVAS_2, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(next.result.current.snapshot?.document.id).toBe(CANVAS_2))

    // 等待超过 320ms 防抖周期
    await new Promise((resolve) => setTimeout(resolve, 400))

    // 验证绝无向网络发送画布 1 的配置命令
    const leakedCommands = commands.filter((req) =>
      req.commands.some((c) => c.type === 'SET_NODE_FUNCTION' && readJsonObject(c.function?.args).prompt === 'canvas-1-pending-config'),
    )
    expect(leakedCommands).toHaveLength(0)

    // 验证画布 2 的草稿未被污染
    const draftsCanvas2 = await loadCanvasDrafts(CANVAS_2, { userId: USER_ID, viewSlot: 0 })
    expect(draftsCanvas2[NODE_FN]).toBeUndefined()

    // 验证画布 1 的持久草稿完好保留
    const draftsCanvas1 = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
    expect(readJsonObject(draftsCanvas1[NODE_FN]?.function?.args).prompt).toBe('canvas-1-pending-config')
  })

  it('restores two views independently and retries 408/429 without crossing operation or ACK scopes', async () => {
    const viewSlot = 1
    const primaryScope = { userId: USER_ID, viewSlot: 0 }
    const scoped = { userId: USER_ID, viewSlot }
    const mount = (viewSlot: number) => renderHook(() => useCanvasController(CANVAS_ID, viewSlot, USER_ID), { wrapper: Wrapper })
    const primaryPosition = { x: 100, y: 200 }
    const secondaryPosition = { x: 300, y: 400 }
    const primaryViewport = { x: 11, y: 22, zoom: 1 }
    const secondaryViewport = { x: 33, y: 44, zoom: 1.5 }
    // Seed slot 0 explicitly; slot 1 must start empty and retain an independent viewport and draft.
    await saveCanvasDraft(CANVAS_ID, NODE_NOTE, { generation: 1, updatedAt: 1, position: primaryPosition }, primaryScope)
    expect(localStorage.getItem(`kk-studio.canvas.viewport:${USER_ID}:${CANVAS_ID}/0`)).toBeNull()
    expect(localStorage.getItem(`kk-studio.canvas.viewport:${USER_ID}:${CANVAS_ID}/1`)).toBeNull()
    const primary = mount(0)
    const secondary = mount(viewSlot)
    await waitFor(() => expect(primary.result.current.state.drafts[NODE_NOTE]?.position).toEqual(primaryPosition))
    expect(secondary.result.current.state.drafts[NODE_NOTE]).toBeUndefined()
    act(() => {
      primary.result.current.setViewport(primaryViewport)
      secondary.result.current.setViewport(secondaryViewport)
      secondary.result.current.moveNodes([{
        id: NODE_NOTE,
        kind: 'resource',
        transform: { ...secondaryPosition, width: 320, height: 260 },
      }])
    })
    await waitFor(async () => expect((await loadCanvasDrafts(CANVAS_ID, scoped))[NODE_NOTE]?.position).toEqual(secondaryPosition))
    await waitFor(() => {
      expect(loadCanvasViewport(`${USER_ID}:${CANVAS_ID}/0`)).toEqual(primaryViewport)
      expect(loadCanvasViewport(`${USER_ID}:${CANVAS_ID}/1`)).toEqual(secondaryViewport)
    })
    expect(localStorage.getItem(`kk-studio.canvas.viewport:${CANVAS_ID}`)).toBeNull()
    expect((await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 }))[NODE_NOTE]?.position).toEqual(primaryPosition)
    expect(postCanvasCommands).not.toHaveBeenCalled()
    primary.unmount()
    secondary.unmount()

    const a = mount(0)
    const b = mount(viewSlot)
    await waitFor(() => {
      expect(a.result.current.state.drafts[NODE_NOTE]?.position).toEqual(primaryPosition)
      expect(b.result.current.state.drafts[NODE_NOTE]?.position).toEqual(secondaryPosition)
      expect(a.result.current.snapshot).toBeDefined()
      expect(b.result.current.snapshot).toBeDefined()
    })
    expect(a.result.current.state.viewport).toEqual(primaryViewport)
    expect(b.result.current.state.viewport).toEqual(secondaryViewport)
    expect(a.result.current.initialFitPending).toBe(false)
    expect(b.result.current.initialFitPending).toBe(false)

    const post = vi.mocked(postCanvasCommands)
    post.mockRejectedValueOnce(new ApiError('timeout', 408)).mockRejectedValueOnce(new ApiError('rate limited', 429))
    act(() => {
      a.result.current.moveNodes([{
        id: NODE_NOTE, kind: 'resource', transform: { ...primaryPosition, width: 320, height: 260 },
      }])
      a.result.current.commitTransforms()
    })
    await waitFor(() => expect(a.result.current.state.conflictKind).toBe('recoverable'))
    expect(b.result.current.state.conflictKind).toBeNull()
    act(() => {
      b.result.current.moveNodes([{
        id: NODE_NOTE, kind: 'resource', transform: { ...secondaryPosition, width: 320, height: 260 },
      }])
      b.result.current.commitTransforms()
    })
    await waitFor(() => expect(b.result.current.state.conflictKind).toBe('recoverable'))
    const [first, second] = post.mock.calls.map(([, request]) => request)
    const [primaryOperation] = await loadCanvasOperations(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
    const [secondaryOperation] = await loadCanvasOperations(CANVAS_ID, scoped)
    expect(primaryOperation.sessionKey).toBe(`${primaryOperation.userId}:${CANVAS_ID}/0:${primaryOperation.editingSessionId}`)
    expect(secondaryOperation.sessionKey).toBe(`${secondaryOperation.userId}:${CANVAS_ID}/1:${secondaryOperation.editingSessionId}`)
    expect(primaryOperation.idempotencyKey).toBe(first.idempotencyKey)
    expect(secondaryOperation.idempotencyKey).toBe(second.idempotencyKey)
    expect(first.idempotencyKey).not.toBe(second.idempotencyKey)

    // Reoccupying the same slot must replay its original command, not the primary view's.
    b.unmount()
    mount(viewSlot)
    await waitFor(async () => expect(await loadCanvasOperations(CANVAS_ID, scoped)).toEqual([]))
    expect(post.mock.calls.map(([, request]) => request)).toEqual([first, second, second])
    expect(await loadCanvasOperations(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })).toEqual([primaryOperation])
    expect((await loadCanvasDrafts(CANVAS_ID, scoped))[NODE_NOTE]).toBeUndefined()
    expect((await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 }))[NODE_NOTE]?.position).toEqual(primaryPosition)
    await act(async () => { await a.result.current.retryRecovery() })
    expect(post.mock.calls.map(([, request]) => request)).toEqual([first, second, second, first])
    expect(await loadCanvasOperations(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })).toEqual([])
  })

  it('isolates drafts, recovery and ACK by account on the same canvas, slot and tab', async () => {
    const a = { userId: USER_ID, viewSlot: 0 }
    const b = { userId: 'other-user', viewSlot: 0 }
    const mount = ({ userId, viewSlot }: typeof a) => renderHook(
      () => useCanvasController(CANVAS_ID, viewSlot, userId), { wrapper: Wrapper },
    )
    const positionA = { x: 200, y: 300 }
    const positionB = { x: 300, y: 400 }
    const post = vi.mocked(postCanvasCommands)

    // Both controller instances use the same editing session; only the account changes.
    const first = mount(a)
    await waitFor(() => expect(first.result.current.snapshot?.document.id).toBe(CANVAS_ID))
    const responseA = deferred<CanvasPatchDTO>()
    post.mockImplementationOnce(() => responseA.promise)
    act(() => {
      first.result.current.moveNodes([{
        id: NODE_NOTE, kind: 'resource', transform: { ...positionA, width: 320, height: 260 },
      }])
      first.result.current.commitTransforms()
    })
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1))
    await waitFor(async () => expect((await loadCanvasDrafts(CANVAS_ID, a))[NODE_NOTE]?.position).toEqual(positionA))
    await act(async () => { responseA.reject(new ApiError('timeout', 408)) })
    await waitFor(() => expect(first.result.current.state.conflictKind).toBe('recoverable'))
    const [pendingA] = await loadCanvasOperations(CANVAS_ID, a)
    expect(pendingA.userId).toBe(a.userId)
    first.unmount()

    const second = mount(b)
    await waitFor(() => expect(second.result.current.snapshot?.document.id).toBe(CANVAS_ID))
    await act(async () => { await second.result.current.retryRecovery() })
    expect(post).toHaveBeenCalledTimes(1)
    expect(second.result.current.state.drafts[NODE_NOTE]).toBeUndefined()
    expect(await loadCanvasOperations(CANVAS_ID, b)).toEqual([])

    const responseB = deferred<CanvasPatchDTO>()
    post.mockImplementationOnce(() => responseB.promise)
    act(() => {
      second.result.current.moveNodes([{
        id: NODE_NOTE, kind: 'resource', transform: { ...positionB, width: 320, height: 260 },
      }])
      second.result.current.commitTransforms()
    })
    await waitFor(() => expect(post).toHaveBeenCalledTimes(2))
    await waitFor(async () => expect((await loadCanvasDrafts(CANVAS_ID, b))[NODE_NOTE]?.position).toEqual(positionB))
    const [pendingB] = await loadCanvasOperations(CANVAS_ID, b)
    expect(pendingB.editingSessionId).toBe(pendingA.editingSessionId)
    const [, requestB] = post.mock.calls[1]
    await act(async () => { responseB.resolve(diffPatch(applyCommandBatch(current, requestB.commands))) })
    await waitFor(async () => expect((await loadCanvasDrafts(CANVAS_ID, b))[NODE_NOTE]).toBeUndefined())
    expect(post).toHaveBeenCalledTimes(2)
    expect((await loadCanvasDrafts(CANVAS_ID, a))[NODE_NOTE]?.position).toEqual(positionA)
    expect(await loadCanvasOperations(CANVAS_ID, a)).toEqual([pendingA])
  })

  it('ACK 后紧接 persist 不复活：ACK 成功后同一边界更新权威草稿，后续 persist 绝不复活已确认草稿', async () => {
    const release = deferred<CanvasPatchDTO>()
    vi.mocked(postCanvasCommands).mockImplementationOnce(async (_canvasId, request) => {
      commands.push(request)
      return release.promise
    })

    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    // 1. 移动节点产生草稿并提交命令
    act(() => {
      result.current.moveNodes([{
        id: NODE_NOTE,
        kind: 'resource',
        transform: { x: 300, y: 400, width: 320, height: 260 },
      }])
      result.current.commitTransforms()
    })

    await waitFor(() => expect(commands).toHaveLength(1))

    // 命令在途期间，草稿已持久化落盘
    await waitFor(async () => {
      const stored = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
      expect(stored[NODE_NOTE]?.position).toEqual({ x: 300, y: 400 })
    })

    // 2. 服务端响应返回，命令完成，触发队列 settle 及 ACK 清理
    await act(async () => {
      release.resolve(diffPatch(snapshot(1)))
      await release.promise
    })

    await waitFor(async () => {
      const storedAfterAck = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
      expect(storedAfterAck[NODE_NOTE]?.position).toBeUndefined()
    })

    // 3. 紧接着在同一组件实例中触发另一次草稿持久化（编辑另一节点）
    act(() => {
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', { prompt: 'another', references: [], parameters: {} })
    })

    await waitFor(async () => {
      const stored = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
      expect(readJsonObject(stored[NODE_FN]?.function?.args).prompt).toBe('another')
      // 关键断言：NODE_NOTE 的 position 绝不被复活写回 IDB！
      expect(stored[NODE_NOTE]?.position).toBeUndefined()
    })
  })

  it('先 queue persist A、ACK、queued persist 严格测试：旧 target 不在执行时复活已 ACK 草稿', async () => {
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    // 1. 产生草稿，persist A 入队
    act(() => {
      result.current.moveNodes([{
        id: NODE_NOTE,
        kind: 'resource',
        transform: { x: 777, y: 888, width: 320, height: 260 },
      }])
    })

    // 2. 紧接着入队 ACK 任务与后续的 persist 任务
    const ackPromise = result.current.ackDurableDrafts([{
      nodeId: NODE_NOTE,
      field: 'position',
      generation: 1,
    }])

    result.current.retryDraftPersist()

    await act(async () => {
      await ackPromise
    })

    await waitFor(async () => {
      const stored = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
      expect(stored[NODE_NOTE]?.position).toBeUndefined()
    })
  })

  it('canvas unmount 期间 ACK 排队：原草稿落盘清理成功后才 remove 原 op', async () => {
    // 测试意图：验证命令发送后在 ACK 排队处理期间组件被 unmount，
    // 队列专属 onDraftAcks 针对原 identity 即使卸载也必须 await 实际 IDB commit 清理原草稿，
    // 且只有在持久草稿被成功清除后，queue 才能 settle 并 remove 该 operation。
    const releasePost = deferred<CanvasPatchDTO>()
    vi.mocked(postCanvasCommands).mockImplementationOnce(async (_canvasId, request) => {
      commands.push(request)
      current = applyCommandBatch(current, request.commands)
      return releasePost.promise
    })

    const { result, unmount } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    // 1. 产生本地草稿并提交命令（命令在途挂起）
    act(() => {
      result.current.moveNodes([{
        id: NODE_NOTE,
        kind: 'resource',
        transform: { x: 555, y: 666, width: 320, height: 260 },
      }])
      result.current.commitTransforms()
    })

    await waitFor(() => expect(commands).toHaveLength(1))

    // 验证 operation 已经写入 operation store
    await waitFor(async () => {
      const ops = await loadCanvasOperations(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
      expect(ops.length).toBeGreaterThan(0)
    })

    // 2. 在服务端响应未返回前卸载组件（unmount）
    unmount()

    // 3. 服务端响应返回，触发队列 settle -> onDraftAcks
    await act(async () => {
      releasePost.resolve(diffPatch(current))
      await releasePost.promise
    })

    // 验证：即使卸载，原 canvas 的 draft 也必须在 IDB 中被清除
    await waitFor(async () => {
      const stored = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
      expect(stored[NODE_NOTE]?.position).toBeUndefined()
    })

    // 验证：原 operation 也在持久草稿清除后被成功 remove
    await waitFor(async () => {
      const ops = await loadCanvasOperations(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
      expect(ops.length).toBe(0)
    })
  })

  it('旧 canvas 的迟到 ACK 不动新挂载 canvas 草稿（同 nodeId 双 canvas 隔离）', async () => {
    // 测试意图：验证存在同 nodeId 的两个画布 CANVAS_A 和 CANVAS_B，
    // CANVAS_A 提交操作在途时切换到 CANVAS_B 并产生同 nodeId 的新草稿，
    // CANVAS_A 的迟到 ACK 响应仅清理 CANVAS_A 的持久草稿，绝不误删或回滚 CANVAS_B 的内存与持久草稿。
    const CANVAS_B = '99999999-4b9f-4c5d-9e6f-1a2b3c4d5e6f'
    const snapshotB: CanvasSnapshotDTO = {
      ...snapshot(0),
      document: { ...snapshot(0).document, id: CANVAS_B },
      nodes: snapshot(0).nodes.map((n) => ({ ...n, canvasId: CANVAS_B })),
      groups: snapshot(0).groups.map((g) => ({ ...g, canvasId: CANVAS_B })),
    }

    vi.mocked(getCanvas).mockImplementation(async (id) => {
      if (id === CANVAS_B) return snapshotB
      return current
    })

    const releasePostA = deferred<CanvasPatchDTO>()
    vi.mocked(postCanvasCommands).mockImplementation(async (canvasId, request) => {
      commands.push(request)
      if (canvasId === CANVAS_ID) {
        current = applyCommandBatch(current, request.commands)
        return releasePostA.promise
      }
      return diffPatch(applyCommandBatch(snapshotB, request.commands))
    })

    const { result, unmount } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    // 1. 在 CANVAS_A 产生 NODE_NOTE 草稿并提交，请求挂起
    act(() => {
      result.current.moveNodes([{
        id: NODE_NOTE,
        kind: 'resource',
        transform: { x: 111, y: 111, width: 320, height: 260 },
      }])
      result.current.commitTransforms()
    })
    await waitFor(() => expect(commands).toHaveLength(1))

    // 2. 以 CANVAS_B 卸载并重新挂载宿主
    unmount()
    const next = renderHook(() => useCanvasController(CANVAS_B, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(next.result.current.snapshot?.document.id).toBe(CANVAS_B))

    // 3. 在 CANVAS_B 下为同名 NODE_NOTE 产生新草稿
    act(() => {
      next.result.current.moveNodes([{
        id: NODE_NOTE,
        kind: 'resource',
        transform: { x: 999, y: 999, width: 320, height: 260 },
      }])
    })
    await waitFor(async () => {
      const storedB = await loadCanvasDrafts(CANVAS_B, { userId: USER_ID, viewSlot: 0 })
      expect(storedB[NODE_NOTE]?.position).toEqual({ x: 999, y: 999 })
    })
    expect(next.result.current.state.drafts[NODE_NOTE]?.position).toEqual({ x: 999, y: 999 })

    // 4. 此时 CANVAS_A 的慢响应返回并执行 ACK
    await act(async () => {
      releasePostA.resolve(diffPatch(current))
      await releasePostA.promise
    })

    // 5. 验证：CANVAS_A 的草稿已被清除
    await waitFor(async () => {
      const storedA = await loadCanvasDrafts(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
      expect(storedA[NODE_NOTE]?.position).toBeUndefined()
    })

    // 关键验证：CANVAS_B 的内存草稿与 IDB 草稿绝不被误删或改动！
    expect(next.result.current.state.drafts[NODE_NOTE]?.position).toEqual({ x: 999, y: 999 })
    const storedBAfter = await loadCanvasDrafts(CANVAS_B, { userId: USER_ID, viewSlot: 0 })
    expect(storedBAfter[NODE_NOTE]?.position).toEqual({ x: 999, y: 999 })
  })

  it('durable ACK 失败时必须 reject 并保留 operation，不可伪装成功删除操作', async () => {
    // 测试意图：验证若 ackCanvasDrafts 在持久提交过程中失败抛错，
    // onDraftAcks 必须向队列 reject 抛错，阻止队列删除 operation，避免持久草稿未清理却丢失待确认操作。
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    // 模拟 ackCanvasDrafts 抛出 IDB 错误
    const ackSpy = vi.spyOn(draftStorageModule, 'ackCanvasDrafts').mockRejectedValueOnce(
      new Error('IndexedDB commit failed'),
    )

    act(() => {
      result.current.moveNodes([{
        id: NODE_NOTE,
        kind: 'resource',
        transform: { x: 333, y: 444, width: 320, height: 260 },
      }])
      result.current.commitTransforms()
    })

    await waitFor(() => expect(commands).toHaveLength(1))

    // 验证：由于 ACK 失败，operation 依然保留在 operation store 中，未被删除
    await waitFor(async () => {
      const ops = await loadCanvasOperations(CANVAS_ID, { userId: USER_ID, viewSlot: 0 })
      expect(ops.length).toBeGreaterThan(0)
    })

    ackSpy.mockRestore()
  })

  it('createLink and deleteLink maintain canonical references in function args with flush synchronization', async () => {
    // 测试意图：验证连线操作通过 SET_NODE_FUNCTION 将规范引用写入 target 节点的 args.references，
    // 并在连线修改前先 flush 目标节点排队的配置修改，防止并发覆盖。
    const { result } = renderHook(() => useCanvasController(CANVAS_ID, 0, USER_ID), { wrapper: Wrapper })
    await waitFor(() => expect(result.current.snapshot?.document.id).toBe(CANVAS_ID))

    // 1. 先调度一次待冲刷的 prompt 修改
    act(() => {
      result.current.scheduleFunctionConfig(NODE_FN, 'fake-image', {
        prompt: 'debounced typing',
        references: [],
        parameters: { ratio: 'AUTO' },
      })
    })

    // 2. 触发 createLink：从 NODE_IMG 连线到 NODE_FN
    await act(async () => {
      await result.current.createLink(NODE_IMG, NODE_FN)
    })

    // 验证：flush 先将 'debounced typing' 提交，紧接着 createLink 提交追加引用的 SET_NODE_FUNCTION
    const setNodeFnCommands = commands.flatMap((req) => req.commands).filter((cmd) => cmd.type === 'SET_NODE_FUNCTION')
    expect(setNodeFnCommands.length).toBeGreaterThanOrEqual(2)

    const latestSetFn = setNodeFnCommands.at(-1) as {
      type: 'SET_NODE_FUNCTION'
      function: { name: string; args: Record<string, unknown> }
    }
    expect(latestSetFn.function.name).toBe('fake-image')
    expect(latestSetFn.function.args.prompt).toBe('debounced typing')
    expect(latestSetFn.function.args.references).toEqual([
      { type: 'resource', nodeId: NODE_IMG, index: 0 },
    ])

    // 3. 重复连线被幂等拒绝，不产生重复命令
    const commandsCountBeforeDup = commands.length
    await act(async () => {
      await result.current.createLink(NODE_IMG, NODE_FN)
    })
    expect(commands.length).toBe(commandsCountBeforeDup)

    // 4. 触发 deleteLink：删除从 NODE_IMG 到 NODE_FN 的引用
    await act(async () => {
      await result.current.deleteLink(NODE_IMG, NODE_FN)
    })

    const finalSetFn = commands.flatMap((req) => req.commands).filter((cmd) => cmd.type === 'SET_NODE_FUNCTION').at(-1) as {
      type: 'SET_NODE_FUNCTION'
      function: { name: string; args: Record<string, unknown> }
    }
    expect(finalSetFn.function.args.references).toEqual([])
    expect(finalSetFn.function.args.prompt).toBe('debounced typing')
  })
})
