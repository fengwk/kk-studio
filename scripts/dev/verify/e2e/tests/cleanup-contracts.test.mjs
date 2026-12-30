import assert from 'node:assert/strict'
import test from 'node:test'

import { deleteChatSpace, deleteChatSpaceSession } from '../lib/harness.mjs'
import * as uiSmoke from '../ui-smoke.mjs'

test('branch cleanup confirms names, exact IDs and last-branch scope in order', async () => {
  const calls = []
  const session = { id: '102', title: 'session', threads: [{ id: '9007199254740993', title: 'main' }, { id: '104', title: 'other' }] }
  await deleteChatSpaceSession({ async call(method, path, body) {
    calls.push([method, path, body])
    if (method === 'GET') return { status: 200, json: { groups: [], sessions: [session] } }
    return { status: 204 }
  } }, '101', '102')
  assert.deepEqual(calls, [
    ['GET', '/api/chat-spaces/101/tree', undefined],
    ['DELETE', '/api/chat-spaces/101/threads/9007199254740993', { confirmation: 'session/main', lastBranch: false }],
    ['DELETE', '/api/chat-spaces/101/threads/104', { confirmation: 'session/other', lastBranch: true }],
  ])
})

test('branch cleanup never retries a rejected deletion or invents missing confirmation data', async () => {
  for (const [title, threads, error, deletes] of [
    ['', [{ id: '1', title: 'x' }], /named session/, 0],
    ['s', [], /public branches/, 0],
    ['s', [{ id: '1' }], /named branch/, 0],
    ['s', [{ id: '1', title: 'x' }, { id: '2', title: 'y' }], /409/, 1],
  ]) {
    let attempts = 0
    await assert.rejects(deleteChatSpaceSession({ async call(method) {
      if (method === 'GET') return { status: 200, json: { groups: [], sessions: [{ id: '102', title, threads }] } }
      attempts++
      return { status: 409 }
    } }, '101', '102'), error)
    assert.equal(attempts, deletes)
  }
})

test('space deletion uses the observed title and version and surfaces rejection', async () => {
  await assert.rejects(deleteChatSpace({ async call(method, path, body) {
    if (method === 'GET') return { status: 200, json: [{ id: '101', title: 'Space', version: '3' }] }
    assert.deepEqual([method, path, body], ['DELETE', '/api/chat-spaces/101', { name: 'Space', expectedVersion: '3' }])
    return { status: 409 }
  } }, '101'), /409/)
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
