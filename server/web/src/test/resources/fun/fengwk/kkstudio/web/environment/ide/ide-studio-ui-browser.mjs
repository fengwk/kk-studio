// Drives the built Studio SPA with the real acceptance App; only observes traffic.
import { createRequire } from 'node:module'
import { createInterface } from 'node:readline'
import { setTimeout as delay } from 'node:timers/promises'
import { chmodSync, writeFileSync } from 'node:fs'
import { dirname, resolve, sep } from 'node:path'

const emit = frame => process.stdout.write(`${JSON.stringify(frame)}\n`)
let stage = 'config'
let tracePath
let diagnosticPage
const traceEvents = []
function recordTrace(event, details = {}) {
  traceEvents.push({
    atMs: Number(process.hrtime.bigint() / 1_000_000n),
    atWallMs: Date.now(),
    event,
    ...details,
  })
}
function saveTrace() {
  if (!tracePath) return
  writeFileSync(tracePath, `${JSON.stringify(traceEvents, null, 2)}\n`, { mode: 0o600 })
  chmodSync(tracePath, 0o600)
}
function at(name) {
  stage = name
  emit({ event: 'stage', stage })
}

const diagnosticStages = /^(?:native-|wait-for-second-workbench|inventory-original-focus)/

async function captureFailureDiagnostics(force = false) {
  if (!diagnosticPage || (!force && !diagnosticStages.test(stage))) {
    return null
  }
  const diagnosticsPath = resolve(dirname(tracePath), `studio-ui-failure-${process.pid}-${Date.now()}.png`)
  const deadline = Date.now() + 5_000
  let screenshotCaptured = false
  const bounded = promise => new Promise((resolvePromise, rejectPromise) => {
    const remaining = deadline - Date.now()
    if (remaining <= 0) {
      rejectPromise(new Error('DiagnosticCaptureTimedOut'))
      return
    }
    const timer = setTimeout(() => rejectPromise(new Error('DiagnosticCaptureTimedOut')), remaining)
    promise.then(resolvePromise, rejectPromise).finally(() => clearTimeout(timer))
  })
  try {
    const screenshot = await bounded(diagnosticPage.screenshot({ timeout: 1_500 }))
    writeFileSync(diagnosticsPath, screenshot, { mode: 0o600 })
    chmodSync(diagnosticsPath, 0o600)
    screenshotCaptured = true
    const topDocument = await bounded(diagnosticPage.evaluate(() => {
      const element = document.activeElement
      const quickInput = document.querySelector('.quick-input-widget')
      const isVisible = node => {
        if (!node) return false
        const style = getComputedStyle(node)
        const rect = node.getBoundingClientRect()
        return style.visibility !== 'hidden' && style.display !== 'none' && rect.width > 0 && rect.height > 0
      }
      return {
        activeElement: element ? {
          tag: element.tagName,
          role: element.getAttribute('role'),
          class: typeof element.className === 'string' ? element.className : null,
          ariaLabel: element.getAttribute('aria-label'),
        } : null,
        quickInputVisible: isVisible(quickInput),
      }
    }))
    const iframes = []
    for (const frame of diagnosticPage.frames()) {
      if (frame === diagnosticPage.mainFrame()) continue
      try {
        const frameElement = await bounded(frame.frameElement())
        const identity = await bounded(frameElement.evaluate(element => ({
          isIde: element.getAttribute('data-testid') === 'ide-iframe',
          viewId: element.getAttribute('data-ide-view'),
        })))
        if (!identity.isIde) continue
        const state = await bounded(frame.evaluate(() => {
          const element = document.activeElement
          const quickInput = document.querySelector('.quick-input-widget')
          const style = quickInput ? getComputedStyle(quickInput) : null
          const rect = quickInput?.getBoundingClientRect()
          return {
            activeElement: element ? {
              tag: element.tagName,
              role: element.getAttribute('role'),
              class: typeof element.className === 'string' ? element.className : null,
              ariaLabel: element.getAttribute('aria-label'),
            } : null,
            quickInputVisible: Boolean(quickInput && style.visibility !== 'hidden'
              && style.display !== 'none' && rect.width > 0 && rect.height > 0),
            documentHasFocus: document.hasFocus(),
          }
        }))
        iframes.push({ viewId: identity.viewId, ...state })
      } catch {
        iframes.push({ unavailable: true })
      }
    }
    return { screenshot: diagnosticsPath, topDocument, iframes }
  } catch {
    return screenshotCaptured ? { screenshot: diagnosticsPath, metadataUnavailable: true } : null
  }
}

function check(value, label) {
  if (!value) throw Object.assign(new Error(label), { name: label })
}

async function safeHttpProblemName(response, prefix) {
  const labels = [prefix, `Http${response?.status() ?? 'NoResponse'}`]
  try {
    const problem = await response.json()
    for (const field of ['code', 'reason']) {
      const value = problem?.[field]
      if (typeof value === 'string' && /^[A-Za-z0-9_-]{1,24}$/.test(value)) {
        labels.push(value)
      }
    }
  } catch {
    labels.push('UnparseableProblem')
  }
  return labels.join('_').slice(0, 60)
}

const uuid = value => typeof value === 'string' && /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(value)
const epoch = value => typeof value === 'string' && /^[1-9][0-9]*$/.test(value)
const durations = ['t1MinusT0Ms', 't2MinusT1Ms', 't3MinusT2Ms', 't4MinusT3Ms', 'totalMs']

