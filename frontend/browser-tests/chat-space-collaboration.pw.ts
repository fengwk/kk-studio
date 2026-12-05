import { expect, test, type Page } from './fixture'
import type { BrowserContext, TestInfo } from '@playwright/test'
import { routeApplicationEvents } from './application-events-mux'

const HARNESS = '/browser-tests/chat-space-collaboration-harness.html'
const SPACE_ID = 'f1000000-0000-4000-8000-000000000001'
const OWNER_ID = 'f2000000-0000-4000-8000-000000000001'
const MEMBER_ID = 'f2000000-0000-4000-8000-000000000002'
const OWNER_ENVIRONMENT_ID = 'f3000000-0000-4000-8000-000000000001'
const MEMBER_ENVIRONMENT_ID = 'f3000000-0000-4000-8000-000000000002'
const GROUP_ID = 'f4000000-0000-4000-8000-000000000001'
const ITEM_ID = 'f4000000-0000-4000-8000-000000000002'
const SESSION_ID = 'f4000000-0000-4000-8000-000000000003'
const SPACE_TITLE = 'Research room'
const OWNER_USERNAME = 'alex'
const MEMBER_USERNAME = 'sam'
const OWNER_ENVIRONMENT = 'Alex workstation'
const MEMBER_ENVIRONMENT = 'Sam workstation'

type Account = { id: string; username: string }
type Member = { userId: string; username: string; role: 'OWNER' | 'MEMBER' }
type CollaborationState = {
  invited: boolean
  shared: boolean
  movedSession: boolean
  subscribers: Array<{ resource: Record<string, string>; send: (frame: unknown) => void }>
}

function notifySubscribers(state: CollaborationState, kind: string, id?: string) {
  for (const subscriber of state.subscribers) {
    const resource = subscriber.resource
    if (resource.kind !== kind || (id != null && resource.id !== id)) continue
    subscriber.send({ type: 'event', resource, name: 'changed', data: {} })
  }
}

