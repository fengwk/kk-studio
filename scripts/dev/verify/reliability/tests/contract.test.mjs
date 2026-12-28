import assert from 'node:assert/strict'
import test from 'node:test'

import { cid } from '../../e2e/lib/http.mjs'
import { assertChatSpaceSessionPlacement } from '../../e2e/lib/harness.mjs'
import { MODELS, TOOL_NAMES, VARIANT } from '../matrix.mjs'
import {
  assertThreadSettings,
  buildNewSessionRequest,
  createReliabilitySession,
  createReliabilitySpace,
} from '../run-agent-matrix.mjs'

test('reliability contract freezes model-visible tool names as the only selectable identity', () => {
  // Test intent: the model-visible name is the single Agent-facing tool identity used by
  // Agent config, permission keys and the catalog; internal resolver tools stay unselectable.
  assert.deepEqual(TOOL_NAMES, ['read', 'write', 'edit', 'shell', 'grep', 'find'])
  assert.equal(TOOL_NAMES.includes('task'), false)
})

test('run-agent-matrix Chat Space Session request freezes explicit placement, Agent, and initial contents', () => {
  const model = fakeModel()
  const prompt = 'repair this case'
  const testCase = { ...fakeCase(model), id: 'fixture-case', casePath: '/workspace/cases/fixture-case' }
  const environmentId = cid()
  const agentId = cid()
  assert.deepEqual(buildNewSessionRequest({ testCase, prompt, environmentId, agentId, cwd: testCase.casePath }), {
    title: 'reliability-fixture-case',
    groupId: null,
    environmentId,
    workspaceMode: 'EXISTING',
    cwd: testCase.casePath,
    agentId,
    contents: [{ type: 'TEXT', text: prompt }],
  })
  assert.throws(
    () => buildNewSessionRequest({ testCase, prompt, environmentId, agentId, cwd: 'relative/case' }),
    /absolute/,
  )
})

test('run-agent-matrix creates a named Chat Space and submits an idempotent, explicitly placed Session', async () => {
  const spaceId = cid()
  const environmentId = cid()
  const agentId = cid()
  const sessionId = cid()
  const threadId = cid()
  const initialCommandId = cid()
  const testCase = { ...fakeCase(fakeModel()), id: 'fixture-case', casePath: '/workspace/cases/fixture-case' }
  let storedCwd = testCase.casePath
  const calls = []
  const ctx = {
    async call(method, requestPath, body, timeoutMs, headers) {
      calls.push({ method, requestPath, body, timeoutMs, headers })
      if (method === 'POST' && requestPath === '/api/chat-spaces') {
        return { status: 200, json: { id: spaceId, title: body.title, version: '0', treeVersion: '0' } }
      }
      if (method === 'POST' && requestPath === `/api/chat-spaces/${spaceId}/sessions`) {
        return { status: 200, json: { sessionId, threadId, treeVersion: '1', initialCommandId } }
      }
      if (method === 'GET' && requestPath === `/api/chat-spaces/${spaceId}/tree`) {
        return { status: 200, json: { groups: [], sessions: [{ id: sessionId, environmentId, workspaceMode: 'EXISTING', cwd: storedCwd, threads: [{ id: threadId, title: 'main', cwd: storedCwd }] }] } }
      }
      throw new Error(`unexpected request: ${method} ${requestPath}`)
    },
  }
  const agent = { id: agentId, name: 'reliability-probe' }
  const space = await createReliabilitySpace(ctx, testCase)
  const receipt = await createReliabilitySession(ctx, {
    spaceId: space.id,
    testCase,
    prompt: 'repair this case',
    agent,
    environmentId,
  })

  assert.equal(space.id, spaceId)
  assert.equal(receipt.initialCommandId, initialCommandId)
  const placement = { environmentId, cwd: testCase.casePath }
  await assertChatSpaceSessionPlacement(ctx, spaceId, receipt.sessionId, placement)
  assert.deepEqual(calls.map(({ method, requestPath }) => [method, requestPath]), [
    ['POST', '/api/chat-spaces'],
    ['POST', `/api/chat-spaces/${spaceId}/sessions`],
    ['GET', `/api/chat-spaces/${spaceId}/tree`],
  ])
  assert.match(calls[0].body.title, /^reliability-fixture-case-[0-9a-f]{8}$/)
  assert.deepEqual(Object.keys(calls[0].body), ['title'])
  assert.equal(calls[0].headers, undefined, 'space creation does not require an idempotency key')
  assert.deepEqual(calls[1].body, {
    title: 'reliability-fixture-case',
    groupId: null,
    environmentId,
    workspaceMode: 'EXISTING',
    cwd: testCase.casePath,
    agentId,
    contents: [{ type: 'TEXT', text: 'repair this case' }],
  })
  assert.match(calls[1].headers['Idempotency-Key'], /^[0-9a-f-]{36}$/)
  storedCwd = '/workspace/wrong'
  await assert.rejects(
    assertChatSpaceSessionPlacement(ctx, spaceId, receipt.sessionId, placement),
    /placement mismatch/,
  )
  storedCwd = testCase.casePath
  const baseSession = { id: sessionId, environmentId, workspaceMode: 'EXISTING', cwd: testCase.casePath, threads: [{ id: threadId, title: 'main', cwd: testCase.casePath }] }
  for (const invalidSession of [
    { ...baseSession, workspaceMode: 'MANAGED' },
    { ...baseSession, workspaceMode: undefined },
    { ...baseSession, threads: [] },
    { ...baseSession, threads: [{ id: threadId, title: 'main', cwd: '/other' }] },
  ]) {
    const badCtx = {
      call: async () => ({ status: 200, json: { groups: [], sessions: [invalidSession] } }),
    }
    await assert.rejects(
      assertChatSpaceSessionPlacement(badCtx, spaceId, sessionId, placement),
      /EXISTING placement mismatch/,
    )
  }
  // Legacy branches alias must never satisfy the threads[].cwd contract.
  const { threads: _threads, ...withoutThreads } = baseSession
  await assert.rejects(
    assertChatSpaceSessionPlacement(
      { call: async () => ({ status: 200, json: { groups: [], sessions: [{ ...withoutThreads, branches: [{ id: threadId, cwd: testCase.casePath }] }] } }) },
      spaceId,
      sessionId,
      placement,
    ),
    /EXISTING placement mismatch/,
  )
})

