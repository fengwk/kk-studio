import {
  hasMessageContent,
  partsKey,
  type ComposerPart,
} from '@/features/thread/composer/composer-parts'
import { prependCancelledMessages } from '@/features/thread/runtime/state/cancelled-message-parts'
import type { HarnessStoppedThreadReceiptDTO } from '@/shared/api/generated/contracts'
import { openSharedDatabase } from '@/shared/lib/indexed-db'
import { isRecord } from '@/shared/lib/value'

/**
 * 绑定 Thread 的本地草稿事实源。
 *
 * 它是每个 Thread 的唯一权威记录：composer 可编辑 parts，以及已合并的 Stop 回执身份。
 * 两者必须在同一个 IndexedDB 事务里更新，才能保证
 *
 * - 同一 Stop 回执从 Stop 响应或 snapshot 重复到达时不会重复回填；
 * - 刷新、多标签或响应丢失后重放时，草稿与「已合并回执」不会各写一半。
 *
 * 读改写都在单 store 的单次 readwrite 事务内完成，因此天然对并发标签页串行化。
 * 平台原生能力足够，不引入任何依赖。
 */
export interface ThreadDraftRecord {
  threadId: string
  /** composer 可编辑 parts（text + durable resource）。 */
  parts: ComposerPart[]
  /** 提交清空及其失败恢复共用的所有权；任何编辑（包括同文、清空）都会撤销。 */
  submissionKey?: string
  /** 已合并的 Stop 回执身份，按合并顺序。 */
  appliedStopRequestIds: string[]
}

/** 一次 Stop 回执合并的结果；重复回执返回同一份记录，不重复追加。 */
export type StopReceiptMergeResult = ThreadDraftRecord

/**
 * 整份草稿写入的结果。
 *
 * STALE 表示调用方携带的 generation 早于记录里已合并的 Stop 回执：写入被拒绝（记录未被修改），
 * 并返回既有记录，供调用方保留自己的编辑并通过恢复通道重新同步。
 */
export type DraftSaveOutcome =
  | { status: 'SAVED' }
  | { status: 'STALE'; record: ThreadDraftRecord }

const DB_NAME_PREFIX = 'kk-studio.thread-drafts:'
const DB_VERSION = 1
const STORE_NAME = 'threadDrafts'

// 写入链按 indexedDB 实现与登录用户身份隔离；连接按用户库名共享。
const writeChains = new WeakMap<IDBFactory, Map<string, Promise<unknown>>>()

function resolveFactory(): IDBFactory | null {
  return typeof globalThis === 'undefined' ? null : globalThis.indexedDB ?? null
}

function databaseName(userId: string): string {
  return `${DB_NAME_PREFIX}${userId}`
}

function createThreadDraftStore(db: IDBDatabase): void {
  db.createObjectStore(STORE_NAME, { keyPath: 'threadId' })
}

function openDatabase(factory: IDBFactory, userId: string): Promise<IDBDatabase> {
  if (!userId.trim()) {
    return Promise.reject(new Error('userId is required to access thread drafts'))
  }
  return openSharedDatabase(factory, databaseName(userId), DB_VERSION, createThreadDraftStore)
}

/**
 * 同一用户与 Thread 的读改写串行：回执合并与草稿保存共享同一条链，顺序即调用顺序。
 * 任务轮到执行时才获取连接，前一个任务期间连接因 versionchange 关闭也会重新打开。
 */
function enqueueWrite<T>(
  userId: string,
  threadId: string,
  task: (database: IDBDatabase) => Promise<T>,
): Promise<T> {
  const factory = resolveFactory()
  if (factory == null) {
    return Promise.reject(new Error('IndexedDB is not available'))
  }
  const chains = writeChains.get(factory) ?? new Map<string, Promise<unknown>>()
  writeChains.set(factory, chains)
  const chainKey = JSON.stringify([userId, threadId])
  const previous = chains.get(chainKey) ?? Promise.resolve()
  // 任务在链上前一个写完成后才启动，读改写因此严格按调用顺序串行。
  const run = () => openDatabase(factory, userId).then((db) => task(db))
  const next = previous.then(run, run)
  chains.set(chainKey, next.catch(() => undefined))
  return next
}

