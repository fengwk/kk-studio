import { mockTabs } from './workbench-tabs'
import { TEST_DEPLOYMENT } from '@/test-support/deployment-fixture'
import { expect, test, type Page } from './fixture'
import { networkInterfaces } from 'node:os'
import { withLanPreview } from './ide-lan-preview'
import type { ChatSpaceEnvironmentDTO } from '@/shared/api/generated/contracts'
import { ideSessionStorageKey } from '@/features/environment/ide/ide-session-state'
import { APPLICATION_EVENTS_WEBSOCKET_URL, createApplicationEventsMuxPeer } from './application-events-mux'
import { startIdeTestServer, type IdeTestServer } from './ide-origin-server'
import { testChatSpaceEnvironment } from '@/test-support/environment-test-fixtures'

const URL = '/browser-tests/ide-pane-harness.html'
const ENV = '2701131776000000001'
const NODE = 'e1000000-0000-4000-8000-000000000001'
const DAEMON = 'd1000000-0000-4000-8000-000000000001'
const ideTestServers: IdeTestServer[] = []

test.afterEach(async () => {
  await Promise.all(ideTestServers.splice(0).map(server => server.close()))
})

async function mockIde(page: Page, options: {
  environmentName?: string
  environmentOwnerId?: string
  waitForBootstrap?: () => Promise<void>
  deferWorkbenchReady?: boolean
  sessionProbeResult?: () => { status: number; json: Record<string, unknown> }
  sessionRenewResult?: () => { status: number; json: Record<string, unknown> }
  failNextPut?: { status: number; reason: string; createViewBeforeFail?: boolean }
  previousWindowActive?: () => boolean
  studioOrigin?: string
  capabilities?: ChatSpaceEnvironmentDTO['capabilities']
  allTabs?: boolean
} = {}) {
  const envName = options.environmentName ?? 'local-node'
  const views = new Map<string, Record<string, unknown>>()
  const opens: Array<{
    viewId: string
    action: string
    pendingClaim?: string
    pendingIntentRevision?: string
    claimId: string
    intentRevision: string
    connectionId: string
    browserSessionId: string
    directory?: string | null
    originalClaimId?: string
  }> = []
  const preReads: string[] = []
  const environmentReads: string[] = []
  const sessionProbes: string[] = []
  const sessionRenews: string[] = []
  const wsSpaceFields: boolean[] = []
  const closes: boolean[] = []
  const closeResults: Array<'cancel' | 'discard' | 'unavailable'> = []
  let epoch = 10
  let connections = 0
  const usages = new Map<string, Record<string, unknown>[]>()
  const intentsByConnection = new Map<string, Map<string, { viewId: string; claimId: string; intentRevision: string; raw: Record<string, unknown> }>>()
  const routes = options.allTabs ? page.context() : page
  let activeSend: ((frame: unknown) => void) | null = null
  const adminRequests: string[] = []
  let nextPutFailure = options.failNextPut
  const ideServer = await startIdeTestServer((url, method) => {
    if (url.pathname.endsWith('/__ide/session')) {
      if (method === 'GET') {
        sessionProbes.push(url.pathname)
        const result = options.sessionProbeResult?.() ?? {
          status: 200,
          json: { serverTime: 1_700_000_000_000, expiresAt: 1_700_000_000_000 + 12 * 3600_000 },
        }
        return { status: result.status, contentType: result.status >= 400 ? 'application/problem+json' : 'application/json', body: JSON.stringify(result.json) }
      }
      if (method === 'POST') {
        sessionRenews.push(url.pathname)
        const result = options.sessionRenewResult?.() ?? {
          status: 200,
          json: { serverTime: 1_700_000_000_000, expiresAt: 1_700_000_000_000 + 12 * 3600_000 },
        }
        return { status: result.status, contentType: result.status >= 400 ? 'application/problem+json' : 'application/json', body: JSON.stringify(result.json) }
      }
      return { status: 405, body: '' }
    }
    if (url.pathname.includes('/__ide/bootstrap')) {
      const emitReady = url.searchParams.get('emitReady') === '1'
      if (options.waitForBootstrap) return options.waitForBootstrap().then(() => bootstrapResponse(url.pathname, emitReady))
      return bootstrapResponse(url.pathname, emitReady)
    }
    return { status: 404, body: '' }
  }, options.studioOrigin)
  ideTestServers.push(ideServer)
  await page.context().grantPermissions(['local-network-access'], { origin: ideServer.studioOrigin })
  function bootstrapResponse(pathname: string, emitReady: boolean) {
    const id = pathname.split('/')[3]!
    const view = views.get(id)!
    const readyPayload = JSON.stringify({ type: 'kk-studio.ide.workbench-ready', viewId: id, bindingEpoch: view.bindingEpoch })
    const studioOrigin = JSON.stringify(ideServer.studioOrigin)
    return { contentType: 'text/html; charset=utf-8', body: `<!doctype html>
      <html><head><meta charset="utf-8"><style>
      body{margin:0;background:#1e1e1e;color:#ccc;font:13px system-ui}
      header{display:flex;gap:8px;padding:8px;background:#252526} button{color:inherit;background:#333;border:0;padding:6px 10px}
      textarea{display:block;box-sizing:border-box;width:100%;padding:16px;min-height:8rem;background:transparent;color:#9cdcfe;border:0;resize:none}
      </style></head><body><header>
      <button type="button" data-testid="mock-new-window">New Window</button>
      <button type="button" data-testid="mock-open-posix">Open POSIX</button>
      <button type="button" data-testid="mock-open-win-long">Open Win Long</button>
      </header>
      <textarea aria-label="Editor" spellcheck="false"># Workspace</textarea>
      <script>
      const base = ${JSON.stringify({ type: 'kk-studio.ide.native-action', viewId: id, bindingEpoch: view.bindingEpoch })};
      window.__emitWorkbenchReady = () => parent.postMessage(${readyPayload}, ${studioOrigin});
      document.querySelector('[data-testid="mock-new-window"]').onclick = () => parent.postMessage({ ...base, action: 'new-window' }, ${studioOrigin});
      document.querySelector('[data-testid="mock-open-posix"]').onclick = () => parent.postMessage({ ...base, action: 'open-folder', directory: '/srv/projects/repo-alpha' }, ${studioOrigin});
      document.querySelector('[data-testid="mock-open-win-long"]').onclick = () => parent.postMessage({ ...base, action: 'open-folder', directory: 'C:\\\\Users\\\\dev\\\\very-long-workspace-directory-name-for-ellipsis-check\\\\' }, ${studioOrigin});
      if (${JSON.stringify(!options.deferWorkbenchReady || emitReady)}) window.__emitWorkbenchReady();
      </script></body></html>` }
  }
  await routes.routeWebSocket(APPLICATION_EVENTS_WEBSOCKET_URL, socket => {
    const connectionId = `f1000000-0000-4000-8000-${String(++connections).padStart(12, '0')}`
    let pendingIntents = new Map<string, { viewId: string; claimId: string; intentRevision: string; raw: Record<string, unknown> }>()
    createApplicationEventsMuxPeer(socket, (message, send) => {
      activeSend = send
      if (message.type === 'subscribe') {
        const resource = message.resource as { kind?: string }
        if (resource.kind === 'chat-space-tree') {
          const { subscriptionId } = message
          if (typeof subscriptionId !== 'string') return
          send({ type: 'subscribed', resource, subscriptionId })
          send({ type: 'event', resource, subscriptionId, name: 'snapshot', data: { groups: [], sessions: [] } })
        } else {
          send({ type: 'subscribed', resource, cursor: '0' })
        }
      } else if (message.type === 'ide-use') {
        const incomingUsage = message.views as Record<string, unknown>[]
        wsSpaceFields.push([message, ...incomingUsage].some(item => 'chatSpaceId' in item || 'spaceId' in item))
        usages.set(connectionId, incomingUsage)
        const nextPending = new Map<string, { viewId: string; claimId: string; intentRevision: string; raw: Record<string, unknown> }>()
        const intents: Array<{ viewId: string; claimId: string; intentRevision: string }> = []
        for (const item of incomingUsage) {
          if (typeof item.action === 'string') {
            const viewId = String(item.viewId)
            const claimId = String(item.claimId)
            const prev = pendingIntents.get(viewId)
            const same = prev != null && JSON.stringify(prev.raw) === JSON.stringify(item)
            const intentRevision = same ? prev.intentRevision : String(message.revision)
            nextPending.set(viewId, { viewId, claimId, intentRevision, raw: item })
            intents.push({ viewId, claimId, intentRevision })
          }
        }
        pendingIntents = nextPending
        intentsByConnection.set(connectionId, nextPending)
        send({ type: 'ide-use-accepted', revision: message.revision, intents })
      }
    }, { eventNodeId: NODE, connectionId })
  })
  await routes.route('**/api/**', async (route) => {
    const request = route.request()
    const url = new globalThis.URL(request.url())
    if (url.pathname === '/api/platform/environments') {
      adminRequests.push(request.method())
      await route.fulfill({ status: 403, contentType: 'application/problem+json', json: { status: 403, reason: 'ADMIN_REQUIRED' } })
      return
    }
    if (url.pathname === '/api/workbench/environments') {
      expect(request.method()).toBe('GET')
      environmentReads.push(url.pathname)
      const environments: ChatSpaceEnvironmentDTO[] = [
        testChatSpaceEnvironment({
          id: ENV,
          name: envName,
          ownerId: options.environmentOwnerId ?? '101',
          capabilities: options.capabilities ?? [],
        }),
        testChatSpaceEnvironment({ id: '2701131776000000002', name: 'remote-node', ownerId: '101', status: 'CONNECTING' }),
        testChatSpaceEnvironment({ id: '2701131776000000003', name: 'spare-node', ownerId: '101', status: 'OFFLINE' }),
      ]
      await route.fulfill({ json: environments })
      return
    }
    const path = `/api/ide/environments/${ENV}/views`
    if (request.method() === 'GET' && (url.pathname === path || url.pathname.startsWith(`${path}/`))) {
      preReads.push(url.pathname)
      await route.fulfill({ status: 500, contentType: 'application/problem+json', json: { status: 500, detail: 'unexpected pre-GET' } })
      return
    }
    if (request.method() === 'PUT' && url.pathname.startsWith(`${path}/`) && !url.pathname.endsWith('/directory')) {
      const id = url.pathname.slice(path.length + 1)
      const body = request.postDataJSON() as Record<string, unknown>
      expect(body).not.toHaveProperty('chatSpaceId')
      expect(body).not.toHaveProperty('spaceId')
      const storedPending = await request.frame().page().evaluate(([key, viewId]) => {
        const pending = JSON.parse(sessionStorage.getItem(key) ?? '{}').recoveryByView?.[viewId]?.pending
        return { claimId: pending?.claimId, intentRevision: pending?.intentRevision }
      }, [ideSessionStorageKey('101'), id] as const)
      opens.push({
        viewId: id,
        action: String(body.action),
        claimId: String(body.claimId),
        intentRevision: String(body.intentRevision),
        pendingClaim: storedPending.claimId,
        pendingIntentRevision: storedPending.intentRevision,
        connectionId: String(body.connectionId),
        browserSessionId: String(body.browserSessionId),
        directory: (body.directory as string | null | undefined) ?? null,
        ...(body.originalClaimId == null ? {} : { originalClaimId: String(body.originalClaimId) }),
      })
      const admitted = usages.get(String(body.connectionId))?.find((item) => (
        item.environmentId === ENV
        && item.viewId === id
        && item.claimId === body.claimId
        && item.action === body.action
      ))
      const recordedIntent = intentsByConnection.get(String(body.connectionId))?.get(id)
      if (!admitted || !recordedIntent || recordedIntent.claimId !== body.claimId || recordedIntent.intentRevision !== body.intentRevision) {
        await route.fulfill({ status: 409, contentType: 'application/problem+json', json: { status: 409, reason: 'STALE_BINDING' } })
        return
      }
      if (body.action === 'resume' && options.previousWindowActive?.()) {
        await route.fulfill({ status: 409, contentType: 'application/problem+json', json: { status: 409, reason: 'VIEW_IN_USE' } })
        return
      }
      if (nextPutFailure != null) {
        const failure = nextPutFailure
        nextPutFailure = undefined
        if (failure.createViewBeforeFail) {
          const bindingEpoch = String(++epoch)
          views.set(id, {
            viewId: id, environmentId: ENV, daemonInstanceId: DAEMON, daemonPublicKey: null, p2p: null, bindingEpoch,
            browserSessionId: body.browserSessionId, eventNodeId: body.eventNodeId,
            connectionId: body.connectionId, claimId: body.claimId,
            directory: body.directory ?? null,
            workspacePath: `/srv/kk-studio/ide/${ENV}/${id}.code-workspace`, state: 'OPEN',
          })
        }
        await route.fulfill({
          status: failure.status,
          contentType: 'application/problem+json',
          json: { status: failure.status, code: 'unavailable', reason: failure.reason, detail: failure.reason },
        })
        return
      }
      if (body.action === 'recover') {
        const existing = views.get(id)
        if (!existing) {
          await route.fulfill({ status: 409, contentType: 'application/problem+json', json: { status: 409, reason: 'IDE_OUTCOME_UNKNOWN' } })
          return
        }
        const sameConnection = existing.eventNodeId === body.eventNodeId && existing.connectionId === body.connectionId
        await route.fulfill({
          json: {
            ...existing,
            requiresResume: !sameConnection,
            entryUrl: sameConnection ? `${ideServer.origin}/ide/${ENV}/${id}/__ide/bootstrap?token=${id}-${existing.bindingEpoch}` : null,
          },
        })
        return
      }
      const bindingEpoch = String(++epoch)
      const existing = views.get(id)
      const view = {
        viewId: id, environmentId: ENV, daemonInstanceId: DAEMON, daemonPublicKey: null, p2p: null, bindingEpoch,
        browserSessionId: body.browserSessionId, eventNodeId: body.eventNodeId,
        connectionId: body.connectionId, claimId: body.claimId,
        directory: existing?.directory ?? body.directory ?? null,
        workspacePath: `/srv/kk-studio/ide/${ENV}/${id}.code-workspace`, state: 'OPEN',
        requiresResume: false,
        entryUrl: `${ideServer.origin}/ide/${ENV}/${id}/__ide/bootstrap?token=${id}-${bindingEpoch}`,
      }
      views.set(id, view)
      await route.fulfill({ json: view })
      return
    }
    if (request.method() === 'PUT' && url.pathname.endsWith('/directory')) {
      const id = url.pathname.split('/').at(-2)!
      const { directory } = request.postDataJSON() as { directory: string }
      const view = views.get(id)
      if (!view) {
        await route.fulfill({ status: 404, json: { reason: 'VIEW_GONE' } })
        return
      }
      const updated = { ...view, directory, entryUrl: null }
      views.set(id, updated)
      await route.fulfill({ json: updated })
      return
    }
    if (url.pathname.endsWith('/close')) {
      const id = url.pathname.split('/').at(-2)!
      const { discard } = request.postDataJSON()
      closes.push(discard)
      const result = closeResults.shift()
      if (result === 'cancel' || result === 'unavailable') {
        const status = result === 'cancel' ? 400 : 409
        const reason = result === 'cancel' ? 'IDE_CLOSE_CANCELLED' : 'IDE_CONTROL_UNAVAILABLE'
        await route.fulfill({ status, contentType: 'application/problem+json', json: { status, reason, title: reason } })
        return
      }
      views.delete(id)
      await route.fulfill({ status: 204 })
      return
    }
    if (url.pathname.endsWith('/apply-mobile-layout')) {
      await route.fulfill({ status: 204 })
      return
    }
    await route.fulfill({ status: 404 })
  })
  return {
    opens,
    preReads,
    environmentReads,
    sessionProbes,
    sessionRenews,
    wsSpaceFields,
    closes,
    closeResults,
    adminRequests,
    ideOrigin: ideServer.origin,
    emitEnvironmentsChanged: () => {
      activeSend?.({
        type: 'event',
        resource: { kind: 'environments' },
        name: 'changed',
        data: {},
      })
    },
  }
}

