import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import test from 'node:test'

import {
  approveToolInvocation,
  stopThread,
  stopThreadForCleanup,
  submitTurn,
} from '../lib/harness.mjs'
import { cleanupMockCatalog } from '../lib/mock-catalog.mjs'
import { cleanupG2aSession } from '../ui/g2a.mjs'
import { cid, HttpError, httpJson, setStudioCookie } from '../lib/http.mjs'

const threadDto = (threadId, { status = 'IDLE', executionControl = 'RUNNABLE', headEntryId } = {}) => ({
  threadId,
  sessionId: '101',
  headEntryId: headEntryId ?? '102',
  name: 'main',
  parentThreadId: null,
  version: '1',
  status,
  executionControl,
  rootThreadId: threadId,
  yoloEnabled: false,
})

const turnReceipt = (threadId, overrides = {}) => ({
  sessionId: '103',
  threadId,
  controlId: '104',
  commandSequence: '12',
  ...overrides,
})

test('Start submits the exact head-bound turn request and validates its receipt', async () => {
  // 测试意图：Start 用 Idempotency-Key header 和 head/agent/contents body 创建 turn，不泄漏 key 到 body。
  const threadId = '105'
  const headEntryId = '106'
  const agentId = '107'
  const idempotencyKey = cid()
  const contents = [{ type: 'TEXT', text: 'ship it' }]
  const receipt = turnReceipt(threadId)
  const calls = []
  const result = await submitTurn({
    async request(...args) {
      calls.push(args)
      return { status: 200, json: receipt }
    },
  }, threadId, { idempotencyKey, expectedHeadEntryId: headEntryId, agentId, contents })

  assert.equal(result, receipt)
  assert.deepEqual(calls, [[
    `/api/harness/threads/${threadId}/turns`,
    {
      method: 'POST',
      headers: { 'Idempotency-Key': idempotencyKey },
      body: { expectedHeadEntryId: headEntryId, agentId, contents },
    },
  ]])
})

test('Append submits only its explicit controlId and contents', async () => {
  // 测试意图：Append 只指向回执给出的 controlId，不携带 Start 字段或 body 幂等键。
  const threadId = '108'
  const controlId = '109'
  const idempotencyKey = cid()
  const contents = [
    { type: 'TEXT', text: 'append' },
    { type: 'TEMP_ATTACHMENT', receiptId: '9007199254740993' },
    { type: 'ATTACHMENT', uploadId: '9223372036854775807' },
  ]
  const receipt = turnReceipt(threadId, { controlId, commandSequence: '13' })
  let request
  await submitTurn({
    async request(path, options) {
      request = { path, options }
      return { status: 200, json: receipt }
    },
  }, threadId, { idempotencyKey, controlId, contents })

  assert.deepEqual(request, {
    path: `/api/harness/threads/${threadId}/turns`,
    options: {
      method: 'POST',
      headers: { 'Idempotency-Key': idempotencyKey },
      body: { controlId, contents },
    },
  })
})

test('submitTurn rejects malformed request/receipt and unexpected success status', async () => {
  const threadId = '110'
  const valid = { idempotencyKey: cid(), expectedHeadEntryId: '111', agentId: '112', contents: [{ type: 'TEXT', text: 'start' }] }
  let called = false
  const ctx = { async request() { called = true; return { status: 200, json: turnReceipt(threadId) } } }
  await assert.rejects(submitTurn(ctx, threadId, { ...valid, unexpected: true }), /Start request fields/)
  await assert.rejects(submitTurn(ctx, threadId, { ...valid, controlId: '113' }), /Append request fields/)
  await assert.rejects(
    submitTurn(ctx, threadId, { idempotencyKey: cid(), turnId: cid(), contents: valid.contents }),
    /Legacy turnId append target/,
  )
  await assert.rejects(submitTurn(ctx, threadId, { ...valid, idempotencyKey: '113' }), /canonical UUID idempotencyKey/)
  await assert.rejects(submitTurn(ctx, threadId, {
    ...valid, contents: [{ type: 'TEMP_ATTACHMENT', receiptId: valid.idempotencyKey }],
  }), /receiptId must be a canonical positive decimal/)
  assert.equal(called, false)

  for (const json of [
    { ...turnReceipt(threadId), threadId: '114' },
    { ...turnReceipt(threadId), commandSequence: '0' },
    { ...turnReceipt(threadId), commandSequence: 12 },
    { ...turnReceipt(threadId), unexpected: true },
    { ...turnReceipt(threadId), turnId: turnReceipt(threadId).controlId },
    { sessionId: '115', threadId, turnId: cid(), commandSequence: '12' },
  ]) {
    await assert.rejects(
      submitTurn({ request: async () => ({ status: 200, json }) }, threadId, valid),
    )
  }
  await assert.rejects(
    submitTurn({ request: async () => ({ status: 202, json: turnReceipt(threadId) }) }, threadId, valid),
    /submit Turn status 202/,
  )
})

