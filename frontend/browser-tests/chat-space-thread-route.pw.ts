import { expect, test } from './fixture'
import type { BrowserContext, Page, TestInfo } from '@playwright/test'
import { routeApplicationEvents } from './application-events-mux'
import { decodeServerMessage } from '@/shared/app-events/protocol'
import type { HarnessThreadSnapshotDTO } from '@/shared/api/generated/contracts'

const SPACE_ID = 'f1000000-0000-4000-8000-000000000001'
const USER_ID = 'f2000000-0000-4000-8000-000000000001'
const GROUP_ID = 'f3000000-0000-4000-8000-000000000001'
const ITEM_ID = 'f3000000-0000-4000-8000-000000000002'
const SESSION_ID = 'f3000000-0000-4000-8000-000000000003'
const THREAD_ID = 'f4000000-0000-4000-8000-000000000001'
const REVIEW_THREAD_ID = 'f4000000-0000-4000-8000-000000000002'
const NEW_SESSION_ID = 'f5000000-0000-4000-8000-000000000001'
const NEW_THREAD_ID = 'f5000000-0000-4000-8000-000000000002'
const ENVIRONMENT_ID = 'f6000000-0000-4000-8000-000000000001'
const LOCAL_AGENT_ID = 'f7000000-0000-4000-8000-000000000002'
const SHARED_AGENT_ID = 'f7000000-0000-4000-8000-000000000003'
const PERSONAL_ENVIRONMENT_ID = 'f6000000-0000-4000-8000-000000000002'
const SHARING_OWNER_ID = 'f2000000-0000-4000-8000-000000000002'
const ENVIRONMENT_NAME = 'Test environment'
const AGENT_ID = 'f7000000-0000-4000-8000-000000000001'
const ROOT_ENTRY_ID = 'f8000000-0000-4000-8000-000000000001'
const MESSAGE_ENTRY_ID = 'f8000000-0000-4000-8000-000000000002'
const TURN_END_ENTRY_ID = 'f8000000-0000-4000-8000-000000000003'
const TREE_CURSOR = 'a'.repeat(64)
const MESSAGE = 'Route-level thread renderer check'
const CREATED_MESSAGE = 'Created session thread is active'
const LOCAL_EXECUTION_ID = 'fa000000-0000-4000-8000-000000000001'
const LOCAL_TURN_ID = 'fa000000-0000-4000-8000-000000000002'
const LOCAL_USER_ENTRY_ID = 'fa000000-0000-4000-8000-000000000003'
const LOCAL_ASSISTANT_ENTRY_ID = 'fa000000-0000-4000-8000-000000000004'
const LOCAL_TURN_END_ENTRY_ID = 'fa000000-0000-4000-8000-000000000005'
const LOCAL_ASSISTANT_TEXT = 'The workspace scan is complete.'
const LOCAL_USER_TEXT = 'Inspect the workspace and summarize the changes.'

const branchSettings = { agentName: 'assistant', execution: { driver: 'builtin', settings: { modelName: 'Test model' } } }
const tree = {
  treeVersion: '1',
  groups: [{ id: GROUP_ID, parentId: null, name: 'Projects', position: 0 }],
  items: [{ id: ITEM_ID, groupId: GROUP_ID, position: 0, kind: 'SESSION', harnessSessionId: SESSION_ID,
    canvasId: null, canvasTitle: null, sessionTitle: 'Project session', branches: [{ id: THREAD_ID, title: 'Main' }, { id: REVIEW_THREAD_ID, title: 'Review' }],
    environmentId: ENVIRONMENT_ID, cwd: '/work/project', createdByUserId: USER_ID }],
}