function nonLoopbackIpv4(): string {
  for (const addresses of Object.values(networkInterfaces())) {
    const address = addresses?.find(candidate => candidate.family === 'IPv4' && !candidate.internal)
    if (address) return address.address
  }
  throw new Error('Browser IDE LAN regression requires a non-loopback IPv4 interface')
}

async function openIde(page: Page) {
  await page.goto(URL)
  await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).click()
  const frame = page.getByTestId('ide-iframe')
  await expect(frame.contentFrame().getByRole('textbox', { name: 'Editor' })).toBeVisible()
  return frame
}

async function stableHost(page: Page) {
  const frame = page.getByTestId('ide-iframe')
  const before = await frame.evaluateHandle(node => ({
    node, parent: node.parentElement, pane: node.closest('[data-pane-id]'),
  }))
  const viewId = await frame.getAttribute('data-ide-view')
  const body = frame.and(page.locator(`[data-ide-view="${viewId}"]`)).contentFrame().locator('body')
  const frameDocument = await body.evaluateHandle(node => node.ownerDocument)
  return async () => {
    expect(await before.evaluate(({ node, parent, pane }) => (
      node.isConnected && node.parentElement === parent && node.closest('[data-pane-id]') === pane
    ))).toBe(true)
    expect(await body.evaluate((node, beforeDocument) => node.ownerDocument === beforeDocument, frameDocument)).toBe(true)
  }
}