/**
 * 读取记录。IndexedDB 不可用时显式抛错，由调用方向用户暴露「草稿不可用」，
 * 绝不以 null 静默充当「没有草稿」。
 */
export async function loadThreadDraft(userId: string, threadId: string): Promise<ThreadDraftRecord | null> {
  const factory = resolveFactory()
  if (factory == null) {
    throw new Error('IndexedDB is not available')
  }
  await writeChains.get(factory)?.get(JSON.stringify([userId, threadId]))
  const db = await openDatabase(factory, userId)
  return new Promise<ThreadDraftRecord | null>((resolve, reject) => {
    const tx = db.transaction(STORE_NAME, 'readonly')
    const request = tx.objectStore(STORE_NAME).get(threadId)
    request.onsuccess = () => {
      resolve(request.result == null ? null : normalizeRecord(request.result, threadId))
    }
    request.onerror = () => reject(request.error ?? new Error('Failed to read thread draft'))
    tx.onerror = () => reject(tx.error ?? new Error('Failed to read thread draft'))
  })
}

/**
 * 写入 composer 草稿；已合并回执身份在同一事务内保留。
 *
 * `observedStopRequestIds` 是调用方 UI 已观察到的恢复 generation（来自 loadThreadDraft 或
 * applyStopReceipt 返回的 record）。记录里出现调用方尚未观察的回执时，本次整份写入会被拒绝。
 */
export function saveThreadDraftParts(
  userId: string,
  threadId: string,
  parts: ComposerPart[],
  observedStopRequestIds: readonly string[],
  submissionKey?: string,
): Promise<DraftSaveOutcome> {
  return saveObserved(userId, threadId, observedStopRequestIds, (current) => ({
    threadId, parts, appliedStopRequestIds: current.appliedStopRequestIds,
    ...(submissionKey && { submissionKey }),
  }))
}

/**
 * 带 generation 判定的整份写入。
 *
 * `appliedStopRequestIds` 既是回执身份也是恢复 generation：已合并的恢复内容只存在于记录里，
 * 记录中出现了调用方尚未观察的回执，说明这份 UI 快照早于那次恢复，整份覆盖写会把恢复文本与
 * 回执身份拆开（身份还在、文本永久丢失、此后也不会再回填）。读取、判定与写入在同一 readwrite
 * 事务内完成；判定为陈旧时不修改记录，直接返回既有记录。
 */
function saveObserved(
  userId: string,
  threadId: string,
  observedStopRequestIds: readonly string[],
  update: (current: ThreadDraftRecord) => ThreadDraftRecord,
): Promise<DraftSaveOutcome> {
  return enqueueWrite(userId, threadId, async (database) => {
    const observed = new Set(observedStopRequestIds)
    let stale = false
    const record = await updateRecord(database, threadId, (current) => {
      if (current.appliedStopRequestIds.some((id) => !observed.has(id))) {
        stale = true
        // 返回 null：不写记录，保留既有内容与回执身份。
        return null
      }
      return update(current)
    })
    return stale ? { status: 'STALE', record } : { status: 'SAVED' }
  })
}

/**
 * 失败只回填本次提交清空的记录；接纳也只能消费仍属原请求的草稿。
 */
export function restoreThreadDraftParts(
  userId: string,
  threadId: string,
  parts: ComposerPart[],
  submissionKey: string,
): Promise<boolean> {
  return enqueueWrite(userId, threadId, async (database) => {
    let restored = false
    await updateRecord(database, threadId, (current) => {
      if (current.submissionKey !== submissionKey) {
        return null
      }
      if (hasMessageContent(current.parts)) {
        restored = partsKey(current.parts) === partsKey(parts)
        return null
      }
      restored = true
      return { ...current, parts }
    })
    return restored
  })
}

