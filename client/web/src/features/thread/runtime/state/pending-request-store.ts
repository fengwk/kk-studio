import type { HarnessThreadTurnRequest } from '@/shared/api/harness-service'
import type { CommandBatchPlan } from '@/features/thread/thread-commands-plan'
import type { ComposerPart } from '@/features/thread/composer/composer-parts'
import { hasExactKeys, hasOnlyFields, isRecord, nonBlank } from '@/shared/lib/value'
import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { isCanonicalUuid } from '@/shared/lib/uuid'
import { isComposerPart, isImageTier } from './thread-message-validation'
import { openThreadDatabase, PENDING_STORE } from './thread-database'

interface PendingWrite extends CommandBatchPlan {
  localDraft: ComposerPart[]
}

/** 只有发起请求的面板知道它还在发送中；刷新或重绑后统一按结果未知恢复。 */
export interface BoundPendingMessage extends PendingWrite {
  unknownOutcome: boolean
}

// 同一请求重试不换幂等键。发送次数只在本地使用，防止旧面板清掉新一次尝试。
interface StoredWrite extends PendingWrite {
  attempt: number
}

function isStoredWrite(value: unknown): value is StoredWrite {
  return isRecord(value)
    && hasExactKeys(value, ['threadId', 'turnRequest', 'idempotencyKey', 'localDraft', 'attempt'])
    && nonBlank(value.threadId)
    && typeof value.attempt === 'number' && Number.isSafeInteger(value.attempt) && value.attempt > 0
    && isThreadTurnRequest(value.turnRequest)
    && nonBlank(value.idempotencyKey)
    && Array.isArray(value.localDraft)
    && value.localDraft.every(isComposerPart)
}

function isMessageContent(value: unknown): boolean {
  if (!isRecord(value)) return false
  switch (value.type) {
    case 'TEXT':
      return hasExactKeys(value, ['type', 'text']) && typeof value.text === 'string'
    case 'TEMP_ATTACHMENT':
      return hasExactKeys(value, ['type', 'receiptId']) && isCanonicalPositiveSigned64(value.receiptId)
    case 'ATTACHMENT':
      return hasOnlyFields(value, ['type', 'uploadId', 'imageTier']) && isCanonicalPositiveSigned64(value.uploadId)
        && (value.imageTier == null || isImageTier(value.imageTier))
    case 'RESOURCE':
      return hasOnlyFields(value, ['type', 'fileToken', 'name', 'preview', 'imageTier'])
        && isCanonicalUuid(value.fileToken) && nonBlank(value.name)
        && (value.preview == null || typeof value.preview === 'string')
        && (value.imageTier == null || isImageTier(value.imageTier))
    default:
      return false
  }
}

function isThreadTurnRequest(value: unknown): value is HarnessThreadTurnRequest {
  if (!isRecord(value) || !Array.isArray(value.contents) || value.contents.length === 0) return false
  for (const content of value.contents) {
    if (!isMessageContent(content)) return false
  }
  if (Object.hasOwn(value, 'controlId')) {
    return hasExactKeys(value, ['controlId', 'contents']) && nonBlank(value.controlId)
  }
  return (hasExactKeys(value, ['expectedHeadEntryId', 'agentId', 'contents'])
    || (hasExactKeys(value, ['expectedHeadEntryId', 'agentId', 'modelOverride', 'contents'])
      && isModelOverride(value.modelOverride)))
    && nonBlank(value.expectedHeadEntryId) && nonBlank(value.agentId)
}

function isModelOverride(value: unknown): boolean {
  if (!isRecord(value)) return false
  if (value.type === 'BUILTIN') {
    return nonBlank(value.modelId) && (hasExactKeys(value, ['type', 'modelId'])
      || (hasExactKeys(value, ['type', 'modelId', 'variant']) && nonBlank(value.variant)))
  }
  if (value.type === 'LOCAL') {
    return (hasExactKeys(value, ['type', 'model']) && nonBlank(value.model))
      || (hasExactKeys(value, ['type', 'effort']) && nonBlank(value.effort))
      || (hasExactKeys(value, ['type', 'model', 'effort']) && nonBlank(value.model) && nonBlank(value.effort))
  }
  return false
}

type Operation =
  | { type: 'load' }
  | { type: 'claim'; pending: PendingWrite }
  | { type: 'retry'; key: string }
  | { type: 'clear'; key: string; attempt?: number }

interface PendingTransactionOutcome {
  stored: StoredWrite | null
  discardedInvalid: boolean
}