test('exports edited recovery text without opening a view and deletes only the confirmed backup', async ({ page }) => {
  const mock = await mockIde(page)
  const key = '11111111-1111-4111-8111-111111111111.json'
  const version = '22222222-2222-4222-8222-222222222222'
  const source = Buffer.from('草稿\nsecond line')
  const requests: unknown[] = []
  await page.route(`**/api/ide/environments/${ENV}/recovery`, route => {
    const request = route.request()
    expect(request.method()).toBe('POST')
    const body = request.postDataJSON()
    requests.push(body)
    if (!body.key) return route.fulfill({ json: { cursor: '', entries: [
      { key, version, documents: 1, complete: false, createdAt: '2026-01-01' },
    ] } })
    if (body.delete) return route.fulfill({ json: {} })
    const more = body.offset === 0
    const bytes = more ? source.subarray(0, 1) : source.subarray(1)
    return route.fulfill({ json: { path: '/fixture/draft.txt', content: bytes.toString('base64'), more } })
  })
  await page.goto(URL)
  await page.getByRole('button', { name: '恢复备份' }).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByRole('button', { name: '文档 1' }).click()
  const copy = dialog.getByRole('textbox', { name: '/fixture/draft.txt' })
  await expect(copy).toHaveValue(source.toString())
  const edited = '副本 ✓\nsecond line'
  await copy.fill(edited)
  const downloading = page.waitForEvent('download')
  await dialog.getByRole('button', { name: '导出副本' }).click()
  const download = await downloading
  expect(download.suggestedFilename()).toBe('recovered.txt')
  const chunks: Buffer[] = []
  for await (const chunk of await download.createReadStream()) chunks.push(chunk)
  expect(Buffer.concat(chunks)).toEqual(Buffer.from(edited))
  await dialog.getByRole('button', { name: '清理备份' }).click()
  const read = { cursor: '', key, version, document: 0, offset: 0, delete: false }
  expect(requests).toEqual([{ ...read, key: '', version: '' }, read, { ...read, offset: 1 }])
  await dialog.getByRole('button', { name: '确认永久删除' }).click()
  await expect(dialog.getByText('暂无备份')).toBeVisible()
  expect(requests.slice(3)).toEqual([{ ...read, delete: true }])
  await expect(copy).toHaveValue(edited)
  expect(mock.opens).toEqual([])
})

test('a non-admin can see environments and open VS Code without querying the admin list', async ({ page }) => {
  const mock = await mockIde(page)
  await openIde(page)
  const frameSrc = await page.getByTestId('ide-iframe').getAttribute('src')
  expect(new globalThis.URL(frameSrc!, page.url()).origin).toBe(mock.ideOrigin)
  expect(mock.ideOrigin).not.toBe(new globalThis.URL(page.url()).origin)
  const { adminRequests } = mock
  const sidebar = page.getByRole('list', { name: '环境列表' })
  await expect(sidebar.getByTestId('environment-connection-route')).toHaveCount(1)
  await expect(sidebar.getByTestId('environment-connection-route').first()).toHaveText('连接 · 空闲')
  await expect(page.locator('[data-pane-header] [data-testid="ide-pane-connection-route"]')).toHaveText('连接 · 空闲')
  for (const name of ['local-node', 'remote-node', 'spare-node']) {
    await expect(sidebar.getByText(name, { exact: true })).toBeVisible()
  }
  const openButtons = sidebar.getByRole('button', { name: /打开 VS Code/ })
  await expect(openButtons).toHaveCount(1)
  await expect(openButtons).toHaveAccessibleName('在 local-node 打开 VS Code')
  expect(adminRequests).toEqual([])
})

