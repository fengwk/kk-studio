import { expect, test, type Page } from './fixture'
import { APPLICATION_EVENTS_WEBSOCKET_URL, createApplicationEventsMuxPeer } from './application-events-mux'
import type { ChatSpaceEnvironmentDTO, EnvironmentSummaryDTO } from '@/shared/api/generated/contracts'
import { ideSessionStorageKey } from '@/features/environment/ide/ide-session-state'
import { startIdeTestServer, type IdeTestServer } from './ide-origin-server'
import { testChatSpaceEnvironment } from '@/test-support/environment-test-fixtures'

const URL = '/browser-tests/ide-pane-harness.html'
const ENV_1 = 'a1000000-0000-4000-8000-000000000001'
const ENV_2 = 'a1000000-0000-4000-8000-000000000002'
const NODE = 'e1000000-0000-4000-8000-000000000001'
const DAEMON = 'd1000000-0000-4000-8000-000000000001'
const CHAT_SPACE_ID = '10000000-0000-4000-8000-000000000001'
const OTHER_VIEW = 'c9000000-0000-4000-8000-000000000099'
const CLOSING_VIEW = 'c8000000-0000-4000-8000-000000000088'
const ideTestServers: IdeTestServer[] = []

test.afterEach(async () => {
  await Promise.all(ideTestServers.splice(0).map(server => server.close()))
})

interface InventoryItem {
  viewId: string
  directoryName: string | null
  state: 'OPEN' | 'CLOSING'
  releaseDeferred: boolean
}

