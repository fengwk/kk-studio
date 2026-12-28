import assert from 'node:assert/strict'
import test from 'node:test'
import { cid } from '../lib/http.mjs'
import { cleanupChatSpaceFixtureState } from '../ui/chat-space-helpers.mjs'

function stoppedFixture(nextStatus) {
  const space = { id: cid(), version: '1' }
  const threadId = cid()
  const thread = {
    threadId, rootThreadId: threadId, sessionId: cid(), headEntryId: cid(), name: 'main', version: '2',
    executionControl: 'STOPPED', yoloEnabled: false, parentThreadId: null,
  }
  const events = []
  const apiCtx = {
    async call(method, path) {
      if (path === `/api/harness/threads/${thread.threadId}`) {
        const status = nextStatus()
        events.push(status)
        return { status: 200, json: {
          thread: { ...thread, status }, activeControlId: null, activeAssistantOutput: null,
          queuedCommands: [], toolInvocations: [],
        } }
      }
      if (path.endsWith('/tree')) return { status: 200, json: { treeVersion: '1', groups: [], sessions: [{ id: thread.sessionId }] } }
      if (method === 'DELETE') events.push('delete')
      else if (path === '/api/chat-spaces') return { status: 200, json: [space] }
      else if (path.endsWith('/archive')) events.push('archive')
      else assert.fail(`${method} ${path}`)
      return { status: 204 }
    },
  }
  const mock = { close() { events.push('close') } }
  return { events, state: { apiCtx, space, mock, threadIds: [thread.threadId], sessionId: thread.sessionId } }
}

test('fixture closes the provider and observes stable idle before deleting a stopped session', async () => {
  const statuses = ['EXIT_PENDING', 'EXIT_PENDING', 'IDLE', 'IDLE']
  const { state, events } = stoppedFixture(() => statuses.shift())
  await cleanupChatSpaceFixtureState(state)
  assert.deepEqual(events, ['EXIT_PENDING', 'close', 'EXIT_PENDING', 'IDLE', 'IDLE', 'delete', 'archive'])
})

test('fixture reports unconfirmed exit timeout without attempting session deletion', async t => {
  t.mock.timers.enable({ apis: ['Date'] })
  const { state, events } = stoppedFixture(() => {
    t.mock.timers.tick(31_000)
    return 'EXIT_PENDING'
  })
  await assert.rejects(cleanupChatSpaceFixtureState(state), /thread did not become quiescent: .*EXIT_PENDING/)
  assert.deepEqual(events, ['EXIT_PENDING', 'close', 'EXIT_PENDING', 'archive'])
})
