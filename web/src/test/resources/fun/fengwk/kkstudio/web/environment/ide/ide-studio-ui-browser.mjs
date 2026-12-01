// Drives the built Studio SPA with the real acceptance App; only observes traffic.
import { createRequire } from 'node:module'
import { createInterface } from 'node:readline'
import { resolve } from 'node:path'

const emit = frame => process.stdout.write(`${JSON.stringify(frame)}\n`)
let stage = 'config'
function at(name) {
  stage = name
  emit({ event: 'stage', stage })
}

function check(value, label) {
  if (!value) throw Object.assign(new Error(label), { name: label })
}

const uuid = value => typeof value === 'string' && /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(value)
const epoch = value => typeof value === 'string' && /^[1-9][0-9]*$/.test(value)
const durations = ['t1MinusT0Ms', 't2MinusT1Ms', 't3MinusT2Ms', 't4MinusT3Ms', 'totalMs']

async function observe(context, config, lines) {
  const { baseUrl, environmentId, workspaceId } = config
  const separator = config.accountCookie.indexOf('=')
  check(separator > 0, 'InvalidAccountCookie')
  await context.addCookies([{
    name: config.accountCookie.slice(0, separator),
    value: config.accountCookie.slice(separator + 1),
    url: baseUrl, httpOnly: true, sameSite: 'Lax',
  }])
  const page = await context.newPage()
  const intents = []
  const acks = []
  const puts = []
  let order = 0
  page.on('websocket', socket => {
    if (socket.url() !== `${baseUrl.replace(/^http/, 'ws')}/ws/events`) return
    socket.on('framesent', ({ payload }) => {
      const frame = JSON.parse(payload)
      if (frame.type === 'ide-use') {
        for (const view of frame.views) {
          if (view.action != null) {
            intents.push({ socket, browserSessionId: frame.browserSessionId, revision: frame.revision, order: ++order, view })
          }
        }
      }
    })
    socket.on('framereceived', ({ payload }) => {
      const frame = JSON.parse(payload)
      if (frame.type === 'ide-use-accepted') {
        for (const intent of frame.intents) {
          acks.push({ socket, revision: frame.revision, order: ++order, intent })
        }
      }
    })
  })
  page.on('request', request => {
    const url = new URL(request.url())
    const viewId = url.pathname.match(/^\/api\/ide\/environments\/[^/]+\/views\/([^/]+)$/)?.[1]
    if (request.method() === 'PUT' && url.origin === baseUrl && viewId != null) {
      puts.push({ request, viewId, order: ++order })
    }
  })

  async function measure(name, action, click, previous) {
    at(name)
    const putStart = puts.length
    const timing = page.waitForEvent('console', {
      predicate: msg => msg.type() === 'info' && msg.text().startsWith('[ide-timing] '),
      timeout: 60_000,
    })
    const [message] = await Promise.all([timing, click()])
    at(`${name}-verify`)
    const result = await message.args()[1].jsonValue()
    const { viewId, claimId, bindingEpoch } = result
    check(result.environmentId === environmentId && uuid(viewId) && uuid(claimId)
      && epoch(bindingEpoch) && result.action === action && result.stage === 'T4_WORKBENCH_READY', 'InvalidTimingIdentity')
    // The native ready message can precede the iframe load event; keep T4−T3 signed.
    check(durations.every(key => Number.isInteger(result[key])) && result.totalMs > 0
      && durations.filter(key => key !== 't4MinusT3Ms').every(key => result[key] >= 0)
      && Math.abs(durations.slice(0, -1).reduce((sum, key) => sum + result[key], 0) - result.totalMs) <= 2,
    'InvalidTimingDurations')
    if (previous) {
      check(claimId !== previous.claimId, 'ClaimMustChange')
      check(action === 'resume'
        ? viewId === previous.viewId && BigInt(bindingEpoch) > BigInt(previous.bindingEpoch)
        : viewId !== previous.viewId, 'UnexpectedViewOrEpoch')
    }

    const iframe = page.locator(`iframe[data-testid="ide-iframe"][data-ide-view="${viewId}"][data-loaded="true"][data-ready="true"]`)
    await iframe.waitFor({ state: 'visible' })
    await iframe.contentFrame().locator('.monaco-workbench').waitFor({ state: 'visible' })

    const attempt = puts.slice(putStart)
    check(attempt.length === 1 && attempt[0].viewId === viewId, 'ExpectedOneViewPut')
    const [{ request, order: putOrder }] = attempt
    check(new URL(request.url()).pathname === `/api/ide/environments/${environmentId}/views/${viewId}`, 'UnexpectedPutTarget')
    const body = request.postDataJSON()
    check(body.claimId === claimId && body.action === action, 'PutMismatch')
    const response = await request.response()
    check(response?.ok(), 'PutFailed')
    const binding = await response.json()
    check(binding.environmentId === environmentId && binding.viewId === viewId && binding.claimId === claimId
      && binding.bindingEpoch === bindingEpoch && binding.browserSessionId === body.browserSessionId, 'BindingMismatch')
    if (previous) {
      check(binding.browserSessionId === previous.browserSessionId
        && binding.daemonInstanceId === previous.daemonInstanceId, 'ExpectedSameTabAndDaemon')
    }

    // Ignore bound usage refreshes and join the blocking intent ACK to the exact PUT revision.
    const sent = intents.filter(({ view }) => view.viewId === viewId && view.claimId === claimId)
    const accepted = acks.filter(({ intent }) => intent.viewId === viewId && intent.claimId === claimId)
    check(sent.length === 1 && accepted.length === 1, 'ExpectedOneIntentAndAck')
    check(sent[0].view.environmentId === environmentId && sent[0].view.action === action
      && sent[0].browserSessionId === body.browserSessionId
      && sent[0].socket === accepted[0].socket && sent[0].revision === accepted[0].revision
      && accepted[0].intent.intentRevision === body.intentRevision
      && sent[0].order < accepted[0].order && accepted[0].order < putOrder, 'AckMustPrecedePut')
    if (action === 'resume') {
      check(body.expectedBindingEpoch === previous.bindingEpoch
        && body.expectedDaemonInstanceId === previous.daemonInstanceId, 'ResumeBindingMismatch')
    }

    emit({ event: 'studio-ui-timing', metrics: {
      view: name === 'warm-second-window' ? 'B' : 'A', action, bindingEpoch,
      intentCount: sent.length, intentAckCount: accepted.length, putCount: attempt.length,
      ...Object.fromEntries(durations.map(key => [key, result[key]])),
    } })
    const next = await lines.next()
    check(!next.done && JSON.parse(next.value).continue === true, 'ProtocolError')
    return { viewId, claimId, bindingEpoch, browserSessionId: binding.browserSessionId, daemonInstanceId: binding.daemonInstanceId }
  }

  at('studio-workspace')
  await page.goto(`${baseUrl}/workspaces/${workspaceId}`)
  const open = page.getByRole('button', { name: /^Open VS Code in / })
  const first = await measure('cold-open', 'create', () => open.click())
  at('split-pane')
  await page.getByRole('button', { name: 'Split right', exact: true }).click()
  await measure('warm-second-window', 'create', () => open.click(), first)

  at('resume-inventory')
  // Keep the same tab recovery state but enter a workspace with no panes to auto-resume.
  await page.goto(`${baseUrl}/workspaces/${config.resumeWorkspaceId}`)
  await page.getByRole('button', { name: 'IDE Windows', exact: true }).click()
  const row = page.getByRole('dialog', { name: 'IDE Windows' }).locator(`[data-view-id="${first.viewId}"]`)
  await measure('warm-original-window-resume', 'resume', () => row.getByRole('button', { name: 'Resume' }).click(), first)
  check(puts.length === 3, 'ExpectedThreeTotalViewPuts')
}

const reader = createInterface({ input: process.stdin })
let browser
try {
  const lines = reader[Symbol.asyncIterator]()
  const config = JSON.parse((await lines.next()).value)
  check(/^http:\/\/127\.0\.0\.1:[0-9]+$/.test(config.baseUrl), 'StudioMustBeLoopback')
  const { chromium } = createRequire(import.meta.url)(resolve(config.playwrightModule))
  at('launch-chromium')
  // Send non-loopback HTTP/WS traffic to a closed local proxy without intercepting Studio requests.
  browser = await chromium.launch({ proxy: { server: 'http://127.0.0.1:1', bypass: '127.0.0.1' } })
  const context = await browser.newContext({ locale: 'en-US', viewport: { width: 1600, height: 1000 } })
  await observe(context, config, lines)
  emit({ event: 'done' })
} catch (error) {
  const detail = /^[A-Za-z0-9_-]{1,60}$/.test(error?.name) ? error.name : 'Error'
  emit({ event: 'failure', stage, detail })
  process.exitCode = 1
} finally {
  reader.close()
  await browser?.close()
}
