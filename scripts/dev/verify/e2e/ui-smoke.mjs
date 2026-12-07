#!/usr/bin/env node
/**
 * Playwright UI E2E smoke（L5，可选）。
 *
 * - 登录：通过登录表单使用 runner 种入的管理员账号登录（绝不打印密码）
 * - 工作区：配置离线 mock Provider，以显式 Agent/Environment 创建空 Session 并在浏览器发送首条消息
 * - 目录与窗格：校验显式创建的 Session 可在目录打开、首次发送后标题保留
 * - 设置往返：打开设置路由（含环境动作契约校验）并返回工作区
 * - 截图/结果写入 --report-dir（通常是 reports/e2e/<runId>）
 *
 *   node scripts/dev/verify/e2e/ui-smoke.mjs --base-url http://127.0.0.1:5173 --report-dir reports/e2e/<run>
 *   scripts/dev/verify/e2e/run.sh --ui
 */

import { createRequire } from 'node:module'
import { existsSync, mkdirSync, readdirSync, statSync } from 'node:fs'
import { createServer } from 'node:http'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import { assertProviderExecutionBoundary } from './lib/provider-boundary.mjs'
import { missingUiCapabilities } from './lib/ui-capabilities.mjs'
import { allowHostMockLoopback } from './lib/host-mock-settings.mjs'
import { runG2a } from './ui/g2a.mjs'
import { MINIMAX_ANTHROPIC_M3, resolveRealModelSelection } from './lib/real-models.mjs'
import { createDurationTimer } from './lib/time.mjs'
import { redactSecrets, writeReportArtifact } from './lib/redact.mjs'
import { baseModelConfig, encodePathTail } from './lib/fixtures.mjs'
import {
  archiveChatSpace,
  createChatSpace,
  createChatSpaceSession,
  deleteChatSpaceSession,
  getChatSpaceTree,
  waitForQuiescentThread,
} from './lib/harness.mjs'
import { cid, httpJson, HttpError, loginStudio } from './lib/http.mjs'
import { resolveSessionPlacement, UI_LABELS } from './ui/chat-space-helpers.mjs'
import { waitForSettledAssistantText } from './ui/assertions.mjs'
import { runComposerMatrix } from './ui/composer-matrix.mjs'
import { REPO_ROOT } from '../../lib/repo-root.mjs'

// Playwright 安装在 frontend/node_modules，直接 import 会找不到包。
const requireFromFrontend = createRequire(
  path.join(REPO_ROOT, 'frontend/package.json'),
)
const STUDIO_ADMIN_USER = process.env.E2E_STUDIO_USER || 'kkstudio'
const STUDIO_ADMIN_CREDENTIAL = process.env.E2E_STUDIO_PASS || 'kkstudio'

export function parseArgs(argv) {
  const args = {
    baseUrl: process.env.FRONTEND_URL || 'http://127.0.0.1:5173',
    backendUrl: process.env.BACKEND_URL || 'http://127.0.0.1:18081',
    reportDir: process.env.E2E_UI_REPORT_DIR || path.join(REPO_ROOT, 'reports/e2e/ui-standalone'),
    daemonEnv: process.env.DAEMON_ENV_NAME || 'e2e-local',
    headed: false,
    real: false,
    withTools: false,
    withCanvasFunction: false,
    only: [],
  }
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i]
    if (a === '--base-url') args.baseUrl = argv[++i]
    else if (a === '--backend-url') args.backendUrl = argv[++i]
    else if (a === '--report-dir') args.reportDir = path.resolve(argv[++i])
    else if (a === '--daemon-env') args.daemonEnv = argv[++i]
    else if (a === '--insecure-g2a-attachment') args.insecureG2aAttachment = path.resolve(argv[++i])
    else if (a === '--headed') args.headed = true
    else if (a === '--results-only') args.resultsOnly = true
    else if (a === '--real') args.real = true
    else if (a === '--real-model') {
      if (args.realModel) throw new Error('--real-model may only be specified once')
      args.realModel = resolveRealModelSelection(argv[++i])
      args.real = true
    } else if (a === '--with-tools') args.withTools = true
    else if (a === '--with-canvas-function') args.withCanvasFunction = true
    else if (a === '--only') args.only.push(argv[++i])
    else if (a === '-h' || a === '--help') args.help = true
    else throw new Error(`unknown arg: ${a}`)
  }
  if (args.resultsOnly && !args.real) throw new Error('--results-only requires real mode')
  if (args.insecureG2aAttachment && (args.real || args.only.length !== 1 || args.only[0] !== 'ui.chat-space.g2a_shared_send')) {
    throw new Error('--insecure-g2a-attachment requires a free --only ui.chat-space.g2a_shared_send run')
  }
  if (args.real) args.realModel ??= MINIMAX_ANTHROPIC_M3
  return args
}

function assert(cond, msg) {
  if (!cond) throw new Error(msg || 'assertion failed')
}

async function apiJson(backendUrl, method, requestPath, body, headers) {
  try {
    const { status, json } = await httpJson(backendUrl, method, requestPath, body, undefined, headers)
    return { status, json }
  } catch (error) {
    if (error instanceof HttpError) {
      let json = error.body
      if (typeof error.body === 'string' && error.body.trim()) {
        try {
          json = JSON.parse(error.body)
        } catch {
          json = error.body
        }
      }
      return { status: error.status, json }
    }
    throw error
  }
}

