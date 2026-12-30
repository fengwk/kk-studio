import { threadWorkbenchTabs } from './thread-workbench-tabs'
import { TEST_DEPLOYMENT } from '@/test-support/deployment-fixture'
import { expect, test } from './fixture'
import type { BrowserContext, Page, TestInfo } from '@playwright/test'
import { routeApplicationEvents } from './application-events-mux'
import type {
  SpaceBranchCreateDTO,
  SpaceEnvironmentDTO,
  SpaceForksRequest,
  HarnessBranchSettingsDTO,
  HarnessThreadSnapshotDTO,
} from '@/shared/api/generated/contracts'
import { testSpaceEnvironment } from '@/test-support/environment-test-fixtures'

const SPACE_ID = '4043309056000000001'
const USER_ID = '4060086272000000001'
const FOLDER_ID = '4076863488000000001'
const SESSION_ID = '4076863488000000003'
const THREAD_ID = '4093640704000000001'
const MESSAGE_ENTRY_ID = '4160749568000000002'
const TURN_END_ENTRY_ID = '4160749568000000003'
const ROOT_ENTRY_ID = '4160749568000000001'
const ENVIRONMENT_ID = '4127195136000000001'
const AGENT_ID = '4143972352000000001'
const TEST_MODEL_ID = '4177526784000000017'
const BRANCHED_THREAD_ID = '4110417920000000002'
const FORKED_THREAD_ID = '4110417920000000004'
const FORKED_SESSION_ID = '4110417920000000003'
const HISTORY_MESSAGE = 'Earlier durable prompt'

const BRANCH_SETTINGS: HarnessBranchSettingsDTO = {
  agentId: AGENT_ID,
  agentName: 'assistant',
  driver: 'builtin',
  execution: {
    driver: 'builtin',
    settings: { modelId: TEST_MODEL_ID, variant: 'fast' },
    modelName: 'Test model',
  },
  modelName: 'Test model',
  variant: 'fast',
}

function snapshot(
  threadId: string,
  sessionId: string,
  message = HISTORY_MESSAGE,
  branchSettings: HarnessBranchSettingsDTO = BRANCH_SETTINGS,
): HarnessThreadSnapshotDTO {
  return {
    jobs: [],
    activeControlId: null,
    currentActorId: null,
    thread: {
      threadId,
      name: 'assistant',
      sessionId,
      headEntryId: TURN_END_ENTRY_ID,
      parentThreadId: null,
      rootThreadId: threadId,
      yoloEnabled: false,
      version: '1',
      status: 'IDLE',
      executionControl: 'RUNNABLE',
      branchSettings,
      contextWindow: 128_000,
      createdAt: 1,
      updatedAt: 1,
    },
    baseEntryId: null,
    entries: [
      { entryId: ROOT_ENTRY_ID, sessionId, parentEntryId: null, entryType: 'ROOT',
        payload: { settings: { agentId: branchSettings.agentId, agentName: branchSettings.agentName, execution: branchSettings.execution } }, createdAt: 0, usageCost: null },
      { entryId: MESSAGE_ENTRY_ID, sessionId, parentEntryId: ROOT_ENTRY_ID, entryType: 'MESSAGE',
        payload: { message: { role: 'USER', contents: [{ type: 'text', text: message }] } }, createdAt: 1, usageCost: null },
      { entryId: TURN_END_ENTRY_ID, sessionId, parentEntryId: MESSAGE_ENTRY_ID, entryType: 'TURN_END',
        payload: { reason: 'COMPLETED' }, createdAt: 2, usageCost: null },
    ],
    queuedCommands: [],
    activeAssistantOutput: null,
    generationFailures: [],
    toolInvocations: [],
    stopReceipts: [],
    unconfirmedExecutions: [],
  }
}

function threadTreeNode(threadId: string) {
  return [{ threadId, kind: 'USER',
    parentThreadId: null, name: 'assistant', agentId: BRANCH_SETTINGS.agentId, agentName: 'assistant',
    driver: BRANCH_SETTINGS.driver, execution: BRANCH_SETTINGS.execution, modelName: BRANCH_SETTINGS.modelName, variant: BRANCH_SETTINGS.variant,
    status: 'IDLE', executionControl: 'RUNNABLE', turnCount: 1, toolCallCount: 0, outcome: null, updatedAt: 1 }]
}

