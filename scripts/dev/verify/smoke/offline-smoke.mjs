#!/usr/bin/env node
/**
 * Container Canvas smoke against a running application, with an optional daemon-backed Chat Space Session check.
 *
 * Driven by `offline-workspace.sh --with-app` (or `--with-session`); reads `CANVAS_TEST_APP_URL` and
 * `CANVAS_TEST_IMAGE_FIXTURE`. The Session check is opt-in because it requires a READY daemon Environment.
 * The reusable steps take an injectable client (`jsonCall`, `newId`, `sleep`) so their wire payloads,
 * revision progression and replay idempotency are exercised for real by the contract tests.
 */

import assert from 'node:assert/strict'
import { createHash, randomUUID } from 'node:crypto'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { pathToFileURL } from 'node:url'

import {
  assertCompletedRun,
  assertFunctionDefinitions,
  assertPatch,
  assertRunRevision,
  definitionVersion,
  documentRevision,
  functionBatch,
  resourceBatch,
} from './offline-canvas-contract.mjs'
import { buildOfflineSessionRequest } from './offline-workspace-payload.mjs'
import { createHttpClient } from '../e2e/lib/http.mjs'
import { canonicalUuid } from '../e2e/lib/harness.mjs'

const UUID_V4 = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i

const sleep = (millis) => new Promise((resolve) => setTimeout(resolve, millis))

/** Canvas signing is authorized by the canvas holding edge and must address the Blob, not a resource. */
export function canvasBlobUrlPath(canvasId, blobId, action) {
  assert.ok(['download-url', 'preview-url'].includes(action), `unsupported Blob URL action: ${action}`)
  return `/api/canvas/canvases/${canvasId}/blobs/${blobId}/${action}`
}

/** HTTP client for the application API: resolves to the 2xx resource body, or null for 204. */
export function createClient(baseUrl) {
  const http = createHttpClient({ baseUrl, origin: new URL(baseUrl).origin })
  return {
    newId: () => randomUUID(),
    sleep,
    async login(username, password) {
      await http.login(username, password)
    },
    async jsonCall(method, requestPath, body = null, headers = {}, expectedStatus) {
      const response = await http.request(requestPath, { method, headers, body: body ?? undefined })
      if (expectedStatus !== undefined) {
        assert.equal(response.status, expectedStatus, `${method} ${requestPath} -> HTTP ${response.status}`)
      }
      return response.status === 204 ? null : response.json
    },
  }
}

function header(headers, name) {
  const key = Object.keys(headers).find((candidate) => candidate.toLowerCase() === name.toLowerCase())
  assert.ok(key !== undefined, `missing header ${name}`)
  return headers[key]
}

function upsertedNode(patch, nodeId) {
  const item = patch.nodes.find((candidate) => candidate.type === 'UPSERT' && candidate.node.id === nodeId)
  assert.ok(item, `no upserted node ${nodeId}`)
  return item.node
}

/** Fetch a presigned or signed URL with the given init; resolves to the raw response. */
const rawFetch = (url, init = {}) => fetch(url, { signal: AbortSignal.timeout(30_000), ...init })

/**
 * Create a Function node, run it to completion and verify revision progression and replay idempotency.
 * Resolves to the node as published in the final snapshot.
 */
export async function createAndRun(client, canvasId, functionName, name, parameters, expectedCheckpointCount) {
  const { jsonCall, newId, sleep: wait } = client
  const version = definitionVersion(await jsonCall('GET', '/api/canvas/functions'), functionName)
  const current = await jsonCall('GET', `/api/canvas/canvases/${canvasId}`)
  const currentRevision = documentRevision(current.document)
  const nodeId = newId()
  const patch = await jsonCall(
    'POST',
    `/api/canvas/canvases/${canvasId}/commands`,
    functionBatch(nodeId, name, functionName, { prompt: `mock ${functionName}`, ...parameters }, newId()),
  )
  const patchRevision = assertPatch(patch, currentRevision)
  const node = upsertedNode(patch, nodeId)
  const requestId = newId()
  const runPath = `/api/canvas/canvases/${canvasId}/nodes/${node.id}/function-run`
  let run = await jsonCall('POST', runPath, { requestId, expectedVersion: version })
  for (let attempt = 0; attempt < 160; attempt += 1) {
    if (!['READY', 'RUNNING'].includes(run.status)) {
      break
    }
    await wait(100)
    run = await jsonCall('GET', runPath)
  }
  assertCompletedRun(run, nodeId, requestId)
  const snapshot = await jsonCall('GET', `/api/canvas/canvases/${canvasId}`)
  assertRunRevision(snapshot.document, patchRevision, expectedCheckpointCount)
  // 收尾后相同 requestId 重放不能启动新运行或改写资源；重放优先于版本校验。
  const replay = await jsonCall('POST', `/api/canvas/canvases/${canvasId}/nodes/${nodeId}/function-run`, {
    requestId,
    expectedVersion: version,
  })
  assert.deepEqual(replay, run)
  assert.deepEqual(await jsonCall('GET', `/api/canvas/canvases/${canvasId}`), snapshot)
  return snapshot.nodes.find((item) => item.id === node.id)
}

