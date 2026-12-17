import { ApiError } from '@/shared/api/client'
import { createUuid } from '@/shared/lib/uuid'

export function isVersionConflict(error: unknown): boolean {
  return error instanceof ApiError && error.status === 409 && error.code === 'version_conflict'
}

function isChatSpaceTargetMissing(error: ApiError): boolean {
  return error.status === 404 && error.reason === 'RESOURCE_NOT_FOUND'
}

// Only application responses known to reject these operations release their original request.
export function isCreateRejected(failure: unknown): boolean {
  const error = failure instanceof Error && !(failure instanceof ApiError) ? failure.cause : failure
  return error instanceof ApiError && (isVersionConflict(error) || isChatSpaceTargetMissing(error)
    || (error.status === 400 && error.code === 'validation' && Boolean(error.reason || error.detail))
    || (error.status === 409 && (error.reason === 'FOLDER_NAME_EXISTS' || error.reason === 'IDEMPOTENCY_KEY_REUSED')))
}

export function isManualRunRejected(error: unknown): boolean {
  return error instanceof ApiError && (isChatSpaceTargetMissing(error)
    || (error.status === 400 && error.reason === 'INVALID_ARGUMENT'))
}

export function freezeTreeCreation<Folder extends string | null | undefined>(name: string, folderId: Folder, expectedTreeVersion: string) {
  return { name, folderId, expectedTreeVersion, key: createUuid() } as const
}

export type TreeCreation<Folder extends string | null | undefined> = ReturnType<typeof freezeTreeCreation<Folder>>