async function setupInventoryHarness(page: Page, options: {
  failReconnectOpen?: boolean
} = {}) {
  const views = new Map<string, Record<string, unknown>>()
  const inventoryByEnv = new Map<string, InventoryItem[]>([
    [
      ENV_1,
      [
        { viewId: OTHER_VIEW, directoryName: null, state: 'OPEN', releaseDeferred: true },
        { viewId: CLOSING_VIEW, directoryName: 'draining-app', state: 'CLOSING', releaseDeferred: false },
      ],
    ],
    [
      ENV_2,
      [
        { viewId: 'c7000000-0000-4000-8000-000000000077', directoryName: 'remote-repo', state: 'OPEN', releaseDeferred: false },
      ],
    ],
  ])
  const inventoryRequests: string[] = []
  const preReads: string[] = []
  const sessionProbes: string[] = []
  const protocolSequence: string[] = []
  const openRequests: Array<{
    viewId: string
    action: string
    claimId: string
    intentRevision: string
    pendingClaim?: string
    pendingIntentRevision?: string
    connectionId: string
    chatSpaceId?: string
  }> = []
  const closeRequests: Array<{ viewId: string; discard: boolean }> = []
  const mobileLayoutRequests: string[] = []
  let failReconnect = Boolean(options.failReconnectOpen)
  let epoch = 10
  let connections = 0
  let usage: Record<string, unknown>[] = []
  let pendingIntents = new Map<
    string,
    { viewId: string; claimId: string; intentRevision: string; raw: Record<string, unknown> }
  >()
  const ideServer = await startIdeTestServer((url, method) => {
    if (url.pathname.endsWith('/__ide/session') && method === 'GET') {
      sessionProbes.push(url.pathname)
      const now = 1_700_000_000_000
      return { contentType: 'application/json', body: JSON.stringify({ serverTime: now, expiresAt: now + 12 * 3600_000 }) }
    }
    if (url.pathname.includes('/__ide/bootstrap')) {
      const viewId = url.pathname.split('/')[3]!
      const view = views.get(viewId)!
      const readyPayload = JSON.stringify({ type: 'kk-studio.ide.workbench-ready', viewId, bindingEpoch: view.bindingEpoch })
      const studioOrigin = JSON.stringify(ideServer.studioOrigin)
      return {
        contentType: 'text/html; charset=utf-8',
        body: `<!doctype html><html><body><textarea aria-label="Editor"># Ready</textarea><script>parent.postMessage(${readyPayload}, ${studioOrigin});</script></body></html>`,
      }
    }
    return { status: 404, body: '' }
  })
  ideTestServers.push(ideServer)

  await page.routeWebSocket(APPLICATION_EVENTS_WEBSOCKET_URL, (socket) => {
    const connectionId = `f1000000-0000-4000-8000-${String(++connections).padStart(12, '0')}`
    pendingIntents = new Map()
    createApplicationEventsMuxPeer(socket, (message, send) => {
      if (message.type === 'subscribe') {
        send({ type: 'subscribed', resource: message.resource, cursor: '0' })
      } else if (message.type === 'ide-use') {
        usage = Array.isArray(message.views) ? message.views : []
        const nextPending = new Map<
          string,
          { viewId: string; claimId: string; intentRevision: string; raw: Record<string, unknown> }
        >()
        const intents: Array<{ viewId: string; claimId: string; intentRevision: string }> = []
        for (const item of usage) {
          if (typeof item.action === 'string') {
            const viewId = String(item.viewId)
            const claimId = String(item.claimId)
            const prev = pendingIntents.get(viewId)
            const same = prev != null && JSON.stringify(prev.raw) === JSON.stringify(item)
            const intentRevision = same ? prev.intentRevision : String(message.revision)
            nextPending.set(viewId, { viewId, claimId, intentRevision, raw: item })
            intents.push({ viewId, claimId, intentRevision })
            if (!same) {
              protocolSequence.push(`ws-ack:${item.action}:${viewId}`)
            }
          }
        }
        pendingIntents = nextPending
        send({ type: 'ide-use-accepted', revision: message.revision, intents })
      }
    }, { eventNodeId: NODE, connectionId })
  })

  await page.route('**/api/**', async (route) => {
    const request = route.request()
    const url = new globalThis.URL(request.url())
    if (url.pathname === `/api/chat-spaces/${CHAT_SPACE_ID}/environments`) {
      const environments: ChatSpaceEnvironmentDTO[] = [
        testChatSpaceEnvironment({ id: ENV_1, name: 'local-node', ownerId: 'u-harness' }),
        testChatSpaceEnvironment({ id: ENV_2, name: 'remote-node', ownerId: 'u-harness' }),
      ]
      await route.fulfill({ json: environments })
      return
    }
    if (url.pathname === '/api/platform/environment-summaries') {
      await route.fulfill({
        json: [
          { id: ENV_1, name: 'local-node', ready: true, status: 'READY', capabilities: [] },
          { id: ENV_2, name: 'remote-node', ready: true, status: 'READY', capabilities: [] },
        ] satisfies EnvironmentSummaryDTO[],
      })
      return
    }

    const envMatch = /^\/api\/ide\/environments\/([^/]+)\/views$/.exec(url.pathname)
    if (envMatch && request.method() === 'GET') {
      const envId = envMatch[1]!
      inventoryRequests.push(envId)
      await route.fulfill({ json: inventoryByEnv.get(envId) ?? [] })
      return
    }

    const viewReadMatch = /^\/api\/ide\/environments\/([^/]+)\/views\/([^/]+)$/.exec(url.pathname)
    if (viewReadMatch && request.method() === 'GET') {
      preReads.push(url.pathname)
      await route.fulfill({
        status: 500,
        contentType: 'application/problem+json',
        json: { status: 500, detail: 'unexpected pre-GET' },
      })
      return
    }

    if (viewReadMatch && request.method() === 'PUT') {
      const envId = viewReadMatch[1]!
      const viewId = viewReadMatch[2]!
      const body = request.postDataJSON() as Record<string, unknown>
      const action = String(body.action)
      const storedPending = await page.evaluate(([key, targetViewId]) => {
        const pending = JSON.parse(sessionStorage.getItem(key) ?? '{}').recoveryByView?.[targetViewId]?.pending
        return { claimId: pending?.claimId, intentRevision: pending?.intentRevision }
      }, [ideSessionStorageKey('u-harness'), viewId] as const)

      openRequests.push({
        viewId,
        action,
        claimId: String(body.claimId),
        intentRevision: String(body.intentRevision),
        pendingClaim: storedPending.claimId,
        pendingIntentRevision: storedPending.intentRevision,
        connectionId: String(body.connectionId),
        ...(body.chatSpaceId == null ? {} : { chatSpaceId: String(body.chatSpaceId) }),
      })
      protocolSequence.push(`put:${action}:${viewId}`)

      const admitted = usage.find((item) => (
        item.environmentId === envId
        && item.viewId === viewId
        && item.claimId === body.claimId
        && item.action === action
      ))
      const recordedIntent = pendingIntents.get(viewId)
      if (
        !admitted
        || !recordedIntent
        || recordedIntent.claimId !== body.claimId
        || recordedIntent.intentRevision !== body.intentRevision
      ) {
        await route.fulfill({
          status: 409,
          contentType: 'application/problem+json',
          json: { status: 409, reason: 'STALE_BINDING' },
        })
        return
      }

      if (action === 'resume' && failReconnect) {
        failReconnect = false
        await route.fulfill({
          status: 503,
          contentType: 'application/problem+json',
          json: { status: 503, reason: 'IDE_CONTROL_UNAVAILABLE', detail: 'Daemon busy' },
        })
        return
      }

      const existing = views.get(viewId)
      if (
        action === 'resume'
        && (existing == null
          || existing.daemonInstanceId !== body.expectedDaemonInstanceId
          || existing.bindingEpoch !== body.expectedBindingEpoch)
      ) {
        await route.fulfill({
          status: 409,
          contentType: 'application/problem+json',
          json: { status: 409, reason: 'STALE_BINDING' },
        })
        return
      }

      const bindingEpoch = String(++epoch)
      const view = {
        viewId,
        environmentId: envId,
        daemonInstanceId: DAEMON,
        daemonPublicKey: null,
        p2p: null,
        bindingEpoch,
        browserSessionId: body.browserSessionId,
        eventNodeId: body.eventNodeId,
        connectionId: body.connectionId,
        claimId: body.claimId,
        directory: existing?.directory ?? '/srv/projects/repo-alpha',
        workspacePath: `/srv/kk-studio/ide/${envId}/${viewId}.code-workspace`,
        state: 'OPEN',
        requiresResume: false,
        entryUrl: `${ideServer.origin}/ide/${envId}/${viewId}/__ide/bootstrap?token=${viewId}-${bindingEpoch}`,
        entryExpiresAt: Date.now() + 30_000,
      }
      views.set(viewId, view)
      const envItems = inventoryByEnv.get(envId) ?? []
      if (!envItems.some((item) => item.viewId === viewId)) {
        envItems.unshift({ viewId, directoryName: 'repo-alpha', state: 'OPEN', releaseDeferred: false })
        inventoryByEnv.set(envId, envItems)
      }
      await route.fulfill({ json: view })
      return
    }

    const closeMatch = /^\/api\/ide\/environments\/([^/]+)\/views\/([^/]+)\/close$/.exec(url.pathname)
    if (closeMatch && request.method() === 'POST') {
      const envId = closeMatch[1]!
      const viewId = closeMatch[2]!
      const body = request.postDataJSON() as {
        bindingEpoch?: string
        expectedDaemonInstanceId?: string
        discard: boolean
      }
      const existing = views.get(viewId)
      if (
        existing != null
        && (body.expectedDaemonInstanceId !== existing.daemonInstanceId
          || body.bindingEpoch !== existing.bindingEpoch)
      ) {
        await route.fulfill({
          status: 409,
          contentType: 'application/problem+json',
          json: { status: 409, reason: 'STALE_BINDING' },
        })
        return
      }
      closeRequests.push({ viewId, discard: body.discard })
      views.delete(viewId)
      const envItems = (inventoryByEnv.get(envId) ?? []).filter((item) => item.viewId !== viewId)
      inventoryByEnv.set(envId, envItems)
      await route.fulfill({ status: 204 })
      return
    }

    if (url.pathname.endsWith('/apply-mobile-layout')) {
      mobileLayoutRequests.push(url.pathname)
      await route.fulfill({ status: 204 })
      return
    }

    await route.fulfill({ status: 404 })
  })

  return {
    inventoryRequests,
    preReads,
    sessionProbes,
    protocolSequence,
    openRequests,
    closeRequests,
    mobileLayoutRequests,
  }
}

