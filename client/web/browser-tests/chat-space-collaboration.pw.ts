import { expect, test, type Page } from './fixture'
import type { BrowserContext, Locator, TestInfo } from '@playwright/test'
import { routeApplicationEvents } from './application-events-mux'
import type { ChatSpaceEnvironmentDTO } from '@/shared/api/generated/contracts'
import { testChatSpaceEnvironment } from '@/test-support/environment-test-fixtures'

import { checks, identity, locales } from './workbench-review/checks'

const HARNESS = '/browser-tests/chat-space-collaboration-harness.html'
const SPACE_ID = '4043309056000000001'
const OWNER_ID = '4060086272000000001'
const MEMBER_ID = '4060086272000000002'
const OWNER_ENVIRONMENT_ID = '4076863488000000001'
const MEMBER_ENVIRONMENT_ID = '4076863488000000002'
const OWNER_AGENT_ID = '4143972352000000002'
const MEMBER_AGENT_ID = '4143972352000000001'
const OWNER_AGENT = 'Alex helper'
const MEMBER_AGENT = 'Sam helper'
const GROUP_ID = '4093640704000000001'
const SESSION_ID = '4093640704000000003'
const SPACE_TITLE = 'Research room'
const OWNER_USERNAME = 'alex'
const MEMBER_USERNAME = 'sam'
const OWNER_ENVIRONMENT = 'Alex workstation'
const MEMBER_ENVIRONMENT = 'Sam workstation'

type Account = { id: string; username: string }
type Member = { userId: string; username: string; role: 'OWNER' | 'MEMBER' }
type CollaborationState = {
  archivedAt?: number
  invited: boolean
  shared: boolean
  agentShared: boolean
  ownerAgentShared?: boolean
  agentShareFailures?: number
  agentRequests: Array<{ method: string; path: string }>
  movedSession: boolean
  emptyDirectory: boolean
  emptyEnvironments: boolean
  emptyAgents?: boolean
  analysisCompleted?: boolean
  snapshotReadFailures: number
  shareFailures: number
  subscribers: Array<{ resource: Record<string, string>; subscriptionId: unknown; send: (frame: unknown) => void }>
}

function notifySubscribers(state: CollaborationState, kind: string, id?: string) {
  for (const subscriber of state.subscribers) {
    const resource = subscriber.resource
    if (resource.kind !== kind || (id != null && resource.id !== id)) continue
    subscriber.send({ type: 'event', resource, name: 'changed', data: {} })
  }
}

function treeSnapshot(state: CollaborationState) {
  return {
    groups: state.emptyDirectory ? [] : [{ id: GROUP_ID, parentId: null, name: 'Projects', position: 0 }],
    sessions: state.emptyDirectory ? [] : [{ id: SESSION_ID, groupId: state.movedSession ? null : GROUP_ID, position: 0, title: '', workspaceMode: 'EXISTING', threads: [],
      environmentId: OWNER_ENVIRONMENT_ID, cwd: '/work/research', createdByUserId: OWNER_ID }],
  }
}

function requestTreeSnapshot(state: CollaborationState) {
  const resource = { kind: 'chat-space-tree', id: SPACE_ID }
  for (const subscriber of state.subscribers) {
    if (subscriber.resource.kind === resource.kind && subscriber.resource.id === resource.id) {
      subscriber.send({ type: 'snapshot-ref', resource, subscriptionId: subscriber.subscriptionId })
    }
  }
}

function publishTreeDelta(state: CollaborationState) {
  const snapshot = treeSnapshot(state)
  for (const subscriber of state.subscribers) {
    if (subscriber.resource.kind !== 'chat-space-tree' || subscriber.resource.id !== SPACE_ID) continue
    subscriber.send({ type: 'event', resource: subscriber.resource, name: 'delta', subscriptionId: subscriber.subscriptionId, data: {
      groups: [], sessions: snapshot.sessions, removedGroupIds: [], removedSessionIds: [],
    } })
  }
}

