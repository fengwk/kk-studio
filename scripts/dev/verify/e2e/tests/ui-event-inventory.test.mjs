import assert from 'node:assert/strict'
import { EventEmitter } from 'node:events'
import { Buffer } from 'node:buffer'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { expectStorage, runComposerMatrix } from '../ui/composer-matrix.mjs'
import { bindBlankComposer, clearWorkspaceBrowserState } from '../ui/workspace-helpers.mjs'
import { missingUiCapabilities } from '../lib/ui-capabilities.mjs'
import { waitForThreadSubscription } from '../ui/workspace-contracts.mjs'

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

test('workspace observer requires a thread ack, ignoring connected and other resources', async () => {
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
      if (id === 'ui.workspace.thread.snapshot_reload') registrations.push(options)
    },
  })
  assert.equal(registrations.length, 1)
  assert.deepEqual(missingUiCapabilities(registrations[0]), [])
})

test('composer storage observer retains production draft schema', async () => {
  const source = readFileSync(new URL('../../../../../frontend/src/features/thread/composer/composer-draft.ts', import.meta.url), 'utf8')
  assert.match(source, /JSON\.stringify\(\{\s*parts:/)
  const draftPaneSource = readFileSync(new URL('../../../../../frontend/src/features/thread/workspace/DraftPaneRenderer.tsx', import.meta.url), 'utf8')
  assert.match(draftPaneSource, /`workspace-draft:\$\{JSON\.stringify\(\[user\?\.id \?\? '', space\.id, target\.draftId\]\)\}`/)

  const original = globalThis.localStorage
  let currentUser = 'user-a'
  const restoreFetch = stubAuthFetch(() => currentUser)
  const aliceKey = `kk-studio.composer-draft:workspace-draft:${JSON.stringify(['user-a', 'space-1', 'draft-1'])}`
  const bobKey = `kk-studio.composer-draft:workspace-draft:${JSON.stringify(['user-b', 'space-1', 'draft-1'])}`
  const entries = new Map([
    [bobKey, JSON.stringify({ parts: [{ type: 'text', text: 'draft' }] })],
    ['kk-studio.composer-draft:workspace-draft:draft-1', JSON.stringify({ parts: [{ type: 'text', text: 'draft' }] })],
  ])
  globalThis.localStorage = { getItem: (key) => entries.get(key) ?? null }
  const page = {
    async waitForFunction(predicate, input) { assert.equal(predicate(input), true) },
    async evaluate(predicate, input) { return predicate(input) },
  }
  try {
    // 仅存在另一个账号与旧键草稿时，不能满足当前账号断言。
    await assert.rejects(expectStorage(page, { spaceId: 'space-1', draftId: 'draft-1' }, 'draft'), /localStorage mismatch/)
    await assert.rejects(expectStorage(page, 'draft', 'draft'), /expectStorage requires/)
    await assert.rejects(expectStorage(page, aliceKey, 'draft'), /expectStorage requires/)

    entries.set(aliceKey, JSON.stringify({ parts: [{ type: 'text', text: 'draft' }] }))
    await expectStorage(page, { spaceId: 'space-1', draftId: 'draft-1' }, 'draft')
    await assert.rejects(expectStorage(page, { spaceId: 'space-1', draftId: 'draft-1' }, null), /localStorage mismatch/)

    entries.set(aliceKey, JSON.stringify({ parts: [{ type: 'text', text: 'draft' }], extra: 1 }))
    await assert.rejects(expectStorage(page, { spaceId: 'space-1', draftId: 'draft-1' }, 'draft'), /localStorage mismatch/)

    entries.delete(aliceKey)
    await expectStorage(page, { spaceId: 'space-1', draftId: 'draft-1' }, null)

    globalThis.localStorage = { getItem: () => { throw new Error('storage disabled') } }
    await assert.rejects(expectStorage(page, { spaceId: 'space-1', draftId: 'draft-1' }, null), /storage disabled/)

    currentUser = null
    await assert.rejects(expectStorage(page, { spaceId: 'space-1', draftId: 'draft-1' }, null), /GET \/api\/auth\/me/)
  } finally {
    restoreFetch()
    if (original === undefined) delete globalThis.localStorage
    else globalThis.localStorage = original
  }
})

test('thread draft observer waits for committed text instead of accepting an async false', async () => {
  const original = globalThis.indexedDB
  const restoreFetch = stubAuthFetch(() => 'user-a')
  const threadId = '11111111-1111-4111-8111-111111111111'
  let storedText = 'older'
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
          const result = storedText === null ? undefined : {
            threadId, parts: [{ type: 'text', partId: 'part', text: storedText }],
            appliedStopRequestIds: [],
          }
          const request = { result }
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
      assert.equal(dbName, 'kk-studio.thread-drafts:user-a')
      assert.equal(version, 1)
      const request = { result: database, transaction: { abort: () => { upgradeAborted = true } } }
      queueMicrotask(() => {
        if (!aliceDbPresent) {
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
    let settled = false
    const pending = expectStorage(page, { threadId }, 'latest').then(() => { settled = true })
    await new Promise(setImmediate)
    assert.equal(settled, false, 'an older committed draft must not release the reload barrier')
    storedText = 'latest'
    await pending
    assert.ok(reads >= 2)
    assert.equal(closed, reads)
    assert.ok(openedDbNames.every(([name, version]) => name === 'kk-studio.thread-drafts:user-a' && version === 1))

    // 无记录（以及缺库时中止升级）均不得误报通过。
    storedText = null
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

test('bindBlankComposer and clearWorkspaceBrowserState scope to the authenticated user without scanning', async () => {
  const original = globalThis.localStorage
  const restoreFetch = stubAuthFetch(() => 'user-a')
  const spaceId = 'space-1'
  const bobPanes = `workspace-panes:${JSON.stringify(['user-b', spaceId])}`
  const bobSidebar = `workspace-sidebar:${JSON.stringify(['user-b', spaceId])}`
  const bobDraft = `kk-studio.composer-draft:workspace-draft:${JSON.stringify(['user-b', spaceId, 'draft-a'])}`
  const alicePanes = `workspace-panes:${JSON.stringify(['user-a', spaceId])}`
  const aliceSidebar = `workspace-sidebar:${JSON.stringify(['user-a', spaceId])}`
  const aliceDraft = `kk-studio.composer-draft:workspace-draft:${JSON.stringify(['user-a', spaceId, 'draft-a'])}`
  const entries = new Map([
    [bobPanes, JSON.stringify({ focusedPaneId: 'p1', bindings: { p1: { kind: 'draft', draftId: 'draft-b' } } })],
    [bobSidebar, '{"width":260}'],
    [bobDraft, '{"parts":[{"type":"text","text":"bob"}]}'],
    [`workspace-panes:${spaceId}`, JSON.stringify({ focusedPaneId: 'p1', bindings: { p1: { kind: 'draft', draftId: 'legacy' } } })],
  ])
  let keyScanCount = 0
  globalThis.localStorage = {
    getItem: (k) => entries.get(k) ?? null,
    setItem: (k, v) => entries.set(k, String(v)),
    removeItem: (k) => entries.delete(k),
    key: () => { keyScanCount += 1; return null },
  }
  const locator = { first: () => locator, waitFor: async () => {}, evaluate: async () => true, getByRole: () => locator }
  const page = {
    url: () => 'http://127.0.0.1:5173/',
    locator: () => locator,
    evaluate: (fn, arg) => fn(arg),
  }
  const goto = async () => {
    entries.set(alicePanes, JSON.stringify({ focusedPaneId: 'p1', bindings: { p1: { kind: 'draft', draftId: 'draft-a' } } }))
    entries.set(aliceSidebar, '{"width":280}')
  }
  try {
    const fixture = { space: { id: spaceId } }
    const bound = await bindBlankComposer(page, goto, fixture)
    assert.equal(bound.draftId, 'draft-a')
    assert.equal(bound.scope, `workspace-draft:${JSON.stringify(['user-a', spaceId, 'draft-a'])}`)
    assert.deepEqual(bound.draftKey, { spaceId, draftId: 'draft-a' })

    entries.set(aliceDraft, '{"parts":[{"type":"text","text":"alice"}]}')
    await clearWorkspaceBrowserState(page, fixture)
    assert.equal(keyScanCount, 0)
    assert.equal(entries.has(alicePanes), false)
    assert.equal(entries.has(aliceSidebar), false)
    assert.equal(entries.has(aliceDraft), false)
    assert.equal(entries.has(bobPanes), true)
    assert.equal(entries.has(bobSidebar), true)
    assert.equal(entries.has(bobDraft), true)
    assert.equal(entries.has(`workspace-panes:${spaceId}`), true)
  } finally {
    restoreFetch()
    if (original === undefined) delete globalThis.localStorage
    else globalThis.localStorage = original
  }
})
