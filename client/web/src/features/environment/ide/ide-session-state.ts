import { createUuid, isCanonicalUuid } from '@/shared/lib/uuid'
import { hasExactKeys, isRecord, isValidIdeDirectory, utf8ByteLength } from '@/shared/lib/value'
import { serializeTabSnapshot, writeTabSnapshot, TAB_SESSION_PREFIX, TAB_STATE_MAX_BYTES, type TabStorageArea } from '@/shared/lib/tab-storage'
import { scopedStorageKey } from '@/shared/deployment-scope'
import { isCanonicalPositiveSigned64, CANONICAL_POSITIVE_DECIMAL } from '@/shared/lib/decimal'

export { isValidIdeDirectory as isIdeDirectory }

export type IdePendingClaim =
  | {
      action: 'create'
      viewId: string
      claimId: string
      eventNodeId: string
      connectionId: string
      intentRevision?: string
      directory?: string | null
    }
  | {
      action: 'resume'
      viewId: string
      claimId: string
      eventNodeId: string
      connectionId: string
      intentRevision?: string
      expectedDaemonInstanceId: string
      expectedBindingEpoch: string
    }
  | ({
      action: 'recover'
      viewId: string
      claimId: string
      eventNodeId: string
      connectionId: string
      intentRevision?: string
      originalClaimId: string
      originalEventNodeId: string
      originalConnectionId: string
    } & (
      | { expectedDaemonInstanceId?: never; expectedBindingEpoch?: never }
      | { expectedDaemonInstanceId: string; expectedBindingEpoch?: string }
    ))

export interface IdeRecovery {
  environmentId: string
  viewId: string
  chatSpaceId: string
  daemonInstanceId?: string
  bindingEpoch?: string
  directory?: string
  pending?: IdePendingClaim
}
export interface IdeSessionStorage {
  sessionStorage?: TabStorageArea | null
}
export interface IdeSessionLoadResult {
  browserSessionId: string
  recoveryByView: Record<string, IdeRecovery>
  recoveryError: boolean
  sessionSaved: boolean
  restored?: boolean
}
const IDE_SESSION_STORAGE_KEY = `${TAB_SESSION_PREFIX}vscode`

export function ideSessionStorageKey(userId: string): string {
  return scopedStorageKey(`${IDE_SESSION_STORAGE_KEY}:${userId}`)
}
function parseNullableIntentRevision(value: unknown): string | undefined | null {
  if (value === null) return undefined
  return isCanonicalPositiveSigned64(value) ? value : null
}

function parsePending(value: unknown, viewId: string): IdePendingClaim | null {
  if (!isRecord(value) || typeof value.action !== 'string' || value.viewId !== viewId
    || !isCanonicalUuid(value.claimId) || !isCanonicalUuid(value.eventNodeId)
    || !isCanonicalUuid(value.connectionId)) {
    return null
  }
  const intentRevision = parseNullableIntentRevision(value.intentRevision)
  if (intentRevision === null) return null

  switch (value.action) {
    case 'create': {
      if (!hasExactKeys(value, ['action', 'viewId', 'claimId', 'eventNodeId', 'connectionId', 'intentRevision', 'directory'])
        || (value.directory !== null && !isValidIdeDirectory(value.directory))) {
        return null
      }
      return {
        action: 'create',
        viewId,
        claimId: value.claimId,
        eventNodeId: value.eventNodeId,
        connectionId: value.connectionId,
        ...(intentRevision === undefined ? {} : { intentRevision }),
        ...(value.directory === null ? {} : { directory: value.directory }),
      }
    }
    case 'resume': {
      if (!hasExactKeys(value, [
        'action', 'viewId', 'claimId', 'eventNodeId', 'connectionId', 'intentRevision',
        'expectedDaemonInstanceId', 'expectedBindingEpoch',
      ])
      || !isCanonicalUuid(value.expectedDaemonInstanceId)
      || typeof value.expectedBindingEpoch !== 'string'
      || !CANONICAL_POSITIVE_DECIMAL.test(value.expectedBindingEpoch)) {
        return null
      }
      return {
        action: 'resume',
        viewId,
        claimId: value.claimId,
        eventNodeId: value.eventNodeId,
        connectionId: value.connectionId,
        ...(intentRevision === undefined ? {} : { intentRevision }),
        expectedDaemonInstanceId: value.expectedDaemonInstanceId,
        expectedBindingEpoch: value.expectedBindingEpoch,
      }
    }
    case 'recover': {
      if (!hasExactKeys(value, [
        'action', 'viewId', 'claimId', 'eventNodeId', 'connectionId', 'intentRevision',
        'originalClaimId', 'originalEventNodeId', 'originalConnectionId',
        'expectedDaemonInstanceId', 'expectedBindingEpoch',
      ])
      || !isCanonicalUuid(value.originalClaimId)
      || !isCanonicalUuid(value.originalEventNodeId)
      || !isCanonicalUuid(value.originalConnectionId)) {
        return null
      }
      const { expectedDaemonInstanceId, expectedBindingEpoch } = value
      if (expectedBindingEpoch !== null && (
        expectedDaemonInstanceId === null
        || typeof expectedBindingEpoch !== 'string'
        || !CANONICAL_POSITIVE_DECIMAL.test(expectedBindingEpoch)
      )) return null
      if (expectedDaemonInstanceId !== null && !isCanonicalUuid(expectedDaemonInstanceId)) return null
      const recover = {
        action: 'recover' as const,
        viewId,
        claimId: value.claimId,
        eventNodeId: value.eventNodeId,
        connectionId: value.connectionId,
        ...(intentRevision === undefined ? {} : { intentRevision }),
        originalClaimId: value.originalClaimId,
        originalEventNodeId: value.originalEventNodeId,
        originalConnectionId: value.originalConnectionId,
      }
      return expectedDaemonInstanceId === null ? recover : {
        ...recover,
        expectedDaemonInstanceId,
        ...(expectedBindingEpoch === null ? {} : { expectedBindingEpoch }),
      }
    }
    default:
      return null
  }
}

