import assert from 'node:assert/strict'
import { createHash, randomUUID } from 'node:crypto'
import { existsSync } from 'node:fs'
import { createServer } from 'node:http'
import path from 'node:path'
import test from 'node:test'

import { repositoryRoot } from '../../../lib/repo-root.mjs'
import {
  createChatSpace,
  createOfflineChatSpaceSession,
  runChatSpaceSessionSmoke,
  runOfflineMockChecks,
  createClient,
  verifyOfflineIdentity,
  createStubCatalog,
  initializeOpencliPlugin,
  uploadBlob,
} from '../offline-smoke.mjs'

const REPOSITORY_ROOT = repositoryRoot()
const LARGE_ID = '9007199254740993'
const LONG_MAX = '9223372036854775807'
const UUID = '54d18f6a-2bfd-4260-9e6d-307226e3d083'

test('application client reads resource bodies and empty 204 responses', async () => {
  // Exercise the actual fetch path rather than a substituted jsonCall.
  const server = createServer((request, response) => {
    if (request.url === '/empty') {
      response.writeHead(204).end()
    } else {
      response.writeHead(200, { 'Content-Type': 'application/json' }).end('{"id":"session"}')
    }
  })
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  try {
    const client = createClient(`http://127.0.0.1:${server.address().port}`)
    assert.deepEqual(await client.jsonCall('GET', '/session'), { id: 'session' })
    assert.equal(await client.jsonCall('DELETE', '/empty'), null)
  } finally {
    await new Promise((resolve, reject) => server.close((error) => error ? reject(error) : resolve()))
  }
})

test('offline identity checks authenticate the numeric user separately from the UUID deployment', async () => {
  const requests = []
  const space = { id: '2', title: 'offline-smoke' }
  const identity = { id: LARGE_ID, username: 'kkstudio', role: 'ADMIN' }
  const defaults = [{ id: '1', title: 'My ChatSpace', defaultForUserId: identity.id }]
  const session = `studio_session=${randomUUID()}`
  const server = createServer(async (request, response) => {
    const chunks = []
    for await (const chunk of request) chunks.push(chunk)
    const { method, url, headers } = request
    if (method === 'POST' && url === '/api/auth/login') {
      return response.writeHead(200, { 'Set-Cookie': `${session}; HttpOnly`, 'Content-Type': 'application/json' })
        .end(JSON.stringify(identity))
    }
    if (headers.cookie !== session) return response.writeHead(401).end()
    requests.push({ method, url, headers, body: Buffer.concat(chunks).toString() })
    const data = {
      'POST /api/chat-spaces': space,
      'GET /api/auth/me': identity,
      'GET /api/auth/deployment': { deploymentId: UUID },
      'GET /api/chat-spaces': defaults,
    }[`${method} ${url}`]
    if (!data) return response.writeHead(404).end()
    response.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify(data))
  })
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  const baseUrl = `http://127.0.0.1:${server.address().port}`
  try {
    const client = createClient(baseUrl)
    await client.login('fixture', 'fixture')
    await verifyOfflineIdentity(client)
    assert.deepEqual(await createChatSpace(client), space)
    assert.deepEqual(requests.map(({ method, url }) => [method, url]), [
      ['GET', '/api/auth/me'],
      ['GET', '/api/auth/deployment'],
      ['GET', '/api/chat-spaces'],
      ['POST', '/api/chat-spaces'],
    ])
    const create = requests.at(-1)
    assert.deepEqual(JSON.parse(create.body), { title: 'offline-smoke' })
    assert.equal(create.headers['content-type'], 'application/json')
    assert.equal(create.headers['idempotency-key'], undefined)
    assert.ok(requests.every(({ headers }) => headers.cookie === session), 'Chat Space requests remain authenticated')
  } finally {
    await new Promise((resolve, reject) => server.close((error) => error ? reject(error) : resolve()))
  }
})

test('offline identity rejects a numeric deployment ID and a UUID user ID', async () => {
  for (const [userId, deploymentId, error] of [
    [UUID, UUID, /userId must be a canonical positive decimal/],
    [LARGE_ID, LARGE_ID, /expected canonical UUID deploymentId/],
  ]) {
    const client = {
      jsonCall: async (_method, requestPath) => {
        if (requestPath === '/api/auth/me') return { id: userId, username: 'kkstudio', role: 'ADMIN' }
        if (requestPath === '/api/auth/deployment') return { deploymentId }
        assert.fail(`invalid identity reached ${requestPath}`)
      },
    }
    await assert.rejects(verifyOfflineIdentity(client), error)
  }
})

