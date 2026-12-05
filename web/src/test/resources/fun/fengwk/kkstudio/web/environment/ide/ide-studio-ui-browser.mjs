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

function createEventsDecoder() {
  let streamId = null
  const buffers = { sent: Buffer.alloc(0), received: Buffer.alloc(0) }
  return (payload, direction) => {
    const bytes = Buffer.from(payload)
    if (bytes.length < 14 || bytes.readUInt16BE(0) !== bytes.length - 2) return []
    const frame = bytes.subarray(2)
    if (frame[0] !== 1 || frame.length !== 12 + frame.readUInt32BE(8)) return []
    const type = frame[1]
    const id = frame.readUInt32BE(4)
    const body = frame.subarray(12)
    if (type === 1 && body.length >= 7 && body[0] === 6 && body.subarray(1, 7).toString() === 'events') {
      streamId = id
      return []
    }
    if (type !== 0 || id !== streamId) return []
    let buffered = Buffer.concat([buffers[direction], body])
    const messages = []
    while (buffered.length >= 4) {
      const length = buffered.readUInt32BE(0)
      if (length === 0 || length > 16 * 1024 * 1024) return []
      if (buffered.length < 4 + length) break
      messages.push(buffered.subarray(4, 4 + length).toString('utf8'))
      buffered = buffered.subarray(4 + length)
    }
    buffers[direction] = buffered
    return messages
  }
}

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
  const viewGets = []
  let order = 0
  const sockets = []
  let wsClosed = 0
  const wsErrors = []
  const ideUseRevisions = []
  let documentLoads = 0
  page.on('load', () => {
    documentLoads += 1
  })
  page.on('websocket', socket => {
    if (socket.url() !== `${baseUrl.replace(/^http/, 'ws')}/ws/client`) return
    sockets.push(socket)
    const decodeEvents = createEventsDecoder()
    socket.on('close', () => {
      wsClosed += 1
    })
    socket.on('framesent', ({ payload }) => {
      for (const text of decodeEvents(payload, 'sent')) {
        const frame = JSON.parse(text)
        if (frame.type === 'ide-use') {
          ideUseRevisions.push(BigInt(frame.revision))
          for (const view of frame.views) {
            if (view.action != null) {
              intents.push({ socket, browserSessionId: frame.browserSessionId, revision: frame.revision, order: ++order, view })
            }
          }
        }
      }
    })
    socket.on('framereceived', ({ payload }) => {
      for (const text of decodeEvents(payload, 'received')) {
        const frame = JSON.parse(text)
        if (frame.type === 'ide-use-accepted') {
          for (const intent of frame.intents) {
            acks.push({ socket, revision: frame.revision, order: ++order, intent })
          }
        } else if (frame.type === 'error') {
          wsErrors.push({ code: frame.code, resource: frame.resource ?? null })
        }
      }
    })
  })
  page.on('request', request => {
    const url = new URL(request.url())
    const viewId = url.pathname.match(/^\/api\/ide\/environments\/[^/]+\/views\/([^/]+)$/)?.[1]
    if (url.origin === baseUrl && viewId != null) {
      if (request.method() === 'PUT') {
        puts.push({ request, viewId, order: ++order })
      } else if (request.method() === 'GET') {
        viewGets.push({ viewId })
      }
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
    check(sockets.length === 1 && sent[0].socket === sockets[0], 'ExpectedSingleEventsSocket')
    check(sent[0].view.environmentId === environmentId && sent[0].view.action === action
      && sent[0].browserSessionId === body.browserSessionId
      && sent[0].socket === accepted[0].socket && sent[0].revision === accepted[0].revision
      && accepted[0].intent.intentRevision === body.intentRevision
      && sent[0].order < accepted[0].order && accepted[0].order < putOrder, 'AckMustPrecedePut')
    if (action === 'resume') {
      check(body.expectedBindingEpoch === previous.bindingEpoch
        && body.expectedDaemonInstanceId === previous.daemonInstanceId, 'ResumeBindingMismatch')
      check(viewGets.length === 0, 'UnexpectedViewPreReadGet')
    }

    emit({ event: 'studio-ui-timing', metrics: {
      view: name === 'warm-second-window' ? 'B' : 'A', action, bindingEpoch,
      intentCount: sent.length, intentAckCount: accepted.length, putCount: attempt.length,
      eventsSocketCount: sockets.length, documentLoadCount: documentLoads, viewGetCount: viewGets.length,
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
  await page.evaluate(() => { window.__studioSameDocumentMarker = 'same-doc-marker' })
  await page.getByRole('button', { name: 'IDE benchmark', exact: true }).click()
  await page.getByRole('menu', { name: 'Workspaces', exact: true })
    .getByRole('menuitem', { name: 'IDE resume', exact: true }).click()
  await page.getByRole('button', { name: 'IDE resume', exact: true }).waitFor({ state: 'visible' })
  check(await page.evaluate(() => window.__studioSameDocumentMarker === 'same-doc-marker'),
    'ExpectedSameDocumentAcrossSpaceSwitch')
  check(documentLoads === 1, 'ExpectedNoDocumentReloadAcrossSpaceSwitch')
  check(new URL(page.url()).pathname === `/workspaces/${config.resumeWorkspaceId}`,
    'ExpectedResumeWorkspaceUrl')
  check(sockets.length === 1 && wsClosed === 0, 'ExpectedSingleEventsSocketAcrossSpaceSwitch')
  check(wsErrors.length === 0, 'UnexpectedEventsSocketError')

  await page.getByRole('button', { name: 'IDE Windows', exact: true }).click()
  const row = page.getByRole('dialog', { name: 'IDE Windows' }).locator(`[data-view-id="${first.viewId}"]`)
  await row.waitFor({ state: 'visible', timeout: 15_000 })
  await row.getByText('Current tab', { exact: true }).waitFor({ state: 'visible' })
  const resumeBtn = row.getByRole('button', { name: 'Resume', exact: true })
  check(await resumeBtn.isVisible(), 'ResumeButtonNotVisible')
  const resumed = await measure('warm-original-window-resume', 'resume', () => resumeBtn.click(), first)
  check(resumed.viewId === first.viewId && resumed.browserSessionId === first.browserSessionId,
    'ExpectedOriginalWindowAndBrowserSession')
  check(puts.length === 3, 'ExpectedThreeTotalViewPuts')
  check(viewGets.length === 0, 'UnexpectedViewPreReadGet')
  check(sockets.length === 1 && wsClosed === 0, 'ExpectedSingleEventsSocket')
  check(wsErrors.length === 0, 'UnexpectedEventsSocketError')
  check(documentLoads === 1, 'ExpectedSameDocumentAfterResume')
  check(await page.evaluate(() => window.__studioSameDocumentMarker === 'same-doc-marker'),
    'ExpectedSameDocumentMarkerAfterResume')
  check(ideUseRevisions.length >= 4 && ideUseRevisions.every((rev, index) => (
    index === 0 ? rev === 1n : rev > ideUseRevisions[index - 1]
  )), 'ExpectedMonotonicIdeUseRevisions')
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
