import {
  createAttachmentPart,
  removePartsByUpload,
  type ComposerPart,
} from '@/features/thread/composer/composer-parts'
import { mediaKindOf } from '@/shared/lib/upload-file'
import type { TempFileRoute } from '@/platform/mux/tempFile'

type AttachmentUploadStatus = 'uploading' | 'ready' | 'failed'

export interface AttachmentUploadError {
  filename: string
  reason: string
  localId: string
}

/** 单个临时附件上传条目；localId 是客户端稳定 id，上传完成后写入执行环境返回的 receiptId。 */
export interface AttachmentUpload {
  localId: string
  receiptId?: string
  error?: string
  route?: TempFileRoute
  filename: string
  mediaType: string
  sizeBytes: number
  status: AttachmentUploadStatus
  progress: number
  /** 本地图片/视频预览 URL；只在 Composer 生命周期内存在。 */
  previewUrl: string | null
  /** 提交后等待发送结果期间隐藏（发送失败恢复时重新挂载）。 */
  detached: boolean
}

/** 记录在 parts 中的出现次数。 */
export function uploadOccurrence(upload: AttachmentUpload, parts: ComposerPart[]): number {
  return parts.reduce(
    (count, part) => (part.type === 'attachment' && part.localId === upload.localId ? count + 1 : count),
    0,
  )
}

/** 创建引用该上传的 attachment part。 */
export function partForUpload(upload: AttachmentUpload): ComposerPart {
  return createAttachmentPart(upload.localId, upload.filename)
}

/** 移除引用指定上传的全部 attachment parts（上传注册表 X）。 */
export function removePartsForUpload(
  upload: AttachmentUpload,
  parts: ComposerPart[],
): ComposerPart[] {
  return removePartsByUpload(parts, new Set([upload.localId]))
}

/** 该消息是否可发送：有内容，且所有 attachment parts 对应的上传均已就绪并拿到回执。 */
export function canSubmitParts(parts: ComposerPart[], uploads: AttachmentUpload[]): boolean {
  const hasContent = parts.some((part) => part.type !== 'text' || part.text.trim() !== '')
  if (!hasContent) {
    return false
  }
  for (const part of parts) {
    if (part.type !== 'attachment') {
      continue
    }
    const record = uploads.find((upload) => upload.localId === part.localId)
    if (record?.status !== 'ready' || !record.receiptId) {
      return false
    }
  }
  return true
}

/** 本地可显示/可播放的临时 URL；浏览器不支持 Blob URL 或创建失败时返回 null。 */
export function createPreviewUrl(file: File): string | null {
  const kind = mediaKindOf(file.type)
  if (
    (kind !== 'image' && kind !== 'video')
    || typeof URL === 'undefined'
    || typeof URL.createObjectURL !== 'function'
  ) {
    return null
  }
  try {
    return URL.createObjectURL(file)
  } catch {
    return null
  }
}

export function revokePreviewUrl(localId: string, urls: Map<string, string>): void {
  const url = urls.get(localId)
  if (!url) {
    return
  }
  urls.delete(localId)
  if (typeof URL !== 'undefined' && typeof URL.revokeObjectURL === 'function') {
    try {
      URL.revokeObjectURL(url)
    } catch {
      // 预览释放失败不影响上传条目清理。
    }
  }
}
