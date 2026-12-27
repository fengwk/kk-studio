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
    return saved === 1 ? key : null
  })), idempotencyKey)
}

test('two tabs cannot claim the same pending turn', async ({ context, page }) => {
  const other = await context.newPage()
  const reader = await context.newPage()
  await Promise.all([page, other, reader].map((tab) => tab.goto('/browser-tests/pending-request-harness.html')))
  // 先写入已有用户的草稿，再从另一个标签页打开含未决消息的新库。
  await page.evaluate(() => new Promise<void>((resolve, reject) => {
    const request = indexedDB.open('kk-studio.thread-drafts:alice', 1)
    request.onupgradeneeded = () => {
      request.result.createObjectStore('threadDrafts', { keyPath: 'threadId' }).put({ threadId: 'thread-0', parts: ['existing'] })
    }
    request.onerror = () => reject(request.error)
    request.onsuccess = () => { request.result.close(); resolve() }
  }))
  const [left, right] = await Promise.all([claim(page, 'left'), claim(other, 'right')])
  const stored = await reader.evaluate(() => Promise.all(Array.from({ length: 32 }, (_, i) =>
    window.pendingStore.loadBoundPendingMessage('alice', `thread-${i}`))))
  stored.forEach((record, i) => {
    const winners = [left[i], right[i]].filter(Boolean)
    expect(winners).toHaveLength(1)
    expect(record).toMatchObject({ idempotencyKey: winners[0], unknownOutcome: true })
  })
  const key = stored[0]!.idempotencyKey
  expect(await reader.evaluate(k => window.pendingStore.retryBoundPendingMessage('alice', 'thread-0', k), key)).toBe(2)
  expect(await page.evaluate(k => window.pendingStore.clearBoundPendingMessage('alice', 'thread-0', k, 1), key)).toBe(false)
  expect(await other.evaluate(() => window.pendingStore.loadBoundPendingMessage('alice', 'thread-0'))).toEqual(stored[0])
  expect(await reader.evaluate(() => new Promise<unknown>((resolve, reject) => {
    const request = indexedDB.open('kk-studio.thread-drafts:alice')
    request.onerror = () => reject(request.error)
    request.onsuccess = () => {
      const read = request.result.transaction('threadDrafts').objectStore('threadDrafts').get('thread-0')
      read.onsuccess = () => resolve(read.result)
      read.onerror = () => reject(read.error)
      request.result.close()
    }
  }))).toEqual({ threadId: 'thread-0', parts: ['existing'] })
})
