// Production browser acceptance driver for real code-server workbench in Chromium.
//
// Real Chromium opens the Studio IDE view through the external bootstrap URL:
// no request is intercepted, mocked or fulfilled.
//
// Protocol (stdin): the first line is the JSON configuration:
//   {playwrightModule, baseUrl, accountCookie, eventUrl, environmentId, browserSessionId,
//    workspaceDirectory, browserTempDirectory, entryUrl, viewId, bindingEpoch, claimId, daemonTarget,
//    scenario?, expectedTheme?}
// later lines are {"continue":true} for synchronization; the lease-expiry-dirty scenario
// waits for the authoritative release before attempting to reload the expired view.
// The top-level-refresh and native-ready scenarios accept the next {entryUrl, viewId, bindingEpoch, claimId}.
// Default configuration waits for a continuation after Java writes the new Explorer file.
// The shared-documents scenario takes separate configs for the initial peers and the
// recovery view; continuation barriers let Java inspect disk and restart the Daemon.
//
// Protocol (stdout): newline delimited JSON only:
//   {"event":"stage","stage":"<safe fixed name>"}
//   {"event":"workbench-ready"}
//   {"event":"editor-ready"}
//   {"event":"active-editor-restored","iteration":<n>}
//   {"event":"rebound-editor-restored","editor":"alternate.txt"}
//   {"event":"dirty-ready","cookie":"<session-cookie>"}
//   {"event":"terminal-success"}
//   {"event":"websocket-duplex","sent":<n>,"received":<n>,"ideDataStream":true}
//   {"event":"file-saved"}
//   {"event":"quick-open-found-file"}
//   {"event":"native-workbench-ready","navigationToReadyMs":<n>}
//   {"event":"configuration-ready"}
//   {"event":"explorer-ready-for-disk-write"}
//   {"event":"done"}
//   {"event":"failure","stage":"<safe fixed name>","detail":"<error class or HTTP code>"}

