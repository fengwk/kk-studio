import assert from 'node:assert/strict'
import test from 'node:test'

import { getCase } from '../run-matrix.mjs'
import { problemError } from './fixtures/problem.mjs'

const id = (n) => (9007199254740992n + BigInt(n)).toString()
const userId = id(90)
const otherUserId = id(91)

test('seed case reads the flat Agent contract and checks its decimal Model reference', async () => {
  // Execute the registered case against a faithful catalog response, not a source-text probe.
  const agent = {
    id: id(10), name: 'default-assistant', description: 'fixture', systemPrompt: 'prompt',
    driver: 'builtin', defaultModelId: id(12), variant: 'high',
    tools: [], skillIds: [], useProjectSkills: false, allowDelegation: false, subagentIds: [], launchArgs: [], sharedSpaceCount: 0,
    version: '0', createdAt: 0, updatedAt: 0,
  }
  const providers = Object.entries({
    minimax: 'openai_responses', openai: 'openai_responses', xai: 'openai_responses',
    deepseek: 'openai', google: 'google', anthropic: 'anthropic', zai: 'openai',
    'minimax-anthropic': 'anthropic',
  }).map(([name, providerType], i) => ({
    id: id(20 + i), name, description: 'fixture', providerType, credential: { configured: false },
    modelCallTimeoutMillis: null, modelCallIdleTimeoutMillis: null, modelHttpRetryStatusCodes: null,
    version: '0', createdAt: 0, updatedAt: 0,
  }))
  const ctx = {
    vars: {},
    async call(method, path) {
      assert.equal(method, 'GET')
      if (path.startsWith('/api/platform/agents')) {
        return { json: [agent] }
      }
      if (path === '/api/platform/models') {
        return { json: [{ id: id(12), name: 'MiniMax-M2.7', config: { variants: [{ id: 'high' }] } }] }
      }
      assert.equal(path, '/api/platform/providers')
      return { json: providers }
    },
  }
  await getCase('seed.agent_and_provider').run(ctx)
  assert.equal(ctx.vars.agent.defaultModelId, id(12))
  agent.defaultModelId = id(13)
  await assert.rejects(getCase('seed.agent_and_provider').run(ctx), /must reference the seeded Model/)
  agent.defaultModelId = '00000000-0000-0000-0000-000000000012'
  await assert.rejects(getCase('seed.agent_and_provider').run(ctx), /canonical non-negative decimal/)
  agent.defaultModelId = id(12)
  agent.model = 'fixture-model'
  await assert.rejects(getCase('seed.agent_and_provider').run(ctx), /AgentDTO/)
})

/**
 * 只 fake HTTP 的 Request Summary 后端：按当前契约建模 GET 只读摘要、空闲/非所有者 messages=null、
 * 进行中具体消息、缺失 Thread 的 404、POST 的 405，以及模型/目录/会话清理所需的最小控制面。
 */