test('shows the owner upgrade path when the Daemon lacks IDE capability without sending an open request', async ({ page }, testInfo) => {
  const mock = await mockIde(page, { capabilities: [{ name: 'ide', enabled: false }] })
  await page.setViewportSize({ width: 1440, height: 900 })
  await page.goto(URL)
  await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).click()
  const banner = page.getByTestId('ide-capability-disabled')
  await expect(banner).toContainText('此 Daemon 不支持 IDE，请升级后再打开工作区。')
  await expect(banner.getByRole('button')).toBeVisible()
  await expect(page.getByTestId('ide-iframe')).toHaveCount(0)
  expect(mock.opens).toHaveLength(0)
  await page.screenshot({ path: testInfo.outputPath('ide-capability-disabled-1440x900.png') })

  await page.setViewportSize({ width: 390, height: 844 })
  await expect(banner).toBeVisible()
  await expect(banner.getByRole('button')).toBeVisible()
  await page.screenshot({ path: testInfo.outputPath('ide-capability-disabled-390x844.png') })
  expect(mock.opens).toHaveLength(0)
})

test('shows the shared Environment owner upgrade prompt without an action or open request', async ({ page }, testInfo) => {
  const mock = await mockIde(page, {
    environmentOwnerId: '102',
    capabilities: [{ name: 'ide', enabled: false }],
  })
  await page.setViewportSize({ width: 1440, height: 900 })
  await page.goto(URL)
  await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).click()
  const banner = page.getByTestId('ide-capability-disabled')
  await expect(banner).toContainText('此环境的 Daemon 不支持 IDE，请联系环境所有者升级。')
  await expect(banner.getByRole('button')).toHaveCount(0)
  await expect(page.getByTestId('ide-iframe')).toHaveCount(0)
  expect(mock.opens).toHaveLength(0)
  await page.screenshot({ path: testInfo.outputPath('ide-capability-disabled-shared-1440x900.png') })

  await page.setViewportSize({ width: 390, height: 844 })
  await expect(banner).toBeVisible()
  await expect(banner.getByRole('button')).toHaveCount(0)
  await page.screenshot({ path: testInfo.outputPath('ide-capability-disabled-shared-390x844.png') })
  expect(mock.opens).toHaveLength(0)
})

test('explains that the IDE address is not configured when the open request is rejected', async ({ page }) => {
  const mock = await mockIde(page, { failNextPut: { status: 503, reason: 'IDE_ORIGIN_UNAVAILABLE' } })
  await page.goto(URL)
  await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).click()
  await expect(page.getByTestId('ide-error-banner')).toContainText('此 Studio 尚未配置 IDE 地址，请联系管理员')
  await expect(page.getByTestId('ide-iframe')).toHaveCount(0)
  expect(mock.opens).toHaveLength(1)
})

test('opens, reopens a fresh view, and closes over a real non-loopback insecure HTTP origin', async ({ page }) => {
  test.setTimeout(60_000)
  const address = nonLoopbackIpv4()
  await withLanPreview(address, URL, studioOrigin => mockIde(page, { studioOrigin }), async (origin, mock) => {
    await page.goto(`${origin}${URL}`)
    expect(await page.evaluate(() => ({
      secureContext: window.isSecureContext,
      hasWebLocks: typeof navigator.locks !== 'undefined',
    }))).toEqual({ secureContext: false, hasWebLocks: false })
    await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).click()
    let frame = page.getByTestId('ide-iframe')
    await expect(frame.contentFrame().getByRole('textbox', { name: 'Editor' })).toBeVisible()
    const viewId = mock.opens[0]!.viewId

    await page.reload()
    await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).click()
    frame = page.getByTestId('ide-iframe')
    await expect(frame.contentFrame().getByRole('textbox', { name: 'Editor' })).toBeVisible()
    expect(mock.opens.map(open => open.action)).toEqual(['create', 'create'])
    expect(mock.opens[1]?.viewId).not.toBe(viewId)
    expect(mock.wsSpaceFields.length).toBeGreaterThan(0)
    expect(mock.wsSpaceFields.every(hasSpaceScope => !hasSpaceScope)).toBe(true)

    const closed = page.waitForResponse(response => (
      new globalThis.URL(response.url()).pathname.endsWith('/close') && response.status() === 204
    ))
    await page.getByTestId('close-ide').click()
    await closed
    await expect(page.getByTestId('ide-iframe')).toHaveCount(0)
    expect(mock.closes).toEqual([false])
  })
})

test('hides unloaded iframe behind surface loading overlay without white flash and truncates long pane titles', async ({ page }) => {
  let releaseBootstrap!: () => void
  const bootstrapReady = new Promise<void>(resolve => { releaseBootstrap = resolve })
  await mockIde(page, { waitForBootstrap: () => bootstrapReady })
  await page.setViewportSize({ width: 1024, height: 760 })
  await page.goto(URL)
  await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).click()

  const workbench = page.locator('.vscode-workbench')
  const loading = page.locator('.vscode-loading')
  const frame = page.getByTestId('ide-iframe')
  await expect(loading).toBeVisible()
  await expect(frame).toBeHidden()
  await expect(frame).toHaveCSS('visibility', 'hidden')
  await expect(loading).toHaveCSS('background-color', 'rgb(23, 28, 25)')
  await expect(workbench).toHaveCSS('background-color', 'rgb(23, 28, 25)')
  expect(await loading.boundingBox()).toEqual(await workbench.boundingBox())

  releaseBootstrap()
  await expect(frame).toBeVisible()
  await expect(frame).toHaveAttribute('data-loaded', 'true')
  await expect(frame).toHaveAttribute('data-ready', 'true')
  await expect(loading).toHaveCount(0)
  const workbenchBox = await workbench.boundingBox()
  expect(workbenchBox).not.toBeNull()
  expect(workbenchBox!.height).toBeGreaterThan(300)
  expect(await frame.boundingBox()).toEqual(workbenchBox)

  const header = page.locator('[data-pane-header]')
  await expect(header.locator('.ws-pane-title')).toHaveText('VS Code · local-node')
  await expect(header.locator('.ws-pane-title')).toHaveAttribute('title', 'VS Code · local-node')

  await frame.contentFrame().getByTestId('mock-open-win-long').click()
  const expectedTitle = 'VS Code · local-node · very-long-workspace-directory-name-for-ellipsis-check'
  const titleEl = header.locator('.ws-pane-title')
  await expect(titleEl).toHaveText(expectedTitle)
  await expect(titleEl).toHaveAttribute('title', expectedTitle)

  // Split to narrow the pane so truncation visibly clips with ellipsis while actions stay visible.
  await page.getByTestId('split-pane').click()
  const paneA = page.locator('[data-pane-id]').filter({ has: frame })
  const truncated = paneA.locator('.ws-pane-title')
  await expect.poll(async () => truncated.evaluate(el => el.scrollWidth > el.clientWidth)).toBe(true)
  await expect(paneA.getByRole('button', { name: '全屏' })).toBeVisible()
})

