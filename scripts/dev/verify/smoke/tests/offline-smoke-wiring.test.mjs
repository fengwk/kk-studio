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
  createClient,
  listChatSpaces,
  createStubCatalog,
  initializeOpencliPlugin,
  uploadBlob,
} from '../offline-smoke.mjs'

const REPOSITORY_ROOT = repositoryRoot()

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

test('test intent: Chat Space smoke uses the default list and creates a named owner space', async () => {
  const spaceId = '54d18f6a-2bfd-3260-9e6d-307226e3d083'
  const requests = []
  const space = { id: spaceId, title: 'offline-smoke', defaultForUserId: null }
  const identity = { id: randomUUID(), username: 'kkstudio', role: 'ADMIN' }
  const defaults = [{ id: randomUUID(), title: 'My ChatSpace', defaultForUserId: identity.id }]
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
    assert.deepEqual(await listChatSpaces(client), defaults)
    assert.deepEqual(await createChatSpace(client), space)
    assert.deepEqual(requests.map(({ method, url }) => [method, url]), [
      ['GET', '/api/chat-spaces'],
      ['POST', '/api/chat-spaces'],
    ])
    assert.deepEqual(JSON.parse(requests[1].body), { title: 'offline-smoke' })
    assert.equal(requests[1].headers['content-type'], 'application/json')
    assert.equal(requests[1].headers['idempotency-key'], undefined)
    assert.ok(requests.every(({ headers }) => headers.cookie === session), 'Chat Space requests remain authenticated')
  } finally {
    await new Promise((resolve, reject) => server.close((error) => error ? reject(error) : resolve()))
  }
})

test('test intent: daemon-backed Session smoke is skipped without querying Environments by default', async () => {
  const requests = []
  await runChatSpaceSessionSmoke(
    { jsonCall: async (...args) => requests.push(args) },
    { spaceId: randomUUID(), agentId: randomUUID(), withSession: false },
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
    }, { spaceId: randomUUID(), agentId: randomUUID(), withSession: true }),
    /no READY Environment is available for the explicitly requested Session smoke/,
  )
  assert.deepEqual(requests, [['GET', '/api/platform/environments']])
})

