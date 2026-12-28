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
const pending: BoundPendingMessage = {
  threadId: thread,
  turnRequest: {
    expectedHeadEntryId: 'head-1', agentId: 'agent-1',
    contents: [{ type: 'TEXT', text: 'bound message content' }],
    modelOverride: { type: 'LOCAL', effort: 'high' },
  },
  idempotencyKey: 'first',
  localDraft: [{ partId: 'part-2', type: 'text', text: 'bound message content' }],
  unknownOutcome: false,
}
const next: BoundPendingMessage = {
  ...pending, idempotencyKey: 'second',
  turnRequest: {
    expectedHeadEntryId: 'head-1', agentId: 'agent-1', contents: pending.turnRequest.contents,
    modelOverride: { type: 'BUILTIN', modelId: '11111111-1111-4111-8111-111111111111', variant: 'high' },
  },
}

describe('pending-request-store', () => {
  it('serializes competing claims, isolates users and recovers frozen overrides without writing back', async () => {
    const results = await Promise.all([pending, next].map((message) => saveBoundPendingMessage(user, thread, message)))
    expect(results).toEqual([1, undefined])
    expect(await saveBoundPendingMessage(user, thread, pending)).toBeUndefined()
    expect(await loadBoundPendingMessage('bob', thread)).toBeNull()
    expect(await saveBoundPendingMessage('bob', thread, next)).toBe(1)
    const db = await openThreadDatabase(indexedDB, user)
    const transaction = vi.spyOn(db, 'transaction')
    expect(await loadBoundPendingMessage(user, thread)).toEqual({ ...pending, unknownOutcome: true })
    expect(transaction.mock.calls).toEqual([[PENDING_STORE, 'readonly']])
    expect(await clearBoundPendingMessage(user, thread, 'first')).toBe(true)
    expect(await loadBoundPendingMessage('bob', thread)).toEqual({ ...next, unknownOutcome: true })
  })

  it('never recreates a cleared request or updates or clears its replacement', async () => {
    const first = await saveBoundPendingMessage(user, thread, pending)
    const retry = await retryBoundPendingMessage(user, thread, 'first')
    expect(retry).toBe(2)
    expect(await clearBoundPendingMessage(user, thread, 'first', first)).toBe(false)
    expect(await loadBoundPendingMessage(user, thread)).toEqual({ ...pending, unknownOutcome: true })
    expect(await clearBoundPendingMessage(user, thread, 'first', retry)).toBe(true)
    expect(await retryBoundPendingMessage(user, thread, 'first')).toBeUndefined()
    expect(await loadBoundPendingMessage(user, thread)).toBeNull()
    await saveBoundPendingMessage(user, thread, next)
    expect(await clearBoundPendingMessage(user, thread, 'first')).toBe(false)
    expect(await retryBoundPendingMessage(user, thread, 'first')).toBeUndefined()
    expect(await loadBoundPendingMessage(user, thread)).toEqual({ ...next, unknownOutcome: true })
  })

  it('rejects invalid input and refuses to replay or overwrite malformed stored messages', async () => {
    await expect(saveBoundPendingMessage('', thread, pending)).rejects.toThrow(/userId/)
    await expect(saveBoundPendingMessage(user, '', pending)).rejects.toThrow(/threadId/)
    await expect(saveBoundPendingMessage(user, 'other', pending)).rejects.toThrow(/Invalid/)
    const db = await openThreadDatabase(indexedDB, user)
    const stored = { threadId: thread, idempotencyKey: 'first', turnRequest: pending.turnRequest, localDraft: pending.localDraft, attempt: 1 }
    for (const invalid of [
      { ...stored, turnRequest: { ...pending.turnRequest, modelOverride: { type: 'BUILTIN', modelName: 'MiniMax' } } },
      { ...stored, targetDraft: { agentName: 'assistant', execution: null, yoloEnabled: false } },
      { ...stored, attempt: 0 },
    ]) {
      db.transaction(PENDING_STORE, 'readwrite').objectStore(PENDING_STORE).put(invalid)
      await expect(loadBoundPendingMessage(user, thread)).rejects.toThrow(/Invalid/)
      await expect(saveBoundPendingMessage(user, thread, pending)).rejects.toThrow(/Invalid/)
    }
  })

  it('stores controlId appends verbatim and fails closed on legacy turnId records without touching drafts', async () => {
    const append: BoundPendingMessage = {
      ...pending,
      idempotencyKey: 'append-1',
      turnRequest: { controlId: 'control-1', contents: pending.turnRequest.contents },
    }
    expect(await saveBoundPendingMessage(user, thread, append)).toBe(1)
    expect((await loadBoundPendingMessage(user, thread))?.turnRequest).toEqual({
      controlId: 'control-1', contents: pending.turnRequest.contents,
    })

    const legacyTurnRequests = [
      { turnId: 'control-legacy', contents: append.turnRequest.contents },
      { controlId: 'control-1', turnId: 'control-legacy', contents: append.turnRequest.contents },
      { controlId: 'control-1', contents: append.turnRequest.contents, agentId: 'agent-1' },
    ]
    for (const [index, turnRequest] of legacyTurnRequests.entries()) {
      const targetThread = `thread-legacy-${index}`
      const parts = [{ partId: `draft-${index}`, type: 'text' as const, text: `independent draft ${index}` }]
      await saveThreadDraftParts(user, targetThread, parts, [])
      const raw = {
        threadId: targetThread,
        turnRequest,
        idempotencyKey: `legacy-key-${index}`,
        localDraft: parts,
        attempt: 1,
      }
      const db = await openThreadDatabase(indexedDB, user)
      await new Promise<void>((resolve, reject) => {
        const tx = db.transaction(PENDING_STORE, 'readwrite')
        tx.objectStore(PENDING_STORE).put(raw)
        tx.oncomplete = () => resolve()
        tx.onerror = tx.onabort = () => reject(tx.error ?? new Error('put failed'))
      })

      await expect(loadBoundPendingMessage(user, targetThread)).rejects.toThrow(/Invalid/)
      await expect(retryBoundPendingMessage(user, targetThread, raw.idempotencyKey)).rejects.toThrow(/Invalid/)
      await expect(saveBoundPendingMessage(user, targetThread, pending)).rejects.toThrow(/Invalid/)

      const preserved = await new Promise<unknown>((resolve, reject) => {
        const tx = db.transaction(PENDING_STORE, 'readonly')
        const read = tx.objectStore(PENDING_STORE).get(targetThread)
        read.onsuccess = () => resolve(read.result)
        read.onerror = () => reject(read.error)
      })
      expect(preserved).toEqual(raw)
      expect(await loadThreadDraft(user, targetThread)).toMatchObject({ parts, appliedStopRequestIds: [] })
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
