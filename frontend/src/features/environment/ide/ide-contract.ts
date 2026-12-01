import type {
  EnvironmentIdeViewDTO,
  EnvironmentIdeViewSnapshotDTO,
} from '@/shared/api/generated/contracts'
import type {
  EnvironmentIdeOpenedViewDTO,
  EnvironmentIdeOpenViewRequest,
  IdeSessionTimeDTO,
} from '@/features/environment/ide/environment-ide-service'
import { isCanonicalUuid } from '@/shared/lib/uuid'
import { hasExactKeys, isRecord } from '@/shared/lib/value'
import { validateIdeEntryUrl } from '@/features/environment/ide/ide-url'
import {
  CANONICAL_NON_NEGATIVE_DECIMAL,
  CANONICAL_POSITIVE_DECIMAL,
  compareDecimal,
  isCanonicalPositiveSigned64,
} from '@/features/environment/ide/ide-decimal'
import { isIdeDirectory, type IdePendingClaim } from '@/features/environment/ide/ide-session-state'

/** 前端解析到的 IDE 契约错误；与网络结果未知严格区分，绝不触发自动重试。 */
export class IdeProtocolError extends Error {
  constructor(message: string) {
    super(message)
    this.name = 'IdeProtocolError'
  }
}

export function isIdeProtocolError(error: unknown): error is IdeProtocolError {
  return error instanceof IdeProtocolError
}

/**
 * 确定性 canonical JSON：对象键排序，数组保持顺序。仅用于同 revision 内容比较，
 * 不引入 hash 或摘要抽象；字符串内的分隔符不会造成指纹碰撞。
 */
export function canonicalJson(value: unknown): string {
  if (value === null || typeof value !== 'object') {
    return JSON.stringify(value) ?? 'undefined'
  }
  if (Array.isArray(value)) {
    return `[${value.map((item) => canonicalJson(item)).join(',')}]`
  }
  const record = value as Record<string, unknown>
  const entries = Object.keys(record)
    .filter((key) => record[key] !== undefined)
    .sort()
    .map((key) => `${JSON.stringify(key)}:${canonicalJson(record[key])}`)
  return `{${entries.join(',')}}`
}

/** 内部规范视图：无目录用缺省表达，不再保留 null。 */
export type IdeNormalizedView = Omit<EnvironmentIdeViewDTO, 'directory'> & {
  directory?: string
}

/** 把 wire 的 null/缺省目录统一成 undefined；其余字段原样保留。 */
export function normalizeIdeView(view: EnvironmentIdeViewDTO): IdeNormalizedView {
  const { directory, ...rest } = view
  return directory == null ? rest : { ...rest, directory }
}

/** 目录只在存在时参与校验：无目录 workspace 是合法状态。 */
function hasValidDirectory(directory: unknown): boolean {
  return directory == null || isIdeDirectory(directory)
}

/** 同一 view 在同一 daemonInstance 内的内容指纹；不存在用稳定字面量。 */
export function viewFingerprint(view: EnvironmentIdeViewDTO | null): string {
  return canonicalJson(view == null ? null : normalizeIdeView(view))
}

export interface IdeSnapshotView {
  daemonInstanceId: string
  revision: string
  view: IdeNormalizedView | null
}

function requireSnapshotView(
  environmentId: string,
  viewId: string,
  browserSessionId: string,
  snapshot: EnvironmentIdeViewSnapshotDTO,
): IdeSnapshotView {
  if (
    snapshot == null
    || typeof snapshot !== 'object'
    || !isCanonicalUuid(snapshot.daemonInstanceId)
    || typeof snapshot.revision !== 'string'
    || !CANONICAL_NON_NEGATIVE_DECIMAL.test(snapshot.revision)
    || snapshot.view === undefined
    || (snapshot.view !== null && typeof snapshot.view !== 'object')
  ) {
    throw new IdeProtocolError('Invalid IDE view snapshot')
  }
  if (snapshot.view == null) {
    return {
      daemonInstanceId: snapshot.daemonInstanceId,
      revision: snapshot.revision,
      view: null,
    }
  }
  const view = snapshot.view
  if (
    view.viewId !== viewId
    || view.environmentId !== environmentId
    || view.browserSessionId !== browserSessionId
    || view.daemonInstanceId !== snapshot.daemonInstanceId
    || !isCanonicalUuid(view.viewId)
    || !isCanonicalUuid(view.environmentId)
    || !isCanonicalUuid(view.browserSessionId)
    || !isCanonicalUuid(view.eventNodeId)
    || !isCanonicalUuid(view.connectionId)
    || !isCanonicalUuid(view.claimId)
    || typeof view.bindingEpoch !== 'string'
    || !CANONICAL_POSITIVE_DECIMAL.test(view.bindingEpoch)
    || compareDecimal(view.bindingEpoch, snapshot.revision) > 0
    || !hasValidDirectory(view.directory)
    || typeof view.workspacePath !== 'string'
    || view.workspacePath.length === 0
    || (view.state !== 'OPEN' && view.state !== 'CLOSING')
    // 纯读不生成票据；快照出现 entryUrl 即契约错误，不能拿来 bootstrap。
    || view.entryUrl != null
  ) {
    throw new IdeProtocolError('Invalid IDE view snapshot')
  }
  return {
    daemonInstanceId: snapshot.daemonInstanceId,
    revision: snapshot.revision,
    view: normalizeIdeView(view),
  }
}

