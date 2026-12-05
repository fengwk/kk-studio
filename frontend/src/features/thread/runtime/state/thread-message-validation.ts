import type { ComposerPart, ImageInputTier } from '@/features/thread/composer/composer-parts'
import type { BranchDraft } from '@/features/thread/thread-settings'
import { hasExactKeys, isRecord, nonBlank } from '@/shared/lib/value'

export function isImageTier(value: unknown): value is ImageInputTier {
  return value === '720P' || value === '1080P' || value === 'ORIGINAL'
}

function isEnvironmentName(value: unknown): value is string | null {
  return value === null || (typeof value === 'string' && value.length > 0 && value.length <= 64
    && value === value.trim() && !value.includes('/'))
}

function isExecutionSelection(value: unknown) {
  return isRecord(value) && hasExactKeys(value, ['driver', 'settings'])
    && nonBlank(value.driver) && isRecord(value.settings)
}

export function isBranchDraft(value: unknown): value is BranchDraft {
  return isRecord(value) && hasExactKeys(value, ['agentName', 'execution', 'environmentName', 'yoloEnabled'])
    && nonBlank(value.agentName) && isExecutionSelection(value.execution)
    && isEnvironmentName(value.environmentName) && typeof value.yoloEnabled === 'boolean'
}

export function isComposerPart(value: unknown): value is ComposerPart {
  if (!isRecord(value) || !nonBlank(value.partId)) return false
  if (value.type === 'text') return typeof value.text === 'string'
  if (value.imageTier !== undefined && !isImageTier(value.imageTier)) return false
  if (value.type === 'attachment') return nonBlank(value.uploadId) && typeof value.filename === 'string'
  return value.type === 'resource' && nonBlank(value.blobId) && nonBlank(value.name)
    && (value.preview === undefined || typeof value.preview === 'string')
}