function parseRecovery(value: unknown): IdeRecovery | null {
  if (!isRecord(value) || !hasExactKeys(value, ['environmentId', 'viewId', 'chatSpaceId', 'daemonInstanceId', 'bindingEpoch', 'directory', 'pending'])
    || !isCanonicalPositiveSigned64(value.environmentId) || !isCanonicalUuid(value.viewId) || !isCanonicalPositiveSigned64(value.chatSpaceId)
    || (value.daemonInstanceId !== null && !isCanonicalUuid(value.daemonInstanceId))
    || (value.bindingEpoch !== null && (typeof value.bindingEpoch !== 'string' || !CANONICAL_POSITIVE_DECIMAL.test(value.bindingEpoch)))
    || (value.directory !== null && !isValidIdeDirectory(value.directory))) return null
  if (value.daemonInstanceId === null && value.bindingEpoch !== null) return null
  const pending = value.pending === null ? null : parsePending(value.pending, value.viewId)
  if (value.pending !== null && pending == null) return null
  if (value.daemonInstanceId === null && pending == null) return null
  return {
    environmentId: value.environmentId,
    viewId: value.viewId,
    chatSpaceId: value.chatSpaceId,
    ...(value.daemonInstanceId === null ? {} : { daemonInstanceId: value.daemonInstanceId }),
    ...(value.bindingEpoch === null ? {} : { bindingEpoch: value.bindingEpoch }),
    ...(value.directory === null ? {} : { directory: value.directory }),
    ...(pending == null ? {} : { pending }),
  }
}
function parseRecoveryMap(value: unknown): Record<string, IdeRecovery> | null {
  if (!isRecord(value)) return null
  const result: Record<string, IdeRecovery> = {}
  for (const [id, raw] of Object.entries(value)) { const recovery = parseRecovery(raw); if (!isCanonicalUuid(id) || recovery == null || recovery.viewId !== id) return null; result[id] = recovery }
  return result
}
interface Snapshot { browserSessionId: string; recoveryByView: Record<string, IdeRecovery> }
function parseSession(value: unknown): Snapshot | null {
  if (!isRecord(value) || !hasExactKeys(value, ['browserSessionId', 'recoveryByView']) || !isCanonicalUuid(value.browserSessionId)) return null
  const recoveryByView = parseRecoveryMap(value.recoveryByView)
  return recoveryByView == null ? null : { browserSessionId: value.browserSessionId, recoveryByView }
}
function encodePending(pending: IdePendingClaim): Record<string, unknown> {
  switch (pending.action) {
    case 'create':
      return {
        action: 'create',
        viewId: pending.viewId,
        claimId: pending.claimId,
        eventNodeId: pending.eventNodeId,
        connectionId: pending.connectionId,
        intentRevision: pending.intentRevision ?? null,
        directory: pending.directory ?? null,
      }
    case 'resume':
      return {
        action: 'resume',
        viewId: pending.viewId,
        claimId: pending.claimId,
        eventNodeId: pending.eventNodeId,
        connectionId: pending.connectionId,
        intentRevision: pending.intentRevision ?? null,
        expectedDaemonInstanceId: pending.expectedDaemonInstanceId,
        expectedBindingEpoch: pending.expectedBindingEpoch,
      }
    case 'recover':
      return {
        action: 'recover',
        viewId: pending.viewId,
        claimId: pending.claimId,
        eventNodeId: pending.eventNodeId,
        connectionId: pending.connectionId,
        intentRevision: pending.intentRevision ?? null,
        originalClaimId: pending.originalClaimId,
        originalEventNodeId: pending.originalEventNodeId,
        originalConnectionId: pending.originalConnectionId,
        expectedDaemonInstanceId: pending.expectedDaemonInstanceId ?? null,
        expectedBindingEpoch: pending.expectedBindingEpoch ?? null,
      }
  }
}