async function mockHistorySpace(context: BrowserContext) {
  await context.route(/\/spaces\/[^/?]+(?:\?|$)/, async route => {
    const entry = await route.fetch({ url: new URL('/browser-tests/space-route.html', route.request().url()).toString() })
    await route.fulfill({ response: entry })
  })

  let tree = {
    folders: [{ id: FOLDER_ID, parentId: null, name: 'Projects', position: 0 }],
    sessions: [{ id: SESSION_ID, folderId: FOLDER_ID, position: 0, title: 'Project session',
      workspaceMode: 'MANAGED', threads: [{ id: THREAD_ID, title: 'Main', cwd: '/work/project', headEntryId: TURN_END_ENTRY_ID, canCompare: false }], environmentId: ENVIRONMENT_ID, cwd: null, createdByUserId: USER_ID }],
  }
  const snapshots = new Map([[THREAD_ID, snapshot(THREAD_ID, SESSION_ID)]])
  const branchRequests: Array<{ spaceId: string; sourceId: string; body: SpaceBranchCreateDTO }> = []
  const forkRequests: Array<{ spaceId: string; body: SpaceForksRequest }> = []
  const unhandledApiRequests: string[] = []
  let directorySubscription: { subscriptionId: string; send: (frame: unknown) => void } | undefined
  await routeApplicationEvents(context, (frame, send) => {
    if (frame.type === 'subscribe' && frame.resource) {
      const resource = frame.resource as { kind?: string; id?: string }
      if (resource.kind === 'space-tree') {
        const { subscriptionId } = frame
        if (typeof subscriptionId !== 'string') return
        directorySubscription = { subscriptionId, send }
        send({ type: 'subscribed', resource, subscriptionId })
        send({ type: 'event', resource, subscriptionId, name: 'snapshot', data: tree })
      } else if (resource.kind === 'thread') {
        send({ type: 'subscribed', resource, cursor: '0' })
        const current = snapshots.get(resource.id!)
        if (current) send({ type: 'event', resource, name: 'snapshot', data: current })
        else send({ type: 'error', resource, code: 'RESOURCE_NOT_FOUND', message: 'Resource not found' })
      } else if (resource.kind === 'thread-tree') {
        send({ type: 'subscribed', resource, cursor: 'a'.repeat(64) })
        send({ type: 'event', resource, name: 'snapshot', cursor: 'a'.repeat(64), data: { nodes: threadTreeNode(resource.id!) } })
      } else {
        send({ type: 'subscribed', resource, cursor: '0' })
      }
      return
    }
    const resource = frame.resource as { kind?: string; id?: string } | undefined
    if (frame.type === 'refresh' && resource?.kind === 'thread') {
      const current = snapshots.get(resource.id!)
      if (current) send({ type: 'event', resource, name: 'snapshot', data: current })
    }
  })

  const tabs = threadWorkbenchTabs()
  await context.route('**/api/**', async route => {
    const request = route.request()
    const path = new URL(request.url()).pathname
    const method = request.method()
    const json = (value: unknown) => route.fulfill({ json: value })

    if (path.startsWith('/api/workbench/tabs')) return tabs(route)
    const location = path.match(/^\/api\/workbench\/threads\/(\d+)$/)
    if (location && method === 'GET') {
      const sessionId = snapshots.get(location[1]!)?.thread.sessionId
      return sessionId ? json({ spaceId: SPACE_ID, sessionId }) : route.fulfill({ status: 404 })
    }
    if (path === '/api/auth/deployment') return route.fulfill({ json: { deploymentId: TEST_DEPLOYMENT } })
    if (path === '/api/auth/me' && method === 'GET') return json({ id: USER_ID, username: 'tester', role: 'USER' })
    if (path === '/api/spaces' && method === 'GET') return json([
      { id: SPACE_ID, title: 'Research room', version: '1', ownerUserId: USER_ID },
    ])
    if (path === `/api/spaces/${SPACE_ID}/tree` && method === 'GET') return json(tree)
    if (path.endsWith('/workspace-capability') && method === 'GET') return json({ available: true })
    if (/^\/api\/spaces\/[^/]+\/threads\/[^/]+\/workspace\/checkpoints\/[^/]+$/.test(path) && method === 'GET') {
      return json({ commit: 'checkpoint-commit', unavailableReason: null })
    }
    if (/^\/api\/spaces\/[^/]+\/threads\/[^/]+\/workspace$/.test(path) && method === 'GET') {
      return json({ mode: 'MANAGED', cwd: '/work/project', commit: 'current-commit', unavailableReason: null, rebuildable: true })
    }
    if (path === '/api/workbench/environments' && method === 'GET') {
      const environments: SpaceEnvironmentDTO[] = [
        testSpaceEnvironment({ id: ENVIRONMENT_ID, name: 'Test environment', ownerId: USER_ID }),
      ]
      return json(environments)
    }
    if (path === '/api/workbench/agents' && method === 'GET') return json([
      { id: AGENT_ID, name: 'assistant', driver: 'builtin', description: null, runtime: null, ownerId: USER_ID, cliAvailable: true, cliPermissions: ['READ'] },
    ])
    if (path === '/api/platform/models' && method === 'GET') return json([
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
    ])
    if (path === '/api/harness/interactions' && method === 'GET') return json({ items: [], nextCursor: null, freshnessAt: null })
    if (path === '/api/platform/agents' && method === 'GET') return json([
      { id: AGENT_ID, name: 'assistant', driver: 'builtin', environmentId: null, runtime: null, tools: [], cliPermissions: ['READ'], subagentIds: [],
        launchArgs: [], version: '1', createdAt: 1, updatedAt: 1 },
    ])
    if (path === `/api/spaces/${SPACE_ID}/environments/${ENVIRONMENT_ID}/directories` && method === 'POST') {
      const requestedPath = String(request.postDataJSON().path ?? '/work/project')
      return json({ path: requestedPath, parent: '/work', roots: ['/'], directories: ['project'], hasMore: false })
    }
    if (path === `/api/spaces/${SPACE_ID}/forks` && method === 'POST') {
      const body = request.postDataJSON() as SpaceForksRequest
      forkRequests.push({ spaceId: SPACE_ID, body })
      const sourceSettings = snapshots.get(THREAD_ID)!.thread.branchSettings
      snapshots.set(FORKED_THREAD_ID, snapshot(FORKED_THREAD_ID, FORKED_SESSION_ID, HISTORY_MESSAGE, sourceSettings))
      const sourceSession = tree.sessions[0]!
      const forkedSession = { ...sourceSession, id: FORKED_SESSION_ID, position: 1, title: body.title, threads: [{ id: FORKED_THREAD_ID, title: 'Main', cwd: '/work/fork', headEntryId: '802', canCompare: false }] }
      tree = { ...tree, sessions: [...tree.sessions, forkedSession] }
      directorySubscription?.send({ type: 'event', resource: { kind: 'space-tree', id: SPACE_ID },
        subscriptionId: directorySubscription.subscriptionId, name: 'delta',
        data: { folders: [], sessions: [forkedSession], removedFolderIds: [], removedSessionIds: [] } })
      return json({ sessionId: FORKED_SESSION_ID, threadId: FORKED_THREAD_ID })
    }
    const branchMatch = path.match(/^\/api\/spaces\/([^/]+)\/threads\/([^/]+)\/branches$/)
    if (branchMatch && method === 'POST') {
      branchRequests.push({ spaceId: branchMatch[1]!, sourceId: branchMatch[2]!, body: request.postDataJSON() as SpaceBranchCreateDTO })
      snapshots.set(BRANCHED_THREAD_ID, snapshot(BRANCHED_THREAD_ID, SESSION_ID))
      return json({ sessionId: SESSION_ID, threadId: BRANCHED_THREAD_ID, commandSequence: '1', controlId: '4177526784000000001' })
    }
    const threadMatch = path.match(/^\/api\/harness\/threads\/([^/]+)(?:\/(tree|compaction-availability))?$/)
    if (threadMatch) {
      const threadId = threadMatch[1]!
      const current = snapshots.get(threadId)
      if (!current) return route.fulfill({ status: 404, contentType: 'application/problem+json', json: { status: 404 } })
      if (method === 'GET' && threadMatch[2] == null) return json(current)
      if (method === 'GET' && threadMatch[2] === 'tree') return json({ nodes: threadTreeNode(threadId) })
      if (method === 'GET' && threadMatch[2] === 'compaction-availability') return json({ available: false, disabledReason: 'NOT_AVAILABLE' })
    }

    unhandledApiRequests.push(`${method} ${path}`)
    return route.fulfill({ status: 404, contentType: 'application/problem+json', json: { status: 404, detail: `Unhandled browser-test API request: ${method} ${path}` } })
  })

  return { branchRequests, forkRequests, unhandledApiRequests }
}

