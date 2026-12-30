'use strict'

/**
 * Command handlers for one bridge host.
 *
 * The host owns the control channel; this module owns what each daemon
 * command does to the window. Every handler replies exactly once unless the host has already been
 * disposed or retired, in which case the reply is abandoned because no channel remains.
 */

const nodePath = require('node:path')
const documents = require('./documents.cjs')

const MAX_SNAPSHOT_BYTES = 4 * 1024 * 1024
const MAX_SNAPSHOT_DOCUMENTS = 256
/** The daemon only ever registers a bounded absolute root; nothing else may become one here. */
const MAX_DIRECTORY_CHARS = 4096
const DIRECTORY_CONTROL_CHARACTERS = /[\u0000-\u001f\u007f]/
/**
 * The daemon accepts a directory change only from an extension host that already holds the new root.
 * A workspace-file window applies a folder list in place, so it restarts into the new root to give
 * the daemon that host; a window the workbench replaces needs no help.
 */
const DIRECTORY_RELOAD_COMMAND = 'workbench.action.reloadWindow'

function createHostActions(host) {
  const { vscode, reply, retire, isInactive, folderPaths } = host
  let directoryChange = null

  const refreshExplorer = async (message) => {
    await vscode.commands.executeCommand('kk-studio.refreshExplorer')
    await reply(message.id, { ok: true })
  }

  const snapshot = async (message) => {
    const maxBytes =
      typeof message.maxBytes === 'number' && Number.isSafeInteger(message.maxBytes) && message.maxBytes > 0
        ? Math.min(message.maxBytes, MAX_SNAPSHOT_BYTES)
        : MAX_SNAPSHOT_BYTES
    const collected = []
    // Bound the encoded documents sent to the bridge; the daemon checks the full on-disk quota.
    let encodedBytes = 0
    const { drafts, native, omitted: unobservable } = documents.snapshotState(vscode)
    let omitted = unobservable
    const add = (entry) => {
      if (collected.length >= MAX_SNAPSHOT_DOCUMENTS) {
        omitted += 1
        return
      }
      // Count UTF-8 bytes of both entry types, including their paths and JSON escaping.
      const encoded = Buffer.byteLength(JSON.stringify(entry), 'utf8')
      if (encodedBytes + encoded > maxBytes) {
        omitted += 1
        return
      }
      collected.push(entry)
      encodedBytes += encoded
    }
    for (const draft of drafts) {
      if (draft !== null) {
        add(draft)
      }
    }
    for (const document of native) {
      if (!documents.isCapturableFileDocument(document) || collected.length >= MAX_SNAPSHOT_DOCUMENTS) {
        omitted += 1
        continue
      }
      let text
      try {
        text = document.getText()
      } catch {
        omitted += 1
        continue
      }
      if (typeof text !== 'string') {
        omitted += 1
        continue
      }
      add({ path: document.uri.fsPath, text })
    }
    // Only an explicit, complete empty snapshot can prove there are no drafts.
    await reply(message.id, { ok: true, documents: collected, omitted, complete: omitted === 0 })
  }

  const samePath = (left, right) => {
    const normalize = (path) => {
      const resolved = nodePath.resolve(path)
      return process.platform === 'win32' ? resolved.toLowerCase() : resolved
    }
    return normalize(left) === normalize(right)
  }

  // A managed window carries exactly one root, and a change either replaces every live folder at
  // once or gives a zero-root window its first one.
  const singleFolderMatches = (directories, expected) =>
    directories.length === 1 && samePath(directories[0], expected)

  // The daemon only ever registers an absolute, bounded path; refusing anything else keeps a
  // relative or malformed value from resolving against the code-server working directory.
  const isManagedDirectory = (value) =>
    typeof value === 'string' &&
    value.length > 0 &&
    value.length <= MAX_DIRECTORY_CHARS &&
    nodePath.isAbsolute(value) &&
    !DIRECTORY_CONTROL_CHARACTERS.test(value)

  const finishDirectoryChange = () => {
    if (isInactive() || !directoryChange?.accepted || !directoryChange.observed) {
      return
    }
    directoryChange = null
    // This host observed an in-place update, but only a fresh host may confirm it to the daemon.
    retire()
    void reloadForDirectoryChange()
  }

  // The getter can expose an optimistic list after updateWorkspaceFolders. Only a workbench
  // notification makes its value evidence. Consume non-matching events without ending the wait.
  const onWorkspaceFoldersChanged = () => {
    if (!directoryChange) {
      return false
    }
    directoryChange.observed = singleFolderMatches(folderPaths(), directoryChange.requested)
    finishDirectoryChange()
    return true
  }

  const reloadForDirectoryChange = async () => {
    const reload = 'Reload'
    for (;;) {
      try {
        await vscode.commands.executeCommand(DIRECTORY_RELOAD_COMMAND)
        return
      } catch {
        const choice = await vscode.window.showErrorMessage(
          'KK Studio could not reload the window after changing directories.',
          reload,
        )
        if (choice !== reload) {
          return
        }
      }
    }
  }

  // Native tab closing decides save, discard or cancel for every editor the root change abandons.
  // 'cancelled' means the user kept the window as it was; 'unsafe' means a hidden draft or a tab the
  // prompts never covered survived, which no later step may treat as settled.
  const settleEditors = async () => {
    const tabs = vscode.window.tabGroups.all.flatMap((group) => group.tabs)
    const closed = await vscode.window.tabGroups.close(tabs)
    if (isInactive()) {
      return 'abandoned'
    }
    if (!closed) {
      return 'cancelled'
    }
    if (
      documents.hasHiddenDirtyDocuments(vscode, tabs) ||
      vscode.window.tabGroups.all.some((group) => group.tabs.length > 0)
    ) {
      return 'unsafe'
    }
    return 'settled'
  }

  const changeDirectory = async (message) => {
    const requested = message.directory
    if (!isManagedDirectory(requested)) {
      await reply(message.id, { ok: false, message: 'directory change was rejected' })
      return
    }
    if (singleFolderMatches(folderPaths(), requested)) {
      // Repeats the spelling the daemon registered: the workbench may respell a root (VS Code
      // lowercases a Windows drive letter) while the daemon compares the directory it wrote.
      await reply(message.id, { ok: true, directory: requested })
      return
    }
    const settled = await settleEditors()
    if (settled === 'abandoned') {
      return
    }
    if (settled === 'cancelled') {
      await reply(message.id, { ok: false, code: 'CANCELLED', message: 'directory change was cancelled' })
      return
    }
    if (settled === 'unsafe') {
      await reply(message.id, {
        ok: false,
        code: 'DIRTY',
        message: 'save or discard unsaved changes before switching directory',
      })
      return
    }
    const folders = vscode.workspace.workspaceFolders || []
    // Arm before the API call: a folder notification can arrive in the call itself. Until the
    // update is accepted and the exact target is live, keep the old control stream untouched.
    directoryChange = { requested, accepted: false, observed: false }
    try {
      directoryChange.accepted = vscode.workspace.updateWorkspaceFolders(0, folders.length, { uri: vscode.Uri.file(requested) }) === true
    } finally {
      if (!directoryChange.accepted) {
        directoryChange = null
      }
    }
    if (!directoryChange) {
      await reply(message.id, { ok: false, message: 'directory change was rejected' })
      return
    }
    finishDirectoryChange()
  }

  const collapseMobile = async (message) => {
    await vscode.commands.executeCommand('workbench.action.closeSidebar')
    await vscode.commands.executeCommand('workbench.action.closePanel')
    await reply(message.id, { ok: true })
  }

  const closeView = async (message) => {
    // Only normal close reaches the workbench. The daemon owns forced cleanup.
    const settled = await settleEditors()
    if (settled === 'abandoned') {
      return
    }
    // A hidden dirty document or a newly opened tab must not be destroyed with the view.
    if (settled !== 'settled') {
      await reply(message.id, {
        ok: false,
        code: 'CANCELLED',
        message: 'closing the view was cancelled or editors remain open',
      })
      return
    }
    await reply(message.id, { ok: true })
  }

  const handlers = {
    refreshExplorer,
    changeDirectory,
    closeView,
    collapseMobile,
    snapshot,
  }

  const execute = async (message) => {
    const handler = handlers[message.op]
    if (!handler) {
      await reply(message.id, { ok: false, message: 'unsupported command' })
      return
    }
    await handler(message)
  }

  return { execute, onWorkspaceFoldersChanged }
}

module.exports = { createHostActions }
