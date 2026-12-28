import type { Route } from '@playwright/test'
import type {
  AgentDTO,
  ChatSpaceEnvironmentDTO,
  ChatSpaceDTO,
  ChatSpaceForksCreated,
  ChatSpaceMergeStateDTO,
  ChatSpaceForksRequest,
  ChatSpaceTreeDTO,
  InteractionPageDTO,
  ModelDTO,
  StudioAccountDTO,
} from '@/shared/api/generated/contracts'
import {
  LOCAL_COMPOSER_GENERATION_ID,
  LOCAL_COMPOSER_SESSION_ID,
  LOCAL_COMPOSER_SNAPSHOT,
  LOCAL_COMPOSER_THREAD_ID,
  LOCAL_COMPOSER_THREAD_TREE,
  LOCAL_COMPOSER_TURN_END_ID,
  LOCAL_COMPOSER_TARGET_ENVIRONMENT_ID,
  LOCAL_COMPOSER_ENVIRONMENT_ID,
} from './composer-local-fixtures'
import { routeApplicationEvents } from './application-events-mux'
import { expect, test } from './fixture'

const HARNESS_URL = '/browser-tests/composer-local-harness.html'
const SOURCE_SPACE_ID = '00000000-0000-4000-8000-000000000101'
const SOURCE_ENVIRONMENT_ID = LOCAL_COMPOSER_ENVIRONMENT_ID
const THREAD_ID = LOCAL_COMPOSER_THREAD_ID
const USER_ID = '00000000-0000-4000-8000-000000000100'
const account: StudioAccountDTO = { id: USER_ID, username: 'browser-test', role: 'ADMIN' }
const emptyInteractions: InteractionPageDTO = { items: [], nextCursor: null }
const SOURCE_CWD = '/work/local-project'
const TARGET_CWD = '/work/fork-destination'
const SOURCE_SPACE: ChatSpaceDTO = {
  id: SOURCE_SPACE_ID,
  title: 'Local source space',
  version: '1',
  treeVersion: '1',
}
const spaces = [SOURCE_SPACE]
const sourceEnvironment: ChatSpaceEnvironmentDTO = {
  id: SOURCE_ENVIRONMENT_ID,
  name: 'Local source environment',
  ownerId: USER_ID,
  status: 'OFFLINE',
  statusExpiresAt: null,
  sharedInSpace: false,
  capabilities: [],
}
const targetEnvironment: ChatSpaceEnvironmentDTO = {
  id: LOCAL_COMPOSER_TARGET_ENVIRONMENT_ID,
  name: 'Target environment',
  ownerId: USER_ID,
  status: 'READY',
  statusExpiresAt: null,
  sharedInSpace: false,
  capabilities: [],
}
const environmentsBySpace: Record<string, ChatSpaceEnvironmentDTO[]> = {
  [SOURCE_SPACE_ID]: [sourceEnvironment, targetEnvironment],
}
const localAgent: AgentDTO = {
  id: '00000000-0000-4000-8000-000000000114',
  name: 'Local Agent',
  description: null,
  driver: 'local',
  systemPrompt: null,
  defaultModelId: null,
  variant: null,
  tools: [],
  skillIds: [], useProjectSkills: false, allowDelegation: false,
  subagentIds: [],
  environmentId: SOURCE_ENVIRONMENT_ID,
  runtime: 'codex',
  model: null,
  effort: null,
  nativeAgent: null,
  launchArgs: [],
  sharedSpaceCount: 0,
  version: '1',
  createdAt: 1767225600000,
  updatedAt: 1767225600000,
}
const threadTree: ChatSpaceTreeDTO = {
  treeVersion: '1',
  groups: [],
  sessions: [{
      workspaceMode: 'EXISTING',
    id: LOCAL_COMPOSER_SESSION_ID,
    threads: [{ id: THREAD_ID, title: 'Main', cwd: SOURCE_CWD }],
    groupId: null,
    position: 0,
    title: 'Local composer example',
    environmentId: SOURCE_ENVIRONMENT_ID,
    cwd: SOURCE_CWD,
    createdByUserId: USER_ID,
  }],
}