/**
 * Offline seed/smoke: initialize the opencli plugin through the unified plugin configuration and
 * secret API. Secrets never enter seed or schema. The expected version is the current
 * configuration version from the GET.
 */
export async function initializeOpencliPlugin(client) {
  const { jsonCall, sleep: wait } = client
  const descriptor = await jsonCall('GET', '/api/me/plugins/opencli')
  await jsonCall('PUT', '/api/me/plugins/opencli/configuration', {
    expectedVersion: descriptor.configuration.version,
    valuesJson: JSON.stringify({
      enabled: true,
      baseUrl: 'http://opencli-hub:8080',
      gptImage2: { paidEnabled: true },
      seedance: {
        enabled: true,
        workspaceId: 'mock-workspace',
        statusPollIntervalMillis: 10,
        maxWaitMillis: 30000,
      },
    }),
    secretPatch: { apiKey: { operation: 'SET', value: 'synthetic-opencli-key' } },
  })
  let current
  for (let attempt = 0; attempt < 80; attempt += 1) {
    current = await jsonCall('GET', '/api/me/plugins/opencli')
    if (
      current.status === 'CONNECTED' &&
      current.appliedVersion === current.configuration.version &&
      (current.applicationError ?? null) === null
    ) {
      return
    }
    await wait(100)
  }
  assert.fail(`opencli plugin configuration did not converge to applied CONNECTED state: ${JSON.stringify(current)}`)
}

/** Upload a Blob through a presigned PUT and verify the create-only guarantees. */
export async function uploadBlob(client, image, fetchImpl = rawFetch) {
  const sha256 = createHash('sha256').update(image).digest('hex')
  const width = image.readUInt32BE(16)
  const height = image.readUInt32BE(20)
  const reservation = await client.jsonCall('POST', '/api/platform/storage/uploads', {
    filename: 'tiny.png',
    mediaType: 'image/png',
    originalWidth: width,
    originalHeight: height,
    storedWidth: width,
    storedHeight: height,
    sizeBytes: String(image.length),
    sha256,
  })
  assert.ok(!('bucket' in reservation) && !('key' in reservation))
  assert.equal(reservation.type, 'PENDING')
  assert.ok(!('blobId' in reservation))
  assert.equal(typeof reservation.expiresAt, 'number')
  assert.match(reservation.id, UUID_V4)
  const put = reservation.presignedPut
  assert.equal(header(put.headers, 'if-none-match'), '*')
  assert.equal(header(put.headers, 'x-amz-checksum-sha256'), Buffer.from(sha256, 'hex').toString('base64'))
  const upload = (body) => fetchImpl(put.url, { method: put.method, headers: put.headers ?? {}, body })
  assert.equal((await upload(image)).status, 200)

  // 同内容重放验证 create-only；不同内容重放同时受 create-only 与 checksum 保护。
  const duplicate = await upload(image)
  assert.ok([409, 412].includes(duplicate.status), `create-only presigned PUT unexpectedly accepted a duplicate: ${duplicate.status}`)
  const replacement = Buffer.concat([Buffer.from([image[0] ^ 0xff]), image.subarray(1)])
  const overwrite = await upload(replacement)
  assert.ok(
    [400, 409, 412].includes(overwrite.status),
    `create-only presigned PUT unexpectedly overwrote original: ${overwrite.status}`,
  )

  const completed = await client.jsonCall('POST', `/api/platform/storage/uploads/${reservation.id}/complete`)
  assert.equal(completed.id, reservation.id)
  assert.equal(completed.type, 'READY')
  assert.ok(!('presignedPut' in completed))
  assert.equal(typeof completed.expiresAt, 'number')
  assert.match(completed.blobId, UUID_V4)
  return completed
}

async function assertWebpPreview({ url, headers }) {
  const response = await rawFetch(url, { headers })
  const body = Buffer.from(await response.arrayBuffer())
  assert.equal(response.status, 200)
  assert.ok(body.subarray(0, 4).toString('latin1') === 'RIFF' && body.subarray(0, 16).includes('WEBP'))
}

