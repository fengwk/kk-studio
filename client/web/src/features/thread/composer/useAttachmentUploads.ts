import { useCallback, useContext, useLayoutEffect } from 'react'
import { AttachmentDraftContext } from '@/features/thread/composer/attachment-draft-context'
import {
  createPreviewUrl,
  type AttachmentUpload,
  type AttachmentUploadError,
} from '@/features/thread/composer/attachment-uploads'
import {
  createPartId,
  type ComposerPart,
  type ImageInputTier,
} from '@/features/thread/composer/composer-parts'
import type { TempAttachmentUpload } from '@/platform/app-events/temp-attachments'
import { TempFileError } from '@/platform/mux/tempFile'
import { useUploadPipeline } from '@/features/thread/composer/useUploadPipeline'
import { useUploadRegistry } from '@/features/thread/composer/useUploadRegistry'
import type { StorageService } from '@/shared/api/storage-service'
import { useI18n } from '@/shared/i18n'
import { createWorkerHasher, validateUploadFile, type HashFile } from '@/shared/lib/upload-file'

export type {
  AttachmentUpload,
  AttachmentUploadError,
} from '@/features/thread/composer/attachment-uploads'
export {
  canSubmitParts,
  isAmbiguousUploadOutcome,
  partForUpload,
  removePartsForUpload,
  uploadOccurrence,
} from '@/features/thread/composer/attachment-uploads'

const defaultHashFile: HashFile = createWorkerHasher()

/**
 * Composer 的附件上传注册表：把条目状态（{@link useUploadRegistry}）与上传管线
 * （{@link useUploadPipeline}）编排成本组件需要的少量动作。
 */
export function useAttachmentUploads(options?: {
  storageService?: StorageService
  hashFile?: HashFile
  onError?: (error: AttachmentUploadError) => void
  scope?: string
  parts?: ComposerPart[]
  modelName?: string
  tempUpload?: TempAttachmentUpload | null
}) {
  const { t } = useI18n()
  const tempUpload = options?.tempUpload
  // Shared storage is explicit opt-in; a missing session placement never enables it.
  const service = tempUpload === undefined ? options?.storageService : undefined
  const hashFile = options?.hashFile ?? defaultHashFile
  const registry = useUploadRegistry({
    service,
    scope: options?.scope,
    parts: options?.parts,
    onError: options?.onError,
  })
  const reportDraft = useContext(AttachmentDraftContext)
  const { runPipeline, retryComplete, loadImageInputSettings } = useUploadPipeline({
    registry, service, hashFile, keepRetryableFailures: reportDraft != null, modelName: options?.modelName,
  })
  const {
    uploads,
    uploadsRef,
    filesRef,
    previewUrlsRef,
    activeRef,
    abortControllersRef,
    patchUpload,
    releaseUpload,
    updateUploads,
  } = registry

  const runTemp = useCallback(async (record: AttachmentUpload, file: File, retry: boolean) => {
    if (!tempUpload) return
    const { localId } = record
    const controller = abortControllersRef.current.get(localId)
    if (!controller) return
    patchUpload(localId, { status: 'uploading', progress: 0, temp: {} })
    try {
      const result = await tempUpload(localId, file, progress => {
        if (!controller.signal.aborted) patchUpload(localId, { progress })
      }, controller.signal, retry, route => {
        if (!controller.signal.aborted) patchUpload(localId, { temp: { route } })
      })
      if (!controller.signal.aborted) patchUpload(localId, { temp: result, status: 'ready', progress: 1 })
    } catch (error) {
      if (!controller.signal.aborted) {
        const reason = error instanceof TempFileError ? error.status : 'FAILED'
        patchUpload(localId, { temp: { error: reason }, status: 'failed' })
      }
    }
  }, [abortControllersRef, patchUpload, tempUpload])

  const retryUpload = useCallback((localId: string) => {
    const record = uploadsRef.current.find(upload => upload.localId === localId)
    if (record?.temp) {
      const source = filesRef.current.get(localId)
      if (source) return runTemp(record, source, true)
    } else {
      return retryComplete(localId)
    }
  }, [filesRef, retryComplete, runTemp, uploadsRef])

  const hasAttachments = uploads.some((upload) => !upload.detached)
  useLayoutEffect(() => {
    if (!hasAttachments || !reportDraft) return
    reportDraft(true)
    return () => reportDraft(false)
  }, [reportDraft, hasAttachments])

  /**
   * 添加文件；返回创建的有效注册表条目（校验失败文件直接触发 onError，不产生条目）。
   * 每个文件创建专用的 AbortController 贯穿散列与直传。
   */
  const addFiles = useCallback(
    (files: File[]): AttachmentUpload[] => {
      const created: AttachmentUpload[] = []
      const fresh: AttachmentUpload[] = []
      for (const file of files) {
        const localId = createPartId()
        const validationError = tempUpload
          ? (file.size > 2 ** 31 ? 'QUOTA_EXCEEDED' : null)
          : service ? validateUploadFile(file) : t('ai.runtime.composer.uploadPlacementUnavailable')
        if (validationError) {
          registry.onErrorRef.current?.({
            filename: file.name,
            reason: validationError,
            localId,
          })
          continue
        }
        const previewUrl = createPreviewUrl(file)
        if (previewUrl) {
          previewUrlsRef.current.set(localId, previewUrl)
        }
        const record: AttachmentUpload = {
          localId,
          uploadId: null,
          filename: file.name,
          mediaType: file.type,
          sizeBytes: file.size,
          sha256: null,
          status: 'uploading',
          progress: 0,
          previewUrl,
          detached: false,
          ...(tempUpload ? { temp: {} } : {}),
        }
        created.push(record)
        fresh.push(record)
        filesRef.current.set(localId, file)
        activeRef.current.add(localId)
        abortControllersRef.current.set(localId, new AbortController())
      }
      if (fresh.length > 0) {
        updateUploads((current) => [...current, ...fresh])
      }
      for (const record of fresh) {
        const file = filesRef.current.get(record.localId)
        if (file) {
          if (record.temp) void runTemp(record, file, false)
          else void runPipeline(record, file)
        }
      }
      return created
    },
    [
      abortControllersRef,
      activeRef,
      filesRef,
      previewUrlsRef,
      registry.onErrorRef,
      runPipeline,
      runTemp,
      service,
      t,
      tempUpload,
      updateUploads,
    ],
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

  /** 更新服务端采用的图片档位，不重新上传图片字节。 */
  const updateImageTier = useCallback(
    (localId: string, imageTier: ImageInputTier) => {
      const record = uploadsRef.current.find((upload) => upload.localId === localId)
      if (!record || record.imageTier === imageTier) {
        return
      }
      patchUpload(localId, { imageTier })
    },
    [patchUpload, uploadsRef],
  )

  return {
    uploads,
    addFiles,
    releaseUpload,
    retryComplete: retryUpload,
    markDetached,
    updateImageTier,
    loadImageInputSettings,
  }
}
