import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { isCanonicalUuid } from '@/shared/lib/uuid'
import type { ComposerPart, ImageInputTier } from '@/features/thread/composer/composer-parts'
import { isRecord, nonBlank } from '@/shared/lib/value'

export function isImageTier(value: unknown): value is ImageInputTier {
  return value === '720P' || value === '1080P' || value === 'ORIGINAL'
}

export function isComposerPart(value: unknown): value is ComposerPart {
  if (!isRecord(value) || !nonBlank(value.partId)) return false
  if (value.type === 'text') return typeof value.text === 'string'
  if (value.type === 'attachment') {
    return nonBlank(value.localId)
      && typeof value.filename === 'string'
      && (value.tempReceiptId === undefined || isCanonicalPositiveSigned64(value.tempReceiptId))
  }
  if (value.imageTier !== undefined && !isImageTier(value.imageTier)) return false
  return value.type === 'resource' && isCanonicalUuid(value.fileToken) && nonBlank(value.name)
    && (value.preview === undefined || typeof value.preview === 'string')
}