test('submitTurn propagates HTTP errors without converting them to success', async () => {
  const threadId = '116'
  const error = new HttpError(409, '{"code":"TURN_TARGET_INACTIVE"}', `/api/harness/threads/${threadId}/turns`)
  await assert.rejects(
    submitTurn({ request: async () => { throw error } }, threadId, {
      idempotencyKey: cid(), controlId: '117', contents: [{ type: 'TEXT', text: 'append' }],
    }),
    (actual) => actual === error,
  )
})

test('tool approval sends the exact authenticated, turn-bound PUT', async () => {
  // 走矩阵的真实 HTTP 传输，锁定审批的目标回合与 body 幂等键，避免仅在付费路径发现漂移。
  const threadId = '118'
  const controlId = '119'
  const decisionId = cid()
  const invocation = { id: '120', status: 'READY' }
  const cookie = 'studio_session=wire-fixture'
  const requests = []
  const server = createServer(async (request, response) => {
    const chunks = []
    for await (const chunk of request) chunks.push(chunk)
    requests.push({ method: request.method, path: request.url, headers: request.headers, body: Buffer.concat(chunks).toString() })
    response.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify(invocation))
  })
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  try {
    const baseUrl = `http://127.0.0.1:${server.address().port}`
    setStudioCookie(baseUrl, cookie)
    const ctx = { call: (...args) => httpJson(baseUrl, ...args) }
    assert.deepEqual(
      await approveToolInvocation(ctx, threadId, invocation.id, { controlId, decision: 'ALLOW', decisionId }),
      invocation,
    )
    assert.equal(requests.length, 1)
    const [request] = requests
    assert.equal(request.method, 'PUT')
    assert.equal(request.path, `/api/harness/threads/${threadId}/tool-invocations/${invocation.id}/approval`)
    assert.equal(request.headers['content-type'], 'application/json')
    assert.equal(request.headers.cookie, cookie)
    assert.equal(request.headers.origin, baseUrl)
    assert.equal(request.headers['idempotency-key'], undefined)
    assert.deepEqual(JSON.parse(request.body), { controlId, decision: 'ALLOW', decisionId, reason: null })
  } finally {
    await new Promise((resolve, reject) => server.close((error) => error ? reject(error) : resolve()))
  }
})

test('tool approval rejects missing and non-canonical turn IDs before sending', async () => {
  // 不允许把未观测到的活动回合或非 canonical 标识发给后端。
  const ctx = { call: () => assert.fail('invalid approval must not reach HTTP') }
  const options = { decision: 'ALLOW', decisionId: cid() }
  for (const target of [{}, { controlId: null }, { controlId: 1 }, { controlId: 'abcdef00-0000-4000-8000-000000000000' }]) {
    await assert.rejects(
      approveToolInvocation(ctx, '121', '122', { ...options, ...target }),
      /controlId must be a canonical positive decimal/,
    )
  }
  await assert.rejects(
    approveToolInvocation(ctx, '121', '122', { ...options, controlId: '123', decisionId: '124' }),
    /canonical UUID decisionId/,
  )
})

