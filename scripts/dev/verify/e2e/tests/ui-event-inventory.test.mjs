import assert from 'node:assert/strict'
import { EventEmitter } from 'node:events'
import { Buffer } from 'node:buffer'
import test from 'node:test'
import { expectStorage, runComposerMatrix } from '../ui/composer-matrix.mjs'
import { clearChatSpaceBrowserState } from '../ui/chat-space-helpers.mjs'
import { missingUiCapabilities } from '../lib/ui-capabilities.mjs'
import { waitForThreadSubscription } from '../ui/chat-space-contracts.mjs'

const deployment = 'abc00000-0000-4000-8000-000000000001'
const otherDeployment = 'abc00000-0000-4000-8000-000000000002'
const draftDbName = (userId, deploymentId = deployment) => `kk-studio:${deploymentId}:thread-drafts:${userId}`

function stubAuthFetch(getUserId) {
  const originalFetch = globalThis.fetch
  globalThis.fetch = async (url, init) => {
    assert.equal(init?.credentials, 'same-origin')
    if (url === '/api/auth/deployment') {
      return { ok: true, status: 200, json: async () => ({ deploymentId: deployment }) }
    }
    assert.equal(url, '/api/auth/me')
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
  const threadId = '111'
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
  emit(current, { ...ack, resource: { kind: 'chat-space-tree', id: threadId } })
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

test('IndexedDB draft observer isolates deployments and accounts and rejects invalid schemas', async () => {
  const original = globalThis.indexedDB
  let currentUser = '101'
  const restoreFetch = stubAuthFetch(() => currentUser)
  const threadId = '111'
  const aliceDb = draftDbName('101')
  const bobDb = draftDbName('102')
  const otherDraft = { threadId, parts: [{ type: 'text', partId: 'other-part', text: 'bob draft' }], appliedStopRequestIds: [] }
  const records = new Map([[bobDb, otherDraft], [draftDbName('101', otherDeployment), otherDraft]])
  let activeDb = aliceDb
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
          const request = { result: records.get(activeDb) }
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
      assert.equal(version, 2)
      activeDb = dbName
      const request = { result: database, transaction: { abort: () => { upgradeAborted = true } } }
      queueMicrotask(() => {
        if (activeDb === aliceDb && !aliceDbPresent) {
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
    await assert.rejects(expectStorage(page, { threadId }, 'bob draft', { timeoutMs: 20 }), /thread-drafts:101/)
    assert.deepEqual(openedDbNames[0], [aliceDb, 2])

    records.set(aliceDb, { threadId, parts: [{ type: 'text', partId: 'part', text: 'older' }], appliedStopRequestIds: [] })
    let settled = false
    const pending = expectStorage(page, { threadId }, 'latest').then(() => { settled = true })
    await new Promise(setImmediate)
    assert.equal(settled, false, 'an older committed draft must not release the reload barrier')
    records.set(aliceDb, { threadId, parts: [{ type: 'text', partId: 'part', text: 'latest' }], appliedStopRequestIds: [] })
    await pending
    assert.ok(reads >= 2)
    assert.equal(closed, reads)
    assert.ok(openedDbNames.every(([name, version]) => name === aliceDb && version === 2))

    // Extra part fields, other-account databases, and missing rows cannot release the observer.
    records.set(aliceDb, { threadId, parts: [{ type: 'text', partId: 'part', text: 'latest', extra: true }], appliedStopRequestIds: [] })
    await assert.rejects(expectStorage(page, { threadId }, 'latest', { timeoutMs: 20 }), /thread-drafts:101/)
    records.set(aliceDb, { threadId, parts: [{ type: 'text', partId: 'part', text: 'latest' }] })
    await assert.rejects(expectStorage(page, { threadId }, 'latest', { timeoutMs: 20 }), /thread-drafts:101/)
    records.set(aliceDb, { threadId, parts: [], appliedStopRequestIds: [] })
    await expectStorage(page, { threadId }, null, { timeoutMs: 20 })
    records.set(aliceDb, { threadId, parts: [{ type: 'text', partId: 'part', text: 'latest' }], appliedStopRequestIds: [] })
    records.set(bobDb, { threadId, parts: [{ type: 'text', partId: 'part-b', text: 'bob draft', extra: true }], appliedStopRequestIds: [] })
    currentUser = '102'
    await assert.rejects(expectStorage(page, { threadId }, 'bob draft', { timeoutMs: 20 }), /thread-drafts:102/)
    currentUser = '101'

    // 无记录（以及缺库时中止升级）均不得误报通过。
    records.delete(aliceDb)
    await assert.rejects(expectStorage(page, { threadId }, null, { timeoutMs: 20 }), /thread-drafts:101/)
    aliceDbPresent = false
    await assert.rejects(expectStorage(page, { threadId }, null, { timeoutMs: 20 }), /thread-drafts:101/)
    assert.equal(upgradeAborted, true)
  } finally {
    restoreFetch()
    if (original === undefined) delete globalThis.indexedDB
    else globalThis.indexedDB = original
  }
})

test('clearChatSpaceBrowserState removes only current deployment and account keys from their respective stores', async () => {
  const { localStorage, sessionStorage } = globalThis
  const restoreFetch = stubAuthFetch(() => '101')
  const spaceId = '103'
  const key = (deploymentId, kind, userId) => `kk-studio:${deploymentId}:chat-space-${kind}:${JSON.stringify([userId, spaceId])}`
  const panes = new Set([
    key(deployment, 'panes', '101'), key(deployment, 'panes', '102'), key(otherDeployment, 'panes', '101'),
  ])
  const sidebars = new Set([
    key(deployment, 'sidebar', '101'), key(deployment, 'sidebar', '102'), key(otherDeployment, 'sidebar', '101'),
  ])
  // The stores implement only targeted removal, so a scan or clear is an error.
  globalThis.sessionStorage = { removeItem: k => panes.delete(k) }
  globalThis.localStorage = { removeItem: k => sidebars.delete(k) }
  const page = {
    url: () => 'http://127.0.0.1:5173/',
    evaluate: (fn, arg) => fn(arg),
  }
  try {
    await clearChatSpaceBrowserState(page, { space: { id: spaceId } })
    assert.deepEqual([...panes], [key(deployment, 'panes', '102'), key(otherDeployment, 'panes', '101')])
    assert.deepEqual([...sidebars], [key(deployment, 'sidebar', '102'), key(otherDeployment, 'sidebar', '101')])
  } finally {
    restoreFetch()
    if (localStorage === undefined) delete globalThis.localStorage
    else globalThis.localStorage = localStorage
    if (sessionStorage === undefined) delete globalThis.sessionStorage
    else globalThis.sessionStorage = sessionStorage
  }
})
