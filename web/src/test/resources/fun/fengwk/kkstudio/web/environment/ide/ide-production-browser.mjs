// Production browser acceptance driver for real code-server workbench in Chromium.
//
// Real Chromium opens the Studio IDE view through the external bootstrap URL:
// no request is intercepted, mocked or fulfilled.
//
// Protocol (stdin): the first line is the JSON configuration:
//   {playwrightModule, baseUrl, accountCookie, environmentId, browserSessionId, workspaceDirectory,
//    browserTempDirectory, entryUrl, viewId, bindingEpoch, scenario?, expectedTheme?}
// later lines are {"continue":true} for synchronization; the lease-expiry-dirty scenario
// waits for the authoritative release before attempting to reload the expired view.
// The top-level-refresh and native-ready scenarios accept the next {entryUrl, viewId, bindingEpoch}.
// Default configuration waits for a continuation after Java writes the new Explorer file.
//
// Protocol (stdout): newline delimited JSON only:
//   {"event":"stage","stage":"<safe fixed name>"}
//   {"event":"workbench-ready"}
//   {"event":"editor-ready"}
//   {"event":"active-editor-restored","iteration":<n>}
//   {"event":"rebound-editor-restored","editor":"alternate.txt"}
//   {"event":"dirty-ready","cookie":"<session-cookie>"}
//   {"event":"terminal-success"}
//   {"event":"websocket-duplex","sent":<n>,"received":<n>,"viewFrames":true}
//   {"event":"file-saved"}
//   {"event":"quick-open-found-file"}
//   {"event":"native-workbench-ready","navigationToReadyMs":<n>}
//   {"event":"configuration-ready"}
//   {"event":"explorer-ready-for-disk-write"}
//   {"event":"done"}
//   {"event":"failure","stage":"<safe fixed name>","detail":"<error class or HTTP code>"}

import { watch } from 'node:fs'
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { basename, dirname, join, resolve } from 'node:path'
import { createInterface } from 'node:readline'

const WORKBENCH_TIMEOUT = 60_000
const TERMINAL_TIMEOUT = 30_000
const EDITOR_TIMEOUT = 30_000
const FILE_TIMEOUT = 30_000
const KK_STUDIO_DARK_BACKGROUND = 'rgb(13, 15, 14)'
const LIGHT_MODERN_BACKGROUND = 'rgb(255, 255, 255)'
const SEARCH_INPUT = '.search-view .search-widget textarea[placeholder="Search"]'

let currentStage = 'config'

function emit(event) {
  process.stdout.write(`${JSON.stringify(event)}\n`)
}

function stage(name) {
  currentStage = name
  emit({ event: 'stage', stage: name })
}

class HttpStatusError extends Error {
  constructor(status) {
    super('http status')
    this.name = 'HttpStatusError'
    this.status = status
  }
}

function namedError(name) {
  const error = new Error(name)
  error.name = name
  return error
}

function safeDetail(error) {
  if (error instanceof HttpStatusError) {
    return `HTTP ${error.status}`
  }
  const name = error instanceof Error ? error.name : 'Error'
  return typeof name === 'string' && /^[A-Za-z0-9_-]{1,60}$/.test(name) ? name : 'Error'
}

function parseConfig(raw) {
  const config = JSON.parse(raw)
  if (typeof config !== 'object' || config === null) {
    throw namedError('ConfigurationError')
  }
  const keys = [
    'playwrightModule',
    'baseUrl',
    'accountCookie',
    'environmentId',
    'browserSessionId',
    'workspaceDirectory',
    'browserTempDirectory',
    'entryUrl',
    'viewId',
    'bindingEpoch',
  ]
  for (const key of keys) {
    if (typeof config[key] !== 'string' || config[key].length === 0) {
      throw namedError('ConfigurationError')
    }
  }
  const cookieSeparator = config.accountCookie.indexOf('=')
  if (cookieSeparator <= 0 || cookieSeparator === config.accountCookie.length - 1) {
    throw namedError('ConfigurationError')
  }
  return {
    playwrightModule: resolve(config.playwrightModule),
    baseUrl: config.baseUrl,
    accountCookie: {
      name: config.accountCookie.slice(0, cookieSeparator),
      value: config.accountCookie.slice(cookieSeparator + 1),
      url: config.baseUrl,
      httpOnly: true,
      sameSite: 'Lax',
    },
    environmentId: config.environmentId,
    browserSessionId: config.browserSessionId,
    workspaceDirectory: resolve(config.workspaceDirectory),
    browserTempDirectory: resolve(config.browserTempDirectory),
    entryUrl: config.entryUrl,
    viewId: config.viewId,
    bindingEpoch: String(config.bindingEpoch),
    scenario: config.scenario,
    expectedTheme: config.expectedTheme,
    attachmentText: config.attachmentText,
    terminalMarker: config.terminalMarker,
  }
}

/**
 * Waits for a file to match an expected predicate via fs.watch.
 */