function isThreadResource(resource: unknown): resource is { kind: 'thread'; id: string } {
  return resource != null && typeof resource === 'object'
    && 'kind' in resource && resource.kind === 'thread'
    && 'id' in resource && resource.id === THREAD_ID
}

test('renders the active Local turn and forks a completed turn to an online environment in the current space', async ({ page }, testInfo) => {
  const unhandledRequests: string[] = []
  const forkRequests: Array<{ spaceId: string; body: ChatSpaceForksRequest }> = []
  let sentRealtimeDelta = false

  await routeApplicationEvents(page, (frame, send) => {
    if (frame.type !== 'subscribe' || frame.resource == null) return
    const resource = frame.resource as { kind?: string; id?: string }
    if (resource.kind === 'chat-space-tree' && resource.id === SOURCE_SPACE_ID) {
      send({ type: 'subscribed', resource, cursor: threadTree.treeVersion })
      send({ type: 'event', resource, name: 'snapshot', cursor: threadTree.treeVersion, data: threadTree })
      return
    }
    if (resource.kind === 'thread-tree' && resource.id === THREAD_ID) {
      const cursor = 'a'.repeat(64)
      send({ type: 'subscribed', resource, cursor })
      send({ type: 'event', resource, name: 'snapshot', cursor, data: { nodes: LOCAL_COMPOSER_THREAD_TREE } })
      return
    }
    send({ type: 'subscribed', resource, cursor: '0' })
    if (!sentRealtimeDelta && isThreadResource(frame.resource)) {
      sentRealtimeDelta = true
      send({
        type: 'event',
        resource: frame.resource,
        name: 'realtime',
        data: {
          type: 'MODEL_DELTA',
          subjectKind: 'MODEL_INVOCATION',
          threadId: THREAD_ID,
          subjectId: LOCAL_COMPOSER_GENERATION_ID,
          attempt: 1,
          sequence: 2,
          createdAt: '2026-01-01T00:00:01Z',
          payload: { kind: 'TEXT_DELTA', text: ' Realtime output is also visible.' },
        },
      })
    }
  })

  await page.route((url) => url.pathname.startsWith('/api/'), async (route: Route) => {
    const request = route.request()
    const { pathname } = new URL(request.url())
    const method = request.method()

    if (method === 'GET' && pathname === '/api/auth/me') {
      await route.fulfill({ json: account })
      return
    }
    if (method === 'GET' && pathname === '/api/chat-spaces') {
      await route.fulfill({ json: spaces })
      return
    }
    const environmentMatch = pathname.match(/^\/api\/chat-spaces\/([^/]+)\/environments$/)
    if (method === 'GET' && environmentMatch) {
      await route.fulfill({ json: environmentsBySpace[environmentMatch[1] ?? ''] ?? [] })
      return
    }
    if (method === 'GET' && pathname === '/api/harness/interactions') {
      await route.fulfill({ json: emptyInteractions })
      return
    }
    if (method === 'GET' && pathname === '/api/platform/agents') {
      await route.fulfill({ json: [localAgent] })
      return
    }
    if (method === 'GET' && pathname === '/api/platform/models') {
      await route.fulfill({ json: [] satisfies ModelDTO[] })
      return
    }
    if (method === 'GET' && pathname === `/api/chat-spaces/${SOURCE_SPACE_ID}/tree`) {
      await route.fulfill({ json: threadTree })
      return
    }
    if (method === 'GET' && pathname === `/api/chat-spaces/${SOURCE_SPACE_ID}/agents`) {
      await route.fulfill({ json: [] })
      return
    }
    if (method === 'GET' && pathname === `/api/harness/threads/${THREAD_ID}`) {
      await route.fulfill({ json: LOCAL_COMPOSER_SNAPSHOT })
      return
    }
    if (method === 'GET' && pathname === `/api/harness/threads/${THREAD_ID}/compaction-availability`) {
      await route.fulfill({ json: { available: false, disabledReason: 'EXECUTION_UNSUPPORTED' } })
      return
    }
    if (method === 'POST' && pathname === `/api/harness/builtin/threads/${THREAD_ID}/stream-catchup`) {
      await route.fulfill({ status: 202, body: '' })
      return
    }
    if (method === 'GET' && pathname.endsWith('/workspace-capability')) {
      await route.fulfill({ json: { available: true } })
      return
    }
    if (method === 'GET' && /\/threads\/[^/]+\/workspace$/.test(pathname)) {
      await route.fulfill({ json: { mode: 'EXISTING', cwd: SOURCE_CWD, commit: null, unavailableReason: null, rebuildable: false } })
      return
    }
    if (method === 'GET' && pathname.endsWith('/workspace/merge')) {
      await route.fulfill({ json: { active: null, last: null } satisfies ChatSpaceMergeStateDTO })
      return
    }
    if (method === 'POST' && pathname === `/api/chat-spaces/${SOURCE_SPACE_ID}/environments/${targetEnvironment.id}/directories`) {
      await route.fulfill({ json: { path: TARGET_CWD, parent: '/work', roots: ['/'], directories: [], hasMore: false } })
      return
    }
    const forkMatch = pathname.match(/^\/api\/chat-spaces\/([^/]+)\/forks$/)
    if (method === 'POST' && forkMatch) {
      const body = request.postDataJSON() as ChatSpaceForksRequest
      forkRequests.push({ spaceId: forkMatch[1] ?? '', body })
      const response: ChatSpaceForksCreated = {
        sessionId: '00000000-0000-4000-8000-000000000116',
        threadId: '00000000-0000-4000-8000-000000000117',
        treeVersion: '2',
      }
      await route.fulfill({ json: response })
      return
    }

    unhandledRequests.push(`${method} ${pathname}`)
    await route.fulfill({ status: 404, contentType: 'application/problem+json', json: {
      status: 404,
      detail: `Unhandled browser-test API request: ${method} ${pathname}`,
    } })
  })

  await page.setViewportSize({ width: 1440, height: 1000 })
  await page.goto(HARNESS_URL)
  const activeAssistant = page.locator('.thread-turn-assistant').filter({ hasText: 'The Local assistant is actively composing a response.' })
  await expect(activeAssistant.locator('.thread-assistant-text')).toContainText('The Local assistant is actively composing a response.')
  await expect(activeAssistant.locator('.thread-assistant-text')).toContainText('Realtime output is also visible.')
  await expect(page.locator('.thread-block-thinking')).toContainText('Checking the local project state before replying.')
  await expect(page.locator('[data-turn-end="00000000-0000-4000-8000-000000000109"]')).toBeVisible()
  await expect(page.getByRole('button', { name: 'Fork session' })).toBeVisible()
  const runningAgent = page.getByRole('button', { name: 'Local Agent', exact: true })
  await expect(runningAgent).toBeVisible()
  await expect(runningAgent).toBeDisabled()
  await page.getByRole('button', { name: 'Open commands' }).click()
  const agentCommand = page.getByRole('option', { name: /^agent\b/i })
  await expect(agentCommand).toBeDisabled()
  await expect(agentCommand).toContainText('You can change the Agent when the thread is idle.')
  await page.keyboard.press('Escape')
  await page.screenshot({ path: testInfo.outputPath('composer-local-turn-desktop.png'), fullPage: true })
  await expectNoHorizontalOverflow(page)

  await page.setViewportSize({ width: 390, height: 844 })
  await expectNoHorizontalOverflow(page)
  await page.screenshot({ path: testInfo.outputPath('composer-local-turn-narrow.png'), fullPage: true })

  await page.getByRole('button', { name: 'Fork session' }).click()
  const dialog = page.getByRole('dialog', { name: 'Fork session' })
  await expect(dialog).toBeVisible()
  await expect(dialog.getByRole('textbox', { name: 'Session name' })).toHaveValue('Local composer example · Fork')
  await expect(dialog.getByRole('alert')).toContainText('The inherited Environment is offline.')
  await expect(dialog.getByRole('button', { name: 'Target space' })).toHaveCount(0)
  await expect(dialog.getByRole('button', { name: 'Environment' })).toBeEnabled()
  await dialog.getByRole('button', { name: 'Directory type' }).click()
  await page.getByRole('option', { name: 'Use existing directory' }).click()
  await expect(dialog.getByRole('combobox', { name: 'Working directory' })).toBeDisabled()
  await expect(dialog.getByRole('button', { name: 'Create' })).toBeDisabled()
  await page.setViewportSize({ width: 1440, height: 1000 })
  await expectNoHorizontalOverflow(page)
  await page.screenshot({ path: testInfo.outputPath('composer-local-fork-desktop.png'), fullPage: true })

  await dialog.getByRole('button', { name: 'Environment' }).click()
  await page.getByRole('option', { name: 'Target environment' }).click()
  await expect(dialog.getByRole('alert')).toHaveCount(0)
  await expect(dialog.getByRole('button', { name: 'Environment' })).toContainText('Target environment')
  await expect(dialog.getByRole('combobox', { name: 'Working directory' })).toHaveValue('')
  await expect(dialog.getByRole('button', { name: 'Create' })).toBeDisabled()
  await dialog.getByRole('combobox', { name: 'Working directory' }).fill(TARGET_CWD + '/')
  await page.setViewportSize({ width: 390, height: 844 })
  await expectNoHorizontalOverflow(page)
  await page.screenshot({ path: testInfo.outputPath('composer-local-fork-narrow.png'), fullPage: true })

  await dialog.getByRole('button', { name: 'Create' }).click()
  await expect(dialog).toHaveCount(0)
  expect(forkRequests).toHaveLength(1)
  expect(forkRequests[0]).toEqual({
    spaceId: SOURCE_SPACE_ID,
    body: {
      sourceSessionId: LOCAL_COMPOSER_SESSION_ID,
      sourceThreadId: THREAD_ID,
      turnEndEntryId: LOCAL_COMPOSER_TURN_END_ID,
      title: 'Local composer example · Fork',
      environmentId: LOCAL_COMPOSER_TARGET_ENVIRONMENT_ID,
      workspaceMode: 'EXISTING',
      cwd: TARGET_CWD,
    },
  })
  expect(unhandledRequests).toEqual([])
  expect(sentRealtimeDelta).toBe(true)
})

