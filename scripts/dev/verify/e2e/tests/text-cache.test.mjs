import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'

import { createChatSpace } from '../lib/harness.mjs'
import { cid } from '../lib/http.mjs'
import { REAL_MODEL_DEFINITIONS } from '../lib/real-models.mjs'
import { getCase } from '../run-matrix.mjs'

const usages = JSON.parse(readFileSync(new URL('./resources/text-cache/usage.json', import.meta.url), 'utf8'))
const workspace = '/fixture/workspace'
test.beforeEach((t) => {
  const previous = process.env.DAEMON_ENV_ROOT
  process.env.DAEMON_ENV_ROOT = workspace
  t.after(() => {
    if (previous === undefined) delete process.env.DAEMON_ENV_ROOT
    else process.env.DAEMON_ENV_ROOT = previous
  })
})

// 完整执行已注册 case；只模拟 HTTP 边界，保留真实 harness DTO 校验与两次稳定快照轮询。
function mockContext(def, { hitAt = 2, fault } = {}) {
  let id = 100n
  const nextId = () => String(++id)
  const artifacts = []
  const deleted = []
  const spaceId = nextId()
  const environmentId = nextId()
  const agentId = nextId()
  const modelId = nextId()
  const userId = nextId()
  let thread
  let entries = []
  let requestCount = 0
  let snapshotReads = 0
  let agentRecord = null
  let trashed = false
  const confirmation = cid()
  const spacePath = `/api/chat-spaces/${spaceId}`
  const trashPath = () => `${spacePath}/trash/${thread?.sessionId}`
  const response = (json, status = 200) => ({ status, json })
  const entry = (entryType, payload) => ({
    entryId: nextId(), sessionId: thread.sessionId, entryType, payload, usageCost: null,
  })
  return {
    userId,
    async createSpace(title) {
      return (await createChatSpace(this, { title })).id
    },
    artifacts,
    deleted,
    get requestCount() { return requestCount },
    writeArtifact(name, text) {
      artifacts.push({ name, data: JSON.parse(text) })
    },
    async request(url, options = {}) {
      const method = options.method || 'GET'
      if (method === 'DELETE' && url === trashPath()) {
        assert.ok(trashed)
        assert.deepEqual(options.headers, { 'Trash-Confirmation': confirmation })
        deleted.push(url)
        return response(null, 204)
      }
      if (method === 'PUT' && url === `/api/chat-spaces/${spaceId}/agents/${agentId}`) return response(null, 204)
      if (method === 'PUT' && url === `/api/chat-spaces/${spaceId}/environments/${environmentId}`) return response(null, 204)
      if (method === 'POST' && url === '/api/chat-spaces') {
        return response({ id: spaceId, title: options.body.title, version: '0', archivedAt: null })
      }
      if (method === 'POST' && url === `/api/chat-spaces/${spaceId}/sessions`) {
        assert.deepEqual(Object.keys(options.body), ['title', 'groupId', 'environmentId', 'workspaceMode', 'cwd', 'agentId', 'contents'])
        assert.equal(options.body.workspaceMode, 'EXISTING')
        assert.equal(options.body.environmentId, environmentId)
        assert.equal(options.body.agentId, agentId)
        assert.equal(options.body.cwd, workspace)
        const sessionId = nextId()
        const threadId = nextId()
        thread = { threadId, sessionId, name: 'cache-test', parentThreadId: null,
          status: 'IDLE', executionControl: 'RUNNABLE', rootThreadId: threadId, yoloEnabled: false }
        requestCount = 1
        snapshotReads = 0
        const text = options.body.contents[0].text
        const marker = text.match(/MARKER-[\w-]+/)[0]
        const hit = requestCount === hitAt
        const usage = def.providerType === 'anthropic'
          ? usages[hit ? 'anthropicHit' : 'anthropicMiss'] : usages[hit ? 'hit' : 'miss']
        entries = [
          entry('ROOT', {}),
          entry('TURN_START', {}),
          entry('MESSAGE', { message: { role: 'USER', contents: [{ type: 'text', text }] } }),
          entry('MESSAGE', { message: { role: 'ASSISTANT', contents: [{ type: 'text', text: marker }] },
            assistantMetadata: { usage: { ...usage, extraProviderData: 'excluded' } } }),
          entry('TURN_END', { outcome: 'COMPLETED', continueModel: false }),
        ]
        thread = { ...thread, headEntryId: entries.at(-1).entryId, version: '1' }
        return response({ sessionId, threadId })
      }
      if (method === 'POST' && url === `/api/harness/threads/${thread?.threadId}/turns`) {
        assert.match(options.headers['Idempotency-Key'], /^[0-9a-f-]{36}$/i)
        assert.equal(options.body.expectedHeadEntryId, thread.headEntryId)
        assert.equal(options.body.agentId, agentId)
        assert.equal(options.body.contents.length, 1)
        requestCount++
        snapshotReads = 0
        const text = options.body.contents[0].text
        const marker = text.match(/MARKER-[\w-]+/)[0]
        const hit = requestCount === hitAt
        const usage = def.providerType === 'anthropic'
          ? usages[hit ? 'anthropicHit' : 'anthropicMiss'] : usages[hit ? 'hit' : 'miss']
        const end = { outcome: 'COMPLETED', continueModel: false }
        if (requestCount === 2 && fault === 'outcome') end.outcome = 'FAILED'
        if (requestCount === 2 && fault === 'continueModel') end.continueModel = true
        const sequence = String(requestCount)
        entries.push(
          entry('TURN_START', {}),
          entry('MESSAGE', { message: { role: 'USER', contents: [{ type: 'text', text }] } }),
          entry('MESSAGE', { message: { role: 'ASSISTANT', contents: [{ type: 'text', text: marker }] },
            assistantMetadata: { usage: { ...usage, extraProviderData: 'excluded' } } }),
        )
        if (!(requestCount === 2 && fault === 'missingEnd')) entries.push(entry('TURN_END', end))
        thread = { ...thread, headEntryId: entries.at(-1).entryId, version: String(requestCount) }
        return response({ sessionId: thread.sessionId, threadId: thread.threadId,
          controlId: nextId(), commandSequence: sequence })
      }
      throw new Error(`Unexpected mock request: ${method} ${url}`)
    },
    async call(method, url, body) {
      if (method === 'DELETE' && url === `${spacePath}/sessions/${thread?.sessionId}?expectedGroupId=root`) {
        trashed = true
        deleted.push(url)
        return response(null, 204)
      }
      if (method === 'POST' && url === `${trashPath()}/delete-confirmation`) {
        assert.ok(trashed)
        return response({ confirmation })
      }
      if (method === 'DELETE' && url === `/api/platform/agents/${agentId}?expectedVersion=0`) {
        deleted.push(url)
        return response(null, 204)
      }
      if (method === 'GET' && url === `${spacePath}/tree`) {
        return response({ groups: [], sessions: thread && !trashed ? [{ id: thread.sessionId }] : [] })
      }
      if (method === 'GET' && url === '/api/chat-spaces') {
        return response([{ id: spaceId, title: 'fixture', version: '3', archivedAt: null }])
      }
      if (method === 'PUT' && url === `/api/chat-spaces/${spaceId}/archive`) {
        assert.deepEqual(body, { archived: true, expectedVersion: '3' })
        return response({ id: spaceId, version: '4', archivedAt: 1 })
      }
      if (method === 'PUT' && url.startsWith(`/api/chat-spaces/${spaceId}/agents/`)) return response(null)
      if (method === 'PUT' && url.startsWith(`/api/chat-spaces/${spaceId}/environments/`)) return response(null)
      if (url === '/api/platform/providers') {
        return response([{ name: def.providerName, providerType: def.providerType,
          credential: { configured: true }, baseUrl: 'https://mock.invalid' }])
      }
      if (url === '/api/platform/environments') {
        return response([{ id: environmentId, name: 'fixture-env', status: 'READY', statusExpiresAt: null }])
      }
      if (url === '/api/platform/models') {
        return response([{ id: modelId, providerName: def.providerName, name: def.modelName,
          config: { variants: def.variants.map((id) => ({ id })) } }])
      }
      if (method === 'POST' && url === '/api/platform/agents') {
        assert.deepEqual(body.tools, [])
        assert.equal(body.driver, 'builtin')
        assert.equal(body.defaultModelId, modelId)
        assert.equal(body.variant, def.variant)
        agentRecord = { id: agentId, name: body.name, version: '0',
          driver: 'builtin', defaultModelId: modelId, variant: def.variant }
        return response(agentRecord, 201)
      }
      if (method === 'GET' && url === '/api/platform/agents') return response(agentRecord ? [agentRecord] : [])
      if (method === 'GET' && url === `/api/harness/threads/${thread?.threadId}`) {
        snapshotReads++
        const snapshot = { thread, entries, activeAssistantOutput: null, queuedCommands: [], toolInvocations: [] }
        // 稳定轮询之后的独立快照发生变化，验证 case 自身也会拒绝新出现的 active work。
        if (requestCount === 2 && snapshotReads === 3) {
          if (fault === 'activeInvocation') snapshot.activeAssistantOutput = { generationId: nextId() }
          if (fault === 'queuedCommands') snapshot.queuedCommands = [{ sequence: '3' }]
          if (fault === 'status') snapshot.thread = { ...thread, status: 'RUNNING' }
        }
        return response(snapshot)
      }
      throw new Error(`Unexpected mock call: ${method} ${url}`)
    },
  }
}

