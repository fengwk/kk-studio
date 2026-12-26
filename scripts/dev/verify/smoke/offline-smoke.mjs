#!/usr/bin/env node
/**
 * Container API smoke against a running application, with an optional daemon-backed Chat Space Session check.
 *
 * Driven by `offline-workspace.sh --with-app` (or `--with-session`); reads `OFFLINE_TEST_APP_URL`.
 * The Session check is opt-in because it requires a READY daemon Environment.
 */

import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import path from 'node:path'
import { pathToFileURL } from 'node:url'

import { buildOfflineSessionRequest } from './offline-workspace-payload.mjs'
import { createHttpClient } from '../e2e/lib/http.mjs'
import { canonicalUuid } from '../e2e/lib/harness.mjs'

const sleep = (millis) => new Promise((resolve) => setTimeout(resolve, millis))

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
  const tree = await jsonCall('GET', `/api/chat-spaces/${spaceId}/tree`)
  const session = tree.sessions.find(({ id }) => id === accepted.sessionId)
  assert.equal(session?.environmentId, environmentId)
  assert.equal(session.cwd, cwd)
  assert.ok(Array.isArray(session.branches))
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
  const environment = environments.find((candidate) => candidate.status === 'READY')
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

export async function runSmoke({ baseUrl, withSession = false }) {
  const client = createClient(baseUrl)
  const { jsonCall } = client
  await client.login('kkstudio', 'kkstudio')
  const identity = await jsonCall('GET', '/api/auth/me')
  assert.equal(identity?.username, 'kkstudio')
  assert.equal(identity.role, 'ADMIN')
  canonicalUuid(identity.id, 'userId')
  const defaults = await listChatSpaces(client)
  assert.ok(defaults.some((space) => space.defaultForUserId === identity.id), JSON.stringify(defaults))
  const agent = await createStubCatalog(client)
  const space = await createChatSpace(client)
  const tree = await jsonCall('GET', `/api/chat-spaces/${space.id}/tree`)
  assert.ok(Array.isArray(tree.groups) && Array.isArray(tree.sessions), JSON.stringify(tree))
  await initializeOpencliPlugin(client)

  await runChatSpaceSessionSmoke(client, {
    spaceId: space.id,
    agentId: agent.id,
    withSession,
  })
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
  try {
    await runSmoke({
      baseUrl: process.env.OFFLINE_TEST_APP_URL,
      withSession: process.argv.includes('--with-session'),
    })
  } catch (error) {
    process.stderr.write(`${error.stack ?? error}\n`)
    process.exitCode = 1
  }
}
