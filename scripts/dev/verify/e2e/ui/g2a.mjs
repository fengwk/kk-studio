import { baseModelConfig } from '../lib/fixtures.mjs'
import { assert, assertExactFields, cid } from '../lib/http.mjs'
import { assertEntityId } from './wire-ids.mjs'
import {
  deleteChatSpace,
  assertChatSpaceSessionPlacement,
  createChatSpace,
  deleteChatSpaceSession,
  stopThreadForCleanup,
  waitForQuiescentThread,
} from '../lib/harness.mjs'
import { deleteCatalogResource, resolveSessionPlacement, UI_LABELS, waitForComposer } from './chat-space-helpers.mjs'
import { waitForSettledAssistantText } from './assertions.mjs'

const LOGIN_LABELS = {
  username: /^(?:Username|用户名)$/,
  password: /^(?:Password|密码)$/,
  signIn: /^(?:Sign in|登录)$/,
}
const SESSION_LABELS = {
  newItem: /^(?:New item|新建目录项)$/,
  dialog: /^(?:New session|新建会话)$/,
  title: /^(?:Title|标题)$/,
  agent: /^(?:Agent)$/,
  environment: /^(?:Environment|环境)$/,
  workspaceMode: /^(?:Directory type|目录方式)$/,
  workspaceExisting: /^(?:Use existing directory|使用已有目录)$/,
  cwd: /^(?:Working directory|工作目录)$/,
  create: /^(?:Create session|创建会话)$/,
  cancel: /^(?:Cancel|取消)$/,
}

/** Assert the UI session dialog explicitly chose an EXISTING directory placement. */
export function assertG2aSessionCreateBody(body, placementCwd) {
  assert(body && typeof body === 'object' && !Array.isArray(body), 'UI session create body must be an object')
  assert(!Object.hasOwn(body, 'contents'), 'session creation must not send a message')
  assert(!Object.hasOwn(body, 'turnId'), 'session creation must not carry legacy turnId')
  assertExactFields(body, ['title', 'environmentId', 'workspaceMode', 'cwd', 'agentId'], 'root session create request')
  assertEntityId(body.environmentId, 'environmentId')
  assertEntityId(body.agentId, 'agentId')
  assert(body.workspaceMode === 'EXISTING', `UI session create must send EXISTING workspaceMode: ${JSON.stringify(body)}`)
  const trimSlash = (value) => value.replace(/\/+$/, '') || '/'
  assert(
    typeof body.cwd === 'string' && body.cwd.startsWith('/') && trimSlash(body.cwd) === trimSlash(placementCwd),
    `UI session create cwd mismatch: ${JSON.stringify(body)}`,
  )
}

function requireCredentials(value, label) {
  assert(
    value && typeof value.username === 'string' && value.username.trim()
      && typeof value.password === 'string' && value.password.length > 0,
    `${label} credentials require username and password`,
  )
  return value
}

function assertSafeFrontendOrigin(baseURL) {
  const url = new URL(baseURL)
  assert(url.protocol === 'https:' || url.protocol === 'http:', `unsupported frontend URL scheme: ${url.protocol}`)
  const loopback = url.hostname === 'localhost' || url.hostname.endsWith('.localhost')
    || url.hostname === '::1' || /^127(?:\.\d{1,3}){3}$/u.test(url.hostname)
  assert(
    url.protocol === 'https:' || loopback,
    'plain HTTP requires a loopback frontend',
  )
  return url.origin
}

function recordStartupEvents(page) {
  const browserEvents = []
  const recordBrowserEvent = (event) => {
    if (browserEvents.length < 20) browserEvents.push(event)
  }
  page.on('pageerror', (error) => recordBrowserEvent({ type: 'pageerror', name: error.name }))
  page.on('requestfailed', (request) => recordBrowserEvent({
    type: 'requestfailed',
    resourceType: request.resourceType(),
    error: request.failure()?.errorText ?? 'unknown',
  }))
  page.on('response', (response) => {
    const type = response.request().resourceType()
    if (['document', 'script', 'stylesheet'].includes(type) && response.status() >= 400) {
      recordBrowserEvent({ type: 'resource-response', resourceType: type, status: response.status() })
    }
  })
  return browserEvents
}

