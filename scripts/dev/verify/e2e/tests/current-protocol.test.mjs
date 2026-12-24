import assert from 'node:assert/strict'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { getCase, parseArgs } from '../run-matrix.mjs'
import { submitTurn } from '../lib/harness.mjs'

const identity = {
  type: 'connected',
  eventNodeId: '11111111-1111-4111-8111-111111111111',
  connectionId: '22222222-2222-4222-8222-222222222222',
  heartbeatIntervalMillis: '20000',
}

// 执行真实 case，仅替换同步 workspace WebSocket contract；帧形状与原生 Node WebSocket 一致。
async function heartbeat(frames) {
  let requestedPath
  const socket = new EventTarget()
  socket.readyState = 1
  socket.close = () => { socket.readyState = 3 }
  const ctx = {
    openWebSocket(path) {
      requestedPath = path
      queueMicrotask(() => {
        for (const frame of frames) socket.dispatchEvent(new MessageEvent('message', { data: JSON.stringify(frame) }))
      })
      return socket
    },
    writeArtifact() {},
  }
  await getCase('events.heartbeat_keepalive').run(ctx)
  assert.equal(requestedPath, '/ws/client')
}

test('ChatSpace cases require tools and submit Start/Append using production turn bodies', async () => {
  // 测试意图：这三个模型/API 场景退出默认 daemonless L1；Start 与 Append 都必须走 turn endpoint 的显式身份。
  for (const id of [
    'thread.queued_command_batch',
    'model.attempt_failure_visibility',
    'interaction.pending_input_contract',
  ]) {
    assert.ok(getCase(id).requires.has('tools'), `${id} must require --with-tools`)
  }

  const threadId = '33333333-3333-4333-8333-333333333333'
  const agentId = '44444444-4444-4444-8444-444444444444'
  const turnId = '55555555-5555-4555-8555-555555555555'
  const calls = []
  const ctx = {
    async request(path, options) {
      calls.push({ path, options })
      return {
        status: 200,
        json: {
          sessionId: identity.eventNodeId,
          threadId,
          turnId,
          commandSequence: String(calls.length),
        },
      }
    },
  }
  const startBody = {
    idempotencyKey: '66666666-6666-4666-8666-666666666666',
    expectedHeadEntryId: identity.connectionId,
    agentId,
    contents: [{ type: 'TEXT', text: 'start' }],
  }
  const appendBody = {
    idempotencyKey: '77777777-7777-4777-8777-777777777777',
    turnId,
    contents: [{ type: 'TEXT', text: 'append' }],
  }
  await submitTurn(ctx, threadId, startBody)
  await submitTurn(ctx, threadId, appendBody)
  assert.deepEqual(calls.map(({ path }) => path), [
    `/api/harness/threads/${threadId}/turns`,
    `/api/harness/threads/${threadId}/turns`,
  ])
  assert.deepEqual(calls.map(({ options }) => options.body), [
    { expectedHeadEntryId: identity.connectionId, agentId, contents: startBody.contents },
    { turnId, contents: appendBody.contents },
  ])
  assert.deepEqual(calls.map(({ options }) => options.headers['Idempotency-Key']), [
    startBody.idempotencyKey,
    appendBody.idempotencyKey,
  ])
})

test('heartbeat case accepts production connected identity followed by heartbeat', async (t) => {
  await heartbeat([identity, { type: 'heartbeat' }])
})

test('heartbeat case rejects unexpected fields and malformed connected identity', async (t) => {
  await assert.rejects(heartbeat([{ ...identity, version: 2 }]), /connected fields must be/)
  await assert.rejects(heartbeat([{ ...identity, connectionId: 'invalid' }]), /invalid connected/)
})

test('heartbeat case rejects heartbeat with unexpected fields after a valid identity', async (t) => {
  await assert.rejects(heartbeat([identity, { version: 2, type: 'heartbeat' }]), /invalid heartbeat/)
})