test('keeps the iframe Document across split, swap, fullscreen, narrow hiding, and sibling close', async ({ page }) => {
  await mockIde(page)
  await page.setViewportSize({ width: 1440, height: 900 })
  await openIde(page)
  const check = await stableHost(page)
  await page.getByTestId('split-pane').click()
  await expect(page.locator('[data-pane-id]')).toHaveCount(2)
  await check()
  const pane = page.locator('[data-pane-id]').filter({ has: page.getByTestId('ide-iframe') })
  const x = (await pane.boundingBox())!.x
  await page.getByTestId('swap-panes').click()
  await expect.poll(async () => (await pane.boundingBox())?.x).not.toBe(x)
  await check()
  await page.getByTestId('toggle-fullscreen').click()
  await expect(pane).toBeHidden()
  await check()
  await page.getByTestId('toggle-fullscreen').click()
  await expect(pane).toBeVisible()
  await page.setViewportSize({ width: 390, height: 900 })
  await expect(pane).toBeHidden()
  await check()
  await page.getByTestId('last-pane').click()
  await expect(pane).toBeVisible()
  await check()
  await page.getByTestId('close-sibling').click()
  await expect(page.locator('[data-pane-id]')).toHaveCount(1)
  await check()
})

async function mockWorkbench(page: Page, environmentOwnerId = '101') {
  const context = page.context()
  await context.route('**/', async route => {
    const entry = await route.fetch({ url: new globalThis.URL('/browser-tests/chat-space-route.html', route.request().url()).toString() })
    await route.fulfill({ response: entry })
  })
  const mock = await mockIde(page, { allTabs: true, environmentOwnerId })
  const tabs = await mockTabs(page)
  await context.route('**/api/auth/deployment', route => route.fulfill({ json: { deploymentId: TEST_DEPLOYMENT } }))
  await context.route('**/api/auth/me', route => route.fulfill({ json: { id: '101', username: 'tester', role: 'USER', profile: {} } }))
  await context.route('**/api/harness/interactions**', route => route.fulfill({ json: { items: [], nextCursor: null } }))
  return { mock, tabs }
}

test('opens independent IDE panes and preserves the editor when swapping bindings', { tag: '@chat-space-pane' }, async ({ page, context }) => {
  const { mock, tabs } = await mockWorkbench(page)
  await context.route('**/api/chat-spaces', route => route.fulfill({ json: [{ id: '123', ownerUserId: '101', title: 'Fixture', version: '1' }] }))
  await page.setViewportSize({ width: 1440, height: 900 })
  await page.goto('/')
  await page.getByRole('tab', { name: /^(Environments|环境)$/ }).click()
  await page.getByRole('button', { name: /Open VS Code in local-node|在 local-node 打开 VS Code/ }).click()
  const frames = page.getByTestId('ide-iframe')
  await expect(frames).toHaveAttribute('data-ready', 'true')
  await frames.contentFrame().getByRole('textbox').fill('keep this draft')
  const firstView = await frames.getAttribute('data-ide-view')
  const originalFrame = page.locator(`[data-ide-view="${firstView}"]`)
  const original = originalFrame.contentFrame().getByRole('textbox')
  await page.getByRole('button', { name: /Open in new pane|在新窗格打开/ }).click()
  await expect(frames.and(page.locator('[data-ready=true]'))).toHaveCount(2)
  const originalPane = page.locator('[data-pane-id]').filter({ has: originalFrame })
  const otherPane = page.locator('[data-pane-id]').filter({ hasNot: originalFrame })
  await originalPane.locator('[data-pane-grip]').dragTo(otherPane.locator('[data-pane-header]'))
  await expect(originalPane.locator('[data-pane-grip]')).toHaveText('B')
  await expect(original).toHaveValue('keep this draft')

  expect(mock.opens[0]?.browserSessionId).toBe(mock.opens[1]?.browserSessionId)
  expect(mock.opens[0]?.viewId).not.toBe(mock.opens[1]?.viewId)
  expect(Object.values(tabs[0]!.layout.bindings)).toEqual(Array(2).fill({ kind: 'vscode', environmentId: ENV }))
})

test('new window consumes the root IDE route without a space and restores a fresh view', { tag: '@chat-space-pane' }, async ({ page, context }) => {
  const { mock, tabs } = await mockWorkbench(page)
  await context.route('**/api/chat-spaces', route => route.fulfill({ json: [] }))
  const frame = await openIde(page)
  const original = frame.contentFrame().getByRole('textbox')
  await original.fill('keep this draft')
  await context.addInitScript(origin => {
    if (window === top && location.origin === origin) sessionStorage.setItem('fixture-route', location.pathname + location.hash)
  }, new globalThis.URL(page.url()).origin)
  const opened = page.waitForEvent('popup')
  await page.getByRole('button', { name: /Open in new browser tab|在新浏览器标签页打开/ }).click()
  const tab = await opened
  expect(await tab.evaluate(() => window.opener === null)).toBe(true)
  expect(await tab.evaluate(() => sessionStorage.getItem('fixture-route'))).toBe(`/#ide=${ENV}`)
  await expect(tab).toHaveURL('/')
  const tabFrame = tab.getByTestId('ide-iframe')
  await expect(tabFrame).toHaveAttribute('data-ready', 'true')
  const tabView = await tabFrame.getAttribute('data-ide-view')
  expect(tabs).toHaveLength(1)
  expect(Object.values(tabs[0]!.layout.bindings)).toEqual([{ kind: 'vscode', environmentId: ENV }])
  await tab.reload()
  await expect(tabFrame).toHaveAttribute('data-ready', 'true')
  await expect(tabFrame).not.toHaveAttribute('data-ide-view', tabView!)
  expect(mock.opens.map(open => open.action)).toEqual(['create', 'create', 'create'])
  expect(new Set(mock.opens.map(open => open.viewId)).size).toBe(3)
  expect(mock.opens[1]?.browserSessionId).not.toBe(mock.opens[0]?.browserSessionId)
  expect(mock.opens[2]?.browserSessionId).toBe(mock.opens[1]?.browserSessionId)
  await page.bringToFront()
  await expect(original).toHaveValue('keep this draft')
  expect(mock.preReads).toEqual([])
  expect(mock.closes).toEqual([])

  // Duplicated storage must not attach a second page to the live editor.
  const key = ideSessionStorageKey('101')
  const saved = await tab.evaluate(key => sessionStorage.getItem(key), key)
  expect(saved).not.toBeNull()
  const duplicate = await context.newPage()
  await duplicate.addInitScript(({ key, saved, origin }) => {
    if (window === top && location.origin === origin) sessionStorage.setItem(key, saved)
  }, { key, saved: saved!, origin: new globalThis.URL(tab.url()).origin })
  await duplicate.goto('/')
  await expect(duplicate.getByTestId('ide-iframe')).toHaveAttribute('data-ready', 'true')
  expect(mock.opens[3]?.action).toBe('create')
  expect(mock.opens[3]?.browserSessionId).not.toBe(mock.opens[2]?.browserSessionId)
  expect(new Set(mock.opens.map(open => open.viewId)).size).toBe(4)
  await duplicate.close()

  // Closing the only IDE pane clears its binding but leaves the tab usable.
  await tab.bringToFront()
  await tab.getByRole('button', { name: /^(Close pane|关闭窗格)$/ }).click()
  await expect(tabFrame).toHaveCount(0)
  expect(mock.closes).toEqual([false])
  await tab.reload()
  await expect(tab.locator('[data-pane-id]')).toHaveCount(1)
  await expect(tabFrame).toHaveCount(0)
})