test('cleanup does not repeat an accepted stop while the Thread remains RUNNING', async () => {
  // 停止请求已生效不代表退出；cleanup 不重复发 stop，也不改写活动事实。
  const threadId = '123'
  const snapshot = {
    thread: threadDto(threadId, { status: 'RUNNING', executionControl: 'STOPPED' }),
    queuedCommands: [],
    activeAssistantOutput: null,
    toolInvocations: [],
  }
  const calls = []
  await stopThreadForCleanup({
    async call(method, path) {
      calls.push([method, path])
      assert.equal(method, 'GET')
      return { json: snapshot }
    },
  }, threadId)
  assert.deepEqual(calls, [['GET', `/api/harness/threads/${threadId}`]])
  assert.equal(snapshot.thread.status, 'RUNNING')
})

test('cleanup reconciles a returned STALE_VERSION with a fresh snapshot and rejects other conflicts', async () => {
  // UI HTTP calls return the problem response rather than throwing; the next snapshot decides whether to stop.
  for (const next of ['idle', 'active', 'other-conflict']) {
    const threadId = '124'
    const controlId = '125'
    let stopRequestId
    const calls = []
    const cleanup = stopThreadForCleanup({
      async call(method, path, body) {
        calls.push([method, body?.expectedVersion])
        if (method === 'GET') {
          const fresh = calls.length > 1
          const idle = fresh && next === 'idle'
          return { status: 200, json: {
            thread: { ...threadDto(threadId, { status: idle ? 'IDLE' : 'RUNNING' }), version: fresh ? '7' : '6' },
            activeControlId: idle ? null : controlId,
          } }
        }
        assert.equal(path, `/api/harness/threads/${threadId}/stop`)
        assert.equal(body.controlId, controlId)
        if (calls.length === 2) {
          stopRequestId = body.stopRequestId
          return { status: 409, json: { code: 'conflict', reason: next === 'other-conflict' ? 'TURN_TARGET_INACTIVE' : 'STALE_VERSION' } }
        }
        assert.equal(body.stopRequestId, stopRequestId)
        return { status: 202, json: {
          status: 'STOPPED',
          thread: threadDto(threadId, { executionControl: 'STOPPED' }),
          stoppedThreads: [{ threadId, stopRequestId, stopBoundaryEntryId: '126', cancelledCommandCount: 0, cancelledInputs: [] }],
        } }
      },
    }, threadId)
    const first = [['GET', undefined], ['POST', '6']]
    if (next === 'other-conflict') {
      await assert.rejects(cleanup, /HTTP 409.*TURN_TARGET_INACTIVE/)
      assert.deepEqual(calls, first)
    } else {
      await cleanup
      assert.deepEqual(calls, [...first, ['GET', undefined], ...(next === 'active' ? [['POST', '7']] : [])])
    }
  }
})

test('mock catalog reports other conflicts without retry or premature session removal', async () => {
  const calls = []
  const error = await cleanupMockCatalog({
    async call(method, path) {
      calls.push([method, path])
      if (method === 'GET') return { status: 200, json: {
        thread: threadDto('124', { status: 'RUNNING' }), activeControlId: '125',
      } }
      return { status: 409, json: { code: 'conflict', reason: 'TURN_TARGET_INACTIVE' } }
    },
    writeArtifact() {},
  }, { mock: { close: () => calls.push('close') } }, { spaceId: '120', sessionId: '101', threadId: '124' })
  assert.match(error.message, /TURN_TARGET_INACTIVE/)
  assert.deepEqual(calls, [['GET', '/api/harness/threads/124'], ['POST', '/api/harness/threads/124/stop'], 'close'])
})

