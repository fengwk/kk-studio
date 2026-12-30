import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { scopedStorageKey } from '@/shared/deployment-scope'
import { hasExactKeys, isRecord, nonBlank } from '@/shared/lib/value'

const STORAGE_PREFIX = 'kk-studio.pending-stop:'

/**
 * 一次含混 Stop 的精确重试身份。相同 Thread/basis 下复用原 body；权威 basis 移动后清理。
 */
export interface PendingStopOperation {
  stopRequestId: string
  expectedVersion: string
  requestHeadEntryId: string
  basisVersion: string
  controlId: string
}

export function pendingStopStorageKey(userId: string, threadId: string): string {
  return scopedStorageKey(`${STORAGE_PREFIX}${JSON.stringify([userId, threadId])}`)
}

export function storePendingStop(
  userId: string,
  threadId: string,
  operation: PendingStopOperation,
  storage?: Storage,
): void {
  if (!nonBlank(userId) || !threadId || !validOperation(operation)) {
    return
  }
  try {
    storage ??= localStorage
    storage.setItem(pendingStopStorageKey(userId, threadId), JSON.stringify(operation))
  } catch {
    if (storage) clearPendingStop(userId, threadId, storage)
  }
}

export function loadPendingStop(
  userId: string,
  threadId: string,
  storage?: Storage,
): PendingStopOperation | null {
  if (!nonBlank(userId) || !threadId) {
    return null
  }
  const key = pendingStopStorageKey(userId, threadId)
  try {
    storage ??= localStorage
    const raw = storage.getItem(key)
    if (raw == null) {
      return null
    }
    const parsed: unknown = JSON.parse(raw)
    if (!validOperation(parsed)) {
      storage.removeItem(key)
      return null
    }
    return { ...parsed }
  } catch {
    if (storage) clearPendingStop(userId, threadId, storage)
    return null
  }
}

export function clearPendingStop(
  userId: string,
  threadId: string,
  storage?: Storage,
): void {
  if (!nonBlank(userId) || !threadId) {
    return
  }
  try {
    storage ??= localStorage
    storage.removeItem(pendingStopStorageKey(userId, threadId))
  } catch {
    // localStorage 清理是 best-effort。
  }
}

function validOperation(value: unknown): value is PendingStopOperation {
  if (!isRecord(value) || !hasExactKeys(value, ['stopRequestId', 'expectedVersion', 'requestHeadEntryId', 'basisVersion', 'controlId'])) {
    return false
  }
  return (
    nonBlank(value.stopRequestId)
    && nonBlank(value.expectedVersion)
    && isCanonicalPositiveSigned64(value.requestHeadEntryId)
    && nonBlank(value.basisVersion)
    && isCanonicalPositiveSigned64(value.controlId)
  )
}
