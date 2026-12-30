import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import test from 'node:test'

// 直接运行 case，只替换 HTTP/事件边界。
import { createChatSpace } from '../lib/harness.mjs'
import { getCase } from '../run-matrix.mjs'

const CASE_ID = 'real.stop_partial_continue'
const MODEL = {
  providerName: 'minimax-anthropic',
  modelName: 'MiniMax-M3',
  variant: 'off',
  variants: ['off', 'minimal', 'low', 'medium', 'high'],
  providerType: 'anthropic',
}

/**
 * 应用事件 WebSocket 的最小假实现：只实现 harness 使用的 EventTarget 子集。
 * 订阅 ack 与 realtime frame 都走真实 frame 形状，避免测试绕过事件解析。
 */
class FakeApplicationEventSocket {
  static instances = []

  constructor(url) {
    assert.equal(new URL(url).pathname, '/ws/client')
    this.url = url
    this.listeners = new Map()
    this.sent = []
    FakeApplicationEventSocket.instances.push(this)
    queueMicrotask(() => {
      this.dispatch('open', {})
      this.emit({ type: 'connected', eventNodeId: randomUUID(), connectionId: randomUUID() })
    })
  }

  static latest() {
    return FakeApplicationEventSocket.instances.at(-1)
  }

  static reset() {
    FakeApplicationEventSocket.instances = []
  }

  addEventListener(type, listener) {
    if (!this.listeners.has(type)) this.listeners.set(type, new Set())
    this.listeners.get(type).add(listener)
  }

  removeEventListener(type, listener) {
    this.listeners.get(type)?.delete(listener)
  }

  send(text) {
    const frame = JSON.parse(text)
    assert.equal(frame.version, undefined)
    this.sent.push(frame)
    if (frame.type === 'subscribe') {
      const ack = {
        type: 'subscribed',
        resource: frame.resource,
        cursor: '0',
      }
      queueMicrotask(() => this.dispatch('message', { data: JSON.stringify(ack) }))
    }
  }

  emit(frame) {
    this.dispatch('message', { data: JSON.stringify(frame) })
  }

  close() {}

  dispatch(type, event) {
    for (const listener of [...(this.listeners.get(type) || [])]) listener(event)
  }
}

function installFakeApplicationEvents(t) {
  const original = globalThis.WebSocket
  const previousRoot = process.env.DAEMON_ENV_ROOT
  process.env.DAEMON_ENV_ROOT = '/workspace/stop-case'
  // 恢复不依赖 case Promise 成功结束；超时或断言失败也由测试生命周期清理。
  t.after(() => {
    if (previousRoot === undefined) delete process.env.DAEMON_ENV_ROOT
    else process.env.DAEMON_ENV_ROOT = previousRoot
    globalThis.WebSocket = original
    FakeApplicationEventSocket.reset()
  })
  globalThis.WebSocket = FakeApplicationEventSocket
}

/**
 * 模拟真实 wiring 的异步退出：首次 Stop 返回 STOPPED 控制但仍 RUNNING 的 Thread；
 * 后续 ledger confirmation 才把同一 head 推进为 IDLE + STOPPED 并 touch version。
 */