test('test intent: daemon-backed Session smoke is skipped without querying Environments by default', async () => {
  const requests = []
  await runChatSpaceSessionSmoke(
    { jsonCall: async (...args) => requests.push(args) },
    { spaceId: '1', agentId: '2', withSession: false },
  )
  assert.deepEqual(requests, [])
})

test('test intent: explicitly requested Session smoke fails clearly when no Environment is READY', async () => {
  const requests = []
  await assert.rejects(
    runChatSpaceSessionSmoke({
      async jsonCall(...args) {
        requests.push(args)
        return []
      },
    }, { spaceId: '1', agentId: '2', withSession: true }),
    /no READY Environment is available for the explicitly requested Session smoke/,
  )
  assert.deepEqual(requests, [['GET', '/api/platform/environments']])
})

test('test intent: explicitly requested Session smoke selects a READY Environment by status alone', async () => {
  const spaceId = '1'
  const agentId = '2'
  const connectingEnvId = '3'
  const readyEnvId = LARGE_ID
  const sessionId = '4'
  const threadId = LONG_MAX
  let createdBody = null
  let legacyTree = false
  const client = {
    newId: () => randomUUID(),
    sleep: async () => {},
    async jsonCall(method, requestPath, body) {
      if (method === 'GET' && requestPath === '/api/platform/environments') {
        return [{ id: connectingEnvId, status: 'CONNECTING' }, { id: readyEnvId, status: 'READY' }]
      }
      if (method === 'POST' && requestPath === `/api/chat-spaces/${spaceId}/sessions`) {
        createdBody = body
        return { sessionId, threadId }
      }
      if (method === 'GET' && requestPath === `/api/chat-spaces/${spaceId}/tree`) {
        return {
          groups: [],
          sessions: [{ id: sessionId, environmentId: readyEnvId, workspaceMode: 'EXISTING', cwd: '/workspace', threads: [{ id: threadId, title: 'main', cwd: '/workspace' }] }],
          ...(legacyTree ? { treeVersion: '1' } : {}),
        }
      }
      if (method === 'GET' && requestPath === `/api/harness/threads/${threadId}`) {
        return {
          thread: { threadId, sessionId, headEntryId: '5', status: 'IDLE' },
          queuedCommands: [],
          activeAssistantOutput: null,
          toolInvocations: [],
          entries: [
            { entryType: 'MESSAGE', payload: { message: { role: 'USER', contents: [{ type: 'text', text: createdBody.contents[0].text }] } } },
            { entryType: 'MESSAGE', payload: { message: { role: 'ASSISTANT', contents: [{ type: 'text', text: 'offline acceptance stub' }] } } },
            { entryType: 'TURN_END', payload: { outcome: 'COMPLETED' } },
          ],
        }
      }
      throw new Error(`unexpected call: ${method} ${requestPath}`)
    },
  }
  const options = { spaceId, agentId, withSession: true }
  await runChatSpaceSessionSmoke(client, options)
  assert.equal(createdBody.environmentId, readyEnvId)
  assert.equal(createdBody.workspaceMode, 'EXISTING')

  legacyTree = true
  await assert.rejects(runChatSpaceSessionSmoke(client, options), /Chat Space tree fields must be/)
})

const sessionOptions = { spaceId: LARGE_ID, environmentId: LONG_MAX, agentId: '3', cwd: '/workspace/cases/offline-smoke' }
const sessionReceipt = { sessionId: '9223372036854775806', threadId: LONG_MAX }

test('Session creation sends placement and UUID key and returns only IDs, with or without an opening turn', async () => {
  for (const [marker, contents] of [[null, null], ['offline-marker', [{ type: 'TEXT', text: 'offline-marker' }]]]) {
    const calls = []
    const client = {
      newId: () => UUID,
      async jsonCall(...args) {
        calls.push(args)
        return sessionReceipt
      },
    }
    assert.deepEqual(await createOfflineChatSpaceSession(client, { ...sessionOptions, marker }), sessionReceipt)
    assert.deepEqual(calls, [[
      'POST',
      `/api/chat-spaces/${sessionOptions.spaceId}/sessions`,
      {
        title: 'offline-smoke-session',
        groupId: null,
        environmentId: sessionOptions.environmentId,
        workspaceMode: 'EXISTING',
        cwd: sessionOptions.cwd,
        agentId: sessionOptions.agentId,
        contents,
      },
      { 'Idempotency-Key': UUID },
    ]])
  }
})