async function mockAccount(context: BrowserContext, account: Account, state: CollaborationState) {
  await routeApplicationEvents(context, (frame, send) => {
    if (frame.type === 'subscribe' && frame.resource && typeof frame.resource === 'object') {
      const resource = frame.resource as Record<string, string>
      state.subscribers.push({ resource, send, subscriptionId: frame.subscriptionId })
      if (resource.kind === 'chat-space-tree') {
        const snapshot = treeSnapshot(state)
        send({ type: 'subscribed', resource, subscriptionId: frame.subscriptionId })
        send({ type: 'event', resource, name: 'snapshot', subscriptionId: frame.subscriptionId, data: snapshot })
      } else {
        send({ type: 'subscribed', resource, cursor: '0' })
      }
    }
  })

  await context.route('**/api/**', async route => {
    const request = route.request()
    const url = new URL(request.url())
    const method = request.method()
    const path = url.pathname

    if (path === '/api/auth/deployment') return route.fulfill({ json: { deploymentId: 'abc00000-0000-4000-8000-000000000001' } })
    if (path === '/api/auth/me' && method === 'GET') {
      await route.fulfill({ json: { ...account, role: 'USER' } })
      return
    }
    if (path === '/api/chat-spaces' && method === 'GET') {
      const spaces = account.id === OWNER_ID || state.invited
        ? [{ id: SPACE_ID, title: SPACE_TITLE, version: '1', archivedAt: state.archivedAt ?? null }]
        : []
      await route.fulfill({ json: spaces })
      return
    }
    if (path.endsWith('/workspace-capability') && method === 'GET') {
      await route.fulfill({ json: { available: true } })
      return
    }
    if (/\/threads\/[^/]+\/workspace$/.test(path) && method === 'GET') {
      await route.fulfill({ json: { mode: 'EXISTING', cwd: '/work/research', commit: null, unavailableReason: null, rebuildable: false } })
      return
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/tree` && method === 'GET') {
      if (state.snapshotReadFailures > 0) {
        state.snapshotReadFailures--
        await route.fulfill({ status: 503, contentType: 'application/problem+json', json: { status: 503, detail: 'Snapshot unavailable' } })
      } else {
        await route.fulfill({ json: treeSnapshot(state) })
      }
      return
    }
    if (path === '/api/harness/actor-threads' && method === 'GET') {
      await route.fulfill({ json: [
          { threadId: '4110417920000000001', name: 'Running analysis', status: state.analysisCompleted ? 'IDLE' : 'RUNNING', currentActorId: null, chatSpaceId: SPACE_ID, chatSpaceName: SPACE_TITLE, updatedAt: 1767225600000, lastExecution: state.analysisCompleted ? { turnStartEntryId: '3841982464000000001', endEntryId: '3858759680000000001', outcome: 'COMPLETED', endedAt: 1767225600000 } : null },
          { threadId: '4110417920000000002', name: 'Failed run', status: 'IDLE', currentActorId: null, chatSpaceId: SPACE_ID, chatSpaceName: SPACE_TITLE, updatedAt: 1767222000000, lastExecution: { turnStartEntryId: '3841982464000000002', endEntryId: '3858759680000000002', outcome: 'FAILED', endedAt: 1767222000000 } },
          { threadId: '4110417920000000003', name: 'Completed run', status: 'IDLE', currentActorId: null, chatSpaceId: SPACE_ID, chatSpaceName: SPACE_TITLE, updatedAt: 1767218400000, lastExecution: { turnStartEntryId: '3841982464000000003', endEntryId: '3858759680000000003', outcome: 'COMPLETED', endedAt: 1767218400000 } },
        ] })
      return
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/sessions/${SESSION_ID}/position` && method === 'PUT') {
      expect(request.postDataJSON()).toEqual({ groupId: null, expectedGroupId: GROUP_ID })
      state.movedSession = true
      await route.fulfill({ status: 204 })
      notifySubscribers(state, 'chat-space', SPACE_ID)
      publishTreeDelta(state)
      return
    }
    if (path === '/api/platform/environments' && method === 'GET') {
      await route.fulfill({ json: [] })
      return
    }
    if (path === '/api/schedules' && method === 'GET') {
      await route.fulfill({ json: [] })
      return
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/members` && method === 'GET') {
      const members: Member[] = [
        { userId: OWNER_ID, username: OWNER_USERNAME, role: 'OWNER' },
        ...(state.invited ? [{ userId: MEMBER_ID, username: MEMBER_USERNAME, role: 'MEMBER' as const }] : []),
      ]
      await route.fulfill({ json: members })
      return
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/user-directory` && method === 'GET') {
      await route.fulfill({ json: [{ id: MEMBER_ID, username: MEMBER_USERNAME }] })
      return
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/members/${MEMBER_ID}` && method === 'PUT') {
      state.invited = true
      await route.fulfill({ status: 204 })
      notifySubscribers(state, 'chat-spaces')
      notifySubscribers(state, 'chat-space', SPACE_ID)
      return
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/environments` && method === 'GET') {
      const environments: ChatSpaceEnvironmentDTO[] = state.emptyEnvironments ? [] : account.id === OWNER_ID
        ? [testChatSpaceEnvironment({ id: OWNER_ENVIRONMENT_ID, name: OWNER_ENVIRONMENT, ownerId: OWNER_ID })]
        : [
            testChatSpaceEnvironment({ id: MEMBER_ENVIRONMENT_ID, name: MEMBER_ENVIRONMENT, ownerId: MEMBER_ID }),
            ...(state.shared ? [testChatSpaceEnvironment({ id: OWNER_ENVIRONMENT_ID, name: OWNER_ENVIRONMENT, ownerId: OWNER_ID, sharedInSpace: true })] : []),
          ]
      await route.fulfill({ json: environments })
      return
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/environments/${OWNER_ENVIRONMENT_ID}` && method === 'PUT') {
      if (state.shareFailures > 0) {
        state.shareFailures--
        await route.fulfill({ status: 503, contentType: 'application/problem+json', json: { status: 503, detail: 'Share unavailable' } })
        return
      }
      state.shared = true
      await route.fulfill({ status: 204 })
      notifySubscribers(state, 'chat-space', SPACE_ID)
      return
    }
    if (method === 'GET' && ['/api/platform/models', '/api/platform/providers', '/api/platform/tools'].includes(path)) {
      await route.fulfill({ json: [] })
      return
    }
    if (path === '/api/platform/agents' && method === 'GET') {
      const agents = account.id === MEMBER_ID
        ? [{ id: MEMBER_AGENT_ID, name: MEMBER_AGENT, driver: 'builtin', tools: [], skillIds: [], useProjectSkills: false, allowDelegation: false, subagentIds: [], launchArgs: [],
          archived: false, sharedSpaceCount: state.agentShared ? 1 : 0, version: '1', createdAt: 1, updatedAt: 1 }]
        : []
      await route.fulfill({ json: agents })
      return
    }
    if (path === '/api/harness/interactions' && method === 'GET') {
      await route.fulfill({ json: { items: [], nextCursor: null, freshnessAt: null } })
      return
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/agents` && method === 'GET') {
      const agents = state.emptyAgents ? [] : [
        ...(account.id === OWNER_ID
          ? [{ id: OWNER_AGENT_ID, name: OWNER_AGENT, driver: 'builtin', ownerId: OWNER_ID, sharedInSpace: state.ownerAgentShared ?? false }]
          : [{ id: MEMBER_AGENT_ID, name: MEMBER_AGENT, driver: 'builtin', ownerId: MEMBER_ID, sharedInSpace: state.agentShared }]),
        ...(account.id === OWNER_ID && state.agentShared
          ? [{ id: MEMBER_AGENT_ID, name: MEMBER_AGENT, driver: 'builtin', ownerId: MEMBER_ID, sharedInSpace: true }]
          : account.id === MEMBER_ID && state.ownerAgentShared
            ? [{ id: OWNER_AGENT_ID, name: OWNER_AGENT, driver: 'builtin', ownerId: OWNER_ID, sharedInSpace: true }]
            : []),
      ]
      await route.fulfill({ json: agents })
      return
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/agents/${MEMBER_AGENT_ID}` && (method === 'PUT' || method === 'DELETE')) {
      expect(account.id).toBe(MEMBER_ID)
      state.agentRequests.push({ method, path })
      state.agentShared = method === 'PUT'
      await route.fulfill({ status: 204 })
      notifySubscribers(state, 'chat-space', SPACE_ID)
      return
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/agents/${OWNER_AGENT_ID}` && (method === 'PUT' || method === 'DELETE')) {
      expect(account.id).toBe(OWNER_ID)
      state.agentRequests.push({ method, path })
      if (method === 'PUT' && (state.agentShareFailures ?? 0) > 0) {
        state.agentShareFailures = (state.agentShareFailures ?? 0) - 1
        await route.fulfill({ status: 503, contentType: 'application/problem+json', json: { status: 503, detail: 'Agent share unavailable' } })
        return
      }
      state.ownerAgentShared = method === 'PUT'
      await route.fulfill({ status: 204 })
      notifySubscribers(state, 'chat-space', SPACE_ID)
      return
    }

    await route.fulfill({
      status: 404,
      contentType: 'application/problem+json',
      json: { status: 404, detail: `Unhandled browser-test API request: ${method} ${path}` },
    })
  })
}

async function openSpaceMembers(page: Page) {
  await page.getByRole('button', { name: SPACE_TITLE }).click()
  await page.getByRole('menuitem', { name: 'Space members' }).click()
  return page.getByRole('dialog', { name: 'Space members' })
}

