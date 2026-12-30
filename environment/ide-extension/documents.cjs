'use strict'

/**
 * Document-state predicates for one code-server window.
 *
 * Ordinary text comes from the VS Code document API. Shared drafts are only referenced through
 * the workbench's confirmed tab metadata.
 */

const nodePath = require('node:path')

const PATH_CONTROL_CHARACTERS = /[\u0000-\u001f\u007f]/
const MAX_SNAPSHOT_PATH_CHARS = 4096 // UTF-16 code units, matching the daemon.
const isRecoveryPath = (path) => typeof path === 'string' && path.length <= MAX_SNAPSHOT_PATH_CHARS &&
  nodePath.isAbsolute(path) && !PATH_CONTROL_CHARACTERS.test(path)

// Compare spellings only to detect overlaps, never to supply missing draft evidence or rewrite
// the canonical path from the workbench. Do not resolve filesystem aliases here.
const pathKey = (path) => {
  if (!isRecoveryPath(path)) {
    return undefined
  }
  const resolved = nodePath.resolve(path)
  return process.platform === 'win32' ? resolved.toLowerCase() : resolved
}

const snapshotState = (vscode) => {
  const groups = vscode.window?.tabGroups?.all
  const textDocuments = vscode.workspace.textDocuments
  let unobservable = !Array.isArray(groups) || !Array.isArray(textDocuments)
  const drafts = new Map()
  const sharedUris = new Map()
  const sharedPaths = new Set()
  const unconfirmed = []
  const is = (input, type) => typeof type === 'function' && input instanceof type
  for (const group of Array.isArray(groups) ? groups : []) {
    if (!Array.isArray(group?.tabs)) {
      unobservable = true
      continue
    }
    for (const tab of group.tabs) {
      const input = tab?.input
      const isText = is(input, vscode.TabInputText)
      const isDiff = is(input, vscode.TabInputTextDiff)
      if (!isText && !isDiff) {
        unobservable ||= !is(input, vscode.TabInputTerminal) || tab.isDirty === true
        continue
      }
      const uri = isText ? input.uri : input.modified
      const draft = tab.kkStudioDraft
      if (draft === undefined) {
        if (tab.isDirty === true) {
          unconfirmed.push(uri)
        }
        continue
      }

      const uriId = uri?.toString()
      const { path, revision } = draft ?? {}
      // Even an unusable reference must not fall back to reading a shared mirror as native text.
      if (uriId) {
        unobservable ||= sharedUris.has(uriId) && sharedUris.get(uriId) !== path
        sharedUris.set(uriId, path)
      }
      for (const spelling of [path, uri?.fsPath]) {
        const key = pathKey(spelling)
        if (key !== undefined) {
          sharedPaths.add(key)
        }
      }
      if (tab.isDirty !== true || !uriId || uri.scheme === 'untitled' ||
          !isRecoveryPath(path) || nodePath.resolve(path) !== path ||
          typeof revision !== 'string' || !/^[1-9][0-9]*$/.test(revision)) {
        unobservable = true
        continue
      }
      if (!drafts.has(path)) {
        drafts.set(path, { path, revision })
      } else if (drafts.get(path)?.revision !== revision) {
        drafts.set(path, null)
        unobservable = true
      }
    }
  }

  const native = []
  const nativeUris = new Set()
  for (const document of Array.isArray(textDocuments) ? textDocuments : []) {
    if (!document?.isDirty) {
      continue
    }
    const uriId = document.uri?.toString()
    if (sharedUris.has(uriId)) {
      unobservable ||= document.isClosed === true
    } else if (sharedPaths.has(pathKey(document.uri?.fsPath))) {
      // A different URI at a shared path is ambiguous, not a second recoverable entry.
      unobservable = true
    } else {
      native.push(document)
      nativeUris.add(uriId)
    }
  }
  // A shared reference only accounts for the tab that supplied it. Another dirty tab at the
  // same path remains unproven even if a lagging extension-host mirror still shows it as dirty.
  unobservable ||= unconfirmed.some((uri) => !uri || !nativeUris.has(uri.toString()) ||
    sharedPaths.has(pathKey(uri.fsPath)))
  return { drafts: drafts.values(), native, omitted: unobservable ? 1 : 0 }
}

// A native recovery entry needs a live ordinary file buffer.

const isCapturableFileDocument = (document) => {
  // A document the workbench already closed is only a lagging mirror; its text is not live work the
  // recovery record should preserve, but it still keeps the snapshot unproven.
  if (document.isClosed === true) {
    return false
  }
  const uri = document.uri
  return Boolean(
    uri &&
      uri.scheme === 'file' &&
      isRecoveryPath(uri.fsPath),
  )
}

/**
 * True when a dirty document is not represented by any of the tabs the workbench just closed.
 *
 * The extension host mirrors workbench dirty state asynchronously, so a tab the workbench already
 * closed (and whose save/discard decision it already committed) can still be reported as dirty
 * for a few milliseconds. Only documents that never had a closed tab can still hold unsaved work
 * this close did not address.
 */
const hasHiddenDirtyDocuments = (vscode, closedTabs) => {
  const closedUris = new Set()
  for (const tab of closedTabs) {
    const input = tab && tab.input
    if (input === undefined || input === null) {
      continue
    }
    if (input instanceof vscode.TabInputText) {
      closedUris.add(input.uri.toString())
    } else if (input instanceof vscode.TabInputTextDiff) {
      closedUris.add(input.original.toString())
      closedUris.add(input.modified.toString())
    }
  }
  return (vscode.workspace.textDocuments || []).some((document) => {
    if (document.isDirty !== true) {
      return false
    }
    const uri = document.uri
    return !(uri !== undefined && uri !== null && closedUris.has(uri.toString()))
  })
}

module.exports = {
  snapshotState,
  isCapturableFileDocument,
  hasHiddenDirtyDocuments,
}
