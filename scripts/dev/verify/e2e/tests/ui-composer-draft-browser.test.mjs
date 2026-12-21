import assert from 'node:assert/strict'
import { existsSync } from 'node:fs'
import { createRequire } from 'node:module'
import path from 'node:path'
import test from 'node:test'

import { REPO_ROOT } from '../../../lib/repo-root.mjs'
import {
  archiveChatSpace,
  createChatSpace,
  createChatSpaceSession,
} from '../lib/harness.mjs'
import { cid, httpJson, loginStudio } from '../lib/http.mjs'
import {
  bindThreadComposer,
  clearChatSpaceBrowserState,
  expectComposerText,
  expectStorage,
  cleanupChatSpaceFixtureState,
  resolveCatalogTarget,
  resolveSessionPlacement,
} from '../ui/chat-space-helpers.mjs'

function loadPlaywright() {
  const explicit = process.env.E2E_PLAYWRIGHT_MODULE?.trim()
  if (explicit) return { playwright: createRequire(import.meta.url)(path.resolve(explicit)), reason: null }
  try {
    return { playwright: createRequire(path.join(REPO_ROOT, 'client/web/package.json'))('@playwright/test'), reason: null }
  } catch (error) {
    return { playwright: null, reason: `@playwright/test unavailable (${error.code ?? error.message})` }
  }
}

const { playwright, reason: skipReason } = loadPlaywright()

test('loads Playwright from installed Client Web dependencies', {
  skip: !existsSync(path.join(REPO_ROOT, 'client/web/node_modules/@playwright/test')),
}, () => {
  assert.equal(skipReason, null)
  assert.equal(typeof playwright.chromium.launch, 'function')
})

async function createFixture(apiCtx) {
  const target = await resolveCatalogTarget(apiCtx)
  const placement = await resolveSessionPlacement(apiCtx)
  const state = { apiCtx, space: null, sessionId: null, threadId: null }
  try {
    state.space = await createChatSpace(apiCtx, { title: `browser-thread-draft-${cid()}` })
    const created = await createChatSpaceSession(apiCtx, state.space.id, {
      idempotencyKey: cid(),
      title: `Thread draft ${cid()}`,
      environmentId: placement.environmentId,
      cwd: placement.cwd,
      agentId: target.agent.id,
      contents: null,
    })
    state.sessionId = created.sessionId
    state.threadId = created.threadId
    return {
      ...state,
      dispose: () => cleanupChatSpaceFixtureState(state),
    }
  } catch (error) {
    await cleanupChatSpaceFixtureState(state).catch(() => undefined)
    throw error
  }
}

async function seedIdb(page, dbName, threadId, record) {
  await page.evaluate(async ({ name, value }) => {
    const db = await new Promise((resolve, reject) => {
      const request = indexedDB.open(name, 1)
      request.onupgradeneeded = () => request.result.createObjectStore('threadDrafts', { keyPath: 'threadId' })
      request.onsuccess = () => resolve(request.result)
      request.onerror = () => reject(request.error)
    })
    try {
      await new Promise((resolve, reject) => {
        const transaction = db.transaction('threadDrafts', 'readwrite')
        transaction.objectStore('threadDrafts').put(value)
        transaction.oncomplete = resolve
        transaction.onerror = () => reject(transaction.error)
      })
    } finally {
      db.close()
    }
  }, { name: dbName, value: record })
}

const liveUiSkipReason = !process.env.FRONTEND_URL || !process.env.BACKEND_URL
  ? 'set FRONTEND_URL and BACKEND_URL to run the live Studio browser fixture'
  : null