async function capture(page: Page, testInfo: TestInfo, file: string) {
  await page.screenshot({ path: testInfo.outputPath(file), fullPage: true })
}

/** The Schedules create action fills the panel's content width. */
function spansSchedulePanel(button: Locator) {
  return button.evaluate(el => {
    const panel = el.closest('section')!
    const style = getComputedStyle(panel)
    const width = panel.clientWidth - parseFloat(style.paddingInlineStart) - parseFloat(style.paddingInlineEnd)
    return Math.abs(el.getBoundingClientRect().width - width) < 1
  })
}

test('opens an archived space with searchable read-only directory and personal schedules', async ({ page, context }) => {
  await mockAccount(context, { id: OWNER_ID, username: OWNER_USERNAME }, {
    archivedAt: 1767225600000, invited: false, shared: false, agentShared: false, agentRequests: [], movedSession: false,
    emptyDirectory: false, emptyEnvironments: false, snapshotReadFailures: 0, shareFailures: 0, subscribers: [],
  })
  await page.goto(`${HARNESS}?space=${SPACE_ID}`)
  const session = page.getByRole('treeitem', { name: '/work/research' })
  await expect(session).toHaveAttribute('draggable', 'false')
  await expect(page.getByRole('button', { name: 'New item' })).toHaveCount(0)
  await session.press('F2')
  await expect(page.getByRole('dialog')).toHaveCount(0)
  await page.getByRole('searchbox').fill('research')
  await expect(session).toBeVisible()
  await page.getByRole('tab', { name: 'Schedules' }).click()
  await expect(page.getByText('No schedules yet')).toBeVisible()
  await expect(page.getByRole('button', { name: 'Create schedule' })).toBeEnabled()
  await page.getByRole('tab', { name: 'Environments' }).click()
  for (const name of [OWNER_ENVIRONMENT, OWNER_AGENT]) {
    await expect(page.getByText(name, { exact: true })).toBeVisible()
    await expect(page.getByRole('button', { name: `Actions for ${name}` })).toHaveCount(0)
  }
})

test('keeps a Chinese composition in the directory rename dialog during live updates', async ({ page, context }) => {
  const state: CollaborationState = {
    invited: false, shared: false, agentShared: false, agentRequests: [], movedSession: false,
    emptyDirectory: false, emptyEnvironments: false, snapshotReadFailures: 0, shareFailures: 0, subscribers: [],
  }
  await mockAccount(context, { id: OWNER_ID, username: OWNER_USERNAME }, state)
  await page.goto(`${HARNESS}?space=${SPACE_ID}`)
  await page.getByRole('treeitem', { name: '/work/research' }).press('F2')
  const dialog = page.getByRole('dialog', { name: 'Rename /work/research' })
  const input = dialog.getByRole('textbox', { name: 'Name' })
  const original = await input.elementHandle()
  const cdp = await context.newCDPSession(page)
  const subscriber = state.subscribers.find(item => item.resource.kind === 'chat-space-tree')!
  const initial = treeSnapshot(state)
  const publish = (groups: typeof initial.groups, sessions: typeof initial.sessions) => subscriber.send({
    type: 'event', resource: subscriber.resource, name: 'delta', subscriptionId: subscriber.subscriptionId,
    data: { groups, sessions, removedGroupIds: [], removedSessionIds: sessions.length ? [] : [SESSION_ID] },
  })

  await cdp.send('Input.imeSetComposition', { text: '中文草稿', selectionStart: 1, selectionEnd: 3 })
  await expect(input).toHaveValue('中文草稿')
  publish([{ ...initial.groups[0]!, name: 'Updated projects' }], initial.sessions)
  await expect(page.getByRole('treeitem', { name: 'Updated projects' })).toBeVisible()
  await expect(input).toBeFocused()
  expect(await original.evaluate(el => {
    const input = el as HTMLInputElement
    return [input === document.activeElement, input.selectionStart, input.selectionEnd]
  })).toEqual([true, 1, 3])
  await expect(dialog.getByRole('alert')).toHaveCount(0)

  publish(initial.groups, [{ ...initial.sessions[0]!, title: 'Remote title' }])
  await expect(dialog.getByRole('alert')).toContainText('Remote title')
  await expect(input).toBeFocused()
  await cdp.send('Input.insertText', { text: '中文草稿' })
  await expect(input).toHaveValue('中文草稿')
  await expect(dialog.getByRole('button', { name: 'Save' })).toBeDisabled()
  await dialog.getByRole('button', { name: 'Keep my draft' }).click()
  await expect(dialog.getByRole('button', { name: 'Save' })).toBeEnabled()

  publish(initial.groups, [])
  await expect(dialog.getByRole('alert')).toContainText('You can still copy your draft')
  await expect(input).not.toBeEditable()
  await expect(input).toHaveValue('中文草稿')
  await expect(input).toBeFocused()
  await expect(dialog.getByRole('button', { name: 'Save' })).toBeDisabled()
})

test('commits a native directory drag after an unrelated live update', async ({ page, context }) => {
  const state: CollaborationState = {
    invited: false, shared: false, agentShared: false, agentRequests: [], movedSession: false,
    emptyDirectory: false, emptyEnvironments: false, snapshotReadFailures: 0, shareFailures: 0, subscribers: [],
  }
  await mockAccount(context, { id: OWNER_ID, username: OWNER_USERNAME }, state)
  const positionPath = `/api/chat-spaces/${SPACE_ID}/sessions/${SESSION_ID}/position`
  await page.route(`**${positionPath}`, route => route.fulfill({ status: 204 }))
  await page.goto(`${HARNESS}?space=${SPACE_ID}`)
  const source = page.getByRole('treeitem', { name: '/work/research' })
  const box = (await source.boundingBox())!
  await page.mouse.move(box.x + 35, box.y + box.height / 2)
  await page.mouse.down()
  await page.mouse.move(box.x + 50, box.y + box.height / 2, { steps: 4 })
  const target = page.locator('[data-tree-root-drop]')
  await expect(target).toBeVisible()
  const root = (await target.boundingBox())!
  await page.mouse.move(root.x + 40, root.y + root.height / 2, { steps: 5 })
  await expect(target).toHaveAttribute('data-tree-drop', 'into')

  const subscriber = state.subscribers.find(item => item.resource.kind === 'chat-space-tree')!
  const initial = treeSnapshot(state)
  subscriber.send({ type: 'event', resource: subscriber.resource, name: 'delta', subscriptionId: subscriber.subscriptionId, data: {
    removedGroupIds: [], removedSessionIds: [],
    ...initial, groups: [{ ...initial.groups[0]!, name: 'Updated projects' }],
  } })
  await expect(page.getByRole('treeitem', { name: 'Updated projects' })).toBeVisible()
  await expect(target).toHaveAttribute('data-tree-drop', 'into')
  const request = page.waitForRequest(candidate => candidate.method() === 'PUT' && candidate.url().endsWith(positionPath))
  await page.mouse.up()
  expect((await request).postDataJSON()).toEqual({ groupId: null, expectedGroupId: GROUP_ID })
})