async function transact(userId: string, threadId: string, operation: Operation): Promise<PendingTransactionOutcome> {
  if (!nonBlank(threadId)) throw new Error('threadId is required')
  if (!globalThis.indexedDB) throw new Error('IndexedDB is not available')
  const db = await openThreadDatabase(globalThis.indexedDB, userId)
  return new Promise<PendingTransactionOutcome>((resolve, reject) => {
    // load 也可能需要清理不兼容记录；读与删必须在同一个 readwrite 事务中与其他写事务串行。
    const tx = db.transaction(PENDING_STORE, 'readwrite')
    const store = tx.objectStore(PENDING_STORE)
    let result: StoredWrite | null = null
    let discardedInvalid = false
    let failed = false
    const fail = (error: unknown) => {
      if (failed) return
      failed = true
      try {
        tx.abort()
      } catch {
        // 事务已结束或已中止。
      }
      reject(error instanceof Error ? error : new Error('Pending transaction failed'))
    }
    tx.oncomplete = () => {
      if (!failed) resolve({ stored: result, discardedInvalid })
    }
    tx.onerror = tx.onabort = () => {
      if (!failed) reject(tx.error ?? new Error('Pending transaction failed'))
    }
    const read = store.get(threadId)
    read.onerror = () => fail(read.error ?? new Error('Failed to read pending message'))
    read.onsuccess = () => {
      if (failed) return
      try {
        const current: unknown = read.result
        if (current !== undefined && (!isStoredWrite(current) || current.threadId !== threadId)) {
          // 只删本次事务读到的这条 key；本事务提交后才轮到其他标签页的写事务，绝不按旧快照误删新值。
          discardedInvalid = true
          result = null
          const removal = store.delete(threadId)
          removal.onerror = () => fail(removal.error ?? new Error('Failed to discard incompatible pending message'))
          return
        }
        if (operation.type === 'load') {
          result = current ?? null
          return
        }
        if (operation.type === 'claim') {
          if (current) return
          const { threadId: target, turnRequest, idempotencyKey, localDraft } = operation.pending
          result = { threadId: target, turnRequest, idempotencyKey, localDraft, attempt: 1 }
        } else {
          if (!current || current.idempotencyKey !== operation.key) return
          if (operation.type === 'clear') {
            if (operation.attempt !== undefined && operation.attempt !== current.attempt) return
            result = current
            const removal = store.delete(threadId)
            removal.onerror = () => fail(removal.error ?? new Error('Pending transaction failed'))
            return
          }
          result = { ...current, attempt: current.attempt + 1 }
        }
        if (!isStoredWrite(result) || result.threadId !== threadId) throw new Error('Invalid pending message')
        const write = store.put(result)
        write.onerror = () => fail(write.error ?? new Error('Pending transaction failed'))
      } catch (error) {
        fail(error)
      }
    }
  })
}

export interface LoadBoundPendingResult {
  pending: BoundPendingMessage | null
  discardedInvalid: boolean
}

export interface PendingAttemptResult {
  attempt: number | undefined
  discardedInvalid: boolean
}

export interface ClearBoundPendingResult {
  removed: boolean
  discardedInvalid: boolean
}

const inFlightLoads = new WeakMap<IDBFactory, Map<string, Promise<LoadBoundPendingResult>>>()

async function loadBoundPendingMessageOnce(userId: string, threadId: string): Promise<LoadBoundPendingResult> {
  const { stored, discardedInvalid } = await transact(userId, threadId, { type: 'load' })
  if (!stored) return { pending: null, discardedInvalid }
  const { turnRequest, idempotencyKey, localDraft } = stored
  return { pending: { threadId, turnRequest, idempotencyKey, localDraft, unknownOutcome: true }, discardedInvalid }
}

/**
 * 并发读取同一 (userId, threadId) 时共享同一次加载与原子清理结果，保证后挂载的活跃 effect 也能拿到 discardedInvalid。
 * Promise 落定即移出表，后续调用仍重新读取权威存储。
 */
export function loadBoundPendingMessage(userId: string, threadId: string): Promise<LoadBoundPendingResult> {
  const factory = globalThis.indexedDB
  if (!factory || !threadId) return loadBoundPendingMessageOnce(userId, threadId)
  let byThread = inFlightLoads.get(factory)
  if (!byThread) {
    byThread = new Map()
    inFlightLoads.set(factory, byThread)
  }
  const key = JSON.stringify([userId, threadId])
  const existing = byThread.get(key)
  if (existing) return existing
  const load = loadBoundPendingMessageOnce(userId, threadId)
  byThread.set(key, load)
  const release = () => {
    if (byThread.get(key) === load) byThread.delete(key)
  }
  void load.then(release, release)
  return load
}

export async function saveBoundPendingMessage(
  userId: string,
  threadId: string,
  pending: PendingWrite,
): Promise<PendingAttemptResult> {
  const outcome = await transact(userId, threadId, { type: 'claim', pending })
  return { attempt: outcome.stored?.attempt, discardedInvalid: outcome.discardedInvalid }
}

export async function retryBoundPendingMessage(
  userId: string,
  threadId: string,
  key: string,
): Promise<PendingAttemptResult> {
  const outcome = await transact(userId, threadId, { type: 'retry', key })
  return { attempt: outcome.stored?.attempt, discardedInvalid: outcome.discardedInvalid }
}

export async function clearBoundPendingMessage(
  userId: string,
  threadId: string,
  key: string,
  attempt?: number,
): Promise<ClearBoundPendingResult> {
  const outcome = await transact(userId, threadId, { type: 'clear', key, attempt })
  return { removed: outcome.stored != null, discardedInvalid: outcome.discardedInvalid }
}