const capabilities = [
  'agent.context', 'exec', 'file', 'fs.edit', 'fs.edit.preview', 'fs.find-files', 'fs.grep',
  'fs.read', 'fs.write', 'fs.write.preview', 'host.directories', 'ide', 'local-agent', 'lsp',
  'lsp.goto-definition', 'lsp.java-decompile', 'lsp.workspace-symbols', 'mcp', 'process.exec',
].map((name) => ({ name, enabled: name !== 'ide' }))
const environment = {
  id: identity.eventNodeId, name: 'fixture', status: 'READY', ready: true,
  daemonConfig: {
    bashExecutable: null,
    lsp: null,
    proxyUrl: null,
    builtinAgentsMdPaths: ['~/.agents/AGENTS.md'],
    localAgent: { maxConcurrentSessions: 4 },
  },
  userName: 'test', homeDirectory: '/home/test', statusExpiresAt: Date.parse('2099-01-01T00:00:00Z'),
  version: '0', createdAt: Date.parse('2026-01-01T00:00:00Z'), updatedAt: Date.parse('2026-01-01T00:00:00Z'),
  configurationProblems: [], relayOnly: false,
  capabilities,
}

test('daemon.ready requires the full capability catalog including internal capabilities', async () => {
  const run = (environment) => getCase('daemon.ready').run({
    daemonEnv: 'fixture', vars: {},
    call: async () => ({ json: [environment] }),
  })
  await run(environment)
  await assert.rejects(run({
    ...environment, capabilities: capabilities.filter(({ name }) => name !== 'fs.read'),
  }))
  await assert.rejects(run({
    ...environment,
    capabilities: capabilities.map((item) => (item.name === 'fs.read' ? { ...item, enabled: false } : item)),
  }))
  await assert.rejects(run({ ...environment, unexpected: true }), /environment fields/)
})

test('tool.read_turn executes the daemon.ready prerequisite', async () => {
  // 在后续模型查询前中断，验证跨 case 调用确实到达 daemon.ready。
  const stopped = new Error('daemon prerequisite reached')
  await assert.rejects(getCase('tool.read_turn').run({
    daemonEnv: 'fixture', vars: {},
    call: async () => { throw stopped },
  }), (error) => error === stopped)
})

test('tool.read_turn uses the explicit model after the fixture daemon is ready', async () => {
  const { realModel } = parseArgs(['--real-model', 'openai_responses'])
  const stopBeforeExecution = new Error('fixture stops at agent creation')
  await assert.rejects(getCase('tool.read_turn').run({
    realModel, daemonEnv: 'fixture', vars: {},
    async call(method, route, body) {
      if (method === 'GET' && route === '/api/platform/environments') return { json: [environment] }
      if (method === 'GET' && route === '/api/platform/providers') {
        return { json: [{ name: realModel.providerName, providerType: realModel.providerType, baseUrl: 'http://fixture.invalid', credential: { configured: true } }] }
      }
      if (method === 'GET' && route === '/api/platform/models') {
        return { json: [{ id: identity.eventNodeId, name: realModel.modelName, config: { variants: realModel.variants.map((id) => ({ id })) } }] }
      }
      assert.equal(method, 'POST')
      assert.equal(route, '/api/platform/agents')
      assert.equal(body.driver, 'builtin')
      assert.equal(body.defaultModelId, identity.eventNodeId)
      assert.equal(body.variant, realModel.variant)
      assert.deepEqual(body.tools, ['read'])
      assert.deepEqual(body.skillIds, [])
      assert.equal(body.useProjectSkills, false)
      assert.deepEqual(body.subagentIds, [])
      assert.deepEqual(body.launchArgs, [])
      assert.ok(!Object.hasOwn(body, 'execution'))
      assert.ok(!Object.hasOwn(body, 'config'))
      throw stopBeforeExecution
    },
  }), (error) => error === stopBeforeExecution)
})

