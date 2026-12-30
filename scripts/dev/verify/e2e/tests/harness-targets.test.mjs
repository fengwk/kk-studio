import assert from 'node:assert/strict'
import test from 'node:test'

import {
  assertRootYoloEnabled,
  listEnvironments,
  threadParentIdOf,
  threadIdOf,
  threadYoloOf,
  waitForModelTextDeltaAfterEventSubscribed,
} from '../lib/harness.mjs'

const sampleId = () => '101'

test('threadParentIdOf/threadIdOf enforce the immutable execution parent relation', () => {
  // Thread 的执行父关系是不可变事实（根为 null、其余为规范正十进制字符串）。
  // 委派链路断言必须靠这个字段，所以 helper 要拒绝缺失字段，根也必须显式返回 null。
  const threadId = '101'
  const base = {
    threadId,
    sessionId: '102',
    headEntryId: '103',
    name: 'main',
    rootThreadId: threadId,
    yoloEnabled: false,
    version: '0',
    status: 'IDLE',
    executionControl: 'RUNNABLE',
  }

  assert.equal(threadParentIdOf({ ...base, parentThreadId: null }), null)
  assert.throws(() => threadParentIdOf(base), /canonical positive decimal/)
  const parentThreadId = '104'
  const child = { ...base, parentThreadId, rootThreadId: parentThreadId }
  assert.equal(threadParentIdOf(child), parentThreadId)
  assert.equal(threadIdOf(child), threadId)

  for (const invalid of [undefined, '00000000-0000-4000-8000-000000000001', '33333333333343338333333333333333', '']) {
    assert.throws(() => threadParentIdOf({ ...base, parentThreadId: invalid }), /canonical positive decimal/)
    assert.throws(() => threadIdOf({ ...child, parentThreadId: invalid }), /canonical positive decimal/)
  }
})

test('threadIdOf accepts the four runtime states independently of execution control', () => {
  // 退出等待是独立状态，STOPPED 不等于物理退出；严格接纳四态与执行控制的八种合法组合。
  const threadId = '101'
  const base = {
    threadId,
    sessionId: '102',
    headEntryId: '103',
    parentThreadId: null,
    name: 'main',
    rootThreadId: threadId,
    yoloEnabled: false,
    version: '0',
  }
  for (const status of ['RUNNING', 'EXIT_PENDING', 'WAITING', 'IDLE']) {
    for (const executionControl of ['RUNNABLE', 'STOPPED']) {
      assert.equal(
        threadIdOf({ ...base, status, executionControl }),
        threadId,
        `status=${status} executionControl=${executionControl}`,
      )
    }
  }

  for (const status of [
    'QUEUED',
    'STOPPED',
    'CONTINUATION_DUE',
    'MODEL_READY',
    'MODEL_RUNNING',
    'APPLYING',
    'TOOL_WAITING_APPROVAL',
    'TOOL_WAITING_INPUT',
    'TOOL_RUNNING',
    'TOOL_READY',
    'PROCESSING',
  ]) {
    assert.throws(
      () => threadIdOf({ ...base, status, executionControl: 'RUNNABLE' }),
      /unknown ThreadRuntimeStatus/,
      `invalid status ${status} must be rejected`,
    )
  }
})