test('run-agent-matrix contract: accepted snapshot assertions enforce the canonical envelope', () => {
  const chat = fakeChat()
  const model = fakeModel()
  const accepted = acceptedEnvelope(chat, model)
  assert.doesNotThrow(() =>
    assertThreadSettings(accepted, fakeCase(model), chat),
  )
  // 不匹配的 agentName 必须拒绝。
  const mismatchedAgent = structuredClone(accepted)
  mismatchedAgent.thread.branchSettings.agentName = 'other-agent'
  assert.throws(
    () => assertThreadSettings(
      mismatchedAgent,
      fakeCase(model),
      chat,
    ),
    /Thread Agent mismatch/,
  )
  // 非规范执行字段必须被精确的 execution 校验拒绝。
  const invalidExecution = structuredClone(accepted)
  invalidExecution.thread.branchSettings.execution = {
    driver: 'builtin',
    settings: { modelId: chat.defaultModelId, variant: 'high', invalidField: 'unexpected' },
    modelName: model.modelName,
  }
  assert.throws(
    () => assertThreadSettings(
      invalidExecution,
      fakeCase(model),
      chat,
    ),
    /Thread execution mismatch/,
  )
  // 携带未预期字段时，branch settings shape 校验必须拒绝。
  const unexpectedShape = structuredClone(accepted)
  unexpectedShape.thread.branchSettings.unexpected = 'invalid'
  assert.throws(
    () => assertThreadSettings(
      unexpectedShape,
      fakeCase(model),
      chat,
    ),
    /Thread branch settings shape mismatch/,
  )
  // 断言必须拒绝非原子形状：无首条 accepted command 时不可能通过身份/游标校验。
  const nonAtomic = structuredClone(accepted)
  nonAtomic.acceptedCommands = []
  assert.throws(
    () => assertThreadSettings(nonAtomic, fakeCase(model), chat),
    /Thread identity mismatch/,
  )
})

test('accepted Thread requires an enabled root YOLO switch', () => {
  // 查询快照必须投影执行根自指与显式开启的 YOLO 开关。
  const chat = fakeChat()
  const model = fakeModel()
  const accepted = acceptedEnvelope(chat, model)
  for (const corrupt of [
    (thread) => delete thread.yoloEnabled,
    (thread) => (thread.yoloEnabled = false),
    (thread) => (thread.rootThreadId = cid()),
    (thread) => delete thread.rootThreadId,
  ]) {
    const invalid = structuredClone(accepted)
    corrupt(invalid.thread)
    assert.throws(() => assertThreadSettings(invalid, fakeCase(model), chat))
  }
})

// ---------- 最小保真 fixture（只承载被测函数真正读取的字段） ----------

function fakeChat() {
  return {
    agentId: cid(),
    agentName: 'reliability-probe',
    defaultModelId: '11111111-1111-4111-8111-111111111111',
  }
}

function fakeModel() {
  return MODELS.find((model) => model.key === 'm3')
}

function fakeCase(model) {
  return { model }
}

function acceptedEnvelope(chat, model) {
  const threadId = cid()
  return {
    thread: {
      threadId,
      sessionId: cid(),
      headEntryId: cid(),
      version: '1',
      parentThreadId: null,
      rootThreadId: threadId,
      yoloEnabled: true,
      branchSettings: {
        agentId: chat.agentId,
        agentName: chat.agentName,
        driver: 'builtin',
        execution: null,
        modelName: model.modelName,
        variant: model.variant ?? 'default',
      },
      status: 'RUNNING',
      executionControl: 'RUNNABLE',
    },
    acceptedCommands: [{ threadId }],
  }
}