function awaitFile(filePath, predicate, timeoutMs = FILE_TIMEOUT) {
  const directory = dirname(filePath)
  const targetName = basename(filePath)
  return new Promise((accept, reject) => {
    let settled = false
    const finish = (error, result) => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      clearInterval(pollTimer)
      watcher.close()
      if (error) {
        reject(error)
      } else {
        accept(result)
      }
    }

    const inspect = async () => {
      let content
      try {
        content = await readFile(filePath, 'utf8')
      } catch {
        return
      }
      if (predicate(content)) {
        finish(null, content)
      }
    }

    const watcher = watch(directory, { persistent: false }, (_event, changed) => {
      if (changed !== null && changed !== targetName) return
      void inspect()
    })

    const pollTimer = setInterval(() => void inspect(), 200)
    const timer = setTimeout(() => finish(namedError('FileTimeoutError')), timeoutMs)
    void inspect()
  })
}

/**
 * Observes the real browser WebSockets through CDP so the acceptance can prove that the
 * workbench socket of the Studio view carried frames in both directions. No traffic is mocked.
 */
function watchWorkbenchWebSockets(context, page) {
  const sockets = new Map()
  const ready = (async () => {
    const session = await context.newCDPSession(page)
    await session.send('Network.enable')
    session.on('Network.webSocketCreated', (event) => {
      if (!sockets.has(event.requestId)) {
        sockets.set(event.requestId, { url: event.url, sent: 0, received: 0 })
      }
    })
    session.on('Network.webSocketFrameSent', (event) => {
      const socket = sockets.get(event.requestId)
      if (socket) socket.sent += 1
    })
    session.on('Network.webSocketFrameReceived', (event) => {
      const socket = sockets.get(event.requestId)
      if (socket) socket.received += 1
    })
  })()
  ready.catch(() => {})
  return {
    async awaitDuplex(timeoutMs) {
      await ready
      const deadline = Date.now() + timeoutMs
      while (Date.now() < deadline) {
        for (const socket of sockets.values()) {
          if (socket.sent > 0 && socket.received > 0 && isViewSocket(socket.url)) {
            return socket
          }
        }
        await new Promise((resolve) => setTimeout(resolve, 100))
      }
      throw namedError('WebSocketDuplexTimeout')
    },
  }
}

/** The workbench socket must target this Studio view, never an external origin. */
function isViewSocket(url) {
  try {
    const parsed = new URL(url)
    return /^\/ide\/[0-9a-f-]{36}\/[0-9a-f-]{36}\//.test(parsed.pathname)
  } catch {
    return false
  }
}

/**
 * Waits until the visible Monaco model contains the expected text.
 */
async function waitForEditorText(page, text, timeoutMs = EDITOR_TIMEOUT) {
  await page.waitForFunction(
    (expected) =>
      document
        .querySelector('.monaco-editor .view-lines')
        ?.textContent?.replaceAll('\u00a0', ' ')
        .includes(expected),
    text,
    { timeout: timeoutMs },
  )
}

/**
 * Opens editable.txt through the explorer and waits until Monaco shows its original text.
 */
async function openEditableEditor(page, fileRow) {
  await fileRow.dblclick()
  const editor = page.locator('.monaco-editor .view-lines').first()
  await editor.waitFor({ state: 'visible', timeout: EDITOR_TIMEOUT })
  await waitForEditorText(page, 'initial text in workspace')
  return editor
}

/**
 * Ensures terminal is opened through workbench UI interactions.
 */
async function openTerminalThroughUi(page) {
  const xterm = page.locator('.terminal-wrapper .xterm').first()
  if (await xterm.isVisible().catch(() => false)) {
    return xterm
  }

  // Attempt 1: Ctrl+` (Control+Backquote) toggle terminal
  await page.keyboard.press('Control+Backquote')
  const appearedViaHotkey = await xterm
    .waitFor({ state: 'visible', timeout: 3000 })
    .then(() => true)
    .catch(() => false)
  if (appearedViaHotkey) {
    return xterm
  }

  // Attempt 2: F1 command palette -> "Terminal: Create New Terminal"
  await page.keyboard.press('F1')
  const quickInput = page.locator('.quick-input-widget input.input').first()
  try {
    await quickInput.waitFor({ state: 'visible', timeout: 5000 })
    await quickInput.fill('Terminal: Create New Terminal')
    await page.waitForTimeout(200)
    await page.keyboard.press('Enter')
  } catch {
    // Attempt 3: Ctrl+Shift+`
    await page.keyboard.press('Control+Shift+Backquote')
  }

  await xterm.waitFor({ state: 'visible', timeout: TERMINAL_TIMEOUT })
  return xterm
}

// Sample before paint, starting in the new document rather than after goto/extension activation.
function observeFirstEditorSurface() {
  const visible = (element) => element?.checkVisibility({ visibilityProperty: true, opacityProperty: true })
    && element.getBoundingClientRect().width > 0 && element.getBoundingClientRect().height > 0
  const sample = () => {
    const splash = document.getElementById('monaco-parts-splash')
    const splashEditor = splash?.querySelector('.part.editor')
    const surface = visible(splashEditor) ? splashEditor : visible(splash) ? splash
      : document.querySelector('.monaco-workbench .part.editor')
    if (visible(surface)) {
      window.__kkFirstEditorBackground = getComputedStyle(surface).backgroundColor
    } else {
      requestAnimationFrame(sample)
    }
  }
  requestAnimationFrame(sample)
}

