import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { createRequire } from 'node:module'
import path from 'node:path'
import test from 'node:test'

import { REPO_ROOT } from '../../../lib/repo-root.mjs'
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

function loadPlaywright() {
  const explicit = process.env.E2E_PLAYWRIGHT_MODULE?.trim()
  if (explicit) {
    const req = createRequire(import.meta.url)
    return { playwright: req(path.resolve(explicit)), reason: null }
  }
  try {
    const req = createRequire(path.join(REPO_ROOT, 'frontend/package.json'))
    return { playwright: req('@playwright/test'), reason: null }
  } catch (error) {
    return {
      playwright: null,
      reason: `@playwright/test is not installed under frontend/node_modules and E2E_PLAYWRIGHT_MODULE is unset (${error.code ?? error.message})`,
    }
  }
}

const { playwright, reason: skipReason } = loadPlaywright()

function parseCookies(cookieHeader) {
  const map = new Map()
  for (const part of String(cookieHeader || '').split(';')) {
    const idx = part.indexOf('=')
    if (idx <= 0) continue
    const key = part.slice(0, idx).trim()
    const value = part.slice(idx + 1).trim()
    map.set(key, decodeURIComponent(value))
  }
  return map
}

async function startAuthStorageFixtureServer() {
  let issuedDraftSeq = 0
  const server = createServer((req, res) => {
    const url = new URL(req.url || '/', 'http://127.0.0.1')
    const cookies = parseCookies(req.headers.cookie)
    const userId = cookies.get('kk_fixture_user') || null

    if (url.pathname === '/fixture/sign-in') {
      const nextUser = url.searchParams.get('userId') || ''
      if (!nextUser) {
        res.writeHead(200, {
          'Set-Cookie': 'kk_fixture_user=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax',
          'Content-Type': 'text/plain',
        })
        res.end('signed-out')
        return
      }
      res.writeHead(200, {
        'Set-Cookie': `kk_fixture_user=${encodeURIComponent(nextUser)}; Path=/; HttpOnly; SameSite=Lax`,
        'Content-Type': 'text/plain',
      })
      res.end(nextUser)
      return
    }

    if (url.pathname === '/api/auth/me') {
      if (!userId) {
        res.writeHead(401, { 'Content-Type': 'application/json' })
        res.end(JSON.stringify({ code: 'unauthorized', reason: 'NOT_AUTHENTICATED' }))
        return
      }
      res.writeHead(200, { 'Content-Type': 'application/json' })
      res.end(JSON.stringify({ id: userId, username: userId, role: 'USER', profile: {} }))
      return
    }

    const spaceMatch = url.pathname.match(/^\/chat-spaces\/([^/]+)$/)
    if (spaceMatch) {
      const spaceId = decodeURIComponent(spaceMatch[1])
      issuedDraftSeq += 1
      const draftId = `draft-${userId || 'anon'}-${issuedDraftSeq}`
      const panesKey = userId ? workspacePanesStorageKey(userId, spaceId) : null
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' })
      res.end(`<!doctype html>
<html>
  <body>
    <main class="workspace-shell">
      <div data-pane-active="true" data-pane-id="pane-1">
        <div class="composer-editor" role="textbox" aria-label="Send a message to AI" contenteditable="true"></div>
      </div>
    </main>
    <script>
      const panesKey = ${JSON.stringify(panesKey)};
      const draftId = ${JSON.stringify(draftId)};
      if (panesKey && !localStorage.getItem(panesKey)) {
        localStorage.setItem(panesKey, JSON.stringify({
          version: 1,
          layout: { paneId: 'pane-1' },
          focusedPaneId: 'pane-1',
          bindings: { 'pane-1': { kind: 'draft', draftId } },
        }));
      }
    </script>
  </body>
</html>`)
      return
    }

    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' })
    res.end('<!doctype html><html><body><div id="home">ok</div></body></html>')
  })

  await new Promise((resolve, reject) => {
    server.once('error', reject)
    server.listen(0, '127.0.0.1', resolve)
  })
  const address = server.address()
  return {
    baseUrl: `http://127.0.0.1:${address.port}`,
    close: () => new Promise((resolve, reject) => server.close((err) => (err ? reject(err) : resolve()))),
  }
}