/** The stack starts with an empty catalog, so the smoke creates a stub provider/model/agent. */
export async function createStubCatalog({ jsonCall }) {
  const stub = await jsonCall('POST', '/api/platform/providers', {
    name: 'stub',
    description: 'offline smoke stub',
    providerType: 'openai',
    baseUrl: 'http://stub.local:8080/v1',
    credential: { operation: 'SET', value: 'stub-key' },
    modelCallTimeoutMillis: '1800000',
    modelCallIdleTimeoutMillis: '120000',
  })
  assert.equal(stub.credential?.configured, true, JSON.stringify(stub))
  // 显式 null 表示尚未配置价格；不同于完整定义中的真实零费率。
  const model = await jsonCall('POST', '/api/platform/models', {
    type: 'MODEL',
    providerName: 'stub',
    name: 'acceptance-stub',
    modelId: 'acceptance-stub',
    description: 'offline smoke stub model',
    config: {
      limit: { context: 128000, output: 4096 },
      abilities: { tools: true, reasoning: false, inputModalities: ['TEXT'] },
      pricing: null,
      defaultVariant: 'default',
      variants: [{ id: 'default', promptCacheRetention: 'NONE' }],
    },
  })
  const agent = await jsonCall('POST', '/api/platform/agents', {
    name: 'default-assistant',
    description: 'offline smoke stub agent',
    systemPrompt: 'You are the offline smoke assistant.',
    driver: 'builtin',
    defaultModelId: canonicalUuid(model?.id, 'modelId'),
    variant: 'default',
    tools: [],
    skillIds: [],
    useProjectSkills: false,
    subagentIds: [],
    launchArgs: [],
  })
  canonicalUuid(agent?.id, 'agentId')
  return agent
}

const entryPayload = (entry) => entry.payload
const isMessage = (entry, role) =>
  entry.entryType.toUpperCase() === 'MESSAGE' && entryPayload(entry).message.role === role

export async function createOfflineChatSpaceSession(client, { spaceId, environmentId, cwd, agentId, marker }) {
  const accepted = await client.jsonCall(
    'POST',
    `/api/chat-spaces/${spaceId}/sessions`,
    buildOfflineSessionRequest({ title: 'offline-smoke-session', environmentId, cwd, agentId, marker }),
    { 'Idempotency-Key': client.newId() },
  )
  canonicalUuid(accepted?.sessionId, 'sessionId')
  canonicalUuid(accepted?.threadId, 'threadId')
  canonicalUuid(accepted?.initialCommandId, 'initialCommandId')
  assert.match(accepted?.treeVersion, /^(0|[1-9][0-9]*)$/)
  return accepted
}

/** Offline Chat Space smoke: create a session with its first user message, then wait for quiescence. */
async function offlineChatSpaceSession(client, { spaceId, environmentId, cwd, agentId }) {
  const { jsonCall, sleep: wait } = client
  const marker = `offline-chat-space-smoke-${randomUUID().replaceAll('-', '').slice(0, 8)}`
  const accepted = await createOfflineChatSpaceSession(client, { spaceId, environmentId, cwd, agentId, marker })
  const threadId = accepted.threadId
  let current
  let quiescent = false
  for (let attempt = 0; attempt < 240 && !quiescent; attempt += 1) {
    current = await jsonCall('GET', `/api/harness/threads/${threadId}`)
    const candidate = current.thread
    quiescent =
      candidate.status === 'IDLE' &&
      current.queuedCommands.length === 0 &&
      current.activeAssistantOutput === null &&
      current.toolInvocations.length === 0
    if (!quiescent) {
      await wait(250)
    }
  }
  assert.ok(quiescent, `offline Chat Space thread did not become quiescent: ${JSON.stringify(current)}`)
  assert.equal(current.thread.status, 'IDLE', JSON.stringify(current))
  assert.ok(
    !current.entries.some((entry) => entry.entryType.toUpperCase() === 'ASSISTANT_ERROR'),
    JSON.stringify(current.entries),
  )
  const userEntries = current.entries.filter((entry) => isMessage(entry, 'USER'))
  assert.ok(userEntries.length > 0, `no durable USER entry: ${JSON.stringify(current.entries)}`)
  assert.ok(JSON.stringify(userEntries.at(-1)).includes(marker), JSON.stringify(current.entries))
  const assistantEntries = current.entries.filter((entry) => isMessage(entry, 'ASSISTANT'))
  assert.ok(assistantEntries.length > 0, `no durable assistant reply: ${JSON.stringify(current.entries)}`)
  const assistantText = entryPayload(assistantEntries.at(-1))
    .message.contents.filter((content) => content.type === 'text')
    .map((content) => content.text ?? '')
    .join('')
  assert.ok(assistantText.includes('offline acceptance stub'), assistantText)
  const turnEnd = current.entries.find((entry) => entry.entryType.toUpperCase() === 'TURN_END')
  assert.ok(turnEnd, 'no TURN_END entry')
  assert.equal(entryPayload(turnEnd).outcome, 'COMPLETED', JSON.stringify(turnEnd))
}