function studioProxy({ baseUrl, ideOrigin, lanHttp }) {
  const origin = new URL(baseUrl)
  const ide = new URL(ideOrigin)
  check(origin.protocol === 'http:' && origin.port && origin.origin === baseUrl, 'StudioMustUseHttpOrigin')
  check(ide.protocol === 'http:' && ide.hostname === origin.hostname && ide.port
    && ide.port !== origin.port && ide.origin === ideOrigin, 'IdeMustUseSameHostHttpOrigin')
  if (lanHttp) {
    const [a, b] = origin.hostname.split('.').map(Number)
    check(/^\d+\.\d+\.\d+\.\d+$/.test(origin.hostname)
      && (a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168)), 'StudioMustUsePrivateIpv4')
  } else {
    check(origin.hostname === '127.0.0.1' || origin.hostname === 'localhost', 'StudioMustBeLoopback')
  }
  // Block arbitrary loopback traffic while allowing only the Studio UI and its IDE gateway.
  return {
    server: 'http://127.0.0.1:1',
    bypass: lanHttp ? `<-loopback>;${origin.host};${ide.host}` : origin.hostname,
  }
}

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
  const { baseUrl, ideOrigin, environmentId, workspaceId, otherWorkspaceId, lanHttp, nativeActionDirectory } = config
  let lanContext = {}
  let coldNavigationEvidence
  const separator = config.accountCookie.indexOf('=')
  check(separator > 0, 'InvalidAccountCookie')
  await context.addCookies([{
    name: config.accountCookie.slice(0, separator),
    value: config.accountCookie.slice(separator + 1),
    url: baseUrl, httpOnly: true, sameSite: 'Lax',
  }])
  const page = await context.newPage()
  diagnosticPage = page
  const bindingEpochByView = new Map()
  let browserFocusTraceCount = 0
  let browserFocusTraceOverflowRecorded = false
  const maxBrowserFocusTraceEvents = 2_000
  await context.exposeBinding('recordIdeFocusTrace', async ({ frame }, observation) => {
    if (!observation || typeof observation.event !== 'string'
      || !/^(?:document-start|dom-content-loaded|window-load|pagehide|pageshow|window-focus|window-blur|document-focusin|document-focusout|palette-state)$/.test(observation.event)) {
      return
    }
    if (browserFocusTraceCount >= maxBrowserFocusTraceEvents) {
      if (!browserFocusTraceOverflowRecorded) {
        browserFocusTraceOverflowRecorded = true
        recordTrace('browser-focus-trace-capped', { limit: maxBrowserFocusTraceEvents })
      }
      return
    }
    browserFocusTraceCount += 1
    let frameKind = frame === page.mainFrame() ? 'top' : 'subframe'
    let viewId = null
    let paneId = null
    let paneActive = null
    let activePaneId = null
    if (frameKind === 'subframe') {
      for (let ancestor = frame; ancestor?.parentFrame(); ancestor = ancestor.parentFrame()) {
        try {
          const owner = await ancestor.frameElement()
          const identity = await owner.evaluate(element => {
            const pane = element.closest('section[data-pane-id]')
            const activePane = document.querySelector('section[data-pane-active]')
            return {
              isIde: element.getAttribute('data-testid') === 'ide-iframe',
              viewId: element.getAttribute('data-ide-view'),
              paneId: pane?.getAttribute('data-pane-id') ?? null,
              paneActive: pane?.hasAttribute('data-pane-active') ?? false,
              activePaneId: activePane?.getAttribute('data-pane-id') ?? null,
            }
          })
          if (identity.isIde) {
            frameKind = 'ide'
            viewId = uuid(identity.viewId) ? identity.viewId : null
            paneId = uuid(identity.paneId) ? identity.paneId : null
            paneActive = identity.paneActive
            activePaneId = uuid(identity.activePaneId) ? identity.activePaneId : null
            break
          }
        } catch {
          // A frame can detach while its document is navigating.
        }
      }
    } else {
      try {
        const active = await page.evaluate(() => {
          const pane = document.querySelector('section[data-pane-active]')
          const iframe = pane?.querySelector('iframe[data-testid="ide-iframe"]')
          return {
            paneId: pane?.getAttribute('data-pane-id') ?? null,
            viewId: iframe?.getAttribute('data-ide-view') ?? null,
          }
        })
        paneId = uuid(active.paneId) ? active.paneId : null
        activePaneId = paneId
        viewId = uuid(active.viewId) ? active.viewId : null
      } catch {
        // The top document can be between navigations.
      }
    }
    const epoch = viewId == null ? null : bindingEpochByView.get(viewId) ?? null
    recordTrace('browser-focus', {
      transition: observation.event,
      frame: frameKind,
      viewId,
      bindingEpoch: epoch,
      paneId,
      paneActive,
      activePaneId,
      navigationType: ['navigate', 'reload', 'back_forward', 'prerender'].includes(observation.navigationType)
        ? observation.navigationType : null,
      eventWallMs: Number.isSafeInteger(observation.eventWallMs) ? observation.eventWallMs : null,
      eventMonotonicMs: Number.isFinite(observation.eventMonotonicMs) && observation.eventMonotonicMs >= 0
        ? observation.eventMonotonicMs : null,
      focused: typeof observation.focused === 'boolean' ? observation.focused : undefined,
      visible: typeof observation.visible === 'boolean' ? observation.visible : undefined,
    })
  })
  await context.addInitScript(({ studioOrigin, ideOrigin }) => {
    if (location.origin !== studioOrigin && location.origin !== ideOrigin) return
    const send = (event, details = {}) => {
      try {
        void window.recordIdeFocusTrace({
          event,
          navigationType: performance.getEntriesByType('navigation')[0]?.type,
          eventWallMs: Date.now(),
          eventMonotonicMs: performance.now(),
          ...details,
        }).catch(() => {})
      } catch {
        // Observational tracing must not affect the page.
      }
    }
    let paletteState = null
    const inspectPalette = () => {
      const palette = document.querySelector('.quick-input-widget')
      if (!palette) {
        if (paletteState === true) {
          paletteState = false
          send('palette-state', { visible: false })
        }
        return
      }
      const style = getComputedStyle(palette)
      const rect = palette.getBoundingClientRect()
      const visible = style.visibility !== 'hidden' && style.display !== 'none'
        && rect.width > 0 && rect.height > 0
      if (paletteState !== visible) {
        paletteState = visible
        send('palette-state', { visible })
      }
    }
    send('document-start', { focused: document.hasFocus() })
    window.addEventListener('focus', () => send('window-focus', { focused: true }))
    window.addEventListener('blur', () => send('window-blur', { focused: false }))
    document.addEventListener('focusin', () => send('document-focusin', { focused: true }))
    document.addEventListener('focusout', () => send('document-focusout', { focused: false }))
    window.addEventListener('pagehide', () => send('pagehide'))
    window.addEventListener('pageshow', () => send('pageshow', { focused: document.hasFocus() }))
    document.addEventListener('DOMContentLoaded', () => {
      send('dom-content-loaded', { focused: document.hasFocus() })
      if (location.origin !== ideOrigin) return
      inspectPalette()
      new MutationObserver(records => {
        const palette = document.querySelector('.quick-input-widget')
        const affected = records.some(record => {
          if (palette && (record.target === palette || palette.contains(record.target)
            || record.target.contains?.(palette))) {
            return true
          }
          return record.type === 'childList' && [...record.addedNodes, ...record.removedNodes].some(node => (
            node.nodeType === Node.ELEMENT_NODE
              && (node.matches('.quick-input-widget') || node.querySelector('.quick-input-widget'))
          ))
        })
        if (affected) inspectPalette()
      }).observe(document, {
        attributes: true, attributeFilter: ['class', 'style', 'hidden', 'aria-hidden'],
        childList: true, subtree: true,
      })
    }, { once: true })
    window.addEventListener('load', () => {
      send('window-load', { focused: document.hasFocus() })
      inspectPalette()
    }, { once: true })
  }, { studioOrigin: baseUrl, ideOrigin })
  const intents = []
  const acks = []
  const puts = []
  const viewGets = []
  const viewCloses = []
  let order = 0
  const sockets = []
  const connections = new Map()
  let wsClosed = 0
  const wsErrors = []
  const ideUseRevisions = []
  let documentLoads = 0
  page.on('load', () => {
    documentLoads += 1
  })
  page.on('websocket', socket => {
    const url = new URL(socket.url())
    if (url.origin !== baseUrl.replace(/^http/, 'ws') || url.pathname !== '/ws/client') return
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
          recordTrace('ide-use-sent', {
            revision: frame.revision,
            views: frame.views.map(view => ({
              environmentId: view.environmentId,
              viewId: view.viewId,
              action: view.action ?? null,
              bindingEpoch: view.bindingEpoch ?? null,
            })),
          })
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
        if (frame.type === 'connected') {
          connections.set(socket, frame.connectionId)
        } else if (frame.type === 'ide-use-accepted') {
          recordTrace('ide-use-accepted', {
            revision: frame.revision,
            intents: frame.intents.map(intent => ({
              viewId: intent.viewId,
              intentRevision: intent.intentRevision,
            })),
          })
          for (const intent of frame.intents) {
            acks.push({ socket, revision: frame.revision, order: ++order, intent })
          }
        } else if (frame.type === 'error') {
          wsErrors.push({ code: frame.code, resource: frame.resource ?? null })
        }
      }
    })
  })
  let consoleCount = 0
  page.on('console', async message => {
    // ConsoleMessage has no frame accessor. Read just the managed identity in the
    // argument's execution context, not the latest epoch of a reloaded iframe.
    if (message.location().url.startsWith(`${ideOrigin}/`) && consoleCount++ < 10_000) {
      const identity = await message.args()[0]?.evaluate(() => {
        const settings = document.getElementById('vscode-workbench-web-configuration')?.dataset.settings
        const managed = settings && JSON.parse(settings).productConfiguration?.studioManagedView
        return { viewId: managed?.viewId, bindingEpoch: managed?.bindingEpoch }
      }).catch(() => null) // Workers and outgoing documents may have no live DOM.
      recordTrace('ide-console', {
        eventWallMs: message.timestamp(), level: message.type(),
        viewId: uuid(identity?.viewId) ? identity.viewId : null,
        bindingEpoch: epoch(identity?.bindingEpoch) ? identity.bindingEpoch : null,
        text: message.text().replace(/(?:https?|wss?):\/\/\S+/gi, '[url]')
          .replace(/\b[\w+./=-]{32,}/g, '[redacted]').slice(0, 1024),
      })
    }
    if (message.type() === 'debug'
      && /^\[folder-picker\] (pointerdown|pointerup|click) (ok|other) rows=\d+ active=\d+$/.test(message.text())) {
      recordTrace('folder-picker', { eventWallMs: message.timestamp(), detail: message.text() })
    }
    if (message.type() !== 'info') return
    try {
      if (message.text().startsWith('[ide-timing] ')) {
        const timing = await message.args()[1].jsonValue()
        if (uuid(timing.viewId) && epoch(timing.bindingEpoch)) {
          bindingEpochByView.set(timing.viewId, timing.bindingEpoch)
        }
        recordTrace('workbench-timing', {
          environmentId: timing.environmentId,
          viewId: timing.viewId,
          bindingEpoch: timing.bindingEpoch,
          action: timing.action,
          stage: timing.stage,
          t1MinusT0Ms: timing.t1MinusT0Ms,
          t2MinusT1Ms: timing.t2MinusT1Ms,
          t3MinusT2Ms: timing.t3MinusT2Ms,
          t4MinusT3Ms: timing.t4MinusT3Ms,
          totalMs: timing.totalMs,
        })
      }
    } catch {
      recordTrace('browser-trace-payload-unavailable')
    }
  })
  page.on('response', response => {
    const request = response.request()
    const url = new URL(response.url())
    if (request.isNavigationRequest()) {
      recordTrace('navigation-response', { origin: url.origin, path: url.pathname, status: response.status() })
    }
    const viewId = url.pathname.match(/^\/api\/ide\/environments\/[^/]+\/views\/([^/]+)$/)?.[1]
    if (url.origin !== baseUrl || request.method() !== 'PUT' || viewId == null) return
    const body = request.postDataJSON()
    recordTrace('view-put-response', {
      viewId,
      action: body?.action ?? null,
      intentRevision: body?.intentRevision ?? null,
      status: response.status(),
    })
  })
  page.on('request', request => {
    const url = new URL(request.url())
    if (request.isNavigationRequest()) {
      recordTrace('navigation-request', { origin: url.origin, path: url.pathname, method: request.method() })
    }
    const viewId = url.pathname.match(/^\/api\/ide\/environments\/[^/]+\/views\/([^/]+)$/)?.[1]
    if (url.origin === baseUrl && request.method() === 'POST'
      && /^\/api\/ide\/environments\/[^/]+\/views\/[^/]+\/close$/.test(url.pathname)) {
      viewCloses.push(url.pathname)
    }
    if (url.origin === baseUrl && viewId != null) {
      if (request.method() === 'PUT') {
        const body = request.postDataJSON()
        puts.push({ request, viewId, order: ++order })
        recordTrace('view-put-sent', {
          viewId,
          action: body?.action ?? null,
          intentRevision: body?.intentRevision ?? null,
        })
      } else if (request.method() === 'GET') {
        viewGets.push({ viewId })
      }
    }
  })

  const readyFrame = (viewId) => page.locator(`iframe[data-testid="ide-iframe"][data-ide-view="${viewId}"][data-loaded="true"][data-ready="true"]`)
  const paneState = () => page.evaluate(() => [...document.querySelectorAll('section[data-pane-id]')].map(pane => {
    const frame = pane.querySelector('iframe[data-testid="ide-iframe"]')
    return {
      paneId: pane.getAttribute('data-pane-id'),
      active: pane.hasAttribute('data-pane-active'),
      hidden: pane.hasAttribute('hidden'),
      contentKind: frame ? 'ide-iframe' : pane.querySelector('.ws-empty-pane') ? 'empty' : 'other',
      viewId: frame?.getAttribute('data-ide-view') ?? null,
      loaded: frame?.getAttribute('data-loaded') === 'true',
      ready: frame?.getAttribute('data-ready') === 'true',
    }
  }))
  const recordPaneState = async label => recordTrace('pane-state', {
    label,
    panes: await paneState(),
    pickerOpen: await page.getByRole('dialog', { name: 'Open in pane' }).count() > 0,
  })

  async function nextTiming(expectedViewId) {
    recordTrace('workbench-timing-wait-started', { expectedViewId: expectedViewId ?? null })
    const message = await page.waitForEvent('console', {
      predicate: async msg => msg.type() === 'info' && msg.text().startsWith('[ide-timing] ')
        && (expectedViewId == null || (await msg.args()[1].jsonValue()).viewId === expectedViewId),
      timeout: 60_000,
    })
    const result = await message.args()[1].jsonValue()
    recordTrace('workbench-timing-wait-completed', {
      viewId: result.viewId,
      stage: result.stage,
      totalMs: result.totalMs,
    })
    return result
  }

  function verifyIntent(action, claimId, viewId, body, putOrder, socket) {
    const sent = intents.filter(({ view }) => view.viewId === viewId && view.claimId === claimId)
    const accepted = acks.filter(({ intent }) => intent.viewId === viewId && intent.claimId === claimId)
    check(sent.length === 1 && accepted.length === 1, 'ExpectedOneIntentAndAckPerClaim')
    check(sent[0].socket === socket && sent[0].socket === accepted[0].socket
      && sent[0].view.environmentId === environmentId && sent[0].view.action === action
      && !Object.hasOwn(sent[0].view, 'chatSpaceId') && sent[0].browserSessionId === body.browserSessionId
      && sent[0].revision === accepted[0].revision && accepted[0].intent.intentRevision === body.intentRevision
      && sent[0].order < accepted[0].order && accepted[0].order < putOrder, 'AckMustPrecedePut')
  }

  async function verifyBinding(view, action, result, putStart, previous, afterReload = false) {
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

    const iframe = readyFrame(viewId)
    await iframe.waitFor({ state: 'visible' })
    await iframe.contentFrame().locator('.monaco-workbench').waitFor({ state: 'visible' })

    const attempts = puts.slice(putStart).filter(put => put.viewId === viewId)
    check(afterReload ? attempts.length >= 1 : attempts.length === 1, 'UnexpectedNumberOfViewPuts')
    check(sockets.length === (afterReload ? 2 : 1), 'UnexpectedNumberOfEventsSockets')
    const socket = sockets.at(-1)
    const seenClaims = new Set()
    let binding
    for (const [index, { request, order: putOrder }] of attempts.entries()) {
      check(new URL(request.url()).pathname === `/api/ide/environments/${environmentId}/views/${viewId}`, 'UnexpectedPutTarget')
      const body = request.postDataJSON()
      check(uuid(body.claimId) && body.action === action && body.chatSpaceId === workspaceId
        && body.connectionId === connections.get(socket) && !seenClaims.has(body.claimId), 'PutMismatch')
      seenClaims.add(body.claimId)
      if (action === 'resume') {
        check(body.expectedBindingEpoch === previous.bindingEpoch
          && body.expectedDaemonInstanceId === previous.daemonInstanceId
          && body.browserSessionId === previous.browserSessionId, 'ResumeBindingMismatch')
        check(viewGets.length === 0, 'UnexpectedViewPreReadGet')
      }
      verifyIntent(action, body.claimId, viewId, body, putOrder, socket)
      const response = await request.response()
      if (index < attempts.length - 1) {
        // A real refresh can reach the owner before the old connection-end notification does.
        check(afterReload && response?.status() === 409 && (await response.json()).reason === 'VIEW_IN_USE',
          'UnexpectedReloadConflict')
      } else {
        check(body.claimId === claimId && response?.ok(), 'PutFailed')
        binding = await response.json()
        check(binding.environmentId === environmentId && binding.viewId === viewId && binding.claimId === claimId
          && binding.bindingEpoch === bindingEpoch && binding.browserSessionId === body.browserSessionId, 'BindingMismatch')
      }
    }
    if (previous) {
      check(binding.browserSessionId === previous.browserSessionId
        && binding.daemonInstanceId === previous.daemonInstanceId, 'ExpectedSameTabAndDaemon')
    }

    return {
      viewId, claimId, bindingEpoch, browserSessionId: binding.browserSessionId,
      daemonInstanceId: binding.daemonInstanceId,
      metrics: {
        view, action, bindingEpoch, intentCount: attempts.length, intentAckCount: attempts.length, putCount: attempts.length,
        eventsSocketCount: sockets.length, documentLoadCount: documentLoads, viewGetCount: viewGets.length,
        ...lanContext,
        ...(view === 'A' && action === 'create' ? coldNavigationEvidence : undefined),
        ...Object.fromEntries(durations.map(key => [key, result[key]])),
      },
    }
  }

  async function report({ metrics }) {
    emit({ event: 'studio-ui-timing', metrics })
    const next = await lines.next()
    check(!next.done && JSON.parse(next.value).continue === true, 'ProtocolError')
  }

  async function verifySameDocumentAndSocket() {
    check(documentLoads === 1 && await page.evaluate(() => window.__studioSameDocumentMarker === 'same-doc-marker'),
      'ExpectedSameDocumentAcrossSpaceSwitch')
    check(sockets.length === 1 && wsClosed === 0, 'ExpectedSingleEventsSocketAcrossSpaceSwitch')
    check(wsErrors.length === 0, 'UnexpectedEventsSocketError')
  }

  async function verifyLanWorkbenchNavigation() {
    recordTrace('workbench-navigation-wait-started', { environmentId })
    const response = await page.waitForResponse(response => {
      const url = new URL(response.url())
      return url.origin === ideOrigin && response.request().isNavigationRequest()
        && new RegExp(`^/ide/${environmentId}/[^/]+/$`).test(url.pathname)
    }, { timeout: 60_000 })
    recordTrace('workbench-navigation-response', {
      status: response.status(),
      path: new URL(response.url()).pathname,
      navigation: response.request().isNavigationRequest(),
    })
    const headers = await response.request().allHeaders()
    const originPresent = headers.origin != null
    const fetchSitePresent = headers['sec-fetch-site'] != null
    const sameOriginReferer = headers.referer != null && URL.canParse(headers.referer)
      && new URL(headers.referer).origin === baseUrl
    coldNavigationEvidence = {
      workbenchOriginPresent: originPresent,
      workbenchFetchSitePresent: fetchSitePresent,
      workbenchSameOriginReferer: sameOriginReferer,
    }
    if (response.status() === 403 && !originPresent && !fetchSitePresent) {
      check(false, sameOriginReferer ? 'Workbench403WithOnlySameOriginReferer'
        : 'Workbench403WithoutSameOriginEvidence')
    }
    check(response.ok(), `WorkbenchNavigationHttp${response.status()}`)
  }

  async function switchSpace(from, to, spaceId) {
    await page.getByRole('button', { name: from, exact: true }).click()
    await page.getByRole('menu', { name: 'Spaces', exact: true }).getByRole('menuitem', { name: to, exact: true }).click()
    await page.waitForURL(new URL(`/spaces/${spaceId}`, baseUrl).href)
    await page.getByRole('button', { name: to, exact: true }).waitFor({ state: 'visible' })
    await verifySameDocumentAndSocket()
  }

  at('studio-workspace')
  await page.goto(`${baseUrl}/spaces/${workspaceId}`)
  // The test-classpath fallback fixture also returns HTTP 200, but has no Studio entrypoint.
  check(await page.evaluate(() => document.querySelector('script[type="module"][src^="/assets/"]') != null),
    'StudioSpaNotStaged')
  if (lanHttp) {
    at('verify-insecure-studio-origin')
    lanContext = await page.evaluate(() => ({
      secureContext: window.isSecureContext, hasWebLocks: typeof navigator.locks !== 'undefined',
    }))
    check(new URL(page.url()).origin === baseUrl && lanContext.secureContext === false
      && lanContext.hasWebLocks === false, 'ExpectedInsecureStudioWithoutWebLocks')
  }
  const environmentsTab = page.getByRole('tab', { name: 'Environments', exact: true })
  await environmentsTab.click()
  const open = page.getByRole('tabpanel', { name: 'Environments' }).getByRole('button', { name: /^Open VS Code in / })
  at('cold-open')
  const timing = nextTiming()
  const cold = lanHttp ? Promise.race([
    Promise.all([timing, verifyLanWorkbenchNavigation()]).then(([result]) => result),
    // The pre-LAN frontend stops at this banner without reaching the gateway.
    page.getByText('This browser does not support Web Locks, so an isolated IDE session cannot be established.',
      { exact: true }).waitFor({ state: 'visible', timeout: 0 }).then(() => check(false, 'LegacyWebLocksGate')),
  ]) : timing
  const firstOpenResponse = page.waitForResponse(response => {
    const request = response.request()
    const url = new URL(response.url())
    return request.method() === 'PUT'
      && url.origin === baseUrl
      && url.pathname.startsWith(`/api/ide/environments/${environmentId}/views/`)
      && request.postDataJSON()?.action === 'create'
  })
  const firstOpen = Promise.all([firstOpenResponse, open.click()]).then(async ([response]) => {
    check(response.ok(), await safeHttpProblemName(response, 'ColdOpen'))
  })
  const [coldTiming] = await Promise.all([cold, firstOpen])
  const first = await verifyBinding('A', 'create', coldTiming, 0)
  await report(first)
  at('warm-second-window')
  at('split-second-window-pane')
  await page.getByRole('button', { name: 'Split right', exact: true }).click()
  check(await page.locator('section[data-pane-id]').count() === 2
    && await page.locator('section[data-pane-active] .ws-empty-pane').count() === 1
    && await page.getByRole('dialog', { name: 'Open in pane' }).count() === 0,
  'SplitMustCreateFocusedEmptyPaneWithoutPicker')
  const splitState = await paneState()
  const intendedPaneId = splitState.find(pane => pane.active)?.paneId ?? null
  const originalPaneId = splitState.find(pane => pane.viewId === first.viewId)?.paneId ?? null
  await recordPaneState('after-second-pane-split')
  check(puts.length === 1 && intendedPaneId != null && originalPaneId != null && intendedPaneId !== originalPaneId,
    'ExpectedFocusedEmptyPaneBesideOriginalView')
  at('click-open-second-window')
  recordTrace('intended-target', {
    environmentId,
    buttonLabel: await open.getAttribute('aria-label'),
    activePaneId: intendedPaneId,
  })
  const originalPane = page.locator(`section[data-pane-id="${originalPaneId}"]`)
  await originalPane.locator('[data-pane-header]').hover()
  await originalPane.and(page.locator('section[data-pane-active]')).waitFor({ state: 'visible' })
  recordTrace('pointer-focus-before-open', { intendedPaneId, activePaneId: originalPaneId })
  const secondTimingPromise = nextTiming()
  await open.click()
  at('wait-for-second-workbench')
  recordTrace('open-trigger-click-completed', { environmentId })
  await recordPaneState('after-second-open-click')
  const picker = page.getByRole('dialog', { name: 'Open in pane' })
  check(await picker.count() === 1, 'OccupiedPaneFocusMustOpenPanePicker')
  // Pointer movement from the occupied pane header to the sidebar preserves the real hover focus.
  // Choose the originally intended empty slot explicitly; this must not change the existing binding.
  const emptyChoice = picker.getByRole('button', { name: /Empty pane$/ })
  check(await emptyChoice.count() === 1, 'ExpectedOneEmptyPaneChoice')
  recordTrace('intended-pane-selected', {
    paneId: intendedPaneId,
    choice: await emptyChoice.getAttribute('aria-label'),
  })
  await emptyChoice.click()
  const secondTiming = await secondTimingPromise
  const second = await verifyBinding('B', 'create', secondTiming, 1, first)
  const secondPaneState = await paneState()
  recordTrace('pane-state', { label: 'after-second-workbench-ready', panes: secondPaneState })
  check(secondPaneState.length === 2
    && secondPaneState.filter(pane => pane.viewId === second.viewId).length === 1
    && secondPaneState.find(pane => pane.viewId === second.viewId)?.paneId === intendedPaneId
    && secondPaneState.find(pane => pane.viewId === first.viewId)?.paneId === originalPaneId
    && secondPaneState.find(pane => pane.viewId === first.viewId)?.contentKind === 'ide-iframe'
    && viewCloses.length === 0,
  'SecondOpenMustUseIntendedEmptyPaneWithoutChangingOriginalBinding')
  if (lanHttp) {
    at('switch-ide-panes')
    for (const binding of [first, second]) {
      const pane = page.locator('section[data-pane-id]').filter({ has: readyFrame(binding.viewId) })
      await pane.locator('[data-pane-header]').click()
      await pane.and(page.locator('[data-pane-active]')).waitFor({ state: 'visible' })
    }
    check(puts.length === 2 && viewCloses.length === 0, 'PaneSwitchMustNotBindOrCloseViews')
  }
  await report(second)

  at('inventory-in-other-scope')
  await page.evaluate(() => { window.__studioSameDocumentMarker = 'same-doc-marker' })
  await switchSpace('IDE benchmark', 'IDE other scope', otherWorkspaceId)
  const inventoryTrigger = page.getByRole('button', { name: 'IDE Windows', exact: true })
  const inventory = page.getByRole('dialog', { name: 'IDE Windows' })
  const row = inventory.locator(`[data-view-id="${first.viewId}"]`)
  const resume = row.getByRole('button', { name: 'Resume', exact: true })
  await environmentsTab.click()
  await inventoryTrigger.click()
  await row.getByText('Other tab', { exact: true }).waitFor({ state: 'visible' })
  check(await resume.count() === 0, 'OtherScopeMustNotOfferResume')
  check(puts.length === 2 && viewCloses.length === 0, 'LeavingScopeMustNotBindOrCloseViews')
  await page.keyboard.press('Escape')
  await inventory.waitFor({ state: 'hidden' })

  // Returning to the original space remounts both saved panes. Each uses a fresh resume claim.
  at('restore-original-space')
  const [firstResume, secondResume] = await Promise.all([
    nextTiming(first.viewId), nextTiming(second.viewId),
    switchSpace('IDE other scope', 'IDE benchmark', workspaceId),
  ])
  at('verify-restored-bindings')
  const restoredFirst = await verifyBinding('A', 'resume', firstResume, 2, first)
  const restoredSecond = await verifyBinding('B', 'resume', secondResume, 2, second)
  await report(restoredFirst)
  await report(restoredSecond)

  // Pin the pane-location precondition: the inventory's first view must be in another pane
  // to expose the product's Focus pane action, regardless of which pane restore activated.
  const secondPaneForInventory = page.locator('section[data-pane-id]').filter({ has: readyFrame(second.viewId) })
  await secondPaneForInventory.locator('[data-pane-header]').click()
  await secondPaneForInventory.and(page.locator('section[data-pane-active]')).waitFor({ state: 'visible' })
  at('inventory-in-original-scope')
  await environmentsTab.click()
  await inventoryTrigger.click()
  at('inventory-original-current-tab')
  await row.getByText('Current tab', { exact: true }).waitFor({ state: 'visible' })
  // Both original views are already restored into panes. This view is in the non-active pane,
  // so its action is Focus pane rather than Resume; focusing it must not create a new binding.
  at('inventory-original-focus-action')
  const focusPane = row.getByRole('button', { name: 'Focus pane', exact: true })
  await focusPane.waitFor({ state: 'visible' })
  check(await row.getByRole('button', { name: 'Resume', exact: true }).count() === 0,
    'AlreadyRestoredViewMustOfferFocusNotResume')
  at('inventory-original-focus-click')
  await focusPane.click()
  at('inventory-original-pane-active')
  await page.locator('section[data-pane-active]').filter({ has: readyFrame(first.viewId) }).waitFor({ state: 'visible' })
  await readyFrame(second.viewId).waitFor({ state: 'visible' })
  check(puts.length === 4 && viewCloses.length === 0, 'ExpectedOnlyTwoCreatesAndTwoResumesWithoutClosing')
  await page.keyboard.press('Escape')
  await inventory.waitFor({ state: 'hidden' })
  check(viewGets.length === 0, 'UnexpectedViewPreReadGet')
  await verifySameDocumentAndSocket()
  check(ideUseRevisions.length >= 4 && ideUseRevisions.every((rev, index) => (
    index === 0 ? rev === 1n : rev > ideUseRevisions[index - 1]
  )), 'ExpectedMonotonicIdeUseRevisions')

  // Refresh the actual top-level Studio page. Only the SPA can reconnect and rebind these panes.
  at('refresh-studio-with-open-ide-panes')
  const putStart = puts.length
  const [firstReload, secondReload, reloadResponse] = await Promise.all([
    nextTiming(first.viewId), nextTiming(second.viewId), page.reload(),
  ])
  check(reloadResponse?.ok() && documentLoads === 2 && await page.evaluate(() => (
    performance.getEntriesByType('navigation')[0]?.type === 'reload' && window.__studioSameDocumentMarker == null
  )), 'ExpectedActualStudioReload')
  // Playwright drops its old WebSocket handles on navigation. Use Studio's connection IDs.
  check(sockets.length === 2 && connections.size === 2 && sockets.every(socket => uuid(connections.get(socket)))
    && connections.get(sockets[1]) !== connections.get(sockets[0]), 'ExpectedNewPhysicalEventsConnection')
  check(viewCloses.length === 0 && puts.slice(putStart).every(({ viewId }) => (
    viewId === first.viewId || viewId === second.viewId
  )), 'ReloadMustOnlyResumeOriginalViews')
  const refreshedFirst = await verifyBinding('A', 'resume', firstReload, putStart, restoredFirst, true)
  const refreshedSecond = await verifyBinding('B', 'resume', secondReload, putStart, restoredSecond, true)
  await report(refreshedFirst)
  await report(refreshedSecond)

  // Exercise real workbench commands only after the top-level reload bound fresh epochs.
  const activatePane = async viewId => {
    const pane = page.locator('section[data-pane-id]').filter({ has: readyFrame(viewId) })
    await pane.locator('[data-pane-header]').click()
    await pane.and(page.locator('section[data-pane-active]')).waitFor({ state: 'visible' })
    return pane
  }
  const focusCommand = async (workbench, title, label) => {
    // The Studio pane header owns focus after activation. Click inside the workbench before F1.
    recordTrace('native-command-step', { command: title, step: 'click-editor' })
    await workbench.locator('.part.editor').click({ position: { x: 12, y: 40 } })
    recordTrace('native-command-step', { command: title, step: 'press-f1' })
    await page.keyboard.press('F1')
    const commandInput = workbench.locator('.quick-input-widget input')
    recordTrace('native-command-step', { command: title, step: 'wait-for-input' })
    await commandInput.waitFor({ state: 'visible', timeout: 10_000 })
    await commandInput.fill(`>${title}`, { timeout: 10_000 })
    recordTrace('native-command-step', { command: title, step: 'wait-for-focused-command' })
    await workbench.locator('.quick-input-widget .monaco-list-row.focused a')
      .filter({ hasText: label }).waitFor({ state: 'visible', timeout: 10_000 })
    return commandInput
  }
  const runCommand = async (workbench, title, label) => {
    let commandInput
    try {
      commandInput = await focusCommand(workbench, title, label)
    } catch (error) {
      // Another IDE pane that finishes starting takes focus, which closes this palette. Nothing has
      // run yet, so reopen it once; a palette that is still open failed for another reason.
      if (await workbench.locator('.quick-input-widget input').isVisible()) throw error
      recordTrace('native-command-step', { command: title, step: 'reopen-closed-palette' })
      commandInput = await focusCommand(workbench, title, label)
    }
    recordTrace('native-command-step', { command: title, step: 'press-enter' })
    await commandInput.press('Enter')
  }

  at('native-open-folder-activate-pane')
  await activatePane(refreshedFirst.viewId)
  const originalIframe = `iframe[data-testid="ide-iframe"][data-ide-view="${refreshedFirst.viewId}"]`
  const originalWorkbench = page.frameLocator(originalIframe)
  // Observe only messages from the original iframe, without altering how Studio handles them.
  const nativeMessages = []
  const reportNativeFailure = error => {
    console.error(`Observed native action messages: ${JSON.stringify(nativeMessages)}`)
    throw error
  }
  await page.exposeFunction('recordNativeActionForAcceptance', message => {
    recordTrace('native-post-received', {
      eventWallMs: message.eventWallMs, sourceMatches: message.sourceMatches,
      originMatches: message.originMatches, viewMatches: message.viewMatches,
      ready: message.ready, openFolder: message.action === 'open-folder',
      bindingEpoch: epoch(message.bindingEpoch) ? message.bindingEpoch : null,
      latestEpoch: bindingEpochByView.get(refreshedFirst.viewId),
    })
    if (message.sourceMatches && message.originMatches && message.viewMatches) nativeMessages.push(message)
  })
  await page.evaluate(({ viewId, bindingEpoch, ideOrigin }) => {
    window.addEventListener('message', ({ origin, source, data }) => {
      const frame = document.querySelector(`iframe[data-testid="ide-iframe"][data-ide-view="${viewId}"]`)
      if (data?.type === 'kk-studio.ide.native-action') {
        void window.recordNativeActionForAcceptance({
          eventWallMs: Date.now(), sourceMatches: frame?.contentWindow === source,
          originMatches: origin === new URL(ideOrigin).origin, viewMatches: data.viewId === viewId,
          ready: frame?.dataset.ready === 'true',
          action: data.action,
          viewId: data.viewId,
          bindingEpoch: data.bindingEpoch,
          expectedBindingEpoch: bindingEpoch,
          atRefreshedEpoch: data.bindingEpoch === bindingEpoch,
          keys: Object.keys(data).sort(),
        })
      }
    }, true) // Observe delivery before Studio's binding filter.
  }, { ...refreshedFirst, ideOrigin })
  const quickInput = originalWorkbench.locator('.quick-input-widget')
  const input = quickInput.locator('input')
  at('native-open-folder-command')
  // The explorer's Open Folder button is not guaranteed to be visible in a restored layout.
  await runCommand(originalWorkbench, 'Open Folder', /^(File: )?Open Folder(\.\.\.|…)?$/)
  at('native-open-folder-picker')
  const dialogTitle = quickInput.locator('.quick-input-title')
  await dialogTitle.waitFor({ state: 'visible' })
  check(await dialogTitle.innerText() === 'Open Folder', 'OpenFolderPickerMustBeVisible')
  await input.evaluate(element => {
    const widget = element.closest('.quick-input-widget')
    const observation = new AbortController()
    for (const type of ['pointerdown', 'pointerup', 'click']) {
      widget.addEventListener(type, event => {
        const target = event.target.closest('.quick-input-action') ? 'ok' : 'other'
        const rows = widget.querySelectorAll('.monaco-list-row').length
        const active = widget.querySelectorAll('.monaco-list-row.focused').length
        console.debug(`[folder-picker] ${type} ${target} rows=${rows} active=${active}`)
        if (type === 'click' && target === 'ok') observation.abort()
      }, { capture: true, signal: observation.signal })
    }
  })
  const deadline = Date.now() + 30_000
  const remaining = () => Math.max(1, deadline - Date.now())
  const frame = await (await input.elementHandle({ timeout: remaining() })).ownerFrame()
  function folderState(expected) {
    const widget = document.querySelector('.quick-input-widget')
    const value = widget?.querySelector('input')?.value
    const busy = Boolean(widget?.querySelector('.quick-input-progress.active'))
    const rows = Array.from(widget?.querySelectorAll('.monaco-list-row') ?? [], row => ({
      label: row.innerText.trim(),
      active: row.matches('.focused, .active, [aria-selected="true"]'),
    }))
    if (!expected) return { value, busy, rows }
    if (busy || !value || !rows.some(row => row.label === expected.entry)) return false
    return expected.path === undefined || (value === expected.path && !rows.some(row => row.active))
  }
  try {
    // The initial listing writes the home path after the dialog becomes visible.
    await frame.waitForFunction(folderState, { entry: '..' }, { timeout: remaining() })
    const path = `${nativeActionDirectory}${sep}`
    await input.fill(path, { timeout: remaining() })
    // Accepting an active folder navigates into it instead of confirming the path.
    await frame.waitForFunction(folderState, { entry: 'picker-target-child', path }, { timeout: remaining() })
  } catch (error) {
    const state = await frame.evaluate(folderState, null).catch(() => ({ unavailable: true }))
    recordTrace('folder-picker-unsettled', state)
    throw error
  }
  at('native-open-folder-studio-request')
  const [directoryRequest] = await Promise.all([
    page.waitForRequest(request => {
      const url = new URL(request.url())
      return url.origin === baseUrl && request.method() === 'PUT'
        && url.pathname === `/api/ide/environments/${environmentId}/views/${refreshedFirst.viewId}/directory`
    }),
    quickInput.getByRole('button', { name: 'OK', exact: true }).click(),
    quickInput.waitFor({ state: 'hidden' }),
  ]).catch(reportNativeFailure)
  // The native action sequence and epochs are asserted below after all posts have arrived.
  recordTrace('native-directory-request', { viewId: refreshedFirst.viewId })
  const directoryResponse = await directoryRequest.response()
  if (!directoryResponse?.ok()) {
    const details = [`Http${directoryResponse?.status() ?? 'NoResponse'}`]
    try {
      const problem = await directoryResponse.json()
      const causeCategory = new Map([
        ['ide window is not connected', 'NoStream'],
        ['directory must be an absolute path', 'DirectoryNotAbsolute'],
        ['directory does not exist', 'DirectoryMissing'],
        ['directory is not accessible', 'DirectoryAccess'],
        ['directory is not a directory', 'NotDirectory'],
        ['expected directory is invalid', 'InvalidDirectory'],
        ['a directory change is already pending', 'ChangePending'],
        ['ide bridge command failed', 'BridgeFailed'],
        ['code-server is not running', 'CodeServerStopped'],
      ]).get(problem?.detail) ?? 'OtherDetail'
      const errorCode = problem?.code === 'unavailable' ? 'Unavailable' : 'OtherCode'
      const reason = problem?.reason === 'IDE_UNAVAILABLE' ? 'IdeUnavailable' : 'OtherReason'
      details.push(errorCode, reason, causeCategory)
    } catch {
      details.push('UnparseableProblem')
    }
    check(false, `Directory${details.join('_')}`.slice(0, 60))
  }
  const directoryResult = await directoryResponse.json()
  await originalWorkbench.locator('.monaco-workbench').waitFor({ state: 'visible' })

  at('native-new-window')
  // Both restored panes are occupied. Use the native action's Studio picker to open in a third
  // pane without replacing either binding, so the original can still exercise Close Workspace.
  const secondPane = await activatePane(refreshedSecond.viewId)
  await secondPane.getByRole('button', { name: 'Split down', exact: true }).click()
  await activatePane(refreshedFirst.viewId)
  await runCommand(originalWorkbench, 'New Window', /^New Window$/)
  const pickerAfterNativeAction = page.getByRole('dialog', { name: 'Open in pane' })
  await pickerAfterNativeAction.waitFor({ state: 'visible' })
  const [createRequest] = await Promise.all([
    page.waitForRequest(request => {
      if (request.method() !== 'PUT') return false
      const url = new URL(request.url())
      return url.origin === baseUrl && url.pathname.startsWith(`/api/ide/environments/${environmentId}/views/`)
        && request.postDataJSON()?.action === 'create'
    }),
    pickerAfterNativeAction.getByRole('button', { name: /^C: / }).click(),
  ])
  const createResponse = await createRequest.response()
  check(createResponse?.ok(), 'StudioNewWindowCreateFailed')
  const createResult = await createResponse.json()
  const newViewId = createResult.viewId
  check(uuid(newViewId) && newViewId !== refreshedFirst.viewId && newViewId !== refreshedSecond.viewId,
    'StudioNewWindowMustCreateDistinctView')
  const newWorkbenchFrame = readyFrame(newViewId)
  await newWorkbenchFrame.waitFor({ state: 'visible' })
  const newWorkbench = page.frameLocator(
    `iframe[data-testid="ide-iframe"][data-ide-view="${newViewId}"]`,
  )
  await newWorkbench.locator('.monaco-workbench').waitFor({ state: 'visible' })

  at('native-close-workspace')
  await activatePane(refreshedFirst.viewId)
  const [closeRequest] = await Promise.all([
    page.waitForRequest(request => {
      const url = new URL(request.url())
      return request.method() === 'POST' && url.origin === baseUrl
        && url.pathname === `/api/ide/environments/${environmentId}/views/${refreshedFirst.viewId}/close`
    }),
    runCommand(originalWorkbench, 'Close This Workspace', /^Close This Workspace$/),
  ]).catch(reportNativeFailure)
  const closeResponse = await closeRequest.response()
  if (!closeResponse?.ok()) check(false, await safeHttpProblemName(closeResponse, 'StudioCloseWorkspace'))
  await page.locator(originalIframe).waitFor({ state: 'detached' })
  await newWorkbenchFrame.waitFor({ state: 'visible' })

  const requestRecord = async (request, response) => ({
    method: request.method(),
    path: new URL(request.url()).pathname,
    body: request.postDataJSON(),
    status: response.status(),
    response: response.status() === 204 ? null : await response.json(),
  })
  const publicKeys = ['action', 'bindingEpoch', 'type', 'viewId']
  const nativeActionsValid = nativeMessages.length === 3 && nativeMessages.every(({ action, atRefreshedEpoch, keys }, index) => {
    const expected = index === 0 ? [...publicKeys, 'directory'].sort() : publicKeys
    return action === ['open-folder', 'new-window', 'close-workspace'][index]
      && atRefreshedEpoch && JSON.stringify(keys) === JSON.stringify(expected)
  })
  if (!nativeActionsValid) {
    console.error(`Native action diagnostic: ${JSON.stringify({
      expectedBindingEpoch: refreshedFirst.bindingEpoch,
      originalViewId: refreshedFirst.viewId,
      nativeMessages,
      statuses: {
        directory: directoryResponse?.status() ?? null,
        newWindow: createResponse?.status() ?? null,
        closeWorkspace: closeResponse?.status() ?? null,
      },
    })}`)
  }
  check(nativeActionsValid, 'ExpectedPublicNativeActionMessagesAtRefreshedEpoch')
  emit({
    event: 'native-actions',
    refreshed: refreshedFirst,
    actions: [
      { action: 'open-folder', request: await requestRecord(directoryRequest, directoryResponse) },
      { action: 'new-window', request: await requestRecord(createRequest, createResponse) },
      { action: 'close-workspace', request: await requestRecord(closeRequest, closeResponse) },
    ],
    effects: { originalViewRemoved: true, newViewReady: true, directory: directoryResult.directory },
  })
  const next = await lines.next()
  check(!next.done && JSON.parse(next.value).continue === true, 'NativeActionsProtocolError')
}

