import assert from 'node:assert/strict'
import test from 'node:test'

import { observeAttemptRecovery } from '../cases/model-attempt-visibility.mjs'

const threadId = '9007199254740993'

class FakeEventSocket extends EventTarget {
  closed = false

  constructor() {
    super()
    queueMicrotask(() => this.dispatchEvent(new Event('open')))
  }

  send(text) {
    const resource = { kind: 'thread', id: threadId }
    assert.deepEqual(JSON.parse(text), { type: 'subscribe', resource })
    queueMicrotask(() => this.dispatchEvent(new MessageEvent('message', {
      data: JSON.stringify({ type: 'subscribed', resource, cursor: '0' }),
    })))
  }

  close() {
    this.closed = true
  }
}

test('a failed attempt observer aborts and drains the delta subscription before returning the original error', { timeout: 5_000 }, async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const socket = new FakeEventSocket()
  const started = Promise.withResolvers()
  const failure = Promise.withResolvers()
  const error = new Error('active attempt failure was not observed')
  const observation = observeAttemptRecovery({
    openWebSocket(path) {
      assert.equal(path, '/ws/client')
      return socket
    },
  }, threadId, () => failure.promise, () => started.resolve())
  const rejected = assert.rejects(observation, (reason) => reason === error)
  await started.promise
  assert.equal(socket.closed, false)

  failure.reject(error)
  // No delta or clock advance: the lost wait must close now, not at its 30-second timeout.
  try {
    await new Promise((resolve) => setImmediate(resolve))
    assert.equal(socket.closed, true)
  } finally {
    t.mock.timers.tick(30_000)
    await rejected
  }
})