test('reads inventory lazily on open, isolates other-tab views, and supports normal close and environment switching', async ({ page }) => {
  const mock = await setupInventoryHarness(page)
  await page.goto(URL)

  await expect(page.getByRole('button', { name: '在 local-node 打开 VS Code' })).toBeVisible()
  expect(mock.inventoryRequests).toEqual([])

  await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).click()
  const frame = page.getByTestId('ide-iframe')
  await expect(frame).toHaveAttribute('data-loaded', 'true')
  await expect(frame).toHaveAttribute('data-ready', 'true')
  await expect(frame.contentFrame().getByRole('textbox', { name: 'Editor' })).toBeVisible()
  const currentViewId = mock.openRequests[0]!.viewId
  expect(mock.inventoryRequests).toEqual([])
  expect(mock.preReads).toEqual([])
  expect(mock.protocolSequence).toEqual([
    `ws-ack:create:${currentViewId}`,
    `put:create:${currentViewId}`,
  ])
  expect(mock.openRequests[0]!.pendingClaim).toBe(mock.openRequests[0]!.claimId)
  expect(mock.openRequests[0]!.pendingIntentRevision).toBe(mock.openRequests[0]!.intentRevision)
  expect(mock.openRequests[0]!.chatSpaceId).toBe(CHAT_SPACE_ID)
  expect(mock.sessionProbes).toHaveLength(1)

  await page.getByRole('button', { name: 'IDE 窗口' }).click()
  const dialog = page.getByRole('dialog', { name: 'IDE 窗口' })
  await expect(dialog).toBeVisible()
  expect(mock.inventoryRequests).toEqual([ENV_1])
  expect(mock.openRequests).toHaveLength(1)

  const currentItem = dialog.locator(`[data-view-id="${currentViewId}"]`)
  await expect(currentItem).toContainText('repo-alpha')
  await expect(currentItem).toContainText('已打开')
  await expect(currentItem).toContainText('当前标签页')

  const otherItem = dialog.locator(`[data-view-id="${OTHER_VIEW}"]`)
  await expect(otherItem).toContainText('未打开目录')
  await expect(otherItem).toContainText('保留草稿')
  await expect(otherItem).toContainText('其他标签页')
  await expect(otherItem).toContainText('当前标签页无连接证明，请回到原标签页操作。')
  await expect(otherItem.getByRole('button')).toHaveCount(0)

  const closingItem = dialog.locator(`[data-view-id="${CLOSING_VIEW}"]`)
  await expect(closingItem).toContainText('draining-app')
  await expect(closingItem).toContainText('关闭中')
  await expect(closingItem.getByRole('button')).toHaveCount(0)

  await currentItem.getByRole('button', { name: '正常关闭' }).click()
  await expect.poll(() => mock.closeRequests.length).toBe(1)
  expect(mock.closeRequests[0]).toEqual({ viewId: currentViewId, discard: false })
  await expect(currentItem).toHaveCount(0)
  expect(mock.inventoryRequests).toEqual([ENV_1, ENV_1])

  // Switch environment using shared Select inside the Dialog
  await dialog.getByRole('button', { name: '选择环境' }).click()
  await page.getByRole('option', { name: 'remote-node' }).click()
  await expect(dialog.getByText('remote-repo')).toBeVisible()
  expect(mock.inventoryRequests).toEqual([ENV_1, ENV_1, ENV_2])

  await page.keyboard.press('Escape')
  await expect(dialog).toHaveCount(0)
})