test('thread YOLO wire is an explicit boolean with an immutable execution root', () => {
  // 测试意图：Thread 投影直接携带 yoloEnabled/rootThreadId；根必须自指且可开关，
  // 子代理必须指向执行根且自身开关恒为 false，缺失字段不得兜底为 false。
  const rootThreadId = '104'
  const rootThread = {
    threadId: sampleId(),
    sessionId: '102',
    headEntryId: '103',
    parentThreadId: null,
    name: 'main',
    rootThreadId: sampleId(),
    yoloEnabled: false,
    version: '0',
    status: 'IDLE',
    executionControl: 'RUNNABLE',
  }
  const childThread = {
    ...rootThread,
    threadId: rootThreadId,
    parentThreadId: rootThread.threadId,
    rootThreadId: rootThread.threadId,
  }

  assert.equal(assertRootYoloEnabled(rootThread, false), false)
  assert.equal(threadYoloOf(rootThread), false)
  assert.equal(threadYoloOf(childThread), false)

  assert.throws(() => assertRootYoloEnabled(rootThread, true), /yoloEnabled false != true/)
  assert.throws(() => assertRootYoloEnabled(childThread, false), /must be a root thread/)
  assert.throws(() => threadYoloOf({ ...rootThread, yoloEnabled: undefined }), /explicit boolean/)
  assert.throws(() => threadYoloOf({ ...rootThread, rootThreadId: undefined }), /canonical positive decimal/)
  assert.throws(() => threadYoloOf({ ...rootThread, parentThreadId: undefined }), /canonical positive decimal/)
  assert.throws(() => threadYoloOf({ ...rootThread, parentThreadId: '00000000-0000-4000-8000-000000000001' }), /canonical positive decimal/)
  assert.throws(
    () => threadYoloOf({ ...rootThread, rootThreadId: rootThreadId }),
    /root thread itself/,
  )
  assert.throws(
    () => threadYoloOf({ ...childThread, yoloEnabled: true }),
    /must be false for a child thread/,
  )
  assert.throws(() => threadIdOf({ ...rootThread, yoloEnabled: undefined }), /explicit boolean/)
})

test('model text subscription accepts decimal invocation IDs without confusing them with UUIDs', async () => {
  const threadId = '9007199254740993'
  const invocationId = '9007199254740995'
  const resource = { kind: 'thread', id: threadId }
  const socket = new EventTarget()
  const emit = (frame) => socket.dispatchEvent(new MessageEvent('message', { data: JSON.stringify(frame) }))
  socket.send = (frame) => {
    assert.deepEqual(JSON.parse(frame), { type: 'subscribe', resource })
    queueMicrotask(() => emit({ type: 'subscribed', resource, cursor: '0' }))
  }
  let closes = 0
  socket.close = () => { closes++ }
  const ctx = {
    openWebSocket(path) {
      assert.equal(path, '/ws/client')
      queueMicrotask(() => socket.dispatchEvent(new Event('open')))
      return socket
    },
  }
  const createdAt = '2026-01-01T00:00:00Z'
  const startReply = Promise.withResolvers()
  const observation = waitForModelTextDeltaAfterEventSubscribed(ctx, threadId, () => {
    for (const subjectId of ['00000000-0000-4000-8000-000000000001', 123, invocationId]) {
      emit({ type: 'event', name: 'realtime', resource, data: {
        type: 'MODEL_DELTA', subjectKind: 'MODEL_INVOCATION', threadId, subjectId,
        attempt: 1, createdAt, payload: { kind: 'TEXT_DELTA', text: 'hello' },
      } })
    }
    return startReply.promise
  }, { timeoutMs: 1000 })
  try {
    await new Promise(setImmediate)
    assert.equal(closes, 1, 'the first valid delta closes the socket before the Start reply')
  } finally {
    startReply.resolve('started')
    const { signal, startResult } = await observation
    assert.deepEqual(signal, { threadId, invocationId, attempt: 1, text: 'hello', createdAt })
    assert.equal(startResult, 'started')
  }
  assert.equal(closes, 1)
})

test('environment status deadline is required and explicitly null while offline', async () => {
  // 截止时间是唯一状态时间投影：无连接不能省略字段，也不能携带有效截止时间。
  const environment = {
    id: '105', name: 'offline', version: '0', status: 'OFFLINE', statusExpiresAt: null,
  }
  const ctx = (data) => ({ call: async () => ({ json: [data] }) })
  assert.deepEqual(await listEnvironments(ctx(environment)), [environment])
  const { statusExpiresAt: _deadline, ...missing } = environment
  await assert.rejects(() => listEnvironments(ctx(missing)), /statusExpiresAt/)
  await assert.rejects(
    () => listEnvironments(ctx({ ...environment, statusExpiresAt: Date.parse('2026-10-07T00:00:00Z') })),
    /OFFLINE/,
  )
})