const reader = createInterface({ input: process.stdin })
let browser
try {
  const lines = reader[Symbol.asyncIterator]()
  const config = JSON.parse((await lines.next()).value)
  tracePath = resolve(config.recordsDir, `studio-ui-trace-${process.pid}-${Date.now()}.json`)
  recordTrace('driver-started')
  const proxy = studioProxy(config)
  const { chromium } = createRequire(import.meta.url)(resolve(config.playwrightModule))
  at('launch-chromium')
  // Send traffic outside the configured bypass to a closed local proxy; do not intercept Studio.
  browser = await chromium.launch({ proxy })
  const context = await browser.newContext({ locale: 'en-US', viewport: { width: 1600, height: 1000 } })
  await observe(context, config, lines)
  recordTrace('driver-completed')
  saveTrace()
  emit({ event: 'done' })
} catch (error) {
  const detail = /^[A-Za-z0-9_-]{1,60}$/.test(error?.name) ? error.name : 'Error'
  const timeoutFailure = error?.name === 'TimeoutError' || /timeout/i.test(error?.message ?? '')
  let diagnostics
  try {
    diagnostics = await captureFailureDiagnostics(timeoutFailure)
  } catch {
    // Diagnostics must never replace the acceptance failure.
  }
  recordTrace('driver-failed', { stage, detail, ...(diagnostics ? { diagnostics } : {}) })
  saveTrace()
  emit({ event: 'failure', stage, detail })
  process.exitCode = 1
} finally {
  reader.close()
  await browser?.close()
}
