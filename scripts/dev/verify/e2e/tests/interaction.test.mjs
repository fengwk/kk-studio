import assert from 'node:assert/strict'
import test from 'node:test'
import { once } from 'node:events'
import { connect } from 'node:net'
import { AskUserMock, collectInteractions } from '../cases/interaction.mjs'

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

for (const mode of ['invalid JSON', 'truncated stream']) {
  test(`ask_user contains ${mode} and accepts the next request`, { timeout: 5000 }, async (t) => {
    const mock = new AskUserMock({ marker: 'fixture', questionnaire: {} })
    await mock.start()
    t.after(() => mock.close())
    const url = mock.baseUrl('/v1/chat/completions')
    if (mode === 'invalid JSON') {
      const response = await fetch(url, { method: 'POST', body: '{', signal: AbortSignal.timeout(2000) })
      assert.equal(response.status, 400)
      await response.text()
    } else {
      const received = once(mock.server, 'request')
      const socket = connect(mock.server.address().port, '127.0.0.1')
      socket.write('POST /v1/chat/completions HTTP/1.1\r\nHost: localhost\r\nContent-Length: 20\r\n\r\n{')
      const [request] = await received
      const closed = new Promise(resolve => request.once('close', resolve))
      socket.destroy()
      await closed
    }
    const response = await fetch(url, { method: 'POST', body: JSON.stringify({ messages: ['fixture'] }) })
    assert.match(await response.text(), /ask_user/)
    assert.match(mock.failure?.message ?? '', /ask_user mock/)
  })
}
