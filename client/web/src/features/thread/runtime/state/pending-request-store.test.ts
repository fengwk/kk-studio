import { describe, expect, it, vi } from 'vitest'
import { createMockIDBFactory } from '@/test-support/mock-idb'
import { openThreadDatabase, PENDING_STORE } from './thread-database'
import { loadThreadDraft, saveThreadDraftParts } from './thread-draft-store'
import {
  clearBoundPendingMessage,
  loadBoundPendingMessage,
  saveBoundPendingMessage,
  retryBoundPendingMessage,
  type BoundPendingMessage,
} from './pending-request-store'

const user = 'alice'
const thread = 'thread-1'
const pending = {
  threadId: thread,
  turnRequest: {
    expectedHeadEntryId: 'head-1', agentId: 'agent-1',
    contents: [{ type: 'TEXT', text: 'bound message content' }],
    modelOverride: { type: 'LOCAL', effort: 'high' },
  },
  idempotencyKey: 'first',
  localDraft: [{ partId: 'part-2', type: 'text', text: 'bound message content' }],
  unknownOutcome: false,
} satisfies BoundPendingMessage
const next: BoundPendingMessage = {
  ...pending, idempotencyKey: 'second',
  turnRequest: {
    expectedHeadEntryId: 'head-1', agentId: 'agent-1', contents: pending.turnRequest.contents,
    modelOverride: { type: 'BUILTIN', modelId: '286349917998447377', variant: 'high' },
  },
}

async function putRawPending(value: unknown): Promise<void> {
  const db = await openThreadDatabase(indexedDB, user)
  await new Promise<void>((resolve, reject) => {
    const tx = db.transaction(PENDING_STORE, 'readwrite')
    tx.objectStore(PENDING_STORE).put(value)
    tx.oncomplete = () => resolve()
    tx.onerror = tx.onabort = () => reject(tx.error ?? new Error('put failed'))
  })
}

async function getRawPending(targetThread: string): Promise<unknown> {
  const db = await openThreadDatabase(indexedDB, user)
  return new Promise<unknown>((resolve, reject) => {
    const tx = db.transaction(PENDING_STORE, 'readonly')
    const read = tx.objectStore(PENDING_STORE).get(targetThread)
    read.onsuccess = () => resolve(read.result)
    read.onerror = () => reject(read.error)
  })
}