function mockThreadSnapshot(
  threadId: string,
  sessionId: string,
  sentMessage?: string,
  localTurn = false,
  actorId = USER_ID,
  abandoned = false,
): HarnessThreadSnapshotDTO {
  const threadVersion = localTurn ? (abandoned ? '8' : '7') : sentMessage ? '2' : '1'
  const messageEntries: HarnessThreadSnapshotDTO['entries'] = sentMessage ? [
    { entryId: MESSAGE_ENTRY_ID, sessionId, parentEntryId: ROOT_ENTRY_ID, entryType: 'MESSAGE',
      payload: { message: { role: 'USER', contents: [{ type: 'text', text: sentMessage }] } }, createdAt: 1, usageCost: null },
    { entryId: TURN_END_ENTRY_ID, sessionId, parentEntryId: MESSAGE_ENTRY_ID, entryType: 'TURN_END',
      payload: { reason: 'COMPLETED' }, createdAt: 2, usageCost: null },
  ] : []
  const localEntries: HarnessThreadSnapshotDTO['entries'] = localTurn ? [
    { entryId: LOCAL_USER_ENTRY_ID, sessionId, parentEntryId: ROOT_ENTRY_ID, entryType: 'MESSAGE',
      payload: { message: { role: 'USER', contents: [{ type: 'text', text: LOCAL_USER_TEXT }] } },
      localHistory: { sharedContextInjected: true, nativeToolCallCount: 0, nativeTools: [] }, createdAt: 1, usageCost: null },
    { entryId: LOCAL_ASSISTANT_ENTRY_ID, sessionId, parentEntryId: LOCAL_USER_ENTRY_ID, entryType: 'MESSAGE',
      payload: { message: { role: 'ASSISTANT', contents: [{ type: 'text', text: LOCAL_ASSISTANT_TEXT }] } },
      localHistory: { sharedContextInjected: false, nativeToolCallCount: 1, nativeTools: [
        { toolName: 'BASH', inputSummary: 'RECORDED', outputSummary: 'RECORDED', status: 'COMPLETED', exitCode: 0, fileChangeCount: 2 },
      ] }, createdAt: 2, usageCost: null },
    { entryId: LOCAL_TURN_END_ENTRY_ID, sessionId, parentEntryId: LOCAL_ASSISTANT_ENTRY_ID, entryType: 'TURN_END',
      payload: { reason: 'COMPLETED' }, createdAt: 3, usageCost: null },
  ] : []
  return {
    version: threadVersion,
    activeTurnId: null,
    currentActorId: null,
    thread: {
      threadId, name: 'assistant', sessionId,
      headEntryId: localTurn ? LOCAL_TURN_END_ENTRY_ID : sentMessage ? TURN_END_ENTRY_ID : ROOT_ENTRY_ID,
      parentThreadId: null, rootThreadId: threadId, yoloEnabled: false, nextCommandSequence: '1',
      version: threadVersion, status: localTurn && !abandoned ? 'EXIT_PENDING' : 'IDLE',
      executionControl: localTurn ? 'STOPPED' : 'RUNNABLE', branchSettings: localTurn
        ? { agentName: 'assistant', execution: { driver: 'local', settings: { runtime: 'claude' } } }
        : branchSettings,
      createdAt: 1, updatedAt: 1,
    },
    baseEntryId: null,
    entries: [{ entryId: ROOT_ENTRY_ID, sessionId, parentEntryId: null, entryType: 'ROOT',
      payload: { settings: { ...(localTurn
        ? { agentName: 'assistant', execution: { driver: 'local', settings: { runtime: 'claude' } } }
        : branchSettings), environmentName: null } }, createdAt: 0, usageCost: null },
    ...(localTurn ? localEntries : messageEntries)],
    queuedCommands: [], activeAssistantOutput: null, generationFailures: [], toolInvocations: [], stopReceipts: [],
    unconfirmedExecutions: localTurn && !abandoned ? [{ executionId: LOCAL_EXECUTION_ID, turnId: LOCAL_TURN_ID, actorId,
      expectedVersion: '7', kind: 'LOCAL_TURN', registeredAt: 1 }] : [],
  }
}

function mockThreadTreeNode(threadId: string) {
  return [{ threadId, headEntryId: ROOT_ENTRY_ID, version: '1', currentActorId: null, kind: 'USER',
    parentThreadId: null, name: 'assistant', agentName: 'assistant', execution: branchSettings.execution,
    status: 'IDLE', executionControl: 'RUNNABLE', turnCount: 0, toolCallCount: 0, outcome: null, updatedAt: 1 }]
}

