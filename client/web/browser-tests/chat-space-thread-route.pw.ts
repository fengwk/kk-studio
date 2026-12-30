import { TEST_DEPLOYMENT } from '@/test-support/deployment-fixture'
import { expect, test } from './fixture'
import type { BrowserContext, Page, TestInfo } from '@playwright/test'
import { APPLICATION_EVENTS_WEBSOCKET_URL, createApplicationEventsMuxPeer } from './application-events-mux'
import { decodeServerMessage } from '@/platform/app-events/protocol'
import type {
  ChatSpaceEnvironmentDTO,
  HarnessBranchSettingsDTO,
  HarnessThreadSnapshotDTO,
} from '@/shared/api/generated/contracts'
import { testChatSpaceEnvironment } from '@/test-support/environment-test-fixtures'

const SPACE_ID = '4043309056000000001'
const OTHER_SPACE_ID = '4043309056000000002'
const USER_ID = '4060086272000000001'
const GROUP_ID = '4076863488000000001'
const SESSION_ID = '4076863488000000003'
const THREAD_ID = '9007199254740992'
const OTHER_THREAD_ID = '4093640704000000003'
const OTHER_SESSION_ID = '4076863488000000004'
const OTHER_ENVIRONMENT_ID = '4127195136000000003'
const TEMP_RECEIPT_ID = '4227858432000000001'
const REVIEW_THREAD_ID = '9007199254740993'
const NEW_SESSION_ID = '4110417920000000001'
const NEW_THREAD_ID = '4110417920000000002'
const ENVIRONMENT_ID = '4127195136000000001'
const LOCAL_AGENT_ID = '4143972352000000002'
const SHARED_AGENT_ID = '4143972352000000003'
const PERSONAL_ENVIRONMENT_ID = '4127195136000000002'
const SHARING_OWNER_ID = '4060086272000000002'
const ENVIRONMENT_NAME = 'Test environment'
const AGENT_ID = '4143972352000000001'
const TEST_MODEL_ID = '4177526784000000017'
const TEST_GROUP_MODEL_ID = '4177526784000000018'
const ROOT_ENTRY_ID = '4160749568000000001'
const MESSAGE_ENTRY_ID = '4160749568000000002'
const TURN_END_ENTRY_ID = '4160749568000000003'
const TREE_CURSOR = 'a'.repeat(64)
const MESSAGE = 'Route-level thread renderer check'
const CREATED_MESSAGE = 'Created session thread is active'
const LOCAL_TOOL_ENTRY_ID = '4194304000000000161'
const LOCAL_EXECUTION_ID = '4194304000000000001'
const LOCAL_CONTROL_ID = '4194304000000000002'
const LOCAL_USER_ENTRY_ID = '4194304000000000003'
const LOCAL_ASSISTANT_ENTRY_ID = '4194304000000000004'
const LOCAL_TURN_END_ENTRY_ID = '4194304000000000005'
const LOCAL_ASSISTANT_TEXT = 'The workspace scan is complete.'
const LOCAL_USER_TEXT = 'Inspect the workspace and summarize the changes.'

const BRANCH_SETTINGS: HarnessBranchSettingsDTO = {
  agentId: AGENT_ID,
  agentName: 'assistant',
  driver: 'builtin',
  execution: null,
  modelName: 'Test model',
  variant: 'default',
}
const LOCAL_BRANCH_SETTINGS: HarnessBranchSettingsDTO = {
  agentId: AGENT_ID,
  agentName: 'assistant',
  driver: 'local',
  execution: null,
  modelName: 'sonnet',
  variant: 'high',
}

function entrySettings(settings: HarnessBranchSettingsDTO) {
  return { agentId: settings.agentId, agentName: settings.agentName, execution: settings.execution }
}
const tree = {
  groups: [{ id: GROUP_ID, parentId: null, name: 'Projects', position: 0 }],
  sessions: [{ id: SESSION_ID, groupId: GROUP_ID, position: 0, title: 'Project session', workspaceMode: 'EXISTING', threads: [{ id: THREAD_ID, title: 'Main', cwd: '/work/project' }, { id: REVIEW_THREAD_ID, title: 'Review', cwd: '/work/project' }],
    environmentId: ENVIRONMENT_ID, cwd: '/work/project', createdByUserId: USER_ID }],
}
const otherTree = {
  groups: [], sessions: [{ id: OTHER_SESSION_ID, groupId: null, position: 0,
    title: 'B session',
    workspaceMode: 'EXISTING', threads: [{ id: OTHER_THREAD_ID, title: 'B main', cwd: '/work/space-b' }], environmentId: OTHER_ENVIRONMENT_ID, cwd: '/work/space-b', createdByUserId: USER_ID }],
}

function completedHead(turnCount: number) {
  return String(10000 + turnCount)
}

function mockThreadSnapshot(
  threadId: string,
  sessionId: string,
  sentMessage?: string,
  localTurn = false,
  actorId = USER_ID,
  abandoned = false,
  tempAttachment = false,
  yoloEnabled = false,
  branchSettings: HarnessBranchSettingsDTO = localTurn ? LOCAL_BRANCH_SETTINGS : BRANCH_SETTINGS,
): HarnessThreadSnapshotDTO {
  const threadVersion = localTurn ? (abandoned ? '8' : '7') : sentMessage
    ? branchSettings === BRANCH_SETTINGS ? '2' : '3'
    : '1'
  const messageEntries: HarnessThreadSnapshotDTO['entries'] = sentMessage ? [
    { entryId: MESSAGE_ENTRY_ID, sessionId, parentEntryId: ROOT_ENTRY_ID, entryType: 'MESSAGE',
      payload: { message: { role: 'USER', contents: [{ type: 'text', text: sentMessage }] } }, createdAt: 1, usageCost: null },
    { entryId: TURN_END_ENTRY_ID, sessionId, parentEntryId: MESSAGE_ENTRY_ID, entryType: 'TURN_END',
      payload: { reason: 'COMPLETED' }, createdAt: 2, usageCost: null },
  ] : []
  const tempEntries: HarnessThreadSnapshotDTO['entries'] = tempAttachment ? [
    { entryId: MESSAGE_ENTRY_ID, sessionId, parentEntryId: ROOT_ENTRY_ID, entryType: 'MESSAGE',
      payload: { message: { role: 'USER', contents: [{ type: 'temp_file', receiptId: TEMP_RECEIPT_ID, name: 'Space B report.txt' }] } },
      createdAt: 1, usageCost: null },
    { entryId: TURN_END_ENTRY_ID, sessionId, parentEntryId: MESSAGE_ENTRY_ID, entryType: 'TURN_END',
      payload: { reason: 'COMPLETED' }, createdAt: 2, usageCost: null },
  ] : []
  const localEntries: HarnessThreadSnapshotDTO['entries'] = localTurn ? [
    { entryId: LOCAL_USER_ENTRY_ID, sessionId, parentEntryId: ROOT_ENTRY_ID, entryType: 'MESSAGE',
      payload: { message: { role: 'USER', contents: [{ type: 'text', text: LOCAL_USER_TEXT }] } },
      createdAt: 1, usageCost: null },
    { entryId: LOCAL_ASSISTANT_ENTRY_ID, sessionId, parentEntryId: LOCAL_USER_ENTRY_ID, entryType: 'MESSAGE',
      payload: { message: { role: 'ASSISTANT', contents: [
        { type: 'text', text: LOCAL_ASSISTANT_TEXT },
        { type: 'tool_call', toolCallId: 'native-bash', toolName: 'Bash', rendererKey: 'native', argumentsJson: '{"command":"npm test"}' },
      ] } },
      createdAt: 2, usageCost: null },
    { entryId: LOCAL_TOOL_ENTRY_ID, sessionId, parentEntryId: LOCAL_ASSISTANT_ENTRY_ID, entryType: 'MESSAGE',
      payload: { message: { role: 'TOOL', contents: [{ type: 'tool_result', toolCallId: 'native-bash', toolName: 'Bash', rendererKey: 'native', error: false,
        contents: [{ type: 'text', text: '3 tests passed' }], detailsJson: '{"kind":"native.tool","action":{"kind":"run_command","command":"npm test"}}' }] },
        toolResultMetadata: { assistantEntryId: LOCAL_ASSISTANT_ENTRY_ID, callIndex: 0, status: 'SUCCEEDED' } },
      createdAt: 2, usageCost: null },
    { entryId: LOCAL_TURN_END_ENTRY_ID, sessionId, parentEntryId: LOCAL_TOOL_ENTRY_ID, entryType: 'TURN_END',
      payload: { reason: 'COMPLETED' }, createdAt: 3, usageCost: null },
  ] : []
  return {
    jobs: [],
    activeControlId: null,
    currentActorId: null,
    thread: {
      threadId, name: 'assistant', sessionId,
      headEntryId: localTurn ? LOCAL_TURN_END_ENTRY_ID : sentMessage || tempAttachment ? TURN_END_ENTRY_ID : ROOT_ENTRY_ID,
      parentThreadId: null, rootThreadId: threadId, yoloEnabled, version: threadVersion, status: localTurn && !abandoned ? 'EXIT_PENDING' : 'IDLE',
      executionControl: localTurn ? 'STOPPED' : 'RUNNABLE',
      branchSettings,
      contextWindow: 128_000,
      createdAt: 1, updatedAt: 1,
    },
    baseEntryId: null,
    entries: [{ entryId: ROOT_ENTRY_ID, sessionId, parentEntryId: null, entryType: 'ROOT',
      payload: { settings: entrySettings(branchSettings) }, createdAt: 0, usageCost: null },
    ...(localTurn ? localEntries : tempAttachment ? tempEntries : messageEntries)],
    queuedCommands: [], activeAssistantOutput: null, generationFailures: [], toolInvocations: [], stopReceipts: [],
    unconfirmedExecutions: localTurn && !abandoned ? [{ executionId: LOCAL_EXECUTION_ID, controlId: LOCAL_CONTROL_ID, actorId,
      expectedVersion: '7', kind: 'LOCAL_EXECUTION', registeredAt: 1 }] : [],
  }
}

