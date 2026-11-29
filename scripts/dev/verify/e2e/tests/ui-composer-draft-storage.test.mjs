import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'

import {
  bindBlankComposer,
  blankDraftScope,
  blankDraftStorageKey,
  clearWorkspaceBrowserState,
  COMPOSER_DRAFT_STORAGE_PREFIX,
  composerDraftStorageKey,
  expectStorage,
  expectThreadDraft,
  SESSION_SEND_STORAGE_PREFIX,
  threadDraftDbName,
  workspacePanesStorageKey,
  workspaceSidebarStorageKey,
} from '../ui/workspace-helpers.mjs'

function createStorageStub(initial = {}) {
  const map = new Map(Object.entries(initial))
  let keyScanCount = 0
  return {
    map,
    get keyScanCount() {
      return keyScanCount
    },
    getItem(key) {
      return map.has(key) ? map.get(key) : null
    },
    setItem(key, value) {
      map.set(key, String(value))
    },
    removeItem(key) {
      map.delete(key)
    },
    get length() {
      return map.size
    },
    key(index) {
      keyScanCount += 1
      return Array.from(map.keys())[index] ?? null
    },
  }
}

function createFakeIndexedDb({ initialDbs = {}, omitDatabasesApi = false } = {}) {
  // dbName -> { version, stores: Map<storeName, Map<key, value>> }
  const dbs = new Map()
  const upgradeAborts = []
  const openedNames = []
  for (const [name, config] of Object.entries(initialDbs)) {
    const stores = new Map()
    for (const [storeName, records] of Object.entries(config.stores ?? {})) {
      stores.set(storeName, new Map(Object.entries(records)))
    }
    dbs.set(name, { version: config.version ?? 1, stores })
  }

  function makeDatabaseHandle(dbName, entry) {
    let closed = false
    return {
      get closed() {
        return closed
      },
      objectStoreNames: {
        contains: (storeName) => entry.stores.has(storeName),
      },
      transaction(storeName, mode) {
        if (!entry.stores.has(storeName)) {
          throw new Error(`NotFoundError: object store ${storeName} not found in ${dbName}`)
        }
        const storeMap = entry.stores.get(storeName)
        const tx = {
          oncomplete: null,
          onerror: null,
          onabort: null,
          objectStore(requestedStore) {
            assert.equal(requestedStore, storeName)
            return {
              get(id) {
                const req = { result: undefined, onsuccess: null, onerror: null }
                queueMicrotask(() => {
                  req.result = storeMap.get(id)
                  req.onsuccess?.()
                })
                return req
              },
              delete(id) {
                assert.equal(mode, 'readwrite')
                storeMap.delete(id)
                queueMicrotask(() => {
                  tx.oncomplete?.()
                })
              },
            }
          },
        }
        return tx
      },
      close() {
        closed = true
      },
    }
  }

  const factory = {
    open(dbName, version) {
      openedNames.push([dbName, version])
      const req = {
        result: null,
        error: null,
        transaction: null,
        onupgradeneeded: null,
        onsuccess: null,
        onerror: null,
      }
      queueMicrotask(() => {
        const existing = dbs.get(dbName)
        if (!existing) {
          let aborted = false
          const emptyEntry = { version: version ?? 1, stores: new Map() }
          req.result = makeDatabaseHandle(dbName, emptyEntry)
          req.transaction = {
            abort() {
              aborted = true
            },
          }
          req.onupgradeneeded?.()
          if (aborted) {
            upgradeAborts.push(dbName)
            req.error = new Error(`AbortError: ${dbName}`)
            req.onerror?.()
            return
          }
          dbs.set(dbName, emptyEntry)
          req.onsuccess?.()
          return
        }
        req.result = makeDatabaseHandle(dbName, existing)
        req.onsuccess?.()
      })
      return req
    },
  }

  if (!omitDatabasesApi) {
    factory.databases = async () => Array.from(dbs.entries()).map(([name, entry]) => ({
      name,
      version: entry.version,
    }))
  }

  return { factory, dbs, openedNames, upgradeAborts }
}

function createFakePage({ currentUrl = 'http://127.0.0.1:5173/chat-spaces/space-1', onGoto } = {}) {
  let url = currentUrl
  const locatorStub = {
    first() {
      return this
    },
    async waitFor() {},
    async evaluate() {
      return true
    },
    getByRole() {
      return this
    },
  }
  return {
    url: () => url,
    isClosed: () => false,
    async goto(nextUrl) {
      url = nextUrl
      await onGoto?.(nextUrl)
    },
    locator() {
      return locatorStub
    },
    async waitForFunction(predicate, input) {
      const ok = await predicate(input)
      assert.equal(ok, true)
      return ok
    },
    async evaluate(fn, arg) {
      return fn(arg)
    },
  }
}

