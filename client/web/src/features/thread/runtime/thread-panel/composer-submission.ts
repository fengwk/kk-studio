import type { ComposerPart } from '@/features/thread/composer/composer-parts'
import type { AttachmentUpload } from '@/features/thread/composer'

/** 统计草稿中携带图片档位的持久资源数量；临时附件不计入模型直传图片预算。 */
export function countKnownImages(parts: ComposerPart[]): number {
  return parts.filter((part) => part.type === 'resource' && part.imageTier != null).length
}

/**
 * 提交 payload：把 attachment parts 的本地 localId 关联到执行环境返回的 tempReceiptId。
 *
 * 草稿始终只引用客户端 localId；序列化前统一补齐回执，避免上传完成时异步改写草稿与编辑竞态。
 */
export function resolveSubmissionPayload(
  parts: ComposerPart[],
  uploads: AttachmentUpload[],
): ComposerPart[] {
  return parts.map((part) => {
    if (part.type !== 'attachment') {
      return part
    }
    const record = uploads.find((upload) => upload.localId === part.localId)
    return record?.receiptId ? { ...part, tempReceiptId: record.receiptId } : part
  })
}