async function openInitialThread(page: Page) {
  await page.getByRole('treeitem', { name: 'Project session', exact: true }).click()
  await page.getByRole('treeitem', { name: 'Main', exact: true }).click()
}

test('composer history replays durable messages and restores the unsent scratch draft', async ({ page, context }) => {
  const mock = await mockHistorySpace(context)
  await page.setViewportSize({ width: 1440, height: 900 })
  await page.goto(`/spaces/${SPACE_ID}`)
  await openInitialThread(page)

  const pane = page.locator('.space-thread-view')
  const editor = pane.getByRole('textbox', { name: 'Send a message to AI' })
  await expect(page.getByText(HISTORY_MESSAGE, { exact: true })).toBeVisible()
  await editor.fill('unsent scratch draft')
  await editor.press('ArrowUp')
  await expect(editor).toHaveText(HISTORY_MESSAGE)
  await editor.press('ArrowDown')
  await expect(editor).toHaveText('unsent scratch draft')
  await expect.poll(() => mock.unhandledApiRequests).toEqual([])
})

test('forks a historical turn and restores its model settings', async ({ page, context }, testInfo: TestInfo) => {
  const mock = await mockHistorySpace(context)
  await page.setViewportSize({ width: 1440, height: 900 })
  await page.goto(`/spaces/${SPACE_ID}`)
  await openInitialThread(page)

  const turnEnd = page.locator(`[data-turn-end="${TURN_END_ENTRY_ID}"]`)
  await expect(turnEnd).toBeVisible()
  await turnEnd.getByRole('button', { name: 'Fork session' }).click()
  const dialog = page.getByRole('dialog', { name: 'Fork session' })
  await expect(dialog.getByRole('textbox', { name: 'Session name' })).toHaveValue('Project session · Fork')
  await dialog.getByRole('button', { name: 'Create' }).click()

  await expect.poll(() => mock.forkRequests).toEqual([{
    spaceId: SPACE_ID,
    body: {
      sourceSessionId: SESSION_ID,
      sourceThreadId: THREAD_ID,
      turnEndEntryId: TURN_END_ENTRY_ID,
      title: 'Project session · Fork',
      environmentId: ENVIRONMENT_ID,
      workspaceMode: 'MANAGED',
      folderId: FOLDER_ID,
    },
  }])
  await expect(dialog).toHaveCount(0)
  await expect(page.getByRole('treeitem', { name: 'Project session · Fork', exact: true })).toBeVisible()
  const pane = page.locator('.space-thread-view')
  await expect(pane.getByRole('button', { name: /^Model and Variant: Test model \(fast\)$/ })).toBeVisible()
  await page.screenshot({ path: testInfo.outputPath('fork-restored-model-settings.png'), animations: 'disabled' })
  await expect.poll(() => mock.unhandledApiRequests).toEqual([])
})

test('branches from a historical turn using the source thread and turn-end cut', async ({ page, context }) => {
  const mock = await mockHistorySpace(context)
  await page.setViewportSize({ width: 1440, height: 900 })
  await page.goto(`/spaces/${SPACE_ID}`)
  await openInitialThread(page)

  const turnEnd = page.locator(`[data-turn-end="${TURN_END_ENTRY_ID}"]`)
  await turnEnd.getByRole('button', { name: 'Branch from this turn' }).click()
  const dialog = page.getByRole('dialog', { name: 'New thread' })
  await dialog.getByRole('textbox', { name: 'First message' }).fill('Continue from this cut')
  await dialog.getByRole('button', { name: 'Create' }).click()

  await expect.poll(() => mock.branchRequests).toEqual([{
    spaceId: SPACE_ID,
    sourceId: THREAD_ID,
    body: {
      title: 'assistant · Thread',
      turnEndEntryId: TURN_END_ENTRY_ID,
      agentId: AGENT_ID,
      contents: [{ type: 'TEXT', text: 'Continue from this cut' }],
      useCurrentFiles: false,
    },
  }])
  await expect(dialog).toHaveCount(0)
  await expect.poll(() => mock.unhandledApiRequests).toEqual([])
})