async function waitForPageSurface(page, locator, label, browserEvents) {
  try {
    await locator.waitFor({ state: 'visible', timeout: 15_000 })
  } catch (error) {
    const diagnostic = await page.evaluate(() => ({
      readyState: document.readyState,
      rootChildren: document.getElementById('root')?.childElementCount ?? null,
      mainClass: document.querySelector('main')?.className ?? null,
      signInFormPresent: Boolean(document.querySelector('main.account-gate form.sign-in-form')),
    })).catch(() => ({ captureError: true }))
    diagnostic.browserEvents = browserEvents
    const safePath = new URL(page.url()).pathname
    throw new Error(
      `${label} not visible at ${safePath}; browser diagnostic: ${JSON.stringify(diagnostic)}`,
      { cause: error },
    )
  }
}

async function signIn(page, baseURL, credentials, label, browserEvents) {
  const response = await page.goto(`${baseURL.replace(/\/$/u, '')}/`, {
    waitUntil: 'domcontentloaded',
    timeout: 30_000,
  })
  assert(response?.ok(), `${label} frontend navigation failed: HTTP ${response?.status() ?? 'missing'}`)
  const form = page.locator('main.account-gate form.sign-in-form')
  await waitForPageSurface(page, form, `${label} sign-in form`, browserEvents)
  await form.getByLabel(LOGIN_LABELS.username).fill(credentials.username)
  await form.getByLabel(LOGIN_LABELS.password).fill(credentials.password)
  const [loginResponse] = await Promise.all([
    page.waitForResponse((candidate) => candidate.request().method() === 'POST'
      && new URL(candidate.url()).pathname === '/api/auth/login', { timeout: 20_000 }),
    form.getByRole('button', { name: LOGIN_LABELS.signIn }).click(),
  ])
  assert(loginResponse.ok(), `${label} sign-in failed: HTTP ${loginResponse.status()}`)
  await form.waitFor({ state: 'detached', timeout: 20_000 })
  const me = await page.evaluate(async () => {
    const response = await fetch('/api/auth/me', { credentials: 'same-origin' })
    return response.ok ? response.json() : null
  })
  assertEntityId(me?.id, `${label} authenticated user id`)
  return me
}

async function browserApi(page, method, requestPath, body) {
  return page.evaluate(async ({ method, requestPath, body }) => {
    const response = await fetch(requestPath, {
      method,
      credentials: 'same-origin',
      ...(body === undefined ? {} : {
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body),
      }),
    })
    const text = await response.text()
    let json = null
    if (text) {
      try { json = JSON.parse(text) } catch { json = text }
    }
    return { status: response.status, json }
  }, { method, requestPath, body })
}