function requestSummaryFixture() {
  const ownerId = userId
  const env = {
    id: id(11),
    name: 'fixture-env',
    status: 'READY',
    statusExpiresAt: null,
    homeDirectory: '/workspace/fixture',
  }
  const requests = []
  let settings = {
    version: '1',
    tool: {},
    aiRuntime: {},
    environment: {},
    backendNetwork: { allowedPrivateDestinations: '' },
    storageMedia: {},
    mux: {},
    advanced: {},
  }
  let provider = null
  let model = null
  let agent = null
  let space = null
  let session = null
  let thread = null
  let active = false
  let stopped = false
  let memberAdded = false
  let trashed = false
  let sessionTitle
  const confirmation = '00000000-0000-4000-8000-000000000001'
  const handle = async (method, path, body, headers, actorId) => {
    requests.push({ method, path, body, headers, actorId })
    const pathname = new URL(path, 'http://fixture.local').pathname
    if (method === 'GET' && pathname === '/api/platform/settings') {
      return { status: 200, json: settings }
    }
    if (method === 'PUT' && pathname === '/api/platform/settings') {
      assert.equal(body.expectedVersion, settings.version)
      settings = {
        ...body,
        version: String(Number(settings.version) + 1),
      }
      delete settings.expectedVersion
      return { status: 200, json: settings }
    }
    if (method === 'GET' && pathname === '/api/platform/environments') {
      return { status: 200, json: [env] }
    }
    if (method === 'POST' && pathname === '/api/platform/providers') {
      provider = { ...body, version: '1' }
      return { status: 200, json: provider }
    }
    if (method === 'POST' && pathname === '/api/platform/models') {
      model = { ...body, id: id(12), version: '1' }
      return { status: 200, json: model }
    }
    if (method === 'POST' && pathname === '/api/platform/agents') {
      agent = { ...body, id: id(10), version: '1' }
      return { status: 200, json: agent }
    }
    if (method === 'GET' && pathname === '/api/platform/agents') {
      return { status: 200, json: agent ? [agent] : [] }
    }
    if (method === 'DELETE' && pathname === `/api/platform/agents/${agent?.id}`) {
      agent = null
      return { status: 200, json: null }
    }
    if (method === 'DELETE' && pathname.startsWith('/api/platform/models/')) {
      model = null
      return { status: 200, json: null }
    }
    if (method === 'DELETE' && pathname.startsWith('/api/platform/providers/')) {
      provider = null
      return { status: 200, json: null }
    }
    if (method === 'POST' && pathname === '/api/chat-spaces') {
      space = { id: id(1), title: body.title, version: '0', archivedAt: null }
      return { status: 200, json: { ...space } }
    }
    if (method === 'PUT' && pathname === `/api/chat-spaces/${space?.id}/agents/${agent?.id}`) {
      return { status: 200, json: null }
    }
    if (method === 'PUT' && pathname === `/api/chat-spaces/${space?.id}/environments/${env.id}`) {
      return { status: 200, json: null }
    }
    if (method === 'PUT' && pathname === `/api/chat-spaces/${space?.id}/members/${otherUserId}`) {
      assert.deepEqual(body, { role: 'MEMBER' })
      memberAdded = true
      return { status: 200, json: null }
    }
    if (method === 'POST' && pathname === `/api/chat-spaces/${space?.id}/sessions`) {
      assert.match(headers['Idempotency-Key'], /^[\da-f-]{36}$/)
      assert.equal(body.title.startsWith('request-summary-'), true)
      sessionTitle = body.title
      const { groupId, ...request } = body
      assert.equal(groupId ?? null, null)
      assert.deepEqual(
        { ...request, title: 'fixture' },
        {
          title: 'fixture',
          environmentId: env.id,
          workspaceMode: 'EXISTING',
          cwd: env.homeDirectory,
          agentId: agent.id,
          contents: null,
        },
      )
      session = { sessionId: id(3), threadId: id(4) }
      const { threadId, sessionId } = session
      thread = {
        threadId,
        sessionId,
        headEntryId: id(2),
        parentThreadId: null,
        name: 'main',
        version: '1',
        status: 'IDLE',
        executionControl: 'RUNNABLE',
        rootThreadId: threadId,
        yoloEnabled: false,
      }
      return { status: 201, json: session }
    }
    if (method === 'GET' && pathname === `/api/harness/threads/${thread?.threadId}`) {
      assert.equal(actorId, ownerId)
      return {
        status: 200,
        json: {
          thread: {
            ...thread,
            status: active ? 'RUNNING' : 'IDLE',
            version: active ? '2' : stopped ? '3' : '1',
          },
          entries: [],
          queuedCommands: [],
          activeControlId: active ? id(55) : null,
          activeAssistantOutput: active
            ? {
              generationId: id(50), turnStartEntryId: id(51), requestHeadEntryId: id(52), status: 'RUNNING',
              attempt: 1, sequence: '1', contents: [], error: null, resultEntryId: null, createdAt: 1, updatedAt: 1,
            }
            : null,
          toolInvocations: [],
          generationFailures: [],
          stopReceipts: [],
        },
      }
    }
    if (method === 'POST' && pathname === `/api/harness/threads/${thread?.threadId}/turns`) {
      assert.equal(typeof headers['Idempotency-Key'], 'string')
      assert.equal(headers['Idempotency-Key'].length > 0, true)
      assert.equal(body.expectedHeadEntryId, id(2))
      assert.equal(body.agentId, agent.id)
      assert.equal(body.contents.length, 1)
      assert.equal(body.contents[0].type, 'TEXT')
      assert.equal(body.contents[0].text.startsWith('REQUEST-SUMMARY-'), true)
      assert.deepEqual(Object.keys(body).sort(), ['agentId', 'contents', 'expectedHeadEntryId'])
      assert.equal(typeof provider?.baseUrl, 'string')
      const providerResponse = await fetch(`${provider.baseUrl}/chat/completions`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ model: model.modelId, messages: [{ role: 'user', content: body.contents[0].text }] }),
      })
      assert.equal(providerResponse.status, 200)
      void providerResponse.body?.cancel().catch(() => {})
      active = true
      return {
        status: 200,
        json: {
          sessionId: session.sessionId,
          threadId: thread.threadId,
          controlId: id(55),
          commandSequence: '1',
        },
      }
    }
    if (method === 'POST' && pathname === `/api/harness/threads/${thread?.threadId}/stop`) {
      assert.equal(body.controlId, id(55))
      assert.equal(body.expectedVersion, '2')
      active = false
      stopped = true
      return { status: 202, json: {
        status: 'STOPPED', thread: { ...thread, headEntryId: id(56), version: '3' },
        stoppedThreads: [{ threadId: thread.threadId, stopRequestId: body.stopRequestId,
          stopBoundaryEntryId: id(56), cancelledCommandCount: 0, cancelledInputs: [] }],
      } }
    }
    if (pathname === `/api/harness/builtin/threads/${thread?.threadId}/request-summary`) {
      if (method !== 'GET') {
        throw problemError(405, 'validation', 'Method Not Allowed', pathname)
      }
      assert.equal(actorId === ownerId || actorId === otherUserId, true)
      return {
        status: 200,
        json: {
          messages: actorId !== ownerId ? null : active ? [{ role: 'USER', contentCount: 1 }] : null,
        },
      }
    }
    if (pathname.startsWith('/api/harness/builtin/threads/') && pathname.endsWith('/request-summary')) {
      if (method !== 'GET') {
        throw problemError(405, 'validation', 'Method Not Allowed', pathname)
      }
      throw problemError(404, 'not_found', 'Thread not found', pathname, 'RESOURCE_NOT_FOUND')
    }
    if (method === 'GET' && pathname === `/api/chat-spaces/${space?.id}/tree`) {
      return { status: 200, json: { groups: [], sessions: session && !trashed ? [{ id: session.sessionId, groupId: null }] : [] } }
    }
    if (method === 'DELETE' && pathname === `/api/chat-spaces/${space?.id}/sessions/${session?.sessionId}`) {
      assert.equal(actorId, ownerId)
      assert.equal(path, `${pathname}?expectedGroupId=root`)
      trashed = true
      return { status: 204, json: null }
    }
    const trash = `/api/chat-spaces/${space?.id}/trash/${session?.sessionId}`
    if (method === 'POST' && pathname === `${trash}/delete-confirmation`) {
      assert.equal(actorId, ownerId)
      assert.ok(trashed)
      return { status: 200, json: {
        confirmation,
        sessions: [{ id: session.sessionId, title: sessionTitle }],
        threads: [{ id: thread.threadId, sessionId: session.sessionId, rootId: thread.threadId, headId: id(56) }],
      } }
    }
    if (method === 'DELETE' && pathname === trash) {
      assert.equal(actorId, ownerId)
      assert.equal(headers['Trash-Confirmation'], confirmation)
      session = null
      return { status: 204, json: null }
    }
    throw new Error(`unexpected call ${method} ${pathname}`)
  }
  const requestAs = (actorId, path, options = {}) => handle(
    options.method || 'GET',
    path,
    options.body,
    options.headers,
    actorId,
  )
  const ctx = {
    writeArtifact() {},
    call(method, path, body) {
      return handle(method, path, body, {}, ownerId)
    },
    request(path, options = {}) {
      return requestAs(ownerId, path, options)
    },
    async createUser() {
      return {
        user: { id: otherUserId },
        call(method, path, body) {
          return handle(method, path, body, {}, otherUserId)
        },
        request(path, options = {}) {
          return requestAs(otherUserId, path, options)
        },
      }
    },
  }
  return {
    ctx,
    requests,
    state: () => ({ provider, model, agent, active, stopped, memberAdded, session }),
  }
}

