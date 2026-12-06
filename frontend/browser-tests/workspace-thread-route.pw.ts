import { expect, test } from './fixture'
import type { BrowserContext, Page, TestInfo } from '@playwright/test'
import { routeApplicationEvents } from './application-events-mux'
import { decodeServerMessage } from '@/shared/app-events/protocol'

const SPACE_ID = 'f1000000-0000-4000-8000-000000000001'
const USER_ID = 'f2000000-0000-4000-8000-000000000001'
const GROUP_ID = 'f3000000-0000-4000-8000-000000000001'
const ITEM_ID = 'f3000000-0000-4000-8000-000000000002'
const SESSION_ID = 'f3000000-0000-4000-8000-000000000003'
const THREAD_ID = 'f4000000-0000-4000-8000-000000000001'
const NEW_SESSION_ID = 'f5000000-0000-4000-8000-000000000001'
const NEW_THREAD_ID = 'f5000000-0000-4000-8000-000000000002'
const ENVIRONMENT_ID = 'f6000000-0000-4000-8000-000000000001'
const AGENT_ID = 'f7000000-0000-4000-8000-000000000001'
const ROOT_ENTRY_ID = 'f8000000-0000-4000-8000-000000000001'
const MESSAGE_ENTRY_ID = 'f8000000-0000-4000-8000-000000000002'
const TURN_END_ENTRY_ID = 'f8000000-0000-4000-8000-000000000003'
const TREE_CURSOR = 'a'.repeat(64)
const MESSAGE = 'Route-level thread renderer check'
const CREATED_MESSAGE = 'Created session thread is active'

const branchSettings = { agentName: 'assistant', execution: { driver: 'builtin', settings: { modelName: 'Test model' } } }
const tree = {
  treeVersion: '1',
  groups: [{ id: GROUP_ID, parentId: null, name: 'Projects', position: 0 }],
  items: [{ id: ITEM_ID, groupId: GROUP_ID, position: 0, kind: 'SESSION', harnessSessionId: SESSION_ID,
    canvasId: null, canvasTitle: null, sessionTitle: 'Project session', branches: [{ id: THREAD_ID, title: 'Main' }],
    environmentId: ENVIRONMENT_ID, cwd: '/work/project', createdByUserId: USER_ID }],
}

function mockThreadSnapshot(threadId: string, sessionId: string, sentMessage?: string) {
  const threadVersion = sentMessage ? '2' : '1'
  const messageEntries = sentMessage ? [
    { entryId: MESSAGE_ENTRY_ID, sessionId, parentEntryId: ROOT_ENTRY_ID, entryType: 'MESSAGE',
      payload: { message: { role: 'USER', contents: [{ type: 'text', text: sentMessage }] } }, createdAt: 1, usageCost: null },
    { entryId: TURN_END_ENTRY_ID, sessionId, parentEntryId: MESSAGE_ENTRY_ID, entryType: 'TURN_END',
      payload: { reason: 'COMPLETED' }, createdAt: 2, usageCost: null },
  ] : []
  return {
    version: threadVersion,
    activeTurnId: null,
    thread: {
      threadId, name: 'assistant', sessionId, headEntryId: sentMessage ? TURN_END_ENTRY_ID : ROOT_ENTRY_ID,
      parentThreadId: null, rootThreadId: threadId, yoloEnabled: false, nextCommandSequence: '1',
      version: threadVersion, status: 'IDLE', executionControl: 'RUNNABLE', branchSettings,
      createdAt: 1, updatedAt: 1,
    },
    baseEntryId: null,
    entries: [{ entryId: ROOT_ENTRY_ID, sessionId, parentEntryId: null, entryType: 'ROOT',
      payload: { settings: { ...branchSettings, environmentName: null } }, createdAt: 0, usageCost: null }, ...messageEntries],
    queuedCommands: [], activeAssistantOutput: null, generationFailures: [], toolInvocations: [], stopReceipts: [],
    unconfirmedExecutions: [],
  }
}