async function apiDeleteByName(backendUrl, resource, name) {
  const resourcePath = `/api/platform/${resource}`
  const findResource = async () => {
    const { json } = await apiJson(backendUrl, 'GET', resourcePath)
    return (Array.isArray(json) ? json : []).find((item) => item.name === name)
  }
  let hit = await findResource()
  if (!hit) return false
  const tail = resource === 'models'
    ? encodePathTail(hit.name)
    : encodeURIComponent(hit.name)
  if (resource === 'agents' && hit.archived !== true) {
    const archived = await apiJson(
      backendUrl,
      'POST',
      `${resourcePath}/${tail}/archive?expectedVersion=${encodeURIComponent(hit.version)}`,
    )
    assert(archived.status >= 200 && archived.status < 300, `failed to archive Agent before cleanup: ${JSON.stringify(archived)}`)
    hit = await findResource()
    assert(hit?.archived === true, `Agent ${name} must be archived before cleanup`)
  }
  const deleted = await apiJson(
    backendUrl,
    'DELETE',
    `${resourcePath}/${tail}?expectedVersion=${encodeURIComponent(hit.version)}`,
  )
  assert(deleted.status === 200 || deleted.status === 204 || deleted.status === 404,
    `failed to delete ${resource} fixture: ${JSON.stringify(deleted)}`)
  return true
}

async function requireRealUiModel(backendUrl, modelDef) {
  const { json: modelsJson } = await apiJson(backendUrl, 'GET', '/api/platform/models')
  const { json: providersJson } = await apiJson(backendUrl, 'GET', '/api/platform/providers')
  const models = Array.isArray(modelsJson) ? modelsJson : []
  const providers = Array.isArray(providersJson) ? providersJson : []
  const model = models.find((candidate) => candidate.name === modelDef.modelName)
  const provider = providers.find((candidate) => candidate.name === model?.providerName)
  assert(
    provider?.name === modelDef.providerName
      && provider.providerType === modelDef.providerType
      && provider.credential?.configured === true
      && typeof provider.baseUrl === 'string'
      && provider.baseUrl.trim().length > 0
      && typeof model?.id === 'string'
      && model.name === modelDef.modelName
      && model.config?.variants?.some((variant) => variant.id === modelDef.variant),
    `real UI test requires model ${modelDef.modelName} on configured provider ${modelDef.providerName} with variant ${modelDef.variant}`,
  )
  return model
}

async function requireProviderExecutionBoundary(backendUrl, real) {
  if (real) return
  const { status, json } = await apiJson(backendUrl, 'GET', '/api/platform/providers')
  assert(status === 200, `failed to query providers boundary: HTTP ${status}`)
  const providers = Array.isArray(json) ? json : []
  assertProviderExecutionBoundary({ real: false, providers })
  console.log('Provider boundary: free UI mode confirmed every provider is unconfigured')
}

async function assertLeadingCreateCard(page, action, label, gridSelector = '.resource-grid') {
  const layout = await action.evaluate((element, selector) => {
    const grid = element.closest(selector)
    const bounds = element.getBoundingClientRect()
    const container = grid?.getBoundingClientRect()
    return {
      first: grid?.firstElementChild === element,
      card: element.classList.contains('create-card'),
      visible: bounds.width > 0 && bounds.height > 0,
      contained: container != null
        && bounds.left >= container.left - 1
        && bounds.right <= container.right + 1,
    }
  }, gridSelector)
  assert(
    layout.first && layout.card && layout.visible && layout.contained,
    `${label} must be the visible leading create card: ${JSON.stringify(layout)}`,
  )
}

function listArtifacts(caseDir, reportDir) {
  if (!existsSync(caseDir)) return []
  return readdirSync(caseDir)
    .filter((n) => statSync(path.join(caseDir, n)).isFile())
    .map((n) => path.relative(reportDir, path.join(caseDir, n)))
    .sort()
}

function isIgnorableNoise(text) {
  return /Permissions policy violation|unload is not allowed|favicon|Download the React DevTools|third-party|extension|chrome-extension/i.test(
    text,
  )
}

function expectNoFatal(pageErrors, consoleErrors) {
  const fatalPage = pageErrors.filter((e) => !isIgnorableNoise(e))
  assert(fatalPage.length === 0, `pageerror: ${fatalPage.join(' | ')}`)
  const criticalConsole = consoleErrors.filter(
    (e) => !isIgnorableNoise(e) && /defaultVariant|TypeError|Uncaught|Cannot read properties/i.test(e),
  )
  assert(criticalConsole.length === 0, `console error: ${criticalConsole.join(' | ')}`)
}

function sseFrame(payload) {
  return `data: ${JSON.stringify(payload)}\n\n`
}

async function readRequestBody(request) {
  const chunks = []
  for await (const chunk of request) chunks.push(chunk)
  return Buffer.concat(chunks).toString('utf8')
}

/**
 * 本地受控 OpenAI chat-completions mock：在 127.0.0.1 随机端口返回确定性回复，
 * 不访问外网也不触碰真实模型 Provider。
 */
class MockCompletionsServer {
  constructor(replyText) {
    this.replyText = replyText
    this.requests = []
    this.sockets = new Set()
    this.listening = false
    this.base = null
    this.server = createServer((request, response) => {
      void this.handle(request, response)
    })
    this.server.on('connection', (socket) => {
      this.sockets.add(socket)
      socket.once('close', () => this.sockets.delete(socket))
    })
  }

  async start() {
    await new Promise((resolve, reject) => {
      this.server.once('error', reject)
      this.server.listen(0, '127.0.0.1', () => {
        this.server.removeListener('error', reject)
        resolve()
      })
    })
    const address = this.server.address()
    assert(address && typeof address === 'object', 'mock completions server failed to bind')
    this.base = `http://127.0.0.1:${address.port}`
    this.listening = true
  }

  baseUrl(suffix = '') {
    assert(this.base, 'mock completions server is not started')
    return `${this.base}${suffix}`
  }