test('tool.read_turn accepts the exact Agent response and rejects other fields', async (t) => {
  const { realModel } = parseArgs(['--real-model', 'openai_responses'])
  const directory = mkdtempSync(path.join(tmpdir(), 'e2e-read-turn-'))
  const previousRoot = process.env.DAEMON_ENV_ROOT
  process.env.DAEMON_ENV_ROOT = directory
  t.after(() => {
    if (previousRoot === undefined) delete process.env.DAEMON_ENV_ROOT
    else process.env.DAEMON_ENV_ROOT = previousRoot
    rmSync(directory, { recursive: true, force: true })
  })
  const stopAfterValidation = new Error('fixture stops at space creation')
  const run = (extra) => getCase('tool.read_turn').run({
    realModel, daemonEnv: 'fixture', vars: {},
    createSpace: async () => { throw stopAfterValidation },
    async call(method, route, body) {
      if (route === '/api/platform/environments') return { json: [environment] }
      if (route === '/api/platform/providers') {
        return { json: [{ name: realModel.providerName, providerType: realModel.providerType, baseUrl: 'http://fixture.invalid', credential: { configured: true } }] }
      }
      if (route === '/api/platform/models') {
        return { json: [{ id: identity.eventNodeId, name: realModel.modelName, config: { variants: realModel.variants.map((id) => ({ id })) } }] }
      }
      if (method === 'GET' && route === '/api/platform/agents') return { json: [] }
      assert.equal(`${method} ${route}`, 'POST /api/platform/agents')
      // Null properties are omitted, so a builtin Agent has no environment or Local fields.
      return {
        status: 201,
        json: { ...body, id: identity.connectionId, sharedSpaceCount: 0, version: '0', createdAt: 0, updatedAt: 0, ...extra },
      }
    },
  })
  await assert.rejects(run({}), (error) => error === stopAfterValidation)
  for (const extra of [{ archived: false }, { environmentId: identity.eventNodeId }, { skills: [] }]) {
    await assert.rejects(run(extra), /AgentDTO fields must be/)
  }
})

test('only cases creating a session require a READY Environment for the attachment and debug contracts', () => {
  for (const [id, requires] of [
    ['session.attachment_missing_session', []],
    ['canvas.storage_upload_contract', []],
    ['thread.model_request_debug_missing_thread', []],
    ['session.attachment_sign_and_stream', ['tools']],
    ['thread.model_request_debug_draft_settings', ['tools']],
  ]) {
    const entry = getCase(id)
    assert.equal(entry.level, 'L1')
    assert.deepEqual([...entry.requires], requires)
  }
})

test('distributed lease projection compares capability name/enabled state and requires enabled fs.read', async () => {
  const run = (capabilitiesByNode) => getCase('distributed.lease_routing').run({
    baseUrls: { a: 'http://127.0.0.1:1', b: 'http://127.0.0.1:2' },
    callNode: async (node, _method, path) => ({
      json: {
        ...environment,
        id: path.split('/').at(-1),
        capabilities: capabilitiesByNode[node],
      },
    }),
    writeArtifact() {},
  })
  await run({ a: capabilities, b: capabilities })
  await assert.rejects(
    run({
      a: capabilities,
      b: capabilities.filter((capability) => capability.name !== 'fs.read'),
    }),
    /capability projection must match/,
  )
  await assert.rejects(
    run({
      a: capabilities,
      b: capabilities.map((capability) => ({ ...capability, enabled: false })),
    }),
    /capability projection must match/,
  )
  await assert.rejects(
    run({
      a: capabilities.filter((capability) => capability.name !== 'fs.read'),
      b: capabilities.filter((capability) => capability.name !== 'fs.read'),
    }),
    /fs.read/,
  )
  await assert.rejects(
    run({
      a: capabilities.map((capability) => ({
        ...capability,
        enabled: capability.name !== 'fs.read',
      })),
      b: capabilities.map((capability) => ({
        ...capability,
        enabled: capability.name !== 'fs.read',
      })),
    }),
    /enable fs.read/,
  )
})