test('restores to root or a folder and confirms the permanent deletion scope', async ({ page, context }) => {
  const state: CollaborationState = {
    invited: false, shared: false, agentShared: false, agentRequests: [], movedSession: false,
    emptyDirectory: false, emptyEnvironments: false, snapshotReadFailures: 0, shareFailures: 0, subscribers: [],
  }
  await mockAccount(context, { id: OWNER_ID, username: OWNER_USERNAME }, state)
  const confirmation = '10000000-0000-4000-8000-000000000001'
  const items = ['11', '12', '13'].map((sessionId, position) => ({ sessionId, title: `Removed ${sessionId}`, position }))
  const path = `/api/chat-spaces/${SPACE_ID}/trash`
  await page.route(`**${path}**`, async route => {
    const request = route.request()
    if (request.method() === 'GET') return route.fulfill({ json: items })
    const { pathname } = new URL(request.url())
    if (pathname.endsWith('/delete-confirmation')) return route.fulfill({ json: {
      confirmation, sessions: [{ id: '13', title: 'Removed 13' }, { id: '14', title: 'Child' }],
      threads: [{ id: '20', sessionId: '13', rootId: '20', headId: '21' }],
    } })
    const item = items.shift()!
    if (request.method() === 'DELETE') {
      expect(pathname).toBe(`${path}/13`)
      expect(request.headers()['trash-confirmation']).toBe(confirmation)
    } else {
      expect(pathname).toBe(`${path}/${item.sessionId}/restore`)
      expect(request.postDataJSON()).toEqual({ parentId: item.sessionId === '11' ? null : GROUP_ID })
    }
    await route.fulfill({ status: 204 })
  })
  await page.goto(`${HARNESS}?space=${SPACE_ID}`)
  await page.getByRole('button', { name: SPACE_TITLE }).click()
  await page.getByRole('menuitem', { name: 'Trash' }).click()
  const dialog = page.getByRole('dialog', { name: 'Trash' })
  await dialog.getByRole('button', { name: 'Restore', exact: true }).first().click()
  await expect(dialog.getByText('Removed 11')).toHaveCount(0)
  await dialog.getByRole('button', { name: 'Restore to' }).click()
  await page.getByRole('option', { name: 'Projects' }).click()
  await dialog.getByRole('button', { name: 'Restore', exact: true }).first().click()
  await expect(dialog.getByText('Removed 12')).toHaveCount(0)
  await dialog.getByRole('button', { name: 'Delete permanently' }).click()
  const scope = page.getByRole('alertdialog')
  await expect(scope).toContainText('Child')
  expect(items).toHaveLength(1)
  await scope.getByRole('button', { name: 'Delete permanently' }).click()
  await expect(dialog).toContainText('Trash is empty')
})

test('opens the archive confirmation and returns focus on Escape', async ({ page, context }) => {
  const state: CollaborationState = { invited: false, shared: false, agentShared: false, agentRequests: [], movedSession: false,
    emptyDirectory: false, emptyEnvironments: false, snapshotReadFailures: 0, shareFailures: 0, subscribers: [] }
  await mockAccount(context, { id: OWNER_ID, username: OWNER_USERNAME }, state)
  await page.goto(`${HARNESS}?space=${SPACE_ID}`)
  const members = await openSpaceMembers(page)
  const archive = members.getByRole('button', { name: 'Archive space' })
  await archive.click()
  const confirm = page.getByRole('alertdialog', { name: 'Archive space' })
  await expect(confirm.getByText('The space moves to Archived.')).toBeVisible()
  await expect(confirm.getByRole('button', { name: 'Archive space' })).toBeEnabled()
  await expect(confirm.getByRole('button', { name: 'Cancel' })).toBeFocused()
  await page.keyboard.press('Escape')
  await expect(confirm).toHaveCount(0)
  await expect(archive).toBeFocused()
})

test('shows the mock Status view on desktop and narrow layouts', async ({ browser }, testInfo) => {
  const state: CollaborationState = { invited: false, shared: false, agentShared: false, agentRequests: [], movedSession: false, emptyDirectory: false, emptyEnvironments: false,
    snapshotReadFailures: 0, shareFailures: 0, subscribers: [] }
  const context = await browser.newContext({ viewport: { width: 1440, height: 960 } })
  try {
    await mockAccount(context, { id: OWNER_ID, username: OWNER_USERNAME }, state)
    const page = await context.newPage()
    await page.goto(`${HARNESS}?space=${SPACE_ID}`)
    await expect(page.getByRole('button', { name: SPACE_TITLE })).toBeVisible()
    await page.getByRole('tab', { name: 'Status' }).click()
    await expect(page.getByRole('region', { name: 'Status' })).toBeVisible()
    await expect.poll(() => state.subscribers.some(({ resource }) => resource.kind === 'actor-threads')).toBe(true)
    await expect(page.getByRole('button', { name: /Running analysis/ })).toBeVisible()
    await expect(page.getByRole('button', { name: /Failed run/ })).toBeVisible()
    await expect(page.getByRole('button', { name: /Completed run/ })).toBeVisible()
    await page.screenshot({ path: testInfo.outputPath('chat-space-status-desktop.png'), fullPage: true })
    const status = page.getByRole('region', { name: 'Status' })
    await expect(status.getByRole('button', { name: 'Refresh status' })).toHaveCount(0)
    state.analysisCompleted = true
    notifySubscribers(state, 'actor-threads')
    const completeSection = status.locator('section').filter({ has: page.getByRole('heading', { name: 'Completed' }) })
    await expect(completeSection.getByRole('button', { name: /Running analysis/ })).toBeVisible()
    // Every group starts expanded and the expanded groups share the panel height equally.
    const heights = await status.locator('.chat-space-section').evaluateAll(sections => sections.map(section => section.getBoundingClientRect().height))
    expect(heights).toHaveLength(4)
    for (const height of heights) expect(Math.abs(height - heights[0]!)).toBeLessThanOrEqual(1)

    for (const name of ['Running', 'Completed', 'Failed']) await status.getByRole('button', { name, exact: true }).click()
    const failed = status.getByRole('button', { name: 'Failed', exact: true })
    const atBottom = async () => {
      const panel = (await status.boundingBox())!
      const bar = (await failed.boundingBox())!
      expect(Math.abs(panel.y + panel.height - bar.y - bar.height)).toBeLessThanOrEqual(1)
    }
    await atBottom()

    await page.setViewportSize({ width: 390, height: 844 })
    await page.getByRole('button', { name: 'Open sidebar' }).click()
    await expect(page.getByRole('region', { name: 'Status' })).toBeVisible()
    await atBottom()
    const waiting = status.getByRole('button', { name: 'Waiting for me', exact: true })
    await waiting.click()
    const panelTop = (await status.boundingBox())!.y
    expect(Math.abs((await waiting.boundingBox())!.y - panelTop)).toBeLessThanOrEqual(1)
    await waiting.click()
    await page.screenshot({ path: testInfo.outputPath('chat-space-status-narrow.png'), fullPage: true })
  } finally {
    await context.close()
  }
})

