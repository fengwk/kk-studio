import assert from 'node:assert/strict'
import { EventEmitter } from 'node:events'
import { Buffer } from 'node:buffer'
import test from 'node:test'
import { expectStorage, runComposerMatrix } from '../ui/composer-matrix.mjs'
import { clearChatSpaceBrowserState } from '../ui/chat-space-helpers.mjs'
import { missingUiCapabilities } from '../lib/ui-capabilities.mjs'
import { waitForThreadSubscription } from '../ui/chat-space-contracts.mjs'

function stubAuthFetch(getUserId) {
  const originalFetch = globalThis.fetch
  globalThis.fetch = async (url, init) => {
    assert.equal(url, '/api/auth/me')
    assert.equal(init?.credentials, 'same-origin')
    const id = getUserId()
    return id
      ? { ok: true, status: 200, json: async () => ({ id }) }
      : { ok: false, status: 401, json: async () => ({}) }
  }
  return () => {
    if (originalFetch === undefined) delete globalThis.fetch
    else globalThis.fetch = originalFetch
  }
}

test('ChatSpace observer requires a thread ack, ignoring connected and other resources', async () => {
  const page = new EventEmitter()
  const threadId = '11111111-1111-4111-8111-111111111111'
  const socket = (path) => Object.assign(new EventEmitter(), {
    url: () => `ws://127.0.0.1${path}`,
  })
  const pending = waitForThreadSubscription(page, threadId)
  let resolved = false
  pending.then(() => { resolved = true })
  const other = socket('/api/other')
  const current = socket('/ws/client')
  page.emit('websocket', other)
  page.emit('websocket', current)
  const ack = { type: 'subscribed', resource: { kind: 'thread', id: threadId }, cursor: '0' }
  const encodeMuxData = frame => {
    const json = Buffer.from(JSON.stringify(frame))
    const message = Buffer.alloc(4 + json.length)
    message.writeUInt32BE(json.length)
    json.copy(message, 4)
    const record = Buffer.alloc(2 + 12 + message.length)
    record.writeUInt16BE(12 + message.length)
    record[2] = 1
    record[3] = 0
    record[5] = 1
    record.writeUInt32BE(1, 6)
    record.writeUInt32BE(message.length, 10)
    message.copy(record, 14)
    return record
  }
  const emit = (target, frame) => target.emit('framereceived', { payload: encodeMuxData(frame) })
  emit(other, ack)
  emit(current, { type: 'connected', eventNodeId: threadId,
    connectionId: '22222222-2222-4222-8222-222222222222' })
  emit(current, { ...ack, resource: { kind: 'canvas', id: threadId } })
  current.emit('framereceived', { payload: JSON.stringify(ack) })
  await Promise.resolve()
  assert.equal(resolved, false)
  emit(current, ack)
  await pending
  assert.equal(page.listenerCount('websocket'), 0)
  assert.equal(current.listenerCount('framereceived'), 0)
})

test('the Thread reload regression is registered once and needs only the free UI matrix', async () => {
  const registrations = []
  // Enumerate real registrations without running browser callbacks or duplicating the UI inventory.
  await runComposerMatrix({
    run(id, _title, _case, options) {
      if (id === 'ui.chat-space.thread.snapshot_reload') registrations.push(options)
    },
  })
  assert.equal(registrations.length, 1)
  assert.deepEqual(missingUiCapabilities(registrations[0]), [])
})