  async handle(request, response) {
    if (request.method !== 'POST' || request.url !== '/v1/chat/completions') {
      response.writeHead(request.method === 'POST' ? 404 : 405, { Connection: 'close' })
      response.end()
      return
    }
    let body = {}
    try {
      const raw = await readRequestBody(request)
      body = raw ? JSON.parse(raw) : {}
    } catch (error) {
      response.writeHead(400, { 'Content-Type': 'application/json' })
      response.end(JSON.stringify({ error: { message: `invalid mock JSON: ${error.message}` } }))
      return
    }
    const index = this.requests.length + 1
    this.requests.push(body)
    const model = body.model || 'e2e-mock-model'
    if (body.stream === false) {
      response.writeHead(200, { 'Content-Type': 'application/json', Connection: 'close' })
      response.end(JSON.stringify({
        id: `e2e-ui-mock-${index}`,
        object: 'chat.completion',
        created: Math.floor(Date.now() / 1000),
        model,
        choices: [
          {
            index: 0,
            message: { role: 'assistant', content: this.replyText },
            finish_reason: 'stop',
          },
        ],
        usage: { prompt_tokens: 10, completion_tokens: 5, total_tokens: 15 },
      }))
      return
    }
    response.writeHead(200, {
      'Content-Type': 'text/event-stream; charset=utf-8',
      'Cache-Control': 'no-cache',
      Connection: 'close',
    })
    response.write(sseFrame({
      id: `e2e-ui-mock-${index}`,
      object: 'chat.completion.chunk',
      created: Math.floor(Date.now() / 1000),
      model,
      choices: [{ index: 0, delta: { role: 'assistant', content: this.replyText }, finish_reason: null }],
    }))
    response.write(sseFrame({
      id: `e2e-ui-mock-stop-${index}`,
      object: 'chat.completion.chunk',
      created: Math.floor(Date.now() / 1000),
      model,
      choices: [{ index: 0, delta: {}, finish_reason: 'stop' }],
    }))
    response.write(sseFrame({
      id: `e2e-ui-mock-usage-${index}`,
      object: 'chat.completion.chunk',
      created: Math.floor(Date.now() / 1000),
      model,
      usage: { prompt_tokens: 10, completion_tokens: 5, total_tokens: 15 },
    }))
    response.end('data: [DONE]\n\n')
  }

  async close() {
    for (const socket of this.sockets) socket.destroy()
    this.sockets.clear()
    if (!this.listening) return
    await new Promise((resolve, reject) => {
      this.server.close((error) => (error ? reject(error) : resolve()))
    })
    this.listening = false
  }
}

async function getSpaceTree(apiCtx, spaceId) {
  return getChatSpaceTree(apiCtx, spaceId)
}

async function deleteUiChatSpaceSession(apiCtx, spaceId, sessionId) {
  await deleteChatSpaceSession(apiCtx, spaceId, sessionId)
}

function findSessionInTree(items, titleQuery) {
  return items.find((item) => item.harnessSessionId
    && String(item.sessionTitle || '').includes(titleQuery)) ?? null
}