function withGlobals({ localStorage, sessionStorage, indexedDB, authResponder }, fn) {
  const origLocal = globalThis.localStorage
  const origSession = globalThis.sessionStorage
  const origIdb = globalThis.indexedDB
  const origFetch = globalThis.fetch

  if (localStorage !== undefined) globalThis.localStorage = localStorage
  if (sessionStorage !== undefined) globalThis.sessionStorage = sessionStorage
  if (indexedDB !== undefined) globalThis.indexedDB = indexedDB
  if (authResponder !== undefined) {
    globalThis.fetch = async (url, init) => {
      assert.equal(url, '/api/auth/me')
      assert.equal(init?.credentials, 'same-origin')
      return authResponder()
    }
  }

  return Promise.resolve()
    .then(fn)
    .finally(() => {
      if (origLocal === undefined) delete globalThis.localStorage
      else globalThis.localStorage = origLocal
      if (origSession === undefined) delete globalThis.sessionStorage
      else globalThis.sessionStorage = origSession
      if (origIdb === undefined) delete globalThis.indexedDB
      else globalThis.indexedDB = origIdb
      if (origFetch === undefined) delete globalThis.fetch
      else globalThis.fetch = origFetch
    })
}

test('storage key helpers align with production DraftPaneRenderer, ThreadDraftStore, and WorkspaceShell', () => {
  // 测试意图：锁住 E2E helper 构造的所有键名与生产前端源码一致，防止键模板漂移。
  const draftPaneSource = readFileSync(
    new URL('../../../../../frontend/src/features/thread/workspace/DraftPaneRenderer.tsx', import.meta.url),
    'utf8',
  )
  const threadStoreSource = readFileSync(
    new URL('../../../../../frontend/src/features/thread/runtime/state/thread-draft-store.ts', import.meta.url),
    'utf8',
  )
  const panesSource = readFileSync(
    new URL('../../../../../frontend/src/features/workspace/panes/usePaneState.ts', import.meta.url),
    'utf8',
  )
  const shellSource = readFileSync(
    new URL('../../../../../frontend/src/features/workspace/WorkspaceShell.tsx', import.meta.url),
    'utf8',
  )
  const composerMatrixSource = readFileSync(new URL('../ui/composer-matrix.mjs', import.meta.url), 'utf8')

  assert.match(draftPaneSource, /`workspace-draft:\$\{JSON\.stringify\(\[user\?\.id \?\? '', space\.id, target\.draftId\]\)\}`/)
  assert.match(threadStoreSource, /const DB_NAME_PREFIX = 'kk-studio\.thread-drafts:'/)
  assert.match(panesSource, /`workspace-panes:\$\{JSON\.stringify\(\[userId, spaceId\]\)\}`/)
  assert.match(shellSource, /`workspace-sidebar:\$\{JSON\.stringify\(\[userId, space\.id\]\)\}`/)
  assert.doesNotMatch(composerMatrixSource, /workspace-draft:(?!\[)/)

  assert.equal(blankDraftScope('u1', 's1', 'd1'), 'workspace-draft:["u1","s1","d1"]')
  assert.equal(blankDraftStorageKey('u1', 's1', 'd1'), 'kk-studio.composer-draft:workspace-draft:["u1","s1","d1"]')
  assert.equal(composerDraftStorageKey(blankDraftScope('u1', 's1', 'd1')), 'kk-studio.composer-draft:workspace-draft:["u1","s1","d1"]')
  assert.equal(workspacePanesStorageKey('u1', 's1'), 'workspace-panes:["u1","s1"]')
  assert.equal(workspaceSidebarStorageKey('u1', 's1'), 'workspace-sidebar:["u1","s1"]')
  assert.equal(threadDraftDbName('u1'), 'kk-studio.thread-drafts:u1')

  assert.throws(() => composerDraftStorageKey('workspace-draft:d1'), /refusing legacy or malformed/)
})

test('bindBlankComposer reads the authenticated user panes state without scanning other accounts', async () => {
  // 测试意图：即使 localStorage 同空间下存在其他账号和旧键状态，bindBlankComposer 只读取认证用户的 workspace-panes 键并构造三元组 draftKey。
  const spaceId = 'space-1'
  const bobPanesKey = workspacePanesStorageKey('user-b', spaceId)
  const legacyPanesKey = `workspace-panes:${spaceId}`
  const alicePanesKey = workspacePanesStorageKey('user-a', spaceId)

  const localStorage = createStorageStub({
    [bobPanesKey]: JSON.stringify({
      focusedPaneId: 'pane-1',
      bindings: { 'pane-1': { kind: 'draft', draftId: 'bob-draft' } },
    }),
    [legacyPanesKey]: JSON.stringify({
      focusedPaneId: 'pane-1',
      bindings: { 'pane-1': { kind: 'draft', draftId: 'legacy-draft' } },
    }),
    [alicePanesKey]: JSON.stringify({
      focusedPaneId: 'pane-1',
      bindings: { 'pane-1': { kind: 'draft', draftId: 'alice-old-draft' } },
    }),
  })

  const page = createFakePage({
    currentUrl: 'http://127.0.0.1:5173/',
    onGoto: async () => {
      localStorage.setItem(alicePanesKey, JSON.stringify({
        focusedPaneId: 'pane-1',
        bindings: { 'pane-1': { kind: 'draft', draftId: 'alice-fresh-draft' } },
      }))
    },
  })

  await withGlobals({
    localStorage,
    authResponder: () => ({
      ok: true,
      status: 200,
      text: async () => JSON.stringify({ id: 'user-a', username: 'alice', role: 'USER', profile: {} }),
    }),
  }, async () => {
    const fixture = { space: { id: spaceId } }
    const bound = await bindBlankComposer(page, (p) => page.goto(`http://127.0.0.1:5173${p}`), fixture)

    assert.equal(bound.userId, 'user-a')
    assert.equal(bound.spaceId, spaceId)
    assert.equal(bound.draftId, 'alice-fresh-draft')
    assert.equal(bound.scope, 'workspace-draft:["user-a","space-1","alice-fresh-draft"]')
    assert.equal(bound.draftKey, 'kk-studio.composer-draft:workspace-draft:["user-a","space-1","alice-fresh-draft"]')
    assert.deepEqual(fixture.draftScopes, [bound.scope])
    assert.equal(localStorage.keyScanCount, 0, 'must never scan localStorage across accounts')
    assert.ok(localStorage.getItem(bobPanesKey)?.includes('bob-draft'), 'other user panes must remain intact')
    assert.ok(localStorage.getItem(legacyPanesKey)?.includes('legacy-draft'), 'legacy panes key must not be touched')
  })
})

test('expectStorage enforces authenticated user isolation and rejects legacy keys for blank drafts', async () => {
  // 测试意图：空白草稿只有当前认证用户的三元组键记录才可满足断言；他人的草稿、旧键与无记录均不得满足。
  const aliceKey = blankDraftStorageKey('user-a', 'space-1', 'draft-1')
  const bobKey = blankDraftStorageKey('user-b', 'space-1', 'draft-1')
  const legacyKey = `${COMPOSER_DRAFT_STORAGE_PREFIX}workspace-draft:draft-1`
  const validPayload = JSON.stringify({ parts: [{ type: 'text', text: 'secret draft' }] })

  const localStorage = createStorageStub({
    [bobKey]: validPayload,
    [legacyKey]: validPayload,
  })
  let currentUser = 'user-a'
  let authStatus = 200
  const page = createFakePage()

  await withGlobals({
    localStorage,
    authResponder: () => ({
      ok: authStatus === 200,
      status: authStatus,
      text: async () => (authStatus === 200 ? JSON.stringify({ id: currentUser }) : '{}'),
    }),
  }, async () => {
    // 无记录（仅有他人的草稿和旧键）不得满足非空断言。
    await assert.rejects(
      expectStorage(page, { spaceId: 'space-1', draftId: 'draft-1' }, 'secret draft'),
      /localStorage mismatch/,
    )
    await assert.rejects(expectStorage(page, aliceKey, 'secret draft'), /localStorage mismatch/)

    // 传入旧键或他人键必须被直接拒绝，即使它们存在匹配内容。
    await assert.rejects(expectStorage(page, legacyKey, 'secret draft'), /refusing legacy or malformed/)
    await assert.rejects(expectStorage(page, bobKey, 'secret draft'), /user mismatch/)
    await assert.rejects(expectStorage(page, bobKey, null), /user mismatch/)
    await assert.rejects(
      expectStorage(page, { spaceId: 'space-1', draftId: 'draft-1', userId: 'user-b' }, 'secret draft'),
      /user mismatch/,
    )

    // 写入 user-a 的草稿后仅 user-a 可满足，此时期待 null 不得误报通过。
    localStorage.setItem(aliceKey, validPayload)
    await expectStorage(page, aliceKey, 'secret draft')
    await expectStorage(page, { spaceId: 'space-1', draftId: 'draft-1' }, 'secret draft')
    await assert.rejects(expectStorage(page, aliceKey, null), /localStorage mismatch/)

    // 清空 user-a 的草稿后，null 断言通过。
    localStorage.removeItem(aliceKey)
    await expectStorage(page, aliceKey, null)
    await expectStorage(page, { spaceId: 'space-1', draftId: 'draft-1' }, null)

    // 切换到 user-b 时可读写 user-b 自己的草稿。
    currentUser = 'user-b'
    await expectStorage(page, bobKey, 'secret draft')

    // 未认证（401）时必须失败，不得猜用户名。
    authStatus = 401
    await assert.rejects(expectStorage(page, bobKey, 'secret draft'), /GET \/api\/auth\/me/)
  })
})

test('expectStorage and expectThreadDraft open only the current user IDB and do not false-pass on missing records', async () => {
  // 测试意图：Thread 草稿只读当前账户的 kk-studio.thread-drafts:<userId>；他人数据库/旧库与无记录均不得误报通过。
  const threadId = '11111111-1111-4111-8111-111111111111'
  const otherThreadId = '22222222-2222-4222-8222-222222222222'
  const idb = createFakeIndexedDb({
    initialDbs: {
      'kk-studio.thread-drafts': {
        stores: {
          threadDrafts: {
            [threadId]: {
              threadId,
              parts: [{ type: 'text', partId: 'p1', text: 'legacy-draft' }],
              appliedStopRequestIds: [],
            },
          },
        },
      },
      'kk-studio.thread-drafts:user-b': {
        stores: {
          threadDrafts: {
            [threadId]: {
              threadId,
              parts: [{ type: 'text', partId: 'p1', text: 'bob-draft' }],
              appliedStopRequestIds: [],
            },
            [otherThreadId]: {
              threadId: otherThreadId,
              parts: [],
              appliedStopRequestIds: ['stop-1'],
            },
          },
        },
      },
    },
  })

  let currentUser = 'user-a'
  const page = createFakePage()

  await withGlobals({
    indexedDB: idb.factory,
    authResponder: () => ({
      ok: true,
      status: 200,
      text: async () => JSON.stringify({ id: currentUser }),
    }),
  }, async () => {
    // user-a 数据库尚不存在：无论非空还是 null 都不能误报通过，且不能偷偷创建空库。
    await assert.rejects(
      expectStorage(page, { threadId }, 'bob-draft', { timeoutMs: 20 }),
      /kk-studio\.thread-drafts:user-a/,
    )
    await assert.rejects(
      expectStorage(page, { threadId }, null, { timeoutMs: 20 }),
      /kk-studio\.thread-drafts:user-a/,
    )
    await assert.rejects(
      expectStorage(page, { threadId: otherThreadId }, null, { timeoutMs: 20 }),
      /kk-studio\.thread-drafts:user-a/,
    )
    assert.equal(idb.dbs.has('kk-studio.thread-drafts:user-a'), false)
    assert.equal(
      idb.openedNames.some(([name]) => name === 'kk-studio.thread-drafts' || name === 'kk-studio.thread-drafts:user-b'),
      false,
    )

    // 创建 user-a 库但不放当前 threadId 记录：无记录依然不误报。
    idb.dbs.set('kk-studio.thread-drafts:user-a', {
      version: 1,
      stores: new Map([['threadDrafts', new Map()]]),
    })
    await assert.rejects(expectThreadDraft(page, threadId, 'alice-draft', { timeoutMs: 20 }), /was not persisted/)
    await assert.rejects(expectThreadDraft(page, threadId, null, { timeoutMs: 20 }), /was not persisted/)

    // 写入 user-a 的记录后断言成立；写入空 parts（提交清空后）null 断言成立。
    idb.dbs.get('kk-studio.thread-drafts:user-a').stores.get('threadDrafts').set(threadId, {
      threadId,
      parts: [{ type: 'text', partId: 'p-alice', text: 'alice-draft' }],
      appliedStopRequestIds: [],
    })
    await expectStorage(page, { threadId }, 'alice-draft', { timeoutMs: 50 })
    await expectThreadDraft(page, threadId, 'alice-draft', { timeoutMs: 50 })
    await assert.rejects(expectStorage(page, { threadId }, 'bob-draft', { timeoutMs: 20 }), /was not persisted/)

    idb.dbs.get('kk-studio.thread-drafts:user-a').stores.get('threadDrafts').set(threadId, {
      threadId,
      parts: [],
      appliedStopRequestIds: [],
    })
    await expectStorage(page, { threadId }, null, { timeoutMs: 50 })

    // 切换登录为 user-b 后，读取 user-b 的库。
    currentUser = 'user-b'
    await expectStorage(page, { threadId }, 'bob-draft', { timeoutMs: 50 })
    await expectStorage(page, { threadId: otherThreadId }, null, { timeoutMs: 50 })
  })
})

test('expectThreadDraft aborts upgrade if indexedDB.databases is unavailable and DB is missing', async () => {
  // 测试意图：即使运行环境未提供 indexedDB.databases()，探库时触发 onupgradeneeded 也会中止而不创建空数据库。
  const threadId = '11111111-1111-4111-8111-111111111111'
  const idb = createFakeIndexedDb({ omitDatabasesApi: true })
  const page = createFakePage()

  await withGlobals({
    indexedDB: idb.factory,
    authResponder: () => ({
      ok: true,
      status: 200,
      text: async () => JSON.stringify({ id: 'user-a' }),
    }),
  }, async () => {
    await assert.rejects(
      expectStorage(page, { threadId }, 'draft', { timeoutMs: 20 }),
      /kk-studio\.thread-drafts:user-a/,
    )
    assert.deepEqual(idb.upgradeAborts, ['kk-studio.thread-drafts:user-a'])
    assert.equal(idb.dbs.has('kk-studio.thread-drafts:user-a'), false)
  })
})

test('clearWorkspaceBrowserState removes only current user keys and preserves other accounts and legacy keys', async () => {
  // 测试意图：验证清理逻辑只精准移除当前认证用户的本地状态，不扫描存储也不破坏其他账号或旧键记录。
  const spaceId = 'space-1'
  const draftId = 'draft-1'
  const threadId = 'thread-1'
  const aliceScope = blankDraftScope('user-a', spaceId, draftId)
  const bobScope = blankDraftScope('user-b', spaceId, draftId)

  const localStorage = createStorageStub({
    [workspacePanesStorageKey('user-a', spaceId)]: '{"a":1}',
    [workspaceSidebarStorageKey('user-a', spaceId)]: '{"a":1}',
    [composerDraftStorageKey(aliceScope)]: '{"parts":[{"type":"text","text":"a"}]}',
    [`${COMPOSER_DRAFT_STORAGE_PREFIX}${aliceScope}:unknown-uploads`]: '{"uploads":[]}',
    [`${COMPOSER_DRAFT_STORAGE_PREFIX}${JSON.stringify(['user-a', threadId])}:unknown-uploads`]: '{"uploads":[]}',
    [workspacePanesStorageKey('user-b', spaceId)]: '{"b":1}',
    [workspaceSidebarStorageKey('user-b', spaceId)]: '{"b":1}',
    [composerDraftStorageKey(bobScope)]: '{"parts":[{"type":"text","text":"b"}]}',
    [`${COMPOSER_DRAFT_STORAGE_PREFIX}${bobScope}:unknown-uploads`]: '{"uploads":[]}',
    [`${COMPOSER_DRAFT_STORAGE_PREFIX}${JSON.stringify(['user-b', threadId])}:unknown-uploads`]: '{"uploads":[]}',
    [`workspace-panes:${spaceId}`]: '{"legacy":true}',
    [`${COMPOSER_DRAFT_STORAGE_PREFIX}workspace-draft:${draftId}`]: '{"legacy":true}',
  })
  const sessionStorage = createStorageStub({
    [`${SESSION_SEND_STORAGE_PREFIX}${aliceScope}`]: '{"key":"k1"}',
    [`${SESSION_SEND_STORAGE_PREFIX}${bobScope}`]: '{"key":"k2"}',
  })
  const idb = createFakeIndexedDb({
    initialDbs: {
      'kk-studio.thread-drafts:user-a': {
        stores: {
          threadDrafts: {
            [threadId]: { threadId, parts: [{ type: 'text', partId: 'p1', text: 'a' }], appliedStopRequestIds: [] },
            'other-thread': { threadId: 'other-thread', parts: [{ type: 'text', partId: 'p2', text: 'keep' }], appliedStopRequestIds: [] },
          },
        },
      },
      'kk-studio.thread-drafts:user-b': {
        stores: {
          threadDrafts: {
            [threadId]: { threadId, parts: [{ type: 'text', partId: 'p1', text: 'b' }], appliedStopRequestIds: [] },
          },
        },
      },
      'kk-studio.thread-drafts': {
        stores: {
          threadDrafts: {
            [threadId]: { threadId, parts: [{ type: 'text', partId: 'p1', text: 'legacy' }], appliedStopRequestIds: [] },
          },
        },
      },
    },
  })

  let authOk = true
  const page = createFakePage()

  await withGlobals({
    localStorage,
    sessionStorage,
    indexedDB: idb.factory,
    authResponder: () => ({
      ok: authOk,
      status: authOk ? 200 : 401,
      text: async () => (authOk ? JSON.stringify({ id: 'user-a' }) : '{}'),
    }),
  }, async () => {
    await clearWorkspaceBrowserState(page, {
      space: { id: spaceId },
      draftScopes: [aliceScope],
      threadId,
    })

    assert.equal(localStorage.keyScanCount, 0, 'cleanup must never iterate over other accounts keys')
    assert.equal(localStorage.getItem(workspacePanesStorageKey('user-a', spaceId)), null)
    assert.equal(localStorage.getItem(workspaceSidebarStorageKey('user-a', spaceId)), null)
    assert.equal(localStorage.getItem(composerDraftStorageKey(aliceScope)), null)
    assert.equal(localStorage.getItem(`${COMPOSER_DRAFT_STORAGE_PREFIX}${aliceScope}:unknown-uploads`), null)
    assert.equal(localStorage.getItem(`${COMPOSER_DRAFT_STORAGE_PREFIX}${JSON.stringify(['user-a', threadId])}:unknown-uploads`), null)
    assert.equal(sessionStorage.getItem(`${SESSION_SEND_STORAGE_PREFIX}${aliceScope}`), null)

    const aliceThreads = idb.dbs.get('kk-studio.thread-drafts:user-a').stores.get('threadDrafts')
    assert.equal(aliceThreads.has(threadId), false)
    assert.equal(aliceThreads.has('other-thread'), true, 'unrelated thread in same user DB must remain untouched')

    // 其他账户与旧键数据保持原样。
    assert.equal(localStorage.getItem(workspacePanesStorageKey('user-b', spaceId)), '{"b":1}')
    assert.equal(localStorage.getItem(workspaceSidebarStorageKey('user-b', spaceId)), '{"b":1}')
    assert.equal(localStorage.getItem(composerDraftStorageKey(bobScope)), '{"parts":[{"type":"text","text":"b"}]}')
    assert.equal(localStorage.getItem(`${COMPOSER_DRAFT_STORAGE_PREFIX}${bobScope}:unknown-uploads`), '{"uploads":[]}')
    assert.equal(localStorage.getItem(`${COMPOSER_DRAFT_STORAGE_PREFIX}${JSON.stringify(['user-b', threadId])}:unknown-uploads`), '{"uploads":[]}')
    assert.equal(sessionStorage.getItem(`${SESSION_SEND_STORAGE_PREFIX}${bobScope}`), '{"key":"k2"}')
    assert.equal(localStorage.getItem(`workspace-panes:${spaceId}`), '{"legacy":true}')
    assert.equal(localStorage.getItem(`${COMPOSER_DRAFT_STORAGE_PREFIX}workspace-draft:${draftId}`), '{"legacy":true}')
    assert.equal(idb.dbs.get('kk-studio.thread-drafts:user-b').stores.get('threadDrafts').has(threadId), true)
    assert.equal(idb.dbs.get('kk-studio.thread-drafts').stores.get('threadDrafts').has(threadId), true)

    // 拒绝旧 scope 与他人 scope。
    await assert.rejects(
      clearWorkspaceBrowserState(page, { space: { id: spaceId }, draftScopes: [`workspace-draft:${draftId}`] }),
      /refusing legacy or malformed/,
    )
    await assert.rejects(
      clearWorkspaceBrowserState(page, { space: { id: spaceId }, draftScopes: [bobScope] }),
      /user mismatch/,
    )

    // 未认证时显式失败。
    authOk = false
    await assert.rejects(
      clearWorkspaceBrowserState(page, { space: { id: spaceId } }),
      /GET \/api\/auth\/me/,
    )
  })
})