test('shows an accessible permission error dismiss button at desktop and mobile sizes', async ({ page }, testInfo) => {
  await page.setViewportSize({ width: 1440, height: 900 })
  await page.goto(`${HARNESS_URL}?permission-error`)
  const permissionError = page.getByRole('alert').filter({ hasText: 'Permission could not be changed.' })
  const dismissError = permissionError.getByRole('button', { name: 'Dismiss error' })
  await expect(dismissError).toBeVisible()
  await expect(dismissError).toHaveClass(/icon-button/)
  const desktopDismissBounds = await dismissError.boundingBox()
  expect(desktopDismissBounds?.width).toBeGreaterThanOrEqual(44)
  expect(desktopDismissBounds?.height).toBeGreaterThanOrEqual(44)
  await page.screenshot({ path: testInfo.outputPath('thread-status-footer-permission-error-1440x900.png') })

  await page.setViewportSize({ width: 390, height: 844 })
  const mobileDismissBounds = await dismissError.boundingBox()
  expect(mobileDismissBounds?.width).toBeGreaterThanOrEqual(44)
  expect(mobileDismissBounds?.height).toBeGreaterThanOrEqual(44)
  await page.screenshot({ path: testInfo.outputPath('thread-status-footer-permission-error-390x844.png') })
  await dismissError.click()
  await expect(permissionError).toHaveCount(0)
})

async function expectNoHorizontalOverflow(page: import('@playwright/test').Page): Promise<void> {
  const dimensions = await page.evaluate(() => ({
    viewportWidth: window.innerWidth,
    documentWidth: document.documentElement.scrollWidth,
  }))
  expect(dimensions.documentWidth, `document overflow at viewport ${dimensions.viewportWidth}px`).toBeLessThanOrEqual(
    dimensions.viewportWidth,
  )
}