function createStopCaseContext({ exitConverges = true } = {}) {
  let nextId = 9007199254740993n
  const id = () => String(nextId++)
  const spaceId = id()
  const environmentId = id()
  const agentId = id()
  const modelId = id()
  let sessionId = id()
  let threadId = id()
  const rootEntryId = id()
  const confirmation = randomUUID()
  const artifacts = []
  const deleted = []
  const snapshots = []
  const stopRequests = []

  let thread = {
    threadId,
    sessionId,
    headEntryId: rootEntryId,
    version: '0',
    status: 'IDLE',
    executionControl: 'RUNNABLE',
    parentThreadId: null,
    rootThreadId: threadId,
    yoloEnabled: false,
    name: 'stop-partial-mock',
  }
  let entries = [sessionEntry('ROOT', {})]
  let commandSequence = '1'
  let activeControlId = null
  let phase = 'idle'
  let agentRecord = null
  let firstStopRequest = null
  let stopBoundaryEntryId = null
  let abortedEntryId = null
  let postStopReads = 0
  let followUpMarker = null
  let followUpAfterConvergence = false
  let replayVersion = null

  function sessionEntry(entryType, payload) {
    return {
      entryId: id(),
      sessionId,
      parentEntryId: null,
      entryType,
      payload,
      usageCost: null,
    }
  }

  function messageEntry(role, text) {
    return sessionEntry('MESSAGE', {
      message: { role, contents: [{ type: 'text', text }] },
    })
  }

  function snapshotResponse() {
    snapshots.push(phase)
    return {
      status: 200,
      json: {
        thread: { ...thread },
        entries: entries.map((entry) => ({ ...entry })),
        queuedCommands: [],
        activeAssistantOutput: null,
        activeControlId,
        toolInvocations: [],
      },
    }
  }

  function stopReceipt() {
    return {
      threadId,
      stopRequestId: firstStopRequest.stopRequestId,
      stopBoundaryEntryId,
      cancelledCommandCount: 0,
      cancelledInputs: [],
    }
  }

  function confirmExit() {
    if (!exitConverges || phase !== 'stopped-unconfirmed') return false
    thread = {
      ...thread,
      status: 'IDLE',
      version: (BigInt(thread.version) + 1n).toString(),
    }
    activeControlId = null
    phase = 'stopped-confirmed'
    return true
  }

  function completeFollowUp() {
    const assistant = messageEntry('ASSISTANT', 'CONTINUED')
    const turnEnd = sessionEntry('TURN_END', { outcome: 'COMPLETED' })
    entries.push(assistant, turnEnd)
    thread = {
      ...thread,
      headEntryId: turnEnd.entryId,
      status: 'IDLE',
      version: (BigInt(thread.version) + 1n).toString(),
    }
    activeControlId = null
    phase = 'followup-idle'
  }

  return {
    baseUrl: 'http://mock.invalid',
    artifacts,
    deleted,
    snapshots,
    stopRequests,
    get replayCalls() {
      return stopRequests.filter((request) => request.kind === 'replay').length
    },
    get followUpCalls() {
      return followUpMarker === null ? 0 : 1
    },
    get followUpAfterConvergence() {
      return followUpAfterConvergence
    },
    get replayVersion() {
      return replayVersion
    },
    writeArtifact(name, text) {
      artifacts.push({ name, data: JSON.parse(text) })
    },
    openWebSocket(path) {
      assert.equal(path, '/ws/client')
      return new FakeApplicationEventSocket(`ws://mock.invalid${path}`)
    },
    async createSpace(title) {
      return (await createChatSpace(this, { title })).id
    },
    async request(url, options = {}) {
      const method = options.method || 'GET'
      if (method === 'PUT' && (url === `/api/chat-spaces/${spaceId}/agents/${agentId}`
        || url === `/api/chat-spaces/${spaceId}/environments/${environmentId}`)) {
        return { status: 204, json: null }
      }
      if (url === '/api/chat-spaces' && method === 'POST') {
        return { status: 201, json: { id: spaceId, title: options.body.title } }
      }
      if (url === `/api/chat-spaces/${spaceId}/sessions` && method === 'POST') {
        assert.equal(options.body.agentId, agentId)
        assert.equal(options.body.environmentId, environmentId)
        assert.equal(options.body.contents, null)
        assert.equal(options.body.cwd, process.env.DAEMON_ENV_ROOT)
        sessionId = id()
        threadId = id()
        thread = { ...thread, threadId, sessionId, rootThreadId: threadId }
        entries[0].sessionId = sessionId
        return { status: 200, json: { sessionId, threadId } }
      }
      if (url === `/api/harness/threads/${threadId}/turns` && method === 'POST') {
        assert.match(options.headers['Idempotency-Key'], /^[0-9a-f-]{36}$/i)
        assert.equal(options.body.agentId, agentId)
        assert.equal(options.body.expectedHeadEntryId, thread.headEntryId)
        assert.equal(Object.hasOwn(options.body, 'controlId'), false)
        assert.equal(Object.hasOwn(options.body, 'turnId'), false)
        assert.equal(options.body.contents.length, 1)
        const text = options.body.contents[0].text
        const sequence = commandSequence
        activeControlId = id()
        commandSequence = (BigInt(commandSequence) + 1n).toString()
        if (phase === 'idle') {
          assert.match(text, /STOP-PARTIAL-/)
          const user = messageEntry('USER', text)
          entries.push(user)
          thread = {
            ...thread,
            headEntryId: user.entryId,
            version: (BigInt(thread.version) + 1n).toString(),
            status: 'RUNNING',
          }
          phase = 'initial-running'
          FakeApplicationEventSocket.latest().emit({
            type: 'event',
            name: 'realtime',
            resource: { kind: 'thread', id: threadId },
            data: {
              type: 'MODEL_DELTA',
              subjectKind: 'MODEL_INVOCATION',
              subjectId: id(),
              threadId,
              attempt: 1,
              createdAt: '2026-10-26T00:00:00.000Z',
              payload: { kind: 'TEXT_DELTA', text: 'streaming partial' },
            },
          })
        } else if (phase === 'stopped-confirmed' && followUpMarker === null) {
          assert.match(text, /FOLLOW-UP-/)
          followUpMarker = text
          followUpAfterConvergence = true
          const user = messageEntry('USER', followUpMarker)
          entries.push(user)
          thread = {
            ...thread,
            headEntryId: user.entryId,
            executionControl: 'RUNNABLE',
            status: 'RUNNING',
            version: (BigInt(thread.version) + 1n).toString(),
          }
          phase = 'followup-running'
        } else {
          throw new Error(`unexpected turn submission in phase ${phase}`)
        }
        return {
          status: 200,
          json: { sessionId, threadId, controlId: activeControlId, commandSequence: sequence },
        }
      }
      if (method === 'DELETE' && url === `/api/chat-spaces/${spaceId}/trash/${sessionId}`) {
        assert.equal(options.headers['Trash-Confirmation'], confirmation)
        deleted.push(url)
        return { status: 204, json: null }
      }
      throw new Error(`Unexpected mock request: ${method} ${url}`)
    },
    async call(method, url, body) {
      if (method === 'DELETE' && [
        `/api/chat-spaces/${spaceId}/sessions/${sessionId}?expectedGroupId=root`,
        `/api/platform/agents/${agentId}?expectedVersion=0`,
      ].includes(url)) {
        deleted.push(url)
        return { status: 204, json: null }
      }
      if (method === 'GET' && url === '/api/platform/agents') {
        return { status: 200, json: agentRecord ? [agentRecord] : [] }
      }
      if (method === 'GET' && url === '/api/platform/environments') {
        return {
          status: 200,
          json: [{ id: environmentId, name: 'mock-env', status: 'READY', statusExpiresAt: null }],
        }
      }
      if (method === 'GET' && url === `/api/chat-spaces/${spaceId}/tree`) {
        return { status: 200, json: { groups: [], sessions: [{ id: sessionId }] } }
      }
      if (method === 'POST' && url === `/api/chat-spaces/${spaceId}/trash/${sessionId}/delete-confirmation`) {
        return { status: 200, json: { confirmation } }
      }
      if (method === 'GET' && url === '/api/chat-spaces') {
        return { status: 200, json: [{ id: spaceId, version: '3', archivedAt: null }] }
      }
      if (method === 'PUT' && url === `/api/chat-spaces/${spaceId}/archive`) {
        assert.equal(body.expectedVersion, '3')
        assert.equal(body.archived, true)
        return { status: 200, json: { id: spaceId, version: '4' } }
      }
      if (method === 'GET' && url === '/api/platform/providers') {
        return {
          status: 200,
          json: [{
            name: MODEL.providerName,
            providerType: MODEL.providerType,
            credential: { configured: true },
            baseUrl: 'https://mock.invalid',
          }],
        }
      }
      if (method === 'GET' && url === '/api/platform/models') {
        return {
          status: 200,
          json: [{
            id: modelId,
            name: MODEL.modelName,
            providerName: MODEL.providerName,
            config: { variants: MODEL.variants.map((id) => ({ id })) },
          }],
        }
      }
      if (method === 'POST' && url === '/api/platform/agents') {
        assert.deepEqual(body, {
          name: body.name,
          description: 'Temporary agent for stop partial test.',
          systemPrompt: 'Follow instructions strictly.',
          driver: 'builtin',
          defaultModelId: modelId,
          variant: MODEL.variant,
          tools: [],
          skillIds: [],
          useProjectSkills: false,
          allowDelegation: false,
          subagentIds: [],
          launchArgs: [],
        })
        agentRecord = { id: agentId, name: body.name, version: '0' }
        return { status: 201, json: agentRecord }
      }
      if (method === 'GET' && url === `/api/harness/threads/${threadId}`) {
        if (phase === 'stopped-unconfirmed') {
          postStopReads += 1
          // 首次 stop 后的即时 durable 读取仍看到未确认退出；下一次读取才模拟 ledger confirmation。
          if (postStopReads > 1) confirmExit()
        } else if (phase === 'followup-running') {
          completeFollowUp()
        }
        return snapshotResponse()
      }
      if (method === 'POST' && url === `/api/harness/threads/${threadId}/stop`) {
        if (firstStopRequest === null) {
          assert.ok(activeControlId)
          assert.equal(body.controlId, activeControlId)
          assert.equal(body.expectedVersion, thread.version)
          firstStopRequest = {
            kind: 'stop',
            controlId: body.controlId,
            stopRequestId: body.stopRequestId,
            expectedVersion: body.expectedVersion,
          }
          stopRequests.push(firstStopRequest)
          abortedEntryId = id()
          stopBoundaryEntryId = id()
          entries.push(
            {
              ...sessionEntry('ASSISTANT_ABORTED', {
                message: {
                  role: 'ASSISTANT',
                  contents: [{ type: 'text', text: 'durable partial' }],
                },
              }),
              entryId: abortedEntryId,
            },
            {
              ...sessionEntry('TURN_END', { outcome: 'STOPPED' }),
              entryId: stopBoundaryEntryId,
            },
          )
          thread = {
            ...thread,
            headEntryId: stopBoundaryEntryId,
            version: (BigInt(thread.version) + 1n).toString(),
            executionControl: 'STOPPED',
            status: 'RUNNING',
          }
          phase = 'stopped-unconfirmed'
          return {
            status: 202,
            json: { status: 'STOPPED', thread: { ...thread }, stoppedThreads: [stopReceipt()] },
          }
        }
        assert.equal(body.controlId, firstStopRequest.controlId)
        assert.equal(body.stopRequestId, firstStopRequest.stopRequestId)
        assert.equal(body.expectedVersion, firstStopRequest.expectedVersion)
        stopRequests.push({
          kind: 'replay',
          stopRequestId: body.stopRequestId,
          expectedVersion: body.expectedVersion,
        })
        // 真实 replay 返回 lockedTarget 当前状态；它可能与首次 Stop 响应之间存在退出确认推进。
        if (phase === 'stopped-unconfirmed') confirmExit()
        replayVersion = thread.version
        return {
          status: 202,
          json: { status: 'REPLAYED', thread: { ...thread }, stoppedThreads: [stopReceipt()] },
        }
      }
      throw new Error(`unexpected mock call: ${method} ${url}`)
    },
  }
}

