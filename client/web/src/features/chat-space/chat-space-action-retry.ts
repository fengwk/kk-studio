import { ApiError, isDefiniteWriteFailure, PageAccountAbortError } from '@/shared/api/client'

export function isVersionConflict(error: unknown): boolean {
  return error instanceof ApiError && error.status === 409 && error.code === 'version_conflict'
}

export function isChatSpaceWriteRejected(failure: unknown, retrying: boolean): boolean {
  // The tree creation caller can wrap the wire error with localized display text.
  const error = failure instanceof Error && !(failure instanceof ApiError) && !(failure instanceof PageAccountAbortError)
    ? failure.cause : failure
  return isDefiniteWriteFailure(error, retrying)
}

export function freezeTreeCreation(name: string, folderId: string | null, expectedTreeVersion: string) {
  return { name, folderId, expectedTreeVersion } as const
}

export type TreeCreation = ReturnType<typeof freezeTreeCreation>