async function createMockCatalog(apiCtx, mock, state, suffix) {
  assert(mock && typeof mock.baseUrl === 'function', 'mockCompletionsServer with baseUrl(suffix) is required')
  const providerName = `e2e-y5-g2a-provider-${suffix}`
  const modelName = `e2e-y5-g2a-model-${suffix}`
  const agentName = `e2e-y5-g2a-agent-${suffix}`
  const provider = await apiCtx.call('POST', '/api/platform/providers', {
    name: providerName,
    description: 'Offline mock provider for the Y5 G2a browser case.',
    providerType: 'openai',
    baseUrl: mock.baseUrl('/v1'),
    credential: { operation: 'SET', value: `e2e-y5-g2a-${suffix}` },
    modelCallTimeoutMillis: '30000',
    modelCallIdleTimeoutMillis: '10000',
  })
  assert(provider.status === 201, `create mock provider failed: ${JSON.stringify(provider)}`)
  state.provider = provider.json

  const model = await apiCtx.call('POST', '/api/platform/models', {
    type: 'MODEL',
    providerName,
    name: modelName,
    modelId: `wire-y5-g2a-${suffix}`,
    description: 'Offline mock model for the Y5 G2a browser case.',
    config: baseModelConfig({
      limit: { context: 4096, output: 256 },
      abilities: { tools: false, reasoning: false, inputModalities: ['TEXT'] },
      variants: [{ id: 'default', promptCacheRetention: 'NONE' }],
    }),
  })
  assert(model.status === 201, `create mock model failed: ${JSON.stringify(model)}`)
  state.model = model.json

  const agent = await apiCtx.call('POST', '/api/platform/agents', {
    name: agentName,
    description: 'Builtin agent backed by the local Y5 G2a HTTP mock.',
    systemPrompt: 'Reply concisely with the local mock response.',
    driver: 'builtin',
    defaultModelId: state.model.id,
    variant: 'default',
    tools: [],
    cliPermissions: ['READ'],
    subagentIds: [],
    launchArgs: [],
  })
  assert(agent.status === 201, `create Builtin agent failed: ${JSON.stringify(agent)}`)
  state.agent = agent.json
  const catalog = await apiCtx.call('GET', '/api/platform/agents')
  assert(catalog.status === 200 && Array.isArray(catalog.json), `owner agent catalog lookup failed: ${JSON.stringify(catalog)}`)
  state.agent = catalog.json.find((candidate) => candidate.id === agent.json.id) ?? state.agent
  assert(
    state.agent?.driver === 'builtin',
    `created Builtin Agent is not visible in the owner's catalog: ${JSON.stringify(agent.json)}`,
  )
  return state.agent
}

async function openSessionDialog(page) {
  const directory = page.getByRole('tabpanel', { name: /^(?:Directory|目录)$/ })
  await directory.getByRole('button', { name: SESSION_LABELS.newItem }).click()
  await directory.getByRole('menuitem', { name: SESSION_LABELS.dialog }).click()
  const dialog = page.getByRole('dialog', { name: SESSION_LABELS.dialog })
  await dialog.waitFor({ state: 'visible', timeout: 15_000 })
  return dialog
}

async function chooseOption(dialog, label, assetName) {
  const trigger = dialog.getByRole('button', { name: label })
  await trigger.click()
  const listbox = dialog.page().getByRole('listbox')
  await listbox.waitFor({ state: 'visible', timeout: 10_000 })
  const option = listbox.getByRole('option').filter({ hasText: assetName }).first()
  await option.waitFor({ state: 'visible', timeout: 10_000 })
  await option.click()
}

export async function cleanupG2aSession(apiCtx, state, cleanupErrors) {
  if (state.threadId) {
    try { await stopThreadForCleanup(apiCtx, state.threadId) } catch (error) { cleanupErrors.push(`stop thread: ${error.message}`) }
  }
  if (state.space?.id && state.sessionId) {
    try {
      if (state.threadId) await waitForQuiescentThread(apiCtx, state.threadId)
      await deleteChatSpaceSession(apiCtx, state.space.id, state.sessionId)
    } catch (error) {
      cleanupErrors.push(`delete session: ${error.message}`)
    }
  }
}

/**
 * Execute Y5 round 2 G2a using two independent, UI-authenticated browser contexts.
 *
 * Required inputs: launched Playwright `browser`; production frontend `baseURL`; owner-authenticated
 * product API `apiCtx` (`call(method, path, body)`); distinct `credentials.owner` and
 * `credentials.member`; and an already-started host `mockCompletionsServer` exposing `baseUrl('/v1')`.
 * Only HTTPS or loopback HTTP is accepted. The first Composer send uploads a small text file
 * through the production Temp transfer.
 *
 * Product API setup is limited to a fresh mock Provider/Model/Builtin Agent, space membership, and
 * share/revoke operations. Browser navigation, login, session creation, composer send, and access-loss
 * observation all use the production frontend and unmodified application endpoints.
 */
