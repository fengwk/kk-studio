import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { createRequire } from 'node:module'
import path from 'node:path'
import test from 'node:test'

import { REPO_ROOT } from '../../../lib/repo-root.mjs'
import {
  bindBlankComposer,
  clearWorkspaceBrowserState,
  expectStorage,
} from '../ui/workspace-helpers.mjs'

function loadPlaywright() {
  const explicit = process.env.E2E_PLAYWRIGHT_MODULE?.trim()
  if (explicit) return { playwright: createRequire(import.meta.url)(path.resolve(explicit)), reason: null }
  try {
    return { playwright: createRequire(path.join(REPO_ROOT, 'frontend/package.json'))('@playwright/test'), reason: null }
  } catch (error) {
    return { playwright: null, reason: `@playwright/test unavailable (${error.code ?? error.message})` }
  }
}

const { playwright, reason: skipReason } = loadPlaywright()

async function startFixtureServer() {
  let seq = 0
  const server = createServer((req, res) => {
    const url = new URL(req.url || '/', 'http://127.0.0.1')
    const match = String(req.headers.cookie || '').match(/(?:^|;\s*)kk_user=([^;]+)/)
    const userId = match ? decodeURIComponent(match[1]) : null
    if (url.pathname === '/fixture/sign-in') {
      const next = url.searchParams.get('userId') || ''
      res.writeHead(200, { 'Set-Cookie': `kk_user=${encodeURIComponent(next)}; Path=/; HttpOnly` })
      return res.end(next)
    }
    if (url.pathname === '/api/auth/me') {
      res.writeHead(userId ? 200 : 401, { 'Content-Type': 'application/json' })
      return res.end(JSON.stringify(userId ? { id: userId, username: userId, role: 'USER', profile: {} } : {}))
    }
    const spaceMatch = url.pathname.match(/^\/chat-spaces\/([^/]+)$/)
    if (spaceMatch && userId) {
      const spaceId = decodeURIComponent(spaceMatch[1])
      const panesKey = `workspace-panes:${JSON.stringify([userId, spaceId])}`
      const draftId = `draft-${userId}-${++seq}`
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' })
      return res.end(`<!doctype html><html><body>
        <main class="workspace-shell"><div data-pane-active="true">
          <div class="composer-editor" role="textbox" aria-label="Send a message to AI" contenteditable="true"></div>
        </div></main>
        <script>
          if (!localStorage.getItem(${JSON.stringify(panesKey)})) {
            localStorage.setItem(${JSON.stringify(panesKey)}, ${JSON.stringify(JSON.stringify({
              focusedPaneId: 'p1', bindings: { p1: { kind: 'draft', draftId } },
            }))});
          }
        </script></body></html>`)
    }
    res.writeHead(200, { 'Content-Type': 'text/html' }).end('<!doctype html><html><body>ok</body></html>')
  })
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  return {
    baseUrl: `http://127.0.0.1:${server.address().port}`,
    close: () => new Promise((resolve, reject) => server.close((err) => (err ? reject(err) : resolve()))),
  }
}

async function seedIdb(page, dbName, threadId, record) {
  await page.evaluate(async ({ dbName: name, id, value }) => {
    const db = await new Promise((resolve, reject) => {
      const req = indexedDB.open(name, 1)
      req.onupgradeneeded = () => req.result.createObjectStore('threadDrafts', { keyPath: 'threadId' })
      req.onsuccess = () => resolve(req.result)
      req.onerror = () => reject(req.error)
    })
    try {
      await new Promise((resolve, reject) => {
        const tx = db.transaction('threadDrafts', 'readwrite')
        tx.objectStore('threadDrafts').put(value)
        tx.oncomplete = () => resolve()
        tx.onerror = () => reject(tx.error)
      })
    } finally {
      db.close()
    }
  }, { dbName, id: threadId, value: record })
}