test('test intent: explicitly requested Session smoke selects a READY Environment by status alone', async () => {
  const spaceId = randomUUID()
  const agentId = randomUUID()
  const connectingEnvId = randomUUID()
  const readyEnvId = randomUUID()
  const sessionId = randomUUID()
  const threadId = randomUUID()
  const initialCommandId = randomUUID()
  let createdBody = null
  await runChatSpaceSessionSmoke({
    newId: () => randomUUID(),
    sleep: async () => {},
    async jsonCall(method, requestPath, body) {
      if (method === 'GET' && requestPath === '/api/platform/environments') {
        return [{ id: connectingEnvId, status: 'CONNECTING' }, { id: readyEnvId, status: 'READY' }]
      }
      if (method === 'POST' && requestPath === `/api/chat-spaces/${spaceId}/sessions`) {
        createdBody = body
        return { sessionId, threadId, treeVersion: '1', initialCommandId }
      }
      if (method === 'GET' && requestPath === `/api/chat-spaces/${spaceId}/tree`) {
        return { sessions: [{ id: sessionId, environmentId: readyEnvId, workspaceMode: 'EXISTING', cwd: '/workspace', threads: [{ id: threadId, title: 'main', cwd: '/workspace' }] }] }
      }
      if (method === 'GET' && requestPath === `/api/harness/threads/${threadId}`) {
        return {
          thread: { status: 'IDLE' },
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
  }, { spaceId, agentId, withSession: true })
  assert.equal(createdBody.environmentId, readyEnvId)
  assert.equal(createdBody.workspaceMode, 'EXISTING')
})

test('test intent: Chat Space session creation sends required placement, Idempotency-Key, and validates its receipt', async () => {
  const spaceId = randomUUID()
  const environmentId = randomUUID()
  const agentId = randomUUID()
  const sessionId = randomUUID()
  const threadId = randomUUID()
  const initialCommandId = randomUUID()
  const key = randomUUID()
  const calls = []
  const client = {
    newId: () => key,
    async jsonCall(...args) {
      calls.push(args)
      return { sessionId, threadId, treeVersion: '1', initialCommandId }
    },
  }
  const accepted = await createOfflineChatSpaceSession(client, {
    spaceId,
    environmentId,
    cwd: '/workspace/cases/offline-smoke',
    agentId,
    marker: 'offline-marker',
  })
  assert.equal(accepted.initialCommandId, initialCommandId)
  assert.deepEqual(calls, [[
    'POST',
    `/api/chat-spaces/${spaceId}/sessions`,
    {
      title: 'offline-smoke-session',
      groupId: null,
      environmentId,
      workspaceMode: 'EXISTING',
      cwd: '/workspace/cases/offline-smoke',
      agentId,
      contents: [{ type: 'TEXT', text: 'offline-marker' }],
    },
    { 'Idempotency-Key': key },
  ]])
})

test('test intent: the smoke script lives outside the deploy runtime assets', () => {
  // Human host runners belong to scripts/; deploy/ keeps only compose/images/runtime assets.
  assert.ok(existsSync(path.join(REPOSITORY_ROOT, 'scripts/dev/verify/smoke/offline-workspace.sh')))
  assert.ok(!existsSync(path.join(REPOSITORY_ROOT, 'deploy/test/run.sh')))
})

test('test intent: the stub catalog uses the unified SecretUpdate credential and current model/agent DTOs', async () => {
  const requests = []
  const agentId = randomUUID()
  const modelId = randomUUID()
  const jsonCall = async (method, requestPath, body = null) => {
    requests.push([method, requestPath, body])
    if (requestPath === '/api/platform/providers') return { credential: { configured: true } }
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
  const uploadId = randomUUID()
  const blobId = randomUUID()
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
})

// 统一初始化契约：GET 坐标 -> PUT 秘密补丁 -> 状态轮询。

const noSleep = { sleep: async () => {} }

test('test intent: opencli initialization takes coordinates from the GET and sends the secret patch', async () => {
  const requests = []
  const jsonCall = async (method, requestPath, body = null) => {
    requests.push([method, requestPath, body])
    if (method === 'GET' && requestPath === '/api/me/plugins/opencli') {
      return requests.length === 1
        ? {
            configuration: { version: '99' },
            appliedVersion: '98',
            status: 'NOT_CONNECTED',
            applicationError: null,
          }
        : {
            configuration: { version: '100' },
            appliedVersion: '100',
            status: 'CONNECTED',
            applicationError: null,
          }
    }
    if (method === 'POST' && requestPath === '/api/me/plugins/opencli/check-connection') {
      assert.deepEqual(body, { expectedVersion: '100' })
      return { pluginId: 'opencli', appliedVersion: '100', reachability: 'REACHABLE', authentication: 'ACCEPTED' }
    }
    if (method === 'PUT' && requestPath === '/api/me/plugins/opencli/configuration') {
      return { configuration: { version: '100' } }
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
  assert.equal(putBody.expectedVersion, '99')
  assert.deepEqual(putBody.secretPatch, { apiKey: { operation: 'SET', value: 'synthetic-opencli-key' } })
  assert.deepEqual(JSON.parse(putBody.valuesJson), { enabled: true, baseUrl: 'http://opencli-hub:8080' })
})

test('test intent: opencli initialization fails when the poll never converges', async () => {
  const jsonCall = async (method) =>
    method === 'GET'
      ? {
          configuration: { version: '1' },
          appliedVersion: '0',
          status: 'NOT_CONNECTED',
          applicationError: 'saving',
        }
      : {}
  await assert.rejects(initializeOpencliPlugin({ jsonCall, ...noSleep }), /opencli plugin configuration did not converge/)
})
