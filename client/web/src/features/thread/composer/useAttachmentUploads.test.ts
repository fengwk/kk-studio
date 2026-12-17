import { act, renderHook } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '@/shared/api/client'
import type { StorageUploadDTO } from '@/shared/api/generated/contracts'
import { storageService, type StorageService } from '@/shared/api/storage-service'
import { createAttachmentPart, partsToMessageContents } from '@/features/thread/composer/composer-parts'
import { resolveSubmissionPayload } from '@/features/thread/runtime/thread-panel/composer-submission'
import { TempFileError } from '@/platform/mux/tempFile'
import { translate } from '@/shared/i18n'
import { loadUnknownUploads, persistPendingUnknownUpload } from '@/features/thread/composer/composer-draft'
import { createWorkerHasher } from '@/shared/lib/upload-file'
import type { TempAttachmentUpload } from '@/platform/app-events/temp-attachments'
vi.mock('@/shared/lib/image-metadata', () => ({
  readOriginalImageMetadata: vi.fn(async () => ({
    originalWidth: 2000,
    originalHeight: 1000,
    storedWidth: 2000,
    storedHeight: 1000,
  })),
}))
vi.mock('@/shared/api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/shared/api/client')>()
  return {
    ...actual,
    request: vi.fn((route: string) => {
      if (route === 'GET /api/platform/settings/image-input') {
        return Promise.resolve({ maxImagesPerRequest: 20 })
      }
      return actual.request(route as never, {} as never)
    }),
  }
})
import {
  isAmbiguousUploadOutcome,
  useAttachmentUploads,
  type AttachmentUploadError,
} from '@/features/thread/composer/useAttachmentUploads'

type EventCallback = (event: unknown) => void

function createFakeStorageService(overrides?: Partial<StorageService>): StorageService {
  return {
    reserveUpload: vi.fn().mockImplementation(async (): Promise<StorageUploadDTO> => ({
      id: 'res-1',
      type: 'PENDING',
      presignedPut: {
        url: 'https://upload.example.com/put',
        method: 'PUT',
        headers: {},
        expiresAt: 1767225600000,
        mediaType: null,
        sizeBytes: null,
      },
      expiresAt: 1767225600000,
      originalWidth: null,
      originalHeight: null,
      storedWidth: null,
      storedHeight: null,
    })),
    completeUpload: vi.fn().mockImplementation(async (id: string): Promise<StorageUploadDTO> => ({
      id,
      blobId: 'blob-1',
      type: 'READY',
      expiresAt: 1767225600000,
      originalWidth: null,
      originalHeight: null,
      storedWidth: null,
      storedHeight: null,
    })),
    deleteUpload: vi.fn().mockResolvedValue(undefined),
    uploadFile: vi.fn().mockResolvedValue(undefined),
    ...overrides,
  }
}

