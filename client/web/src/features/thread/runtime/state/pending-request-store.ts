import type { HarnessThreadTurnRequest } from '@/shared/api/harness-service'
import type { CommandBatchPlan } from '@/features/thread/thread-commands-plan'
import type { ComposerPart } from '@/features/thread/composer/composer-parts'
import { hasExactKeys, isRecord, nonBlank } from '@/shared/lib/value'
import { isComposerPart } from './thread-message-validation'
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

function isThreadTurnRequest(value: unknown): value is HarnessThreadTurnRequest {
  if (!isRecord(value) || !Array.isArray(value.contents) || value.contents.length === 0) return false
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

async function transact(userId: string, threadId: string, operation: Operation) {
  if (!nonBlank(threadId)) throw new Error('threadId is required')
  if (!globalThis.indexedDB) throw new Error('IndexedDB is not available')
  const db = await openThreadDatabase(globalThis.indexedDB, userId)
  return new Promise<StoredWrite | null>((resolve, reject) => {
    const tx = db.transaction(PENDING_STORE, operation.type === 'load' ? 'readonly' : 'readwrite')
    const store = tx.objectStore(PENDING_STORE)
    let result: StoredWrite | null = null
    tx.oncomplete = () => resolve(result)
    tx.onerror = tx.onabort = () => reject(tx.error ?? new Error('Pending transaction failed'))
    const read = store.get(threadId)
    read.onsuccess = () => {
      const current: unknown = read.result
      try {
        if (current !== undefined && (!isStoredWrite(current) || current.threadId !== threadId)) {
          throw new Error('Invalid stored pending message')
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
            removal.onerror = () => reject(removal.error)
            return
          }
          result = { ...current, attempt: current.attempt + 1 }
        }
        if (!isStoredWrite(result) || result.threadId !== threadId) throw new Error('Invalid pending message')
        const write = store.put(result)
        write.onerror = () => reject(write.error)
      } catch (error) {
        reject(error)
      }
    }
  })
}

export async function loadBoundPendingMessage(userId: string, threadId: string): Promise<BoundPendingMessage | null> {
  const stored = await transact(userId, threadId, { type: 'load' })
  if (!stored) return null
  const { turnRequest, idempotencyKey, localDraft } = stored
  return { threadId, turnRequest, idempotencyKey, localDraft, unknownOutcome: true }
}

export async function saveBoundPendingMessage(userId: string, threadId: string, pending: PendingWrite) {
  return (await transact(userId, threadId, { type: 'claim', pending }))?.attempt
}

export async function retryBoundPendingMessage(userId: string, threadId: string, key: string) {
  return (await transact(userId, threadId, { type: 'retry', key }))?.attempt
}

export async function clearBoundPendingMessage(userId: string, threadId: string, key: string, attempt?: number) {
  return (await transact(userId, threadId, { type: 'clear', key, attempt })) != null
}
