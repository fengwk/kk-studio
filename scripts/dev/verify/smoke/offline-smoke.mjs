#!/usr/bin/env node
/**
 * Container API smoke against a running application, with an optional daemon-backed Chat Space Session check.
 *
 * Driven by `offline-workspace.sh --with-app` (or `--with-session`); reads `OFFLINE_TEST_APP_URL` and
 * `OFFLINE_TEST_IMAGE_FIXTURE`. The Session check is opt-in because it requires a READY daemon Environment.
 */

import assert from 'node:assert/strict'
import { createHash, randomUUID } from 'node:crypto'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { pathToFileURL } from 'node:url'

import { buildOfflineSessionRequest } from './offline-workspace-payload.mjs'
import { baseModelConfig } from '../e2e/lib/fixtures.mjs'
import { assertDecimalVersion, assertExactFields, canonicalId, createHttpClient } from '../e2e/lib/http.mjs'
import { canonicalUuid } from '../e2e/lib/harness.mjs'

const sleep = (millis) => new Promise((resolve) => setTimeout(resolve, millis))

/** HTTP client for the application API: resolves to the 2xx resource body, or null for 204. */
export function createClient(baseUrl) {
  // This smoke writes deployment settings. Only accept the Compose launcher's loopback origin.
  const url = URL.parse(baseUrl)
  if (url?.protocol !== 'http:' || url.hostname !== '127.0.0.1' || baseUrl !== url.origin) {
    throw new Error('offline smoke requires the isolated Compose loopback origin')
  }
  const http = createHttpClient({ baseUrl, origin: url.origin })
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

/** Fetch a presigned or signed URL with the given init; resolves to the raw response. */
const rawFetch = (url, init = {}) => fetch(url, { signal: AbortSignal.timeout(30_000), ...init })

/**
 * Offline seed/smoke: initialize the opencli plugin through the unified plugin configuration and
 * secret API. Secrets never enter seed or schema. The expected version is the current
 * configuration version from the GET.
 */
export async function initializeOpencliPlugin(client) {
  const { jsonCall, sleep: wait } = client
  const descriptor = await jsonCall('GET', '/api/me/plugins/opencli')
  await jsonCall('PUT', '/api/me/plugins/opencli/configuration', {
    expectedVersion: canonicalId(descriptor.configuration.version, 'OpenCLI configuration.version'),
    valuesJson: JSON.stringify({
      enabled: true,
      baseUrl: 'http://opencli-hub:8080',
    }),
    secretPatch: { apiKey: { operation: 'SET', value: 'synthetic-opencli-key' } },
  })
  let current
  for (let attempt = 0; attempt < 80; attempt += 1) {
    current = await jsonCall('GET', '/api/me/plugins/opencli')
    canonicalId(current.configuration.version, 'OpenCLI configuration.version')
    if (current.appliedVersion !== undefined) canonicalId(current.appliedVersion, 'OpenCLI appliedVersion')
    if (
      current.status === 'CONNECTED' &&
      current.appliedVersion === current.configuration.version &&
      (current.applicationError ?? null) === null
    ) {
      const check = await jsonCall('POST', '/api/me/plugins/opencli/check-connection', {
        expectedVersion: current.appliedVersion,
      })
      assert.equal(check.pluginId, 'opencli')
      assert.equal(check.appliedVersion, current.appliedVersion)
      assert.equal(check.reachability, 'REACHABLE')
      assert.equal(check.authentication, 'ACCEPTED')
      return
    }
    await wait(100)
  }
  assert.fail('opencli plugin configuration did not converge to applied CONNECTED state')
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
  const uploadId = canonicalId(reservation.id, 'uploadId')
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

  const completed = await client.jsonCall('POST', `/api/platform/storage/uploads/${uploadId}/complete`)
  assert.equal(completed.id, uploadId)
  assert.equal(completed.type, 'READY')
  assert.ok(!('presignedPut' in completed))
  assert.equal(typeof completed.expiresAt, 'number')
  canonicalId(completed.blobId, 'blobId')
  return completed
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
  canonicalId(stub.id, 'providerId')
  // 显式 null 表示尚未配置价格；不同于完整定义中的真实零费率。
  const model = await jsonCall('POST', '/api/platform/models', {
    type: 'MODEL',
    providerName: 'stub',
    name: 'acceptance-stub',
    modelId: 'acceptance-stub',
    description: 'offline smoke stub model',
    config: baseModelConfig({ limit: { context: 128000, output: 4096 }, pricing: null }),
  })
  const agent = await jsonCall('POST', '/api/platform/agents', {
    name: 'default-assistant',
    description: 'offline smoke stub agent',
    systemPrompt: 'You are the offline smoke assistant.',
    driver: 'builtin',
    defaultModelId: canonicalId(model?.id, 'modelId'),
    variant: 'default',
    tools: [],
    skillIds: [],
    useProjectSkills: false,
    allowDelegation: false,
    subagentIds: [],
    launchArgs: [],
  })
  canonicalId(agent?.id, 'agentId')
  return agent
}

const entryPayload = (entry) => entry.payload
const isMessage = (entry, role) =>
  entry.entryType.toUpperCase() === 'MESSAGE' && entryPayload(entry).message.role === role

export async function createOfflineChatSpaceSession(client, { spaceId, environmentId, cwd, agentId, marker }) {
  const accepted = await client.jsonCall(
    'POST',
    `/api/chat-spaces/${canonicalId(spaceId, 'spaceId')}/sessions`,
    buildOfflineSessionRequest({ title: 'offline-smoke-session', environmentId, cwd, agentId, marker }),
    { 'Idempotency-Key': canonicalUuid(client.newId(), 'Idempotency-Key') },
  )
  assertExactFields(accepted, ['sessionId', 'threadId'], 'Session creation receipt')
  canonicalId(accepted.sessionId, 'sessionId')
  canonicalId(accepted.threadId, 'threadId')
  return accepted
}

async function readChatSpaceTree({ jsonCall }, spaceId) {
  const tree = await jsonCall('GET', `/api/chat-spaces/${canonicalId(spaceId, 'spaceId')}/tree`)
  assertExactFields(tree, ['groups', 'sessions'], 'Chat Space tree')
  assert.ok(Array.isArray(tree.groups) && Array.isArray(tree.sessions), JSON.stringify(tree))
  return tree
}

/** Offline Chat Space smoke: create a session with its first user message, then wait for quiescence. */
async function offlineChatSpaceSession(client, { spaceId, environmentId, cwd, agentId }) {
  const { jsonCall, sleep: wait } = client
  const marker = `offline-chat-space-smoke-${randomUUID().replaceAll('-', '').slice(0, 8)}`
  const accepted = await createOfflineChatSpaceSession(client, { spaceId, environmentId, cwd, agentId, marker })
  const tree = await readChatSpaceTree(client, spaceId)
  const session = tree.sessions.find(({ id }) => id === accepted.sessionId)
  assert.equal(session?.environmentId, environmentId)
  assert.equal(session.workspaceMode, 'EXISTING')
  assert.equal(session.cwd, cwd)
  const threadId = accepted.threadId
  assert.ok(Array.isArray(session.threads))
  assert.equal(session.threads.find(({ id }) => id === threadId)?.cwd, cwd)
  let current
  let quiescent = false
  for (let attempt = 0; attempt < 240 && !quiescent; attempt += 1) {
    current = await jsonCall('GET', `/api/harness/threads/${threadId}`)
    const candidate = current.thread
    assert.equal(candidate.threadId, threadId)
    assert.equal(candidate.sessionId, accepted.sessionId)
    canonicalId(candidate.headEntryId, 'headEntryId')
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
  const environment = environments.find((candidate) => candidate.status === 'READY')
  assert.ok(environment, 'no READY Environment is available for the explicitly requested Session smoke')
  await offlineChatSpaceSession(client, {
    spaceId,
    environmentId: environment.id,
    cwd: '/workspace',
    agentId,
  })
  process.stdout.write('PASS: daemon-backed Chat Space Session smoke completed.\n')
}

async function listChatSpaces({ jsonCall }) {
  const spaces = await jsonCall('GET', '/api/chat-spaces')
  assert.ok(Array.isArray(spaces), JSON.stringify(spaces))
  for (const space of spaces) {
    canonicalId(space.id, 'spaceId')
    if (space.defaultForUserId != null) canonicalId(space.defaultForUserId, 'defaultForUserId')
  }
  return spaces
}

export async function createChatSpace({ jsonCall }) {
  const space = await jsonCall('POST', '/api/chat-spaces', { title: 'offline-smoke' })
  canonicalId(space?.id, 'spaceId')
  assert.equal(space.title, 'offline-smoke')
  return space
}

export async function verifyOfflineIdentity(client) {
  const { jsonCall } = client
  const identity = await jsonCall('GET', '/api/auth/me')
  assert.equal(identity?.username, 'kkstudio')
  assert.equal(identity.role, 'ADMIN')
  canonicalId(identity.id, 'userId')
  const deployment = await jsonCall('GET', '/api/auth/deployment')
  canonicalUuid(deployment?.deploymentId, 'deploymentId')
  const defaults = await listChatSpaces(client)
  assert.ok(defaults.some((space) => space.defaultForUserId === identity.id), JSON.stringify(defaults))
}

/** Only the Compose mock aliases used by this run may receive private outbound requests. */
export async function runOfflineMockChecks(client, options) {
  const settingsPath = '/api/platform/settings'
  const settings = await client.jsonCall('GET', settingsPath)
  const { tool, aiRuntime, environment, backendNetwork, storageMedia, mux, advanced } = settings
  const original = backendNetwork.allowedPrivateDestinations
  assert.equal(typeof original, 'string')
  const update = (expectedVersion, allowedPrivateDestinations) => {
    assertDecimalVersion(expectedVersion, 'settings.version')
    return client.jsonCall('PUT', settingsPath, {
      tool, aiRuntime, environment, storageMedia, mux, advanced, expectedVersion,
      backendNetwork: { ...backendNetwork, allowedPrivateDestinations },
    }, {}, 200)
  }
  const hosts = options.withSession ? 'opencli-hub,stub.local' : 'opencli-hub'
  const applied = await update(settings.version, hosts)
  try {
    assert.equal(applied.backendNetwork.allowedPrivateDestinations, hosts)
    await initializeOpencliPlugin(client)
    await runChatSpaceSessionSmoke(client, options)
  } finally {
    // Restore only our own write; a concurrent settings update must cause a CAS conflict.
    const restored = await update(applied.version, original)
    assert.equal(restored.backendNetwork.allowedPrivateDestinations, original)
  }
}

export async function runSmoke({ baseUrl, imageFixture, withSession = false }) {
  const client = createClient(baseUrl)
  await client.login('kkstudio', 'kkstudio')
  const image = readFileSync(imageFixture)
  await verifyOfflineIdentity(client)
  const agent = await createStubCatalog(client)
  const space = await createChatSpace(client)
  assert.deepEqual(await readChatSpaceTree(client, space.id), { groups: [], sessions: [] })
  await uploadBlob(client, image)
  await runOfflineMockChecks(client, {
    spaceId: space.id,
    agentId: agent.id,
    withSession,
  })
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
  try {
    await runSmoke({
      baseUrl: process.env.OFFLINE_TEST_APP_URL,
      imageFixture: process.env.OFFLINE_TEST_IMAGE_FIXTURE,
      withSession: process.argv.includes('--with-session'),
    })
  } catch (error) {
    process.stderr.write(`${error.stack ?? error}\n`)
    process.exitCode = 1
  }
}