test('supports retry and resume for current-tab views and preserves touch targets on 390px viewport', async ({ page }) => {
  const mock = await setupInventoryHarness(page, { failReconnectOpen: true })
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto(URL)

  const trigger = page.getByRole('button', { name: 'IDE 窗口' })
  await expect(trigger).toBeVisible()
  const triggerBox = await trigger.boundingBox()
  expect(triggerBox?.height).toBeGreaterThanOrEqual(44)

  // Open view first so it exists on server and in current tab
  await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).click()
  const frame = page.getByTestId('ide-iframe')
  await expect(frame).toHaveAttribute('data-loaded', 'true')
  await expect(frame).toHaveAttribute('data-ready', 'true')
  await expect(frame.contentFrame().getByRole('textbox', { name: 'Editor' })).toBeVisible()
  const viewId = mock.openRequests[0]!.viewId

  // Reconnect triggers resume which fails with IDE_CONTROL_UNAVAILABLE -> error state in current tab
  await page.getByTestId('reconnect').click()
  await expect(page.getByTestId('ide-error-banner')).toContainText('Daemon busy')

  await trigger.click()
  const dialog = page.getByRole('dialog', { name: 'IDE 窗口' })
  const currentItem = dialog.locator(`[data-view-id="${viewId}"]`)
  await expect(currentItem).toContainText('Daemon busy')

  // Retry from the inventory dialog succeeds without creating a replacement viewId
  await currentItem.getByRole('button', { name: '对账' }).click()
  await expect.poll(() => mock.openRequests.length).toBe(3)
  expect(mock.openRequests.map((item) => [item.viewId, item.action])).toEqual([
    [viewId, 'create'],
    [viewId, 'resume'],
    [viewId, 'resume'],
  ])
  for (const open of mock.openRequests) {
    expect(open.pendingClaim).toBe(open.claimId)
    expect(open.pendingIntentRevision).toBe(open.intentRevision)
  }
  expect(mock.preReads).toEqual([])
  expect(mock.protocolSequence).toEqual([
    `ws-ack:create:${viewId}`,
    `put:create:${viewId}`,
    `ws-ack:resume:${viewId}`,
    `put:resume:${viewId}`,
    `put:resume:${viewId}`,
  ])
  await expect(currentItem.getByRole('button', { name: '对账' })).toHaveCount(0)

  // Resume places/focuses the existing viewId without creating a replacement viewId
  await currentItem.getByRole('button', { name: '恢复' }).click()
  await expect(dialog).toHaveCount(0)
  await expect(page.locator(`[data-ide-view="${viewId}"]`)).toBeVisible()
  await expect(frame).toHaveAttribute('data-ready', 'true')
  expect(mock.openRequests).toHaveLength(3)
  expect(mock.preReads).toEqual([])
})
