import { useCallback, useEffect, useRef, useState } from 'react'
import {
  createPreviewUrl,
  revokePreviewUrl,
  type AttachmentUpload,
  type AttachmentUploadError,
} from '@/features/thread/composer/attachment-uploads'
import { createPartId } from '@/features/thread/composer/composer-parts'
import type { TempAttachmentUpload } from '@/platform/app-events/temp-attachments'
import { TempFileError } from '@/platform/mux/tempFile'
import { useI18n } from '@/shared/i18n'

export type {
  AttachmentUpload,
  AttachmentUploadError,
} from '@/features/thread/composer/attachment-uploads'
export {
  canSubmitParts,
  partForUpload,
  removePartsForUpload,
  uploadOccurrence,
} from '@/features/thread/composer/attachment-uploads'

/**
 * Composer 的临时附件上传注册表：持有在途状态、原始 File 与预览 URL，
 * 在 scope 切换与卸载时中止并清空在途上传。
 */
export function useAttachmentUploads(options?: {
  tempUpload?: TempAttachmentUpload | null
  scope?: string
  onError?: (error: AttachmentUploadError) => void
}) {
  const { t } = useI18n()
  const tempUpload = options?.tempUpload
  const scope = options?.scope
  const onErrorRef = useRef(options?.onError)
  useEffect(() => {
    onErrorRef.current = options?.onError
  }, [options?.onError])

  const [uploads, setUploads] = useState<AttachmentUpload[]>([])
  const uploadsRef = useRef<AttachmentUpload[]>(uploads)
  const filesRef = useRef(new Map<string, File>())
  const previewUrlsRef = useRef(new Map<string, string>())
  const abortControllersRef = useRef(new Map<string, AbortController>())

  const clearInFlight = useCallback(() => {
    for (const controller of abortControllersRef.current.values()) {
      controller.abort()
    }
    abortControllersRef.current.clear()
    filesRef.current.clear()
    for (const localId of Array.from(previewUrlsRef.current.keys())) {
      revokePreviewUrl(localId, previewUrlsRef.current)
    }
  }, [])

  const prevScopeRef = useRef(scope)
  useEffect(() => {
    if (prevScopeRef.current !== scope) {
      prevScopeRef.current = scope
      clearInFlight()
      setUploads([])
      uploadsRef.current = []
    }
  }, [clearInFlight, scope])

  useEffect(() => () => {
    clearInFlight()
  }, [clearInFlight])

  const updateUploads = useCallback(
    (updater: (current: AttachmentUpload[]) => AttachmentUpload[]) => {
      setUploads((current) => {
        const next = updater(current)
        uploadsRef.current = next
        return next
      })
    },
    [],
  )

  const patchUpload = useCallback(
    (localId: string, patch: Partial<AttachmentUpload>) => {
      updateUploads((current) =>
        current.map((upload) => (upload.localId === localId ? { ...upload, ...patch } : upload)),
      )
    },
    [updateUploads],
  )

  const runTemp = useCallback(async (localId: string, file: File, retry: boolean) => {
    if (!tempUpload) {
      return
    }
    const controller = abortControllersRef.current.get(localId)
    if (!controller) {
      return
    }
    patchUpload(localId, {
      status: 'uploading',
      progress: 0,
      receiptId: undefined,
      error: undefined,
      route: undefined,
    })
    try {
      const result = await tempUpload(
        localId,
        file,
        (progress) => {
          if (!controller.signal.aborted) {
            patchUpload(localId, { progress })
          }
        },
        controller.signal,
        retry,
        (route) => {
          if (!controller.signal.aborted) {
            patchUpload(localId, { route })
          }
        },
      )
      if (!controller.signal.aborted) {
        patchUpload(localId, {
          receiptId: result.receiptId,
          route: result.route,
          error: undefined,
          status: 'ready',
          progress: 1,
        })
      }
    } catch (error) {
      if (!controller.signal.aborted) {
        const reason = error instanceof TempFileError ? error.status : 'FAILED'
        patchUpload(localId, {
          receiptId: undefined,
          route: undefined,
          error: reason,
          status: 'failed',
        })
      }
    }
  }, [patchUpload, tempUpload])

  const retryUpload = useCallback((localId: string) => {
    const record = uploadsRef.current.find((upload) => upload.localId === localId)
    const source = filesRef.current.get(localId)
    if (!record || record.status !== 'failed' || !source) {
      return
    }
    abortControllersRef.current.get(localId)?.abort()
    abortControllersRef.current.set(localId, new AbortController())
    return runTemp(localId, source, true)
  }, [runTemp])

  const releaseUpload = useCallback(
    (localId: string) => {
      const controller = abortControllersRef.current.get(localId)
      if (controller) {
        controller.abort()
        abortControllersRef.current.delete(localId)
      }
      filesRef.current.delete(localId)
      revokePreviewUrl(localId, previewUrlsRef.current)
      if (!uploadsRef.current.some((upload) => upload.localId === localId)) {
        return
      }
      updateUploads((current) => current.filter((upload) => upload.localId !== localId))
    },
    [updateUploads],
  )

  /** 添加文件；校验失败或缺少执行环境时触发 onError 且不产生条目。 */
  const addFiles = useCallback(
    (files: File[]): AttachmentUpload[] => {
      const fresh: AttachmentUpload[] = []
      for (const file of files) {
        const validationError = !tempUpload
          ? t('ai.runtime.composer.uploadPlacementUnavailable')
          : file.size > 2 ** 31 ? t('ai.runtime.composer.uploadQuotaExceeded') : null
        if (validationError) {
          onErrorRef.current?.({
            filename: file.name,
            reason: validationError,
          })
          continue
        }
        const localId = createPartId()
        const previewUrl = createPreviewUrl(file)
        if (previewUrl) {
          previewUrlsRef.current.set(localId, previewUrl)
        }
        const record: AttachmentUpload = {
          localId,
          filename: file.name,
          mediaType: file.type,
          sizeBytes: file.size,
          status: 'uploading',
          progress: 0,
          previewUrl,
          detached: false,
        }
        fresh.push(record)
        filesRef.current.set(localId, file)
        abortControllersRef.current.set(localId, new AbortController())
      }
      if (fresh.length > 0) {
        updateUploads((current) => [...current, ...fresh])
      }
      for (const record of fresh) {
        const file = filesRef.current.get(record.localId)
        if (file) {
          void runTemp(record.localId, file, false)
        }
      }
      return fresh
    },
    [runTemp, t, tempUpload, updateUploads],
  )

  /** 挂起/恢复条目的 detached 标记（发送结果未定时隐藏，恢复时重新显示）。 */
  const markDetached = useCallback(
    (localIds: ReadonlySet<string>, detached: boolean) => {
      if (localIds.size === 0) {
        return
      }
      updateUploads((current) =>
        current.map((upload) => (localIds.has(upload.localId) ? { ...upload, detached } : upload)),
      )
    },
    [updateUploads],
  )

  return {
    uploads,
    addFiles,
    releaseUpload,
    retryUpload,
    markDetached,
  }
}