test('IndexedDB draft observer isolates accounts and rejects invalid schemas', async () => {
  const original = globalThis.indexedDB
  let currentUser = 'user-a'
  const restoreFetch = stubAuthFetch(() => currentUser)
  const threadId = '11111111-1111-4111-8111-111111111111'
  const records = new Map([
    ['user-b', { threadId, parts: [{ type: 'text', partId: 'part-b', text: 'bob draft' }], appliedStopRequestIds: [] }],
  ])
  let activeUser = 'user-a'
  let reads = 0
  let closed = 0
  let aliceDbPresent = true
  let upgradeAborted = false
  const openedDbNames = []
  const database = {
    transaction: () => ({
      objectStore: () => ({
        get: (id) => {
          assert.equal(id, threadId)
          reads += 1
          const request = { result: records.get(activeUser) }
          queueMicrotask(() => request.onsuccess())
          return request
        },
      }),
    }),
    close: () => { closed += 1 },
  }
  globalThis.indexedDB = {
    open: (dbName, version) => {
      openedDbNames.push([dbName, version])
      assert.equal(version, 1)
      activeUser = dbName.slice('kk-studio.thread-drafts:'.length)
      const request = { result: database, transaction: { abort: () => { upgradeAborted = true } } }
      queueMicrotask(() => {
        if (activeUser === 'user-a' && !aliceDbPresent) {
          request.onupgradeneeded?.()
          request.error = new Error('aborted')
          request.onerror()
          return
        }
        request.onsuccess()
      })
      return request
    },
  }
  const page = {
    // 与 Playwright 一样，Promise 的 truthiness 不代表它最终返回 true。
    async waitForFunction(predicate, input) {
      const result = predicate(input)
      assert.ok(result)
      return result
    },
    async evaluate(predicate, input) { return predicate(input) },
  }
  try {
    await assert.rejects(expectStorage(page, { threadId }, 'bob draft', { timeoutMs: 20 }), /kk-studio\.thread-drafts:user-a/)
    assert.deepEqual(openedDbNames[0], ['kk-studio.thread-drafts:user-a', 1])

    records.set('user-a', { threadId, parts: [{ type: 'text', partId: 'part', text: 'older' }], appliedStopRequestIds: [] })
    let settled = false
    const pending = expectStorage(page, { threadId }, 'latest').then(() => { settled = true })
    await new Promise(setImmediate)
    assert.equal(settled, false, 'an older committed draft must not release the reload barrier')
    records.set('user-a', { threadId, parts: [{ type: 'text', partId: 'part', text: 'latest' }], appliedStopRequestIds: [] })
    await pending
    assert.ok(reads >= 2)
    assert.equal(closed, reads)
    assert.ok(openedDbNames.every(([name, version]) => name === 'kk-studio.thread-drafts:user-a' && version === 1))

    // Extra part fields, other-account databases, and missing rows cannot release the observer.
    records.set('user-a', { threadId, parts: [{ type: 'text', partId: 'part', text: 'latest', extra: true }], appliedStopRequestIds: [] })
    await assert.rejects(expectStorage(page, { threadId }, 'latest', { timeoutMs: 20 }), /kk-studio\.thread-drafts:user-a/)
    records.set('user-a', { threadId, parts: [{ type: 'text', partId: 'part', text: 'latest' }] })
    await assert.rejects(expectStorage(page, { threadId }, 'latest', { timeoutMs: 20 }), /kk-studio\.thread-drafts:user-a/)
    records.set('user-a', { threadId, parts: [], appliedStopRequestIds: [] })
    await expectStorage(page, { threadId }, null, { timeoutMs: 20 })
    records.set('user-a', { threadId, parts: [{ type: 'text', partId: 'part', text: 'latest' }], appliedStopRequestIds: [] })
    records.set('user-b', { threadId, parts: [{ type: 'text', partId: 'part-b', text: 'bob draft', extra: true }], appliedStopRequestIds: [] })
    currentUser = 'user-b'
    await assert.rejects(expectStorage(page, { threadId }, 'bob draft', { timeoutMs: 20 }), /kk-studio\.thread-drafts:user-b/)
    currentUser = 'user-a'

    // 无记录（以及缺库时中止升级）均不得误报通过。
    records.delete('user-a')
    await assert.rejects(expectStorage(page, { threadId }, null, { timeoutMs: 20 }), /kk-studio\.thread-drafts:user-a/)
    aliceDbPresent = false
    await assert.rejects(expectStorage(page, { threadId }, null, { timeoutMs: 20 }), /kk-studio\.thread-drafts:user-a/)
    assert.equal(upgradeAborted, true)
  } finally {
    restoreFetch()
    if (original === undefined) delete globalThis.indexedDB
    else globalThis.indexedDB = original
  }
})

test('clearChatSpaceBrowserState scopes to the authenticated user without scanning', async () => {
  const original = globalThis.localStorage
  const restoreFetch = stubAuthFetch(() => 'user-a')
  const spaceId = 'space-1'
  const bobPanes = `chat-space-panes:${JSON.stringify(['user-b', spaceId])}`
  const bobSidebar = `chat-space-sidebar:${JSON.stringify(['user-b', spaceId])}`
  const alicePanes = `chat-space-panes:${JSON.stringify(['user-a', spaceId])}`
  const aliceSidebar = `chat-space-sidebar:${JSON.stringify(['user-a', spaceId])}`
  const entries = new Map([
    [bobPanes, JSON.stringify({ focusedPaneId: 'p1', bindings: { p1: { kind: 'draft', draftId: 'draft-b' } } })],
    [bobSidebar, '{"width":260}'],
    [`chat-space-panes:${spaceId}`, JSON.stringify({ focusedPaneId: 'p1', bindings: { p1: { kind: 'draft', draftId: 'legacy' } } })],
  ])
  let keyScanCount = 0
  globalThis.localStorage = {
    getItem: (k) => entries.get(k) ?? null,
    setItem: (k, v) => entries.set(k, String(v)),
    removeItem: (k) => entries.delete(k),
    key: () => { keyScanCount += 1; return null },
  }
  const page = {
    url: () => 'http://127.0.0.1:5173/',
    evaluate: (fn, arg) => fn(arg),
  }
  try {
    const fixture = { space: { id: spaceId } }
    entries.set(alicePanes, '{"focusedPaneId":"p1","bindings":{}}')
    entries.set(aliceSidebar, '{"width":280}')
    await clearChatSpaceBrowserState(page, fixture)
    assert.equal(keyScanCount, 0)
    assert.equal(entries.has(alicePanes), false)
    assert.equal(entries.has(aliceSidebar), false)
    assert.equal(entries.has(bobPanes), true)
    assert.equal(entries.has(bobSidebar), true)
    assert.equal(entries.has(`chat-space-panes:${spaceId}`), true)
  } finally {
    restoreFetch()
    if (original === undefined) delete globalThis.localStorage
    else globalThis.localStorage = original
  }
})