for (const target of ['mock catalog', 'G2a']) {
  test(`${target} waits for stable idle before session cleanup`, async () => {
    const threadId = '124'
    const sessionId = '101'
    const spaceId = '120'
    const events = []
    const stops = []
    const states = target === 'G2a' ? ['EXIT_PENDING'] : ['RUNNING', 'RUNNING']
    states.push('EXIT_PENDING', 'IDLE', 'IDLE')
    const ctx = {
      async call(method, path, body) {
        if (method === 'GET' && path.endsWith(`/threads/${threadId}`)) {
          const status = states.shift()
          assert.ok(status)
          events.push(status)
          return { status: 200, json: {
            thread: { ...threadDto(threadId, { status, executionControl: status === 'RUNNING' ? 'RUNNABLE' : 'STOPPED' }),
              version: status === 'RUNNING' ? String(stops.length + 1) : '3' },
            activeControlId: status === 'IDLE' ? null : '125', queuedCommands: [], activeAssistantOutput: null,
          } }
        }
        if (path.endsWith('/stop')) {
          stops.push(body)
          if (stops.length === 1) return { status: 409, json: { code: 'conflict', reason: 'STALE_VERSION' } }
          return { status: 202, json: {
            status: 'STOPPED', thread: threadDto(threadId, { executionControl: 'STOPPED', status: 'EXIT_PENDING' }),
            stoppedThreads: [{ threadId, stopRequestId: body.stopRequestId, stopBoundaryEntryId: '126', cancelledCommandCount: 0, cancelledInputs: [] }],
          } }
        }
        if (path.endsWith('/tree')) return { status: 200, json: { groups: [], sessions: [{ id: sessionId, title: 's', threads: [{ id: threadId, title: 'main' }] }] } }
        if (path.endsWith(`/threads/${threadId}`)) {
          assert.equal(method, 'DELETE')
          assert.deepEqual(body, { confirmation: 's/main', lastBranch: true })
        }
        events.push(path)
        return { status: 204 }
      },
      async request(path) { events.push(path); return { status: 204 } },
    }
    const expected = [...states, `/api/chat-spaces/${spaceId}/threads/${threadId}`]
    if (target === 'G2a') {
      const errors = []
      await cleanupG2aSession(ctx, { space: { id: spaceId }, sessionId, threadId }, errors)
      assert.deepEqual(errors, [])
      assert.deepEqual(stops, [])
    } else {
      const error = await cleanupMockCatalog(ctx, {
        mock: { close: () => events.push('close') },
        provider: { name: 'mock', version: '1' },
      }, { spaceId, sessionId, threadId })
      assert.equal(error, null)
      assert.deepEqual(stops.map(stop => stop.expectedVersion), ['1', '2'])
      assert.equal(stops[0].stopRequestId, stops[1].stopRequestId)
      expected.splice(-1, 0, 'close')
      expected.push('/api/platform/providers/mock?expectedVersion=1')
    }
    assert.deepEqual(events, expected)
  })
}

test('stopThread validates per-thread receipts', async () => {
  // 测试意图：Stop 结果的权威形状是每个受影响 Thread 一条回执。
  const threadId = '127'
  const stopRequestId = cid()
  const controlId = '128'
  const stopBoundaryEntryId = '129'
  const receipt = {
    threadId,
    stopRequestId,
    stopBoundaryEntryId,
    cancelledCommandCount: 1,
    cancelledInputs: [{
      sequence: '1',
      idempotencyKey: cid(),
      type: 'USER_MESSAGE',
      payload: { type: 'USER_MESSAGE' },
    }],
  }
  const stopCtx = {
    async call(method, path, body) {
      assert.equal(method, 'POST')
      assert.equal(path, `/api/harness/threads/${threadId}/stop`)
      assert.deepEqual(body, { controlId, stopRequestId, expectedVersion: '1' })
      return {
        status: 202,
        json: {
          status: 'STOPPED',
          thread: threadDto(threadId, {
            status: 'IDLE',
            executionControl: 'STOPPED',
            headEntryId: stopBoundaryEntryId,
          }),
          stoppedThreads: [receipt],
        },
      }
    },
  }
  const stop = await stopThread(stopCtx, threadId, { controlId, stopRequestId, expectedVersion: '1' })
  assert.equal(stop.status, 'STOPPED')
  assert.equal(stop.thread.executionControl, 'STOPPED')
  assert.equal(stop.stoppedThreads[0].cancelledInputs[0].type, 'USER_MESSAGE')

  // 缺少 stoppedThreads 或非 USER_MESSAGE 输入必须被拒绝。
  for (const malformed of [
    { status: 'STOPPED', thread: threadDto(threadId) },
    {
      status: 'STOPPED',
      thread: threadDto(threadId),
      stoppedThreads: [{ ...receipt, cancelledInputs: [{ ...receipt.cancelledInputs[0], type: 'NOTIFICATION' }] }],
    },
  ]) {
    await assert.rejects(() =>
      stopThread(
        { call: async () => ({ status: 202, json: malformed }) },
        threadId,
        { controlId, stopRequestId, expectedVersion: '1' },
      ),
    )
  }
})