async function seedIndexedDbRecord(page, dbName, threadId, record) {
  await page.evaluate(async ({ targetDb, id, value }) => {
    const db = await new Promise((resolve, reject) => {
      const req = indexedDB.open(targetDb, 1)
      req.onupgradeneeded = () => {
        if (!req.result.objectStoreNames.contains('threadDrafts')) {
          req.result.createObjectStore('threadDrafts', { keyPath: 'threadId' })
        }
      }
      req.onsuccess = () => resolve(req.result)
      req.onerror = () => reject(req.error)
    })
    try {
      await new Promise((resolve, reject) => {
        const tx = db.transaction('threadDrafts', 'readwrite')
        const store = tx.objectStore('threadDrafts')
        if (value === null) {
          store.delete(id)
        } else {
          store.put(value)
        }
        tx.oncomplete = () => resolve()
        tx.onerror = () => reject(tx.error)
        tx.onabort = () => reject(tx.error)
      })
    } finally {
      db.close()
    }
  }, { targetDb: dbName, id: threadId, value: record })
}

test('Chromium browser storage fixture enforces authenticated user isolation, cleanup, and missing-record safety', {
  skip: skipReason || false,
}, async (t) => {
  const fixtureServer = await startAuthStorageFixtureServer()
  t.after(() => fixtureServer.close())

  const browser = await playwright.chromium.launch({ headless: true })
  t.after(() => browser.close())

  const context = await browser.newContext()
  const page = await context.newPage()
  const goto = async (routePath) => {
    await page.goto(`${fixtureServer.baseUrl}${routePath}`, { waitUntil: 'domcontentloaded' })
  }
  const signInAs = async (userId) => {
    await page.evaluate(async (id) => {
      const response = await fetch(`/fixture/sign-in?userId=${encodeURIComponent(id)}`, {
        credentials: 'same-origin',
      })
      if (!response.ok) throw new Error(`sign-in failed: ${response.status}`)
    }, userId)
  }

  await goto('/')
  await signInAs('user-alice')

  // 1. 预先写入其他账号与旧键的 workspace-panes 干扰数据，验证 bindBlankComposer 只绑定认证用户。
  const spaceId = 'space-1'
  const bobPanesKey = workspacePanesStorageKey('user-bob', spaceId)
  const bobSidebarKey = workspaceSidebarStorageKey('user-bob', spaceId)
  const legacyPanesKey = `workspace-panes:${spaceId}`
  await page.evaluate(({ bobKey, bobSide, legacyKey }) => {
    localStorage.setItem(bobKey, JSON.stringify({
      version: 1,
      layout: { paneId: 'pane-1' },
      focusedPaneId: 'pane-1',
      bindings: { 'pane-1': { kind: 'draft', draftId: 'bob-foreign-draft' } },
    }))
    localStorage.setItem(bobSide, JSON.stringify({ width: 280, expanded: [] }))
    localStorage.setItem(legacyKey, JSON.stringify({
      version: 1,
      layout: { paneId: 'pane-1' },
      focusedPaneId: 'pane-1',
      bindings: { 'pane-1': { kind: 'draft', draftId: 'legacy-foreign-draft' } },
    }))
  }, { bobKey: bobPanesKey, bobSide: bobSidebarKey, legacyKey: legacyPanesKey })

  const fixture = { space: { id: spaceId } }
  const bound = await bindBlankComposer(page, goto, fixture)
  assert.equal(bound.userId, 'user-alice')
  assert.match(bound.draftId, /^draft-user-alice-/)
  assert.equal(bound.scope, blankDraftScope('user-alice', spaceId, bound.draftId))
  assert.equal(bound.draftKey, blankDraftStorageKey('user-alice', spaceId, bound.draftId))

  // 2. 空白草稿隔离：仅写入 bob 与旧键不能满足 alice 断言；写入 alice 后可跨 reload 验证并清零。
  const bobDraftKey = blankDraftStorageKey('user-bob', spaceId, bound.draftId)
  const bobScope = blankDraftScope('user-bob', spaceId, bound.draftId)
  const legacyDraftKey = `${COMPOSER_DRAFT_STORAGE_PREFIX}workspace-draft:${bound.draftId}`
  const draftText = '  alice blank draft\nline 2  '
  await page.evaluate(({ bKey, bScope, lKey, text }) => {
    const payload = JSON.stringify({ parts: [{ type: 'text', text }] })
    localStorage.setItem(bKey, payload)
    localStorage.setItem(`${bKey}:unknown-uploads`, '{"uploads":[]}')
    sessionStorage.setItem(`kk-studio.session-send:${bScope}`, '{"key":"bob"}')
    localStorage.setItem(lKey, payload)
  }, { bKey: bobDraftKey, bScope: bobScope, lKey: legacyDraftKey, text: draftText })

  await assert.rejects(
    expectStorage(page, bound.draftKey, draftText, { timeoutMs: 120 }),
    /localStorage mismatch/,
  )
  await assert.rejects(
    expectStorage(page, legacyDraftKey, draftText, { timeoutMs: 120 }),
    /refusing legacy or malformed/,
  )
  await assert.rejects(
    expectStorage(page, bobDraftKey, draftText, { timeoutMs: 120 }),
    /user mismatch/,
  )

  await page.evaluate(({ aKey, aScope, text }) => {
    localStorage.setItem(aKey, JSON.stringify({ parts: [{ type: 'text', text }] }))
    localStorage.setItem(`${aKey}:unknown-uploads`, '{"uploads":[]}')
    localStorage.setItem(
      `workspace-sidebar:${JSON.stringify(['user-alice', 'space-1'])}`,
      JSON.stringify({ width: 260, expanded: [] }),
    )
    sessionStorage.setItem(`kk-studio.session-send:${aScope}`, '{"key":"alice"}')
  }, { aKey: bound.draftKey, aScope: bound.scope, text: draftText })

  await expectStorage(page, bound.draftKey, draftText, { timeoutMs: 500 })
  await page.reload({ waitUntil: 'domcontentloaded' })
  await expectStorage(page, bound.draftKey, draftText, { timeoutMs: 500 })
  await expectStorage(page, { spaceId, draftId: bound.draftId }, draftText, { timeoutMs: 500 })

  // alice 未清空时期待 null 不误报；清空 alice 后 null 通过。
  await assert.rejects(expectStorage(page, bound.draftKey, null, { timeoutMs: 120 }), /localStorage mismatch/)
  await page.evaluate((aKey) => localStorage.removeItem(aKey), bound.draftKey)
  await expectStorage(page, bound.draftKey, null, { timeoutMs: 500 })

  // 3. Thread IDB 真实浏览器隔离：无 alice 库时不得创建空库，bob 与旧库不能满足，alice 写入与清空均真实有效。
  const threadId = '11111111-1111-4111-8111-111111111111'
  await seedIndexedDbRecord(page, 'kk-studio.thread-drafts', threadId, {
    threadId,
    parts: [{ type: 'text', partId: 'p-legacy', text: 'bob-or-legacy' }],
    appliedStopRequestIds: [],
  })
  await seedIndexedDbRecord(page, threadDraftDbName('user-bob'), threadId, {
    threadId,
    parts: [{ type: 'text', partId: 'p-bob', text: 'bob-only-draft' }],
    appliedStopRequestIds: [],
  })

  await assert.rejects(
    expectStorage(page, { threadId }, 'bob-only-draft', { timeoutMs: 120 }),
    /kk-studio\.thread-drafts:user-alice/,
  )
  await assert.rejects(
    expectStorage(page, { threadId }, null, { timeoutMs: 120 }),
    /kk-studio\.thread-drafts:user-alice/,
  )
  const dbNamesAfterMiss = await page.evaluate(async () => (await indexedDB.databases()).map((d) => d.name))
  assert.equal(
    dbNamesAfterMiss.includes(threadDraftDbName('user-alice')),
    false,
    'probing a missing thread draft DB must not create an empty database in Chromium',
  )

  await seedIndexedDbRecord(page, threadDraftDbName('user-alice'), threadId, {
    threadId,
    parts: [{ type: 'text', partId: 'p-alice', text: 'alice-thread-draft' }],
    appliedStopRequestIds: [],
  })
  await expectStorage(page, { threadId }, 'alice-thread-draft', { timeoutMs: 500 })
  await expectThreadDraft(page, threadId, 'alice-thread-draft', { timeoutMs: 500 })
  await assert.rejects(
    expectStorage(page, { threadId }, 'bob-only-draft', { timeoutMs: 120 }),
    /kk-studio\.thread-drafts:user-alice/,
  )

  await seedIndexedDbRecord(page, threadDraftDbName('user-alice'), threadId, {
    threadId,
    parts: [],
    appliedStopRequestIds: ['stop-1'],
  })
  await expectStorage(page, { threadId }, null, { timeoutMs: 500 })

  // 真实 Cookie 切换用户后，自动切到 bob 的 IDB。
  await signInAs('user-bob')
  await expectStorage(page, { threadId }, 'bob-only-draft', { timeoutMs: 500 })
  await signInAs('user-alice')

  // 4. clearWorkspaceBrowserState 精准清理 alice 状态并完好保留 bob 与旧键。
  await seedIndexedDbRecord(page, threadDraftDbName('user-alice'), threadId, {
    threadId,
    parts: [{ type: 'text', partId: 'p-alice-2', text: 'to-be-cleared' }],
    appliedStopRequestIds: [],
  })
  await page.evaluate(({ aKey, tKey }) => {
    localStorage.setItem(aKey, JSON.stringify({ parts: [{ type: 'text', text: 'clear-me' }] }))
    localStorage.setItem(tKey, '{"uploads":[]}')
  }, {
    aKey: bound.draftKey,
    tKey: `${COMPOSER_DRAFT_STORAGE_PREFIX}${JSON.stringify(['user-alice', threadId])}:unknown-uploads`,
  })

  fixture.threadId = threadId
  await clearWorkspaceBrowserState(page, fixture)

  const snapshotAfterCleanup = await page.evaluate(async ({
    alicePanes,
    aliceSidebar,
    aliceDraft,
    aliceUploads,
    aliceThreadUploads,
    aliceSend,
    bobPanes,
    bobSidebar,
    bobDraft,
    bobUploads,
    bobSend,
    legacyPanes,
    legacyDraft,
    aliceDbName,
    bobDbName,
    id,
  }) => {
    const readRecord = async (dbName) => {
      const db = await new Promise((resolve, reject) => {
        const req = indexedDB.open(dbName, 1)
        req.onsuccess = () => resolve(req.result)
        req.onerror = () => reject(req.error)
      })
      try {
        return await new Promise((resolve, reject) => {
          const req = db.transaction('threadDrafts', 'readonly').objectStore('threadDrafts').get(id)
          req.onsuccess = () => resolve(req.result ?? null)
          req.onerror = () => reject(req.error)
        })
      } finally {
        db.close()
      }
    }
    return {
      aliceLocal: [
        localStorage.getItem(alicePanes),
        localStorage.getItem(aliceSidebar),
        localStorage.getItem(aliceDraft),
        localStorage.getItem(aliceUploads),
        localStorage.getItem(aliceThreadUploads),
      ],
      aliceSession: sessionStorage.getItem(aliceSend),
      bobLocal: [
        localStorage.getItem(bobPanes),
        localStorage.getItem(bobSidebar),
        localStorage.getItem(bobDraft),
        localStorage.getItem(bobUploads),
      ],
      bobSession: sessionStorage.getItem(bobSend),
      legacyLocal: [
        localStorage.getItem(legacyPanes),
        localStorage.getItem(legacyDraft),
      ],
      aliceIdbRecord: await readRecord(aliceDbName),
      bobIdbRecord: await readRecord(bobDbName),
    }
  }, {
    alicePanes: workspacePanesStorageKey('user-alice', spaceId),
    aliceSidebar: workspaceSidebarStorageKey('user-alice', spaceId),
    aliceDraft: composerDraftStorageKey(bound.scope),
    aliceUploads: `${COMPOSER_DRAFT_STORAGE_PREFIX}${bound.scope}:unknown-uploads`,
    aliceThreadUploads: `${COMPOSER_DRAFT_STORAGE_PREFIX}${JSON.stringify(['user-alice', threadId])}:unknown-uploads`,
    aliceSend: `${SESSION_SEND_STORAGE_PREFIX}${bound.scope}`,
    bobPanes: bobPanesKey,
    bobSidebar: bobSidebarKey,
    bobDraft: bobDraftKey,
    bobUploads: `${bobDraftKey}:unknown-uploads`,
    bobSend: `${SESSION_SEND_STORAGE_PREFIX}${bobScope}`,
    legacyPanes: legacyPanesKey,
    legacyDraft: legacyDraftKey,
    aliceDbName: threadDraftDbName('user-alice'),
    bobDbName: threadDraftDbName('user-bob'),
    id: threadId,
  })

  assert.deepEqual(snapshotAfterCleanup.aliceLocal, [null, null, null, null, null])
  assert.equal(snapshotAfterCleanup.aliceSession, null)
  assert.equal(snapshotAfterCleanup.aliceIdbRecord, null)
  assert.ok(snapshotAfterCleanup.bobLocal.every((value) => value !== null), 'bob localStorage must survive cleanup')
  assert.equal(snapshotAfterCleanup.bobSession, '{"key":"bob"}')
  assert.equal(snapshotAfterCleanup.bobIdbRecord?.parts?.[0]?.text, 'bob-only-draft')
  assert.ok(snapshotAfterCleanup.legacyLocal.every((value) => value !== null), 'legacy keys must not be scanned/removed')
})
