import assert from 'node:assert/strict'
import test from 'node:test'

import { archiveChatSpace, deleteChatSpaceSession } from '../lib/harness.mjs'
import { cid } from '../lib/http.mjs'
import * as uiSmoke from '../ui-smoke.mjs'

test('deleteChatSpaceSession rejects non-2xx responses after reading the tree version', async () => {
  // Cleanup must surface server rejections instead of reporting a deleted Session.
  const spaceId = cid()
  const sessionId = cid()
  const requests = []
  const ctx = {
    async call(method, path) {
      requests.push([method, path])
      if (method === 'GET') return { status: 200, json: { treeVersion: '7', groups: [], sessions: [] } }
      return { status: 409, json: { reason: 'TREE_VERSION_CONFLICT' } }
    },
  }
  await assert.rejects(deleteChatSpaceSession(ctx, spaceId, sessionId), /409/)
  assert.equal(requests[1][0], 'DELETE')
  assert.ok(requests[1][1].includes('expectedTreeVersion=7'))
})

test('archiveChatSpace rejects non-2xx archive responses', async () => {
  // Archiving an active space must verify the PUT succeeded.
  const spaceId = cid()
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
