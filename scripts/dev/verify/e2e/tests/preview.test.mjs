import assert from 'node:assert/strict'
import test from 'node:test'

import { createChatSpace } from '../lib/harness.mjs'
import { getCase } from '../run-matrix.mjs'
import { problemError } from './fixtures/problem.mjs'

const id = (n) => `00000000-0000-0000-0000-${String(n).padStart(12, '0')}`
const userId = id(90)

test('seed case reads the flat Agent contract and checks its UUID-based Model reference', async () => {
  // Execute the registered case against a faithful catalog response, not a source-text probe.
  const agent = {
    id: id(10), name: 'default-assistant', description: 'fixture', systemPrompt: 'prompt',
    driver: 'builtin', defaultModelId: id(12), variant: 'high',
    tools: [], skillIds: [], useProjectSkills: false, subagentIds: [], launchArgs: [], sharedSpaceCount: 0,
    version: '0', createdAt: 0, updatedAt: 0,
  }
  const providers = Object.entries({
    minimax: 'openai_responses', openai: 'openai_responses', xai: 'openai_responses',
    deepseek: 'openai', google: 'google', anthropic: 'anthropic', zai: 'openai',
    'minimax-anthropic': 'anthropic',
  }).map(([name, providerType], i) => ({
    id: id(20 + i), name, description: 'fixture', providerType, credential: { configured: false },
    modelCallTimeoutMillis: null, modelCallIdleTimeoutMillis: null, modelHttpRetryStatusCodes: null,
    promptCacheRetentions: ['NONE', 'SHORT'], version: '0', createdAt: 0, updatedAt: 0,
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
  agent.defaultModelId = id(12)
  agent.model = 'fixture-model'
  await assert.rejects(getCase('seed.agent_and_provider').run(ctx), /AgentDTO/)
})

/**
 * 只 fake HTTP 的 Model Request Debug 后端：按当前契约建模只读 POST（草稿 model/environmentName
 * 回显、无活动回合的安全空投影）与缺 model / 非 canonical environmentName
 * 的 400、GET 的 405，用来真实执行 `thread.model_request_debug_draft_settings` case。
 */
function modelRequestDebugFixture() {
  const agent = {
    id: id(10),
    name: 'fixture-agent',
    driver: 'builtin',
    defaultModelId: id(12),
    variant: 'default',
  }
  const model = {
    id: id(12),
    providerName: 'fixture-provider',
    name: 'fixture-model',
    config: { defaultVariant: 'default' },
    version: '1',
  }
  const requests = []
  let space = null
  let session = null
  let thread = null
  const call = async (method, path, body) => {
    requests.push({ method, path, body })
    const pathname = new URL(path, 'http://fixture.local').pathname
    if (method === 'GET' && pathname === '/api/platform/agents') {
      return { status: 200, json: [agent] }
    }
    if (method === 'GET' && pathname === '/api/platform/models') {
      return { status: 200, json: [model] }
    }
    if (method === 'GET' && pathname === '/api/platform/environments') {
      return { status: 200, json: [{ id: id(11), name: 'fixture-env', ready: true, status: 'READY', statusExpiresAt: null, homeDirectory: '/workspace/fixture' }] }
    }
    if (method === 'POST' && pathname === '/api/chat-spaces') {
      space = { id: id(1), title: body.title, version: '0', treeVersion: '0', archivedAt: null }
      return { status: 200, json: { ...space } }
    }
    if (method === 'PUT' && pathname === `/api/chat-spaces/${space?.id}/agents/${agent.id}`) {
      return { status: 200, json: null }
    }
    if (method === 'PUT' && pathname === `/api/chat-spaces/${space?.id}/environments/${id(11)}`) {
      return { status: 200, json: null }
    }
    if (method === 'POST' && pathname === `/api/chat-spaces/${space?.id}/sessions`) {
      assert.deepEqual(body, {
        title: 'model request debug', groupId: null, environmentId: id(11), cwd: '/workspace/fixture', agentId: agent.id, contents: null,
      })
      session = { sessionId: id(3), threadId: id(4), initialCommandId: null, treeVersion: '1' }
      const { threadId, sessionId } = session
      thread = {
        threadId,
        sessionId,
        headEntryId: id(2),
        parentThreadId: null,
        name: 'main',
        version: '1',
        nextCommandSequence: '1',
        status: 'IDLE',
        executionControl: 'RUNNABLE',
        rootThreadId: threadId, yoloEnabled: false,
      }
      return { status: 201, json: session }
    }
    if (method === 'GET' && pathname === `/api/harness/threads/${thread?.threadId}`) {
      return {
        status: 200,
        json: {
          thread: { ...thread },
          entries: [],
          queuedCommands: [],
          activeAssistantOutput: null,
          toolInvocations: [],
          generationFailures: [],
          stopReceipts: [],
        },
      }
    }
    if (pathname === `/api/harness/builtin/threads/${thread.threadId}/model-request-debug`) {
      if (method === 'GET') {
        throw problemError(405, 'validation', 'Method Not Allowed', pathname)
      }
      assert.equal(method, 'POST')
      if (body.model == null) {
        throw problemError(400, 'validation', 'model must not be null', pathname)
      }
      if (body.environmentName != null && String(body.environmentName).includes('/')) {
        throw problemError(
          400,
          'validation',
          "environmentName must not contain '/'",
          pathname,
        )
      }
      return {
        status: 200,
        json: {
          kind: 'NEXT_REQUEST_PREVIEW',
          generatedAt: Date.parse('2026-10-02T00:00:00Z'),
          model: body.model,
          environmentName: body.environmentName ?? null,
          systemInstruction: '',
          tools: [],
          subagents: [],
          cacheControl: null,
          planningError: 'REQUEST_PREVIEW_UNAVAILABLE',
          frozenInvocation: null,
        },
      }
    }
    if (method === 'GET' && pathname === `/api/chat-spaces/${space?.id}/tree`) {
      return { status: 200, json: { treeVersion: '1', groups: [], items: [] } }
    }
    if (method === 'DELETE' && pathname === `/api/chat-spaces/${space?.id}/sessions/${session?.sessionId}`) {
      return { status: 200, json: { treeVersion: '2' } }
    }
    throw new Error(`unexpected call ${method} ${pathname}`)
  }
  const request = async (path, options = {}) => {
    requests.push({ method: options.method || 'GET', path, body: options.body, headers: options.headers })
    return call(options.method || 'GET', path, options.body)
  }
  const ctx = {
    call,
    request,
    async createSpace(title) {
      return (await createChatSpace(this, { title })).id
    },
  }
  return { ctx, requests }
}

test('model request debug case executes the draft wire and read-only invariants', async () => {
  // 测试意图：真实执行 thread.model_request_debug_draft_settings（只 fake HTTP），证明它发送
  // {model, environmentName:null} 草稿、GET 被 405 拒绝，并且查询前后 head/version/sequence 不变。
  const fake = modelRequestDebugFixture()
  await getCase('thread.model_request_debug_draft_settings').run(fake.ctx)

  const debugPosts = fake.requests.filter(
    (request) => request.method === 'POST' && request.path.endsWith('/model-request-debug'),
  )
  assert.ok(debugPosts.length >= 1)
  const draft = debugPosts[0].body
  assert.deepEqual(draft.model, {
    modelName: 'fixture-model',
    variant: 'default',
  })
  // environmentName 是 required-nullable：显式出现且为 null。
  assert.equal(Object.hasOwn(draft, 'environmentName'), true)
  assert.equal(draft.environmentName, null)
  // 缺 model 与非 canonical environmentName 的拒绝请求确实被发出。
  assert.ok(debugPosts.some((request) => request.body.model == null))
  assert.ok(debugPosts.some((request) => request.body.environmentName === 'bad/name'))
  assert.ok(
    fake.requests.some(
      (request) =>
        request.method === 'GET' && request.path.endsWith('/model-request-debug'),
    ),
  )
})