export function consumeSubmittedDraft(userId: string, threadId: string, submissionKey: string): Promise<void> {
  return enqueueWrite(userId, threadId, async (database) => {
    await updateRecord(database, threadId, (current) => current.submissionKey === submissionKey
      ? { threadId, parts: [], appliedStopRequestIds: current.appliedStopRequestIds }
      : null)
  })
}

/**
 * 原子幂等合并一条 Stop 回执。
 *
 * 持久记录是唯一事实源：回填以记录中的可编辑草稿为基准（正常编辑走同一条串行链，
 * 因此记录里已包含先于本次合并落盘的编辑），绝不接受调用方传入的整份 draft 快照，
 * 否则另一个标签页已经恢复/新增的输入会被过期快照覆盖。
 * 已合并过的回执不重复追加，但仍返回记录，供尚未读到它的标签页同步。
 */
export function applyStopReceipt(
  userId: string,
  receipt: HarnessStoppedThreadReceiptDTO,
): Promise<StopReceiptMergeResult> {
  return enqueueWrite(userId, receipt.threadId, async (database) =>
    updateRecord(database, receipt.threadId, (current) => {
      if (current.appliedStopRequestIds.includes(receipt.stopRequestId)) {
        return current
      }
      const cancelledInputs = receipt.cancelledInputs ?? []
      return {
        threadId: receipt.threadId,
        parts: prependCancelledMessages(cancelledInputs, current.parts),
        appliedStopRequestIds: [...current.appliedStopRequestIds, receipt.stopRequestId],
      }
    }))
}

/** mutate 返回 null 表示「只读判定、不写记录」，此时 resolve 既有记录。 */
function updateRecord(
  db: IDBDatabase,
  threadId: string,
  mutate: (current: ThreadDraftRecord) => ThreadDraftRecord | null,
): Promise<ThreadDraftRecord> {
  return new Promise<ThreadDraftRecord>((resolve, reject) => {
    let result: ThreadDraftRecord | null = null
    const tx = db.transaction(STORE_NAME, 'readwrite')
    const store = tx.objectStore(STORE_NAME)
    const request = store.get(threadId)
    request.onsuccess = () => {
      const current = normalizeRecord(request.result, threadId)
      const next = mutate(current)
      result = next ?? current
      if (next != null) {
        store.put(storedRecord(next))
      }
    }
    request.onerror = () => reject(request.error ?? new Error('Failed to read thread draft'))
    tx.oncomplete = () => {
      resolve(result ?? normalizeRecord(null, threadId))
    }
    tx.onerror = () => reject(tx.error ?? new Error('Failed to write thread draft'))
    tx.onabort = () => reject(tx.error ?? new Error('Failed to write thread draft'))
  })
}

/** attachment part 依赖页面内上传注册表，不进入持久记录。 */
function storedRecord(record: ThreadDraftRecord): ThreadDraftRecord {
  return {
    ...record,
    parts: record.parts.filter((part) => part.type !== 'attachment'),
  }
}

function normalizeRecord(value: unknown, threadId: string): ThreadDraftRecord {
  const record = isRecord(value) ? value : {}
  return {
    threadId,
    ...(typeof record.submissionKey === 'string' && { submissionKey: record.submissionKey }),
    parts: Array.isArray(record.parts) ? record.parts.filter(isPersistablePart) : [],
    appliedStopRequestIds: Array.isArray(record.appliedStopRequestIds)
      ? record.appliedStopRequestIds.filter((id): id is string => typeof id === 'string')
      : [],
  }
}

function isPersistablePart(value: unknown): value is ComposerPart {
  if (!isRecord(value) || typeof value.partId !== 'string' || !value.partId) {
    return false
  }
  if (value.type === 'text') {
    return typeof value.text === 'string'
  }
  return value.type === 'resource'
    && typeof value.blobId === 'string'
    && typeof value.name === 'string'
}