import { existsSync, watch } from 'node:fs'
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { basename, dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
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
    'claimId',
    'eventUrl',
    'browserPublicKey',
    'browserPrivateKey',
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
    claimId: config.claimId,
    eventUrl: config.eventUrl,
    browserPublicKey: config.browserPublicKey,
    browserPrivateKey: config.browserPrivateKey,
    daemonTarget: config.daemonTarget,
    nativeReady: config.nativeReady,
    scenario: config.scenario,
    expectedTheme: config.expectedTheme,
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

/** Observes successful nonempty writes and reads on the production ide-data stream. */
function watchIdeDataStream(parentPage) {
  return {
    async awaitDuplex(timeoutMs) {
      const deadline = Date.now() + timeoutMs
      while (Date.now() < deadline) {
        const traffic = await parentPage.evaluate(() => window.__kkIdeDataStreamTraffic)
        if (traffic?.sent > 0 && traffic?.received > 0) return traffic
        await new Promise((resolve) => setTimeout(resolve, 100))
      }
      throw namedError('IdeDataStreamDuplexTimeout')
    },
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

async function focusEditor(page, editor) {
  await editor.click()
  // A visible model does not imply that Monaco has taken keyboard focus from
  // the terminal. Wait for the editing control before sending non-replayed keys.
  await page.waitForFunction(() => document.activeElement?.closest('.monaco-editor') != null,
    null, { timeout: EDITOR_TIMEOUT })
}

/** Opens editable.txt through the explorer and waits for its original text. */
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

  // A managed workbench does not take focus on startup. Activate the iframe
  // before sending the terminal shortcut through the parent page's keyboard.
  await page.locator('.part.editor').click({ position: { x: 12, y: 40 } })
  await page.keyboard.press('Control+Backquote')

  await xterm.waitFor({ state: 'visible', timeout: TERMINAL_TIMEOUT })
  return xterm
}

// Sample before paint, starting in the new document rather than after goto/extension activation.
function repositoryRoot() {
  let directory = dirname(fileURLToPath(import.meta.url))
  while (!existsSync(join(directory, 'client', 'web', 'package.json'))) {
    const parent = dirname(directory)
    if (parent === directory) throw namedError('FrontendSourceUnavailable')
    directory = parent
  }
  return directory
}

async function buildProductionBridgeBundle() {
  const root = repositoryRoot()
  const frontend = join(root, 'client', 'web')
  const src = join(frontend, 'src')
  const require = createRequire(join(frontend, 'package.json'))
  const esbuild = require('esbuild')
  const entry = `
    import { startIdeDataBridge } from ${JSON.stringify(join(src, 'features/environment/ide/ide-data-bridge.ts'))};
    import { DaemonConnections } from ${JSON.stringify(join(src, 'platform/mux/daemon-connections.ts'))};
    import { ApplicationEventManager } from ${JSON.stringify(join(src, 'platform/app-events/manager.ts'))};
    import { relayPublicKey } from ${JSON.stringify(join(src, 'platform/mux/relay.ts'))};
    import { create, toBinary } from '@bufbuild/protobuf';
    import { EndToEndOpenSchema } from ${JSON.stringify(join(src, 'shared/api/generated/control_pb.ts'))};
    import { IdeDataOpenSchema } from ${JSON.stringify(join(src, 'shared/api/generated/ide_pb.ts'))};
    export { startIdeDataBridge, DaemonConnections, ApplicationEventManager, relayPublicKey, create, toBinary, EndToEndOpenSchema, IdeDataOpenSchema };
  `
  const result = await esbuild.build({
    stdin: { contents: entry, resolveDir: frontend, sourcefile: 'ide-production-bridge-entry.ts' },
    alias: { '@': src },
    bundle: true,
    format: 'iife',
    globalName: 'KkStudioProductionBridge',
    platform: 'browser',
    target: 'es2022',
    write: false,
  })
  return result.outputFiles[0].text
}

async function setupProductionBridge(page, config, bundle) {
  const response = await page.goto(new URL('/index.html', config.baseUrl).href)
  if (!response?.ok()) throw namedError('MissingProductionBridgeParent')
  let injectedKey = false
  await page.evaluate((privateKey) => {
    const bytes = Uint8Array.from(atob(privateKey.replaceAll('-', '+').replaceAll('_', '/') + '='), value => value.charCodeAt(0))
    const descriptor = Object.getOwnPropertyDescriptor(Crypto.prototype, 'getRandomValues')
    window.__kkGetRandomValuesDescriptor = descriptor
    Object.defineProperty(Crypto.prototype, 'getRandomValues', {
      ...descriptor,
      value(array) {
        if (!window.__kkInjectedRelayKey && array.byteLength === 32) {
          array.set(bytes)
          window.__kkInjectedRelayKey = true
          return array
        }
        return descriptor.value.call(this, array)
      },
    })
  }, config.browserPrivateKey)
  try {
    await page.addScriptTag({ content: bundle })
  } finally {
    injectedKey = await page.evaluate(() => {
      const used = window.__kkInjectedRelayKey === true
      delete window.__kkInjectedRelayKey
      return used
    })
    await page.evaluate(() => {
      Object.defineProperty(Crypto.prototype, 'getRandomValues', window.__kkGetRandomValuesDescriptor)
      delete window.__kkGetRandomValuesDescriptor
    })
  }
  if (!injectedKey) throw namedError('BridgeIdentityNotInitialized')
  const identityMatches = await page.evaluate(expected =>
    window.KkStudioProductionBridge?.relayPublicKey === expected, config.browserPublicKey)
  if (!identityMatches) throw namedError('BridgeIdentityMismatch')
  await page.evaluate(async (binding) => {
    const modules = window.KkStudioProductionBridge
    if (modules == null) throw new Error('production bridge bundle unavailable')
    const iframe = document.createElement('iframe')
    iframe.name = 'kk-ide-workbench'
    iframe.sandbox = 'allow-scripts allow-same-origin allow-forms allow-popups allow-downloads allow-modals'
    iframe.allow = 'clipboard-read; clipboard-write'
    iframe.style.cssText = 'width:100%;height:100%;border:0'
    let manager
    let stopBridge
    async function bind(next) {
      stopBridge?.()
      manager?.disconnect()
      manager = new modules.ApplicationEventManager({ url: next.eventUrl })
      await new Promise((resolve, reject) => {
        let unsubscribe
        const timer = setTimeout(() => { unsubscribe?.(); reject(new Error('event connection timeout')) }, 15000)
        unsubscribe = manager.subscribeConnectionState((state) => {
          if (state.status === 'ready') { clearTimeout(timer); unsubscribe(); resolve() }
          else if (state.status === 'stopped') { clearTimeout(timer); unsubscribe(); reject(new Error('event connection stopped')) }
        })
        manager.connect()
      })
      await manager.registerUsage({
        browserSessionId: next.browserSessionId,
        views: [{ environmentId: next.environmentId, viewId: next.viewId,
          claimId: next.claimId, bindingEpoch: next.bindingEpoch }],
      })
      const connections = new modules.DaemonConnections(undefined, undefined, () => false)
      const target = next.daemonTarget
      const frameWindow = iframe.contentWindow
      if (frameWindow == null || target == null || typeof target.daemonPublicKey !== 'string'
          || typeof target.daemonInstanceId !== 'string') throw new Error('IDE Daemon target unavailable')
      const snapshot = {
        iframeWindow: frameWindow, ideOrigin: new URL(next.entryUrl).origin,
        environmentId: next.environmentId, viewId: next.viewId, bindingEpoch: next.bindingEpoch,
        daemonTarget: { ...target, environmentId: next.environmentId, p2p: null },
      }
      const traffic = window.__kkIdeDataStreamTraffic = { sent: 0, received: 0 }
      const wrapStream = (stream) => new Proxy(stream, {
        get(actual, property) {
          if (property === 'write') {
            return async (bytes) => {
              await actual.write(bytes)
              if (bytes.byteLength > 0) traffic.sent += 1
            }
          }
          if (property === Symbol.asyncIterator) {
            return () => (async function* () {
              for await (const chunk of actual) {
                if (chunk.byteLength > 0) traffic.received += 1
                yield chunk
              }
            })()
          }
          const value = Reflect.get(actual, property, actual)
          return typeof value === 'function' ? value.bind(actual) : value
        },
      })
      stopBridge = modules.startIdeDataBridge(window, () => snapshot, async (active, options, signal) => {
        const params = modules.toBinary(modules.EndToEndOpenSchema, modules.create(modules.EndToEndOpenSchema, {
          reference: active.viewId,
          bindingEpoch: BigInt(active.bindingEpoch),
          params: modules.toBinary(modules.IdeDataOpenSchema, modules.create(modules.IdeDataOpenSchema, {
            reconnectionToken: options.reconnectionToken, reconnect: options.reconnect,
          })),
        }))
        try {
          const opened = await connections.openStream(active.daemonTarget, 'ide-data', params, 1, signal, manager)
          return { ...opened, stream: wrapStream(opened.stream) }
        } catch (error) {
          if (window.__kkIdeDataOpenFailure == null) {
            const parts = []
            let cause = error
            for (let depth = 0; cause != null && depth < 4; depth++, cause = cause.cause) {
              const name = cause instanceof Error ? cause.name : 'Error'
              const detail = cause instanceof Error ? cause.message.replaceAll(/[^A-Za-z0-9 _-]/g, '').slice(0, 60) : ''
              const code = typeof cause.code === 'number' ? ` code=${cause.code}` : ''
              parts.push(`${name}${code}${detail ? `: ${detail}` : ''}`)
            }
            window.__kkIdeDataOpenFailure = parts.join(' <- ')
            console.error('IDE_DATA_OPEN_FAILED', window.__kkIdeDataOpenFailure)
          }
          throw error
        }
      }, connections)
      if (next.nativeReady) {
        window.__kkNativeReady = new Promise((resolve, reject) => {
          const started = performance.now()
          const timeout = setTimeout(() => reject(new Error('native ready message missing')), 60_000)
          const onMessage = (event) => {
            const data = event.data
            if (event.source !== iframe.contentWindow || event.origin !== new URL(next.entryUrl).origin
                || data?.type !== 'kk-studio.ide.workbench-ready' || data.viewId !== next.viewId
                || data.bindingEpoch !== next.bindingEpoch || Object.keys(data).length !== 3) return
            clearTimeout(timeout)
            window.removeEventListener('message', onMessage)
            resolve({ elapsed: performance.now() - started })
          }
          window.addEventListener('message', onMessage)
        })
      }
      iframe.src = next.entryUrl
      window.__kkIdeParentConfig = { ...next }
      window.__kkIdeParent = { bind, iframe, manager, stop: () => { stopBridge?.(); manager?.disconnect() } }
    }
    document.body.replaceChildren(iframe)
    await bind(binding)
  }, config)
}

function workbenchFramePage(page) {
  const findFrame = () => page.frame({ name: 'kk-ide-workbench' })
  return new Proxy(page, {
    get(target, property) {
      if (property === 'keyboard' || property === 'context' || property === 'on' || property === 'bringToFront') {
        const value = Reflect.get(target, property, target)
        return typeof value === 'function' ? value.bind(target) : value
      }
      if (property === 'reload') return (options) => {
        const frame = findFrame()
        if (frame == null) throw namedError('WorkbenchFrameUnavailable')
        return frame.goto(frame.url(), options)
      }
      if (['locator', 'getByRole', 'getByText', 'getByLabel', 'evaluate', 'waitForFunction', 'waitForTimeout', 'url'].includes(property)) {
        const frame = findFrame()
        if (frame == null) throw namedError('WorkbenchFrameUnavailable')
        const value = Reflect.get(frame, property, frame)
        return typeof value === 'function' ? value.bind(frame) : value
      }
      const value = Reflect.get(target, property, target)
      return typeof value === 'function' ? value.bind(target) : value
    },
  })
}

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
  await focusEditor(page, editor)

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
}

async function observeNativeReady(context, firstPage, config, lines, bundle) {
  async function observe(page, binding, initial) {
    await page.bringToFront()
    const next = { ...config, ...binding, nativeReady: true }
    if (initial) {
      await setupProductionBridge(page, next, bundle)
    } else {
      await page.evaluate(async (updated) => {
        if (window.__kkIdeParent?.iframe == null) throw new Error('native parent iframe unavailable')
        await window.__kkIdeParent.bind({ ...window.__kkIdeParentConfig, ...updated })
      }, next)
    }
    const result = await page.evaluate(() => window.__kkNativeReady)
    const frame = page.frame({ name: 'kk-ide-workbench' })
    if (frame == null) throw namedError('WorkbenchFrameUnavailable')
    const nativeMark = await frame.evaluate(() =>
      performance.getEntriesByName('code/restoreEditors/editorGroupsReady').length > 0)
    if (!nativeMark) throw namedError('NativeEditorGroupsReadyMarkMissing')
    emit({ event: 'native-workbench-ready', navigationToReadyMs: Math.round(result.elapsed) })
  }

  async function nextEntry() {
    const next = await lines.next()
    if (next.done) throw namedError('ProtocolError')
    const entry = JSON.parse(next.value)
    if (typeof entry?.entryUrl !== 'string' || typeof entry?.viewId !== 'string'
        || typeof entry?.bindingEpoch !== 'string' || typeof entry?.claimId !== 'string') throw namedError('ProtocolError')
    return entry
  }

  stage('native-ready-cold')
  await observe(firstPage, config, true)
  stage('native-ready-second-window')
  const second = await nextEntry()
  const secondPage = await context.newPage()
  await observe(secondPage, second, true)
  stage('native-ready-original-window-resume')
  await observe(firstPage, await nextEntry(), false)
}

async function acceptSharedDocuments(browser, firstPage, first, lines, expect) {
  async function nextBinding() {
    const next = await lines.next()
    if (next.done) throw namedError('ProtocolError')
    return parseConfig(next.value)
  }

  const second = await nextBinding()
  if (second.environmentId !== first.environmentId || second.workspaceDirectory !== first.workspaceDirectory
      || second.viewId === first.viewId || second.browserSessionId === first.browserSessionId
      || second.browserPublicKey === first.browserPublicKey
      || second.accountCookie.value === first.accountCookie.value) throw namedError('ConfigurationError')

  async function proceed() {
    const message = await lines.next()
    if (message.done || JSON.parse(message.value)?.continue !== true) throw namedError('ProtocolError')
  }

  const filename = 'shared-draft.txt'
  const bundle = await buildProductionBridgeBundle()
  async function attach(page, config) {
    await setupProductionBridge(page, config, bundle)
    const frame = page.frameLocator('iframe[name="kk-ide-workbench"]')
    const text = frame.locator('.editor-group-container.active .editor-instance .view-lines:visible')
    const tab = frame.locator('.tab', { hasText: filename })
    await watchIdeDataStream(page).awaitDuplex(EDITOR_TIMEOUT)
    return { page, frame, text, tab }
  }

  async function open(page, config) {
    const view = await attach(page, config)
    const file = view.frame.locator('.explorer-folders-view').getByText(filename, { exact: true })
    await file.dblclick({ timeout: WORKBENCH_TIMEOUT })
    await expectLines(view, 'base', 'last')
    await expect(view.tab).toHaveCount(1, { timeout: EDITOR_TIMEOUT })
    await expect(view.tab).not.toHaveClass(/\bdirty\b/, { timeout: EDITOR_TIMEOUT })
    return view
  }

  async function focus(view) {
    await view.page.bringToFront()
    await focusEditor(workbenchFramePage(view.page), view.text)
  }

  async function insertPrefix(view, value) {
    await focus(view)
    await view.page.keyboard.press('Control+Home')
    await view.page.keyboard.type(value)
  }

  async function expectLines(view, firstLine, secondLine) {
    const lines = view.text.locator('.view-line')
    await expect(lines.nth(0)).toHaveText(firstLine, { timeout: EDITOR_TIMEOUT })
    await expect(lines.nth(1)).toHaveText(secondLine, { timeout: EDITOR_TIMEOUT })
  }

  async function expectDirty(view, firstLine, secondLine) {
    await expectLines(view, firstLine, secondLine)
    await expect(view.tab).toHaveClass(/\bdirty\b/, { timeout: EDITOR_TIMEOUT })
  }

  async function newContext(config) {
    const context = await browser.newContext({ viewport: { width: 1280, height: 720 } })
    await context.addCookies([config.accountCookie])
    return context
  }

  stage('shared-open-first')
  const left = await open(firstPage, first)
  stage('shared-open-second')
  const context = await newContext(second)
  const right = await open(await context.newPage(), second)
  async function expectBothDirty(firstLine, secondLine) {
    await expectDirty(left, firstLine, secondLine)
    await expectDirty(right, firstLine, secondLine)
  }
  emit({ event: 'shared-editors-ready' })
  await proceed()

  stage('shared-edit-propagation')
  await insertPrefix(left, 'A')
  await expectBothDirty('Abase', 'last')
  emit({ event: 'shared-draft-dirty' })
  await proceed()

  stage('shared-member-edit')
  await focus(right)
  await right.page.keyboard.press('Control+Home')
  await right.page.keyboard.press('ArrowDown')
  await right.page.keyboard.press('End')
  await right.page.keyboard.type('C')
  await expectBothDirty('Abase', 'lastC')

  stage('shared-owner-local-history')
  await focus(left)
  await left.page.keyboard.press('Control+z')
  await expectBothDirty('base', 'lastC')
  await left.page.keyboard.press('Control+y')
  await expectBothDirty('Abase', 'lastC')

  stage('shared-member-local-history')
  await focus(right)
  await right.page.keyboard.press('Control+z')
  await expectBothDirty('Abase', 'last')
  await right.page.keyboard.press('Control+y')
  await expectBothDirty('Abase', 'lastC')
  emit({ event: 'shared-local-history-verified' })
  await proceed()

  stage('shared-peer-save')
  await focus(right)
  await right.page.keyboard.press('Control+s')
  for (const { tab } of [left, right]) {
    await expect(tab).not.toHaveClass(/\bdirty\b/, { timeout: EDITOR_TIMEOUT })
  }
  emit({ event: 'shared-document-saved' })
  await proceed()

  stage('shared-recovery-edit-propagation')
  await insertPrefix(right, 'B')
  await expectBothDirty('BAbase', 'lastC')
  emit({ event: 'shared-recovery-draft-dirty' })
  await proceed()

  stage('shared-close-dirty-first')
  // The normal view close was issued by Studio while this peer's shared tab was still dirty.
  await expect(left.tab).toHaveCount(0, { timeout: EDITOR_TIMEOUT })
  stage('shared-close-dirty-second')
  await right.page.bringToFront()
  await right.tab.hover()
  await right.tab.locator('.tab-actions .codicon-close-small').click({ timeout: EDITOR_TIMEOUT })
  await expect(right.tab).toHaveCount(0, { timeout: EDITOR_TIMEOUT })
  await Promise.all([left.page.context().close(), right.page.context().close()])
  emit({ event: 'shared-old-workbenches-closed' })

  stage('shared-open-fresh-workbench')
  const recoveredBinding = await nextBinding()
  if (recoveredBinding.environmentId !== first.environmentId
      || recoveredBinding.accountCookie.value !== first.accountCookie.value
      || [first, second].some(old => old.viewId === recoveredBinding.viewId
        || old.browserSessionId === recoveredBinding.browserSessionId
        || old.daemonTarget.daemonInstanceId === recoveredBinding.daemonTarget.daemonInstanceId)) {
    throw namedError('ConfigurationError')
  }
  const recoveredContext = await newContext(recoveredBinding)
  const recovered = await attach(await recoveredContext.newPage(), recoveredBinding)
  const part = recovered.frame.locator('.part.editor')
  await part.click({ position: { x: 12, y: 40 }, timeout: WORKBENCH_TIMEOUT })
  await expect(recovered.tab).toHaveCount(0, { timeout: EDITOR_TIMEOUT })

  stage('shared-open-unsaved-document')
  await recovered.page.keyboard.press('F1')
  const picker = recovered.frame.locator('.quick-input-widget')
  await picker.locator('input').fill('>File: Open Unsaved Shared Document', { timeout: EDITOR_TIMEOUT })
  await picker.locator('a').filter({ hasText: /Open Unsaved Shared Document/ }).click({ timeout: EDITOR_TIMEOUT })
  await picker.getByText(filename, { exact: true }).click({ timeout: EDITOR_TIMEOUT })
  await expectDirty(recovered, 'BAbase', 'lastC')
  emit({ event: 'shared-recovered-dirty' })
  await proceed()

  stage('shared-save-recovered-document')
  await focusEditor(workbenchFramePage(recovered.page), recovered.text)
  await recovered.page.keyboard.press('Control+s')
  await expect(recovered.tab).not.toHaveClass(/\bdirty\b/, { timeout: EDITOR_TIMEOUT })
  emit({ event: 'shared-recovered-saved' })
}

async function run(config, lines) {
  stage('browser-launch')
  const requireModule = createRequire(config.playwrightModule)
  const { chromium, expect } = requireModule(config.playwrightModule)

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
      // Inherit Playwright's temp root. Nesting Chromium's SingletonSocket under
      // the private home can exceed the Unix socket path limit.
      env: {
        ...process.env,
        HOME: browserTemp,
        XDG_CONFIG_HOME: browserTemp,
        XDG_CACHE_HOME: browserTemp,
        XDG_DATA_HOME: browserTemp,
      },
    })

    const context = await browser.newContext({ viewport: { width: 1280, height: 720 } })
    await context.addCookies([config.accountCookie])
    let page = await context.newPage()
    if (config.scenario === 'shared-documents') {
      await acceptSharedDocuments(browser, page, config, lines, expect)
      await browser.close()
      browser = null
      emit({ event: 'done' })
      return
    }
    if (config.scenario === 'native-ready') {
      const bundle = await buildProductionBridgeBundle()
      await observeNativeReady(context, page, config, lines, bundle)
      await browser.close()
      browser = null
      emit({ event: 'done' })
      return
    }
    if (config.scenario === 'configuration') {
      await page.emulateMedia({ colorScheme: 'light' })
      await page.addInitScript(observeFirstEditorSurface)
    }
    const ideDataStream = watchIdeDataStream(page)
    const bridgeBundle = await buildProductionBridgeBundle()

    // The real production bridge owns a MessagePort between this Studio parent and IDE iframe.
    stage('workbench-goto')
    await setupProductionBridge(page, config, bridgeBundle)
    const parentPage = page
    page = workbenchFramePage(page)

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

      stage('release-old-parent-binding')
      const release = await lines.next()
      if (release.done || JSON.parse(release.value).disconnectParent !== true) throw namedError('ProtocolError')
      await parentPage.evaluate(() => window.__kkIdeParent.stop())

      stage('await-new-binding')
      const next = await lines.next()
      if (next.done) throw namedError('ProtocolError')
      const binding = JSON.parse(next.value)
      if (typeof binding.entryUrl !== 'string' || binding.viewId !== config.viewId
          || typeof binding.claimId !== 'string' || !/^[1-9][0-9]*$/.test(binding.bindingEpoch ?? '')) throw namedError('ProtocolError')

      // The old epoch is fenced now. Switch between already open tabs without opening a
      // remote file or giving the old binding time to persist the change on the server.
      stage('change-active-editor-before-pagehide')
      await activeTab('editable.txt').waitFor({ state: 'visible', timeout: EDITOR_TIMEOUT })
      await alternateTab.click({ timeout: EDITOR_TIMEOUT })
      await activeTab('alternate.txt').waitFor({ state: 'visible', timeout: EDITOR_TIMEOUT })
      // Navigate normally in the same tab, so the old workbench saves state on pagehide.
      stage('top-level-refresh-navigation')
      await setupProductionBridge(parentPage, { ...config, ...binding }, bridgeBundle)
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
      await page.keyboard.type(`printf '%s\\t%s\\t%s\\n' "$$" "$PWD" "$KK_REFRESH_MARKER" > '${proofPath}'`, { delay: 2 })
      await page.keyboard.press('Enter')
      const proof = await awaitFile(proofPath, (text) => text.includes('\n'), TERMINAL_TIMEOUT)
      const [actualPid, actualDirectory, actualMarker] = proof.trim().split('\t')
      const restoredPid = Number.parseInt(actualPid, 10)
      if (!Number.isSafeInteger(restoredPid) || actualDirectory !== config.workspaceDirectory) {
        throw namedError('TerminalWorkingDirectoryLost')
      }
      if (restoredPid !== terminalPid || actualMarker !== config.terminalMarker) {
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
      // Shared file edits can be acknowledged by the Daemon while the tab stays dirty.
      // An untitled buffer is local for both close attempts, regardless of timing.
      await page.locator('.part.editor').click({ position: { x: 12, y: 40 }, timeout: WORKBENCH_TIMEOUT })
      await page.keyboard.press('F1')
      const picker = page.locator('.quick-input-widget')
      await picker.locator('input').fill('>File: New Untitled Text File', { timeout: EDITOR_TIMEOUT })
      await picker.getByText('File: New Untitled Text File', { exact: true }).click({ timeout: EDITOR_TIMEOUT })
      const tab = page.locator('.tab.active', { hasText: /^Untitled-1$/ })
      await expect(tab).toBeVisible({ timeout: EDITOR_TIMEOUT })
      await expect(page.locator('.tab')).toHaveCount(1, { timeout: EDITOR_TIMEOUT })
      const editor = page.locator('.editor-group-container.active .editor-instance .view-lines:visible')
      await expect(editor).toBeVisible({ timeout: EDITOR_TIMEOUT })
      emit({ event: 'editor-ready' })
      const ready = await lines.next()
      if (ready.done || JSON.parse(ready.value).continue !== true) throw namedError('ProtocolError')
      await focusEditor(page, editor)
      await page.keyboard.type('dirty acceptance')
      async function expectLocalDirty() {
        await expect(editor).toContainText('dirty acceptance', { timeout: EDITOR_TIMEOUT })
        await expect(tab).toHaveClass(/\bdirty\b/, { timeout: EDITOR_TIMEOUT })
      }
      await expectLocalDirty()
      const cookies = await context.cookies()
      const cookie = cookies.find((item) => item.name === 'kk_ide_session')
      if (!cookie) throw namedError('MissingSessionCookie')
      emit({ event: 'dirty-ready', cookie: cookie.value })
      for (const choice of ['Cancel', "Don't Save"]) {
        stage('native-close-dialog')
        const dialog = page.locator('.monaco-dialog-box').filter({ hasText: 'Untitled-1' })
        await dialog.waitFor({ state: 'visible', timeout: WORKBENCH_TIMEOUT })
        emit({ event: 'close-prompt' })
        const next = await lines.next()
        if (next.done || JSON.parse(next.value).continue !== true) throw namedError('ProtocolError')
        await dialog.getByRole('button', { name: choice, exact: true }).click()
        emit({ event: 'dialog-answered' })
        if (choice === 'Cancel') {
          await expect(dialog).toBeHidden({ timeout: EDITOR_TIMEOUT })
          await expectLocalDirty()
          emit({ event: 'dirty-retained' })
        }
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
      await focusEditor(page, editor)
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
      assertExpiredReload(response)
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
    const duplex = await ideDataStream.awaitDuplex(TERMINAL_TIMEOUT)
    emit({ event: 'websocket-duplex', sent: duplex.sent, received: duplex.received, ideDataStream: true })
    emit({ event: 'terminal-success' })

    // 3. File editing interaction: open file, type in Monaco editor, save with Ctrl+S, assert fs
    stage('editor-open-file')
    const editor = await openEditableEditor(page, fileRow)

    stage('editor-type')
    await focusEditor(page, editor)
    await page.keyboard.press('End')
    await page.keyboard.press('Enter')
    const appendText = 'appended by playwright in monaco editor'
    await page.keyboard.type(appendText, { delay: 20 })
    await waitForEditorText(page, appendText)

    stage('editor-save')
    await focusEditor(page, editor)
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
    stage('editor-await-clean')
    await page.locator('.tab.dirty').first().waitFor({ state: 'detached', timeout: EDITOR_TIMEOUT })

    emit({ event: 'file-saved' })
    await acceptQuickOpen(page, config.workspaceDirectory)
    stage('close-saved-editors')
    await page.keyboard.press('Control+k')
    await page.keyboard.press('Control+w')
    await page.locator('.tab').first().waitFor({ state: 'detached', timeout: EDITOR_TIMEOUT })
    emit({ event: 'quick-open-found-file' })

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

export function assertExpiredReload(response) {
  if (response === null) throw namedError('MissingReloadResponse')
  const status = response.status()
  if (status !== 401) throw new HttpStatusError(status)
}

if (import.meta.main) main().then(
  () => {
    process.exitCode = 0
  },
  (error) => {
    process.stderr.write(`${error?.stack || error}\n`)
    emit({ event: 'failure', stage: currentStage, detail: safeDetail(error) })
    process.exitCode = 1
  },
)