export async function runChatSpaceSessionSmoke(client, { spaceId, agentId, withSession }) {
  if (!withSession) {
    process.stdout.write('SKIP: daemon-backed Chat Space Session smoke (requires --with-session and a READY Environment).\n')
    return
  }

  const environments = await client.jsonCall('GET', '/api/platform/environments')
  assert.ok(Array.isArray(environments), JSON.stringify(environments))
  const environment = environments.find((candidate) => candidate.ready === true && candidate.status === 'READY')
  assert.ok(environment, 'no READY Environment is available for the explicitly requested Session smoke')
  canonicalUuid(environment.id, 'environmentId')
  await offlineChatSpaceSession(client, {
    spaceId,
    environmentId: environment.id,
    cwd: '/workspace',
    agentId,
  })
  process.stdout.write('PASS: daemon-backed Chat Space Session smoke completed.\n')
}

export async function listChatSpaces({ jsonCall }) {
  const spaces = await jsonCall('GET', '/api/chat-spaces')
  assert.ok(Array.isArray(spaces), JSON.stringify(spaces))
  return spaces
}

export async function createChatSpace({ jsonCall }) {
  const space = await jsonCall('POST', '/api/chat-spaces', { title: 'offline-smoke' })
  canonicalUuid(space?.id, 'spaceId')
  assert.equal(space.title, 'offline-smoke')
  return space
}

