import type { ComposerPart, ImageInputTier } from '@/features/thread/composer/composer-parts'
import type { BranchDraft } from '@/features/thread/thread-settings'
import { hasExactKeys, isNullableText, isRecord, nonBlank } from '@/shared/lib/value'

export function isImageTier(value: unknown): value is ImageInputTier {
  return value === '720P' || value === '1080P' || value === 'ORIGINAL'
}

function isBuiltinSettings(value: unknown): boolean {
  if (!isRecord(value)) return false
  const keys = Object.keys(value)
  return keys.every((key) => key === 'modelId' || key === 'variant')
    && nonBlank(value.modelId)
    && (value.variant === undefined || isNullableText(value.variant))
}

function isLocalSettings(value: unknown): boolean {
  if (!isRecord(value)) return false
  const keys = Object.keys(value)
  return keys.every((key) => key === 'model' || key === 'effort')
    && (value.model === undefined || isNullableText(value.model))
    && (value.effort === undefined || isNullableText(value.effort))
}

function isExecutionSelection(value: unknown): boolean {
  if (!isRecord(value) || !hasExactKeys(value, ['driver', 'settings', 'modelName'])) {
    return false
  }
  if (!nonBlank(value.driver) || !isRecord(value.settings) || !isNullableText(value.modelName)) {
    return false
  }
  if (value.driver === 'builtin') return isBuiltinSettings(value.settings)
  if (value.driver === 'local') return isLocalSettings(value.settings)
  return true
}

export function isBranchDraft(value: unknown): value is BranchDraft {
  return isRecord(value) && hasExactKeys(value, ['agentId', 'execution', 'yoloEnabled'])
    && nonBlank(value.agentId)
    && (value.execution === null || isExecutionSelection(value.execution))
    && typeof value.yoloEnabled === 'boolean'
}

export function isComposerPart(value: unknown): value is ComposerPart {
  if (!isRecord(value) || !nonBlank(value.partId)) return false
  if (value.type === 'text') return typeof value.text === 'string'
  if (value.type === 'attachment') {
    return nonBlank(value.localId)
      && typeof value.filename === 'string'
      && (value.tempReceiptId === undefined || nonBlank(value.tempReceiptId))
  }
  if (value.imageTier !== undefined && !isImageTier(value.imageTier)) return false
  return value.type === 'resource' && nonBlank(value.blobId) && nonBlank(value.name)
    && (value.preview === undefined || typeof value.preview === 'string')
}