test('blocks editor input during membership recheck without reloading the iframe', { tag: '@chat-space-pane' }, async ({ page }) => {
  const { mock } = await mockWorkbench(page, '102')
  let holdMembership = false
  let verifyMembership!: () => void
  const verification = new Promise<void>(resolve => { verifyMembership = resolve })
  await page.route('**/api/chat-spaces', async route => {
    if (holdMembership) await verification
    await route.fulfill({ json: [] })
  })
  await page.goto(`/#ide=${ENV}&directory=%2Fsrv%2Ffixture`)
  const frame = page.getByTestId('ide-iframe')
  const editor = frame.contentFrame().getByRole('textbox', { name: 'Editor' })
  await editor.fill('unsaved across tabs')
  await expect(editor).toBeFocused()
  const check = await stableHost(page)
  // Drive visibility deterministically; headless Chromium tabs need not background one another.
  const setVisibility = (visibility: DocumentVisibilityState) => page.evaluate(value => {
    Object.defineProperty(document, 'visibilityState', { configurable: true, value })
    document.dispatchEvent(new Event('visibilitychange'))
  }, visibility)
  await setVisibility('hidden')
  await expect(frame).toBeHidden()
  await check()

  holdMembership = true
  const membershipRead = page.waitForRequest(request => new globalThis.URL(request.url()).pathname === '/api/chat-spaces')
  await setVisibility('visible')
  await membershipRead
  await expect(frame).toBeHidden()
  await expect(frame).toHaveAttribute('inert', '')
  await expect(frame).not.toBeFocused()
  await page.keyboard.type(' blocked input')
  await check()
  verifyMembership()

  await expect(editor).toHaveValue('unsaved across tabs')
  await expect(frame).toBeVisible()
  await expect(frame).not.toHaveAttribute('inert')
  await editor.press('End')
  await page.keyboard.type(' still editable')
  await expect(editor).toHaveValue('unsaved across tabs still editable')
  await check()
  expect(mock.opens.map(open => open.action)).toEqual(['create'])
  expect(mock.environmentReads.length).toBeGreaterThan(0)

  await page.reload()
  await expect(frame.contentFrame().getByRole('textbox', { name: 'Editor' })).toBeVisible()
  expect(mock.opens.map(open => open.action)).toEqual(['create', 'create'])
  expect(mock.opens[1]?.viewId).not.toBe(mock.opens[0]?.viewId)
  expect(mock.opens.map(open => open.directory)).toEqual(['/srv/fixture', '/srv/fixture'])
  expect(mock.wsSpaceFields.length).toBeGreaterThan(0)
  expect(mock.wsSpaceFields.every(hasSpaceScope => !hasSpaceScope)).toBe(true)
})

test('sidebar and native new-window use the same picker path, derive independent UUIDs, preserve A and guards, and clear stale titles', async ({ page }) => {
  const mock = await mockIde(page)
  await page.setViewportSize({ width: 1440, height: 900 })
  const old = await openIde(page)
  const check = await stableHost(page)
  const original = old.contentFrame()
  await original.getByRole('textbox').fill('unsaved edits')
  await original.getByTestId('mock-open-posix').click()
  await expect(page.locator('[data-pane-header] .ws-pane-title')).toHaveText('VS Code · local-node · repo-alpha')

  // Occupied lone pane: both sidebar </> and New Window open the same PanePicker without auto-splitting.
  await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).click()
  const picker = page.getByRole('dialog', { name: '打开到窗格' })
  await expect(picker).toBeVisible()
  await expect(page.getByTestId('ide-iframe')).toHaveCount(1)
  await page.keyboard.press('Escape')
  await expect(picker).toHaveCount(0)
  await expect(original.getByRole('textbox')).toHaveValue('unsaved edits')

  await original.getByTestId('mock-new-window').click()
  await expect(picker).toBeVisible()
  await expect(page.getByTestId('ide-iframe')).toHaveCount(1)
  await page.keyboard.press('Escape')
  await expect(picker).toHaveCount(0)

  // With two panes, New Window inside A opens PanePicker; selecting B opens an independent view without moving A or inheriting A's directory.
  await page.getByTestId('split-pane').click()
  await expect(page.locator('[data-pane-id]')).toHaveCount(2)
  await original.getByTestId('mock-new-window').click()
  await expect(picker).toBeVisible()
  await picker.getByRole('button', { name: 'B：新会话' }).click()

  await expect(page.getByTestId('ide-iframe')).toHaveCount(2)
  await check()
  const firstViewId = mock.opens[0]!.viewId
  const secondViewId = mock.opens[1]!.viewId
  expect(secondViewId).not.toBe(firstViewId)
  expect(mock.opens.map(open => open.action)).toEqual(['create', 'create'])
  expect(mock.opens[1]!.directory).toBeNull()

  const paneA = page.locator('[data-pane-id]').filter({ has: page.locator(`[data-ide-view="${firstViewId}"]`) })
  const paneB = page.locator('[data-pane-id]').filter({ has: page.locator(`[data-ide-view="${secondViewId}"]`) })
  await expect(paneA.locator('[data-pane-header] .ws-pane-title')).toHaveText('VS Code · local-node · repo-alpha')
  await expect(paneB.locator('[data-pane-header] .ws-pane-title')).toHaveText('VS Code · local-node')
  await expect(paneA.locator('iframe').contentFrame().getByRole('textbox')).toHaveValue('unsaved edits')
  await expect(paneB.locator('iframe').contentFrame().getByRole('textbox')).toHaveValue('# Workspace')

  // Selecting A from sidebar </> respects native close guard (cancel retains A; close replaces A with clean title).
  mock.closeResults.push('cancel', 'discard')
  await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).click()
  await expect(picker).toBeVisible()
  const cancelled = page.waitForResponse(response => response.url().endsWith('/close') && response.status() === 400)
  await picker.getByRole('button', { name: /A：VS Code · local-node · repo-alpha/ }).click()
  await cancelled
  await check()
  await expect(paneA.locator('[data-pane-header] .ws-pane-title')).toHaveText('VS Code · local-node · repo-alpha')

  await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).click()
  await picker.getByRole('button', { name: /A：VS Code · local-node · repo-alpha/ }).click()
  await expect.poll(() => mock.opens.length).toBe(3)
  const thirdViewId = mock.opens[2]!.viewId
  expect(new Set([firstViewId, secondViewId, thirdViewId]).size).toBe(3)
  await expect(page.locator(`[data-ide-view="${thirdViewId}"]`)).toBeVisible()
  await expect(page.getByTestId('ide-iframe')).toHaveCount(2)
  const replacedPane = page.locator('[data-pane-id]').filter({ has: page.locator(`[data-ide-view="${thirdViewId}"]`) })
  await expect(replacedPane.locator('[data-pane-header] .ws-pane-title')).toHaveText('VS Code · local-node')
  for (const open of mock.opens) {
    expect(open.pendingClaim).toBe(open.claimId)
    expect(open.pendingIntentRevision).toBe(open.intentRevision)
  }
  expect(mock.preReads).toEqual([])
})

