import assert from 'node:assert/strict'
import test from 'node:test'

import { archiveChatSpace, deleteChatSpaceSession } from '../lib/harness.mjs'
import { cid } from '../lib/http.mjs'
import * as uiSmoke from '../ui-smoke.mjs'

test('deleteChatSpaceSession removes from the observed group and confirms permanent deletion', async () => {
  const spaceId = '101'
  const sessionId = '102'
  const groupId = '9007199254740993'
  const confirmation = cid()
  const base = `/api/chat-spaces/${spaceId}`
  const trash = `${base}/trash/${sessionId}`
  for (const [group, expectedGroup] of [[{}, 'root'], [{ groupId }, groupId]]) {
    const calls = []
    await deleteChatSpaceSession({
      async call(method, path) {
        calls.push([method, path])
        if (method === 'GET') return { status: 200, json: { groups: [], sessions: [{ id: sessionId, ...group }] } }
        if (method === 'POST') return { status: 200, json: { confirmation } }
        return { status: 204 }
      },
      async request(path, options) {
        calls.push([options.method, path, options.headers])
        return { status: 204 }
      },
    }, spaceId, sessionId)
    assert.deepEqual(calls, [
      ['GET', `${base}/tree`],
      ['DELETE', `${base}/sessions/${sessionId}?expectedGroupId=${expectedGroup}`],
      ['POST', `${trash}/delete-confirmation`],
      ['DELETE', trash, { 'Trash-Confirmation': confirmation }],
    ])
  }
})

test('deleteChatSpaceSession surfaces rejection and never retries or deletes without a valid confirmation', async () => {
  const spaceId = '101'
  const sessionId = '102'
  for (const [failure, methods, error] of [
    ['remove', ['GET', 'DELETE'], /remove session failed: HTTP 409/],
    ['preview', ['GET', 'DELETE', 'POST'], /prepare trash delete failed: HTTP 409/],
    ['token', ['GET', 'DELETE', 'POST'], /canonical UUID trash confirmation/],
    ['delete', ['GET', 'DELETE', 'POST', 'DELETE'], /delete trash session failed: HTTP 409/],
  ]) {
    const calls = []
    const ctx = {
      async call(method) {
        calls.push(method)
        if (method === 'GET') return { status: 200, json: { groups: [], sessions: [{ id: sessionId }] } }
        if (method === 'DELETE') return { status: failure === 'remove' ? 409 : 204 }
        return { status: failure === 'preview' ? 409 : 200, json: { confirmation: failure === 'token' ? '1' : cid() } }
      },
      async request(_path, { method }) {
        calls.push(method)
        return { status: 409 }
      },
    }
    await assert.rejects(deleteChatSpaceSession(ctx, spaceId, sessionId), error)
    assert.deepEqual(calls, methods)
  }
})

test('archiveChatSpace rejects non-2xx archive responses', async () => {
  // Archiving an active space must verify the PUT succeeded.
  const spaceId = '101'
  const ctx = {
    async call(method) {
      if (method === 'GET') return { status: 200, json: [{ id: spaceId, version: '3', archivedAt: null }] }
      return { status: 409, json: { reason: 'SPACE_CONFLICT' } }
    },
  }
  await assert.rejects(archiveChatSpace(ctx, spaceId), /409/)
})

test('runWithCleanup reports cleanup failures and fails an otherwise successful body', async () => {
  // A cleanup failure on a passing case fails the case, while every step still runs.
  assert.equal(typeof uiSmoke.runWithCleanup, 'function')
  const attempted = []
  const logged = []
  const originalError = console.error
  console.error = (...args) => logged.push(args.join(' '))
  try {
    await assert.rejects(
      uiSmoke.runWithCleanup(async () => 'body-done', [
        async () => { attempted.push(1); throw new Error('delete boom') },
        async () => { attempted.push(2) },
      ]),
      /cleanup/i,
    )
  } finally {
    console.error = originalError
  }
  assert.deepEqual(attempted, [1, 2])
  assert.ok(logged.some((line) => line.includes('delete boom')), JSON.stringify(logged))
})

test('runWithCleanup never masks the case failure with a cleanup error', async () => {
  // When the case already failed, cleanup errors are reported separately.
  assert.equal(typeof uiSmoke.runWithCleanup, 'function')
  const primary = new Error('primary assertion failed')
  const logged = []
  const originalError = console.error
  console.error = (...args) => logged.push(args.join(' '))
  let caught
  try {
    await uiSmoke.runWithCleanup(async () => { throw primary }, [
      async () => { throw new Error('archive boom') },
    ])
  } catch (error) {
    caught = error
  } finally {
    console.error = originalError
  }
  assert.equal(caught, primary)
  assert.ok(logged.some((line) => line.includes('archive boom')), JSON.stringify(logged))
})