export async function runG2a({
  browser,
  baseURL,
  apiCtx,
  credentials,
  mockCompletionsServer,
  stamp = cid(),
}) {
  assert(browser?.newContext && typeof baseURL === 'string', 'browser and baseURL are required')
  assert(apiCtx?.call && apiCtx?.request, 'owner-authenticated apiCtx with call/request is required')
  const ownerCredentials = requireCredentials(credentials?.owner, 'owner')
  const memberCredentials = requireCredentials(credentials?.member, 'member')
  assert(ownerCredentials.username !== memberCredentials.username, 'G2a requires two distinct user accounts')
  assertSafeFrontendOrigin(baseURL)
  assert(mockCompletionsServer, 'an injected host MockCompletionsServer is required; paid models are not allowed')

  const ownerContext = await browser.newContext({ viewport: { width: 1440, height: 960 } })
  const memberContext = await browser.newContext({ viewport: { width: 1440, height: 960 } })
  const ownerPage = await ownerContext.newPage()
  const memberPage = await memberContext.newPage()
  const state = { apiCtx, grants: [], space: null, threadId: null, sessionId: null, provider: null, model: null, agent: null }
  let primaryError
  let result
  try {
    const ownerEvents = recordStartupEvents(ownerPage)
    const memberEvents = recordStartupEvents(memberPage)
    const owner = await signIn(ownerPage, baseURL, ownerCredentials, 'owner', ownerEvents)
    const member = await signIn(memberPage, baseURL, memberCredentials, 'member', memberEvents)
    assert(owner.id !== member.id, 'owner and member browser sessions resolved to the same account')
    const secureContext = await memberPage.evaluate(() => window.isSecureContext)
    const apiOwner = await apiCtx.call('GET', '/api/auth/me')
    assert(apiOwner.status === 200 && apiOwner.json?.id === owner.id, 'apiCtx must authenticate as the browser owner')

    const placement = await resolveSessionPlacement(apiCtx)
    const environment = placement.environment
    // resolveSessionPlacement reads the signed-in owner's personal Environment catalog.
    assert(environment.status === 'READY', 'owner needs a READY Environment')
    const suffix = `${String(stamp).replace(/[^a-zA-Z0-9-]/gu, '').slice(-24)}-${cid().slice(0, 8)}`
    const agent = await createMockCatalog(apiCtx, mockCompletionsServer, state, suffix)

    state.space = await createChatSpace(apiCtx, { title: `Y5 G2a ${suffix}` })
    const memberAdded = await apiCtx.call(
      'PUT',
      `/api/chat-spaces/${encodeURIComponent(state.space.id)}/members/${encodeURIComponent(member.id)}`,
    )
    assert(memberAdded.status >= 200 && memberAdded.status < 300, `add space member failed: ${JSON.stringify(memberAdded)}`)

    const chatSpacePath = `/spaces/${encodeURIComponent(state.space.id)}`
    const ownerResponse = await ownerPage.goto(`${baseURL.replace(/\/$/u, '')}${chatSpacePath}`, { waitUntil: 'domcontentloaded' })
    assert(ownerResponse?.ok(), `owner ChatSpace route failed: HTTP ${ownerResponse?.status() ?? 'missing'}`)
    await waitForPageSurface(ownerPage, ownerPage.locator('.chat-space-shell'), 'owner ChatSpace', ownerEvents)
    const memberResponse = await memberPage.goto(`${baseURL.replace(/\/$/u, '')}${chatSpacePath}`, { waitUntil: 'domcontentloaded' })
    assert(memberResponse?.ok(), `member ChatSpace route failed: HTTP ${memberResponse?.status() ?? 'missing'}`)
    await waitForPageSurface(memberPage, memberPage.locator('.chat-space-shell'), 'member ChatSpace', memberEvents)

    // The newly added member can enter the real session dialog, but owner assets are absent before sharing.
    let dialog = await openSessionDialog(memberPage)
    await dialog.getByText(/No Agents are available\.|没有可用的 Agent。/).waitFor({ state: 'visible' })
    await dialog.getByRole('link', { name: /^(?:Open Agent settings|打开 Agent 设置)$/ }).waitFor({ state: 'visible' })
    await dialog.getByText(/No online environments are available\.|没有可用的在线环境。/).waitFor({ state: 'visible' })
    await dialog.getByRole('button', { name: SESSION_LABELS.cancel }).click()
    await dialog.waitFor({ state: 'detached', timeout: 5_000 })

    for (const [kind, asset] of [['environments', environment], ['agents', agent]]) {
      const path = `/api/platform/${kind}/${asset.id}/shares/${member.id}`
      const result = await apiCtx.call('PUT', path)
      assert(result.status >= 200 && result.status < 300, `share ${kind} failed: HTTP ${result.status}`)
      state.grants.push(path)
    }
    // Reload through the production route so its normal queries observe product-shared assets.
    const reloaded = await memberPage.reload({ waitUntil: 'domcontentloaded' })
    assert(reloaded?.ok(), `member ChatSpace reload failed: HTTP ${reloaded?.status() ?? 'missing'}`)
    await waitForPageSurface(memberPage, memberPage.locator('.chat-space-shell'), 'member ChatSpace', memberEvents)

    dialog = await openSessionDialog(memberPage)
    await dialog.getByRole('textbox', { name: SESSION_LABELS.title }).fill(`G2a member session ${suffix}`)
    await chooseOption(dialog, SESSION_LABELS.agent, agent.name)
    await chooseOption(dialog, SESSION_LABELS.environment, environment.name)
    await chooseOption(dialog, SESSION_LABELS.workspaceMode, SESSION_LABELS.workspaceExisting)
    const cwdInput = dialog.getByRole('combobox', { name: SESSION_LABELS.cwd })
    await cwdInput.waitFor({ state: 'visible' })
    await cwdInput.fill(placement.cwd.replace(/\/?$/, '/'))
    const cwdOption = dialog.getByRole('option', { name: placement.cwd, exact: true })
    await cwdOption.waitFor({ state: 'visible' })
    await cwdOption.click()
    const message = `Y5_G2A_MEMBER_UI_MESSAGE_${suffix}`
    const requestCount = mockCompletionsServer.requests.length

    const createResponsePromise = memberPage.waitForResponse((response) => {
      const request = response.request()
      return request.method() === 'POST'
        && new URL(response.url()).pathname === `/api/chat-spaces/${state.space.id}/sessions`
    }, { timeout: 60_000 })
    await dialog.getByRole('button', { name: SESSION_LABELS.create }).click()
    const createResponse = await createResponsePromise
    const created = await createResponse.json()
    assert(createResponse.ok(), `UI session create failed: HTTP ${createResponse.status()} ${JSON.stringify(created)}`)
    assertG2aSessionCreateBody(createResponse.request().postDataJSON(), placement.cwd)
    assertExactFields(created, ['sessionId', 'threadId'], 'session create receipt')
    state.sessionId = assertEntityId(created.sessionId, 'created.sessionId')
    state.threadId = assertEntityId(created.threadId, 'created.threadId')
    await assertChatSpaceSessionPlacement(apiCtx, state.space.id, state.sessionId, {
      environmentId: environment.id,
      cwd: placement.cwd,
    })

    const reply = mockCompletionsServer.replyText
    const composer = await waitForComposer(memberPage)
    await composer.fill(message)
    const dock = memberPage.locator('.thread-dock').filter({ has: composer })
    await dock.locator('input[type=file]').setInputFiles({
      name: 'g2a-note.txt', mimeType: 'text/plain', buffer: Buffer.from('G2a shared session attachment\n'),
    })
    await dock.getByRole('list', { name: UI_LABELS.attachmentStrip }).locator('.is-ready').waitFor({ timeout: 120_000 })
    const sending = memberPage.waitForRequest(request => request.method() === 'POST'
      && new URL(request.url()).pathname === `/api/harness/threads/${state.threadId}/turns`)
    await memberPage.getByRole('button', { name: UI_LABELS.sendButton }).click()
    const turn = (await sending).postDataJSON()
    const attachments = turn.contents.filter(item => item.type === 'TEMP_ATTACHMENT')
    assert(attachments.length === 1, 'the first Composer send must include one uploaded Temp receipt')
    const receiptId = assertEntityId(attachments[0].receiptId, 'uploaded Temp receiptId')
    const assistant = await waitForSettledAssistantText(memberPage, 60_000)
    assert(assistant.includes(reply), `assistant did not render host-mock reply: ${assistant}`)
    assert(mockCompletionsServer.requests.length === requestCount + 1, 'composer send did not make exactly one host-mock completion request')
    const mockRequest = mockCompletionsServer.requests.at(-1)
    assert(
      JSON.stringify(mockRequest.messages ?? []).includes(message),
      'host-mock completion request did not contain the browser-composed member message',
    )

    // Remove membership while the member remains on the live ChatSpace route.
    const removed = await apiCtx.call(
      'DELETE',
      `/api/chat-spaces/${encodeURIComponent(state.space.id)}/members/${encodeURIComponent(member.id)}`,
    )
    assert(removed.status >= 200 && removed.status < 300, `revoke member failed: ${JSON.stringify(removed)}`)
    await memberPage.getByText(/^(?:You no longer have access to this space\.|你已无法访问此空间。)$/)
      .waitFor({ state: 'visible', timeout: 20_000 })
    assert(new URL(memberPage.url()).pathname !== chatSpacePath, 'revoked member must leave the revoked ChatSpace route')
    const deniedApi = await browserApi(memberPage, 'GET', `/api/chat-spaces/${encodeURIComponent(state.space.id)}/tree`)
    assert(deniedApi.status === 404, `revoked member tree API must return 404, got ${JSON.stringify(deniedApi)}`)

    result = {
      spaceId: state.space.id,
      sessionId: state.sessionId,
      threadId: state.threadId,
      ownerId: owner.id,
      memberId: member.id,
      environmentId: environment.id,
      agentId: agent.id,
      mockRequests: mockCompletionsServer.requests.length - requestCount,
      secureContext,
      attachmentEnabled: true,
      receiptId,
      revokedRoute: memberPage.url(),
      revokedApiStatus: deniedApi.status,
    }
  } catch (error) {
    primaryError = error
  } finally {
    const cleanupErrors = []
    await cleanupG2aSession(apiCtx, state, cleanupErrors)
    for (const path of state.grants) {
      try {
        const result = await apiCtx.call('DELETE', path)
        assert(result.status >= 200 && result.status < 300, `revoke share: HTTP ${result.status}`)
      } catch (error) { cleanupErrors.push(error.message) }
    }
    if (state.space?.id) {
      try { await deleteChatSpace(apiCtx, state.space.id) } catch (error) { cleanupErrors.push(`delete space: ${error.message}`) }
    }
    for (const [kind, value] of [
      ['agents', state.agent],
      ['models', state.model],
      ['providers', state.provider],
    ]) {
      if (!value?.name || value.version == null) continue
      try {
        await deleteCatalogResource(apiCtx,
          `/api/platform/${kind}/${kind === 'agents' ? value.id : encodeURIComponent(value.name)}?expectedVersion=${encodeURIComponent(value.version)}`)
      } catch (error) {
        cleanupErrors.push(`delete ${kind} ${value.name}: ${error.message}`)
      }
    }
    await Promise.all([ownerContext.close(), memberContext.close()])
    if (cleanupErrors.length) {
      const cleanupError = new Error(`G2a cleanup failed: ${cleanupErrors.join(' | ')}`)
      if (primaryError) primaryError.message += ` | ${cleanupError.message}`
      else primaryError = cleanupError
    }
  }
  if (primaryError) throw primaryError
  return result
}