for (const locale of locales) {
  test('workbench review navigation ' + locale, identity('navigation', locale), async ({ page, context }, info) => {
    const mobile = locale === 'zh-CN'
    await page.setViewportSize(mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 })
    await mockAccount(context, { id: OWNER_ID, username: OWNER_USERNAME }, {
      invited: false, shared: false, agentShared: false, agentRequests: [], movedSession: false,
      emptyDirectory: true, emptyEnvironments: true, snapshotReadFailures: 0, shareFailures: 0, subscribers: [],
    })
    await page.goto(HARNESS + '?space=' + SPACE_ID + '&locale=' + locale)
    const review = await checks(page, info, 'navigation')
    if (mobile) await page.getByRole('button', { name: /打开侧栏|Open sidebar/ }).click()
    const tabs = page.getByRole('tablist').getByRole('tab')
    await review.checkpoint('tabs', async () => {
      await expect(tabs).toHaveCount(4)
      const resize = page.getByRole('separator')
      for (const width of mobile ? [0] : [264, 328, 424, 440]) {
        if (!mobile) {
          const max = Number(await resize.getAttribute('aria-valuemax'))
          let current = Number(await resize.getAttribute('aria-valuenow'))
          const target = `sidebar target=${width}, max=${max}`
          expect(max, target).toBeGreaterThanOrEqual(width)
          const steps = Math.ceil((width - current) / 16)
          for (let i = 0; i < steps && current < width; i++) {
            await resize.press('ArrowRight')
            const next = Number(await resize.getAttribute('aria-valuenow'))
            expect(next, target).toBeGreaterThan(current)
            current = next
          }
          expect(current, target).toBeGreaterThanOrEqual(width)
        }
        const actual = await tabs.first().evaluate(el => el.closest('aside')!.clientWidth)
        const shown = await tabs.evaluateAll(items => items.filter(item => item.querySelector('span > span')!.clientWidth > 1).length)
        expect(shown).toBe(actual <= 288 ? 0 : actual <= 432 ? 1 : 4)
        for (const tab of await tabs.all()) {
          await expect(tab).toHaveAccessibleName(/.+/)
          await expect(tab.locator('svg')).toBeVisible()
          expect(await tab.evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true)
        }
      }
    })
    await page.getByRole('tab', { name: mobile ? '环境' : 'Environments' }).click()
    await expect(page.getByRole('heading', { name: mobile ? '环境' : 'Environments', exact: true })).toBeVisible()
    await expect(page.getByRole('heading', { name: mobile ? 'Agent' : 'Agents', exact: true })).toBeVisible()
    await page.getByRole('tab', { name: mobile ? '定时任务' : 'Schedules' }).click()
    await review.checkpoint('schedule', async () => {
      const button = page.getByRole('tabpanel').getByRole('button', { name: mobile ? '创建定时任务' : 'Create schedule' })
      expect(await spansSchedulePanel(button)).toBe(true)
      await button.click()
      await expect(page.getByRole('dialog').locator('button[type=submit]')).toBeInViewport()
    })
  })
}