async function main(argv) {
  const args = parseArgs(argv)
  if (args.help) {
    console.log(
      'Usage: node scripts/dev/verify/e2e/ui-smoke.mjs --base-url URL --report-dir DIR'
        + ' [--headed] [--real] [--real-model ID] [--results-only] [--with-tools] [--with-canvas-function] [--daemon-env NAME] [--only CASE_ID]...',
    )
    return 0
  }

  const { chromium } = requireFromFrontend('@playwright/test')
  await loginStudio(args.backendUrl)
  await requireProviderExecutionBoundary(args.backendUrl, args.real)

  const reportDir = args.reportDir
  const artRoot = path.join(reportDir, 'artifacts')
  mkdirSync(path.join(reportDir, 'cases'), { recursive: true })
  if (!args.resultsOnly) mkdirSync(artRoot, { recursive: true })
  const apiCtx = {
    call: (method, requestPath, body, headers) =>
      apiJson(args.backendUrl, method, requestPath, body, headers),
    request: (requestPath, { method = 'GET', body, headers } = {}) =>
      apiJson(args.backendUrl, method, requestPath, body, headers),
  }
  const realModel = args.real ? await requireRealUiModel(args.backendUrl, args.realModel) : null

  const browserEnv = { ...process.env }
  if (!args.headed) {
    delete browserEnv.DISPLAY
    delete browserEnv.WAYLAND_DISPLAY
  }
  const browser = await chromium.launch({
    headless: !args.headed,
    executablePath: process.env.E2E_CHROMIUM_EXECUTABLE,
    env: browserEnv,
  })
  const context = await browser.newContext({ viewport: { width: 1440, height: 960 } })
  const page = await context.newPage()
  const pageErrors = []
  const consoleErrors = []
  page.on('pageerror', (err) => pageErrors.push(String(err)))
  page.on('console', (msg) => {
    if (msg.type() === 'error') consoleErrors.push(msg.text())
  })

  const base = args.baseUrl.replace(/\/$/, '')
  const results = []
  const registeredCaseIds = new Set()
  const selectedCaseIds = new Set(args.only)

  async function goto(p) {
    const targetUrl = `${base}${p}`
    let lastError = null
    for (let attempt = 0; attempt < 2; attempt += 1) {
      try {
        const response = await page.goto(targetUrl, {
          waitUntil: 'networkidle',
          timeout: 30_000,
        })
        assert(
          response?.ok(),
          `navigation HTTP ${response?.status() ?? 'missing'}: ${targetUrl}`,
        )
        await page.waitForFunction(
          () => (document.querySelector('#root')?.childElementCount ?? 0) > 0,
          undefined,
          { timeout: 10_000 },
        )
        await page.waitForTimeout(300)
        return
      } catch (error) {
        lastError = error
        if (attempt === 0) {
          pageErrors.length = 0
          consoleErrors.length = 0
          await page.waitForTimeout(250)
        }
      }
    }
    throw lastError
  }

  async function shot(caseArt, name) {
    if (args.resultsOnly) return
    const file = path.join(caseArt, `${name}.png`)
    await page.screenshot({ path: file, fullPage: true })
  }

  let authenticated = false

  async function signInViaForm(caseArt = null) {
    const signInGate = page.locator('main.account-gate form.sign-in-form')
    if (await signInGate.count() === 0) {
      authenticated = true
      return false
    }
    const usernameInput = signInGate.getByLabel(/^(?:Username|用户名)$/)
    const passwordInput = signInGate.getByLabel(/^(?:Password|密码)$/)
    await usernameInput.waitFor({ state: 'visible', timeout: 15_000 })
    await usernameInput.fill(STUDIO_ADMIN_USER)
    await passwordInput.fill(STUDIO_ADMIN_CREDENTIAL)
    if (caseArt) await shot(caseArt, 'login-form')
    await signInGate.getByRole('button', { name: /^(?:Sign in|登录)$/ }).click()
    await signInGate.waitFor({ state: 'detached', timeout: 20_000 })
    authenticated = true
    return true
  }

  async function ensureSignedIn() {
    if (authenticated) return
    await goto('/')
    await signInViaForm()
  }

  async function landInChatSpace(spaceId) {
    assert(spaceId && /^[0-9a-f-]{36}$/i.test(spaceId), `invalid space id: ${spaceId}`)
    await goto(`/spaces/${encodeURIComponent(spaceId)}`)
    await page.locator('.chat-space-shell').waitFor({ state: 'visible', timeout: 20_000 })
    await page.waitForURL(new RegExp(`/spaces/${spaceId}$`), { timeout: 20_000 })
    return { spaceId }
  }

  async function run(id, title, fn, options = {}) {
    registeredCaseIds.add(id)
    const missingCapabilities = missingUiCapabilities(options, args)
    if (missingCapabilities.length > 0) {
      if (selectedCaseIds.has(id)) {
        throw new Error(`UI case ${id} requires ${missingCapabilities.join(' and ')}`)
      }
      return
    }
    if (selectedCaseIds.size > 0 && !selectedCaseIds.has(id)) {
      return
    }
    pageErrors.length = 0
    consoleErrors.length = 0
    const elapsed = createDurationTimer()
    const caseArt = path.join(artRoot, id.replaceAll('.', '_'))
    if (!args.resultsOnly) {
      mkdirSync(caseArt, { recursive: true })
      console.log(`\n==> [L5] ${id}: ${title}`)
    }
    const record = (result) => {
      results.push(result)
      writeReportArtifact(path.join(reportDir, 'cases', `${id}.json`), `${JSON.stringify(result, null, 2)}\n`)
    }
    try {
      const restore = options.hostMock || (!args.real && id.startsWith('ui.chat-space.'))
        ? await allowHostMockLoopback(apiCtx) : null
      try {
        await fn(caseArt)
      } finally {
        await restore?.()
      }
      const result = { id, level: 'L5', status: 'pass', durationMs: elapsed() }
      if (!args.resultsOnly) {
        Object.assign(result, {
          title,
          error: null,
          traceback: null,
          artifactPaths: listArtifacts(caseArt, reportDir),
        })
      }
      record(result)
      console.log(`PASS ${id}`)
    } catch (err) {
      if (args.resultsOnly) {
        record({ id, level: 'L5', status: 'fail', durationMs: elapsed() })
        console.error(`FAIL ${id}`)
        return
      }
      try {
        await page.screenshot({
          path: path.join(caseArt, 'failure.png'),
          fullPage: true,
        })
        writeReportArtifact(
          path.join(caseArt, 'failure-state.json'),
          `${JSON.stringify({
            url: page.url(),
            title: await page.title().catch(() => ''),
            bodyText: await page.locator('body').innerText().catch(() => ''),
            pageErrors,
            consoleErrors,
          }, null, 2)}\n`,
        )
      } catch (artifactError) {
        writeReportArtifact(
          path.join(caseArt, 'failure-artifact-error.txt'),
          `${artifactError?.message || artifactError}\n`,
        )
      }
      writeReportArtifact(path.join(caseArt, 'error.txt'), `${err?.message || err}\n${err?.stack || ''}\n`)
      const result = {
        id,
        level: 'L5',
        title,
        status: 'fail',
        durationMs: elapsed(),
        error: redactSecrets(String(err?.message || err)),
        traceback: redactSecrets(err?.stack || null),
        artifactPaths: listArtifacts(caseArt, reportDir),
      }
      record(result)
      console.error(`FAIL ${id}: ${result.error}`)
    }
  }

  const stamp = `${Date.now().toString(36)}-${cid().slice(0, 6)}`

  if (!args.real) await run('ui.chat-space.g2a_shared_send', 'G2a: shared assets, Builtin send, membership revocation', async (caseArt) => {
    const member = { username: `e2e-g2a-${stamp}`, password: cid() }
    const created = await apiCtx.call('POST', '/api/users', { ...member, role: 'USER' })
    assert(created.status === 200 && created.json?.id, `G2a member creation failed: HTTP ${created.status}`)
    const mock = new MockCompletionsServer(`G2A_REPLY_${stamp}`)
    await mock.start()
    try {
      const evidence = await runG2a({
        browser, baseURL: base, apiCtx, stamp,
        credentials: { owner: { username: STUDIO_ADMIN_USER, password: STUDIO_ADMIN_CREDENTIAL }, member },
        mockCompletionsServer: mock,
        allowInsecureNonLoopback: Boolean(args.insecureG2aAttachment),
        attachmentPath: args.insecureG2aAttachment,
      })
      writeReportArtifact(path.join(caseArt, 'g2a.json'), `${JSON.stringify(evidence, null, 2)}\n`)
    } finally {
      await mock.close()
    }
  }, { hostMock: true })

  await run(
    'ui.chat-space.smoke',
    '登录并进入工作区：配置默认 Agent（无隐式环境）、首条消息创建会话、目录与窗格标题同步、设置往返',
    async (caseArt) => {
      const tempProviderName = `e2e-ui-provider-${stamp}`
      const tempModelName = `e2e-ui-model-${stamp}`
      const tempAgentName = `e2e-ui-agent-${stamp}`
      const promptText = `e2e-chat-space-smoke-${stamp}`
      const mockReply = `E2E_CHAT_SPACE_UI_OK_${stamp}`
      const mock = new MockCompletionsServer(mockReply)
      let spaceId = null
      let createdSessionId = null

      await mock.start()
      try {
        const providerCreateRes = await apiJson(args.backendUrl, 'POST', '/api/platform/providers', {
          name: tempProviderName,
          description: 'Local offline mock provider for ChatSpace UI smoke.',
          providerType: 'openai',
          baseUrl: mock.baseUrl('/v1'),
          credential: { operation: 'SET', value: `e2e-ui-mock-${stamp}` },
          modelCallTimeoutMillis: '30000',
          modelCallIdleTimeoutMillis: '10000',
        })
        assert(
          providerCreateRes.status === 201,
          `failed to create mock provider (HTTP ${providerCreateRes.status}): ${JSON.stringify(providerCreateRes.json)}`,
        )

        const modelCreateRes = await apiJson(args.backendUrl, 'POST', '/api/platform/models', {
          type: 'MODEL',
          providerName: tempProviderName,
          name: tempModelName,
          modelId: `wire-ui-${stamp}`,
          description: 'Local offline mock model for ChatSpace UI smoke.',
          config: baseModelConfig({
            limit: { context: 4096, output: 256 },
            abilities: { tools: false, reasoning: false, inputModalities: ['TEXT'] },
            variants: [{ id: 'default', promptCacheRetention: 'NONE' }],
          }),
        })
        assert(
          modelCreateRes.status === 201,
          `failed to create mock model (HTTP ${modelCreateRes.status}): ${JSON.stringify(modelCreateRes.json)}`,
        )

        const agentCreateRes = await apiJson(args.backendUrl, 'POST', '/api/platform/agents', {
          name: tempAgentName,
          description: `Temporary e2e agent for ${args.daemonEnv}`,
          systemPrompt: 'Reply concisely with the mock output.',
          driver: 'builtin', defaultModelId: modelCreateRes.json.id, variant: 'default',
          tools: [], skills: [], subagentIds: [], launchArgs: [],
        })
        assert(
          agentCreateRes.status === 201,
          `failed to create temporary agent '${tempAgentName}' (expected 201, got ${agentCreateRes.status}): ${JSON.stringify(agentCreateRes.json)}`,
        )
        assert(
          !Object.hasOwn(agentCreateRes.json, 'environmentId')
            && !Object.hasOwn(agentCreateRes.json, 'branchSettings'),
          'Agent Definition must not own branch environment settings',
        )

        // 1. 通过登录表单登录（不打印密码）
        await goto('/')
        const signedIn = await signInViaForm(caseArt)
        assert(signedIn, 'expected SignInForm on initial unauthenticated visit')

        // 2. Create an explicitly placed empty Session, then exercise its first turn in the browser.
        const placement = await resolveSessionPlacement(apiCtx)
        const space = await createChatSpace(apiCtx, { title: `E2E Smoke ${stamp}` })
        spaceId = space.id
        const agent = agentCreateRes.json
        const sessionTitle = `E2E Smoke Session ${stamp}`
        const emptySession = await createChatSpaceSession(apiCtx, spaceId, {
          idempotencyKey: cid(),
          title: sessionTitle,
          environmentId: placement.environmentId,
          cwd: placement.cwd,
          agentId: agent.id,
          contents: null,
        })
        createdSessionId = emptySession.sessionId
        await landInChatSpace(spaceId)
        const activePane = page.locator('[data-pane-active]').first()
        const paneTitle = activePane.locator('[data-pane-header] .ws-pane-title')
        await paneTitle.waitFor({ state: 'visible', timeout: 15_000 })
        const initialPaneTitle = (await paneTitle.innerText()).trim()
        assert(
          UI_LABELS.emptyPaneTitle.test(initialPaneTitle),
          `expected the initial empty-pane title, got: ${initialPaneTitle}`,
        )
        await shot(caseArt, 'chat-space-landed')

        // 3. Select the explicit Session placement and send its first message in the UI.
        const directory = page.getByRole('tree', { name: /^(?:Directory|目录)$/ })
        await directory.waitFor({ state: 'visible', timeout: 15_000 })
        const sessionItem = directory.locator(`[data-tree-row="${emptySession.sessionId}"]`)
        await sessionItem.waitFor({ state: 'visible', timeout: 15_000 })
        await sessionItem.click()
        await activePane.locator('.thread-dialogue').waitFor({ state: 'visible', timeout: 15_000 })
        const paneThreadTitle = (await paneTitle.innerText()).trim()
        assert(UI_LABELS.threadPaneTitle.test(paneThreadTitle),
          `expected Thread pane title after selecting the Session, got: ${paneThreadTitle}`)
        const statusFooter = activePane.getByLabel(UI_LABELS.threadStatusFooter)
        await statusFooter.waitFor({ state: 'visible', timeout: 15_000 })
        const footerEnvText = (await statusFooter.locator('.thread-status-line span').first().innerText()).trim()
        assert(/^(?:No environment|无环境)$/i.test(footerEnvText),
          `new Session execution settings must not invent an Environment selection: ${footerEnvText}`)

        const composer = activePane.getByRole('textbox', { name: UI_LABELS.composerInput })
        await composer.waitFor({ state: 'visible', timeout: 15_000 })
        await composer.fill(promptText)
        const sendButton = activePane.getByRole('button', { name: UI_LABELS.sendButton })
        const [turnResponse] = await Promise.all([
          page.waitForResponse(response => response.request().method() === 'POST'
            && new URL(response.url()).pathname === `/api/harness/threads/${emptySession.threadId}/turns`),
          sendButton.click(),
        ])
        assert(turnResponse.ok(), `start Thread turn returned ${turnResponse.status()}`)

        // 4. Wait for stable backend completion before asserting the rendered assistant reply.
        await waitForQuiescentThread(apiCtx, emptySession.threadId)
        const assistantReply = await waitForSettledAssistantText(activePane)
        assert(
          assistantReply.includes(mockReply),
          `expected mock reply '${mockReply}', got: ${assistantReply}`,
        )

        const tree = await getSpaceTree(apiCtx, spaceId)
        const createdSession = findSessionInTree(tree.items, sessionTitle)
        assert(createdSession?.harnessSessionId === emptySession.sessionId,
          `created session not found in ChatSpace directory: ${JSON.stringify(tree)}`)
        assert(
          createdSession.environmentId === placement.environmentId
            && createdSession.cwd === placement.cwd,
          `Session directory must preserve explicit Environment placement: ${JSON.stringify(createdSession)}`,
        )
        const persistedSessionTitle = createdSession.sessionTitle
        assert(persistedSessionTitle === sessionTitle, `created Session title mismatch: ${JSON.stringify(createdSession)}`)

        const updatedPaneTitle = (await paneTitle.innerText()).trim()
        assert(
          UI_LABELS.threadPaneTitle.test(updatedPaneTitle),
          `Thread pane title changed unexpectedly after the first turn: ${updatedPaneTitle}`,
        )
        await shot(caseArt, 'chat-space-session-created')

        // 5. 打开设置路由并返回工作区
        await page.getByRole('button', { name: /^(?:Settings|设置)$/ }).click()
        await page.waitForURL(/\/settings\/preferences$/, { timeout: 15_000 })
        await page.locator('main.settings-route').waitFor({ state: 'visible', timeout: 15_000 })
        await shot(caseArt, 'settings-preferences')

        await page.getByRole('button', { name: /^(?:Back|返回)$/ }).click()
        await page.waitForURL(new RegExp(`/spaces/${spaceId}$`), { timeout: 15_000 })
        await page.locator('.chat-space-shell').waitFor({ state: 'visible', timeout: 15_000 })
        await sessionItem.waitFor({ state: 'visible', timeout: 15_000 })
        await shot(caseArt, 'chat-space-returned')

        expectNoFatal(pageErrors, consoleErrors)
      } finally {
        if (spaceId && createdSessionId) {
          await deleteUiChatSpaceSession(apiCtx, spaceId, createdSessionId).catch(() => undefined)
        }
        if (spaceId) await archiveChatSpace(apiCtx, spaceId).catch(() => undefined)
        await apiDeleteByName(args.backendUrl, 'agents', tempAgentName).catch(() => undefined)
        await apiDeleteByName(args.backendUrl, 'models', tempModelName).catch(() => undefined)
        await apiDeleteByName(args.backendUrl, 'providers', tempProviderName).catch(() => undefined)
        await mock.close()
      }
    },
  )

  await run('ui.environments.page_loads', '设置 -> Environments 页渲染卡片与管理弹窗的环境动作', async (caseArt) => {
    await goto('/')
    await signInViaForm()
    await goto('/settings/environments')
    await page.locator('.resource-grid').waitFor({ state: 'visible', timeout: 15_000 })
    const createButton = page.getByRole('button', { name: /新建环境|New Environment/ })
    await createButton.waitFor({ state: 'visible', timeout: 15_000 })
    await assertLeadingCreateCard(page, createButton, 'New Environment')

    const environmentCards = page.locator('.environment-card')
    assert(await environmentCards.count() > 0, 'environments page has no cards')
    const firstCard = environmentCards.filter({ has: page.getByRole('button', { name: /^(?:Manage|管理)(?:\s|$)/ }) }).first()
    assert(await firstCard.count() > 0, 'environments page must expose an active card with Manage')
    const cardActions = firstCard.locator('.resource-card-actions button')
    const collectedLabels = await cardActions.allInnerTexts()

    await firstCard.getByRole('button', { name: /^(?:Manage|管理)(?:\s|$)/ }).click()
    const manageDialog = page.getByRole('dialog')
    await manageDialog.waitFor({ state: 'visible', timeout: 10_000 })
    const modalActionLabels = await manageDialog.locator('.environment-management-actions button').allInnerTexts()
    await shot(caseArt, 'settings-environments-manage')
    await manageDialog.getByRole('button', { name: /^(?:Close|关闭)$/ }).last().click()
    await manageDialog.waitFor({ state: 'detached', timeout: 10_000 })

    const allLabels = [...collectedLabels, ...modalActionLabels]
    assert(
      collectedLabels.length === 4 && modalActionLabels.length === 3 && allLabels.length === 7,
      `active environment card and management modal must expose 4 and 3 actions respectively, got ${JSON.stringify({ card: collectedLabels, modal: modalActionLabels })}`,
    )
    const actionKinds = [
      ['Install', /安装|Install/],
      ['Uninstall', /卸载|Uninstall/],
      ['Edit', /编辑|Edit/],
      ['Manage', /管理|Manage/],
      ['Update Daemon', /更新 Daemon|Update Daemon/],
    ]
    for (const [name, pattern] of actionKinds) {
      assert(
        allLabels.filter((label) => pattern.test(label)).length === 1,
        `environment actions must expose exactly one ${name} action, got ${JSON.stringify(allLabels)}`,
      )
    }
    assert(
      allLabels.filter((label) => /归档|Archive Environment/.test(label)).length === 2,
      `environment card and management modal must each expose Archive, got ${JSON.stringify(allLabels)}`,
    )
    assert(!allLabels.some((label) => /删除|Delete/.test(label)), 'active environment must not expose Delete')

    await shot(caseArt, 'settings-environments')
    expectNoFatal(pageErrors, consoleErrors)
  })

  await run('ui.canvas.function_fake_flow', 'ChatSpace Canvas：绑定 fake-image 编辑保存并运行', async (caseArt) => {
      const catalog = await apiJson(args.backendUrl, 'GET', '/api/canvas/functions')
      const fakeImage = (catalog.json || []).find((item) => item.name === 'fake-image')
      assert(
        fakeImage?.available === true,
        `fake-image Canvas Function must be available (run with --with-canvas-function): ${JSON.stringify(catalog.json?.map((f) => [f.name, f.available]))}`,
      )
      // The add menu binds the first available Function with an IMAGE output.
      const defaultImage = catalog.json.find((item) =>
        item.available !== false && item.outputs?.some((output) => output.kind === 'IMAGE'))
      assert(defaultImage?.name === fakeImage.name, `refusing to run non-fake image Function: ${defaultImage?.name}`)
      await goto('/')
      await signInViaForm()
      const space = await createChatSpace(apiCtx, { title: `E2E Canvas ${stamp}` })
      const { spaceId } = await landInChatSpace(space.id)
      const tree = await getSpaceTree(apiCtx, spaceId)
      const rootGroupId = tree.groups.find((group) => group.parentId == null)?.id ?? null
      const createdCanvas = await apiJson(args.backendUrl, 'POST', `/api/chat-spaces/${encodeURIComponent(spaceId)}/canvases`, {
        groupId: rootGroupId,
        title: `E2E Canvas ${stamp}`,
        expectedTreeVersion: tree.treeVersion,
      }, { 'Idempotency-Key': cid() })
      assert(createdCanvas.status === 200, JSON.stringify(createdCanvas))
      const canvasId = createdCanvas.json.canvasId
      assert(canvasId, JSON.stringify(createdCanvas))
      await goto(`/spaces/${spaceId}`)
      await page.getByRole('treeitem', { name: `E2E Canvas ${stamp}`, exact: true }).click({ timeout: 15_000 })
      const stage = page.locator('#canvasStage')
      await stage.waitFor({ state: 'visible', timeout: 15_000 })
      await stage.locator('.canvas-tool-rail .dock-add').click()
      await stage.getByRole('menuitem').and(stage.locator('[data-add-action="image-function"]')).click()

      const node = stage.locator('.react-flow__node')
      await node.click()
      const prompt = page.getByRole('textbox', { name: /^(?:Prompt|提示词)$/ })
      const editedPrompt = `Free deterministic image ${stamp}`
      await prompt.fill(editedPrompt)
      await node.click({ button: 'right' })
      await page.getByRole('menuitem', { name: /^(?:Run|运行)$/ }).click()

      const image = node.locator('.canvas-resource-media img')
      await image.waitFor({ state: 'visible', timeout: 30_000 })
      await page.waitForFunction(
        (element) => element.complete && element.naturalWidth > 0,
        await image.elementHandle(),
        { timeout: 15_000 },
      )
      const snapshot = await apiJson(args.backendUrl, 'GET', `/api/canvas/canvases/${encodeURIComponent(canvasId)}`)
      assert(snapshot.status === 200, JSON.stringify(snapshot))
      const published = snapshot.json.nodes[0]
      assert(
        snapshot.json.nodes.length === 1
          && published.function?.name === fakeImage.name
          && published.function.args?.prompt === editedPrompt
          && published.run?.status === 'SUCCEEDED'
          && published.resources.length === 1
          && published.resources[0].kind === 'IMAGE'
          && published.resources[0].blobId,
        `fake-image run did not persist the edited prompt and publish one image: ${JSON.stringify(snapshot.json.nodes)}`,
      )
      await shot(caseArt, 'chat-space-canvas')
      await archiveChatSpace(apiCtx, spaceId)
      expectNoFatal(pageErrors, consoleErrors)
    },
    { requiresCanvasFunction: true },
  )

  if (args.real) {
    await run('ui.chat-space.first_send_real', 'ChatSpace 默认新会话窗格首发真实消息并收敛回复', async (caseArt) => {
      const realAgentName = `e2e-ui-real-agent-${stamp}`
      const promptText = `e2e-real-smoke-${stamp} Reply with OK only and do not call tools.`
      const agentCreateRes = await apiJson(args.backendUrl, 'POST', '/api/platform/agents', {
        name: realAgentName,
        description: 'Temporary real UI E2E agent.',
        systemPrompt: 'Reply concisely and never call tools.',
        driver: 'builtin', defaultModelId: realModel.id, variant: args.realModel.variant,
        tools: [], skills: [], subagentIds: [], launchArgs: [],
      })
      assert(
        agentCreateRes.status === 201,
        `failed to create real UI agent '${realAgentName}' (expected 201, got ${agentCreateRes.status})`,
      )
      let spaceId = null
      let createdSessionId = null
      try {
        await goto('/')
        await signInViaForm()
        const placement = await resolveSessionPlacement(apiCtx)
        const space = await createChatSpace(apiCtx, { title: `E2E Real ${stamp}` })
        spaceId = space.id
        const agent = agentCreateRes.json
        const sessionTitle = `E2E Real Session ${stamp}`
        const emptySession = await createChatSpaceSession(apiCtx, spaceId, {
          idempotencyKey: cid(),
          title: sessionTitle,
          environmentId: placement.environmentId,
          cwd: placement.cwd,
          agentId: agent.id,
          contents: null,
        })
        createdSessionId = emptySession.sessionId
        await landInChatSpace(spaceId)
        const sessionItem = page.locator(`[data-tree-row="${emptySession.sessionId}"]`)
        await sessionItem.waitFor({ state: 'visible', timeout: 15_000 })
        await sessionItem.click()

        const composer = page.getByRole('textbox', { name: UI_LABELS.composerInput })
        await composer.waitFor({ state: 'visible', timeout: 15_000 })
        await composer.fill(promptText)
        await page.getByRole('button', { name: /^(?:Send message|发送消息)$/ }).click()
        await page.getByRole('button', { name: UI_LABELS.modelButton })
          .filter({ hasText: `${args.realModel.modelName} (${args.realModel.variant})` })
          .waitFor({ state: 'visible', timeout: 30_000 })
        await shot(caseArt, 'first-send-user')

        const assistantText = await waitForSettledAssistantText(page)
        await shot(caseArt, 'first-send-done')
        assert(/\bOK\b/i.test(assistantText), `expected assistant reply containing OK, got: ${assistantText || '(empty)'}`)
        const tree = await getSpaceTree(apiCtx, spaceId)
        const createdSession = findSessionInTree(tree.items, sessionTitle)
        assert(createdSession?.harnessSessionId === emptySession.sessionId,
          `created Session missing from ChatSpace directory: ${JSON.stringify(tree)}`)
        expectNoFatal(pageErrors, consoleErrors)
      } finally {
        if (spaceId && createdSessionId) {
          await deleteUiChatSpaceSession(apiCtx, spaceId, createdSessionId).catch(() => undefined)
        }
        if (spaceId) await archiveChatSpace(apiCtx, spaceId).catch(() => undefined)
        await apiDeleteByName(args.backendUrl, 'agents', realAgentName).catch(() => undefined)
      }
    })
  }

  await runComposerMatrix({
    apiCtx,
    args,
    backendUrl: args.backendUrl,
    consoleErrors,
    daemonEnv: args.daemonEnv,
    ensureSignedIn,
    expectNoFatal,
    goto,
    page,
    pageErrors,
    run,
    shot,
    stamp,
  })

  const unknownCaseIds = [...selectedCaseIds].filter(
    (caseId) => !registeredCaseIds.has(caseId),
  )
  if (unknownCaseIds.length > 0) {
    await browser.close()
    throw new Error(`unknown UI case id: ${unknownCaseIds.join(', ')}`)
  }
  await browser.close()

  const failed = results.filter((r) => r.status === 'fail')
  const summary = {
    layer: 'L5-ui',
    ...(args.resultsOnly ? {} : { baseUrl: args.baseUrl }),
    totals: {
      total: results.length,
      pass: results.length - failed.length,
      fail: failed.length,
    },
    failedCaseIds: failed.map((r) => r.id),
    results,
  }
  writeReportArtifact(path.join(reportDir, 'ui-summary.json'), `${JSON.stringify(summary, null, 2)}\n`)
  const lines = [
    '# UI E2E Results',
    '',
    ...(args.resultsOnly ? [] : [`- Base: \`${args.baseUrl}\``]),
    `- Totals: total=${summary.totals.total} pass=${summary.totals.pass} fail=${summary.totals.fail}`,
    `- Result: **${failed.length ? 'FAIL' : 'PASS'}**`,
    '',
    ...(args.resultsOnly
      ? ['| Status | Case | Duration |', '| --- | --- | ---: |']
      : ['| Status | Case | Duration | Error |', '| --- | --- | ---: | --- |']),
    ...results.map((r) => {
      if (args.resultsOnly) return `| ${r.status.toUpperCase()} | \`${r.id}\` | ${r.durationMs}ms |`
      let err = (r.error || '').replaceAll('|', '\\|').replaceAll('\n', ' ')
      if (err.length > 100) err = `${err.slice(0, 97)}...`
      return `| ${r.status.toUpperCase()} | \`${r.id}\` | ${r.durationMs}ms | ${err || '-'} |`
    }),
    '',
    ...(args.resultsOnly ? [] : ['Screenshots: `artifacts/ui_*/`', '']),
  ]
  writeReportArtifact(path.join(reportDir, 'ui-report.md'), `${lines.join('\n')}\n`)
  if (!args.resultsOnly) console.log(`\nUI report: ${path.join(reportDir, 'ui-report.md')}`)
  console.log(`total=${results.length} pass=${summary.totals.pass} fail=${summary.totals.fail}`)
  return failed.length ? 1 : 0
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
  const argv = process.argv.slice(2)
  main(argv).then(
    (code) => process.exit(code),
    (err) => {
      console.error(argv.includes('--results-only') ? 'E2E UI could not complete' : redactSecrets(err?.stack || String(err)))
      process.exit(2)
    },
  )
}