function mockThreadTreeNode(threadId: string) {
  return [{ threadId, headEntryId: ROOT_ENTRY_ID, version: '1', currentActorId: null, kind: 'USER',
    parentThreadId: null, name: 'assistant', agentName: 'assistant', execution: branchSettings.execution,
    status: 'IDLE', executionControl: 'RUNNABLE', turnCount: 0, toolCallCount: 0, outcome: null, updatedAt: 1 }]
}

async function mockWorkspace(context: BrowserContext) {
  await context.route('**/workspaces/*', async route => {
    const entry = await route.fetch({ url: new URL('/browser-tests/workspace-route.html', route.request().url()).toString() })
    await route.fulfill({ response: entry })
  })
  const snapshots = new Map<string, { sessionId: string; text?: string }>([[THREAD_ID, { sessionId: SESSION_ID }]])
  const sentRequests: Array<{ threadId: string; body: Record<string, unknown> }> = []
  const threadSubscriptions = new Set<string>()
  const treeSubscriptions: string[] = []
  const treeGets: string[] = []
  let created: { threadId: string; sessionId: string } | undefined
  let push: ((frame: unknown) => void) | undefined

  await routeApplicationEvents(context, (frame, send) => {
    push = send
    if (frame.type === 'subscribe' && frame.resource) {
      const resource = frame.resource as { kind?: string; id?: string }
      if (resource.kind === 'chat-space-tree') {
        send({ type: 'subscribed', resource, cursor: tree.treeVersion })
        send({ type: 'event', resource, name: 'snapshot', cursor: tree.treeVersion, data: tree })
      } else if (resource.kind === 'thread') {
        threadSubscriptions.add(resource.id!)
        send({ type: 'subscribed', resource, cursor: '0' })
        const id = resource.id!
        const current = snapshots.get(id)
        if (current) send({ type: 'event', resource, name: 'snapshot', data: mockThreadSnapshot(id, current.sessionId, current.text) })
      } else if (resource.kind === 'thread-tree') {
        treeSubscriptions.push(resource.id!)
        send({ type: 'subscribed', resource, cursor: TREE_CURSOR })
        send({ type: 'event', resource, name: 'snapshot', cursor: TREE_CURSOR, data: { nodes: mockThreadTreeNode(resource.id!) } })
      } else {
        send({ type: 'subscribed', resource, cursor: '0' })
      }
      return
    }
    const resource = frame.resource as { kind?: string; id?: string } | undefined
    if (frame.type === 'refresh' && resource?.kind === 'thread') {
      const current = snapshots.get(resource.id!)
      if (current) send({ type: 'event', resource, name: 'snapshot', data: mockThreadSnapshot(resource.id!, current.sessionId, current.text) })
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
      return json([{ id: ENVIRONMENT_ID, name: 'Test environment', ownerId: USER_ID, online: true, sharedInSpace: false }])
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/agents` && method === 'GET') {
      return json([{ id: AGENT_ID, name: 'assistant', driver: 'builtin', description: null, runtime: null }])
    }
    if (path === '/api/platform/environment-summaries' && method === 'GET') {
      return json([{ id: ENVIRONMENT_ID, name: 'Test environment', status: 'READY', ready: true, capabilities: [] }])
    }
    if (path === '/api/platform/agent-summaries' && method === 'GET') return json([{ name: 'assistant', driver: 'builtin' }])
    if (path === '/api/platform/model-summaries' && method === 'GET') {
      return json([{ name: 'Test model', type: 'MODEL', defaultVariant: 'default', variantIds: ['default'] }])
    }
    if (path === '/api/platform/agents' && method === 'GET') {
      return json([{ id: AGENT_ID, name: 'assistant', driver: 'builtin', tools: [], skills: [], subagentIds: [],
        launchArgs: [], archived: false, sharedSpaceCount: 0, version: '1', createdAt: 1, updatedAt: 1 }])
    }
    if (path === '/api/harness/interactions' && method === 'GET') return json({ items: [], nextCursor: null, total: 0, freshnessAt: null })

    if (path === `/api/chat-spaces/${SPACE_ID}/sessions` && method === 'POST') {
      const body = request.postDataJSON() as Record<string, unknown>
      expect(body).toMatchObject({ title: 'Created from workspace', environmentId: ENVIRONMENT_ID, agentId: AGENT_ID, cwd: '/work/project',
        contents: [{ type: 'TEXT', text: CREATED_MESSAGE }] })
      created = { threadId: NEW_THREAD_ID, sessionId: NEW_SESSION_ID }
      snapshots.set(NEW_THREAD_ID, { sessionId: NEW_SESSION_ID, text: CREATED_MESSAGE })
      const item = { ...tree.items[0]!, id: NEW_SESSION_ID, position: 1, harnessSessionId: NEW_SESSION_ID,
        sessionTitle: String(body.title), branches: [{ id: NEW_THREAD_ID, title: 'Main' }] }
      push?.({ type: 'event', resource: { kind: 'chat-space-tree', id: SPACE_ID }, name: 'delta', cursor: '2',
        data: { fromCursor: '1', groups: [], items: [item], removedGroupIds: [], removedItemIds: [] } })
      return json({ ...created, treeVersion: '2' })
    }

    const threadMatch = path.match(/^\/api\/harness\/threads\/([0-9a-f-]+)(?:\/(tree|turns|compaction-availability))?$/)
    if (threadMatch) {
      const threadId = threadMatch[1]!
      const endpoint = threadMatch[2]
      const current = snapshots.get(threadId)
      if (!current) return route.fulfill({ status: 404, contentType: 'application/problem+json', json: { status: 404 } })
      if (method === 'GET' && endpoint === undefined) return json(mockThreadSnapshot(threadId, current.sessionId, current.text))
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

    return route.fulfill({ status: 404, contentType: 'application/problem+json', json: { status: 404, detail: `Unhandled browser-test API request: ${method} ${path}` } })
  })
  return { sentRequests, threadSubscriptions, treeSubscriptions, treeGets, getCreated: () => created }
}

async function capture(page: Page, testInfo: TestInfo, file: string) {
  await page.screenshot({ path: testInfo.outputPath(file), fullPage: true, animations: 'disabled' })
}

test('production workspace opens and sends to a directory thread, then creates and opens a session', async ({ page, context }, testInfo) => {
  await page.setViewportSize({ width: 1440, height: 960 })
  const mock = await mockWorkspace(context)
  await page.goto(`/workspaces/${SPACE_ID}`)

    const session = page.getByRole('treeitem', { name: 'Project session', exact: true })
    await expect(session).toBeVisible()
    await session.click()
    const threadPane = page.locator('.workspace-thread-view')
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
    await dialog.getByLabel('Title').fill('Created from workspace')
    await dialog.getByLabel('Working directory').fill('/work/project')
    await dialog.getByLabel('First message (optional)').fill(CREATED_MESSAGE)
    await dialog.getByRole('button', { name: 'Create session', exact: true }).click()
    await expect.poll(() => mock.getCreated()).toEqual({ threadId: NEW_THREAD_ID, sessionId: NEW_SESSION_ID })
    await page.getByRole('dialog', { name: 'Open in pane' }).getByRole('button', { name: 'A: Thread' }).click()
    await expect.poll(() => mock.threadSubscriptions.has(NEW_THREAD_ID)).toBe(true)
    await expect(page.getByText(CREATED_MESSAGE, { exact: true })).toBeVisible()
    await expect(page.getByRole('treeitem', { name: 'Created from workspace', exact: true })).toBeVisible()
    await expect(page.locator('.workspace-thread-view').filter({ visible: true }).first().getByRole('textbox')).toBeVisible()
    await expect(page.getByRole('dialog', { name: 'New session' })).toHaveCount(0)
    await capture(page, testInfo, 'workspace-thread-route-desktop.png')

    await page.setViewportSize({ width: 390, height: 844 })
    await expect(threadPane).toBeVisible()
    await capture(page, testInfo, 'workspace-thread-route-narrow.png')
    expect(mock.treeSubscriptions).toEqual([THREAD_ID, NEW_THREAD_ID])
    expect(mock.treeGets).toEqual([])
})