for (const def of REAL_MODEL_DEFINITIONS) {
  test(`${def.idSuffix}: registered text_cache hit preserves allowlisted evidence and real gate`, async () => {
    // 意图：四协议真正执行注册 case，命中即停，验证七字段 allowlist 与单请求 ratio（含长缓存写入）。
    const c = getCase(`real.text_cache.${def.idSuffix}`)
    assert.deepEqual([...c.requires], ['real'])
    const ctx = mockContext(def)
    await c.run(ctx)
    assert.equal(ctx.requestCount, 2)
    assert.equal(ctx.deleted.length, 3)
    assert.equal(ctx.artifacts.length, 2)
    const artifact = ctx.artifacts.at(-1)
    assert.equal(artifact.name, `real-text-cache-${def.idSuffix}.json`)
    assert.deepEqual(Object.keys(artifact.data).sort(),
      ['modelDef', 'threadId', 'cachePolicy', 'cacheOutcome', 'modelRequestCount', 'rounds'].sort())
    assert.equal(artifact.data.cachePolicy, def.providerType === 'google' ? 'observed' : 'required')
    assert.equal(artifact.data.cacheOutcome, 'HIT')
    assert.equal(artifact.data.modelRequestCount, 2)
    assert.deepEqual(artifact.data.rounds.map((round) => round.ordinal), [1, 2])
    assert.equal(artifact.data.rounds[1].cacheReadRatio, def.providerType === 'anthropic' ? 0.2 : 1 / 3)
    assert.deepEqual(artifact.data.rounds[0].usage,
      def.providerType === 'anthropic' ? usages.anthropicMiss : usages.miss)
    assert.deepEqual(artifact.data.rounds[1].usage,
      def.providerType === 'anthropic' ? usages.anthropicHit : usages.hit)
    assert.equal(ctx.artifacts[0].data.cacheOutcome, 'NOT_EVALUATED')
    assert.equal(JSON.stringify(artifact).includes('excluded'), false)
    assert.equal(JSON.stringify(artifact).includes('mock.invalid'), false)
    assert.equal(JSON.stringify(artifact).includes('MARKER-'), false)
  })
}