test('Session creation rejects noncanonical IDs before sending requests or accepting receipts', async () => {
  const invalidIds = [
    1, 9007199254740992, '', '0', '01', '-1', '+1', '1.5', '1e3', '١', ' 1', '1\n',
    '9223372036854775808', UUID, null, undefined,
  ]
  const noRequest = { newId: () => UUID, jsonCall: () => assert.fail('invalid ID reached HTTP') }
  for (const invalid of invalidIds) {
    for (const field of ['spaceId', 'environmentId', 'agentId']) {
      await assert.rejects(createOfflineChatSpaceSession(noRequest, { ...sessionOptions, [field]: invalid }),
        new RegExp(`${field} must be a canonical positive decimal`))
    }
    for (const field of ['sessionId', 'threadId']) {
      const client = { newId: () => UUID, jsonCall: async () => ({ ...sessionReceipt, [field]: invalid }) }
      await assert.rejects(createOfflineChatSpaceSession(client, sessionOptions),
        new RegExp(`${field} must be a canonical positive decimal`))
    }
  }
  await assert.rejects(createOfflineChatSpaceSession({ ...noRequest, newId: () => LARGE_ID }, sessionOptions),
    /expected canonical UUID Idempotency-Key/)
})

test('Session creation rejects obsolete and incomplete receipt shapes', async () => {
  for (const receipt of [
    { ...sessionReceipt, initialCommandId: UUID },
    { ...sessionReceipt, treeVersion: '1' },
    { sessionId: sessionReceipt.sessionId },
  ]) {
    const client = { newId: () => UUID, jsonCall: async () => receipt }
    await assert.rejects(createOfflineChatSpaceSession(client, sessionOptions), /Session creation receipt fields must be/)
  }
})

test('test intent: the smoke script lives outside the deploy runtime assets', () => {
  // Human host runners belong to scripts/; deploy/ keeps only compose/images/runtime assets.
  assert.ok(existsSync(path.join(REPOSITORY_ROOT, 'scripts/dev/verify/smoke/offline-workspace.sh')))
  assert.ok(!existsSync(path.join(REPOSITORY_ROOT, 'deploy/test/run.sh')))
})

test('test intent: the stub catalog uses the unified SecretUpdate credential and current model/agent DTOs', async () => {
  const requests = []
  const agentId = LONG_MAX
  const modelId = LARGE_ID
  const jsonCall = async (method, requestPath, body = null) => {
    requests.push([method, requestPath, body])
    if (requestPath === '/api/platform/providers') return { id: '1', credential: { configured: true } }
    if (requestPath === '/api/platform/agents') return { id: agentId }
    return { id: modelId }
  }

  const createdAgent = await createStubCatalog({ jsonCall })
  assert.equal(createdAgent.id, agentId)

  assert.deepEqual(
    requests.map(([method, requestPath]) => [method, requestPath]),
    [
      ['POST', '/api/platform/providers'],
      ['POST', '/api/platform/models'],
      ['POST', '/api/platform/agents'],
    ],
  )
  const provider = requests[0][2]
  assert.deepEqual(provider.credential, { operation: 'SET', value: 'stub-key' })
  assert.equal(provider.modelCallTimeoutMillis, '1800000')
  assert.equal(provider.modelCallIdleTimeoutMillis, '120000')
  const model = requests[1][2]
  assert.equal(model.type, 'MODEL')
  assert.deepEqual(model.config.limit, { context: 128000, output: 4096 })
  assert.deepEqual(model.config.abilities, {
    tools: true,
    reasoning: false,
    midConversationSystemMessages: false,
    messageLevelEffort: false,
    inputModalities: ['TEXT'],
  })
  assert.equal(model.config.pricing, null, 'offline smoke must model unpriced rather than an explicit zero price')
  assert.deepEqual(model.config.variants, [{ id: 'default', promptCacheRetention: 'NONE' }])
  const agent = requests[2][2]
  assert.deepEqual(agent, {
    name: 'default-assistant',
    description: 'offline smoke stub agent',
    systemPrompt: 'You are the offline smoke assistant.',
    driver: 'builtin',
    defaultModelId: modelId,
    variant: 'default',
    tools: [],
    skillIds: [],
    useProjectSkills: false,
    allowDelegation: false,
    subagentIds: [],
    launchArgs: [],
  })
})