test('Chromium browser fixture verifies per-user blank/thread draft isolation and cleanup', {
  skip: skipReason || false,
}, async (t) => {
  const server = await startFixtureServer()
  t.after(() => server.close())
  const browser = await playwright.chromium.launch({ headless: true })
  t.after(() => browser.close())
  const page = await browser.newPage()
  const goto = (p) => page.goto(`${server.baseUrl}${p}`, { waitUntil: 'domcontentloaded' })
  const signInAs = (id) => page.evaluate((u) => fetch(`/fixture/sign-in?userId=${encodeURIComponent(u)}`), id)

  await goto('/')
  await signInAs('user-alice')

  const spaceId = 'space-1'
  const bobPanes = `workspace-panes:${JSON.stringify(['user-bob', spaceId])}`
  const bobSidebar = `workspace-sidebar:${JSON.stringify(['user-bob', spaceId])}`
  const legacyPanes = `workspace-panes:${spaceId}`
  await page.evaluate(({ bp, bs, lp }) => {
    localStorage.setItem(bp, JSON.stringify({ focusedPaneId: 'p1', bindings: { p1: { kind: 'draft', draftId: 'bob-d' } } }))
    localStorage.setItem(bs, '{"width":260}')
    localStorage.setItem(lp, JSON.stringify({ focusedPaneId: 'p1', bindings: { p1: { kind: 'draft', draftId: 'legacy-d' } } }))
  }, { bp: bobPanes, bs: bobSidebar, lp: legacyPanes })

  const fixture = { space: { id: spaceId } }
  const bound = await bindBlankComposer(page, goto, fixture)
  assert.match(bound.draftId, /^draft-user-alice-/)
  assert.deepEqual(bound.draftKey, { spaceId, draftId: bound.draftId })

  const aliceDraftKey = `kk-studio.composer-draft:${bound.scope}`
  const bobDraftKey = `kk-studio.composer-draft:workspace-draft:${JSON.stringify(['user-bob', spaceId, bound.draftId])}`
  const legacyDraftKey = `kk-studio.composer-draft:workspace-draft:${bound.draftId}`
  await page.evaluate(({ bk, lk }) => {
    const raw = JSON.stringify({ parts: [{ type: 'text', text: 'secret' }] })
    localStorage.setItem(bk, raw)
    localStorage.setItem(lk, raw)
  }, { bk: bobDraftKey, lk: legacyDraftKey })

  await assert.rejects(expectStorage(page, bound.draftKey, 'secret', { timeoutMs: 100 }), /localStorage mismatch/)
  await assert.rejects(expectStorage(page, aliceDraftKey, 'secret', { timeoutMs: 100 }), /expectStorage requires/)
  await page.evaluate((ak) => localStorage.setItem(ak, JSON.stringify({ parts: [{ type: 'text', text: 'secret' }] })), aliceDraftKey)
  await expectStorage(page, bound.draftKey, 'secret', { timeoutMs: 500 })
  await page.reload({ waitUntil: 'domcontentloaded' })
  await expectStorage(page, bound.draftKey, 'secret', { timeoutMs: 500 })
  await assert.rejects(expectStorage(page, bound.draftKey, null, { timeoutMs: 100 }), /localStorage mismatch/)

  const threadId = '11111111-1111-4111-8111-111111111111'
  await seedIdb(page, 'kk-studio.thread-drafts', threadId, { threadId, parts: [{ type: 'text', partId: 'p', text: 'bob-secret' }], appliedStopRequestIds: [] })
  await seedIdb(page, 'kk-studio.thread-drafts:user-bob', threadId, { threadId, parts: [{ type: 'text', partId: 'p', text: 'bob-secret' }], appliedStopRequestIds: [] })

  await assert.rejects(expectStorage(page, { threadId }, 'bob-secret', { timeoutMs: 100 }), /kk-studio\.thread-drafts:user-alice/)
  await assert.rejects(expectStorage(page, { threadId }, null, { timeoutMs: 100 }), /kk-studio\.thread-drafts:user-alice/)
  const dbs = await page.evaluate(async () => (await indexedDB.databases()).map((d) => d.name))
  assert.equal(dbs.includes('kk-studio.thread-drafts:user-alice'), false)

  await seedIdb(page, 'kk-studio.thread-drafts:user-alice', threadId, { threadId, parts: [{ type: 'text', partId: 'p', text: 'alice-secret' }], appliedStopRequestIds: [] })
  await expectStorage(page, { threadId }, 'alice-secret', { timeoutMs: 500 })
  await seedIdb(page, 'kk-studio.thread-drafts:user-alice', threadId, { threadId, parts: [], appliedStopRequestIds: [] })
  await expectStorage(page, { threadId }, null, { timeoutMs: 500 })
  await signInAs('user-bob')
  await expectStorage(page, { threadId }, 'bob-secret', { timeoutMs: 500 })

  await signInAs('user-alice')
  await clearWorkspaceBrowserState(page, fixture)
  const left = await page.evaluate(({ ap, as, ad, bp, bs, bd, lp, ld }) => ({
    alice: [localStorage.getItem(ap), localStorage.getItem(as), localStorage.getItem(ad)],
    bob: [localStorage.getItem(bp), localStorage.getItem(bs), localStorage.getItem(bd)],
    legacy: [localStorage.getItem(lp), localStorage.getItem(ld)],
  }), {
    ap: `workspace-panes:${JSON.stringify(['user-alice', spaceId])}`,
    as: `workspace-sidebar:${JSON.stringify(['user-alice', spaceId])}`,
    ad: aliceDraftKey,
    bp: bobPanes,
    bs: bobSidebar,
    bd: bobDraftKey,
    lp: legacyPanes,
    ld: legacyDraftKey,
  })
  assert.deepEqual(left.alice, [null, null, null])
  assert.ok(left.bob.every((v) => v !== null))
  assert.ok(left.legacy.every((v) => v !== null))
})