function encodeRecovery(r: IdeRecovery): Record<string, unknown> {
  return {
    environmentId: r.environmentId,
    viewId: r.viewId,
    chatSpaceId: r.chatSpaceId,
    daemonInstanceId: r.daemonInstanceId ?? null,
    bindingEpoch: r.bindingEpoch ?? null,
    directory: r.directory ?? null,
    pending: r.pending == null ? null : encodePending(r.pending),
  }
}
function serialize(browserSessionId: string, recoveryByView: Record<string, IdeRecovery>): string | null {
  return serializeTabSnapshot({ browserSessionId, recoveryByView: Object.fromEntries(Object.entries(recoveryByView).map(([id, r]) => [id, encodeRecovery(r)])) }, parseSession)
}
function sessionStorageArea(storage?: IdeSessionStorage): TabStorageArea | null {
  try {
    return storage?.sessionStorage === undefined ? globalThis.sessionStorage ?? null : storage.sessionStorage
  } catch {
    return null
  }
}

export function loadIdeSession(userId: string, storage?: IdeSessionStorage): IdeSessionLoadResult {
  const empty = { browserSessionId: createUuid(), recoveryByView: {}, recoveryError: false, sessionSaved: false }
  if (!userId.trim()) return empty
  let raw: string | null
  try {
    raw = sessionStorageArea(storage)?.getItem(ideSessionStorageKey(userId)) ?? null
  } catch {
    return { ...empty, recoveryError: true }
  }
  if (raw == null) return empty
  // Do not erase unreadable recovery data or start claims under a replacement identity.
  try {
    const snapshot = utf8ByteLength(raw) <= TAB_STATE_MAX_BYTES ? parseSession(JSON.parse(raw)) : null
    if (snapshot != null) return { ...snapshot, recoveryError: false, sessionSaved: false, restored: true }
  } catch {
    // Leave the stored snapshot intact.
  }
  return { ...empty, recoveryError: true }
}

export function initializeIdeSession(userId: string, storage?: IdeSessionStorage): IdeSessionLoadResult {
  const loaded = loadIdeSession(userId, storage)
  if (loaded.recoveryError) return loaded
  return {
    ...loaded,
    restored: loaded.restored === true,
    sessionSaved: saveIdeSession(userId, loaded.browserSessionId, loaded.recoveryByView, storage),
  }
}

export function saveIdeSession(
  userId: string,
  browserSessionId: string,
  recoveryByView: Record<string, IdeRecovery>,
  storage?: IdeSessionStorage,
): boolean {
  if (!userId.trim()) return false
  return writeTabSnapshot(sessionStorageArea(storage), ideSessionStorageKey(userId), serialize(browserSessionId, recoveryByView))
}

/** Replace only one ChatSpace partition while preserving every other recovery entry. */
export function saveIdeSpaceRecovery(
  userId: string,
  browserSessionId: string,
  chatSpaceId: string,
  recoveryByView: Record<string, IdeRecovery>,
  storage?: IdeSessionStorage,
): boolean {
  if (!userId.trim() || !isCanonicalUuid(browserSessionId) || !isCanonicalPositiveSigned64(chatSpaceId)) return false
  const area = sessionStorageArea(storage)
  if (area == null) return false
  const key = ideSessionStorageKey(userId)
  let raw: string | null
  try {
    raw = area.getItem(key)
  } catch {
    return false
  }
  let current: Snapshot
  if (raw == null) {
    current = { browserSessionId, recoveryByView: {} }
  } else {
    try {
      const parsed = utf8ByteLength(raw) <= TAB_STATE_MAX_BYTES ? parseSession(JSON.parse(raw)) : null
      if (parsed == null || parsed.browserSessionId !== browserSessionId) return false
      current = parsed
    } catch {
      return false
    }
  }
  if (Object.entries(recoveryByView).some(([viewId, recovery]) =>
    !isCanonicalUuid(viewId)
    || !isRecord(recovery)
    || recovery.chatSpaceId !== chatSpaceId
    || (current.recoveryByView[viewId] != null && current.recoveryByView[viewId].chatSpaceId !== chatSpaceId)
  )) return false
  const next: Record<string, IdeRecovery> = {}
  for (const [viewId, recovery] of Object.entries(current.recoveryByView)) {
    if (recovery.chatSpaceId !== chatSpaceId) next[viewId] = recovery
  }
  Object.assign(next, recoveryByView)
  return writeTabSnapshot(area, key, serialize(browserSessionId, next))
}