export async function runSmoke({ baseUrl, imageFixture, withSession = false }) {
  const client = createClient(baseUrl)
  const { jsonCall, newId, sleep: wait } = client
  await client.login('kkstudio', 'kkstudio')
  const image = readFileSync(imageFixture)
  const identity = await jsonCall('GET', '/api/auth/me')
  assert.equal(identity?.username, 'kkstudio')
  assert.equal(identity.role, 'ADMIN')
  canonicalUuid(identity.id, 'userId')
  const defaults = await listChatSpaces(client)
  assert.ok(defaults.some((space) => space.defaultForUserId === identity.id), JSON.stringify(defaults))
  const agent = await createStubCatalog(client)
  const space = await createChatSpace(client)
  const tree = await jsonCall('GET', `/api/chat-spaces/${space.id}/tree`)
  assert.ok(Array.isArray(tree.groups) && Array.isArray(tree.items), JSON.stringify(tree))
  const canvasRef = await jsonCall('POST', `/api/chat-spaces/${space.id}/canvases`, {
    groupId: null,
    title: 'container-resource-smoke',
    expectedTreeVersion: tree.treeVersion,
  }, { 'Idempotency-Key': randomUUID() })
  canonicalUuid(canvasRef?.canvasId, 'canvasId')
  const canvas = await jsonCall('GET', `/api/canvas/canvases/${canvasRef.canvasId}`)
  canonicalUuid(canvas.document.id, 'canvasId')
  assert.equal(canvas.document.id, canvasRef.canvasId)
  assert.equal(documentRevision(canvas.document), 0)
  const completed = await uploadBlob(client, image)

  const resourceNodeId = newId()
  const resourceRequest = resourceBatch(resourceNodeId, completed.id, newId())
  const resourcePatch = await jsonCall('POST', `/api/canvas/canvases/${canvas.document.id}/commands`, resourceRequest)
  assertPatch(resourcePatch, 0)
  // 精确 replay 是空变化集，不再次创建资源或推进 revision。
  assertPatch(await jsonCall('POST', `/api/canvas/canvases/${canvas.document.id}/commands`, resourceRequest), 1, true)
  const resource = upsertedNode(resourcePatch, resourceNodeId).resources[0]
  assert.equal(resource.blobId, completed.blobId)
  assert.equal(resource.mediaType, 'image/png')
  assert.ok(resource.width > 0 && resource.height > 0)
  assert.equal(resource.sizeBytes, String(image.length))

  const resourceSnapshot = await jsonCall('GET', `/api/canvas/canvases/${canvas.document.id}`)
  assert.equal(documentRevision(resourceSnapshot.document), 1)
  assert.equal(resourceSnapshot.nodes.length, 1)
  const snapshotResourceNode = resourceSnapshot.nodes.find((node) => node.id === resourceNodeId)
  assert.equal(snapshotResourceNode.resources[0].id, resource.id)

  const original = await jsonCall('POST', canvasBlobUrlPath(canvas.document.id, resource.blobId, 'download-url'))
  const originalResponse = await rawFetch(original.url, { headers: original.headers })
  assert.equal(originalResponse.status, 200)
  assert.ok(Buffer.from(await originalResponse.arrayBuffer()).equals(image))

  const preview = await jsonCall('POST', canvasBlobUrlPath(canvas.document.id, resource.blobId, 'preview-url'))
  assert.ok(!('bucket' in preview) && !('key' in preview))
  await assertWebpPreview(preview)

  const functionNodeId = newId()
  const functionPatch = await jsonCall(
    'POST',
    `/api/canvas/canvases/${canvas.document.id}/commands`,
    functionBatch(
      functionNodeId,
      'generated',
      'fake-image',
      { prompt: 'free deterministic image', ratio: '16:9' },
      newId(),
    ),
  )
  assertPatch(functionPatch, 1)
  const functionNode = upsertedNode(functionPatch, functionNodeId)
  const requestId = newId()
  // start 的 expectedVersion 只能来自真实目录项，绝不硬编码 epoch 或 fingerprint。
  const fakeImageVersion = definitionVersion(await jsonCall('GET', '/api/canvas/functions'), 'fake-image')
  const runPath = `/api/canvas/canvases/${canvas.document.id}/nodes/${functionNode.id}/function-run`
  const started = await jsonCall('POST', runPath, { requestId, expectedVersion: fakeImageVersion })
  assert.equal(started.requestId, requestId)
  let current
  let terminal = false
  for (let attempt = 0; attempt < 120 && !terminal; attempt += 1) {
    current = await jsonCall('GET', runPath)
    terminal = !['READY', 'RUNNING'].includes(current.status)
    if (!terminal) {
      await wait(250)
    }
  }
  assert.ok(terminal, 'fake-image FunctionRun did not reach terminal state')
  assertCompletedRun(current, functionNodeId, requestId)

  const generatedSnapshot = await jsonCall('GET', `/api/canvas/canvases/${canvas.document.id}`)
  const generatedNode = generatedSnapshot.nodes.find((node) => node.id === functionNode.id)
  // fake adapter 无外部副作用、不写 checkpoint；只剩 start/beginSubmit/confirmSubmitted/complete 四次推进。
  assert.equal(assertRunRevision(generatedSnapshot.document, 2, 0), 6)
  assert.equal(generatedNode.resources.length, 1)
  const generatedResource = generatedNode.resources[0]
  assert.equal(generatedResource.kind, 'IMAGE')
  assert.equal(generatedResource.name, 'generated.png')
  const generatedPreview = await jsonCall(
    'POST',
    canvasBlobUrlPath(canvas.document.id, generatedResource.blobId, 'preview-url'),
  )
  await assertWebpPreview(generatedPreview)

  await initializeOpencliPlugin(client)
  assertFunctionDefinitions(await jsonCall('GET', '/api/canvas/functions'))

  const gptNode = await createAndRun(client, canvas.document.id, 'gpt-image-2', 'mock-gpt', { ratio: '1:1' }, 4)
  assert.equal(gptNode.resources.length, 1)
  assert.equal(gptNode.resources[0].kind, 'IMAGE')

  // 默认 routes 为空；fake Hub 的首次 status 即 ready，无 generating 重试。
  const seedanceNode = await createAndRun(
    client,
    canvas.document.id,
    'seedance2.0fast',
    'mock-seedance',
    { ratio: '16:9', duration: 4 },
    6,
  )
  assert.equal(seedanceNode.resources.length, 1)
  assert.equal(seedanceNode.resources[0].kind, 'VIDEO')

  await runChatSpaceSessionSmoke(client, {
    spaceId: space.id,
    agentId: agent.id,
    withSession,
  })
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
  try {
    await runSmoke({
      baseUrl: process.env.CANVAS_TEST_APP_URL,
      imageFixture: process.env.CANVAS_TEST_IMAGE_FIXTURE,
      withSession: process.argv.includes('--with-session'),
    })
  } catch (error) {
    process.stderr.write(`${error.stack ?? error}\n`)
    process.exitCode = 1
  }
}
