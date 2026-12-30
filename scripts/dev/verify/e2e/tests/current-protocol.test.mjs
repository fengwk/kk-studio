import assert from 'node:assert/strict'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { getCase, parseArgs } from '../run-matrix.mjs'
import { submitTurn } from '../lib/harness.mjs'
import { cid, HttpError } from '../lib/http.mjs'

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

  const threadId = '109'
  const agentId = '110'
  const controlId = '111'
  const headEntryId = '104'
  const calls = []
  const ctx = {
    async request(path, options) {
      calls.push({ path, options })
      return {
        status: 200,
        json: {
          sessionId: '105',
          threadId,
          controlId,
          commandSequence: String(calls.length),
        },
      }
    },
  }
  const startBody = {
    idempotencyKey: '66666666-6666-4666-8666-666666666666',
    expectedHeadEntryId: headEntryId,
    agentId,
    contents: [{ type: 'TEXT', text: 'start' }],
  }
  const appendBody = {
    idempotencyKey: '77777777-7777-4777-8777-777777777777',
    controlId,
    contents: [{ type: 'TEXT', text: 'append' }],
  }
  await submitTurn(ctx, threadId, startBody)
  await submitTurn(ctx, threadId, appendBody)
  assert.deepEqual(calls.map(({ path }) => path), [
    `/api/harness/threads/${threadId}/turns`,
    `/api/harness/threads/${threadId}/turns`,
  ])
  assert.deepEqual(calls.map(({ options }) => options.body), [
    { expectedHeadEntryId: headEntryId, agentId, contents: startBody.contents },
    { controlId, contents: appendBody.contents },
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
  'fs.read', 'fs.write', 'fs.write.preview', 'host.directories', 'host.workspace', 'ide', 'local-agent', 'lsp',
  'mcp', 'process.exec',
].map((name) => ({ name, enabled: name !== 'ide' }))
const environment = {
  id: '106', name: 'fixture', status: 'READY',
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
        return { json: [{ id: '107', name: realModel.modelName, config: { variants: realModel.variants.map((id) => ({ id })) } }] }
      }
      assert.equal(method, 'POST')
      assert.equal(route, '/api/platform/agents')
      assert.equal(body.driver, 'builtin')
      assert.equal(body.defaultModelId, '107')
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
        return { json: [{ id: '107', name: realModel.modelName, config: { variants: realModel.variants.map((id) => ({ id })) } }] }
      }
      if (method === 'GET' && route === '/api/platform/agents') return { json: [] }
      assert.equal(`${method} ${route}`, 'POST /api/platform/agents')
      // Null properties are omitted, so a builtin Agent has no environment or Local fields.
      return {
        status: 201,
        json: { ...body, id: '108', sharedSpaceCount: 0, version: '0', createdAt: 0, updatedAt: 0, ...extra },
      }
    },
  })
  await assert.rejects(run({}), (error) => error === stopAfterValidation)
  for (const extra of [{ archived: false }, { environmentId: environment.id }, { skills: [] }]) {
    await assert.rejects(run(extra), /AgentDTO fields must be/)
  }
})

test('only cases creating a session require a READY Environment for the attachment and debug contracts', () => {
  for (const [id, requires] of [
    ['session.attachment_unknown_file', []],
    ['thread.request_summary_missing_thread', []],
    ['session.attachment_sign_and_stream', ['tools']],
    ['session.attachment_image_model_input', ['host-mock', 'tools']],
    ['session.tool_read_image_sign_and_stream', ['host-mock', 'tools']],
    ['thread.request_summary_contract', ['host-mock', 'tools']],
  ]) {
    const entry = getCase(id)
    assert.equal(entry.level, 'L1')
    assert.deepEqual([...entry.requires], requires)
  }
})

test('an uploaded blob ID is rejected as a token and unissued file tokens are not found', async () => {
  const blobId = '9007199254740993'
  const denied = []
  let unknownToken
  await getCase('session.attachment_unknown_file').run({
    async call(method, route) {
      if (route === '/api/platform/storage/uploads') {
        assert.equal(method, 'POST')
        return { status: 201, json: { id: '128', blobId, type: 'READY' } }
      }
      const { pathname, searchParams } = new URL(route, 'http://fixture.invalid')
      const token = searchParams.get('fileToken')
      denied.push([method, pathname, token === blobId])
      if (token === blobId) throw new HttpError(400, '{"code":"validation"}', route)
      assert.match(token, /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/)
      unknownToken ??= token
      assert.equal(token, unknownToken)
      throw new HttpError(404, '{"code":"not_found"}', route)
    },
  })
  assert.deepEqual(denied, [
    ['POST', '/api/harness/files/download-url', true],
    ['POST', '/api/harness/files/preview-url', true],
    ['GET', '/api/harness/files', true],
    ['POST', '/api/harness/files/download-url', false],
    ['POST', '/api/harness/files/preview-url', false],
    ['GET', '/api/harness/files', false],
  ])
})

