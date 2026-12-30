import { expect, test, type Page } from '@playwright/test'

declare global {
  interface Window {
    pendingStore: typeof import('../src/features/thread/runtime/state/pending-request-store')
  }
}

function claim(page: Page, idempotencyKey: string) {
  return page.evaluate((key) => Promise.all(Array.from({ length: 32 }, async (_, i) => {
    const threadId = `thread-${i}`
    const saved = await window.pendingStore.saveBoundPendingMessage('alice', threadId, {
      threadId, idempotencyKey: key,
      turnRequest: { expectedHeadEntryId: 'head', agentId: 'agent', contents: [{ type: 'TEXT', text: key }] },
      localDraft: [{ type: 'text', partId: 'part', text: key }],
    })
    return saved.attempt === 1 ? key : null
  })), idempotencyKey)
}

test('two tabs cannot claim the same pending turn', async ({ context, page }) => {
  const other = await context.newPage()
  const reader = await context.newPage()
  await Promise.all([page, other, reader].map((tab) => tab.goto('/browser-tests/pending-request-harness.html')))
  // 先写入已有用户的草稿，再从另一个标签页打开含未决消息的新库。
  await page.evaluate(() => new Promise<void>((resolve, reject) => {
    const request = indexedDB.open('kk-studio:abc00000-0000-4000-8000-000000000001:thread-drafts:alice', 1)
    request.onupgradeneeded = () => {
      request.result.createObjectStore('threadDrafts', { keyPath: 'threadId' }).put({ threadId: 'thread-0', parts: ['existing'] })
    }
    request.onerror = () => reject(request.error)
    request.onsuccess = () => { request.result.close(); resolve() }
  }))
  const [left, right] = await Promise.all([claim(page, 'left'), claim(other, 'right')])
  const stored = (await reader.evaluate(() => Promise.all(Array.from({ length: 32 }, (_, i) =>
    window.pendingStore.loadBoundPendingMessage('alice', `thread-${i}`))))).map(({ pending }) => pending)
  stored.forEach((record, i) => {
    const winners = [left[i], right[i]].filter(Boolean)
    expect(winners).toHaveLength(1)
    expect(record).toMatchObject({ idempotencyKey: winners[0], unknownOutcome: true })
  })
  const key = stored[0]!.idempotencyKey
  expect((await reader.evaluate(k => window.pendingStore.retryBoundPendingMessage('alice', 'thread-0', k), key)).attempt).toBe(2)
  expect((await page.evaluate(k => window.pendingStore.clearBoundPendingMessage('alice', 'thread-0', k, 1), key)).removed).toBe(false)
  expect((await other.evaluate(() => window.pendingStore.loadBoundPendingMessage('alice', 'thread-0'))).pending).toEqual(stored[0])
  expect(await reader.evaluate(() => new Promise<unknown>((resolve, reject) => {
    const request = indexedDB.open('kk-studio:abc00000-0000-4000-8000-000000000001:thread-drafts:alice')
    request.onerror = () => reject(request.error)
    request.onsuccess = () => {
      const read = request.result.transaction('threadDrafts').objectStore('threadDrafts').get('thread-0')
      read.onsuccess = () => resolve(read.result)
      read.onerror = () => reject(read.error)
      request.result.close()
    }
  }))).toEqual({ threadId: 'thread-0', parts: ['existing'] })
})

test('discarding an incompatible pending record never deletes a concurrent valid write from another tab', async ({ context, page }) => {
  const other = await context.newPage()
  const reader = await context.newPage()
  await Promise.all([page, other, reader].map((tab) => tab.goto('/browser-tests/pending-request-harness.html')))
  await page.evaluate(() => window.pendingStore.loadBoundPendingMessage('alice', 'init'))

  for (let round = 0; round < 8; round += 1) {
    const threadId = `race-${round}`
    const valid = {
      threadId, idempotencyKey: `valid-${round}`,
      turnRequest: { controlId: '286349917998447377', contents: [{ type: 'TEXT' as const, text: 'fresh' }] },
      localDraft: [{ type: 'text' as const, partId: 'p', text: 'fresh' }],
    }
    await page.evaluate(async (target) => {
      await new Promise<void>((resolve, reject) => {
        const open = indexedDB.open('kk-studio:abc00000-0000-4000-8000-000000000001:thread-drafts:alice', 2)
        open.onerror = () => reject(open.error)
        open.onsuccess = () => {
          const tx = open.result.transaction('pendingMessages', 'readwrite')
          tx.objectStore('pendingMessages').put({
            threadId: target, idempotencyKey: 'legacy', localDraft: [], attempt: 1,
            turnRequest: { turnId: 'legacy-control', contents: [{ type: 'TEXT', text: 'old' }] },
          })
          tx.oncomplete = () => { open.result.close(); resolve() }
          tx.onerror = tx.onabort = () => reject(tx.error)
        }
      })
    }, threadId)

    const [, saved] = await Promise.all([
      page.evaluate((id) => window.pendingStore.loadBoundPendingMessage('alice', id), threadId),
      other.evaluate((entry) => window.pendingStore.saveBoundPendingMessage('alice', entry.threadId, entry), valid),
    ])

    // 旧记录由先提交的事务清理：若是写入方先到，它必须明说未写入，由用户核对历史后重发。
    expect(saved).toEqual(saved.discardedInvalid
      ? { attempt: undefined, discardedInvalid: true }
      : { attempt: 1, discardedInvalid: false })
    expect(await reader.evaluate((id) => window.pendingStore.loadBoundPendingMessage('alice', id), threadId))
      .toEqual({ pending: saved.discardedInvalid ? null : { ...valid, unknownOutcome: true }, discardedInvalid: false })
  }
})