test('registered stop case waits for the stable exit baseline before replay and follow-up', { timeout: 5_000 }, async (t) => {
  // 意图：首次 Stop 只写入 STOPPED 控制并留下 RUNNING；实际 case 必须先等到 IDLE+STOPPED 双观测，
  // 再用原 stopRequestId/expectedVersion 重放，对照收敛基线而不是首次 Stop 响应。
  const ctx = createStopCaseContext()
  installFakeApplicationEvents(t)
  await getCase(CASE_ID).run(ctx)

  assert.equal(ctx.stopRequests.length, 2)
  assert.equal(ctx.stopRequests[0].kind, 'stop')
  assert.equal(ctx.stopRequests[1].kind, 'replay')
  assert.equal(ctx.stopRequests[1].stopRequestId, ctx.stopRequests[0].stopRequestId)
  assert.equal(ctx.stopRequests[1].expectedVersion, ctx.stopRequests[0].expectedVersion)
  assert.equal(ctx.followUpCalls, 1)
  assert.equal(ctx.followUpAfterConvergence, true)
  assert.equal(ctx.deleted.length, 3)

  const afterStop = ctx.artifacts.find((artifact) => artifact.name === 'stop-partial-after-stop.json')
  assert.ok(afterStop, `missing after-stop artifact: ${JSON.stringify(ctx.artifacts.map((a) => a.name))}`)
  const baseline = afterStop.data.exitBaseline
  assert.ok(baseline, `artifact must capture the converged exit baseline: ${JSON.stringify(afterStop.data)}`)
  assert.equal(baseline.status, 'IDLE')
  assert.equal(baseline.executionControl, 'STOPPED')
  assert.equal(baseline.version, (BigInt(afterStop.data.stop.thread.version) + 1n).toString())
  assert.equal(baseline.headEntryId, afterStop.data.stop.thread.headEntryId)
  assert.equal(afterStop.data.replay.status, 'REPLAYED')
  assert.equal(afterStop.data.replay.thread.version, baseline.version)
  assert.equal(afterStop.data.replay.thread.headEntryId, baseline.headEntryId)
  assert.equal(ctx.replayVersion, baseline.version)

  const continued = ctx.artifacts.find((artifact) => artifact.name === 'stop-partial-continue.json')
  assert.ok(continued, `missing continue artifact: ${JSON.stringify(ctx.artifacts.map((a) => a.name))}`)
  assert.equal(continued.data.exitBaseline.version, baseline.version)
  assert.equal(continued.data.exitBaseline.headEntryId, baseline.headEntryId)
})

test('registered stop case times out instead of replaying or resuming an unconfirmed exit', { timeout: 5_000 }, async (t) => {
  // 意图：退出确认永远不收敛时，case 只能超时失败，不能把 STOPPED 控制当作可续写，也不能重放或发 follow-up。
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  installFakeApplicationEvents(t)
  const ctx = createStopCaseContext({ exitConverges: false })
  let failure = null
  let settled = false
  const run = getCase(CASE_ID).run(ctx)
    .then(
      () => {
        settled = true
      },
      (error) => {
        failure = error
        settled = true
      },
    )

  // bootstrap 与 stop 后轮询都依赖 sleep；假时钟必须从 case 启动后持续推进。
  let ticks = 0
  while (!settled && ticks < 1200) {
    await new Promise((resolve) => setImmediate(resolve))
    t.mock.timers.tick(100)
    ticks += 1
  }
  assert.ok(settled, 'case must settle after the bounded quiescent wait')
  await run

  assert.ok(failure, 'unconfirmed exit must fail the case')
  assert.match(failure.message, /thread did not become quiescent/)
  assert.equal(ctx.replayCalls, 0)
  assert.equal(ctx.followUpCalls, 0)
  assert.equal(ctx.deleted.length, 3)
})