test('shows empty directory, environment, and agent guidance', async ({ browser }, testInfo) => {
  const state: CollaborationState = { invited: false, shared: false, agentShared: false, agentRequests: [], movedSession: false, emptyDirectory: true, emptyEnvironments: true, emptyAgents: true,
    snapshotReadFailures: 0, shareFailures: 0, subscribers: [] }
  const context = await browser.newContext({ viewport: { width: 1440, height: 960 } })
  try {
    await mockAccount(context, { id: OWNER_ID, username: OWNER_USERNAME }, state)
    const page = await context.newPage()
    await page.goto(`${HARNESS}?space=${SPACE_ID}`)
    await expect(page.getByRole('button', { name: SPACE_TITLE })).toBeVisible()
    await expect(page.getByText('Empty directory', { exact: true })).toBeVisible()
    const directory = page.getByRole('tabpanel', { name: 'Directory' })
    const search = directory.getByRole('searchbox', { name: 'Search directory' })
    const add = directory.getByRole('button', { name: 'New item' })
    await expect(search).toBeVisible()
    await expect(add).toHaveAttribute('aria-expanded', 'false')
    await capture(page, testInfo, 'chat-space-empty-directory.png')

    const resize = page.getByRole('separator', { name: 'Resize sidebar' })
    for (let i = 0; i < 14; i++) await resize.press('ArrowRight')
    const sidebarTabs = page.getByRole('tablist', { name: 'Space sidebar' })
    await expect(sidebarTabs.getByRole('tab')).toHaveCount(4)
    for (const tab of await sidebarTabs.getByRole('tab').all()) {
      await expect(tab.locator('svg')).toBeVisible()
      expect(await tab.locator('.chat-space-tab-label > span').evaluate(label => label.clientWidth)).toBeGreaterThan(1)
    }
    await resize.dblclick()
    for (let i = 0; i < 4; i++) await resize.press('ArrowLeft')
    await expect(resize).toHaveAttribute('aria-valuenow', '200')
    await page.emulateMedia({ reducedMotion: 'reduce' })
    await add.click()
    await expect(directory.getByRole('menu')).toHaveCSS('animation-name', 'none')
    await expect(directory.getByRole('menuitem', { name: 'New session' })).toBeFocused()
    const actions = directory.getByRole('menuitem')
    await expect(actions).toHaveText(['New session', 'New folder'])
    for (const action of await actions.all()) {
      await expect(action.locator('svg')).toBeVisible()
    }
    const menu = await directory.getByRole('menu').boundingBox()
    const panel = await directory.boundingBox()
    expect(menu!.x).toBeGreaterThanOrEqual(panel!.x)
    expect(menu!.x + menu!.width).toBeLessThanOrEqual(panel!.x + panel!.width)
    await page.keyboard.press('Escape')
    await expect(add).toBeFocused()
    await add.click()
    await search.click()
    await expect(directory.getByRole('menu')).toHaveCount(0)
    const tabs = page.getByRole('tablist', { name: 'Space sidebar' })
    expect(await tabs.evaluate(el => el.scrollWidth <= el.clientWidth &&
      new Set(Array.from(el.children, tab => tab.getBoundingClientRect().top)).size === 1)).toBe(true)

    await page.getByRole('tab', { name: 'Environments' }).click()
    await expect(page.getByRole('heading', { name: 'Environments', exact: true })).toBeVisible()
    await expect(page.getByText('No environments in this space')).toBeVisible()
    await expect(page.getByRole('link', { name: 'Open environment settings' })).toHaveAttribute('href', '/settings/environments')
    await expect(page.getByRole('heading', { name: 'Agents', exact: true })).toBeVisible()
    await expect(page.getByText('No Agents in this space')).toBeVisible()
    await capture(page, testInfo, 'chat-space-empty-environments.png')

    await page.setViewportSize({ width: 390, height: 620 })
    await page.getByRole('button', { name: 'Open sidebar' }).click()
    const close = page.locator('.chat-space-mobile-close')
    const control = (await close.boundingBox())!
    const glyph = (await close.locator('svg').boundingBox())!
    expect(Math.min(control.width, control.height)).toBeGreaterThanOrEqual(44)
    expect(Math.abs(control.x + control.width / 2 - glyph.x - glyph.width / 2)).toBeLessThan(1)
    expect(Math.abs(control.y + control.height / 2 - glyph.y - glyph.height / 2)).toBeLessThan(1)
    await page.getByRole('tab', { name: 'Schedules' }).click()
    const schedules = page.getByRole('tabpanel', { name: 'Schedules' })
    await expect(schedules.getByText('No schedules yet')).toBeVisible()
    const create = schedules.getByRole('button', { name: 'Create schedule' })
    expect(await spansSchedulePanel(create)).toBe(true)
    expect((await create.boundingBox())!.height).toBeGreaterThanOrEqual(44)
    await create.click()
    const editor = page.getByRole('dialog', { name: 'Create schedule' })
    const submit = editor.getByRole('button', { name: 'Create schedule', exact: true })
    await expect(submit).toBeInViewport()
    await expect(editor).toHaveCSS('animation-name', 'none')
    await expect(submit).toHaveCSS('transition-duration', '0s')
    const body = editor.locator('.modal-body')
    expect(await body.evaluate(el => el.scrollHeight > el.clientHeight && el.scrollWidth <= el.clientWidth)).toBe(true)
    await body.evaluate(el => { el.scrollTop = el.scrollHeight })
    await expect(submit).toBeInViewport()
    await expect(editor.getByLabel('Catch-up window (minutes)')).toBeInViewport()
    await editor.getByRole('button', { name: 'Cancel' }).click()
    await expect(editor).toHaveCount(0)
    await expect(schedules).toBeVisible()
  } finally {
    await context.close()
  }
})