export function validateViewSnapshot(
  environmentId: string,
  viewId: string,
  browserSessionId: string,
  snapshot: EnvironmentIdeViewSnapshotDTO,
): IdeSnapshotView {
  if (!isCanonicalUuid(environmentId) || !isCanonicalUuid(viewId) || !isCanonicalUuid(browserSessionId)) {
    throw new IdeProtocolError('Invalid IDE view identity')
  }
  return requireSnapshotView(environmentId, viewId, browserSessionId, snapshot)
}

export interface IdeBindingResult {
  viewId: string
  daemonInstanceId: string
  bindingEpoch: string
  claimId: string
  eventNodeId: string
  connectionId: string
  /** 无目录 workspace 缺省，调用方不得用 workspacePath 或宿主主目录补位。 */
  directory?: string
  workspacePath: string
  state: 'OPEN' | 'CLOSING'
  requiresResume: boolean
  entryUrl?: string
  entryExpiresAt?: number | null
}

export function validateOpenResponse(
  environmentId: string,
  viewId: string,
  request: EnvironmentIdeOpenViewRequest,
  response: EnvironmentIdeOpenedViewDTO,
): IdeBindingResult {
  if (
    response == null
    || typeof response !== 'object'
    || response.viewId !== viewId
    || response.environmentId !== environmentId
    || response.browserSessionId !== request.browserSessionId
    || !isCanonicalUuid(response.viewId)
    || !isCanonicalUuid(response.environmentId)
    || !isCanonicalUuid(response.browserSessionId)
    || !isCanonicalUuid(response.eventNodeId)
    || !isCanonicalUuid(response.connectionId)
    || !isCanonicalUuid(response.claimId)
    || !isCanonicalUuid(response.daemonInstanceId)
    || typeof response.bindingEpoch !== 'string'
    || !CANONICAL_POSITIVE_DECIMAL.test(response.bindingEpoch)
    || !hasValidDirectory(response.directory)
    || typeof response.workspacePath !== 'string'
    || response.workspacePath.length === 0
    || (response.state !== 'OPEN' && response.state !== 'CLOSING')
    || typeof response.requiresResume !== 'boolean'
    || (response.entryExpiresAt !== null
      && response.entryExpiresAt !== undefined
      && (typeof response.entryExpiresAt !== 'number'
        || !Number.isFinite(response.entryExpiresAt)
        || response.entryExpiresAt <= 0))
  ) {
    throw new IdeProtocolError('Invalid IDE binding response')
  }

  if (request.action === 'create' || request.action === 'resume') {
    if (
      response.requiresResume
      || response.state !== 'OPEN'
      || response.eventNodeId !== request.eventNodeId
      || response.connectionId !== request.connectionId
      || response.claimId !== request.claimId
    ) {
      throw new IdeProtocolError('Invalid IDE binding response')
    }
    if (
      request.action === 'resume'
      && (response.daemonInstanceId !== request.expectedDaemonInstanceId
        || compareDecimal(response.bindingEpoch, request.expectedBindingEpoch) < 0)
    ) {
      throw new IdeProtocolError('Invalid IDE binding response')
    }
  } else {
    if (
      request.expectedDaemonInstanceId != null
      && (response.daemonInstanceId !== request.expectedDaemonInstanceId
        || request.expectedBindingEpoch == null
        || compareDecimal(response.bindingEpoch, request.expectedBindingEpoch) < 0)
    ) {
      throw new IdeProtocolError('Invalid IDE binding response')
    }
    if (response.requiresResume) {
      if (response.entryUrl != null || response.entryExpiresAt != null) {
        throw new IdeProtocolError('Invalid IDE binding response')
      }
    } else if (
      response.state !== 'OPEN'
      || response.eventNodeId !== request.eventNodeId
      || response.connectionId !== request.connectionId
    ) {
      throw new IdeProtocolError('Invalid IDE binding response')
    }
  }

  const view = normalizeIdeView(response)
  const entryUrl = response.requiresResume
    ? undefined
    : validateIdeEntryUrl(response.entryUrl, environmentId, viewId)
  return {
    viewId: view.viewId,
    daemonInstanceId: view.daemonInstanceId,
    bindingEpoch: view.bindingEpoch,
    claimId: view.claimId,
    eventNodeId: view.eventNodeId,
    connectionId: view.connectionId,
    directory: view.directory,
    workspacePath: view.workspacePath,
    state: response.state,
    requiresResume: response.requiresResume,
    ...(entryUrl === undefined ? {} : { entryUrl }),
    entryExpiresAt: response.entryExpiresAt ?? null,
  }
}