async function mockAccount(context: BrowserContext, account: Account, state: CollaborationState) {
  await routeApplicationEvents(context, (frame, send) => {
    if (frame.type === 'subscribe' && frame.resource && typeof frame.resource === 'object') {
      const resource = frame.resource as Record<string, string>
      state.subscribers.push({ resource, send })
      send({ type: 'subscribed', resource, cursor: '0' })
    }
  })

  await context.route('**/api/**', async route => {
    const request = route.request()
    const url = new URL(request.url())
    const method = request.method()
    const path = url.pathname

    if (path === '/api/auth/me' && method === 'GET') {
      await route.fulfill({ json: { ...account, role: 'USER' } })
      return
    }
    if (path === '/api/chat-spaces' && method === 'GET') {
      const spaces = account.id === OWNER_ID || state.invited
        ? [{ id: SPACE_ID, title: SPACE_TITLE, version: '1', treeVersion: state.movedSession ? '2' : '1', archivedAt: null }]
        : []
      await route.fulfill({ json: spaces })
      return
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/tree` && method === 'GET') {
      await route.fulfill({ json: { treeVersion: state.movedSession ? '2' : '1',
        groups: [{ id: GROUP_ID, name: 'Projects', position: 0 }],
        items: [{ id: ITEM_ID, groupId: state.movedSession ? null : GROUP_ID, position: 0, kind: 'SESSION',
          harnessSessionId: SESSION_ID, environmentId: OWNER_ENVIRONMENT_ID, cwd: '/work/research', createdByUserId: OWNER_ID }],
      } })
      return
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/items/${ITEM_ID}/position` && method === 'PUT') {
      expect(request.postDataJSON()).toEqual({ groupId: null, position: 0, expectedTreeVersion: '1' })
      state.movedSession = true
      await route.fulfill({ json: { treeVersion: '2' } })
      notifySubscribers(state, 'chat-space', SPACE_ID)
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
      const environments = account.id === OWNER_ID
        ? [{ id: OWNER_ENVIRONMENT_ID, name: OWNER_ENVIRONMENT, ownerId: OWNER_ID, online: true }]
        : [
            { id: MEMBER_ENVIRONMENT_ID, name: MEMBER_ENVIRONMENT, ownerId: MEMBER_ID, online: true },
            ...(state.shared ? [{ id: OWNER_ENVIRONMENT_ID, name: OWNER_ENVIRONMENT, ownerId: OWNER_ID, online: true }] : []),
          ]
      await route.fulfill({ json: environments })
      return
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/environments/${OWNER_ENVIRONMENT_ID}` && method === 'PUT') {
      state.shared = true
      await route.fulfill({ status: 204 })
      notifySubscribers(state, 'chat-space', SPACE_ID)
      return
    }
    if (path === `/api/platform/environment-summaries` && method === 'GET') {
      const environmentId = account.id === OWNER_ID ? OWNER_ENVIRONMENT_ID : MEMBER_ENVIRONMENT_ID
      const name = account.id === OWNER_ID ? OWNER_ENVIRONMENT : MEMBER_ENVIRONMENT
      await route.fulfill({ json: [{ id: environmentId, name, ready: true, status: 'READY', capabilities: [] }] })
      return
    }
    if (path === '/api/platform/agent-summaries' && method === 'GET') {
      await route.fulfill({ json: [] })
      return
    }
    if (path === `/api/chat-spaces/${SPACE_ID}/agents` && method === 'GET') {
      await route.fulfill({ json: [] })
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

test('invites a member, shares an environment, and enforces member permissions across accounts', async ({ browser }, testInfo) => {
  const state: CollaborationState = { invited: false, shared: false, movedSession: false, subscribers: [] }
  const ownerContext = await browser.newContext({ viewport: { width: 1440, height: 960 } })
  const memberContext = await browser.newContext({ viewport: { width: 1440, height: 960 } })
  try {
    await mockAccount(ownerContext, { id: OWNER_ID, username: OWNER_USERNAME }, state)
    await mockAccount(memberContext, { id: MEMBER_ID, username: MEMBER_USERNAME }, state)

    const ownerPage = await ownerContext.newPage()
    await ownerPage.goto(`${HARNESS}?workspace=${SPACE_ID}`)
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

    const memberPage = await memberContext.newPage()
    await memberPage.goto(`${HARNESS}?workspace=${SPACE_ID}`)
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
    await expect(memberPage.getByText(OWNER_ENVIRONMENT, { exact: true })).toHaveCount(0)

    await ownerPage.bringToFront()
    await ownerPage.getByRole('tab', { name: 'Environments' }).click()
    await ownerPage.getByRole('button', { name: `Actions for ${OWNER_ENVIRONMENT}` }).click()
    await ownerPage.getByRole('menuitem', { name: 'Share' }).click()
    const shareConfirmation = ownerPage.getByRole('alertdialog', { name: `Share ${OWNER_ENVIRONMENT}?` })
    await expect(shareConfirmation).toBeVisible()
    await capture(ownerPage, testInfo, 'desktop-share-environment-confirmation.png')
    await shareConfirmation.getByRole('button', { name: 'Share', exact: true }).click()

    await expect(shareConfirmation).toBeHidden()
    await memberPage.bringToFront()
    const sharedEnvironment = memberPage.getByText(OWNER_ENVIRONMENT, { exact: true })
    await expect(sharedEnvironment).toBeVisible()
    await expect(memberPage.getByText('Shared', { exact: true })).toBeVisible()
    await expect(sharedEnvironment.locator('..').getByText('Online', { exact: true })).toBeVisible()
    await expect(memberPage.getByRole('button', { name: `Actions for ${OWNER_ENVIRONMENT}` })).toHaveCount(0)

    await memberPage.setViewportSize({ width: 390, height: 844 })
    await memberPage.getByRole('button', { name: 'Open sidebar' }).click()
    await expect(sharedEnvironment).toBeVisible()
    await capture(memberPage, testInfo, 'narrow-member-shared-environment.png')
  } finally {
    await ownerContext.close()
    await memberContext.close()
  }
})