describe('pending-request-store', () => {
  it.each(['shouldFailTransaction', 'shouldAbortTransaction'] as const)('preserves committed pending messages on %s', async failure => {
    const options = { shouldFailTransaction: false, shouldAbortTransaction: false }
    const factory = createMockIDBFactory(options)
    const db = await openThreadDatabase(factory, '1')
    vi.stubGlobal('indexedDB', factory)
    try {
      const message = {
        ...pending, threadId: '2', idempotencyKey: '12345678-1234-4234-8234-123456789012',
        turnRequest: { ...pending.turnRequest, expectedHeadEntryId: '3', agentId: '4' },
        localDraft: [{ partId: '5', type: 'text' as const, text: 'bound message content' }],
      }
      expect((await saveBoundPendingMessage('1', '2', message)).attempt).toBe(1)
      const clear = () => new Promise<void>((resolve, reject) => {
        const tx = db.transaction(PENDING_STORE, 'readwrite')
        tx.oncomplete = () => resolve()
        tx.onabort = tx.onerror = () => reject(tx.error)
        tx.objectStore(PENDING_STORE).clear()
      })
      const original = { ...message, unknownOutcome: true }
      const changes = [
        () => saveBoundPendingMessage('1', '6', { ...message, threadId: '6' }),
        () => clearBoundPendingMessage('1', '2', message.idempotencyKey),
        clear,
      ]
      for (const change of changes) {
        options[failure] = true
        await expect(change()).rejects.toThrow(/Mock transaction/)
        options[failure] = false
        expect((await loadBoundPendingMessage('1', '2')).pending).toEqual(original)
        expect(await loadBoundPendingMessage('1', '6')).toEqual({ pending: null, discardedInvalid: false })
      }
      await clear()
      expect((await loadBoundPendingMessage('1', '2')).pending).toBeNull()
    } finally {
      factory.fireClose(db.name)
      vi.unstubAllGlobals()
    }
  })

  it('serializes competing claims, isolates users and recovers frozen overrides without writing back', async () => {
    const results = await Promise.all([pending, next].map((message) => saveBoundPendingMessage(user, thread, message)))
    expect(results.map(({ attempt }) => attempt)).toEqual([1, undefined])
    expect(await saveBoundPendingMessage(user, thread, pending)).toEqual({ attempt: undefined, discardedInvalid: false })
    expect(await loadBoundPendingMessage('bob', thread)).toEqual({ pending: null, discardedInvalid: false })
    expect(await saveBoundPendingMessage('bob', thread, next)).toEqual({ attempt: 1, discardedInvalid: false })
    const db = await openThreadDatabase(indexedDB, user)
    const transaction = vi.spyOn(db, 'transaction')
    expect(await loadBoundPendingMessage(user, thread)).toEqual({
      pending: { ...pending, unknownOutcome: true }, discardedInvalid: false,
    })
    expect(transaction.mock.calls).toEqual([[PENDING_STORE, 'readwrite']])
    expect(await clearBoundPendingMessage(user, thread, 'first')).toEqual({ removed: true, discardedInvalid: false })
    expect(await loadBoundPendingMessage('bob', thread)).toEqual({
      pending: { ...next, unknownOutcome: true }, discardedInvalid: false,
    })
  })

  it('never recreates a cleared request or updates or clears its replacement', async () => {
    const first = (await saveBoundPendingMessage(user, thread, pending)).attempt
    const retry = (await retryBoundPendingMessage(user, thread, 'first')).attempt
    expect(retry).toBe(2)
    expect((await clearBoundPendingMessage(user, thread, 'first', first)).removed).toBe(false)
    expect((await loadBoundPendingMessage(user, thread)).pending).toEqual({ ...pending, unknownOutcome: true })
    expect((await clearBoundPendingMessage(user, thread, 'first', retry)).removed).toBe(true)
    expect((await retryBoundPendingMessage(user, thread, 'first')).attempt).toBeUndefined()
    expect(await loadBoundPendingMessage(user, thread)).toEqual({ pending: null, discardedInvalid: false })
    await saveBoundPendingMessage(user, thread, next)
    expect((await clearBoundPendingMessage(user, thread, 'first')).removed).toBe(false)
    expect((await retryBoundPendingMessage(user, thread, 'first')).attempt).toBeUndefined()
    expect((await loadBoundPendingMessage(user, thread)).pending).toEqual({ ...next, unknownOutcome: true })
  })

  it('rejects mismatched input and atomically discards malformed stored records on read', async () => {
    await expect(saveBoundPendingMessage('', thread, pending)).rejects.toThrow(/userId/)
    await expect(saveBoundPendingMessage(user, '', pending)).rejects.toThrow(/threadId/)
    await expect(saveBoundPendingMessage(user, 'other', pending)).rejects.toThrow(/Invalid/)
    const stored = { threadId: thread, idempotencyKey: 'first', turnRequest: pending.turnRequest, localDraft: pending.localDraft, attempt: 1 }
    for (const invalid of [
      { ...stored, turnRequest: { ...pending.turnRequest, modelOverride: { type: 'BUILTIN', modelName: 'MiniMax' } } },
      { ...stored, targetDraft: { agentName: 'assistant', execution: null, yoloEnabled: false } },
      { ...stored, attempt: 0 },
    ]) {
      await putRawPending(invalid)
      expect(await loadBoundPendingMessage(user, thread)).toEqual({ pending: null, discardedInvalid: true })
      expect(await loadBoundPendingMessage(user, thread)).toEqual({ pending: null, discardedInvalid: false })
    }
  })

  it('discards only the incompatible record and allows a deliberate new send without touching other threads or drafts', async () => {
    const append: BoundPendingMessage = {
      ...pending,
      idempotencyKey: 'append-1',
      turnRequest: { controlId: 'control-1', contents: pending.turnRequest.contents },
    }
    expect(await saveBoundPendingMessage(user, thread, append)).toEqual({ attempt: 1, discardedInvalid: false })
    expect((await loadBoundPendingMessage(user, thread)).pending?.turnRequest).toEqual({
      controlId: 'control-1', contents: pending.turnRequest.contents,
    })

    const otherPending: BoundPendingMessage = {
      ...next, threadId: 'thread-other',
      turnRequest: { ...next.turnRequest, contents: [
        { type: 'TEXT', text: ' ' },
        { type: 'TEMP_ATTACHMENT', receiptId: '123' },
        { type: 'ATTACHMENT', uploadId: '456', imageTier: null },
        { type: 'RESOURCE', fileToken: '00000000-0000-0000-0000-000000000001', name: 'x', preview: '', imageTier: '720P' },
      ] },
    }
    await saveBoundPendingMessage(user, otherPending.threadId, otherPending)

    const resource = { type: 'RESOURCE' as const, fileToken: '00000000-0000-0000-0000-000000000001', name: 'x' }
    const incompatibleRequests: unknown[] = [
      { ...pending.turnRequest, contents: [...pending.turnRequest.contents, null] },
      { ...pending.turnRequest, contents: [{ type: 'TEXT', text: 42 }] },
      { controlId: '1', contents: [{ type: 'TEMP_ATTACHMENT', receiptId: '0' }] },
      { controlId: '1', contents: [{ ...resource, preview: false }] },
      { controlId: '1', contents: [{ ...resource, imageTier: 'bad' }] },
      { controlId: '1', contents: [{ ...resource, fileToken: 'bad' }] },
      { controlId: '1', contents: [{ type: 'UNKNOWN' }] },
      { controlId: '1', contents: [{ type: 'ATTACHMENT', uploadId: 456 }] },
      { controlId: '1', contents: [{ type: 'TEXT', text: 'x', extra: true }] },
      { controlId: '1', contents: Array(1) },
      { turnId: 'control-legacy', contents: append.turnRequest.contents },
      { controlId: 'control-1', turnId: 'control-legacy', contents: append.turnRequest.contents },
      { controlId: 'control-1', contents: append.turnRequest.contents, agentId: 'agent-1' },
      'not-a-record',
    ]
    for (const [index, turnRequest] of incompatibleRequests.entries()) {
      const targetThread = `thread-incompatible-${index}`
      const parts = [{ partId: `draft-${index}`, type: 'text' as const, text: `independent draft ${index}` }]
      await saveThreadDraftParts(user, targetThread, parts, [])
      await putRawPending({
        threadId: targetThread, turnRequest, idempotencyKey: `legacy-key-${index}`, localDraft: parts, attempt: 1,
      })

      expect(await loadBoundPendingMessage(user, targetThread)).toEqual({ pending: null, discardedInvalid: true })
      expect(await getRawPending(targetThread)).toBeUndefined()
      // 其他线程的有效 pending 与当前线程的独立草稿均不受影响。
      expect((await loadBoundPendingMessage(user, otherPending.threadId)).pending).toEqual({ ...otherPending, unknownOutcome: true })
      expect(await loadThreadDraft(user, targetThread)).toMatchObject({ parts, appliedStopRequestIds: [] })

      // 清理后用户可以显式发送一条全新消息。
      const deliberate: BoundPendingMessage = { ...append, threadId: targetThread, idempotencyKey: `new-${index}` }
      expect(await saveBoundPendingMessage(user, targetThread, deliberate)).toEqual({ attempt: 1, discardedInvalid: false })
      expect((await loadBoundPendingMessage(user, targetThread)).pending?.idempotencyKey).toBe(`new-${index}`)
      await clearBoundPendingMessage(user, targetThread, deliberate.idempotencyKey)
    }
  })

  it('discards incompatible records without claiming, retrying or clearing them as valid operations', async () => {
    const raw = { threadId: thread, turnRequest: { turnId: 'old', contents: pending.turnRequest.contents }, idempotencyKey: 'old', localDraft: pending.localDraft, attempt: 1 }
    await putRawPending(raw)
    expect(await retryBoundPendingMessage(user, thread, 'old')).toEqual({ attempt: undefined, discardedInvalid: true })
    expect(await getRawPending(thread)).toBeUndefined()

    await putRawPending(raw)
    expect(await saveBoundPendingMessage(user, thread, next)).toEqual({ attempt: undefined, discardedInvalid: true })
    expect(await getRawPending(thread)).toBeUndefined()

    await putRawPending(raw)
    expect(await clearBoundPendingMessage(user, thread, 'old')).toEqual({ removed: false, discardedInvalid: true })
    expect(await getRawPending(thread)).toBeUndefined()
  })

  it('shares one in-flight load so overlapping callers all see the incompatible cleanup result', async () => {
    await putRawPending({
      threadId: thread, turnRequest: { turnId: 'old', contents: pending.turnRequest.contents },
      idempotencyKey: 'old', localDraft: pending.localDraft, attempt: 1,
    })
    const db = await openThreadDatabase(indexedDB, user)
    const transaction = vi.spyOn(db, 'transaction')
    try {
      const [first, second] = await Promise.all([
        loadBoundPendingMessage(user, thread),
        loadBoundPendingMessage(user, thread),
      ])
      expect(first).toBe(second)
      expect(first).toEqual({ pending: null, discardedInvalid: true })
      expect(transaction).toHaveBeenCalledTimes(1)
      expect(await loadBoundPendingMessage(user, thread)).toEqual({ pending: null, discardedInvalid: false })
    } finally {
      transaction.mockRestore()
    }
  })

  it('serializes cleanup with concurrent valid claims so a freshly written valid record is never deleted', async () => {
    const targetThread = 'thread-race'
    const validNew: BoundPendingMessage = { ...next, threadId: targetThread, idempotencyKey: 'fresh-valid' }
    for (let round = 0; round < 5; round += 1) {
      await clearBoundPendingMessage(user, targetThread, validNew.idempotencyKey)
      await putRawPending({ ...rawRecord(targetThread), idempotencyKey: `stale-${round}` })
      const [loaded, claimed] = await Promise.all([
        loadBoundPendingMessage(user, targetThread),
        saveBoundPendingMessage(user, targetThread, validNew),
      ])
      expect(claimed).toEqual({ attempt: 1, discardedInvalid: false })
      expect(loaded.discardedInvalid || loaded.pending?.idempotencyKey === 'fresh-valid').toBe(true)
      expect(await loadBoundPendingMessage(user, targetThread)).toEqual({
        pending: { ...validNew, unknownOutcome: true }, discardedInvalid: false,
      })
    }
  })

  it('fails closed when incompatible cleanup fails and keeps the stored record unmodified', async () => {
    vi.stubGlobal('indexedDB', createMockIDBFactory({ shouldFailDelete: true }))
    try {
      const raw = { threadId: thread, turnRequest: { turnId: 'old', contents: pending.turnRequest.contents }, idempotencyKey: 'old', localDraft: pending.localDraft, attempt: 1 }
      await putRawPending(raw)
      await expect(loadBoundPendingMessage(user, thread)).rejects.toThrow()
      expect(await getRawPending(thread)).toEqual(raw)
      await expect(saveBoundPendingMessage(user, thread, next)).rejects.toThrow()
      expect(await getRawPending(thread)).toEqual(raw)
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it.each([{ shouldFailRequest: true }, { shouldAbortTransaction: true }, { shouldFailOpen: true }])(
    'does not grant a claim on storage failure %o', async (options) => {
      vi.stubGlobal('indexedDB', createMockIDBFactory(options))
      try {
        await expect(saveBoundPendingMessage(user, thread, pending)).rejects.toThrow()
      } finally {
        vi.unstubAllGlobals()
      }
    },
  )
})

function rawRecord(targetThread: string) {
  return {
    threadId: targetThread,
    turnRequest: { turnId: 'stale-control', contents: pending.turnRequest.contents },
    localDraft: pending.localDraft,
    attempt: 1,
  }
}