async function assertFirstEditorSurface(page, ...allowed) {
  await page.waitForFunction(() => window.__kkFirstEditorBackground !== undefined, null, {
    timeout: WORKBENCH_TIMEOUT,
  })
  const observed = await page.evaluate(() => window.__kkFirstEditorBackground)
  if (!allowed.includes(observed)) {
    throw namedError(`UnexpectedEditorBackground_${observed.replaceAll(/[^a-z0-9]+/gi, '_')}`)
  }
}

async function assertCachedLightModern(page) {
  stage('configuration-theme-cache')
  // Playwright's waitForFunction treats a returned Promise as truthy before it resolves.
  // Await each IndexedDB read and poll its boolean result before reloading.
  const hasPersistedTheme = () => page.evaluate(async () => {
    const stored = await new Promise((resolve, reject) => {
      const open = indexedDB.open('vscode-web-state-db-global')
      open.onerror = () => reject(open.error)
      open.onupgradeneeded = () => open.transaction.abort()
      open.onsuccess = () => {
        const db = open.result
        try {
          const read = db.transaction('ItemTable').objectStore('ItemTable').get('colorThemeData')
          read.onsuccess = () => resolve(read.result)
          read.onerror = () => reject(read.error)
        } finally {
          db.close()
        }
      }
    })
    return JSON.parse(stored ?? 'null')?.settingsId === 'Light Modern'
  })
  const deadline = Date.now() + WORKBENCH_TIMEOUT
  while (!(await hasPersistedTheme())) {
    if (Date.now() >= deadline) throw namedError('ThemeCacheTimeout')
    await new Promise((resolve) => setTimeout(resolve, 200))
  }
  stage('configuration-cached-first-surface')
  await page.reload({ waitUntil: 'domcontentloaded', timeout: WORKBENCH_TIMEOUT })
  await assertFirstEditorSurface(page, LIGHT_MODERN_BACKGROUND)
}

async function refreshExplorer(page, workspaceDirectory, phase, expectedRow) {
  const observed = await page.evaluate(({ phase, searchInput }) => {
    const focused = document.activeElement
    const visible = (selector) => {
      const element = document.querySelector(selector)
      return element?.checkVisibility({ visibilityProperty: true }) && element.getClientRects().length > 0
    }
    const inExplorer = phase === 'visible'
    const check = () => {
      const activeTab = document.querySelector('.tab.active[aria-selected="true"]')
      return document.activeElement === focused
        && Boolean(visible('.explorer-folders-view')) === inExplorer
        && Boolean(visible('.search-view')) !== inExplorer
        && (inExplorer
          ? focused?.closest('.part.editor .monaco-editor') && activeTab?.textContent.includes('editable.txt')
          : focused?.matches(searchInput))
    }
    if (!check()) return false
    let changed = false
    const onBlur = () => { changed = true }
    focused.addEventListener('blur', onBlur)
    const observer = new MutationObserver(() => { changed ||= !check() })
    observer.observe(document.querySelector('.monaco-workbench'), {
      childList: true, subtree: true, attributes: true,
    })
    window.__kkFinishRefreshObservation = () => {
      observer.disconnect()
      focused.removeEventListener('blur', onBlur)
      return !changed && Boolean(check())
    }
    return true
  }, { phase, searchInput: SEARCH_INPUT })
  if (!observed) throw namedError('ExplorerRefreshInitialViewOrFocusMismatch')

  const request = join(workspaceDirectory, '.git', `kk-refresh-${phase}`)
  await writeFile(request, '', { flag: 'wx' })
  const outcome = await awaitFile(`${request}.result`, (text) => text === 'ok' || text === 'failed')
  if (outcome !== 'ok') throw namedError('FixedExplorerCommandFailed')
  if (expectedRow) await expectedRow.waitFor({ state: 'visible', timeout: WORKBENCH_TIMEOUT })
  // Keep observing through command completion and the next rendering opportunity.
  const preserved = await page.evaluate(() => new Promise((resolve) => {
    requestAnimationFrame(() => resolve(window.__kkFinishRefreshObservation()))
  }))
  if (!preserved) throw namedError('ExplorerRefreshChangedViewOrFocus')
}

