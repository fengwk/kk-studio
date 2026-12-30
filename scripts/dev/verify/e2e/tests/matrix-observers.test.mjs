import assert from 'node:assert/strict'
import test from 'node:test'
import { setImmediate } from 'node:timers/promises'

import { waitForApprovalRequest } from '../ui/chat-space-contracts.mjs'
import { waitForComposer } from '../ui/chat-space-helpers.mjs'
import { HoldingOpenAiMock, isAttachmentNameEllipsized } from '../ui/composer-matrix.mjs'

test('approval deadline is cancelled on success and expires at ten seconds otherwise', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const fire = t.mock.fn()
  const schedule = globalThis.setTimeout
  t.mock.method(globalThis, 'setTimeout', (callback, ms) => schedule(() => {
    fire()
    callback()
  }, ms))
  assert.equal(await waitForApprovalRequest(Promise.resolve('ALLOW')), 'ALLOW')
  t.mock.timers.tick(10_000)
  assert.equal(fire.mock.callCount(), 0)
  const expired = assert.rejects(waitForApprovalRequest(new Promise(() => {})), /approval request timed out/)
  t.mock.timers.tick(9_999)
  assert.equal(fire.mock.callCount(), 0)
  t.mock.timers.tick(1)
  await expired
  assert.equal(fire.mock.callCount(), 1)
})

test('composer waits for the scoped pane even when the first editor is ready', async () => {
  const ready = Promise.withResolvers()
  const first = { getAttribute: () => 'true' }
  const page = { waitForFunction: async () => first.getAttribute('contenteditable') === 'true' }
  const target = {
    waitFor: async () => {},
    evaluate: async (fn) => fn({ getAttribute: () => 'false' }),
    and: (other) => other,
  }
  const pane = {
    getByRole: () => target,
    locator(selector) {
      assert.equal(selector, '[contenteditable="true"]')
      return { waitFor: () => ready.promise }
    },
  }
  let settled = false
  const pending = waitForComposer(page, pane).then((value) => { settled = true; return value })
  await setImmediate()
  assert.equal(settled, false)
  ready.resolve()
  assert.equal(await pending, target)
})

test('attachment name must overflow with ellipsis, not clip', () => {
  const style = { textOverflow: 'ellipsis' }
  const name = { scrollWidth: 250, clientWidth: 150, ownerDocument: { defaultView: { getComputedStyle: () => style } } }
  assert.equal(isAttachmentNameEllipsized(name), true)
  style.textOverflow = 'clip'
  assert.equal(isAttachmentNameEllipsized(name), false)
  style.textOverflow = 'ellipsis'
  name.scrollWidth = name.clientWidth
  assert.equal(isAttachmentNameEllipsized(name), false)
})

test('failed submit removes the provider listener and preserves the submit error', async (t) => {
  const mock = new HoldingOpenAiMock()
  t.after(() => mock.close())
  const deadline = new AbortController()
  t.mock.method(AbortSignal, 'timeout', () => deadline.signal)
  const failure = new Error('submit rejected')
  await assert.rejects(mock.submitAndHold('message', async () => {
    assert.equal(mock.events.listenerCount('held'), 1)
    throw failure
  }), (error) => error === failure)
  assert.deepEqual(mock.events.eventNames(), [])
  deadline.abort()
  await setImmediate()
})

test('provider request arriving before submit returns is retained', async (t) => {
  const mock = new HoldingOpenAiMock()
  t.after(() => mock.close())
  await mock.start()
  const [response, receipt] = await mock.submitAndHold('message', async () => {
    const result = await fetch(mock.baseUrl('/v1/chat/completions'), {
      method: 'POST', body: JSON.stringify({ messages: [{ role: 'user', content: 'message' }] }),
    })
    assert.equal(result.status, 200)
    return '1'
  })
  assert.equal(receipt, '1')
  assert.equal(mock.requestDetails(response).messages[0].content, 'message')
  assert.deepEqual(mock.events.eventNames(), [])
})
