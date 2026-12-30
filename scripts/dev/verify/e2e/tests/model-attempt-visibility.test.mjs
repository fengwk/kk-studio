import assert from 'node:assert/strict'
import test from 'node:test'

import { observeAttemptRecovery } from '../cases/model-attempt-visibility.mjs'
import { waitForModelContentDeltaAfterEventSubscribed } from '../lib/harness.mjs'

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
  const startReply = Promise.withResolvers()
  const failure = Promise.withResolvers()
  const error = new Error('active attempt failure was not observed')
  const observation = observeAttemptRecovery({
    openWebSocket(path) {
      assert.equal(path, '/ws/client')
      return socket
    },
  }, threadId, () => failure.promise, () => {
    started.resolve()
    return startReply.promise
  })
  let finished = false
  const rejected = assert.rejects(observation, (reason) => reason === error).then(() => { finished = true })
  await started.promise
  assert.equal(socket.closed, false)

  failure.reject(error)
  // No delta or clock advance: the lost wait must close now, not at its 30-second timeout.
  try {
    await new Promise((resolve) => setImmediate(resolve))
    assert.equal(socket.closed, true)
    assert.equal(finished, false, 'cleanup must not race an already submitted Start')
  } finally {
    startReply.resolve()
    t.mock.timers.tick(30_000)
    await rejected
  }
})

test('caller abort before subscription acknowledgement prevents Start and closes the socket', async () => {
  const socket = new FakeEventSocket()
  const subscribed = Promise.withResolvers()
  socket.send = () => subscribed.resolve()
  const controller = new AbortController()
  const error = new Error('no longer observing')
  const pending = waitForModelContentDeltaAfterEventSubscribed(
    { openWebSocket: () => socket }, threadId, () => assert.fail('must not start before acknowledgement'),
    { signal: controller.signal, timeoutMs: 1000 },
  )
  const rejected = assert.rejects(pending, (reason) => reason === error)
  await subscribed.promise
  controller.abort(error)
  await rejected
  assert.equal(socket.closed, true)
})