async function mockChatSpace(
  context: BrowserContext,
  options: {
    localTurn?: boolean
    actorId?: string
    sharedEnvironment?: boolean
    overrideAgents?: boolean
    sharedLocalSnapshot?: (snapshot: HarnessThreadSnapshotDTO) => HarnessThreadSnapshotDTO
  } = {},
) {
  const { localTurn = false, actorId = USER_ID, sharedEnvironment = false, overrideAgents = false, sharedLocalSnapshot } = options
  const snapshotFor = (threadId: string, sessionId: string, text?: string) => {
    const snapshot = mockThreadSnapshot(threadId, sessionId, text, localTurn, actorId, abandoned)
    return sharedLocalSnapshot ? sharedLocalSnapshot(snapshot) : snapshot
  }
  // Serve the production entry on both URLs, as the deployed SPA fallback would.
  await context.route(/\/(?:spaces|workspaces)\/[^/?]+(?:\?|$)/, async route => {
    const entry = await route.fetch({ url: new URL('/browser-tests/chat-space-route.html', route.request().url()).toString() })
    await route.fulfill({ response: entry })
  })
  const snapshots = new Map<string, { sessionId: string; text?: string }>([
    [THREAD_ID, { sessionId: SESSION_ID }], [REVIEW_THREAD_ID, { sessionId: SESSION_ID }],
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
  let placementReady = true
  let updateEnvironment: ((ready: boolean) => void) | undefined
  let push: ((frame: unknown) => void) | undefined

  await routeApplicationEvents(context, (frame, send) => {
    push = send
    if (frame.type === 'subscribe' && frame.resource) {
      const resource = frame.resource as { kind?: string; id?: string }
      if (resource.kind === 'chat-space-tree') {
        send({ type: 'subscribed', resource, cursor: directory.treeVersion })
        send({ type: 'event', resource, name: 'snapshot', cursor: directory.treeVersion, data: directory })
      } else if (resource.kind === 'thread') {
        threadSubscriptions.add(resource.id!)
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
  })

  await context.route('**/api/**', async route => {
    const request = route.request()
    const path = new URL(request.url()).pathname
    const method = request.method()
    const json = (value: unknown) => route.fulfill({ json: value })
    if (method === 'GET' && path.endsWith('/tree')) treeGets.push(path)

    if (path === '/api/auth/me' && method === 'GET') return json({ id: USER_ID, username: 'tester', role: 'USER' })
    if (path === '/api/chat-spaces' && method === 'GET') return json([{ id: SPACE_ID, title: 'Research room', version: '1', treeVersion: '1', archivedAt: null }])
    if (path === `/api/chat-spaces/${SPACE_ID}/environments` && method === 'GET') {
      const placement = { id: ENVIRONMENT_ID, name: ENVIRONMENT_NAME, ownerId: sharedEnvironment ? SHARING_OWNER_ID : USER_ID,
        sharedInSpace: sharedEnvironment, status: placementReady ? 'READY' : 'OFFLINE', ready: placementReady, statusExpiresAt: null }
      return json(sharedEnvironment
        ? [{ id: PERSONAL_ENVIRONMENT_ID, name: ENVIRONMENT_NAME, ownerId: USER_ID, sharedInSpace: false,
          status: 'READY', ready: true, statusExpiresAt: null }, placement]
        : [placement])
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/agents` && method === 'GET') {
      return json([{ id: AGENT_ID, name: 'assistant', driver: localTurn || sharedLocalSnapshot ? 'local' : 'builtin', description: null,
        runtime: localTurn || sharedLocalSnapshot ? 'claude' : null }, ...(overrideAgents ? [
        { id: SHARED_AGENT_ID, name: 'shared', driver: 'local', runtime: 'claude' },
      ] : [])])
    }
    if (path === '/api/platform/environment-summaries' && method === 'GET') {
      return json([{ id: sharedEnvironment ? PERSONAL_ENVIRONMENT_ID : ENVIRONMENT_ID,
        name: ENVIRONMENT_NAME, status: 'READY', ready: true, capabilities: [] }])
    }
    if (path === '/api/platform/agent-summaries' && method === 'GET') return json([
      { name: 'assistant', driver: localTurn ? 'local' : 'builtin' },
    ])
    if (path === '/api/platform/model-summaries' && method === 'GET') {
      return json([{ name: 'Test model', type: 'MODEL', defaultVariant: 'default', variantIds: ['default', 'fast'] },
        { name: 'Test group', type: 'GROUP', variantIds: [] }])
    }
    if (path === '/api/platform/agents' && method === 'GET') {
      if (sharedLocalSnapshot) return json([])
      return json([{ id: AGENT_ID, name: 'assistant', driver: localTurn ? 'local' : 'builtin',
        runtime: localTurn ? 'claude' : null, tools: [], skills: [], subagentIds: [], launchArgs: [],
        archived: false, sharedSpaceCount: 0, version: '1', createdAt: 1, updatedAt: 1 }, ...(overrideAgents ? [
        { id: LOCAL_AGENT_ID, name: 'local owner', driver: 'local', runtime: 'claude', archived: false },
      ] : [])])
    }
    if (path === '/api/harness/interactions' && method === 'GET') return json({ items: [], nextCursor: null, total: 0, freshnessAt: null })

    if (path === `/api/chat-spaces/${SPACE_ID}/sessions` && method === 'POST') {
      const body = request.postDataJSON() as Record<string, unknown>
      expect(body).toMatchObject({ title: 'Created from space', environmentId: ENVIRONMENT_ID, agentId: AGENT_ID, cwd: '/work/project',
        contents: [{ type: 'TEXT', text: CREATED_MESSAGE }] })
      created = { threadId: NEW_THREAD_ID, sessionId: NEW_SESSION_ID }
      snapshots.set(NEW_THREAD_ID, { sessionId: NEW_SESSION_ID, text: CREATED_MESSAGE })
      const item = { ...tree.items[0]!, id: NEW_SESSION_ID, position: 1, harnessSessionId: NEW_SESSION_ID,
        sessionTitle: String(body.title), branches: [{ id: NEW_THREAD_ID, title: 'Main' }] }
      push?.({ type: 'event', resource: { kind: 'chat-space-tree', id: SPACE_ID }, name: 'delta', cursor: '2',
        data: { fromCursor: '1', groups: [], items: [item], removedGroupIds: [], removedItemIds: [] } })
      return json({ ...created, treeVersion: '2' })
    }

    const abandonMatch = path.match(/^\/api\/harness\/threads\/([0-9a-f-]+)\/executions\/([0-9a-f-]+)\/abandon$/)
    if (method === 'POST' && abandonMatch) {
      const body = request.postDataJSON() as Record<string, unknown>
      abandonRequests.push({ threadId: abandonMatch[1]!, executionId: abandonMatch[2]!, body })
      abandoned = true
      return json(mockThreadSnapshot(abandonMatch[1]!, SESSION_ID, undefined, localTurn, actorId, abandoned))
    }

    const threadMatch = path.match(/^\/api\/harness\/threads\/([0-9a-f-]+)(?:\/(tree|turns|compaction-availability))?$/)
    if (threadMatch) {
      const threadId = threadMatch[1]!
      const endpoint = threadMatch[2]
      const current = snapshots.get(threadId)
      if (!current) return route.fulfill({ status: 404, contentType: 'application/problem+json', json: { status: 404 } })
      if (method === 'GET' && endpoint === undefined) return json(snapshotFor(threadId, current.sessionId, current.text))
      if (method === 'GET' && endpoint === 'compaction-availability') return json({ available: false, disabledReason: 'NOT_AVAILABLE' })
      if (method === 'POST' && endpoint === 'turns') {
        const body = request.postDataJSON() as Record<string, unknown>
        sentRequests.push({ threadId, body })
        const contents = body.contents as Array<{ type: string; text?: string }>
        const text = contents.map(content => content.text ?? '').join('')
        snapshots.set(threadId, { ...current, text })
        const updated = { type: 'event', resource: { kind: 'thread', id: threadId }, name: 'snapshot',
          data: mockThreadSnapshot(threadId, current.sessionId, text) }
        expect(decodeServerMessage(JSON.stringify(updated))).toMatchObject({ type: 'event' })
        push?.(updated)
        return json({ sessionId: current.sessionId, threadId, commandSequence: '1', turnId: 'f9000000-0000-4000-8000-000000000001' })
      }
    }

    unhandledApiRequests.push(`${method} ${path}`)
    return route.fulfill({ status: 404, contentType: 'application/problem+json', json: { status: 404, detail: `Unhandled browser-test API request: ${method} ${path}` } })
  })
  return { sentRequests, abandonRequests, unhandledApiRequests, threadSubscriptions, treeSubscriptions, treeGets,
    getCreated: () => created,
    getEnvironmentUpdater: () => updateEnvironment,
    deleteReview: () => {
      snapshots.delete(REVIEW_THREAD_ID)
      directory = { ...tree, treeVersion: '2', items: tree.items.map(item => ({
        ...item, branches: item.branches.filter(branch => branch.id !== REVIEW_THREAD_ID),
      })) }
    },
  }
}

// A session row expands the directory; a branch row opens the corresponding Thread.
async function openMainBranch(page: Page) {
  await page.getByRole('treeitem', { name: 'Project session', exact: true }).click()
  await page.getByRole('treeitem', { name: 'Main', exact: true }).click()
}

async function capture(page: Page, testInfo: TestInfo, file: string) {
  await page.screenshot({ path: testInfo.outputPath(file), fullPage: true, animations: 'disabled' })
}

test('production ChatSpace opens and sends to a directory thread, then creates and opens a session', async ({ page, context }, testInfo) => {
  await page.setViewportSize({ width: 1440, height: 960 })
  const mock = await mockChatSpace(context)
  await page.goto(`/spaces/${SPACE_ID}`)

  await openMainBranch(page)
    const threadPane = page.locator('.chat-space-thread-view')
    await expect(threadPane).toBeVisible()
    await expect.poll(() => mock.threadSubscriptions.has(THREAD_ID)).toBe(true)
    const editor = threadPane.getByRole('textbox')
    await editor.fill(MESSAGE)
    await threadPane.getByRole('button', { name: 'Send message' }).click()
    await expect(page.getByText(MESSAGE, { exact: true })).toBeVisible()
    await expect.poll(() => mock.sentRequests.length).toBe(1)
    expect(mock.sentRequests[0]).toMatchObject({ threadId: THREAD_ID, body: { contents: [{ type: 'TEXT', text: MESSAGE }] } })

    await page.getByRole('button', { name: 'New session', exact: true }).click()
    const dialog = page.getByRole('dialog', { name: 'New session' })
    await expect(dialog).toBeVisible()
    await dialog.getByLabel('Title').fill('Created from space')
    await dialog.getByLabel('Working directory').fill('/work/project')
    await dialog.getByLabel('First message (optional)').fill(CREATED_MESSAGE)
    await dialog.getByRole('button', { name: 'Create session', exact: true }).click()
    await expect.poll(() => mock.getCreated()).toEqual({ threadId: NEW_THREAD_ID, sessionId: NEW_SESSION_ID })
    await page.getByRole('dialog', { name: 'Open in pane' }).getByRole('button', { name: 'A: Main' }).click()
    await expect.poll(() => mock.threadSubscriptions.has(NEW_THREAD_ID)).toBe(true)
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

test('production Thread sends only explicit owned-Agent overrides for the next turn', async ({ page, context }, testInfo) => {
  await page.setViewportSize({ width: 1440, height: 960 })
  const mock = await mockChatSpace(context, { overrideAgents: true })
  const writes: string[] = []
  page.on('request', request => {
    const path = new URL(request.url()).pathname
    if (path.startsWith('/api/') && request.method() !== 'GET') writes.push(path)
  })
  await page.goto(`/spaces/${SPACE_ID}`)
  await openMainBranch(page)
  const pane = page.locator('.chat-space-thread-view')
  const editor = pane.getByRole('textbox', { name: 'Send a message to AI' })
  const builtin = pane.getByRole('button', { name: 'Model and Variant' })
  const local = pane.getByRole('button', { name: 'Local model and effort' })
  async function selectAgent(name: RegExp) {
    await editor.fill('/agent')
    await editor.press('Enter')
    await pane.getByRole('button', { name: 'Session Agent' }).click()
    await page.getByRole('option', { name }).click()
  }
  async function send(text: string, agentId: string, modelOverride?: Record<string, string>) {
    const index = mock.sentRequests.length
    await editor.fill(text)
    await pane.getByRole('button', { name: 'Send message' }).click()
    await expect.poll(() => mock.sentRequests[index]).toEqual({ threadId: THREAD_ID, body: {
      expectedHeadEntryId: index === 0 ? ROOT_ENTRY_ID : TURN_END_ENTRY_ID,
      agentId, contents: [{ type: 'TEXT', text }], ...(modelOverride ? { modelOverride } : {}),
    } })
    await expect(pane.getByText(text, { exact: true })).toBeVisible()
  }

  await builtin.click()
  await pane.getByRole('option', { name: 'Test model' }).click()
  await pane.getByRole('option', { name: 'fast' }).click()
  expect(writes).toEqual([])
  await send('Builtin variant', AGENT_ID, { type: 'BUILTIN', modelName: 'Test model', variant: 'fast' })
  await builtin.click()
  await pane.getByRole('option', { name: 'Test group' }).click()
  await send('Builtin group', AGENT_ID, { type: 'BUILTIN', modelName: 'Test group' })
  await send('Builtin defaults again', AGENT_ID)

  await selectAgent(/^local owner/)
  await local.click()
  const model = pane.getByRole('textbox', { name: 'Local model', exact: true })
  const effort = pane.getByRole('textbox', { name: 'Local effort', exact: true })
  await model.fill('  sonnet  ')
  await effort.fill('temporary')
  await effort.clear()
  await effort.press('Escape')
  expect(writes).toEqual(Array(3).fill(`/api/harness/threads/${THREAD_ID}/turns`))
  await send('Local model only', LOCAL_AGENT_ID, { type: 'LOCAL', model: 'sonnet' })

  await local.click()
  await expect(model).toHaveValue('')
  await model.fill('temporary')
  await effort.fill(' high ')
  await capture(page, testInfo, 'thread-local-override-desktop.png')
  await model.clear()
  await model.press('Escape')
  await send('Local effort only', LOCAL_AGENT_ID, { type: 'LOCAL', effort: 'high' })

  await local.click()
  await model.fill('stale model')
  await model.press('Escape')
  await selectAgent(/^shared/)
  await expect(local).toHaveCount(0)
  await expect(builtin).toHaveCount(0)
  expect(writes).toEqual(Array(5).fill(`/api/harness/threads/${THREAD_ID}/turns`))
  await send('Shared defaults only', SHARED_AGENT_ID)
  await selectAgent(/^local owner/)
  await page.setViewportSize({ width: 390, height: 844 })
  await local.click()
  await expect(model).toHaveValue('')
  await expect(effort).toHaveValue('')
  await expect(pane.getByRole('dialog', { name: 'Local model and effort' })).toBeInViewport({ ratio: 1 })
  await capture(page, testInfo, 'thread-local-override-narrow.png')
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
      branchSettings: { agentName: 'assistant', execution: { driver: 'local', settings: { runtime: 'claude' } } },
    },
    entries: mockThreadSnapshot(snapshot.thread.threadId, snapshot.thread.sessionId, undefined, true).entries,
    localRuntimeCapabilities: compact === undefined ? undefined
      : { runtime: 'claude', steer: false, answer: false, compact, nativeAgent: false },
  }
}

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
      turnId: LOCAL_TURN_ID, turnStartEntryId: LOCAL_TURN_END_ENTRY_ID, childThreadId: null,
    } })
  })
  await page.setViewportSize({ width: 1440, height: 960 })
  await page.goto(`/spaces/${SPACE_ID}`)
  await openMainBranch(page)
  const pane = page.locator('.chat-space-thread-view')
  await expect(pane.getByText(/assistant · Local.*Shared/)).toBeVisible()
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
        ...local, activeTurnId: LOCAL_TURN_ID, thread: { ...local.thread, status: 'RUNNING' },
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
      await openMainBranch(page)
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
  await openMainBranch(page)
  const footer = page.locator('.chat-space-thread-view .thread-status-footer')
  await expect(footer.getByText(ENVIRONMENT_NAME, { exact: true })).toBeVisible()

  await expect.poll(() => mock.getEnvironmentUpdater()).toBeDefined()
  await page.setViewportSize({ width: 390, height: 844 })
  mock.getEnvironmentUpdater()!(false)
  await expect(footer.getByText(`${ENVIRONMENT_NAME} · unavailable`, { exact: true })).toBeVisible()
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
      await openMainBranch(page)
    }

    const threadPane = page.locator('.chat-space-thread-view')
    await expect(threadPane).toBeVisible()
    await expect.poll(() => mock.threadSubscriptions.has(THREAD_ID)).toBe(true)
    await expect(page.getByText(LOCAL_USER_TEXT, { exact: true })).toBeVisible()
    await expect(page.getByText(LOCAL_ASSISTANT_TEXT, { exact: true })).toBeVisible()
    await expect(page.getByText('Conversation failed to load', { exact: true })).toHaveCount(0)
    await expect(page.locator('.thread-local-history-context')).toBeVisible()
    const toolSummary = page.locator('.thread-local-history').filter({ hasText: 'Bash' })
    await expect(toolSummary).toBeVisible()
    await expect(toolSummary).toContainText('Bash')
    await expect(toolSummary).toContainText('Completed')
    await expect(toolSummary).toContainText('Recorded')
    await expect(page.locator('.thread-unconfirmed-executions[data-execution-control="STOPPED"]')).toBeVisible()
    await expect(page.getByText(/waiting.*exit confirmation|等待.*退出确认/i)).toBeVisible()
    await expect(abandonButton).toBeVisible()
    await expect(abandonButton).toBeEnabled()
    await capture(page, testInfo, `chat-space-local-turn-${viewport.suffix}.png`)

    await abandonButton.click()
    const confirmation = page.getByRole('alertdialog')
    await expect(confirmation).toBeVisible()
    await expect(confirmation).toContainText(LOCAL_EXECUTION_ID)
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

test('restores both Thread panes and reopens the second branch from its session', async ({ page, context }, testInfo) => {
  const viewport = { width: 1440, height: 960 }
  await page.setViewportSize(viewport)
  const mock = await mockChatSpace(context)
  const path = `/spaces/${SPACE_ID}`
  await page.goto(path)
  const paneHeader = (tab: Page, title: string) => tab.locator(`[data-pane-header][aria-label="${title}"]`)
  const main = paneHeader(page, 'Main')
  const review = paneHeader(page, 'Review')
  const reviewRow = page.getByRole('treeitem', { name: 'Review', exact: true })
  await openMainBranch(page)
  await main.getByRole('button', { name: 'Split right' }).click()
  await reviewRow.click()
  await expect(review).toBeVisible()
  await expect.poll(() => mock.threadSubscriptions.has(REVIEW_THREAD_ID)).toBe(true)

  await page.reload()
  await expect(main).toBeVisible()
  await expect(review).toBeVisible()
  await expect(page.locator('.chat-space-thread-view')).toHaveCount(2)
  await capture(page, testInfo, 'restored-thread-panes.png')

  // A second tab in the same browser context reads the same account/space layout.
  const duplicate = await context.newPage()
  await duplicate.setViewportSize(viewport)
  await duplicate.goto(path)
  await expect(paneHeader(duplicate, 'Main')).toBeVisible()
  await expect(paneHeader(duplicate, 'Review')).toBeVisible()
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

test('the legacy workspace URL does not resolve to a ChatSpace', async ({ page, context }) => {
  await mockChatSpace(context)
  const path = `/workspaces/${SPACE_ID}`
  await page.goto(path)
  await expect(page.getByText('Resource unavailable', { exact: true })).toBeVisible()
  await expect(page).toHaveURL(new RegExp(`${path}$`))
})

test('production ChatSpace hides Local abandon action from a different Actor', async ({ page, context }) => {
  const OTHER_ACTOR_ID = 'f2000000-0000-4000-8000-000000000099'
  const mock = await mockChatSpace(context, { localTurn: true, actorId: OTHER_ACTOR_ID })
  await page.setViewportSize({ width: 1440, height: 1000 })
  await page.goto(`/spaces/${SPACE_ID}`)
  await openMainBranch(page)
  await expect.poll(() => mock.threadSubscriptions.has(THREAD_ID)).toBe(true)
  await expect(page.locator('.thread-unconfirmed-executions[data-execution-control="STOPPED"]')).toBeVisible()
  await expect(page.getByText(LOCAL_ASSISTANT_TEXT, { exact: true })).toBeVisible()
  await expect(page.getByRole('button', { name: /Abandon waiting|放弃等待/ })).toHaveCount(0)
})