test('model image checks reject missing images, paths and different bytes', async () => {
  const { assertModelPng } = await import('../cases/session-attachment.mjs')
  for (const content of [
    'ok',
    [{ type: 'text', text: '/tmp/tiny.png' }],
    [{ type: 'image_url', image_url: { url: 'data:image/png;base64,AAAA' } }],
  ]) {
    const messages = [{ role: 'user', content }]
    const request = { outcome: 'final', body: { messages } }
    assert.throws(() => assertModelPng(request), /expected TINY_PNG image_url/)
    messages.unshift({ role: 'tool', tool_call_id: 'call_1', content: 'ok' })
    assert.throws(() => assertModelPng(request, 'call_1'), /expected TINY_PNG image_url/)
  }
})

test('session.tool_read_image_sign_and_stream reads TINY_PNG via mock read tool, approves WAITING_APPROVAL, and checks file-token reads and rejects unknown tokens', async (t) => {
  const { createServer } = await import('node:http')
  const { readdirSync, readFileSync } = await import('node:fs')
  const { TINY_PNG } = await import('../lib/fixtures.mjs')
  const directory = mkdtempSync(path.join(tmpdir(), 'e2e-session-attachment-'))
  const previousRoot = process.env.DAEMON_ENV_ROOT
  process.env.DAEMON_ENV_ROOT = directory
  const webpBytes = Buffer.from('RIFF\x1a\x00\x00\x00WEBPVP8 \x0e\x00\x00\x00\x30\x01\x00\x9d\x01\x2a\x01\x00\x01\x00', 'latin1')
  const blobServer = createServer((req, res) => {
    if (req.url === '/download') {
      res.writeHead(200, { 'Content-Type': 'image/png' }).end(TINY_PNG)
      return
    }
    if (req.url === '/preview') {
      res.writeHead(200, { 'Content-Type': 'image/webp' }).end(webpBytes)
      return
    }
    res.writeHead(404).end()
  })
  await new Promise((resolve) => blobServer.listen(0, '127.0.0.1', resolve))
  const blobBase = `http://127.0.0.1:${blobServer.address().port}`
  t.after(async () => {
    if (previousRoot === undefined) delete process.env.DAEMON_ENV_ROOT
    else process.env.DAEMON_ENV_ROOT = previousRoot
    rmSync(directory, { recursive: true, force: true })
    await new Promise((resolve, reject) => blobServer.close((err) => (err ? reject(err) : resolve())))
  })

  const spaceId = '112'
  const heldSessionId = '113'
  const heldThreadId = '114'
  const controlId = '117'
  const headEntryId = '118'
  const invocationId = '119'
  const fileToken = cid()
  const confirmation = cid()
  const modelId = '120'
  const agentId = '121'

  let createdProvider = null
  let createdModel = null
  let createdAgent = null
  let writtenFile = null
  let writtenBytes = null
  let approvedBody = null
  let approved = false
  let turnStarted = false
  let createdSession = false
  let trashed = false
  let mockToolCallArgs = null
  let mockFinalChunk = null
  const notFoundChecks = []
  const anonymousChecks = []

  const notFound = (route) => {
    throw new HttpError(404, JSON.stringify({ code: 'not_found' }), route)
  }

  const handle = async (method, route, body, headers) => {
    if (route === '/api/platform/environments') return { status: 200, json: [environment] }
    if (method === 'GET' && route === '/api/platform/settings') {
      return {
        status: 200,
        json: { version: '1', backendNetwork: { proxyUrl: null, noProxyHosts: '', allowedPrivateDestinations: '' } },
      }
    }
    if (method === 'PUT' && route === '/api/platform/settings') {
      return { status: 200, json: { version: '2', backendNetwork: body.backendNetwork } }
    }
    if (method === 'POST' && route === '/api/platform/providers') {
      createdProvider = body
      return { status: 201, json: { name: body.name, version: '1' } }
    }
    if (method === 'POST' && route === '/api/platform/models') {
      createdModel = body
      return { status: 201, json: { id: modelId, name: body.name, providerName: body.providerName, version: '1' } }
    }
    if (method === 'POST' && route === '/api/platform/agents') {
      createdAgent = body
      return { status: 201, json: { id: agentId, name: body.name, driver: body.driver, defaultModelId: modelId, version: '1' } }
    }
    if (method === 'GET' && route === '/api/platform/agents') {
      return { status: 200, json: createdAgent ? [{ id: agentId, name: createdAgent.name, version: '1' }] : [] }
    }
    if (method === 'DELETE' && route === `/api/chat-spaces/${spaceId}/sessions/${heldSessionId}?expectedGroupId=root`) {
      trashed = true
      return { status: 204 }
    }
    const trashPath = `/api/chat-spaces/${spaceId}/trash/${heldSessionId}`
    if (method === 'POST' && route === `${trashPath}/delete-confirmation`) {
      assert.ok(trashed)
      return { status: 200, json: { confirmation } }
    }
    if (method === 'DELETE' && route === trashPath) {
      assert.equal(headers['Trash-Confirmation'], confirmation)
      return { status: 204 }
    }
    if (method === 'DELETE' && route.startsWith('/api/platform/')) return { status: 204, json: null }
    if (method === 'PUT' && route.startsWith(`/api/chat-spaces/${spaceId}/`)) return { status: 204, json: null }
    if (method === 'POST' && route === `/api/chat-spaces/${spaceId}/sessions`) {
      assert.equal(createdSession, false)
      createdSession = true
      assert.equal(body.contents, null)
      const files = readdirSync(directory).filter((name) => name.endsWith('.png'))
      if (files.length > 0 && writtenBytes == null) {
        writtenFile = path.join(directory, files[0])
        writtenBytes = readFileSync(writtenFile)
      }
      return { status: 200, json: { sessionId: heldSessionId, threadId: heldThreadId } }
    }
    if (method === 'GET' && route === `/api/chat-spaces/${spaceId}/tree`) {
      return { status: 200, json: { groups: [], sessions: createdSession && !trashed ? [{ id: heldSessionId }] : [] } }
    }
    if (method === 'POST' && route === `/api/harness/threads/${heldThreadId}/turns`) {
      // Exercise the live local OpenAI SSE mock registered by the case.
      const markerText = body.contents[0].text
      const firstSse = await (await fetch(`${createdProvider.baseUrl}/chat/completions`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ model: createdModel.modelId, messages: [{ role: 'user', content: markerText }] }),
      })).text()
      const firstFrame = JSON.parse(firstSse.split('\n\n')[0].replace(/^data: /, ''))
      mockToolCallArgs = firstFrame.choices[0].delta.tool_calls[0].function
      const secondSse = await (await fetch(`${createdProvider.baseUrl}/chat/completions`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ model: createdModel.modelId, messages: [
          { role: 'user', content: markerText },
          { role: 'tool', tool_call_id: 'call_1', content: 'ok' },
          { role: 'user', content: [
            { type: 'image_url', image_url: { url: `data:image/png;base64,${writtenBytes.toString('base64')}` } },
          ] },
        ] }),
      })).text()
      mockFinalChunk = JSON.parse(secondSse.split('\n\n')[0].replace(/^data: /, ''))
      return { status: 200, json: { sessionId: heldSessionId, threadId: heldThreadId, controlId, commandSequence: '1' } }
    }
    if (method === 'PUT' && route === `/api/harness/threads/${heldThreadId}/tool-invocations/${invocationId}/approval`) {
      approvedBody = body
      approved = true
      return { status: 200, json: { id: invocationId, status: 'READY' } }
    }
    if (method === 'GET' && route === `/api/harness/threads/${heldThreadId}`) {
      const state = turnStarted
        ? (approved ? 'done' : 'waiting')
        : 'empty'
      if (state === 'empty') {
        return {
          status: 200,
          json: {
            thread: {
              threadId: heldThreadId, sessionId: heldSessionId, headEntryId,
              parentThreadId: null, rootThreadId: heldThreadId, yoloEnabled: false,
              name: 'main', version: '0', executionControl: 'RUNNABLE', status: 'IDLE',
            },
            activeControlId: null, activeAssistantOutput: null, queuedCommands: [], toolInvocations: [], entries: [],
          },
        }
      }
      if (state === 'waiting') {
        return {
          status: 200,
          json: {
            thread: {
              threadId: heldThreadId, sessionId: heldSessionId, headEntryId,
              parentThreadId: null, rootThreadId: heldThreadId, yoloEnabled: false,
              name: 'main', version: '1', executionControl: 'RUNNABLE', status: 'RUNNING',
            },
            activeControlId: controlId,
            activeAssistantOutput: null,
            queuedCommands: [],
            toolInvocations: [{ id: invocationId, toolName: 'read', status: 'WAITING_APPROVAL' }],
            entries: [],
          },
        }
      }
      return {
        status: 200,
        json: {
          thread: {
            threadId: heldThreadId, sessionId: heldSessionId, headEntryId,
            parentThreadId: null, rootThreadId: heldThreadId, yoloEnabled: false,
            name: 'main', version: '2', executionControl: 'RUNNABLE', status: 'IDLE',
          },
          activeControlId: null,
          activeAssistantOutput: null,
          queuedCommands: [],
          toolInvocations: [],
          entries: [
            {
              entryId: headEntryId,
              sessionId: heldSessionId,
              usageCost: null,
              entryType: 'MESSAGE',
              payload: {
                message: {
                  role: 'TOOL',
                  contents: [{
                    type: 'tool_result',
                    toolCallId: 'call_1',
                    toolName: 'read',
                    rendererKey: 'read',
                    error: false,
                    detailsJson: '{}',
                    contents: [{
                      type: 'resource',
                      fileToken,
                      name: 'tiny.png',
                      totalBytes: null,
                      totalLines: null,
                      preview: null,
                      imageTier: '720P',
                      originalWidth: 1,
                      originalHeight: 1,
                      displayWidth: 1,
                      displayHeight: 1,
                    }],
                  }],
                },
              },
            },
          ],
        },
      }
    }
    const { pathname, searchParams } = new URL(route, 'http://fixture.invalid')
    const file = pathname.match(/^\/api\/harness\/files(?:\/(download-url|preview-url))?$/)
    if (file) {
      const [, op] = file
      assert.equal(method, op ? 'POST' : 'GET')
      const token = searchParams.get('fileToken')
      assert.match(token, /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/)
      if (token !== fileToken) {
        notFoundChecks.push(op ?? 'stream')
        notFound(route)
      }
      if (op) return {
        status: 200,
        json: { method: 'GET', url: `${blobBase}/${op === 'download-url' ? 'download' : 'preview'}`, headers: {} },
      }
      return {
        status: 200,
        headers: new Headers({ 'content-type': 'image/png' }),
        text: TINY_PNG.toString('utf8'),
      }
    }
    throw new Error(`unexpected ${method} ${route}`)
  }
  const dispatch = async (method, route, body, headers) => {
    if (method === 'POST' && route === `/api/harness/threads/${heldThreadId}/turns`) turnStarted = true
    return handle(method, route, body, headers)
  }
  const ctx = {
    daemonEnv: 'fixture',
    call: dispatch,
    request: (route, { method = 'GET', body, headers } = {}) => dispatch(method, route, body, headers),
    async callAnonymous(method, route) {
      const url = new URL(route, 'http://fixture.invalid')
      assert.equal(url.searchParams.get('fileToken'), fileToken)
      anonymousChecks.push([method, url.pathname])
      throw new HttpError(401, JSON.stringify({ code: 'unauthorized', reason: 'NOT_AUTHENTICATED' }), route)
    },
    createSpace: async () => spaceId,
    writeArtifact() {},
  }
  await getCase('session.tool_read_image_sign_and_stream').run(ctx)

  assert.ok(writtenBytes && writtenBytes.equals(TINY_PNG), 'must write TINY_PNG to DAEMON_ENV_ROOT')
  assert.equal(mockToolCallArgs?.name, 'read')
  assert.deepEqual(JSON.parse(mockToolCallArgs.arguments), { path: writtenFile })
  assert.match(mockFinalChunk?.choices?.[0]?.delta?.content ?? '', /^E2E_SESSION_ATTACHMENT_READ /)
  assert.ok(createdModel.config.abilities.inputModalities.includes('IMAGE'), 'mock model must declare IMAGE input')
  assert.deepEqual(createdAgent.tools, ['read'])
  assert.equal(approvedBody?.controlId, controlId)
  assert.equal(approvedBody?.decision, 'ALLOW')
  assert.equal(readdirSync(directory).length, 0, 'temp PNG must be removed in finally')
  assert.deepEqual(notFoundChecks.sort(), ['download-url', 'preview-url', 'stream'])
  assert.deepEqual(anonymousChecks, [
    ['POST', '/api/harness/files/download-url'],
    ['POST', '/api/harness/files/preview-url'],
    ['GET', '/api/harness/files'],
  ])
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