test('native cancel retains the workbench, then discard and explicit force close release it', async ({ page }) => {
  const mock = await mockIde(page)
  await openIde(page)
  const check = await stableHost(page)
  mock.closeResults.push('cancel', 'discard', 'unavailable')
  const cancelled = page.waitForResponse(response => response.url().endsWith('/close') && response.status() === 400)
  await page.getByTestId('close-ide').click()
  await cancelled
  await expect(page.getByRole('alertdialog')).toHaveCount(0)
  await check()
  await page.getByTestId('close-ide').click()
  await expect(page.getByTestId('ide-iframe')).toHaveCount(0)
  await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).click()
  await expect(page.getByTestId('ide-iframe')).toBeVisible()
  await page.getByTestId('close-ide').click()
  await expect(page.getByRole('alertdialog', { name: '强制关闭 IDE 视图？' })).toBeVisible()
  await expect(page.getByTestId('ide-iframe')).toBeVisible()
  await page.getByRole('button', { name: '强制关闭', exact: true }).click()
  await expect(page.getByTestId('ide-iframe')).toHaveCount(0)
  expect(mock.closes).toEqual([false, false, false, true])
})

test('reconnect resumes a mounted view but refresh opens a fresh view without pre-GET', async ({ page }) => {
  const mock = await mockIde(page)
  const frame = await openIde(page)
  const firstUrl = await frame.getAttribute('src')
  await page.getByTestId('reconnect').click()
  await expect(frame).not.toHaveAttribute('src', firstUrl!)
  await expect(frame.contentFrame().getByRole('textbox')).toBeVisible()
  await page.reload()
  await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).click()
  await expect(frame.contentFrame().getByRole('textbox')).toBeVisible()
  expect(mock.opens.map(open => open.action)).toEqual(['create', 'resume', 'create'])
  expect(mock.opens[1]?.viewId).toBe(mock.opens[0]?.viewId)
  expect(mock.opens[2]?.viewId).not.toBe(mock.opens[0]?.viewId)
  expect(new Set(mock.opens.map(({ connectionId }) => connectionId)).size).toBe(3)
  expect(mock.preReads).toEqual([])
  expect(mock.closes).toEqual([])
  for (const open of mock.opens) {
    expect(open.pendingIntentRevision).toBe(open.intentRevision)
  }
})

test('waits and resumes after the previous window releases, using a new intent', async ({ page }) => {
  let active = true
  const mock = await mockIde(page, { previousWindowActive: () => active })
  const frame = await openIde(page)
  await page.getByTestId('reconnect').click()
  await expect(page.getByTestId('ide-waiting-release')).toBeVisible()
  active = false
  await expect(frame.contentFrame().getByRole('textbox')).toBeVisible()
  const [create, blocked, resumed] = mock.opens
  expect([create?.action, blocked?.action, resumed?.action]).toEqual(['create', 'resume', 'resume'])
  expect(resumed?.viewId).toBe(blocked?.viewId)
  expect(resumed?.claimId).not.toBe(blocked?.claimId)
  expect(resumed?.intentRevision).not.toBe(blocked?.intentRevision)
})

test('opens a new view with the same directory instead of closing or taking over the previous window', async ({ page }) => {
  const mock = await mockIde(page, { previousWindowActive: () => true })
  const frame = await openIde(page)
  await frame.contentFrame().getByTestId('mock-open-posix').click()
  await expect(page.locator('[data-pane-header] .ws-pane-title')).toHaveText('VS Code · local-node · repo-alpha')
  await page.getByTestId('reconnect').click()
  await expect(page.getByTestId('ide-waiting-release')).toBeVisible()
  await page.getByTestId('ide-open-new-view-btn').click()
  await expect(frame.contentFrame().getByRole('textbox')).toBeVisible()
  const replacement = mock.opens.at(-1)
  expect(replacement).toMatchObject({ action: 'create', directory: '/srv/projects/repo-alpha' })
  expect(replacement?.viewId).not.toBe(mock.opens[0]?.viewId)
  expect(mock.closes).toEqual([])
})

test('masks and retains the iframe during claim revalidation, then removes it on confirmed loss', async ({ page }) => {
  await mockIde(page)
  const frame = await openIde(page)
  const check = await stableHost(page)
  let denyClaim!: () => void
  const denied = new Promise<void>(resolve => { denyClaim = resolve })
  await page.route(`**/api/ide/environments/${ENV}/views/*`, async route => {
    expect(route.request().postDataJSON().action).toBe('resume')
    await denied
    await route.fulfill({ status: 409, contentType: 'application/problem+json', json: { status: 409, reason: 'VIEW_OWNED_BY_OTHER_SESSION' } })
  })
  await page.getByTestId('reconnect').click()
  await expect(page.getByTestId('ide-rebinding')).toBeVisible()
  await expect(frame).toBeHidden()
  await expect(frame).toHaveAttribute('inert', '')
  await check()
  denyClaim()
  await expect(page.getByTestId('ide-view-detached')).toBeVisible()
  await expect(frame).toHaveCount(0)
})

test('unknown create recovers its claim only within the mounted page', async ({ page }) => {
  const mock = await mockIde(page, {
    failNextPut: { status: 503, reason: 'IDE_OUTCOME_UNKNOWN', createViewBeforeFail: true },
  })
  await page.goto(URL)
  await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).click()
  const frame = page.getByTestId('ide-iframe')
  await expect(frame.contentFrame().getByRole('textbox', { name: 'Editor' })).toBeVisible()

  // Same connection unknown -> recover (same connection direct entry)
  expect(mock.opens.map((open) => open.action)).toEqual(['create', 'recover'])
  const createdViewId = mock.opens[0]!.viewId
  expect(mock.opens[1]!.viewId).toBe(createdViewId)
  expect(mock.opens[1]!.originalClaimId).toBe(mock.opens[0]!.claimId)

  // A fresh mount must not consume the recovered claim.
  await page.reload()
  await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).click()
  await expect(frame.contentFrame().getByRole('textbox', { name: 'Editor' })).toBeVisible()
  expect(mock.opens.map(open => open.action)).toEqual(['create', 'recover', 'create'])
  expect(mock.opens[2]?.viewId).not.toBe(createdViewId)
  expect(mock.preReads).toEqual([])
})