async function acceptExplorerRefresh(page, config, lines) {
  stage('configuration-explorer-editor')
  const explorerRow = (name) => page.locator('.explorer-folders-view .monaco-list-row', { hasText: name })
  const file = explorerRow('editable.txt')
  await file.waitFor({ state: 'visible', timeout: WORKBENCH_TIMEOUT })
  const editor = await openEditableEditor(page, file)
  await editor.click()

  stage('configuration-explorer-visible-refresh')
  emit({ event: 'explorer-ready-for-disk-write' })
  const diskWritten = await lines.next()
  if (diskWritten.done || JSON.parse(diskWritten.value).continue !== true) throw namedError('ProtocolError')
  const newFile = explorerRow('refresh-from-disk.txt')
  if (await newFile.count()) throw namedError('ExplorerUpdatedBeforeFixedRefresh')
  await refreshExplorer(page, config.workspaceDirectory, 'visible', newFile)

  // The pinned Explorer view does not redraw while hidden. Prove no reveal/focus steal
  // during the completed command, without opening Explorer to manufacture an observation.
  stage('configuration-explorer-hidden-refresh')
  await page.keyboard.press('Control+Shift+f')
  await page.locator(SEARCH_INPUT).click({ timeout: WORKBENCH_TIMEOUT })
  await refreshExplorer(page, config.workspaceDirectory, 'hidden')
}

async function acceptQuickOpen(page, workspaceDirectory) {
  stage('quick-open-file-search')
  // A new, unopened nested file is not in editor history. The real remote file search must find it.
  const directory = join(workspaceDirectory, 'quick-open-fixture')
  const name = 'archive-search-target.txt'
  const marker = 'content found through Quick Open'
  await mkdir(directory)
  await writeFile(join(directory, name), `${marker}\n`, { flag: 'wx' })
  await page.keyboard.press('Control+p')
  const picker = page.locator('.quick-input-widget')
  await picker.locator('input.input').fill(name, { timeout: EDITOR_TIMEOUT })
  await picker.getByRole('option', { name: /archive-search-target\.txt/ }).click({ timeout: EDITOR_TIMEOUT })
  await waitForEditorText(page, marker)
  emit({ event: 'quick-open-found-file' })
}

async function observeNativeReady(context, firstPage, config, lines) {
  async function openParent(page) {
    // Existing static test index gives an empty same-origin parent without request interception.
    const response = await page.goto(new URL('/index.html', config.baseUrl).href)
    if (!response?.ok()) throw namedError('MissingTimingParent')
  }

  async function observe(page, { entryUrl, viewId, bindingEpoch }) {
    await page.bringToFront()
    const elapsed = await page.evaluate(({ url, viewId, bindingEpoch, timeout }) => new Promise((resolve, reject) => {
      const iframe = document.createElement('iframe')
      iframe.sandbox = 'allow-scripts allow-same-origin allow-forms allow-popups allow-downloads allow-modals'
      iframe.style.cssText = 'width:98vw;height:95vh;visibility:hidden'
      const cleanup = () => {
        clearTimeout(timer)
        window.removeEventListener('message', onMessage)
      }
      const onMessage = (event) => {
        const data = event.data
        if (event.origin !== location.origin || event.source !== iframe.contentWindow
            || data?.type !== 'kk-studio.ide.workbench-ready' || data.viewId !== viewId
            || data.bindingEpoch !== bindingEpoch || Object.keys(data).length !== 3) return
        const elapsed = performance.now() - started
        const nativeMark = iframe.contentWindow.performance.getEntriesByName('code/restoreEditors/editorGroupsReady')[0]
        cleanup()
        if (!nativeMark) reject(new Error('native editor groups ready mark missing'))
        else resolve(elapsed)
      }
      const timer = setTimeout(() => {
        cleanup()
        reject(new Error('native ready message missing'))
      }, timeout)
      window.addEventListener('message', onMessage)
      const started = performance.now()
      iframe.src = url
      document.body.replaceChildren(iframe)
    }), { url: new URL(entryUrl, config.baseUrl).href, viewId, bindingEpoch, timeout: WORKBENCH_TIMEOUT })
    emit({ event: 'native-workbench-ready', navigationToReadyMs: Math.round(elapsed) })
  }

  async function nextEntry() {
    const next = await lines.next()
    if (next.done) throw namedError('ProtocolError')
    const entry = JSON.parse(next.value)
    if (typeof entry?.entryUrl !== 'string' || typeof entry?.viewId !== 'string'
        || typeof entry?.bindingEpoch !== 'string') throw namedError('ProtocolError')
    return entry
  }

  stage('native-ready-cold')
  await openParent(firstPage)
  await observe(firstPage, config)
  stage('native-ready-second-window')
  const second = await nextEntry()
  const secondPage = await context.newPage()
  await openParent(secondPage)
  await observe(secondPage, second)
  stage('native-ready-original-window-resume')
  await observe(firstPage, await nextEntry())
}

