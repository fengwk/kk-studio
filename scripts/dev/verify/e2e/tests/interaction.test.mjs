import assert from 'node:assert/strict'
import test from 'node:test'
import { collectInteractions } from '../cases/interaction.mjs'

const input = {
  type: 'INPUT', toolInvocationId: '9007199254740993', toolName: 'ask_user',
  threadId: '12', sessionId: '13', rootThreadId: '12', spaceId: '14',
  toolCallId: 'call-fixture', argumentsJson: '{}', createdAt: 1,
}

test('interaction pagination accepts a full terminal page after an opaque cursor', async () => {
  const approval = { ...input, type: 'APPROVAL', toolInvocationId: '9007199254740994',
    toolName: 'shell', queuedSameFileCount: 0, approval: { required: true }, createdAt: 2 }
  const calls = []
  const items = await collectInteractions({
    async call(method, path) {
      calls.push([method, path])
      return { json: calls.length === 1 ? { items: [input], nextCursor: '1:9007199254740993' } : { items: [approval] } }
    },
  }, { pageSize: 1, rootThreadId: '12' })
  assert.deepEqual(items, [input, approval])
  assert.deepEqual(calls, [
    ['GET', '/api/harness/interactions?limit=1&rootThreadId=12'],
    ['GET', '/api/harness/interactions?limit=1&rootThreadId=12&cursor=1%3A9007199254740993'],
  ])
})

test('interaction pagination rejects a continuation cursor on a short page', async () => {
  const calls = []
  await assert.rejects(collectInteractions({
    async call(_method, path) {
      calls.push(path)
      return { json: { items: [input], nextCursor: '1:9007199254740993' } }
    },
  }, { pageSize: 2 }), /page with nextCursor must be full/)
  assert.deepEqual(calls, ['/api/harness/interactions?limit=2'])
})

test('interaction INPUT retains its strict fields and canonical positive invocation identity', async () => {
  const run = (item) => collectInteractions({ async call() { return { json: { items: [item] } } } })
  await assert.rejects(run({ ...input, approval: {} }), /fields must be/)
  await assert.rejects(run({ ...input, toolInvocationId: 9007199254740992 }), /canonical non-negative decimal/)
})
