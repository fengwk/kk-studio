import { ApiError, apiErrorDetail } from '@/shared/api/client'
import type { TranslationKey } from '@/shared/i18n'
import { translate } from '@/shared/i18n'
import { toUserFacingErrorMessage } from '@/shared/lib/user-facing-error'

const REASON_KEYS: Readonly<Record<string, TranslationKey>> = {
  SKILL_PACKAGE_IN_USE: 'skills.error.inUse',
  SKILL_REPOSITORY_INVALID: 'skills.error.repositoryInvalid',
  SKILL_BRANCH_INVALID: 'skills.error.branchInvalid',
  SKILL_BRANCH_NOT_FOUND: 'skills.error.branchNotFound',
  SKILL_TOKEN_INVALID: 'skills.error.tokenInvalid',
  SKILL_SOURCE_UNAVAILABLE: 'skills.error.unavailable',
  SKILL_SOURCE_BUSY: 'skills.error.busy',
  SKILL_SOURCE_TIMEOUT: 'skills.error.timeout',
  SKILL_REPOSITORY_CHANGED: 'skills.error.changed',
  VERSION_CONFLICT: 'skills.error.version',
  DUPLICATE: 'skills.error.duplicate',
}

/** 原因码优先；没有原因码的版本冲突与重名只携带错误码。 */
function skillErrorKey(error: unknown): string {
  return error instanceof ApiError ? (error.reason ?? error.code ?? '').toUpperCase() : ''
}

export function skillErrorMessage(error: unknown, fallbackKey: TranslationKey): string {
  const key = REASON_KEYS[skillErrorKey(error)]
  return key ? translate(key) : apiErrorDetail(error) ?? toUserFacingErrorMessage(error, fallbackKey)
}

/** 预览所依据的提交或仓库版本已经过期。 */
export function isStalePreviewError(error: unknown): boolean {
  return ['SKILL_REPOSITORY_CHANGED', 'VERSION_CONFLICT'].includes(skillErrorKey(error))
}