async function run(config, lines) {
  stage('browser-launch')
  const requireModule = createRequire(config.playwrightModule)
  const { chromium } = requireModule(config.playwrightModule)

  let browser = null
  let failure = null
  let failureStage = null
  let cleanupFailure = null

  try {
    const browserTemp = config.browserTempDirectory
    browser = await chromium.launch({
      channel: 'chromium',
      headless: true,
      args: ['--no-sandbox', '--disable-dev-shm-usage'],
      env: {
        ...process.env,
        HOME: browserTemp,
        XDG_CONFIG_HOME: browserTemp,
        XDG_CACHE_HOME: browserTemp,
        XDG_DATA_HOME: browserTemp,
        TMPDIR: browserTemp,
        TMP: browserTemp,
        TEMP: browserTemp,
      },
    })

    const context = await browser.newContext({ viewport: { width: 1280, height: 720 } })
    await context.addCookies([config.accountCookie])
    const page = await context.newPage()
    if (config.scenario === 'native-ready') {
      await observeNativeReady(context, page, config, lines)
      await browser.close()
      browser = null
      emit({ event: 'done' })
      return
    }
    if (config.scenario === 'configuration') {
      await page.emulateMedia({ colorScheme: 'light' })
      await page.addInitScript(observeFirstEditorSurface)
    }
    const workbenchSockets = watchWorkbenchWebSockets(context, page)

    // 1. First screen: load bootstrap URL and wait for workbench
    stage('workbench-goto')
    await page.goto(new URL(config.entryUrl, config.baseUrl).toString(), {
      waitUntil: 'domcontentloaded',
      timeout: WORKBENCH_TIMEOUT,
    })

    stage('workbench-render')
    const workbench = page.locator('.monaco-workbench').first()
    await workbench.waitFor({ state: 'visible', timeout: WORKBENCH_TIMEOUT })

    // Configuration and attachment scenarios handle their own Workbench readiness.
    let fileRow = null
    if (config.scenario !== 'configuration' && config.scenario !== 'attachment') {
      stage('workbench-explorer')
      fileRow = page
        .locator('.explorer-folders-view .monaco-list-row', { hasText: 'editable.txt' })
        .first()
      await fileRow.waitFor({ state: 'visible', timeout: WORKBENCH_TIMEOUT })
    }

    emit({ event: 'workbench-ready' })

    if (config.scenario === 'top-level-refresh') {
      if (!/^KK_REFRESH_TERMINAL_[0-9a-f-]{36}$/.test(config.terminalMarker ?? '')) {
        throw namedError('ConfigurationError')
      }
      const explorerFile = (name) => page.locator('.explorer-folders-view').getByText(name, { exact: true })
      const activeTab = (name) => page.locator('.tab.active[aria-selected="true"]').getByText(name, { exact: true })
      const alternateTab = page.locator('.tab').getByText('alternate.txt', { exact: true })
      stage('establish-previous-active-editor')
      await explorerFile('alternate.txt').dblclick({ timeout: WORKBENCH_TIMEOUT })
      await activeTab('alternate.txt').waitFor({ state: 'visible', timeout: EDITOR_TIMEOUT })
      await explorerFile('editable.txt').dblclick({ timeout: WORKBENCH_TIMEOUT })
      await activeTab('editable.txt').waitFor({ state: 'visible', timeout: EDITOR_TIMEOUT })
      // Verify a different layout was already saved in this tab at the original epoch.
      const baseline = await page.reload({ waitUntil: 'domcontentloaded', timeout: WORKBENCH_TIMEOUT })
      if (!baseline?.ok()) throw namedError('GatewayReloadFailed')
      await activeTab('editable.txt').waitFor({ state: 'visible', timeout: EDITOR_TIMEOUT })

      stage('terminal-start-original-process')
      const xterm = await openTerminalThroughUi(page)
      await xterm.click({ position: { x: 40, y: 20 } })
      const terminalPidPath = join(config.workspaceDirectory, 'refresh-terminal.pid')
      const command = `export KK_REFRESH_MARKER='${config.terminalMarker}' && printf '%s %s\\n' "$$" "$KK_REFRESH_MARKER" > '${terminalPidPath}'`
      await page.keyboard.type(command, { delay: 2 })
      await page.keyboard.press('Enter')
      const initialProof = await awaitFile(terminalPidPath, (text) => text.endsWith('\n'), TERMINAL_TIMEOUT)
      const [initialPid, initialMarker] = initialProof.trim().split(' ')
      if (initialMarker !== config.terminalMarker) throw namedError('TerminalInitialStateMissing')
      const terminalPid = Number.parseInt(initialPid, 10)
      if (!Number.isSafeInteger(terminalPid)) throw namedError('TerminalIdentityMissing')
      process.kill(terminalPid, 0)
      emit({ event: 'terminal-ready', terminalPid })

      stage('await-new-binding')
      const next = await lines.next()
      if (next.done) throw namedError('ProtocolError')
      const binding = JSON.parse(next.value)
      if (typeof binding.entryUrl !== 'string' || binding.viewId !== config.viewId
          || !/^[1-9][0-9]*$/.test(binding.bindingEpoch ?? '')) throw namedError('ProtocolError')

      // The old epoch is fenced now. Switch between already open tabs without opening a
      // remote file or giving the old binding time to persist the change on the server.
      stage('change-active-editor-before-pagehide')
      await activeTab('editable.txt').waitFor({ state: 'visible', timeout: EDITOR_TIMEOUT })
      await alternateTab.click({ timeout: EDITOR_TIMEOUT })
      await activeTab('alternate.txt').waitFor({ state: 'visible', timeout: EDITOR_TIMEOUT })
      // Navigate normally in the same tab, so the old workbench saves state on pagehide.
      stage('top-level-refresh-navigation')
      const response = await page.goto(new URL(binding.entryUrl, config.baseUrl).href, {
        waitUntil: 'domcontentloaded', timeout: WORKBENCH_TIMEOUT,
      })
      if (!response?.ok()) throw namedError('RefreshedWorkbenchEntryFailed')
      await page.locator('.monaco-workbench').waitFor({ state: 'visible', timeout: WORKBENCH_TIMEOUT })
      // Observe the restored layout before touching either the editor or Terminal on the new epoch.
      stage('verify-rebound-active-editor')
      await activeTab('alternate.txt').waitFor({ state: 'visible', timeout: EDITOR_TIMEOUT })
      emit({ event: 'rebound-editor-restored', editor: 'alternate.txt' })
      stage('terminal-restore')
      process.kill(terminalPid, 0)
      const restoredTerminal = page.locator('.terminal-wrapper .xterm').first()
      await restoredTerminal.waitFor({ state: 'visible', timeout: TERMINAL_TIMEOUT })
      stage('terminal-verify-original-shell')
      await restoredTerminal.click({ position: { x: 40, y: 20 } })
      const proofPath = join(config.workspaceDirectory, 'refresh-terminal.proof')
      await page.keyboard.type(`printf '%s %s\\n' "$$" "$KK_REFRESH_MARKER" > '${proofPath}'`, { delay: 2 })
      await page.keyboard.press('Enter')
      const proof = await awaitFile(proofPath, (text) => text.includes('\n'), TERMINAL_TIMEOUT)
      const [actualPid, actualMarker] = proof.trim().split(' ')
      const restoredPid = Number.parseInt(actualPid, 10)
      if (restoredPid !== terminalPid || actualMarker !== config.terminalMarker) {
        process.stderr.write(`Terminal before refresh: pid=${terminalPid}; after: pid=${restoredPid}; original state=${actualMarker === config.terminalMarker}\n`)
        throw namedError(restoredPid !== terminalPid ? 'TerminalProcessChanged' : 'TerminalProcessStateLost')
      }
      process.kill(restoredPid, 0)
      emit({ event: 'terminal-restored', terminalPid: restoredPid })
      await browser.close()
      browser = null
      emit({ event: 'done' })
      return
    }

    if (config.scenario === 'active-editor-reload') {
      page.on('dialog', (dialog) => { void dialog.accept() })
      const viewPath = `/ide/${config.environmentId}/${config.viewId}/`
      for (let iteration = 1; iteration <= 20; iteration++) {
        const next = await lines.next()
        if (next.done || JSON.parse(next.value).continue !== true) throw namedError('ProtocolError')
        const name = iteration % 2 === 1 ? 'editable.txt' : 'alternate.txt'
        const row = page.locator('.explorer-folders-view').getByText(name, { exact: true })
        const active = page.locator('.tab[aria-selected="true"]').filter({ hasText: name })
        stage(`activate-editor-${iteration}`)
        await row.dblclick({ timeout: WORKBENCH_TIMEOUT })
        await active.waitFor({ state: 'visible', timeout: EDITOR_TIMEOUT })
        // Alternate files and reload immediately: the previous layout cannot satisfy the assertion.
        stage(`reload-active-editor-${iteration}`)
        const response = await page.reload({ waitUntil: 'domcontentloaded', timeout: WORKBENCH_TIMEOUT })
        if (!response?.ok() || new URL(response.url()).pathname !== viewPath) {
          throw namedError('GatewayReloadFailed')
        }
        await active.waitFor({ state: 'visible', timeout: EDITOR_TIMEOUT })
        emit({ event: 'active-editor-restored', iteration })
      }
      await browser.close()
      browser = null
      emit({ event: 'done' })
      return
    }

    if (config.scenario === 'attachment') {
      stage('attachment-editor')
      if (typeof config.attachmentText !== 'string' || config.attachmentText.length === 0) {
        throw namedError('ConfigurationError')
      }
      const explorerRows = async () =>
        page.locator('.explorer-folders-view .monaco-list-row').evaluateAll((rows) =>
          rows.map((row) => ({
            text: row.textContent?.trim() ?? '',
            label: row.getAttribute('aria-label'),
            selected: row.getAttribute('aria-selected'),
          })),
        )
      const rowsBefore = await explorerRows()
      await waitForEditorText(page, config.attachmentText)
      const editor = page.locator('.monaco-editor .view-lines').first()
      await editor.click()
      await page.keyboard.press('Control+a')
      await page.keyboard.type('attempted attachment edit')
      await page.waitForTimeout(500)
      await waitForEditorText(page, config.attachmentText)
      if ((await editor.innerText()).includes('attempted attachment edit')) {
        throw namedError('AttachmentWasEditable')
      }
      if (JSON.stringify(await explorerRows()) !== JSON.stringify(rowsBefore)) {
        throw namedError('AttachmentRevealedExplorer')
      }
      emit({ event: 'attachment-ready' })
      const acknowledge = await lines.next()
      if (acknowledge.done || JSON.parse(acknowledge.value).continue !== true) {
        throw namedError('ProtocolError')
      }
      await browser.close()
      browser = null
      emit({ event: 'done' })
      return
    }

    if (config.scenario === 'configuration') {
      // The applied workbench theme is observed from the real workbench class, not from a probe.
      const awaitTheme = async (theme) => {
        stage('configuration-theme')
        if (typeof theme !== 'string' || !/^[a-z0-9_-]{1,60}$/.test(theme)) {
          throw namedError('ConfigurationError')
        }
        await page.waitForFunction(
          (expected) =>
            document.querySelector('.monaco-workbench')?.classList.contains(
              `vscode-theme-defaults-themes-${expected}-json`,
            ),
          theme,
          { timeout: WORKBENCH_TIMEOUT },
        )
      }
      // The probe runs inside the managed extension host and reports the registered settings.
      const awaitProbe = async () => {
        stage('configuration-probe')
        await awaitFile(
          join(config.workspaceDirectory, 'config-probe.json'),
          (content) => {
            try {
              return typeof JSON.parse(content) === 'object'
            } catch {
              return false
            }
          },
          WORKBENCH_TIMEOUT,
        )
        emit({ event: 'configuration-ready' })
      }

      stage('configuration-cold-first-surface')
      const explicitLight = config.expectedTheme === 'light_modern'
      // On a fresh profile an explicit setting may only be applied after the initial fallback.
      if (explicitLight) {
        await assertFirstEditorSurface(page, KK_STUDIO_DARK_BACKGROUND, LIGHT_MODERN_BACKGROUND)
      } else {
        await assertFirstEditorSurface(page, KK_STUDIO_DARK_BACKGROUND)
      }
      await awaitTheme(config.expectedTheme)
      if (explicitLight) {
        await assertCachedLightModern(page)
        await awaitTheme(config.expectedTheme)
      }
      await awaitProbe()
      const acknowledge = await lines.next()
      if (acknowledge.done || JSON.parse(acknowledge.value).continue !== true) {
        throw namedError('ProtocolError')
      }
      if (!explicitLight) await acceptExplorerRefresh(page, config, lines)
      await browser.close()
      browser = null
      emit({ event: 'done' })
      return
    }

    if (config.scenario === 'dirty-close') {
      stage('dirty-editor')
      const editor = await openEditableEditor(page, fileRow)
      emit({ event: 'editor-ready' })
      const ready = await lines.next()
      if (ready.done || JSON.parse(ready.value).continue !== true) throw namedError('ProtocolError')
      await editor.click()
      await page.keyboard.press('End')
      await page.keyboard.type(' dirty acceptance')
      await waitForEditorText(page, 'dirty acceptance')
      try {
        await page.locator('.tab.dirty').first().waitFor({ state: 'visible', timeout: EDITOR_TIMEOUT })
      } catch (error) {
        process.stderr.write(`tab classes: ${JSON.stringify(await page.locator('.tab').evaluateAll((tabs) => tabs.map((tab) => ({ class: tab.className, label: tab.getAttribute('aria-label') }))))}\n`)
        throw error
      }
      const cookies = await context.cookies()
      const cookie = cookies.find((item) => item.name === 'kk_ide_session')
      if (!cookie) throw namedError('MissingSessionCookie')
      emit({ event: 'dirty-ready', cookie: cookie.value })
      for (const choice of ['Cancel', "Don't Save"]) {
        stage('native-close-dialog')
        const dialog = page.locator('.monaco-dialog-box').filter({ hasText: 'editable.txt' }).first()
        await dialog.waitFor({ state: 'visible', timeout: WORKBENCH_TIMEOUT })
        emit({ event: 'close-prompt' })
        const next = await lines.next()
        if (next.done || JSON.parse(next.value).continue !== true) throw namedError('ProtocolError')
        await dialog.getByRole('button', { name: choice, exact: true }).click()
        emit({ event: 'dialog-answered' })
      }
      const next = await lines.next()
      if (next.done || JSON.parse(next.value).continue !== true) throw namedError('ProtocolError')
      await browser.close()
      browser = null
      emit({ event: 'done' })
      return
    }

    if (config.scenario === 'lease-expiry-dirty') {
      const editablePath = join(config.workspaceDirectory, 'editable.txt')
      const initialText = 'initial text in workspace'
      const marker = 'lease-expiry-dirty'

      stage('editor-open-file')
      const editor = await openEditableEditor(page, fileRow)
      emit({ event: 'editor-ready' })
      const ready = await lines.next()
      if (ready.done || JSON.parse(ready.value).continue !== true) throw namedError('ProtocolError')

      stage('editor-type')
      await editor.click()
      await page.keyboard.press('End')
      await page.keyboard.type(` ${marker}`, { delay: 20 })
      await waitForEditorText(page, marker)
      await page.locator('.tab.dirty').first().waitFor({ state: 'visible', timeout: EDITOR_TIMEOUT })

      if ((await readFile(editablePath, 'utf8')) !== initialText) {
        throw namedError('DirtyFileWasSaved')
      }
      const cookies = await context.cookies()
      const cookie = cookies.find((item) => item.name === 'kk_ide_session')
      if (!cookie) throw namedError('MissingSessionCookie')
      emit({ event: 'dirty-ready', cookie: cookie.value })

      // Keep the dirty editor alive until the Daemon's lease timer reclaims this view.
      stage('await-expiry')
      const expired = await lines.next()
      if (expired.done || JSON.parse(expired.value).continue !== true) throw namedError('ProtocolError')
      page.on('dialog', (dialog) => { void dialog.accept() })
      stage('reload-expired-view')
      const response = await page.reload({ waitUntil: 'domcontentloaded', timeout: WORKBENCH_TIMEOUT })
      if (response === null || response.status() < 400) throw namedError('ExpiredViewAuthorized')
      stage('closing-browser')
      await browser.close()
      browser = null
      emit({ event: 'done' })
      return
    }

    // 2. Terminal interaction: open terminal, type command, assert output & exit code
    stage('terminal-open')
    const xterm = await openTerminalThroughUi(page)
    await xterm.click({ position: { x: 40, y: 20 } })

    stage('terminal-execute')
    // Command writes output to test-output.txt and exit code to exit-code.txt
    const outputPath = join(config.workspaceDirectory, 'test-output.txt')
    const exitCodePath = join(config.workspaceDirectory, 'exit-code.txt')
    const command =
      'echo "hello from terminal" > test-output.txt && echo "EXIT_CODE=$?" > exit-code.txt'
    await page.keyboard.type(command, { delay: 15 })
    await page.keyboard.press('Enter')

    stage('terminal-assert')
    const outputContent = await awaitFile(
      outputPath,
      (content) => content.includes('hello from terminal'),
      TERMINAL_TIMEOUT,
    )
    if (outputContent.trim() !== 'hello from terminal') {
      throw namedError('TerminalOutputMismatch')
    }

    const exitContent = await awaitFile(
      exitCodePath,
      (content) => content.includes('EXIT_CODE=0'),
      TERMINAL_TIMEOUT,
    )
    if (!exitContent.includes('EXIT_CODE=0')) {
      throw namedError('TerminalExitCodeError')
    }

    // 双向 payload：真实工作台 WebSocket 必须在本视图路径上既发送又接收过帧
    stage('terminal-duplex')
    const duplex = await workbenchSockets.awaitDuplex(TERMINAL_TIMEOUT)
    emit({ event: 'websocket-duplex', sent: duplex.sent, received: duplex.received, viewFrames: true })
    emit({ event: 'terminal-success' })

    // 3. File editing interaction: open file, type in Monaco editor, save with Ctrl+S, assert fs
    stage('editor-open-file')
    const editor = await openEditableEditor(page, fileRow)

    stage('editor-type')
    await editor.click()
    await page.keyboard.press('End')
    await page.keyboard.press('Enter')
    const appendText = 'appended by playwright in monaco editor'
    await page.keyboard.type(appendText, { delay: 20 })
    await waitForEditorText(page, appendText)

    stage('editor-save')
    await editor.click()
    await page.keyboard.press('Control+s')

    stage('editor-assert-disk')
    const editablePath = join(config.workspaceDirectory, 'editable.txt')
    const savedContent = await awaitFile(
      editablePath,
      (content) => content.includes(appendText),
      FILE_TIMEOUT,
    )
    if (!savedContent.includes(appendText) || !savedContent.includes('initial text in workspace')) {
      throw namedError('SavedContentMismatch')
    }

    emit({ event: 'file-saved' })
    await acceptQuickOpen(page, config.workspaceDirectory)

    // 4. Await parent acknowledgment before tearing down
    stage('await-ack')
    const next = await lines.next()
    if (next.done || next.value.trim().length === 0) {
      throw namedError('ProtocolError')
    }
    const message = JSON.parse(next.value)
    if (message.continue !== true) {
      throw namedError('ProtocolError')
    }

    stage('closing-browser')
    await browser.close()
    browser = null
    stage('done')
    emit({ event: 'done' })
  } catch (error) {
    failure = error
    failureStage = currentStage
  } finally {
    if (browser !== null) {
      try {
        await browser.close()
      } catch (error) {
        cleanupFailure = error
      }
    }
  }

  if (failure !== null) {
    currentStage = failureStage
    if (cleanupFailure !== null) {
      throw namedError('ScenarioAndCleanupError')
    }
    throw failure
  }
  if (cleanupFailure !== null) {
    throw cleanupFailure
  }
}

async function main() {
  if (process.versions.node.split('.')[0] !== '24') {
    throw namedError('ConfigurationError')
  }
  const lines = createInterface({ input: process.stdin, crlfDelay: Infinity })[
    Symbol.asyncIterator
  ]()
  const first = await lines.next()
  if (first.done || first.value.trim().length === 0) {
    throw namedError('ConfigurationError')
  }
  await run(parseConfig(first.value), lines)
}

main().then(
  () => {
    process.exitCode = 0
  },
  (error) => {
    process.stderr.write(`${error?.stack || error}\n`)
    emit({ event: 'failure', stage: currentStage, detail: safeDetail(error) })
    process.exitCode = 1
  },
)