test('request summary case executes owner-scoped idle/in-progress snapshots without writes', async () => {
  // 测试意图：真实执行 thread.request_summary_contract（只 fake HTTP），证明空闲与非所有者显式
  // messages=null、进行中返回具体消息、读取不改变 Thread 快照且只触发一次 Provider 请求。
  const fake = requestSummaryFixture()
  await getCase('thread.request_summary_contract').run(fake.ctx)
  const state = fake.state()
  assert.equal(state.memberAdded, true)
  assert.equal(state.provider, null)
  assert.equal(state.model, null)
  assert.equal(state.agent, null)
  assert.equal(state.session, null, 'cleanup must permanently delete its fixture from Trash')
  const summaryReads = fake.requests.filter(
    (request) => request.method === 'GET' && request.path.endsWith('/request-summary'),
  )
  assert.deepEqual(
    summaryReads.map((request) => request.actorId),
    [userId, userId, otherUserId],
  )
  assert.equal(
    fake.requests.filter((request) => request.method === 'POST' && request.path.endsWith('/turns')).length,
    1,
  )
})

test('missing thread case rejects GET with 404 and POST with 405 through the new route', async () => {
  // 测试意图：证明缺失 Thread 的只读摘要仍按 404 not_found + RESOURCE_NOT_FOUND 隐藏存在性。
  const fake = requestSummaryFixture()
  await getCase('thread.request_summary_missing_thread').run(fake.ctx)
  assert.deepEqual(
    fake.requests.map((request) => [request.method, request.path.endsWith('/request-summary')]),
    [['GET', true], ['POST', true]],
  )
})