describe('Attachment uploads lifecycle & safety', () => {
  beforeEach(() => {
    localStorage.clear()
    vi.restoreAllMocks()
  })

  afterEach(() => {
    localStorage.clear()
  })

  it('keeps the original file and operation through offline retry and emits only the Temp receipt', async () => {
    const service = createFakeStorageService()
    const receiptId = '77777777-7777-4777-8777-777777777777'
    const upload = vi.fn<TempAttachmentUpload>()
      .mockRejectedValueOnce(new TempFileError('OFFLINE'))
      .mockImplementationOnce(async (_id, _file, progress, _signal, _retry, onRoute) => {
        onRoute?.('Relay')
        progress(0.5)
        return { receiptId, route: 'Relay' }
      })
    const file = new File(['original bytes'], 'photo.webp', { type: 'image/webp' })
    const { result } = renderHook(() => useAttachmentUploads({ storageService: service, tempUpload: upload }))
    let localId = ''
    act(() => { localId = result.current.addFiles([file])[0]!.localId })
    await vi.waitFor(() => expect(result.current.uploads[0]?.temp).toEqual({ error: 'OFFLINE' }))
    await act(async () => { await result.current.retryComplete(localId) })
    expect(upload.mock.calls.map(([id, bytes, , , retry]) => [id, bytes, retry])).toEqual([
      [localId, file, false], [localId, file, true],
    ])
    expect(service.reserveUpload).not.toHaveBeenCalled()
    const parts = [createAttachmentPart(localId, file.name)]
    expect(partsToMessageContents(resolveSubmissionPayload(parts, result.current.uploads))).toEqual([
      { type: 'TEMP_ATTACHMENT', receiptId },
    ])
  })

  it('creates the Temp preview from the uploaded original and revokes it on removal or unmount', async () => {
    const source = new File(['original bytes'], 'preview.png', { type: 'image/png' })
    const upload = vi.fn<TempAttachmentUpload>().mockResolvedValue({ receiptId: 'temp-receipt', route: 'P2P' })
    const create = vi.spyOn(URL, 'createObjectURL').mockReturnValueOnce('blob:removed').mockReturnValueOnce('blob:unmounted')
    const revoke = vi.spyOn(URL, 'revokeObjectURL')
    const { result, unmount } = renderHook(() => useAttachmentUploads({ tempUpload: upload }))

    let localId = ''
    await act(async () => { localId = result.current.addFiles([source])[0]!.localId })
    expect(result.current.uploads[0]).toMatchObject({ previewUrl: 'blob:removed', status: 'ready', temp: { receiptId: 'temp-receipt', route: 'P2P' } })
    expect(create).toHaveBeenCalledExactlyOnceWith(source)
    expect(upload.mock.calls[0]?.[1]).toBe(source)
    act(() => result.current.releaseUpload(localId))
    expect(revoke).toHaveBeenCalledExactlyOnceWith('blob:removed')

    await act(async () => { result.current.addFiles([source]) })
    unmount()
    expect(revoke.mock.calls).toEqual([['blob:removed'], ['blob:unmounted']])
  })

  it.each([undefined, null])('blocks unplaced uploads without reserving shared storage (Temp: %s)', async (tempUpload) => {
    const reserve = vi.spyOn(storageService, 'reserveUpload').mockRejectedValue(new Error('unexpected storage upload'))
    const onError = vi.fn()
    const scope = 'session-scope'
    persistPendingUnknownUpload(scope, {
      localId: 'previous-local', uploadId: 'previous-upload', filename: 'old.txt',
      mediaType: 'text/plain', sizeBytes: 1, sha256: 'old-hash',
    })
    const { result } = renderHook(() => useAttachmentUploads({ tempUpload, scope, onError }))

    await act(async () => {
      expect(result.current.addFiles([new File(['new'], 'new.txt', { type: 'text/plain' })])).toEqual([])
      await result.current.retryComplete('previous-local')
    })
    expect(result.current.uploads).toEqual([])
    expect(reserve).not.toHaveBeenCalled()
    expect(onError).toHaveBeenCalledWith(expect.objectContaining({
      filename: 'new.txt', reason: translate('ai.runtime.composer.uploadPlacementUnavailable'),
    }))
  })

  it('persists the same original image dimensions in its reservation and unknown-upload identity', async () => {
    const service = createFakeStorageService({
      completeUpload: vi.fn().mockRejectedValue(new TypeError('network interrupted')),
    })
    const source = new File(['source-image'], 'photo.webp', { type: 'image/webp' })
    const scope = 'thread:image-metadata'
    const { result } = renderHook(() => useAttachmentUploads({
      storageService: service,
      hashFile: async () => 'same-source-hash',
      scope,
    }))

    let localId = ''
    act(() => { localId = result.current.addFiles([source])[0]!.localId })
    await vi.waitFor(() => expect(result.current.uploads[0]?.status).toBe('complete_unknown'))

    const reservation = vi.mocked(service.reserveUpload).mock.calls[0]?.[0]
    const pending = loadUnknownUploads(scope)[0]
    expect(reservation).toMatchObject({
      originalWidth: 2000,
      originalHeight: 1000,
      storedWidth: 2000,
      storedHeight: 1000,
    })
    expect(pending).toMatchObject({
      localId,
      originalWidth: reservation?.originalWidth,
      originalHeight: reservation?.originalHeight,
      storedWidth: reservation?.storedWidth,
      storedHeight: reservation?.storedHeight,
    })
  })

  it('uploads original image bytes and changes image tier without re-uploading', async () => {
    const service = createFakeStorageService()
    const source = new File(['source-image'], 'photo.webp', { type: 'image/webp' })
    const hashFile = vi.fn(async () => 'same-source-hash')
    const { result } = renderHook(() => useAttachmentUploads({
      storageService: service,
      hashFile,
    }))

    act(() => result.current.addFiles([source, new File(['doc'], 'note.txt', { type: 'text/plain' })]))
    await vi.waitFor(() => expect(result.current.uploads.every((upload) => upload.status === 'ready')).toBe(true))
    const imageUpload = result.current.uploads.find((upload) => upload.filename === source.name)!
    const localId = imageUpload.localId
    const imageRequest = vi.mocked(service.reserveUpload).mock.calls
      .map(([request]) => request)
      .find((request) => request.filename === source.name)
    expect(imageRequest).toEqual({
      filename: source.name,
      mediaType: source.type,
      sha256: 'same-source-hash',
      originalWidth: 2000,
      originalHeight: 1000,
      storedWidth: 2000,
      storedHeight: 1000,
      sizeBytes: String(source.size),
    })
    expect(hashFile).toHaveBeenCalledWith(source, expect.anything())
    expect(service.uploadFile).toHaveBeenCalledWith(expect.anything(), source, expect.anything())

    act(() => result.current.updateImageTier(localId, '1080P'))
    expect(result.current.uploads.find((upload) => upload.localId === localId)?.imageTier).toBe('1080P')
    expect(service.reserveUpload).toHaveBeenCalledTimes(2)
    expect(service.deleteUpload).not.toHaveBeenCalled()
    expect(service.uploadFile).toHaveBeenCalledTimes(2)
  })

  describe('H06: Worker hashing error handling & abort', () => {
    it('rejects all pending promises and recreates worker on fatal error event', async () => {
      // 测试意图：验证 Worker 运行时 error 发生时拒绝所有等待中的 hash Promise，并清理 terminate 重新实例化
      let workerInstanceCount = 0

      class MockWorker {
        listeners: Record<string, EventCallback[]> = {}
        lastPostedRequestId: string | null = null
        constructor() {
          workerInstanceCount++
          mockWorkers.push(this)
        }
        addEventListener(event: string, fn: EventCallback) {
          this.listeners[event] = this.listeners[event] || []
          this.listeners[event].push(fn)
        }
        removeEventListener(event: string, fn: EventCallback) {
          if (this.listeners[event]) {
            this.listeners[event] = this.listeners[event].filter((f) => f !== fn)
          }
        }
        postMessage(data: unknown) {
          if (data && typeof data === 'object' && 'requestId' in data) {
            this.lastPostedRequestId = String((data as { requestId: string }).requestId)
          }
        }
        terminate = vi.fn()
      }

      const mockWorkers: MockWorker[] = []
      vi.stubGlobal('Worker', MockWorker)

      const hasher = createWorkerHasher()
      const dummyFile = new File(['abc'], 'test.txt', { type: 'text/plain' })
      const hashPromise = hasher(dummyFile)

      expect(workerInstanceCount).toBe(1)
      const currentWorker = mockWorkers[0]

      // 触发 Worker error 事件
      act(() => {
        const errorEvent = { message: 'Worker crashed' }
        currentWorker.listeners['error']?.forEach((fn) => fn(errorEvent))
      })

      await expect(hashPromise).rejects.toThrow('Worker crashed')
      expect(currentWorker.terminate).toHaveBeenCalledTimes(1)

      // 下一次散列调用应重建全新 Worker 实例，且能成功响应
      const secondPromise = hasher(dummyFile)
      expect(workerInstanceCount).toBe(2)
      const secondWorker = mockWorkers[1]
      act(() => {
        const reqId = secondWorker.lastPostedRequestId ?? 'any'
        secondWorker.listeners['message']?.forEach((fn) =>
          fn({ data: { requestId: reqId, sha256: 'hash-ok' } }),
        )
      })
      await expect(secondPromise).resolves.toBe('hash-ok')
    })

    it('rejects pending requests and recreates worker on messageerror event', async () => {
      // 测试意图：验证当 Worker 收到反序列化失败的 messageerror 事件时，当前等待的 Promise 被拒绝，且实例被销毁，下次调用重建全新 Worker 成功执行
      let workerInstanceCount = 0

      class MockWorker {
        listeners: Record<string, EventCallback[]> = {}
        lastPostedRequestId: string | null = null
        constructor() {
          workerInstanceCount++
          mockWorkers.push(this)
        }
        addEventListener(event: string, fn: EventCallback) {
          this.listeners[event] = this.listeners[event] || []
          this.listeners[event].push(fn)
        }
        removeEventListener(event: string, fn: EventCallback) {
          if (this.listeners[event]) {
            this.listeners[event] = this.listeners[event].filter((f) => f !== fn)
          }
        }
        postMessage(data: unknown) {
          if (data && typeof data === 'object' && 'requestId' in data) {
            this.lastPostedRequestId = String((data as { requestId: string }).requestId)
          }
        }
        terminate = vi.fn()
      }

      const mockWorkers: MockWorker[] = []
      vi.stubGlobal('Worker', MockWorker)

      const hasher = createWorkerHasher()
      const dummyFile = new File(['abc'], 'test.txt', { type: 'text/plain' })
      const hashPromise = hasher(dummyFile)

      expect(workerInstanceCount).toBe(1)
      const currentWorker = mockWorkers[0]

      // 触发 Worker messageerror 事件
      act(() => {
        currentWorker.listeners['messageerror']?.forEach((fn) => fn(new MessageEvent('messageerror')))
      })

      await expect(hashPromise).rejects.toThrow('Hash worker message deserialization error')
      expect(currentWorker.terminate).toHaveBeenCalledTimes(1)

      // 下一次散列调用应重建全新 Worker 实例，且能成功响应
      const secondPromise = hasher(dummyFile)
      expect(workerInstanceCount).toBe(2)
      const secondWorker = mockWorkers[1]
      act(() => {
        const reqId = secondWorker.lastPostedRequestId ?? 'any'
        secondWorker.listeners['message']?.forEach((fn) =>
          fn({ data: { requestId: reqId, sha256: 'hash-after-messageerror' } }),
        )
      })
      await expect(secondPromise).resolves.toBe('hash-after-messageerror')
    })

    it('settles immediately when postMessage throws', async () => {
      // 测试意图：验证 postMessage 序列化或环境抛错时，Promise 立即 reject 而不永久挂起
      class MockPostMessageErrorWorker {
        listeners: Record<string, EventCallback[]> = {}
        addEventListener(event: string, fn: EventCallback) {
          this.listeners[event] = this.listeners[event] || []
          this.listeners[event].push(fn)
        }
        removeEventListener() {}
        postMessage() {
          throw new DOMException('DataCloneError')
        }
        terminate = vi.fn()
      }
      vi.stubGlobal('Worker', MockPostMessageErrorWorker)

      const hasher = createWorkerHasher()
      const dummyFile = new File(['abc'], 'test.txt', { type: 'text/plain' })
      await expect(hasher(dummyFile)).rejects.toThrow('DataCloneError')
    })

    it('aborts hashing wait when AbortSignal triggers', async () => {
      // 测试意图：验证通过 AbortSignal 中止 hash 等待时 Promise 立即以 AbortError reject
      class MockHangingWorker {
        addEventListener() {}
        removeEventListener() {}
        postMessage() {}
        terminate = vi.fn()
      }
      vi.stubGlobal('Worker', MockHangingWorker)

      const hasher = createWorkerHasher()
      const controller = new AbortController()
      const dummyFile = new File(['abc'], 'test.txt', { type: 'text/plain' })
      const hashPromise = hasher(dummyFile, controller.signal)

      controller.abort()
      await expect(hashPromise).rejects.toMatchObject({ name: 'AbortError' })
    })
  })

  describe('H07: AbortController per upload and unmount cleanup contracts', () => {
    it('aborts active upload fetch when releaseUpload is called', async () => {
      // 测试意图：验证用户主动移除附件时通过 AbortController 真正中断在途 PUT 请求
      let capturedSignal: AbortSignal | undefined
      const service = createFakeStorageService({
        uploadFile: vi.fn().mockImplementation((_put, _file, signal) => {
          capturedSignal = signal
          return new Promise(() => {}) // 挂起
        }),
      })

      const { result } = renderHook(() =>
        useAttachmentUploads({
          storageService: service,
          hashFile: async () => 'sha-123',
        }),
      )

      act(() => {
        result.current.addFiles([new File(['test'], 'photo.png', { type: 'image/png' })])
      })

      await vi.waitFor(() => expect(capturedSignal).toBeDefined())
      expect(capturedSignal?.aborted).toBe(false)

      const localId = result.current.uploads[0].localId
      act(() => {
        result.current.releaseUpload(localId)
      })

      expect(capturedSignal?.aborted).toBe(true)
    })

    it('does NOT delete upload handle on remove if attachment is already detached (in-flight message)', async () => {
      // 测试意图：验证已发消息使用中（detached=true）的附件即使被移除，也不删除服务端已被消息引用的句柄
      const service = createFakeStorageService()
      const { result } = renderHook(() =>
        useAttachmentUploads({
          storageService: service,
          hashFile: async () => 'sha-123',
        }),
      )

      act(() => {
        result.current.addFiles([new File(['test'], 'photo.png', { type: 'image/png' })])
      })
      await vi.waitFor(() => expect(result.current.uploads[0]?.status).toBe('ready'))
      const localId = result.current.uploads[0].localId

      // 标记为已挂起进入发送管道
      act(() => {
        result.current.markDetached(new Set([localId]), true)
      })

      // 移除时由于 detached=true，绝不调用 deleteUpload
      act(() => {
        result.current.releaseUpload(localId)
      })

      expect(service.deleteUpload).not.toHaveBeenCalled()
    })

    it('preserves READY upload on unmount if draft still references it, and deletes orphaned READY upload', async () => {
      // 测试意图：验证草稿仍持有该 uploadId 时 unmount 保留至 TTL（不破坏草稿恢复契约）；完全未引用的孤立就绪附件主动释放
      const service = createFakeStorageService()
      const referencedPart = createAttachmentPart('res-ref', 'referenced.png')

      // Case 1: 草稿持有 uploadId，unmount 不调用 deleteUpload
      const { unmount: unmountReferenced } = renderHook(() =>
        useAttachmentUploads({
          storageService: service,
          hashFile: async () => 'sha-1',
          parts: [referencedPart],
        }),
      )

      // Case 2: 孤立未引用的 READY 上传，unmount 主动释放
      const { result: hookOrphan, unmount: unmountOrphan } = renderHook(() =>
        useAttachmentUploads({
          storageService: service,
          hashFile: async () => 'sha-2',
          parts: [], // 草稿无引用
        }),
      )

      act(() => {
        hookOrphan.current.addFiles([new File(['data'], 'orphan.png', { type: 'image/png' })])
      })
      await vi.waitFor(() => expect(hookOrphan.current.uploads[0]?.status).toBe('ready'))
      const orphanUploadId = hookOrphan.current.uploads[0].uploadId!

      unmountOrphan()
      expect(service.deleteUpload).toHaveBeenCalledWith(orphanUploadId)

      vi.mocked(service.deleteUpload).mockClear()
      unmountReferenced()
      // 被引用的草稿句柄不释放
      expect(service.deleteUpload).not.toHaveBeenCalled()
    })
  })

  describe('H03: Ambiguous complete retention, reload restoration & retry', () => {
    it('classifies 5xx/408/429 and network errors as ambiguous outcome', () => {
      // 测试意图：验证 isAmbiguousUploadOutcome 对网络异常、5xx、408、429 正确定位为结果未知
      expect(isAmbiguousUploadOutcome(new ApiError('network down'))).toBe(true)
      expect(isAmbiguousUploadOutcome(new ApiError('timeout', 408))).toBe(true)
      expect(isAmbiguousUploadOutcome(new ApiError('rate limit', 429))).toBe(true)
      expect(isAmbiguousUploadOutcome(new ApiError('internal server error', 500))).toBe(true)
      expect(isAmbiguousUploadOutcome(new ApiError('bad gateway', 502))).toBe(true)
      expect(isAmbiguousUploadOutcome(new TypeError('Failed to fetch'))).toBe(true)

      // 确定未接受错误
      expect(isAmbiguousUploadOutcome(new ApiError('bad request', 400))).toBe(false)
      expect(isAmbiguousUploadOutcome(new ApiError('not found', 404))).toBe(false)
      expect(isAmbiguousUploadOutcome(new ApiError('forbidden', 403))).toBe(false)
    })

    it('retains uploadId without DELETE on ambiguous complete failure, persists to scope, and allows retryComplete', async () => {
      // 测试意图：验证 complete 遇 503 时不调 deleteUpload、置为 complete_unknown、写入 scope，并支持 retryComplete 成功
      const scope = 'agent-pane:CHAT:c1:pane-1'
      let completeFail = true

      const service = createFakeStorageService({
        completeUpload: vi.fn().mockImplementation(async (id: string) => {
          if (completeFail) {
            throw new ApiError('Service Unavailable', 503)
          }
          return {
            type: 'READY',
            id,
            blobId: 'b-1',
            expiresAt: 1786492800000,
          }
        }),
      })

      const errors: AttachmentUploadError[] = []
      const { result } = renderHook(() =>
        useAttachmentUploads({
          storageService: service,
          hashFile: async () => 'sha-abc',
          scope,
          onError: (e) => errors.push(e),
        }),
      )

      act(() => {
        result.current.addFiles([new File(['bytes'], 'test.png', { type: 'image/png' })])
      })

      await vi.waitFor(() => {
        expect(result.current.uploads[0]?.status).toBe('complete_unknown')
      })

      const uploadId = result.current.uploads[0].uploadId
      expect(uploadId).toBe('res-1')
      // 绝不调用 deleteUpload
      expect(service.deleteUpload).not.toHaveBeenCalled()
      expect(errors).toHaveLength(1)

      // 检查 scope 存储中是否已经持久化该未知上传元数据
      const stored = loadUnknownUploads(scope)
      expect(stored).toHaveLength(1)
      expect(stored[0].uploadId).toBe('res-1')

      // unmount 绝不删除 complete_unknown 句柄
      // 此时模拟 reload：同 scope 重新挂载
      const { result: reloadedHook } = renderHook(() =>
        useAttachmentUploads({
          storageService: service,
          hashFile: async () => 'sha-abc',
          scope,
        }),
      )

      expect(reloadedHook.current.uploads).toHaveLength(1)
      expect(reloadedHook.current.uploads[0].status).toBe('complete_unknown')
      expect(reloadedHook.current.uploads[0].uploadId).toBe('res-1')

      // 允许点击重试：retryComplete
      completeFail = false
      await act(async () => {
        await reloadedHook.current.retryComplete(reloadedHook.current.uploads[0].localId)
      })

      expect(reloadedHook.current.uploads[0].status).toBe('ready')
      expect(reloadedHook.current.uploads[0].uploadId).toBe('res-1')
      // 成功后持久化清理
      expect(loadUnknownUploads(scope)).toHaveLength(0)
    })

    it('cleans up and deletes reserved handle when completeUpload rejects with definitive 400 error', async () => {
      // 测试意图：验证 complete 明确收到 400 失败时安全 cleanup 并释放 reserved handle
      const scope = 'agent-pane:test'
      const service = createFakeStorageService({
        completeUpload: vi.fn().mockRejectedValue(new ApiError('Bad Request', 400)),
      })

      const { result } = renderHook(() =>
        useAttachmentUploads({
          storageService: service,
          hashFile: async () => 'sha-abc',
          scope,
        }),
      )

      act(() => {
        result.current.addFiles([new File(['bytes'], 'bad.png', { type: 'image/png' })])
      })

      await vi.waitFor(() => {
        expect(service.deleteUpload).toHaveBeenCalledWith('res-1')
      })
      expect(result.current.uploads).toHaveLength(0)
      expect(loadUnknownUploads(scope)).toHaveLength(0)
    })

    it('fails closed when Storage quota is exceeded before completeUpload: aborts and calls completeUpload 0 times', async () => {
      // 测试意图：验证 Storage 存储满额时（QuotaExceededError），严格阻止发送 completeUpload（0 次），清理 handle 并报错
      const scope = 'agent-pane:quota-test'
      const setItemSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
        throw new DOMException('QuotaExceededError', 'QuotaExceededError')
      })

      const service = createFakeStorageService()
      const errors: AttachmentUploadError[] = []
      const { result } = renderHook(() =>
        useAttachmentUploads({
          storageService: service,
          hashFile: async () => 'sha-123',
          scope,
          onError: (e) => errors.push(e),
        }),
      )

      act(() => {
        result.current.addFiles([new File(['bytes'], 'photo.png', { type: 'image/png' })])
      })

      await vi.waitFor(() => {
        expect(errors).toHaveLength(1)
      })

      // 核心断言：completeUpload 调用 0 次（Fail Closed）！
      expect(service.completeUpload).toHaveBeenCalledTimes(0)
      // 预留的 handle 已被安全 deleteUpload 清理
      expect(service.deleteUpload).toHaveBeenCalledWith('res-1')
      expect(result.current.uploads).toHaveLength(0)

      setItemSpy.mockRestore()
    })

    it('interleaved two attachments: one success does not drop or overwrite the other unknown upload', async () => {
      // 测试意图：两附件并发，A 成功返回 200，B 遇到 503 unknown；A 成功 resolve 绝不误删 B 的持久化 unknown 记录
      const scope = 'agent-pane:interleaved'
      const service = createFakeStorageService({
        reserveUpload: vi.fn().mockImplementation(async (req) => ({
          type: 'PENDING',
          id: `res-${req.filename}`,
          presignedPut: {
            method: 'PUT',
            url: `https://s3.test/res-${req.filename}`,
            headers: {},
            expiresAt: 1786492800000,
            mediaType: null,
            sizeBytes: null,
          },
          expiresAt: 1786492800000,
        })),
        completeUpload: vi.fn().mockImplementation(async (id: string) => {
          if (id === 'res-fileB.png') {
            throw new ApiError('Service Unavailable', 503)
          }
          return {
            type: 'READY',
            id,
            blobId: 'b',
            expiresAt: 1786492800000,
          }
        }),
      })

      const { result } = renderHook(() =>
        useAttachmentUploads({
          storageService: service,
          hashFile: async (file) => `sha-${file.name}`,
          scope,
        }),
      )

      act(() => {
        result.current.addFiles([
          new File(['aaa'], 'fileA.png', { type: 'image/png' }),
          new File(['bbb'], 'fileB.png', { type: 'image/png' }),
        ])
      })

      await vi.waitFor(() => {
        expect(service.completeUpload).toHaveBeenCalledTimes(2)
      })

      await vi.waitFor(() => {
        const statuses = result.current.uploads.map((u) => u.status)
        expect(statuses).toContain('ready')
        expect(statuses).toContain('complete_unknown')
      })

      // 验证 Storage 中依然保留了 fileB.png 的未知元数据，fileA 的成功并未将其冲掉
      const stored = loadUnknownUploads(scope)
      expect(stored).toHaveLength(1)
      expect(stored[0].uploadId).toBe('res-fileB.png')
    })

    it('old scope completion does not leak or contaminate new scope', async () => {
      // 测试意图：旧 scope 发生上传中途组件切换至新 scope，旧 scope 的 resolve 绝不写入新 scope
      let resolveOldComplete!: (v: StorageUploadDTO) => void
      const service = createFakeStorageService({
        completeUpload: vi.fn().mockImplementation(() => {
          return new Promise((resolve) => {
            resolveOldComplete = resolve
          })
        }),
      })

      let currentScope = 'scope-alpha'
      const { result, rerender } = renderHook(() =>
        useAttachmentUploads({
          storageService: service,
          hashFile: async () => 'sha-1',
          scope: currentScope,
        }),
      )

      act(() => {
        result.current.addFiles([new File(['test'], 'alpha.png', { type: 'image/png' })])
      })

      await vi.waitFor(() => expect(service.completeUpload).toHaveBeenCalledTimes(1))

      // 此时切换至新 scope
      currentScope = 'scope-beta'
      rerender()

      // 新 scope 初始应为空
      expect(result.current.uploads).toHaveLength(0)

      // 旧 scope complete 完成
      await act(async () => {
        resolveOldComplete({
          id: 'res-alpha',
          blobId: 'b',
          type: 'READY',
          expiresAt: 1767225600000,
          originalWidth: null,
          originalHeight: null,
          storedWidth: null,
          storedHeight: null,
        })
      })

      // 新 scope 依然保持纯净，无任何 alpha 的数据泄露
      expect(result.current.uploads).toHaveLength(0)
      expect(loadUnknownUploads('scope-beta')).toHaveLength(0)
    })

    it('preserves identity in storage during in-flight complete and restores on reload', async () => {
      // 测试意图：验证在 complete 发起中（网络在途、尚未 resolve 时），存储中已经存在该 uploadId；模拟窗口刷新重新挂载可恢复
      const scope = 'scope-inflight'
      let inFlightStorageSnapshot: ReturnType<typeof loadUnknownUploads> = []
      const service = createFakeStorageService({
        completeUpload: vi.fn().mockImplementation(async () => {
          // 在 complete 请求飞行途中检查 Storage
          inFlightStorageSnapshot = loadUnknownUploads(scope)
          // 模拟在途时发生崩溃/刷新，挂起不返回
          return new Promise(() => {})
        }),
      })

      renderHook(() =>
        useAttachmentUploads({
          storageService: service,
          hashFile: async () => 'sha-inflight',
          scope,
        }),
      ).result.current.addFiles([new File(['bytes'], 'inflight.png', { type: 'image/png' })])

      await vi.waitFor(() => expect(inFlightStorageSnapshot.length).toBe(1))
      expect(inFlightStorageSnapshot[0].uploadId).toBe('res-1')

      // 模拟页面 reload 挂载：同 scope 重新挂载
      const { result: reloaded } = renderHook(() =>
        useAttachmentUploads({
          storageService: service,
          hashFile: async () => 'sha-inflight',
          scope,
        }),
      )

      expect(reloaded.current.uploads).toHaveLength(1)
      expect(reloaded.current.uploads[0].uploadId).toBe('res-1')
      expect(reloaded.current.uploads[0].status).toBe('complete_unknown')
    })

    it('readback failure in persistPendingUnknownUpload aborts pipeline with zero completeUpload calls', async () => {
      // 测试意图：验证在 completeUpload 前进行 unknown upload 持久化时，若 readback 读回校验失败，
      // 必须遵循 fail-closed 契约，绝不继续调用 completeUpload（调用次数为 0），并清理已预留的 uploadId
      const scope = 'scope-readback-fail'
      const service = createFakeStorageService()
      const errors: AttachmentUploadError[] = []

      // 模拟 localStorage.getItem 在 readback 时返回损毁内容导致校验失败
      const originalGetItem = localStorage.getItem.bind(localStorage)
      vi.spyOn(Storage.prototype, 'getItem').mockImplementation(function (this: Storage, key: string) {
        if (key.includes('unknown-uploads') && key.includes(scope)) {
          return 'corrupted-readback-data'
        }
        return originalGetItem(key)
      })

      const { result } = renderHook(() =>
        useAttachmentUploads({
          storageService: service,
          hashFile: async () => 'sha-readback-fail',
          scope,
          onError: (err) => errors.push(err),
        }),
      )

      act(() => {
        result.current.addFiles([new File(['test'], 'readback-fail.png', { type: 'image/png' })])
      })

      await vi.waitFor(() => {
        expect(errors).toHaveLength(1)
      })

      // 关键断言：completeUpload 调用次数必须为 0
      expect(service.completeUpload).toHaveBeenCalledTimes(0)
      // 已预留的 uploadId 必须被释放删除
      expect(service.deleteUpload).toHaveBeenCalledWith('res-1')
      // 该失败项被从 UI uploads 列表中 drop 掉
      expect(result.current.uploads).toHaveLength(0)
    })

    it('retryComplete preserves unknown identity on scope switch so reload can recover attachment, and does not pollute new scope UI', async () => {
      // 测试意图：验证针对 scope-A 的 unknown upload 进行 retryComplete 时，若在途期间切换到 scope-B，
      // 由于 READY 状态未能移交给当前 UI 与 composer draft，旧 scope-A 必须保留原 unknown identity 供下次恢复，
      // 绝不误删 pending 记录，也绝不调用 deleteUpload 误删远端资源，且不污染 scope-B 的 UI。
      const scopeA = 'scope-retry-A'
      const scopeB = 'scope-retry-B'

      // 先在 scopeA 中持久化一条 unknown upload
      persistPendingUnknownUpload(scopeA, {
        localId: 'local-a-1',
        uploadId: 'upload-a-1',
        filename: 'fileA.png',
        mediaType: 'image/png',
        sizeBytes: 1234,
        sha256: 'sha-a',
      })

      let resolveSlowComplete!: (v: StorageUploadDTO) => void
      const slowCompletePromise = new Promise<StorageUploadDTO>((resolve) => {
        resolveSlowComplete = resolve
      })

      const service = createFakeStorageService({
        completeUpload: vi.fn().mockImplementation(() => slowCompletePromise),
      })

      let currentScope = scopeA
      const { result, rerender, unmount } = renderHook(() =>
        useAttachmentUploads({
          storageService: service,
          hashFile: async () => 'sha-1',
          scope: currentScope,
        }),
      )

      // 挂载后 scopeA 应恢复出一条 complete_unknown 条目
      expect(result.current.uploads).toHaveLength(1)
      expect(result.current.uploads[0].localId).toBe('local-a-1')
      expect(result.current.uploads[0].status).toBe('complete_unknown')

      // 触发 retryComplete 进入在途
      act(() => {
        void result.current.retryComplete('local-a-1')
      })
      expect(result.current.uploads[0].status).toBe('uploading')

      // 此时用户切换至 scopeB（触发 generation 递增和 scope 改变）
      currentScope = scopeB
      rerender()

      // scopeB 当前为空
      expect(result.current.uploads).toHaveLength(0)

      // 此时旧 scopeA 的 completeUpload 成功返回
      await act(async () => {
        resolveSlowComplete({
          id: 'upload-a-1',
          blobId: 'blob-a-1',
          type: 'READY',
          expiresAt: 1767225600000,
          originalWidth: null,
          originalHeight: null,
          storedWidth: null,
          storedHeight: null,
        })
      })

      // 核心验证 1：原 scopeA 的持久化 unknown 记录被完整保留供下次恢复，绝不提前误删！
      const preserved = loadUnknownUploads(scopeA)
      expect(preserved).toHaveLength(1)
      expect(preserved[0].uploadId).toBe('upload-a-1')

      // 核心验证 2：远端资源绝未被 deleteUpload 释放
      expect(service.deleteUpload).not.toHaveBeenCalled()

      // 核心验证 3：当前 scopeB 的 UI 列表绝未被旧响应污染
      expect(result.current.uploads).toHaveLength(0)

      unmount()

      // 核心验证 4：重新切回 scopeA 重新挂载，能正常从 pending 存储中恢复该条目
      const { result: reloaded } = renderHook(() =>
        useAttachmentUploads({
          storageService: service,
          hashFile: async () => 'sha-1',
          scope: scopeA,
        }),
      )
      expect(reloaded.current.uploads).toHaveLength(1)
      expect(reloaded.current.uploads[0].uploadId).toBe('upload-a-1')
      expect(reloaded.current.uploads[0].status).toBe('complete_unknown')
    })

    it('retryComplete does not resurrect item if user removed it during in-flight complete', async () => {
      // 测试意图：验证在 retryComplete 请求在途期间，若用户主动调用 removeUpload 移除了该附件，
      // 请求成功后由于 uploads 中已无该条目，isStillActive 拦截生效，绝不能复活该条目
      const scope = 'scope-user-cancel'
      persistPendingUnknownUpload(scope, {
        localId: 'local-cancel-1',
        uploadId: 'upload-cancel-1',
        filename: 'cancel.png',
        mediaType: 'image/png',
        sizeBytes: 5678,
        sha256: 'sha-cancel',
      })

      let resolveSlowComplete!: (v: StorageUploadDTO) => void
      const slowCompletePromise = new Promise<StorageUploadDTO>((resolve) => {
        resolveSlowComplete = resolve
      })

      const service = createFakeStorageService({
        completeUpload: vi.fn().mockImplementation(() => slowCompletePromise),
      })

      const { result } = renderHook(() =>
        useAttachmentUploads({
          storageService: service,
          hashFile: async () => 'sha-1',
          scope,
        }),
      )

      expect(result.current.uploads).toHaveLength(1)
      act(() => {
        void result.current.retryComplete('local-cancel-1')
      })
      expect(result.current.uploads[0].status).toBe('uploading')

      // 用户在在途期间主动移除该上传项
      act(() => {
        result.current.releaseUpload('local-cancel-1')
      })
      expect(result.current.uploads).toHaveLength(0)

      // 慢请求成功返回
      await act(async () => {
        resolveSlowComplete({
          id: 'upload-cancel-1',
          blobId: 'blob-cancel-1',
          type: 'READY',
          expiresAt: 1767225600000,
          originalWidth: null,
          originalHeight: null,
          storedWidth: null,
          storedHeight: null,
        })
      })

      // 关键断言：已删除项绝不复活到 UI 中
      expect(result.current.uploads).toHaveLength(0)
    })
  })
})