test('Chromium persists drafts for a real bound Thread in the authenticated IndexedDB and clears ChatSpace state by account', {
  skip: skipReason || liveUiSkipReason || false,
}, async (t) => {
  const frontendUrl = (process.env.FRONTEND_URL || 'http://127.0.0.1:5173').replace(/\/$/, '')
  const backendUrl = (process.env.BACKEND_URL || 'http://127.0.0.1:18081').replace(/\/$/, '')
  await loginStudio(backendUrl)
  const apiCtx = {
    call: (method, requestPath, body) => httpJson(backendUrl, method, requestPath, body),
    request: (requestPath, options = {}) => httpJson(
      backendUrl,
      options.method || 'GET',
      requestPath,
      options.body,
      options.timeoutMs,
      options.headers,
    ),
  }
  const fixture = await createFixture(apiCtx)
  t.after(() => fixture.dispose())
  const browser = await playwright.chromium.launch({ headless: true })
  t.after(() => browser.close())
  const page = await browser.newPage()
  const goto = (p) => page.goto(`${frontendUrl}${p}`, { waitUntil: 'domcontentloaded' })
  // A fresh page is unauthenticated; DOMContentLoaded can precede the sign-in form mounting.
  await goto('/')
  const form = page.locator('main.account-gate form.sign-in-form')
  await form.waitFor({ state: 'visible', timeout: 20_000 })
  await form.getByLabel(/^(?:Username|用户名)$/).fill(process.env.E2E_STUDIO_USER || 'kkstudio')
  await form.getByLabel(/^(?:Password|密码)$/).fill(process.env.E2E_STUDIO_PASS || 'kkstudio')
  const [loginResponse] = await Promise.all([
    page.waitForResponse((response) => response.request().method() === 'POST'
      && new URL(response.url()).pathname === '/api/auth/login'),
    form.getByRole('button', { name: /^(?:Sign in|登录)$/ }).click(),
  ])
  assert.ok(loginResponse.ok(), `browser login returned ${loginResponse.status()}`)
  await form.waitFor({ state: 'detached', timeout: 20_000 })
  const userId = await page.evaluate(async () => {
    const response = await fetch('/api/auth/me', { credentials: 'same-origin' })
    if (!response.ok) return null
    return (await response.json()).id
  })
  assert.ok(userId, 'the browser must be authenticated before binding a Thread')

  const spaceId = fixture.space.id
  const bobPanes = `chat-space-panes:${JSON.stringify(['other-account', spaceId])}`
  const bobSidebar = `chat-space-sidebar:${JSON.stringify(['other-account', spaceId])}`
  // Storage without an account scope must be ignored and left untouched.
  const unscopedPanes = `chat-space-panes:${spaceId}`
  await page.evaluate(({ bp, bs, up }) => {
    localStorage.setItem(bp, JSON.stringify({ focusedPaneId: 'p1', bindings: { p1: { kind: 'thread', threadId: 'other' } } }))
    localStorage.setItem(bs, '{"width":260}')
    localStorage.setItem(up, JSON.stringify({ focusedPaneId: 'p1', bindings: { p1: { kind: 'thread', threadId: 'unscoped' } } }))
  }, { bp: bobPanes, bs: bobSidebar, up: unscopedPanes })

  const composer = await bindThreadComposer(page, goto, fixture)
  const threadId = fixture.threadId
  const actualDb = `kk-studio.thread-drafts:${userId}`
  const wrongAccountDb = 'kk-studio.thread-drafts:other-account'
  const unscopedDb = 'kk-studio.thread-drafts'
  const decoy = { threadId, parts: [{ type: 'text', partId: 'decoy', text: 'other-account-secret' }], appliedStopRequestIds: [] }
  await seedIdb(page, wrongAccountDb, threadId, decoy)
  await seedIdb(page, unscopedDb, threadId, decoy)
  await assert.rejects(expectStorage(page, { threadId }, 'other-account-secret', { timeoutMs: 100 }), new RegExp(actualDb.replaceAll('.', '\\.')))

  const draft = `real bound Thread draft ${cid()}`
  await composer.fill(draft)
  await expectStorage(page, { threadId }, draft, { timeoutMs: 5_000 })
  await page.reload({ waitUntil: 'domcontentloaded' })
  // Reload restores the durable draft; bind the same Session before inspecting its composer.
  await page.locator(`[data-tree-row="${fixture.sessionId}"]`).click({ timeout: 15_000 })
  await expectComposerText(page, draft)
  await expectStorage(page, { threadId }, draft, { timeoutMs: 1_000 })

  await composer.fill('')
  await expectStorage(page, { threadId }, null, { timeoutMs: 5_000 })
  await clearChatSpaceBrowserState(page, fixture)
  const left = await page.evaluate(({ bp, bs, up, ap, as }) => ({
    other: [localStorage.getItem(bp), localStorage.getItem(bs)],
    unscoped: localStorage.getItem(up),
    current: [localStorage.getItem(ap), localStorage.getItem(as)],
  }), {
    bp: bobPanes,
    bs: bobSidebar,
    up: unscopedPanes,
    ap: `chat-space-panes:${JSON.stringify([userId, spaceId])}`,
    as: `chat-space-sidebar:${JSON.stringify([userId, spaceId])}`,
  })
  assert.ok(left.other.every((value) => value !== null))
  assert.notEqual(left.unscoped, null)
  assert.deepEqual(left.current, [null, null])
})