export function validateIdeSessionTime(response: unknown): IdeSessionTimeDTO {
  if (
    !isRecord(response)
    || !hasExactKeys(response, ['serverTime', 'expiresAt'])
    || typeof response.serverTime !== 'number'
    || !Number.isFinite(response.serverTime)
    || response.serverTime <= 0
    || typeof response.expiresAt !== 'number'
    || !Number.isFinite(response.expiresAt)
    || response.expiresAt <= 0
  ) {
    throw new IdeProtocolError('Invalid IDE session time response')
  }
  return {
    serverTime: response.serverTime,
    expiresAt: response.expiresAt,
  }
}

export interface IdeCommandView {
  bindingEpoch: string
  daemonInstanceId: string
  /** 无目录 workspace 缺省。 */
  directory?: string
  workspacePath: string
  eventNodeId: string
  connectionId: string
}

/**
 * 命令回执必须完整携带当前绑定身份。workspacePath 缺失不是“退回 directory”的许可，
 * 而是契约错误；否则旧快照可能被误当成新绑定。
 */
export function validateCommandView(
  environmentId: string,
  browserSessionId: string,
  viewId: string,
  response: EnvironmentIdeViewDTO,
): IdeCommandView {
  if (
    response == null
    || typeof response !== 'object'
    || response.viewId !== viewId
    || response.environmentId !== environmentId
    || response.browserSessionId !== browserSessionId
    || !isCanonicalUuid(response.viewId)
    || !isCanonicalUuid(response.environmentId)
    || !isCanonicalUuid(response.browserSessionId)
    || !isCanonicalUuid(response.eventNodeId)
    || !isCanonicalUuid(response.connectionId)
    || !isCanonicalUuid(response.claimId)
    || !isCanonicalUuid(response.daemonInstanceId)
    || typeof response.bindingEpoch !== 'string'
    || !CANONICAL_POSITIVE_DECIMAL.test(response.bindingEpoch)
    || !hasValidDirectory(response.directory)
    || typeof response.workspacePath !== 'string'
    || response.workspacePath.length === 0
    || response.state !== 'OPEN'
  ) {
    throw new IdeProtocolError('Invalid IDE command response')
  }
  const view = normalizeIdeView(response)
  return {
    bindingEpoch: view.bindingEpoch,
    daemonInstanceId: view.daemonInstanceId,
    directory: view.directory,
    workspacePath: view.workspacePath,
    eventNodeId: view.eventNodeId,
    connectionId: view.connectionId,
  }
}

/** 冻结 pending（必须已写入权威 intentRevision）构成唯一 PUT 请求。 */
export function buildOpenRequest(
  pending: IdePendingClaim,
  browserSessionId: string,
): EnvironmentIdeOpenViewRequest {
  if (!isCanonicalPositiveSigned64(pending.intentRevision)) {
    throw new IdeProtocolError('Cannot build IDE PUT request without persisted intentRevision')
  }
  const base = {
    browserSessionId,
    eventNodeId: pending.eventNodeId,
    connectionId: pending.connectionId,
    claimId: pending.claimId,
    intentRevision: pending.intentRevision,
  }
  switch (pending.action) {
    case 'create':
      return {
        action: 'create',
        ...base,
        ...(pending.directory == null ? {} : { directory: pending.directory }),
      }
    case 'resume':
      return {
        action: 'resume',
        ...base,
        expectedDaemonInstanceId: pending.expectedDaemonInstanceId,
        expectedBindingEpoch: pending.expectedBindingEpoch,
      }
    case 'recover':
      return {
        action: 'recover',
        ...base,
        originalClaimId: pending.originalClaimId,
        originalEventNodeId: pending.originalEventNodeId,
        originalConnectionId: pending.originalConnectionId,
        ...(pending.expectedDaemonInstanceId != null && pending.expectedBindingEpoch != null
          ? {
              expectedDaemonInstanceId: pending.expectedDaemonInstanceId,
              expectedBindingEpoch: pending.expectedBindingEpoch,
            }
          : {}),
      }
  }
}
