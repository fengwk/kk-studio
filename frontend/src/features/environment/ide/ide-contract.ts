import type { EnvironmentIdeViewDTO } from '@/shared/api/generated/contracts'
import type {
  EnvironmentIdeOpenedViewDTO,
  EnvironmentIdeOpenViewRequest,
  IdeSessionTimeDTO,
} from '@/features/environment/ide/environment-ide-service'
import { isCanonicalUuid } from '@/shared/lib/uuid'
import { hasExactKeys, isRecord } from '@/shared/lib/value'
import { validateIdeEntryUrl } from '@/features/environment/ide/ide-url'
import {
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
