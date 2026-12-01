import { expect, test, type Page } from './fixture'
import type { EnvironmentSummaryDTO } from '@/shared/api/generated/contracts'

const URL = '/browser-tests/ide-pane-harness.html'
const ENV_1 = 'a1000000-0000-4000-8000-000000000001'
const ENV_2 = 'a1000000-0000-4000-8000-000000000002'
const NODE = 'e1000000-0000-4000-8000-000000000001'
const DAEMON = 'd1000000-0000-4000-8000-000000000001'
const OTHER_VIEW = 'c9000000-0000-4000-8000-000000000099'
const CLOSING_VIEW = 'c8000000-0000-4000-8000-000000000088'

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
  const openRequests: Array<{ viewId: string; mode: string }> = []
  const closeRequests: Array<{ viewId: string; discard: boolean }> = []
  let failReconnect = Boolean(options.failReconnectOpen)
  let revision = 100
  let epoch = 10
  let connections = 0
  let usage: Record<string, unknown>[] = []

  await page.routeWebSocket(/\/ws\/events$/, (socket) => {
    const connectionId = `f1000000-0000-4000-8000-${String(++connections).padStart(12, '0')}`
    let connected = false
    socket.onMessage((raw) => {
      const message = JSON.parse(String(raw))
      if (!connected) {
        connected = true
        socket.send(JSON.stringify({
          type: 'connected',
          eventNodeId: NODE,
          connectionId,
          heartbeatIntervalMillis: '20000',
        }))
      }
      if (message.type === 'subscribe') {
        socket.send(JSON.stringify({ type: 'subscribed', resource: message.resource, cursor: '0' }))
      } else if (message.type === 'ide-use') {
        usage = message.views
        socket.send(JSON.stringify({ type: 'ide-use-accepted', revision: message.revision }))
      }
    })
  })

  await page.route('**/api/**', async (route) => {
    const request = route.request()
    const url = new globalThis.URL(request.url())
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

    if (envMatch && request.method() === 'POST') {
      const envId = envMatch[1]!
      const body = request.postDataJSON()
      const viewId = String(body.viewId)
      openRequests.push({ viewId, mode: body.mode })
      if (body.mode === 'resume' && failReconnect) {
        failReconnect = false
        await route.fulfill({
          status: 503,
          contentType: 'application/problem+json',
          json: { status: 503, reason: 'IDE_CONTROL_UNAVAILABLE', detail: 'Daemon busy' },
        })
        return
      }
      if (!usage.some((item) => item.environmentId === envId && item.viewId === viewId && item.claimId === body.claimId)) {
        await route.fulfill({ status: 409, json: { reason: 'STALE_BINDING' } })
        return
      }
      const bindingEpoch = String(++epoch)
      const existing = views.get(viewId)
      const view = {
        viewId,
        environmentId: envId,
        daemonInstanceId: DAEMON,
        bindingEpoch,
        browserSessionId: body.browserSessionId,
        eventNodeId: body.eventNodeId,
        connectionId: body.connectionId,
        claimId: body.claimId,
        directory: existing?.directory ?? '/srv/projects/repo-alpha',
        workspacePath: `/srv/kk-studio/ide/${envId}/${viewId}.code-workspace`,
        state: 'OPEN',
        entryUrl: `/ide/${envId}/${viewId}/__ide/bootstrap?token=${viewId}-${bindingEpoch}`,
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

    const viewReadMatch = /^\/api\/ide\/environments\/([^/]+)\/views\/([^/]+)$/.exec(url.pathname)
    if (viewReadMatch && request.method() === 'GET') {
      const viewId = viewReadMatch[2]!
      const view = views.get(viewId)
      await route.fulfill({
        json: {
          daemonInstanceId: DAEMON,
          revision: String(++revision),
          view: view ? { ...view, entryUrl: null } : null,
        },
      })
      return
    }

    const closeMatch = /^\/api\/ide\/environments\/([^/]+)\/views\/([^/]+)\/close$/.exec(url.pathname)
    if (closeMatch && request.method() === 'POST') {
      const envId = closeMatch[1]!
      const viewId = closeMatch[2]!
      const { discard } = request.postDataJSON() as { discard: boolean }
      closeRequests.push({ viewId, discard })
      views.delete(viewId)
      const envItems = (inventoryByEnv.get(envId) ?? []).filter((item) => item.viewId !== viewId)
      inventoryByEnv.set(envId, envItems)
      await route.fulfill({ status: 204 })
      return
    }

    if (url.pathname.endsWith('/apply-mobile-layout')) {
      await route.fulfill({ status: 204 })
      return
    }

    await route.fulfill({ status: 404 })
  })

  await page.route('**/ide/**/__ide/bootstrap*', async (route) => {
    await route.fulfill({
      contentType: 'text/html; charset=utf-8',
      body: '<!doctype html><html><body><textarea aria-label="Editor"># Ready</textarea></body></html>',
    })
  })

  return { inventoryRequests, openRequests, closeRequests }
}

test('reads inventory lazily on open, isolates other-tab views, and supports normal close and environment switching', async ({ page }) => {
  const mock = await setupInventoryHarness(page)
  await page.goto(URL)

  await expect(page.getByRole('button', { name: '在 local-node 打开 VS Code' })).toBeVisible()
  expect(mock.inventoryRequests).toEqual([])

  await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).click()
  const frame = page.getByTestId('ide-iframe')
  await expect(frame.contentFrame().getByRole('textbox', { name: 'Editor' })).toBeVisible()
  const currentViewId = mock.openRequests[0]!.viewId
  expect(mock.inventoryRequests).toEqual([])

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
  expect(mock.openRequests.map((item) => item.viewId)).toEqual([viewId, viewId, viewId])
  await expect(currentItem.getByRole('button', { name: '对账' })).toHaveCount(0)

  // Resume places/focuses the existing viewId without creating a replacement viewId
  await currentItem.getByRole('button', { name: '恢复' }).click()
  await expect(dialog).toHaveCount(0)
  await expect(page.locator(`[data-ide-view="${viewId}"]`)).toBeVisible()
  expect(mock.openRequests).toHaveLength(3)
})