function mockThreadTreeNode(threadId: string) {
  return [{ threadId, kind: 'USER',
    parentThreadId: null, name: 'assistant', agentId: BRANCH_SETTINGS.agentId, agentName: 'assistant',
    driver: BRANCH_SETTINGS.driver, execution: BRANCH_SETTINGS.execution, modelName: BRANCH_SETTINGS.modelName, variant: BRANCH_SETTINGS.variant,
    status: 'IDLE', executionControl: 'RUNNABLE', turnCount: 0, toolCallCount: 0, outcome: null, updatedAt: 1 }]
}

async function mockChatSpace(
  context: BrowserContext,
  options: {
    localTurn?: boolean
    actorId?: string
    sharedEnvironment?: boolean
    environmentCapabilities?: { name: string; enabled: boolean }[]
    overrideAgents?: boolean
    sharedLocalSnapshot?: (snapshot: HarnessThreadSnapshotDTO) => HarnessThreadSnapshotDTO
    queuedCommands?: HarnessThreadSnapshotDTO['queuedCommands']
    archivedAt?: number
    crossSpace?: boolean
  } = {},
) {
  const { localTurn = false, actorId = USER_ID, sharedEnvironment = false, environmentCapabilities = [], overrideAgents = false, sharedLocalSnapshot, queuedCommands = [], crossSpace = false } = options
  const snapshotFor = (threadId: string, sessionId: string, text?: string) => {
    const snapshot = mockThreadSnapshot(threadId, sessionId, text, localTurn, actorId, abandoned, threadId === OTHER_THREAD_ID, yoloEnabled,
      threadId === THREAD_ID && overrideAgents ? headBranchSettings : undefined)
    const withQueue = threadId === THREAD_ID && queuedCommands.length > 0
      ? {
          ...snapshot,
          activeControlId: '4177526784000000153',
          thread: { ...snapshot.thread, status: 'RUNNING' as const },
          queuedCommands,
        }
      : snapshot
    if (overrideAgents && threadId === THREAD_ID && text) {
      const version = String(sentRequests.length + 1)
      const headEntryId = completedHead(sentRequests.length)
      return { ...withQueue,
        thread: { ...withQueue.thread, headEntryId, version },
        entries: withQueue.entries.map(entry => entry.entryId === TURN_END_ENTRY_ID ? { ...entry, entryId: headEntryId } : entry),
      }
    }
    return sharedLocalSnapshot ? sharedLocalSnapshot(withQueue) : withQueue
  }
  // Serve the production entry on both URLs, as the deployed SPA fallback would.
  await context.route(/\/(?:spaces|workspaces)\/[^/?]+(?:\?|$)/, async route => {
    const entry = await route.fetch({ url: new URL('/browser-tests/chat-space-route.html', route.request().url()).toString() })
    await route.fulfill({ response: entry })
  })
  const snapshots = new Map<string, { sessionId: string; text?: string }>([
    [THREAD_ID, { sessionId: SESSION_ID }], [REVIEW_THREAD_ID, { sessionId: SESSION_ID }],
    ...(crossSpace ? [[OTHER_THREAD_ID, { sessionId: OTHER_SESSION_ID }] as const] : []),
  ])
  const sentRequests: Array<{ threadId: string; body: Record<string, unknown> }> = []
  const abandonRequests: Array<{ threadId: string; executionId: string; body: Record<string, unknown> }> = []
  const unhandledApiRequests: string[] = []
  const threadSubscriptions = new Set<string>()
  const treeSubscriptions: string[] = []
  const treeGets: string[] = []
  let created: { threadId: string; sessionId: string } | undefined
  let abandoned = false
  let directory = tree
  let directorySubscription: { subscriptionId: string; send: (frame: unknown) => void } | undefined
  let placementReady = true
  let updateEnvironment: ((ready: boolean) => void) | undefined
  let push: ((frame: unknown) => void) | undefined
  let otherSpaceDenied = false
  let otherAgentName = 'B shared Agent'
  const spaceReads: string[] = []
  const tempArchiveRequests: string[] = []
  const uploadIntents: Array<Record<string, unknown>> = []
  const localModelsRequests: Array<{ threadId: string; agentId: string | null }> = []
  let localModelsKind: 'OK' | 'UNAUTHENTICATED' | 'UNSUPPORTED' = 'OK'
  let yoloEnabled = false
  let headBranchSettings = BRANCH_SETTINGS
  const yoloWrites: Array<Record<string, unknown>> = []

  let disconnectEvents: (() => Promise<void>) | undefined
  const onEvent: NonNullable<Parameters<typeof createApplicationEventsMuxPeer>[1]> = (frame, send) => {
    push = send
    if (frame.type === 'file-grant' && frame.mode === 'upload') {
      uploadIntents.push(frame)
      send({ type: 'file-grant-result', requestId: frame.requestId, status: 'OFFLINE' })
      return
    }
    if (frame.type === 'subscribe' && frame.resource) {
      const resource = frame.resource as { kind?: string; id?: string }
      if (resource.kind === 'chat-space-tree') {
        const { subscriptionId } = frame
        if (typeof subscriptionId !== 'string') return
        const subscription = { resource, subscriptionId }
        if (resource.id === OTHER_SPACE_ID && otherSpaceDenied) {
          send({ type: 'error', ...subscription, code: 'RESOURCE_NOT_FOUND', message: 'Space access revoked' })
          return
        }
        if (resource.id === SPACE_ID) directorySubscription = { subscriptionId, send }
        send({ type: 'subscribed', ...subscription })
        send({ type: 'event', ...subscription, name: 'snapshot', data: resource.id === OTHER_SPACE_ID ? otherTree : directory })
      } else if (resource.kind === 'thread') {
        threadSubscriptions.add(resource.id!)
        if (resource.id === OTHER_THREAD_ID && otherSpaceDenied) {
          send({ type: 'error', resource, code: 'RESOURCE_NOT_FOUND', message: 'Space access revoked' })
          return
        }
        send({ type: 'subscribed', resource, cursor: '0' })
        const id = resource.id!
        const current = snapshots.get(id)
        if (current) {
          const event = { type: 'event', resource, name: 'snapshot', data: snapshotFor(id, current.sessionId, current.text) }
          expect(decodeServerMessage(JSON.stringify(event))).toMatchObject({ type: 'event' })
          send(event)
        } else {
          send({ type: 'error', resource, code: 'RESOURCE_NOT_FOUND', message: 'Resource not found' })
        }
      } else if (resource.kind === 'thread-tree') {
        treeSubscriptions.push(resource.id!)
        send({ type: 'subscribed', resource, cursor: TREE_CURSOR })
        send({ type: 'event', resource, name: 'snapshot', cursor: TREE_CURSOR, data: { nodes: mockThreadTreeNode(resource.id!) } })
      } else {
        send({ type: 'subscribed', resource, cursor: '0' })
        if (resource.kind === 'environments') {
          updateEnvironment = (ready) => {
            placementReady = ready
            send({ type: 'event', resource, name: 'changed', data: {} })
          }
        }
      }
      return
    }
    const resource = frame.resource as { kind?: string; id?: string } | undefined
    if (frame.type === 'refresh' && resource?.kind === 'thread') {
      const current = snapshots.get(resource.id!)
      if (current) send({ type: 'event', resource, name: 'snapshot', data: snapshotFor(resource.id!, current.sessionId, current.text) })
    }
  }
  await context.routeWebSocket(APPLICATION_EVENTS_WEBSOCKET_URL, socket => {
    disconnectEvents = () => socket.close({ code: 1012, reason: 'Service restart' })
    createApplicationEventsMuxPeer(socket, onEvent)
  })

  await context.route('**/api/**', async route => {
    const request = route.request()
    const url = new URL(request.url())
    const path = url.pathname
    const method = request.method()
    const json = (value: unknown) => route.fulfill({ json: value })
    if (method === 'GET' && path.endsWith('/tree')) treeGets.push(path)

    if (path === '/api/auth/deployment') return route.fulfill({ json: { deploymentId: TEST_DEPLOYMENT } })
    if (path === '/api/auth/me' && method === 'GET') return json({ id: USER_ID, username: 'tester', role: 'USER' })
    if (path === '/api/chat-spaces' && method === 'GET') return json([
      { id: SPACE_ID, title: 'Research room', version: '1', archivedAt: options.archivedAt ?? null },
      ...(crossSpace && !otherSpaceDenied ? [{ id: OTHER_SPACE_ID, title: 'Space B directory title', version: '1', archivedAt: null }] : []),
    ])
    if (path === `/api/chat-spaces/${OTHER_SPACE_ID}/tree` && method === 'GET' && crossSpace) {
      if (otherSpaceDenied) return route.fulfill({ status: 404, contentType: 'application/problem+json', json: { status: 404 } })
      return json(otherTree)
    }
    if (/^\/api\/chat-spaces\/[^/]+\/threads\/[^/]+\/workspace\/merge$/.test(path) && method === 'GET') return json({ active: null, last: null })
    if (path.endsWith('/workspace-capability') && method === 'GET') return json({ available: true })
    if (/^\/api\/chat-spaces\/[^/]+\/threads\/[^/]+\/workspace$/.test(path) && method === 'GET') {
      const tid = path.split('/')[5]
      const owner = [...tree.sessions, ...otherTree.sessions].find(session => session.threads.some(thread => thread.id === tid))
      return json({ mode: 'EXISTING', cwd: owner?.cwd ?? '/work/project', commit: null, unavailableReason: null, rebuildable: false })
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/environments` && method === 'GET') {
      const placement = testChatSpaceEnvironment({
        id: ENVIRONMENT_ID,
        name: ENVIRONMENT_NAME,
        ownerId: sharedEnvironment ? SHARING_OWNER_ID : USER_ID,
        sharedInSpace: sharedEnvironment,
        status: placementReady ? 'READY' : 'OFFLINE',
        capabilities: environmentCapabilities,
      })
      const environments: ChatSpaceEnvironmentDTO[] = sharedEnvironment
        ? [testChatSpaceEnvironment({ id: PERSONAL_ENVIRONMENT_ID, name: ENVIRONMENT_NAME, ownerId: USER_ID }), placement]
        : [placement]
      return json(environments)
    }
    if (path === `/api/chat-spaces/${OTHER_SPACE_ID}/environments` && method === 'GET' && crossSpace) {
      spaceReads.push(path)
      const environments: ChatSpaceEnvironmentDTO[] = [testChatSpaceEnvironment({
        id: OTHER_ENVIRONMENT_ID,
        name: 'Space B environment',
        ownerId: USER_ID,
        sharedInSpace: true,
        status: 'OFFLINE',
        statusExpiresAt: null,
      })]
      return json(environments)
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/agents` && method === 'GET') {
      return json([{ id: AGENT_ID, name: 'assistant', driver: localTurn || sharedLocalSnapshot ? 'local' : 'builtin', description: null,
        environmentId: localTurn || sharedLocalSnapshot ? ENVIRONMENT_ID : null,
        runtime: localTurn || sharedLocalSnapshot ? 'claude' : null, ownerId: USER_ID, sharedInSpace: false }, ...(overrideAgents ? [
        { id: SHARED_AGENT_ID, name: 'shared', driver: 'local', environmentId: ENVIRONMENT_ID, runtime: 'claude', ownerId: SHARING_OWNER_ID, sharedInSpace: true },
      ] : [])])
    }
    if (path === `/api/chat-spaces/${OTHER_SPACE_ID}/agents` && method === 'GET' && crossSpace) {
      spaceReads.push(path)
      return json([{ id: SHARED_AGENT_ID, name: otherAgentName, driver: 'local', description: null,
        environmentId: OTHER_ENVIRONMENT_ID, runtime: 'claude', ownerId: SHARING_OWNER_ID, sharedInSpace: true }])
    }
    if (path === '/api/platform/models' && method === 'GET') {
      return json([
        {
          id: TEST_MODEL_ID, type: 'MODEL', name: 'Test model', providerName: 'test', modelId: 'test/model',
          description: null, version: '1', createdAt: 1, updatedAt: 1,
          config: {
            limit: { context: 128_000, output: 8192 },
            abilities: { tools: true, reasoning: false, midConversationSystemMessages: false, messageLevelEffort: false, inputModalities: ['TEXT'] },
            pricing: null,
            defaultVariant: 'default',
            variants: [{ id: 'default', promptCacheRetention: 'NONE' }, { id: 'fast', promptCacheRetention: 'NONE' }],
          },
        },
        {
          id: TEST_GROUP_MODEL_ID, type: 'GROUP', name: 'Test group',
          description: null, version: '1', createdAt: 1, updatedAt: 1,
          group: { members: [], fallbackStatusCodes: [], cooldownSeconds: 0 },
          config: {
            limit: { context: 128_000, output: 8192 },
            abilities: { tools: true, reasoning: false, midConversationSystemMessages: false, messageLevelEffort: false, inputModalities: ['TEXT'] },
            pricing: null,
            defaultVariant: null,
            variants: [],
          },
        },
      ])
    }
    if (path === `/api/harness/threads/${THREAD_ID}/local-models` && method === 'GET') {
      const agentId = url.searchParams.get('agentId')
      localModelsRequests.push({ threadId: THREAD_ID, agentId })
      expect(agentId).toBe(LOCAL_AGENT_ID)
      if (localModelsKind !== 'OK') {
        return json({ kind: localModelsKind, detail: localModelsKind === 'UNAUTHENTICATED' ? 'Sign in to Claude Code to browse models.' : 'This runtime does not expose a model catalog.', models: [] })
      }
      return json({ kind: 'OK', detail: null, models: [
        { id: 'sonnet', displayName: 'Sonnet', providerId: 'anthropic', providerName: 'Anthropic', effortLevels: ['low', 'medium', 'high'], defaultEffort: 'high', isDefault: true, disabledReason: null },
        { id: 'opus', displayName: 'Opus', providerId: 'anthropic', providerName: 'Anthropic', effortLevels: ['low', 'medium'], defaultEffort: 'medium', isDefault: false, disabledReason: null },
        { id: 'gpt-5', displayName: 'GPT-5', providerId: 'openai', providerName: 'OpenAI', effortLevels: ['low', 'high'], defaultEffort: 'high', isDefault: false, disabledReason: 'Unavailable in this runtime' },
        { id: 'runtime-default', displayName: 'Runtime default', providerId: null, providerName: null, effortLevels: ['medium'], defaultEffort: 'medium', isDefault: false, disabledReason: null },
      ] })
    }
    if (path === '/api/platform/agents' && method === 'GET') {
      if (sharedLocalSnapshot) return json([])
      return json([{ id: AGENT_ID, name: 'assistant', driver: localTurn ? 'local' : 'builtin',
        environmentId: localTurn ? ENVIRONMENT_ID : null,
        runtime: localTurn ? 'claude' : null, tools: [], skillIds: [], useProjectSkills: false, allowDelegation: false, subagentIds: [], launchArgs: [],
        archived: false, sharedSpaceCount: 0, version: '1', createdAt: 1, updatedAt: 1 }, ...(overrideAgents ? [
        { id: LOCAL_AGENT_ID, name: 'local owner', driver: 'local', environmentId: ENVIRONMENT_ID, runtime: 'claude', model: 'sonnet', effort: 'high', archived: false },
      ] : [])])
    }
    const tempArchiveMatch = path.match(/^\/api\/chat-spaces\/([^/]+)\/sessions\/([^/]+)\/temp-attachments\/([^/]+)\/archive$/)
    if (tempArchiveMatch && method === 'GET') return json({ archived: true })
    if (path === `/api/chat-spaces/${SPACE_ID}/sessions/${SESSION_ID}/temp-attachments/${TEMP_RECEIPT_ID}/archive/download` && method === 'GET') {
      return route.fulfill({ contentType: 'application/octet-stream', body: 'archived' })
    }
    if (tempArchiveMatch && method === 'POST') {
      tempArchiveRequests.push(path)
      return json({ archived: true })
    }
    if (path === '/api/harness/actor-threads' && method === 'GET' && crossSpace) return json([
      { threadId: THREAD_ID, name: 'A root', status: 'RUNNING', currentActorId: USER_ID,
        chatSpaceId: SPACE_ID, chatSpaceName: 'Research room', updatedAt: 1767225600000 },
      ...(!otherSpaceDenied ? [{ threadId: OTHER_THREAD_ID, name: 'B running root',
        status: 'RUNNING', currentActorId: USER_ID, chatSpaceId: OTHER_SPACE_ID, chatSpaceName: 'Space B directory title', updatedAt: 1767225600000 }] : []),
    ])
    if (path === '/api/harness/interactions' && method === 'GET') {
      const root = url.searchParams.get('rootThreadId')
      const items = crossSpace && !otherSpaceDenied && (root == null || root === OTHER_THREAD_ID) ? [{
        type: 'APPROVAL', toolInvocationId: '4244635648000000001', threadId: OTHER_THREAD_ID,
        sessionId: OTHER_SESSION_ID, rootThreadId: OTHER_THREAD_ID,
        spaceId: OTHER_SPACE_ID,
        toolCallId: 'call-1', toolName: 'shell', argumentsJson: '{"command":"pwd"}', queuedSameFileCount: 0, createdAt: 1767225600000,
      }] : []
      return json({ items, nextCursor: null, freshnessAt: null })
    }

    if (path === `/api/chat-spaces/${SPACE_ID}/environments/${ENVIRONMENT_ID}/directories` && method === 'POST') {
      const dir = request.postDataJSON().path ?? '/work'
      return json({ path: dir, parent: '/', roots:['/'], directories: dir === '/work' ? ['project'] : [], hasMore:false })
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/sessions` && method === 'POST') {
      const body = request.postDataJSON() as Record<string, unknown>
      expect(body).toEqual({ title: 'Created from space', environmentId: ENVIRONMENT_ID, agentId: AGENT_ID, workspaceMode: 'EXISTING', cwd: '/work/project' })
      created = { threadId: NEW_THREAD_ID, sessionId: NEW_SESSION_ID }
      snapshots.set(NEW_THREAD_ID, { sessionId: NEW_SESSION_ID })
      const item = { ...tree.sessions[0]!, id: NEW_SESSION_ID, position: 1, title: String(body.title), workspaceMode: 'EXISTING', threads: [{ id: NEW_THREAD_ID, title: 'Main', cwd: '/work/project' }] }
      directory = { ...directory, sessions: [...directory.sessions, item] }
      directorySubscription?.send({ type: 'event', resource: { kind: 'chat-space-tree', id: SPACE_ID },
        subscriptionId: directorySubscription.subscriptionId, name: 'delta',
        data: { groups: [], sessions: [item], removedGroupIds: [], removedSessionIds: [] } })
      return json({ ...created })
    }

    const abandonMatch = path.match(/^\/api\/harness\/threads\/([0-9a-f-]+)\/executions\/([0-9a-f-]+)\/abandon$/)
    if (method === 'POST' && abandonMatch) {
      const body = request.postDataJSON() as Record<string, unknown>
      abandonRequests.push({ threadId: abandonMatch[1]!, executionId: abandonMatch[2]!, body })
      abandoned = true
      return json(mockThreadSnapshot(abandonMatch[1]!, SESSION_ID, undefined, localTurn, actorId, abandoned))
    }

    const yoloMatch = path.match(/^\/api\/harness\/threads\/([0-9a-f-]+)\/yolo$/)
    if (method === 'PUT' && yoloMatch) {
      const body = request.postDataJSON() as Record<string, unknown>
      expect(body.controlId).toBeNull()
      yoloWrites.push(body)
      yoloEnabled = body.yoloEnabled === true
      return json(snapshotFor(yoloMatch[1]!, snapshots.get(yoloMatch[1]!)!.sessionId).thread)
    }

    const threadMatch = path.match(/^\/api\/harness\/threads\/([0-9a-f-]+)(?:\/(tree|turns|compaction-availability|local-subagents))?$/)
    if (threadMatch) {
      const threadId = threadMatch[1]!
      const endpoint = threadMatch[2]
      const current = snapshots.get(threadId)
      if (!current || (threadId === OTHER_THREAD_ID && otherSpaceDenied)) {
        return route.fulfill({ status: 404, contentType: 'application/problem+json', json: { status: 404 } })
      }
      if (method === 'GET' && endpoint === undefined) return json(snapshotFor(threadId, current.sessionId, current.text))
      if (method === 'GET' && endpoint === 'local-subagents') return json([])
      if (method === 'GET' && endpoint === 'compaction-availability') return json({ available: false, disabledReason: 'NOT_AVAILABLE' })
      if (method === 'POST' && endpoint === 'turns') {
        const body = request.postDataJSON() as Record<string, unknown>
        sentRequests.push({ threadId, body })
        const contents = body.contents as Array<{ type: string; text?: string }>
        const text = contents.map(content => content.text ?? '').join('')
        const modelOverride = body.modelOverride as {
          type?: string; modelId?: string; variant?: string | null; model?: string | null; effort?: string | null
        } | undefined
        if (threadId === THREAD_ID && modelOverride?.type === 'LOCAL') {
          headBranchSettings = {
            agentId: String(body.agentId ?? AGENT_ID),
            agentName: 'local owner',
            driver: 'local',
            execution: {
              driver: 'local',
              settings: {
                ...(modelOverride.model ? { model: modelOverride.model } : {}),
                ...(modelOverride.effort ? { effort: modelOverride.effort } : {}),
              },
              modelName: modelOverride.model ?? null,
            },
            modelName: modelOverride.model ?? null,
            variant: modelOverride.effort ?? null,
          }
        } else if (threadId === THREAD_ID && modelOverride?.type === 'BUILTIN' && modelOverride.modelId) {
          const modelName = modelOverride.modelId === TEST_GROUP_MODEL_ID ? 'Test group' : 'Test model'
          headBranchSettings = {
            agentId: String(body.agentId ?? AGENT_ID),
            agentName: 'assistant',
            driver: 'builtin',
            execution: {
              driver: 'builtin',
              settings: { modelId: modelOverride.modelId, variant: modelOverride.variant ?? null },
              modelName,
            },
            modelName,
            variant: modelOverride.variant ?? null,
          }
        }
        snapshots.set(threadId, { ...current, text })
        const updated = { type: 'event', resource: { kind: 'thread', id: threadId }, name: 'snapshot',
          data: snapshotFor(threadId, current.sessionId, text) }
        expect(decodeServerMessage(JSON.stringify(updated))).toMatchObject({ type: 'event' })
        push?.(updated)
        return json({ sessionId: current.sessionId, threadId, commandSequence: '1', controlId: '4177526784000000001' })
      }
    }

    unhandledApiRequests.push(`${method} ${path}`)
    return route.fulfill({ status: 404, contentType: 'application/problem+json', json: { status: 404, detail: `Unhandled browser-test API request: ${method} ${path}` } })
  })
  return { sentRequests, abandonRequests, unhandledApiRequests, threadSubscriptions, treeSubscriptions, treeGets, spaceReads, tempArchiveRequests, uploadIntents, yoloWrites, localModelsRequests,
    disconnectThreadEvents: async () => {
      threadSubscriptions.delete(THREAD_ID)
      await disconnectEvents!()
    },
    setLocalModelsKind: (kind: 'OK' | 'UNAUTHENTICATED' | 'UNSUPPORTED') => { localModelsKind = kind },
    refreshThread: () => {
      const current = snapshots.get(THREAD_ID)!
      push?.({ type: 'event', resource: { kind: 'thread', id: THREAD_ID }, name: 'snapshot',
        data: snapshotFor(THREAD_ID, current.sessionId, current.text) })
    },
    denyOtherSpace: () => { otherSpaceDenied = true },
    renameOtherAgent: () => {
      otherAgentName = 'B shared Agent refreshed'
      push?.({ type: 'event', resource: { kind: 'chat-space', id: OTHER_SPACE_ID }, name: 'changed', data: {} })
    },
    getCreated: () => created,
    getEnvironmentUpdater: () => updateEnvironment,
    deleteReview: () => {
      snapshots.delete(REVIEW_THREAD_ID)
      directory = { ...tree, sessions: tree.sessions.map(item => ({
        ...item, threads: item.threads.filter(thread => thread.id !== REVIEW_THREAD_ID),
      })) }
    },
  }
}

test('Status opens a cross-space execution root with destination placement and live assets', async ({ page, context }, testInfo) => {
  const mock = await mockChatSpace(context, { crossSpace: true })
  await page.setViewportSize({ width: 1440, height: 960 })
  await page.goto(`/spaces/${SPACE_ID}`)
  await page.getByRole('tab', { name: 'Status' }).click()

  const status = page.getByRole('tabpanel', { name: 'Status' })
  const root = status.getByRole('button', { name: /B running root/ })
  await expect(status.getByRole('button', { name: 'Space B directory title', exact: true })).toBeVisible()
  await expect(root).toContainText('Space B directory title')
  await capture(page, testInfo, 'r4-space-navigation-status.png')
  await root.click()
  const pane = page.locator('.chat-space-thread-view')
  await expect(page.locator('[data-pane-header][aria-label="B main"]')).toBeVisible()
  await expect(page).toHaveURL(new RegExp(`/spaces/${OTHER_SPACE_ID}$`))
  await expect(pane).toBeVisible()
  await expect(pane.locator('.thread-status-footer')).toContainText('Space B environment · unavailable')
  expect(mock.spaceReads).toContain(`/api/chat-spaces/${OTHER_SPACE_ID}/agents`)
  expect(mock.spaceReads).toContain(`/api/chat-spaces/${OTHER_SPACE_ID}/environments`)
  await page.getByRole('tab', { name: 'Environments' }).click()
  const spaceEnvironment = page.getByRole('tabpanel', { name: 'Environments' }).getByRole('listitem').filter({ hasText: 'Space B environment' })
  await expect(spaceEnvironment).toContainText('Offline')
  await page.screenshot({ path: testInfo.outputPath('r4-space-navigation-environments.png'), fullPage: true, animations: 'disabled' })
  await page.getByRole('tab', { name: 'Directory' }).click()

  await expect(pane.getByRole('button', { name: 'Save to session', exact: true })).toBeVisible()
  await pane.getByRole('button', { name: 'Save to session', exact: true }).click()
  await expect(pane.getByRole('status').filter({ hasText: 'Saved to session' })).toBeVisible()
  expect(mock.tempArchiveRequests).toEqual([`/api/chat-spaces/${OTHER_SPACE_ID}/sessions/${OTHER_SESSION_ID}/temp-attachments/${TEMP_RECEIPT_ID}/archive`])

  // The host is offline, but the real composer must still target the destination placement when requesting its file grant.
  await pane.locator('input[type="file"]').setInputFiles({ name: 'target.txt', mimeType: 'text/plain', buffer: Buffer.from('test') })
  await expect.poll(() => mock.uploadIntents).toMatchObject([{
    mode: 'upload', chatSpaceId: OTHER_SPACE_ID, sessionId: OTHER_SESSION_ID, threadId: OTHER_THREAD_ID, environmentId: OTHER_ENVIRONMENT_ID, cwd: '/work/space-b',
  }])

  const editor = pane.getByRole('textbox', { name: 'Send a message to AI' })
  await editor.fill('/agent')
  await editor.press('Enter')
  await expect(page.getByRole('option', { name: 'B shared Agent', exact: true })).toBeVisible()
  // Keep the picker open so only the space event can refresh the choices.
  mock.renameOtherAgent()
  await expect(page.getByRole('option', { name: 'B shared Agent refreshed', exact: true })).toBeVisible()
  await expect(page.getByRole('option', { name: 'B shared Agent', exact: true })).toHaveCount(0)
  expect(mock.unhandledApiRequests).toEqual([])
})

test('Status opens a local root in place and a pending source in a fresh destination pane', async ({ page, context }) => {
  const mock = await mockChatSpace(context, { crossSpace: true })
  await page.goto(`/spaces/${SPACE_ID}`)
  await page.getByRole('tab', { name: 'Status' }).click()
  await page.getByRole('button', { name: /A root/ }).click()
  await expect(page).toHaveURL(new RegExp(`/spaces/${SPACE_ID}$`))
  await expect(page.locator('[data-pane-header][aria-label="Main"]')).toBeVisible()
  // B has not been visited; restoring a saved pane cannot mask a broken pending deep link.
  await page.getByRole('button', { name: 'Space B directory title', exact: true }).click()
  await expect(page).toHaveURL(new RegExp(`/spaces/${OTHER_SPACE_ID}$`))
  await expect(page.locator('[data-pane-header][aria-label="B main"]')).toBeVisible()
  expect(mock.unhandledApiRequests).toEqual([])
})

test('Status navigation cannot consume a stale cross-space target after access is revoked', async ({ page, context }) => {
  const mock = await mockChatSpace(context, { crossSpace: true })
  await page.goto(`/spaces/${SPACE_ID}`)
  await page.getByRole('tab', { name: 'Status' }).click()
  const staleRow = page.getByRole('button', { name: /B running root/ })
  await expect(staleRow).toBeVisible()
  mock.denyOtherSpace()
  await staleRow.click()
  await expect(page.getByRole('dialog', { name: 'You no longer have access to this space.' })).toBeVisible()
  await expect(page).toHaveURL(new RegExp(`/spaces/${SPACE_ID}$`))
  await expect(page.locator('.chat-space-thread-view')).toHaveCount(0)
  expect(mock.threadSubscriptions).not.toContain(OTHER_THREAD_ID)
  expect(mock.unhandledApiRequests).toEqual([])
})

// A session row expands the directory; a Thread row opens the corresponding Thread.
async function openInitialThread(page: Page) {
  await page.getByRole('treeitem', { name: 'Project session', exact: true }).click()
  await page.getByRole('treeitem', { name: 'Main', exact: true }).click()
}

async function capture(page: Page, testInfo: TestInfo, file: string) {
  await page.screenshot({ path: testInfo.outputPath(file), fullPage: true, animations: 'disabled' })
}

test('production ChatSpace opens and sends to a directory thread, then creates and opens a session', async ({ page, context }, testInfo) => {
  await page.setViewportSize({ width: 1440, height: 900 })
  const mock = await mockChatSpace(context)
  await page.goto(`/spaces/${SPACE_ID}`)

  await openInitialThread(page)
    const threadPane = page.locator('.chat-space-thread-view')
    await expect(threadPane).toBeVisible()
    await expect.poll(() => mock.threadSubscriptions.has(THREAD_ID)).toBe(true)
    await expect(threadPane.getByText('Conversation started · Agent: assistant · Model: Agent default', { exact: true })).toBeVisible()
    const editor = threadPane.getByRole('textbox')
    await editor.fill(MESSAGE)
    await threadPane.getByRole('button', { name: 'Send message' }).click()
    await expect(page.getByText(MESSAGE, { exact: true })).toBeVisible()
    await expect.poll(() => mock.sentRequests.length).toBe(1)
    expect(mock.sentRequests[0]).toMatchObject({ threadId: THREAD_ID, body: { contents: [{ type: 'TEXT', text: MESSAGE }] } })

    await page.getByRole('button', { name: 'New item', exact: true }).click()
    await page.getByRole('menuitem', { name: 'New session', exact: true }).click()
    const dialog = page.getByRole('dialog', { name: 'New session' })
    await expect(dialog).toBeVisible()
    expect(await dialog.locator('.field-required').first().evaluate(marker => getComputedStyle(marker, '::before').content)).toBe('"*"')
    await dialog.getByRole('textbox', { name: 'Title' }).fill('Created from space')
    await dialog.getByRole('button', { name: 'Directory type' }).click()
    await page.getByRole('option', { name: 'Use existing directory' }).click()
    await dialog.getByLabel('Working directory').click()
    await dialog.getByRole('combobox', { name: 'Working directory' }).fill('proj')
    await dialog.getByRole('option', { name: 'project', exact: true }).click()
    await expect(dialog.getByRole('combobox')).toHaveValue('/work/project/')
    await expect(dialog.getByRole('option', { name: '/work/project', exact: true })).toBeVisible()
    await expect(page.getByRole('dialog')).toHaveCount(1)
    await dialog.getByRole('button', { name: 'Create session', exact: true }).click()
    await expect.poll(() => mock.getCreated()).toEqual({ threadId: NEW_THREAD_ID, sessionId: NEW_SESSION_ID })
    await page.getByRole('dialog', { name: 'Open in pane' }).getByRole('button', { name: 'A: Main' }).click()
    await expect.poll(() => mock.threadSubscriptions.has(NEW_THREAD_ID)).toBe(true)
    await expect.poll(() => mock.sentRequests.length).toBe(1)
    await threadPane.getByRole('textbox').fill(CREATED_MESSAGE)
    await threadPane.getByRole('button', { name: 'Send message' }).click()
    await expect(page.getByText(CREATED_MESSAGE, { exact: true })).toBeVisible()
    await expect(page.getByRole('treeitem', { name: 'Created from space', exact: true })).toBeVisible()
    await expect(page.locator('.chat-space-thread-view').filter({ visible: true }).first().getByRole('textbox')).toBeVisible()
    await expect(page.getByRole('dialog', { name: 'New session' })).toHaveCount(0)
    await capture(page, testInfo, 'chat-space-thread-route-desktop.png')

    await page.setViewportSize({ width: 390, height: 844 })
    await expect(threadPane).toBeVisible()
    await capture(page, testInfo, 'chat-space-thread-route-narrow.png')
    expect(mock.treeSubscriptions).toEqual([THREAD_ID, NEW_THREAD_ID])
    expect(mock.treeGets).toEqual([])
})

test('production composer and permission footer fit desktop and mobile layouts', async ({ page, context }, testInfo) => {
  await page.setViewportSize({ width: 1440, height: 900 })
  const mock = await mockChatSpace(context)
  await page.goto(`/spaces/${SPACE_ID}`)
  await openInitialThread(page)

  const pane = page.locator('.chat-space-thread-view')
  const composer = pane.locator('.thread-composer')
  const controls = composer.locator('.thread-dock-controls')
  const buttons = controls.getByRole('button')
  await expect(composer).toBeVisible()
  await expect(buttons).toHaveCount(4)
  const attachment = buttons.nth(0)
  const agent = buttons.nth(1)
  const model = buttons.nth(2)
  const send = buttons.nth(3)
  await expect(attachment).toHaveAccessibleName('Open commands')
  expect(await attachment.locator('svg').count()).toBeGreaterThan(0)
  await expect(agent).toContainText('assistant')
  expect(await agent.locator('svg').count()).toBeGreaterThan(0)
  await expect(model).toHaveAccessibleName(/^Model and (?:Variant|Effort):/)
  await expect(model).toContainText('Test model')
  await expect(model).toContainText('default')
  await expect(send).toHaveAccessibleName('Send message')
  const controlLefts = await Promise.all([attachment, agent, model, send].map(async (button) => {
    const box = await button.boundingBox()
    expect(box).not.toBeNull()
    return box!.x
  }))
  expect(controlLefts[0]).toBeLessThan(controlLefts[1]!)
  expect(controlLefts[1]).toBeLessThan(controlLefts[2]!)
  expect(controlLefts[2]).toBeLessThan(controlLefts[3]!)

  const footer = pane.locator('.thread-status-footer')
  await expect(footer).toBeVisible()
  await expect(footer).toBeInViewport()
  const permission = footer.getByRole('button', { name: 'Permission mode' })
  await expect(permission).toContainText('Default')
  await expect(permission).toBeEnabled()
  await permission.click()
  const permissionList = footer.getByRole('listbox', { name: 'Permission options' })
  await expect(permissionList).toBeInViewport()
  await page.screenshot({ path: testInfo.outputPath('composer-footer-permission-desktop-1440x900.png'), animations: 'disabled' })
  await page.keyboard.press('Escape')

  await page.setViewportSize({ width: 390, height: 844 })
  await expect(composer).toBeVisible()
  await expect(footer).toBeVisible()
  await expect(footer).toBeInViewport()
  await expect(send).toBeInViewport()
  const mobileBoxes = await Promise.all([attachment, agent, model, send].map(async (button) => {
    const box = await button.boundingBox()
    expect(box).not.toBeNull()
    return box!
  }))
  expect(mobileBoxes[0]!.x + mobileBoxes[0]!.width).toBeLessThan(mobileBoxes[1]!.x)
  expect(mobileBoxes[1]!.x + mobileBoxes[1]!.width).toBeLessThan(mobileBoxes[2]!.x)
  expect(mobileBoxes[2]!.x + mobileBoxes[2]!.width).toBeLessThan(mobileBoxes[3]!.x)
  expect(mobileBoxes[3]!.x + mobileBoxes[3]!.width).toBeLessThanOrEqual(390)
  await page.screenshot({ path: testInfo.outputPath('composer-footer-mobile-390x844.png'), animations: 'disabled' })

  await expect.poll(() => mock.threadSubscriptions.has(THREAD_ID)).toBe(true)
  await permission.click()
  await expect(permissionList.getByRole('option', { name: 'Default' })).toBeInViewport()
  const yolo = permissionList.getByRole('option', { name: 'YOLO' })
  await expect(yolo).toBeInViewport()
  await yolo.hover()
  await page.screenshot({ path: testInfo.outputPath('composer-footer-permission-mobile-390x844.png'), animations: 'disabled' })
  await yolo.click()
  await expect.poll(() => mock.yoloWrites).toEqual([{ controlId: null, yoloEnabled: true }])
  await expect(permission).toContainText('YOLO')
})

test('production Thread sends builtin and Local model-effort overrides only on the next turn', async ({ page, context }, testInfo) => {
  await page.setViewportSize({ width: 1440, height: 900 })
  const mock = await mockChatSpace(context, { overrideAgents: true })
  const writes: string[] = []
  page.on('request', request => {
    const path = new URL(request.url()).pathname
    if (path.startsWith('/api/') && request.method() !== 'GET') writes.push(path)
  })
  await page.goto(`/spaces/${SPACE_ID}`)
  await openInitialThread(page)
  const pane = page.locator('.chat-space-thread-view')
  const editor = pane.getByRole('textbox', { name: 'Send a message to AI' })
  const model = pane.getByRole('button', { name: /^Model and (?:Variant|Effort):/ })
  async function selectAgent(name: RegExp) {
    await pane.locator('.thread-composer-agent-control').click()
    await page.getByRole('option', { name }).click()
  }
  async function send(text: string, agentId: string, modelOverride?: Record<string, string>) {
    const index = mock.sentRequests.length
    await editor.fill(text)
    await pane.getByRole('button', { name: 'Send message' }).click()
    await expect.poll(() => mock.sentRequests[index]).toEqual({ threadId: THREAD_ID, body: {
      expectedHeadEntryId: index === 0 ? ROOT_ENTRY_ID : completedHead(index),
      agentId, contents: [{ type: 'TEXT', text }], ...(modelOverride ? { modelOverride } : {}),
    } })
    await expect(pane.getByText(text, { exact: true })).toBeVisible()
  }

  await model.click()
  await pane.getByRole('option', { name: 'Test model' }).click()
  await pane.getByRole('option', { name: 'fast' }).click()
  expect(writes).toEqual([])
  await send('Builtin variant', AGENT_ID, { type: 'BUILTIN', modelId: TEST_MODEL_ID, variant: 'fast' })
  await model.click()
  await pane.getByRole('option', { name: 'Test group' }).click()
  await send('Builtin group', AGENT_ID, { type: 'BUILTIN', modelId: TEST_GROUP_MODEL_ID })
  await send('Builtin group persists', AGENT_ID, { type: 'BUILTIN', modelId: TEST_GROUP_MODEL_ID })
  await model.click()
  await pane.getByRole('option', { name: 'Agent default', exact: true }).click()
  await send('Builtin follows the Agent again', AGENT_ID)

  await selectAgent(/^local owner/)
  await expect(model).toHaveText('sonnet (high)')
  await expect(model).toBeEnabled()
  // Whether the runtime can ask is unknown until its first run, which needs the switch.
  await expect(pane.getByRole('button', { name: 'Permission mode' })).toBeVisible()
  await model.click()
  await expect(pane.getByText('Anthropic', { exact: true })).toBeVisible()
  await expect(pane.getByText('OpenAI', { exact: true })).toBeVisible()
  await expect(pane.getByText('Unavailable in this runtime', { exact: true })).toBeVisible()
  await expect(pane.getByRole('option', { name: /GPT-5/ })).toBeDisabled()
  const ungroupedModel = pane.getByRole('option', { name: 'Runtime default', exact: true })
  await expect(ungroupedModel).toBeVisible()
  await page.screenshot({ path: testInfo.outputPath('local-model-provider-groups-desktop-1440x900.png'), animations: 'disabled' })
  await pane.getByRole('option', { name: /Sonnet/ }).click()
  await expect(pane.getByRole('listbox')).toBeVisible()
  await expect(pane.getByRole('option', { name: /medium/i })).toBeVisible()
  await page.screenshot({ path: testInfo.outputPath('local-model-effort-submenu-desktop-1440x900.png'), animations: 'disabled' })
  await pane.getByRole('option', { name: /low/i }).click()
  await expect(model).toContainText('sonnet')
  await expect.poll(() => mock.localModelsRequests.length).toBeGreaterThan(0)
  await send('Local override', LOCAL_AGENT_ID, { type: 'LOCAL', model: 'sonnet', effort: 'low' })
  await expect(model).toContainText('(low)')
  await expect.poll(() => mock.threadSubscriptions.has(THREAD_ID)).toBe(true)
  await mock.disconnectThreadEvents()
  await expect.poll(() => mock.threadSubscriptions.has(THREAD_ID)).toBe(true)
  await expect(model).toContainText('(low)')
  await page.reload()
  await expect(model).toContainText('(low)')

  await page.setViewportSize({ width: 390, height: 844 })
  await expect(model).toHaveAccessibleName(/^Model and Effort:/)
  await model.click()
  await expect(pane.getByText('Unavailable in this runtime', { exact: true })).toBeVisible()
  const groups = await pane.locator('.thread-composer-menu.model').boundingBox()
  expect(groups!.x).toBeGreaterThanOrEqual(0)
  expect(groups!.x + groups!.width).toBeLessThanOrEqual(390)
  await page.screenshot({ path: testInfo.outputPath('local-model-provider-groups-mobile-390x844.png'), animations: 'disabled' })
  await pane.getByRole('option', { name: /Sonnet/ }).click()
  await expect(pane.getByRole('option', { name: /high/i })).toBeVisible()
  await page.screenshot({ path: testInfo.outputPath('local-model-effort-submenu-mobile-390x844.png'), animations: 'disabled' })
  await page.keyboard.press('Escape')
  await page.setViewportSize({ width: 1440, height: 900 })

  mock.setLocalModelsKind('UNAUTHENTICATED')
  await page.reload()
  await expect(model).toContainText('(low)')
  await selectAgent(/^local owner/)
  await model.click()
  await expect(pane.getByText('Sign in to Claude Code to browse models.', { exact: true })).toBeVisible()
  await page.screenshot({ path: testInfo.outputPath('local-model-unauthenticated-desktop-1440x900.png'), animations: 'disabled' })
  await page.setViewportSize({ width: 390, height: 844 })
  await page.screenshot({ path: testInfo.outputPath('local-model-unauthenticated-mobile-390x844.png'), animations: 'disabled' })
  await page.keyboard.press('Escape')
  mock.setLocalModelsKind('OK')
  await page.reload()
  await selectAgent(/^local owner/)
  await page.setViewportSize({ width: 1440, height: 900 })
  await model.click()
  await pane.getByRole('option', { name: /Sonnet/ }).click()
  await pane.getByRole('option', { name: /high/i }).click()
  await expect(model).toContainText('(high)')
  await expect.poll(() => mock.unhandledApiRequests).toEqual([])

  await selectAgent(/^shared/)
  await expect(model).toHaveText('Agent default')
  await expect(model).toBeDisabled()
  expect(writes).toEqual(Array(5).fill(`/api/harness/threads/${THREAD_ID}/turns`))
  await send('Shared defaults only', SHARED_AGENT_ID)
  await selectAgent(/^local owner/)
  await page.setViewportSize({ width: 390, height: 844 })
  await expect(model).toBeVisible()
  await expect(model).toBeEnabled()
  await expect(pane.getByRole('dialog', { name: 'Local model and effort' })).toHaveCount(0)
  await capture(page, testInfo, 'thread-local-controls-narrow.png')
})

function sharedLocalThread(snapshot: HarnessThreadSnapshotDTO, compact?: boolean): HarnessThreadSnapshotDTO {
  const review = snapshot.thread.threadId === REVIEW_THREAD_ID
  return {
    ...snapshot,
    thread: {
      ...snapshot.thread,
      parentThreadId: review ? THREAD_ID : null,
      rootThreadId: THREAD_ID,
      // An existing Local turn is required for frozen native capability evidence.
      headEntryId: LOCAL_TURN_END_ENTRY_ID,
      branchSettings: LOCAL_BRANCH_SETTINGS,
    },
    entries: mockThreadSnapshot(snapshot.thread.threadId, snapshot.thread.sessionId, undefined, true).entries,
    localRuntimeCapabilities: compact === undefined ? undefined
      : { runtime: 'claude', steer: false, answer: false, approvals: false, compact, nativeAgent: false },
  }
}

test('production Local Agent shows runtime catalog status inline', async ({ page, context }, testInfo) => {
  const mock = await mockChatSpace(context, { overrideAgents: true })
  mock.setLocalModelsKind('UNSUPPORTED')
  await page.setViewportSize({ width: 1440, height: 900 })
  await page.goto(`/spaces/${SPACE_ID}`)
  await openInitialThread(page)
  const pane = page.locator('.chat-space-thread-view')
  await expect(pane.locator('.thread-composer-agent-control')).toBeEnabled()
  await pane.locator('.thread-composer-agent-control').click()
  await page.getByRole('option', { name: /^local owner/ }).click()
  const model = pane.getByRole('button', { name: /^Model and Effort:/ })
  await model.click()
  await expect(pane.getByText('This runtime does not expose a model catalog.', { exact: true })).toBeVisible()
  await expect.poll(() => mock.localModelsRequests.length).toBeGreaterThan(0)
  await page.screenshot({ path: testInfo.outputPath('local-model-unsupported-desktop-1440x900.png'), animations: 'disabled' })
  expect(mock.sentRequests).toEqual([])
  expect(mock.unhandledApiRequests).toEqual([])
})

test('production Thread compacts an idle shared Local root by head, not as a message', async ({ page, context }, testInfo) => {
  const mock = await mockChatSpace(context, { sharedLocalSnapshot: snapshot => sharedLocalThread(snapshot, true) })
  const endpoint = `/api/harness/threads/${THREAD_ID}`
  let availabilityChecks = 0
  const compactions: unknown[] = []
  await page.route(`**${endpoint}/compaction-availability`, async route => {
    expect(route.request().method()).toBe('GET')
    availabilityChecks++
    await route.fulfill({ json: { available: true, disabledReason: null } })
  })
  await page.route(`**${endpoint}/compact`, async route => {
    expect(route.request().method()).toBe('POST')
    compactions.push(route.request().postDataJSON())
    await route.fulfill({ json: {
      thread: sharedLocalThread(mockThreadSnapshot(THREAD_ID, SESSION_ID), true).thread,
      controlId: LOCAL_CONTROL_ID, compactionStartEntryId: LOCAL_TURN_END_ENTRY_ID, childThreadId: null,
    } })
  })
  await page.setViewportSize({ width: 1440, height: 960 })
  await page.goto(`/spaces/${SPACE_ID}`)
  await openInitialThread(page)
  const pane = page.locator('.chat-space-thread-view')
  await expect(pane.locator('.thread-dock-controls').getByRole('button', { name: 'assistant', exact: true })).toBeVisible()
  await expect(pane.getByText('Conversation started · Agent: assistant · Model: Agent default', { exact: true })).toBeVisible()
  await pane.getByRole('textbox', { name: 'Send a message to AI' }).fill('/compact')
  const compact = pane.getByRole('option', { name: /^compact\b/i })
  await expect(compact).toBeEnabled()
  expect(availabilityChecks).toBeGreaterThan(0)
  await capture(page, testInfo, 'thread-local-compact-idle.png')
  await compact.click()
  await expect.poll(() => compactions).toEqual([{ expectedHeadEntryId: LOCAL_TURN_END_ENTRY_ID }])
  expect(mock.sentRequests).toEqual([])
})

for (const reason of ['missing capability', 'false capability', 'access revoked', 'nothing to compact', 'busy', 'child'] as const) {
  test(`production Thread cannot compact Local with ${reason}`, async ({ page, context }) => {
    const mock = await mockChatSpace(context, { sharedLocalSnapshot: snapshot => {
      const local = sharedLocalThread(snapshot, reason === 'missing capability' ? undefined : reason !== 'false capability')
      return reason === 'busy' ? {
        ...local, activeControlId: LOCAL_CONTROL_ID, thread: { ...local.thread, status: 'RUNNING' },
      } : local
    } })
    const disabledReason = reason === 'access revoked' ? 'EXECUTION_FORBIDDEN'
      : reason === 'nothing to compact' ? 'NOTHING_TO_COMPACT' : null
    const availabilityChecks: string[] = []
    await page.route('**/compaction-availability', async route => {
      availabilityChecks.push(new URL(route.request().url()).pathname)
      await route.fulfill({ json: { available: disabledReason == null, disabledReason } })
    })
    const compactions: string[] = []
    await page.route('**/compact', async route => {
      compactions.push(route.request().method())
      await route.fulfill({ status: 409 })
    })
    await page.goto(`/spaces/${SPACE_ID}`)
    if (reason === 'child') {
      await page.getByRole('treeitem', { name: 'Project session', exact: true }).click()
      await page.getByRole('treeitem', { name: 'Review', exact: true }).click()
      await expect(page.getByText(LOCAL_ASSISTANT_TEXT, { exact: true })).toBeVisible()
      await expect(page.getByRole('button', { name: 'Open commands' })).toHaveCount(0)
    } else {
      await openInitialThread(page)
      const pane = page.locator('.chat-space-thread-view')
      const editor = pane.getByRole('textbox', { name: 'Send a message to AI' })
      await editor.fill('/compact')
      const compact = pane.getByRole('option', { name: /^compact\b/i })
      if (disabledReason) {
        await expect(compact).toContainText(reason === 'access revoked' ? 'Manual compaction is currently unavailable' : 'nothing to compact')
        await expect(compact).toBeDisabled()
      } else {
        await expect(compact).toHaveCount(0)
      }
      await editor.press('Enter')
      await expect(pane.getByRole('button', { name: 'Send message' })).toBeDisabled()
    }
    if (disabledReason) expect(availabilityChecks).toContain(`/api/harness/threads/${THREAD_ID}/compaction-availability`)
    else expect(availabilityChecks).toEqual([])
    expect(compactions).toEqual([])
    expect(mock.sentRequests).toEqual([])
  })
}

// The placed shared environment can go offline while the same-name personal environment stays online.
test('production Thread footer follows the placed shared environment', async ({ page, context }) => {
  const mock = await mockChatSpace(context, { sharedEnvironment: true })
  await page.setViewportSize({ width: 1440, height: 960 })
  await page.goto(`/spaces/${SPACE_ID}`)
  await openInitialThread(page)
  const footer = page.locator('.chat-space-thread-view .thread-status-footer')
  await expect(footer.getByText(ENVIRONMENT_NAME, { exact: true })).toBeVisible()

  await expect.poll(() => mock.getEnvironmentUpdater()).toBeDefined()
  await page.setViewportSize({ width: 390, height: 844 })
  mock.getEnvironmentUpdater()!(false)
  await expect(footer.getByText(`${ENVIRONMENT_NAME} · unavailable`, { exact: true })).toBeVisible()
})

test('production shared Environment capability gates attachments and Local Agent at desktop and mobile sizes', async ({ page, context }, testInfo) => {
  await mockChatSpace(context, {
    sharedEnvironment: true,
    overrideAgents: true,
    environmentCapabilities: [{ name: 'file', enabled: false }, { name: 'local-agent', enabled: false }],
  })

  for (const viewport of [
    { width: 1440, height: 900, name: 'desktop-1440x900' },
    { width: 390, height: 844, name: 'mobile-390x844' },
  ]) {
    await page.setViewportSize({ width: viewport.width, height: viewport.height })
    if (viewport.width === 1440) {
      await page.goto(`/spaces/${SPACE_ID}`)
      await openInitialThread(page)
    }
    const pane = page.locator('.chat-space-thread-view')
    const editor = pane.getByRole('textbox', { name: 'Send a message to AI' })
    await expect(editor).toBeVisible()
    const send = pane.getByRole('button', { name: 'Send message' })
    if (viewport.width === 1440) {
      await pane.locator('.thread-composer-agent-control').click()
      await page.getByRole('option', { name: /^local owner/ }).click()
      await editor.fill('Shared Environment capability check')
    }
    await expect(send).toBeDisabled()
    await expect(pane.getByRole('status')).toContainText('Ask the Environment owner to upgrade its Daemon to use Local Agent.')
    await page.screenshot({ path: testInfo.outputPath(`shared-local-agent-unavailable-${viewport.name}.png`), animations: 'disabled' })

    await pane.getByRole('button', { name: 'Open commands' }).click()
    const upload = pane.getByRole('option', { name: /^upload\b/i })
    await expect(upload).toBeDisabled()
    await expect(upload).toContainText('Ask the Environment owner to upgrade its Daemon to upload attachments')
    await page.screenshot({ path: testInfo.outputPath(`shared-attachments-unavailable-${viewport.name}.png`), animations: 'disabled' })
    await page.keyboard.press('Escape')
  }
})

test('production ChatSpace renders Local history and actor-owned exit confirmation at desktop and narrow sizes', async ({ page, context }, testInfo) => {
  const mock = await mockChatSpace(context, { localTurn: true })
  const abandonButton = page.getByRole('button', { name: /Abandon waiting|放弃等待/ })

  for (const viewport of [
    { width: 1440, height: 1000, suffix: 'desktop' },
    { width: 390, height: 844, suffix: 'narrow' },
  ]) {
    await page.setViewportSize({ width: viewport.width, height: viewport.height })
    if (viewport.width === 1440) {
      await page.goto(`/spaces/${SPACE_ID}`)
      await openInitialThread(page)
    }

    const threadPane = page.locator('.chat-space-thread-view')
    await expect(threadPane).toBeVisible()
    await expect.poll(() => mock.threadSubscriptions.has(THREAD_ID)).toBe(true)
    await expect(page.getByText(LOCAL_USER_TEXT, { exact: true })).toBeVisible()
    await expect(page.getByText(LOCAL_ASSISTANT_TEXT, { exact: true })).toBeVisible()
    await expect(page.getByText('Conversation failed to load', { exact: true })).toHaveCount(0)
    const nativeTool = page.locator('.thread-turn-tool')
    await expect(nativeTool).toHaveCount(1)
    await expect(nativeTool).toContainText('npm test')
    await expect(nativeTool).toContainText('3 tests passed')
    await expect(page.locator('.thread-unconfirmed-executions[data-execution-control="STOPPED"]')).toBeVisible()
    await expect(page.getByText(/waiting.*exit confirmation|等待.*退出确认/i)).toBeVisible()
    await expect(abandonButton).toBeVisible()
    await expect(abandonButton).toBeEnabled()
    await capture(page, testInfo, `chat-space-local-turn-${viewport.suffix}.png`)

    await abandonButton.click()
    const confirmation = page.getByRole('alertdialog')
    await expect(confirmation).toBeVisible()
    await expect(confirmation).toContainText('Local Agent')
    await expect(confirmation).not.toContainText(LOCAL_EXECUTION_ID)
    await capture(page, testInfo, `chat-space-local-abandon-confirm-${viewport.suffix}.png`)
    if (viewport.width === 1440) {
      await confirmation.getByRole('button', { name: /Cancel|取消/ }).click()
      await expect(confirmation).toHaveCount(0)
    }
  }

  await page.getByRole('alertdialog').getByRole('button', { name: /Abandon waiting|放弃等待/ }).click()
  await expect.poll(() => mock.abandonRequests).toEqual([{
    threadId: THREAD_ID,
    executionId: LOCAL_EXECUTION_ID,
    body: { expectedVersion: '7' },
  }])
  await expect(abandonButton).toHaveCount(0)
  expect(mock.sentRequests).toEqual([])
  expect(mock.unhandledApiRequests).toEqual([])
})

test('restores both Thread panes and reopens the second Thread from its session', async ({ page, context }, testInfo) => {
  const viewport = { width: 1440, height: 960 }
  await page.setViewportSize(viewport)
  const mock = await mockChatSpace(context)
  const path = `/spaces/${SPACE_ID}`
  await page.goto(path)
  const paneHeader = (tab: Page, title: string) => tab.locator(`[data-pane-header][aria-label="${title}"]`)
  const main = paneHeader(page, 'Main')
  const review = paneHeader(page, 'Review')
  const reviewRow = page.getByRole('treeitem', { name: 'Review', exact: true })
  await openInitialThread(page)
  await main.getByRole('button', { name: 'Split right' }).click()
  await reviewRow.click()
  await expect(review).toBeVisible()
  await expect.poll(() => mock.threadSubscriptions.has(REVIEW_THREAD_ID)).toBe(true)

  await page.reload()
  await expect(main).toBeVisible()
  await expect(review).toBeVisible()
  await expect(page.locator('.chat-space-thread-view')).toHaveCount(2)
  await capture(page, testInfo, 'restored-thread-panes.png')

  // A new tab shares the account and deployment, not another tab's sessionStorage.
  const duplicate = await context.newPage()
  await duplicate.setViewportSize(viewport)
  await duplicate.goto(path)
  await expect(duplicate.getByRole('treeitem', { name: 'Project session', exact: true })).toBeVisible()
  await expect(paneHeader(duplicate, 'Main')).toHaveCount(0)
  await expect(paneHeader(duplicate, 'Review')).toHaveCount(0)
  await duplicate.getByRole('treeitem', { name: 'Main', exact: true }).click()
  await expect(paneHeader(duplicate, 'Main')).toBeVisible()
  await expect(paneHeader(duplicate, 'Review')).toHaveCount(0)
  await expect(review).toBeVisible()
  await duplicate.close()

  await review.getByRole('button', { name: 'Close pane' }).click()
  await expect(review).toHaveCount(0)
  await main.getByRole('button', { name: 'Split right' }).click()
  await reviewRow.click()
  await expect(review).toBeVisible()
  await expect(main).toBeVisible()

  // The persisted slot survives a branch deletion, but the server no longer serves its conversation.
  mock.deleteReview()
  await page.reload()
  await expect(main).toBeVisible()
  await expect(paneHeader(page, 'Resource unavailable')).toBeVisible()
  await expect(page.getByText('This thread no longer exists. Saved history is read-only.')).toBeVisible()
  await expect(reviewRow).toHaveCount(0)
})

test('production Thread renders queued temp attachments with download and save actions', async ({ page, context }) => {
  const mock = await mockChatSpace(context, {
    queuedCommands: [{
      threadId: THREAD_ID,
      sequence: '1',
      type: 'USER_MESSAGE',
      state: 'QUEUED',
      idempotencyKey: 'queued-temp-1',
      payload: {
        message: {
          role: 'USER',
          contents: [
            { type: 'text', text: 'look at this' },
            {
              type: 'temp_file',
              receiptId: TEMP_RECEIPT_ID,
              name: 'photo.png',
              relativePath: '.kk-studio/temp/e/7/photo.png',
            },
          ],
        },
      },
      cancelledAt: null,
      createdAt: 1,
    }],
  })
  await page.setViewportSize({ width: 1440, height: 900 })
  await page.goto(`/spaces/${SPACE_ID}`)
  await openInitialThread(page)

  const pane = page.locator('.chat-space-thread-view')
  const queuedItem = pane.locator('.thread-input-queue-item')
  await expect(queuedItem).toBeVisible()
  await expect(queuedItem).toContainText('look at this')

  const download = queuedItem.getByRole('button', { name: 'Download photo.png', exact: true })
  await expect(download).toBeVisible()
  await expect(download).toBeEnabled()
  await expect(download).toHaveText('photo.png')

  const save = queuedItem.getByRole('button', { name: 'Save to session', exact: true })
  await expect(save).toBeVisible()
  await expect(save).toBeEnabled()
  await expect(queuedItem).not.toContainText(/Resource unavailable|资源不可用/)

  await save.click()
  await expect(queuedItem.getByRole('status').filter({ hasText: 'Saved to session' })).toBeVisible()
  const downloaded = page.waitForEvent('download')
  await download.click()
  expect((await downloaded).suggestedFilename()).toBe('photo.png')
  expect(mock.tempArchiveRequests).toEqual([
    `/api/chat-spaces/${SPACE_ID}/sessions/${SESSION_ID}/temp-attachments/${TEMP_RECEIPT_ID}/archive`,
  ])
  expect(mock.unhandledApiRequests).toEqual([])
})

test('archived space shows Local history without input or exit abandonment', async ({ page, context }, testInfo) => {
  const mock = await mockChatSpace(context, { localTurn: true, archivedAt: 1 })
  await page.setViewportSize({ width: 1440, height: 900 })
  await page.goto(`/spaces/${SPACE_ID}`)
  await openInitialThread(page)
  const pane = page.locator('.chat-space-thread-view')
  await expect(pane.getByText(LOCAL_ASSISTANT_TEXT, { exact: true })).toBeVisible()
  await expect(pane.locator('.thread-unconfirmed-executions')).toBeVisible()
  await expect(pane.getByRole('button', { name: /Abandon waiting/ })).toHaveCount(0)
  await page.keyboard.press('Escape')
  await page.keyboard.press('Enter')
  await expect(pane.getByRole('textbox')).toHaveCount(0)
  await expect(pane.locator('input[type="file"]')).toHaveCount(0)
  expect(mock.sentRequests).toEqual([])
  expect(mock.unhandledApiRequests).toEqual([])
  await capture(page, testInfo, 'archived-thread.png')
})

test('production ChatSpace hides Local abandon action from a different Actor', async ({ page, context }) => {
  const OTHER_ACTOR_ID = '4060086272000000153'
  const mock = await mockChatSpace(context, { localTurn: true, actorId: OTHER_ACTOR_ID })
  await page.setViewportSize({ width: 1440, height: 1000 })
  await page.goto(`/spaces/${SPACE_ID}`)
  await openInitialThread(page)
  await expect.poll(() => mock.threadSubscriptions.has(THREAD_ID)).toBe(true)
  await expect(page.locator('.thread-unconfirmed-executions[data-execution-control="STOPPED"]')).toBeVisible()
  await expect(page.getByText(LOCAL_ASSISTANT_TEXT, { exact: true })).toBeVisible()
  await expect(page.getByRole('button', { name: /Abandon waiting|放弃等待/ })).toHaveCount(0)
})

// Optional directory for reviewing the rendered states; unset in regular runs.
const fixShotsDir = process.env.KK_THREAD_SHOTS_DIR

for (const locale of ['zh-CN', 'en-US'] as const) for (const width of [1440, 390]) {
  const shot = async (page: Page, name: string) => {
    if (fixShotsDir) await page.screenshot({ path: `${fixShotsDir}/${name}-${locale}-${width}.png`, animations: 'disabled' })
  }
  async function open(page: Page) {
    await page.addInitScript(value => localStorage.setItem('kk-studio.locale', value), locale)
    await page.setViewportSize({ width: 1440, height: 900 })
    await page.goto(`/spaces/${SPACE_ID}`)
    await openInitialThread(page)
    await page.setViewportSize({ width, height: 900 })
    return page.locator('.chat-space-thread-view')
  }

  test(`production Local Thread shows the context share of its native step ${locale} ${width}`, async ({ page, context }) => {
    await mockChatSpace(context, { sharedLocalSnapshot: snapshot => {
      const local = sharedLocalThread(snapshot)
      return {
        ...local,
        thread: { ...local.thread, contextWindow: null },
        entries: local.entries.map(entry => entry.entryId === LOCAL_ASSISTANT_ENTRY_ID ? { ...entry,
          payload: { ...(entry.payload as object), assistantMetadata: { nativeStep: { contextTokens: 6000, contextWindow: 50000 } } },
        } : entry),
      }
    } })
    const pane = await open(page)
    await expect(pane.locator('.thread-status-footer')).toContainText('12%')
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width)
    await shot(page, 'local-context')
  })

  test(`production Local model menu is operable from the keyboard ${locale} ${width}`, async ({ page, context }) => {
    await mockChatSpace(context, { overrideAgents: true })
    const pane = await open(page)
    await pane.locator('.thread-composer-agent-control').click()
    await page.getByRole('option', { name: /^local owner/ }).click()
    const model = pane.locator('.thread-composer-model-control')
    const list = pane.locator('.thread-composer-menu [role="listbox"]')
    await model.click()
    await expect(pane.getByRole('option', { name: /Sonnet/ })).toBeVisible()
    await expect(list).toBeFocused()
    await page.keyboard.press('ArrowDown')
    await expect(pane.getByRole('option', { name: /Sonnet/ })).toHaveAttribute('aria-selected', 'true')
    await shot(page, 'local-model-menu')
    await page.keyboard.press('Enter')
    await expect(pane.getByRole('option', { name: /^high/ })).toHaveAttribute('aria-selected', 'true')
    await expect(list).toBeFocused()
    await page.keyboard.press('ArrowUp')
    await page.keyboard.press('Enter')
    await expect(model).toHaveText('sonnet (medium)')
    await model.click()
    await expect(list).toBeFocused()
    await page.keyboard.press('Escape')
    await expect(list).toHaveCount(0)
  })
}