test('gates iframe reveal on exact T4 workbench-ready rather than T3 load and logs sanitized T0-T4 durations', async ({ page }) => {
  const timingLogs: string[] = []
  page.on('console', (msg) => {
    if (msg.text().includes('[ide-timing]')) {
      timingLogs.push(msg.text())
    }
  })
  const mock = await mockIde(page, { deferWorkbenchReady: true })
  await page.goto(URL)
  await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).click()

  const workbench = page.locator('.vscode-workbench')
  const loading = page.locator('.vscode-loading')
  const frame = page.getByTestId('ide-iframe')

  // T3 load completed, but T4 workbench-ready has not arrived: overlay MUST stay visible & iframe hidden!
  await expect(frame).toHaveAttribute('data-loaded', 'true')
  await expect(frame).not.toHaveAttribute('data-ready', 'true')
  await expect(frame).toHaveCSS('visibility', 'hidden')
  await expect(loading).toBeVisible()
  await expect(workbench).toHaveAttribute('data-ide-stage', 'workbench-loading')
  expect(mock.sessionProbes).toHaveLength(1)

  // Even an otherwise valid ready message is ignored from the Studio window's origin.
  const viewId = mock.opens[0]!.viewId
  const frameSrc = await frame.getAttribute('src')
  const token = new globalThis.URL(frameSrc!).searchParams.get('token')!
  const bindingEpoch = token.slice(token.lastIndexOf('-') + 1)
  const wrongFrameMessageReceived = await page.evaluate(({ src, id, epoch, ideOrigin }) => new Promise<boolean>(resolve => {
    const payload = { type: 'kk-studio.ide.workbench-ready', viewId: id, bindingEpoch: epoch }
    const otherFrame = document.createElement('iframe')
    const listener = (event: MessageEvent) => {
      if (event.source === otherFrame.contentWindow && event.origin === ideOrigin && event.data?.bindingEpoch === epoch) {
        window.removeEventListener('message', listener)
        resolve(true)
      }
    }
    window.addEventListener('message', listener)
    otherFrame.src = `${src}&emitReady=1`
    document.body.append(otherFrame)
    window.postMessage(payload, window.location.origin)
  }), { src: frameSrc!, id: viewId, epoch: bindingEpoch, ideOrigin: mock.ideOrigin })
  expect(wrongFrameMessageReceived).toBe(true)
  await expect(frame).toHaveCSS('visibility', 'hidden')
  await expect(loading).toBeVisible()

  await frame.contentFrame().locator('body').evaluate((_, id) => {
    window.parent.postMessage(
      { type: 'kk-studio.ide.workbench-ready', viewId: id, bindingEpoch: '999' },
      window.location.origin,
    )
  }, viewId)
  await expect(frame).toHaveCSS('visibility', 'hidden')
  await expect(loading).toBeVisible()

  // Exact T4 from the iframe window reveals the workbench and emits sanitized T0-T4 log
  await frame.contentFrame().locator('body').evaluate(() => {
    const w = window as Window & { __emitWorkbenchReady?: () => void }
    w.__emitWorkbenchReady?.()
  })
  await expect(frame).toHaveAttribute('data-ready', 'true')
  await expect(frame).toBeVisible()
  await expect(loading).toHaveCount(0)
  await expect(workbench).toHaveAttribute('data-ide-stage', 'ready')
  expect(timingLogs.length).toBeGreaterThanOrEqual(1)
  expect(timingLogs[0]).not.toContain('token=')
})

test('probes __ide/session, handles 503 recovery and silent POST renewal without remounting iframe, and handles 401/409', async ({ page }) => {
  const now = 1_700_000_000_000
  let renewAttempt = 0
  let probeAttempt = 0
  const mock = await mockIde(page, {
    sessionProbeResult: () => {
      probeAttempt += 1
      if (probeAttempt === 1) {
        return { status: 200, json: { serverTime: now, expiresAt: now + 12 * 3600_000 } }
      }
      if (probeAttempt === 2) {
        return { status: 200, json: { serverTime: now, expiresAt: now + 5 * 60_000 - 50 } }
      }
      if (probeAttempt === 3) {
        return { status: 409, json: { status: 409, code: 'conflict' } }
      }
      return { status: 200, json: { serverTime: now, expiresAt: now + 12 * 3600_000 } }
    },
    sessionRenewResult: () => {
      renewAttempt += 1
      if (renewAttempt === 1) {
        return { status: 503, json: { status: 503, reason: 'DAEMON_NOT_READY' } }
      }
      if (renewAttempt === 2) {
        return { status: 200, json: { serverTime: now + 100, expiresAt: now + 100 + 2_000 } }
      }
      return { status: 401, json: { status: 401, code: 'unauthorized' } }
    },
  })

  const frame = await openIde(page)
  const checkHostUnchanged = await stableHost(page)
  await frame.contentFrame().getByRole('textbox').fill('unsaved before 503')
  await expect(frame).toHaveAttribute('data-ready', 'true')
  await expect.poll(() => mock.sessionProbes.length).toBe(1)
  await page.evaluate(() => {
    Object.defineProperty(document, 'visibilityState', { configurable: true, value: 'hidden' })
    document.dispatchEvent(new Event('visibilitychange'))
    Object.defineProperty(document, 'visibilityState', { configurable: true, value: 'visible' })
    document.dispatchEvent(new Event('visibilitychange'))
  })
  await expect.poll(() => mock.sessionProbes.length).toBe(2)

  // Re-probing after the workbench is ready produces a 503 renewal without a load/timer race.
  await expect(page.getByTestId('ide-cookie-unavailable')).toBeVisible()
  expect(mock.sessionRenews).toHaveLength(1)
  await checkHostUnchanged()

  // Environments WS changed event triggers recovery -> deferred POST succeeds (200), banner disappears, NO iframe remount!
  mock.emitEnvironmentsChanged()
  await expect(page.getByTestId('ide-cookie-unavailable')).toHaveCount(0)
  await expect.poll(() => mock.sessionRenews.length).toBeGreaterThanOrEqual(2)
  await checkHostUnchanged()
  await expect(frame.contentFrame().getByRole('textbox')).toHaveValue('unsaved before 503')

  // Next scheduled POST returns 401 -> stops renewal, shows expired re-enter banner; clicking Re-enter resumes & 409 triggers binding recovery
  await expect(page.getByTestId('ide-cookie-expired')).toBeVisible()
  expect(mock.opens.map((o) => o.action)).toEqual(['create'])
  await page.getByTestId('ide-reenter-btn').click()
  await expect.poll(() => mock.opens.length).toBe(3)
  expect(mock.opens.map((o) => o.action)).toEqual(['create', 'resume', 'resume'])
  await expect(frame.contentFrame().getByRole('textbox', { name: 'Editor' })).toBeVisible()
  await expect(page.getByTestId('ide-cookie-expired')).toHaveCount(0)
})

for (const width of [1440, 390, 320]) {
  test(`renders sidebar and VS Code at ${width}px`, async ({ page }) => {
    await mockIde(page)
    await page.setViewportSize({ width, height: 900 })
    const frame = await openIde(page)
    const paneContent = page.locator('[data-pane-content]').filter({ has: frame })
    expect((await frame.boundingBox())?.width).toBe((await paneContent.boundingBox())?.width)
    if (width < 760) {
      const button = await page.getByRole('button', { name: '在 local-node 打开 VS Code' }).boundingBox()
      expect(button?.width).toBeGreaterThanOrEqual(44)
      expect(button?.height).toBeGreaterThanOrEqual(44)
    }
    await page.locator('.ide-harness').screenshot({ path: `../../reports/r130-ide/ide-${width}.png` })
  })
}