test('test intent: blob upload reads the current PENDING/READY union and enforces create-only PUT', async () => {
  const image = Buffer.alloc(24)
  image.writeUInt32BE(2, 16)
  image.writeUInt32BE(3, 20)
  const sha256 = createHash('sha256').update(image).digest('hex')
  const uploadId = LARGE_ID
  const blobId = LONG_MAX
  const reservation = {
    type: 'PENDING',
    id: uploadId,
    expiresAt: 1700000000000,
    presignedPut: {
      method: 'PUT',
      url: 'http://uploads.local/object',
      headers: {
        'if-none-match': '*',
        'x-amz-checksum-sha256': Buffer.from(sha256, 'hex').toString('base64'),
      },
      expiresAt: 1700000001000,
      mediaType: 'image/png',
      sizeBytes: String(image.length),
    },
  }
  const completed = { type: 'READY', id: uploadId, blobId, expiresAt: 1700000002000 }
  const requests = []
  const jsonCall = async (method, requestPath, body = null) => {
    requests.push([method, requestPath, body])
    return requestPath.endsWith('/complete') ? completed : reservation
  }
  const uploads = []
  const statuses = [200, 409, 400]
  const fetchImpl = async (url, init) => {
    uploads.push([url, init])
    return { status: statuses.shift() }
  }

  const result = await uploadBlob({ jsonCall }, image, fetchImpl)

  assert.equal(result.blobId, blobId)
  assert.deepEqual(requests, [
    [
      'POST',
      '/api/platform/storage/uploads',
      {
        filename: 'tiny.png',
        mediaType: 'image/png',
        originalWidth: 2,
        originalHeight: 3,
        storedWidth: 2,
        storedHeight: 3,
        sizeBytes: String(image.length),
        sha256,
      },
    ],
    ['POST', `/api/platform/storage/uploads/${uploadId}/complete`, null],
  ])
  assert.deepEqual(
    uploads.map(([url, init]) => [url, init.method, init.headers['if-none-match']]),
    [
      ['http://uploads.local/object', 'PUT', '*'],
      ['http://uploads.local/object', 'PUT', '*'],
      ['http://uploads.local/object', 'PUT', '*'],
    ],
  )

  await assert.rejects(uploadBlob({ jsonCall: async () => ({ ...reservation, id: UUID }) }, image,
    () => assert.fail('upload with a legacy UUID reached the presigned PUT')), /uploadId must be a canonical positive decimal/)
  statuses.push(200, 409, 400)
  await assert.rejects(uploadBlob({
    jsonCall: async (_method, requestPath) => requestPath.endsWith('/complete') ? { ...completed, blobId: 1 } : reservation,
  }, image, fetchImpl), /blobId must be a canonical positive decimal/)
})

// 统一初始化契约：GET 坐标 -> PUT 秘密补丁 -> 状态轮询。

const noSleep = { sleep: async () => {} }

test('offline settings changes only target the Compose loopback origin', () => {
  for (const url of ['https://studio.example.test', 'http://127.0.0.1:18088/path', 'http://user@127.0.0.1:18088']) {
    assert.throws(() => createClient(url), /isolated Compose loopback origin/)
  }
})