for (const suffix of ['deepseek_chat', 'google_gemini']) {
  test(`${suffix}: no hit has explicit outcome and fixed budget`, async () => {
    // 意图：DeepSeek 四次无命中必须失败但保留全部数值；Gemini 两次无命中仍通过且不误报 HIT。
    const def = REAL_MODEL_DEFINITIONS.find((candidate) => candidate.idSuffix === suffix)
    const ctx = mockContext(def, { hitAt: Infinity })
    const run = getCase(`real.text_cache.${suffix}`).run(ctx)
    if (suffix === 'deepseek_chat') await assert.rejects(run, /at least one follow-up/)
    else await run
    const budget = suffix === 'deepseek_chat' ? 4 : 2
    assert.equal(ctx.requestCount, budget)
    assert.equal(ctx.artifacts.length, budget)
    const evidence = ctx.artifacts.at(-1).data
    assert.equal(evidence.modelRequestCount, budget)
    assert.equal(evidence.cacheOutcome, 'NOT_OBSERVED')
    assert.deepEqual(evidence.rounds.map((round) => round.ordinal), Array.from({ length: budget }, (_, i) => i + 1))
    assert.ok(evidence.rounds.every((round) => round.cacheReadRatio === 0))
    assert.equal(ctx.deleted.length, 3)
  })
}

test('DeepSeek hit on final allowed follow-up retains all four observations', async () => {
  // 意图：最多三轮 follow-up 的末轮命中应通过，前面 miss 不得提前失败或触发额外请求。
  const def = REAL_MODEL_DEFINITIONS.find((candidate) => candidate.idSuffix === 'deepseek_chat')
  const ctx = mockContext(def, { hitAt: 4 })
  await getCase(`real.text_cache.${def.idSuffix}`).run(ctx)
  assert.equal(ctx.requestCount, 4)
  assert.deepEqual(ctx.artifacts.map((artifact) => artifact.data.cacheOutcome),
    ['NOT_EVALUATED', 'NOT_OBSERVED', 'NOT_OBSERVED', 'HIT'])
  assert.equal(ctx.artifacts.at(-1).data.modelRequestCount, 4)
})

for (const [fault, error] of [
  ['outcome', /COMPLETED TURN_END/],
  ['continueModel', /COMPLETED TURN_END/],
  ['missingEnd', /COMPLETED TURN_END/],
  ['activeInvocation', /no active model invocation/],
  ['queuedCommands', /queued commands must be empty/],
  ['status', /snapshot thread must be IDLE/],
]) {
  test(`follow-up rejects ${fault} despite valid marker, usage and previous completed turn`, async () => {
    // 意图：不能借首轮 TURN_END 或稳定轮询的旧快照通过新轮次验收，失败保留首轮且清理资源。
    const def = REAL_MODEL_DEFINITIONS.find((candidate) => candidate.idSuffix === 'deepseek_chat')
    const ctx = mockContext(def, { fault })
    await assert.rejects(getCase(`real.text_cache.${def.idSuffix}`).run(ctx), error)
    assert.equal(ctx.requestCount, 2)
    assert.equal(ctx.artifacts.length, 1)
    assert.equal(ctx.artifacts[0].data.modelRequestCount, 1)
    assert.equal(ctx.artifacts[0].data.cacheOutcome, 'NOT_EVALUATED')
    assert.equal(ctx.deleted.length, 3)
  })
}