test('invites a member, shares an environment, and enforces member permissions across accounts', async ({ browser }, testInfo) => {
  const state: CollaborationState = { invited: false, shared: false, agentShared: false, ownerAgentShared: false, agentShareFailures: 1, agentRequests: [], movedSession: false, emptyDirectory: false, emptyEnvironments: false,
    snapshotReadFailures: 0, shareFailures: 1, subscribers: [] }
  const ownerContext = await browser.newContext({ viewport: { width: 1440, height: 960 } })
  const memberContext = await browser.newContext({ viewport: { width: 1440, height: 960 } })
  try {
    await mockAccount(ownerContext, { id: OWNER_ID, username: OWNER_USERNAME }, state)
    await mockAccount(memberContext, { id: MEMBER_ID, username: MEMBER_USERNAME }, state)

    const ownerPage = await ownerContext.newPage()
    await ownerPage.goto(`${HARNESS}?space=${SPACE_ID}`)
    await expect(ownerPage.getByRole('button', { name: SPACE_TITLE })).toBeVisible()

    const ownerMembers = await openSpaceMembers(ownerPage)
    await expect(ownerMembers.getByText(OWNER_USERNAME)).toBeVisible()
    await expect(ownerMembers.getByText('Owner', { exact: true })).toBeVisible()

    const accountSelect = ownerMembers.getByRole('button', { name: 'Choose account' })
    await accountSelect.click()
    await ownerPage.getByRole('option', { name: MEMBER_USERNAME }).click()
    await ownerMembers.getByRole('button', { name: 'Add member' }).click()
    await expect(ownerMembers.getByText(MEMBER_USERNAME)).toBeVisible()
    await expect(ownerMembers.getByText('Member', { exact: true })).toBeVisible()
    await expect(ownerMembers.getByRole('button', { name: `Remove ${MEMBER_USERNAME}` })).toBeEnabled()
    await capture(ownerPage, testInfo, 'desktop-space-members-owner.png')
    await expect(ownerMembers.getByText('There are no other accounts to add.')).toBeVisible()
    await capture(ownerPage, testInfo, 'desktop-space-members-no-accounts-to-add.png')
    await ownerMembers.getByRole('button', { name: 'Close' }).click()

    // Start a real Chromium drag before targeting the top-level drop zone, which appears during the drag.
    const session = ownerPage.getByRole('treeitem', { name: '/work/research' })
    await expect(session).toHaveAttribute('aria-level', '2')
    const row = (await session.boundingBox())!
    await ownerPage.mouse.move(row.x + 60, row.y + row.height / 2)
    await ownerPage.mouse.down()
    await ownerPage.mouse.move(row.x + 80, row.y + row.height / 2, { steps: 5 })
    const rootDrop = ownerPage.getByText('Move to top level')
    await expect(rootDrop).toBeVisible()
    await rootDrop.hover()
    await rootDrop.hover()
    await ownerPage.mouse.up()
    await expect(session).toHaveAttribute('aria-level', '1')

    state.snapshotReadFailures = 1
    requestTreeSnapshot(state)
    await expect(ownerPage.getByRole('alert').getByText('Could not load the latest space directory.')).toBeVisible()
    await capture(ownerPage, testInfo, 'chat-space-snapshot-retry.png')
    await ownerPage.getByRole('button', { name: 'Retry loading' }).click()
    await expect(ownerPage.getByRole('alert')).toHaveCount(0)
    await capture(ownerPage, testInfo, 'chat-space-snapshot-recovered.png')

    const memberPage = await memberContext.newPage()
    await memberPage.goto(`${HARNESS}?space=${SPACE_ID}`)
    await expect(memberPage.getByRole('button', { name: SPACE_TITLE })).toBeVisible()
    await expect(memberPage.getByRole('treeitem', { name: '/work/research' })).toHaveAttribute('aria-level', '1')
    const memberDialog = await openSpaceMembers(memberPage)
    await expect(memberDialog.getByText(OWNER_USERNAME)).toBeVisible()
    await expect(memberDialog.getByText(MEMBER_USERNAME)).toBeVisible()
    await expect(memberDialog.getByText('Owner', { exact: true })).toBeVisible()
    await expect(memberDialog.getByText('Member', { exact: true })).toBeVisible()
    await expect(memberDialog.getByRole('button', { name: 'Add member' })).toHaveCount(0)
    await expect(memberDialog.getByRole('button', { name: `Remove ${OWNER_USERNAME}` })).toHaveCount(0)
    await expect(memberDialog.getByRole('button', { name: `Remove ${MEMBER_USERNAME}` })).toHaveCount(0)
    await memberPage.keyboard.press('Escape')
    await memberPage.getByRole('tab', { name: 'Environments' }).click()
    await expect(memberPage.getByText(MEMBER_ENVIRONMENT, { exact: true })).toBeVisible()
    await expect(memberPage.getByText(MEMBER_AGENT, { exact: true })).toBeVisible()
    await expect(memberPage.getByRole('button', { name: `Actions for ${MEMBER_AGENT}` })).toBeVisible()
    await expect(memberPage.getByText(OWNER_ENVIRONMENT, { exact: true })).toHaveCount(0)

    await ownerPage.bringToFront()
    await ownerPage.getByRole('tab', { name: 'Environments' }).click()
    await ownerPage.getByRole('button', { name: `Actions for ${OWNER_ENVIRONMENT}` }).click()
    await ownerPage.getByRole('menuitem', { name: 'Share' }).click()
    const shareConfirmation = ownerPage.getByRole('alertdialog', { name: `Share ${OWNER_ENVIRONMENT}?` })
    await expect(shareConfirmation).toBeVisible()
    await capture(ownerPage, testInfo, 'desktop-share-environment-confirmation.png')
    await shareConfirmation.getByRole('button', { name: 'Share', exact: true }).click()
    await expect(shareConfirmation.getByRole('alert')).toBeVisible()
    await capture(ownerPage, testInfo, 'desktop-share-environment-error.png')
    await shareConfirmation.getByRole('button', { name: 'Share', exact: true }).click()

    await expect(shareConfirmation).toBeHidden()
    await memberPage.bringToFront()
    const sharedEnvironment = memberPage.getByText(OWNER_ENVIRONMENT, { exact: true })
    await expect(sharedEnvironment).toBeVisible()
    await expect(memberPage.getByText('Shared', { exact: true })).toBeVisible()
    await expect(memberPage.getByRole('listitem').filter({ has: sharedEnvironment }).getByText('Ready', { exact: true })).toBeVisible()
    await expect(memberPage.getByRole('button', { name: `Actions for ${OWNER_ENVIRONMENT}` })).toHaveCount(0)

    const ownerAgent = ownerPage.getByText(OWNER_AGENT, { exact: true })
    await expect(ownerAgent).toBeVisible()
    const ownerAgentRow = ownerPage.getByRole('listitem').filter({ has: ownerAgent })
    await expect(ownerAgentRow.getByText('Yours', { exact: true })).toBeVisible()
    await expect(ownerAgentRow.getByText('Not shared', { exact: true })).toBeVisible()
    const agentActions = ownerPage.getByRole('button', { name: `Actions for ${OWNER_AGENT}` })
    await expect(agentActions).toBeVisible()
    await agentActions.click()
    await ownerPage.getByRole('menuitem', { name: 'Share', exact: true }).click()
    const ownerAgentConfirmation = ownerPage.getByRole('alertdialog', { name: `Share ${OWNER_AGENT}?` })
    await expect(ownerAgentConfirmation.getByRole('button', { name: 'Cancel' })).toBeFocused()
    await capture(ownerPage, testInfo, 'desktop-share-agent-confirmation-owner.png')
    await ownerAgentConfirmation.getByRole('button', { name: 'Share', exact: true }).click()
    await expect(ownerAgentConfirmation.getByRole('alert')).toBeVisible()
    await capture(ownerPage, testInfo, 'desktop-share-agent-error.png')
    await ownerAgentConfirmation.getByRole('button', { name: 'Share', exact: true }).click()
    await expect(ownerAgentConfirmation).toBeHidden()
    await expect(ownerPage.getByRole('status')).toContainText(OWNER_AGENT)
    await expect(ownerAgentRow.getByText('Shared', { exact: true })).toBeVisible()

    await memberPage.bringToFront()
    await expect(memberPage.getByText(OWNER_AGENT, { exact: true })).toBeVisible()
    const sharedAgentRow = memberPage.getByRole('listitem').filter({ hasText: OWNER_AGENT })
    await expect(sharedAgentRow.getByText('Shared', { exact: true })).toBeVisible()
    await expect(memberPage.getByRole('button', { name: `Actions for ${OWNER_AGENT}` })).toHaveCount(0)
    expect(state.agentRequests.filter(({ path }) => path.endsWith(OWNER_AGENT_ID))).toEqual([
      { method: 'PUT', path: `/api/chat-spaces/${SPACE_ID}/agents/${OWNER_AGENT_ID}` },
      { method: 'PUT', path: `/api/chat-spaces/${SPACE_ID}/agents/${OWNER_AGENT_ID}` },
    ])

    await ownerPage.bringToFront()
    await agentActions.click()
    await ownerPage.getByRole('menuitem', { name: 'Stop sharing', exact: true }).click()
    await expect(ownerPage.getByRole('status')).toContainText(OWNER_AGENT)
    await expect(memberPage.getByText(OWNER_AGENT, { exact: true })).toHaveCount(0)
    await expect(ownerAgentRow.getByText('Not shared', { exact: true })).toBeVisible()
    expect(state.agentRequests.filter(({ path }) => path.endsWith(OWNER_AGENT_ID))).toEqual([
      { method: 'PUT', path: `/api/chat-spaces/${SPACE_ID}/agents/${OWNER_AGENT_ID}` },
      { method: 'PUT', path: `/api/chat-spaces/${SPACE_ID}/agents/${OWNER_AGENT_ID}` },
      { method: 'DELETE', path: `/api/chat-spaces/${SPACE_ID}/agents/${OWNER_AGENT_ID}` },
    ])

    await memberPage.bringToFront()
    await memberPage.getByRole('link', { name: 'Open Agent settings' }).click()
    const manage = memberPage.getByRole('button', { name: `Sharing: ${MEMBER_AGENT}`, exact: true })
    await manage.click()
    const agentConfirmation = memberPage.getByRole('alertdialog', { name: `Sharing: ${MEMBER_AGENT}` })
    await expect(agentConfirmation.getByRole('button', { name: 'Space', exact: true })).toHaveText(SPACE_TITLE)
    await expect(agentConfirmation.getByRole('button', { name: 'Cancel' })).toBeFocused()
    await expect(agentConfirmation).toHaveAccessibleDescription(/Builtin Agent.*Provider credentials.*quota.*cannot see its system prompt or model settings/)
    await capture(memberPage, testInfo, 'desktop-share-agent-confirmation-member.png')
    expect(state.agentRequests.filter(({ path }) => path.endsWith(MEMBER_AGENT_ID))).toEqual([])
    await agentConfirmation.getByRole('button', { name: 'Share', exact: true }).click()
    await expect(agentConfirmation).toBeHidden()
    await expect(ownerPage.getByText(MEMBER_AGENT, { exact: true })).toBeVisible()
    await expect(ownerPage.getByRole('button', { name: 'Stop sharing', exact: true })).toHaveCount(0)
    expect(state.agentRequests.filter(({ path }) => path.endsWith(MEMBER_AGENT_ID))).toEqual([{ method: 'PUT', path: `/api/chat-spaces/${SPACE_ID}/agents/${MEMBER_AGENT_ID}` }])
    await manage.click()
    await agentConfirmation.getByRole('button', { name: 'Stop sharing', exact: true }).click()
    await expect(agentConfirmation).toBeHidden()
    await expect(ownerPage.getByText(MEMBER_AGENT, { exact: true })).toHaveCount(0)
    await memberPage.getByRole('button', { name: 'Back', exact: true }).click()
    await memberPage.getByRole('tab', { name: 'Environments' }).click()
    expect(state.agentRequests.filter(({ path }) => path.endsWith(MEMBER_AGENT_ID))).toEqual([
      { method: 'PUT', path: `/api/chat-spaces/${SPACE_ID}/agents/${MEMBER_AGENT_ID}` },
      { method: 'DELETE', path: `/api/chat-spaces/${SPACE_ID}/agents/${MEMBER_AGENT_ID}` },
    ])

    await memberPage.setViewportSize({ width: 390, height: 844 })
    await memberPage.getByRole('button', { name: 'Open sidebar' }).click()
    await expect(sharedEnvironment).toBeVisible()
    await capture(memberPage, testInfo, 'narrow-member-shared-environment.png')
  } finally {
    await ownerContext.close()
    await memberContext.close()
  }
})