test('offline mock checks scope private destinations to the selected services and restore them on success or failure', async () => {
  const sections = {
    tool: {}, aiRuntime: {}, environment: {}, storageMedia: {}, mux: {}, advanced: {},
    backendNetwork: { noProxyHosts: 'localhost', allowedPrivateDestinations: 'previous.test' },
  }
  for (const withSession of [false, true]) {
    const hosts = withSession ? 'opencli-hub,stub.local' : 'opencli-hub'
    const writes = []
    const client = {
      ...noSleep,
      async jsonCall(method, requestPath, body, _headers, expectedStatus) {
        if (requestPath === '/api/platform/settings') {
          if (method === 'GET') return { ...sections, version: LARGE_ID, createdAt: 1, updatedAt: 2 }
          assert.equal(method, 'PUT')
          assert.equal(expectedStatus, 200)
          writes.push(body)
          return { backendNetwork: body.backendNetwork, version: writes.length === 1 ? '9007199254740994' : '9007199254740995' }
        }
        assert.equal(writes.length, 1)
        assert.equal(writes[0].backendNetwork.allowedPrivateDestinations, hosts)
        if (requestPath === '/api/me/plugins/opencli') {
          return { configuration: { version: '2' }, appliedVersion: '2', status: 'CONNECTED' }
        }
        if (requestPath === '/api/me/plugins/opencli/configuration') return {}
        if (requestPath === '/api/me/plugins/opencli/check-connection') {
          return { pluginId: 'opencli', appliedVersion: '2', reachability: 'REACHABLE', authentication: 'ACCEPTED' }
        }
        if (requestPath === '/api/platform/environments') return []
        assert.fail(`unexpected request ${method} ${requestPath}`)
      },
    }
    const checks = runOfflineMockChecks(client, { withSession })
    if (withSession) await assert.rejects(checks, /no READY Environment/)
    else await checks
    assert.deepEqual(writes, [
      { ...sections, expectedVersion: LARGE_ID, backendNetwork: { ...sections.backendNetwork, allowedPrivateDestinations: hosts } },
      { ...sections, expectedVersion: '9007199254740994' },
    ])
  }
})

test('test intent: opencli initialization takes coordinates from the GET and sends the secret patch', async () => {
  const requests = []
  const jsonCall = async (method, requestPath, body = null) => {
    requests.push([method, requestPath, body])
    if (method === 'GET' && requestPath === '/api/me/plugins/opencli') {
      return requests.length === 1
        ? {
            configuration: { version: LARGE_ID },
            appliedVersion: '98',
            status: 'NOT_CONNECTED',
            applicationError: null,
          }
        : {
            configuration: { version: LONG_MAX },
            appliedVersion: LONG_MAX,
            status: 'CONNECTED',
            applicationError: null,
          }
    }
    if (method === 'POST' && requestPath === '/api/me/plugins/opencli/check-connection') {
      assert.deepEqual(body, { expectedVersion: LONG_MAX })
      return { pluginId: 'opencli', appliedVersion: LONG_MAX, reachability: 'REACHABLE', authentication: 'ACCEPTED' }
    }
    if (method === 'PUT' && requestPath === '/api/me/plugins/opencli/configuration') {
      return { configuration: { version: LONG_MAX } }
    }
    throw new assert.AssertionError({ message: `unexpected request ${method} ${requestPath}` })
  }

  await initializeOpencliPlugin({ jsonCall, ...noSleep })

  assert.equal(requests.length, 4)
  assert.equal(requests[3][1], '/api/me/plugins/opencli/check-connection')
  assert.deepEqual(requests[0], ['GET', '/api/me/plugins/opencli', null])
  const [putMethod, putPath, putBody] = requests[1]
  assert.equal(putMethod, 'PUT')
  assert.equal(putPath, '/api/me/plugins/opencli/configuration')
  // 验证从 GET 实际取得坐标
  assert.equal(putBody.expectedVersion, LARGE_ID)
  assert.deepEqual(putBody.secretPatch, { apiKey: { operation: 'SET', value: 'synthetic-opencli-key' } })
  assert.deepEqual(JSON.parse(putBody.valuesJson), { enabled: true, baseUrl: 'http://opencli-hub:8080' })
})

test('OpenCLI rejects a numeric configuration version before sending a write', async () => {
  const jsonCall = async (method) => {
    assert.equal(method, 'GET')
    return { configuration: { version: 1 } }
  }
  await assert.rejects(initializeOpencliPlugin({ jsonCall, ...noSleep }), /configuration.version must be a canonical positive decimal/)
})

test('test intent: opencli initialization fails when the poll never converges', async () => {
  const jsonCall = async (method) =>
    method === 'GET'
      ? {
          configuration: { version: '1' },
          status: 'NOT_CONNECTED',
          applicationError: 'saving',
        }
      : {}
  await assert.rejects(initializeOpencliPlugin({ jsonCall, ...noSleep }), /opencli plugin configuration did not converge/)
})
