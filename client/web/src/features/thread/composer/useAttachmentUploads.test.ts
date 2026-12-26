import { act, renderHook } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { createAttachmentPart, partsToMessageContents } from '@/features/thread/composer/composer-parts'
import { resolveSubmissionPayload } from '@/features/thread/runtime/thread-panel/composer-submission'
import { TempFileError } from '@/platform/mux/tempFile'
import type { TempAttachmentUpload } from '@/platform/app-events/temp-attachments'
import { setLocale, translate } from '@/shared/i18n'
import {
  canSubmitParts,
  useAttachmentUploads,
  type AttachmentUploadError,
} from '@/features/thread/composer/useAttachmentUploads'

describe('Attachment uploads lifecycle & safety', () => {
  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('keeps the original file and operation through offline retry and emits only the Temp receipt', async () => {
    const receiptId = '77777777-7777-4777-8777-777777777777'
    const upload = vi.fn<TempAttachmentUpload>()
      .mockRejectedValueOnce(new TempFileError('OFFLINE'))
      .mockImplementationOnce(async (_id, _file, progress, _signal, _retry, onRoute) => {
        onRoute?.('Relay')
        progress(0.5)
        return { receiptId, route: 'Relay' }
      })
    const file = new File(['original bytes'], 'photo.webp', { type: 'image/webp' })
    const { result } = renderHook(() => useAttachmentUploads({ tempUpload: upload }))

    let localId = ''
    act(() => { localId = result.current.addFiles([file])[0]!.localId })
    await vi.waitFor(() => expect(result.current.uploads[0]).toMatchObject({ status: 'failed', error: 'OFFLINE' }))
    expect(canSubmitParts([createAttachmentPart(localId, file.name)], result.current.uploads)).toBe(false)

    await act(async () => { await result.current.retryUpload(localId) })
    expect(result.current.uploads[0]).toMatchObject({
      localId,
      status: 'ready',
      progress: 1,
      receiptId,
      route: 'Relay',
      error: undefined,
    })
    expect(upload.mock.calls.map(([id, bytes, , , retry]) => [id, bytes, retry])).toEqual([
      [localId, file, false],
      [localId, file, true],
    ])
    const parts = [createAttachmentPart(localId, file.name)]
    expect(canSubmitParts(parts, result.current.uploads)).toBe(true)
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
    expect(result.current.uploads[0]).toMatchObject({
      previewUrl: 'blob:removed',
      status: 'ready',
      receiptId: 'temp-receipt',
      route: 'P2P',
    })
    expect(create).toHaveBeenCalledExactlyOnceWith(source)
    expect(upload.mock.calls[0]?.[1]).toBe(source)

    act(() => result.current.releaseUpload(localId))
    expect(revoke).toHaveBeenCalledExactlyOnceWith('blob:removed')
    expect(result.current.uploads).toEqual([])

    await act(async () => { result.current.addFiles([source]) })
    unmount()
    expect(revoke.mock.calls).toEqual([['blob:removed'], ['blob:unmounted']])
  })

  it.each([undefined, null])('blocks unplaced uploads and reports uploadPlacementUnavailable (Temp: %s)', async (tempUpload) => {
    const onError = vi.fn<(error: AttachmentUploadError) => void>()
    const { result } = renderHook(() => useAttachmentUploads({ tempUpload, scope: 'session-scope', onError }))

    await act(async () => {
      expect(result.current.addFiles([new File(['new'], 'new.txt', { type: 'text/plain' })])).toEqual([])
      await result.current.retryUpload('missing-local')
    })
    expect(result.current.uploads).toEqual([])
    expect(onError).toHaveBeenCalledWith(expect.objectContaining({
      filename: 'new.txt',
      reason: translate('ai.runtime.composer.uploadPlacementUnavailable'),
    }))
  })

  it('rejects files larger than 2 GiB with localized quota copy without starting an upload', () => {
    const upload = vi.fn<TempAttachmentUpload>()
    const onError = vi.fn<(error: AttachmentUploadError) => void>()
    const oversized = new File(['x'], 'huge.bin', { type: 'application/octet-stream' })
    Object.defineProperty(oversized, 'size', { value: 2 ** 31 + 1 })
    try {
      setLocale('zh-CN')
      const { result, rerender } = renderHook(() => useAttachmentUploads({ tempUpload: upload, onError }))

      act(() => {
        expect(result.current.addFiles([oversized])).toEqual([])
      })
      expect(upload).not.toHaveBeenCalled()
      expect(result.current.uploads).toEqual([])
      expect(onError).toHaveBeenLastCalledWith({
        filename: 'huge.bin',
        reason: '超出 2 GiB 附件空间',
      })

      act(() => setLocale('en-US'))
      rerender()
      act(() => {
        expect(result.current.addFiles([oversized])).toEqual([])
      })
      expect(onError).toHaveBeenLastCalledWith({
        filename: 'huge.bin',
        reason: 'Exceeds the 2 GiB attachment space',
      })
    } finally {
      setLocale('zh-CN')
    }
  })

  it('aborts the active signal when releaseUpload is called and ignores late completion', async () => {
    let capturedSignal: AbortSignal | undefined
    let resolveUpload!: (result: { receiptId: string; route: 'P2P' }) => void
    const upload = vi.fn<TempAttachmentUpload>((_id, _file, _progress, signal) => {
      capturedSignal = signal
      return new Promise((resolve) => {
        resolveUpload = resolve
      })
    })

    const { result } = renderHook(() => useAttachmentUploads({ tempUpload: upload }))
    let localId = ''
    act(() => { localId = result.current.addFiles([new File(['data'], 'photo.png', { type: 'image/png' })])[0]!.localId })

    expect(capturedSignal?.aborted).toBe(false)
    act(() => result.current.releaseUpload(localId))
    expect(capturedSignal?.aborted).toBe(true)
    expect(result.current.uploads).toEqual([])

    await act(async () => {
      resolveUpload({ receiptId: 'late-receipt', route: 'P2P' })
    })
    expect(result.current.uploads).toEqual([])
  })

  it('aborts and clears in-flight uploads on scope switch without leaking into the new scope', async () => {
    let capturedSignal: AbortSignal | undefined
    let resolveOld!: (result: { receiptId: string; route: 'P2P' }) => void
    const create = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:scope-alpha')
    const revoke = vi.spyOn(URL, 'revokeObjectURL')
    const upload = vi.fn<TempAttachmentUpload>((_id, _file, _progress, signal) => {
      capturedSignal = signal
      return new Promise((resolve) => {
        resolveOld = resolve
      })
    })

    const { result, rerender } = renderHook(
      ({ scope }: { scope: string }) => useAttachmentUploads({ tempUpload: upload, scope }),
      { initialProps: { scope: 'scope-alpha' } },
    )

    act(() => { result.current.addFiles([new File(['alpha'], 'alpha.png', { type: 'image/png' })]) })
    expect(create).toHaveBeenCalledOnce()
    expect(result.current.uploads).toHaveLength(1)
    expect(capturedSignal?.aborted).toBe(false)

    rerender({ scope: 'scope-beta' })
    expect(capturedSignal?.aborted).toBe(true)
    expect(revoke).toHaveBeenCalledWith('blob:scope-alpha')
    expect(result.current.uploads).toEqual([])

    await act(async () => {
      resolveOld({ receiptId: 'alpha-receipt', route: 'P2P' })
    })
    expect(result.current.uploads).toEqual([])
  })

  it('aborts in-flight uploads on unmount', () => {
    let capturedSignal: AbortSignal | undefined
    const upload = vi.fn<TempAttachmentUpload>((_id, _file, _progress, signal) => {
      capturedSignal = signal
      return new Promise(() => {})
    })

    const { result, unmount } = renderHook(() => useAttachmentUploads({ tempUpload: upload }))
    act(() => { result.current.addFiles([new File(['pending'], 'pending.txt', { type: 'text/plain' })]) })
    expect(capturedSignal?.aborted).toBe(false)

    unmount()
    expect(capturedSignal?.aborted).toBe(true)
  })

  it('marks generic upload exceptions as FAILED and toggles detached state', async () => {
    const upload = vi.fn<TempAttachmentUpload>().mockRejectedValueOnce(new Error('transport boom'))
    const { result } = renderHook(() => useAttachmentUploads({ tempUpload: upload }))

    let localId = ''
    act(() => { localId = result.current.addFiles([new File(['x'], 'fail.txt', { type: 'text/plain' })])[0]!.localId })
    await vi.waitFor(() => expect(result.current.uploads[0]).toMatchObject({ status: 'failed', error: 'FAILED' }))

    act(() => result.current.markDetached(new Set([localId]), true))
    expect(result.current.uploads[0]?.detached).toBe(true)

    act(() => result.current.markDetached(new Set([localId]), false))
    expect(result.current.uploads[0]?.detached).toBe(false)
  })
})