// Optional directory for reviewing the rendered states; unset in regular runs.
const sharingShotsDir = process.env.KK_SHARING_SHOTS_DIR
const sharingCopy = {
  'zh-CN': { sidebar: '打开侧栏', environments: '环境', actions: `${OWNER_AGENT}的操作`, share: '共享', title: `共享 ${OWNER_AGENT}？`, hint: '包括未共享到此空间的环境',
    cancel: '取消', retry: '重试', directory: '目录', newItem: '新建目录项', newSession: '新建会话', cwd: '工作目录',
    directoryFailed: '无法浏览此目录。请确认宿主在线、Daemon 为最新版本，并检查目录读取权限。' },
  'en-US': { sidebar: 'Open sidebar', environments: 'Environments', actions: `Actions for ${OWNER_AGENT}`, share: 'Share', title: `Share ${OWNER_AGENT}?`, hint: 'including environments not shared in this space',
    cancel: 'Cancel', retry: 'Retry', directory: 'Directory', newItem: 'New item', newSession: 'New session', cwd: 'Working directory',
    directoryFailed: 'Cannot browse this folder. Check that the host is online, the Daemon is up to date and you can read the folder.' },
} as const

for (const locale of ['zh-CN', 'en-US'] as const) for (const width of [1440, 390]) {
  test(`warns about skill installation when sharing from the space list ${locale} ${width}`, async ({ page, context }) => {
    const text = sharingCopy[locale]
    await mockAccount(context, { id: OWNER_ID, username: OWNER_USERNAME }, { invited: false, shared: false, agentShared: false,
      agentRequests: [], movedSession: false, emptyDirectory: false, emptyEnvironments: false, snapshotReadFailures: 0, shareFailures: 0, subscribers: [] })
    await context.route('**/api/platform/agents', route => route.fulfill({ json: [{ id: OWNER_AGENT_ID, name: OWNER_AGENT,
      driver: 'builtin', tools: [], skillIds: ['skill'], useProjectSkills: false, allowDelegation: false, subagentIds: [], launchArgs: [],
      sharedSpaceCount: 0, version: '1', createdAt: 1, updatedAt: 1 }] }))
    await page.setViewportSize({ width, height: 844 })
    await page.goto(`${HARNESS}?space=${SPACE_ID}&locale=${locale}`)
    if (width === 390) await page.getByRole('button', { name: text.sidebar }).click()
    await page.getByRole('tab', { name: text.environments }).click()
    await page.getByRole('button', { name: text.actions }).click()
    await page.getByRole('menuitem', { name: text.share, exact: true }).click()
    const dialog = page.getByRole('alertdialog', { name: text.title })
    await expect(dialog).toContainText(text.hint)
    await expect(dialog.getByRole('button', { name: text.share, exact: true })).toBeEnabled()
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width)
    if (sharingShotsDir) await page.screenshot({ path: `${sharingShotsDir}/space-sharing-${locale}-${width}.png`, animations: 'disabled' })

    // A host that cannot list folders is explained without pinning a Daemon version.
    await dialog.getByRole('button', { name: text.cancel }).click()
    await context.route('**/directories', route => route.fulfill({ status: 503, contentType: 'application/problem+json', json: { status: 503 } }))
    await page.getByRole('tab', { name: text.directory }).click()
    await page.getByRole('button', { name: text.newItem }).click()
    await page.getByRole('menuitem', { name: text.newSession }).click()
    const creation = page.getByRole('dialog', { name: text.newSession })
    await creation.getByRole('button', { name: locale === 'zh-CN' ? '目录方式' : 'Directory type' }).click()
    await page.getByRole('option', { name: locale === 'zh-CN' ? '使用已有目录' : 'Use existing directory' }).click()
    await creation.getByRole('combobox', { name: text.cwd }).click()
    const failure = creation.getByRole('alert').filter({ hasText: text.directoryFailed })
    await expect(failure).toBeVisible()
    // The explanation takes the remaining width; the action label stays on one line.
    expect(await failure.getByRole('button', { name: text.retry }).evaluate(button => {
      const label = document.createRange()
      label.selectNodeContents(button)
      return new Set([...label.getClientRects()].map(rect => Math.round(rect.top))).size
    })).toBe(1)
    if (sharingShotsDir) await page.screenshot({ path: `${sharingShotsDir}/directory-failed-${locale}-${width}.png`, animations: 'disabled' })
  })
}
