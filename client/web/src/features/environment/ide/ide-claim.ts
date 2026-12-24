import { ApiError } from '@/shared/api/client'
import { createUuid } from '@/shared/lib/uuid'
import type { ApplicationEventConnectionIdentity } from '@/platform/app-events/protocol'
import type { IdePendingClaim } from '@/features/environment/ide/ide-session-state'
import {
  failureStatus,
  ideFailureReason,
  isUnknownIdeFailure,
  safeIdeError,
} from '@/features/environment/ide/ide-failure'
import { isIdeProtocolError } from '@/features/environment/ide/ide-contract'
import type { IdeViewState, IdeViewStatus } from '@/features/environment/ide/ide-view-state'

/** 连接身份的最小引用：只比较 eventNodeId 与 connectionId。 */
export type IdeConnectionRef = Pick<ApplicationEventConnectionIdentity, 'eventNodeId' | 'connectionId'>

/** 对账触发原因。 */
export type IdeReconcileReason =
  | 'focus'
  | 'connection'
  | 'restore'
  | 'queued'
  | 'read-stale'
  | 'outcome-unknown'
  | 'directory'
  | 'retry'

/** 认领失败后是否允许重新绑定。 */
export interface IdeReconcileOptions {
  allowRebind: boolean
}

/** 打开失败的阶段：WS 登记（ack）或 HTTP PUT（open）。 */
export type IdeClaimStage = 'ack' | 'open'

export type IdeClaimFailure =
  | { kind: 'protocol-error'; message: string; keepPending: boolean }
  | { kind: 'waiting-release' }
  | { kind: 'waiting-daemon' }
  | { kind: 'view-gone' }
  | { kind: 'owned-by-other-session' }
  | { kind: 'replay-once' }
  | { kind: 'recover' }
  | {
      kind: 'failed'
      status: IdeViewStatus
      errorMessage?: string
      intent: 'clear' | 'keep' | 'recover'
    }

/** 待确认意图的 create 构造；无目录时不写 directory 字段。 */
export function createPendingClaim(
  viewId: string,
  claimId: string,
  identity: IdeConnectionRef,
  directory?: string | null,
): Extract<IdePendingClaim, { action: 'create' }> {
  return {
    action: 'create',
    viewId,
    claimId,
    eventNodeId: identity.eventNodeId,
    connectionId: identity.connectionId,
    ...(directory == null ? {} : { directory }),
  }
}

/** 待确认意图的 resume 构造。 */
export function resumePendingClaim(
  viewId: string,
  claimId: string,
  identity: IdeConnectionRef,
  expectedDaemonInstanceId: string,
  expectedBindingEpoch: string,
): Extract<IdePendingClaim, { action: 'resume' }> {
  return {
    action: 'resume',
    viewId,
    claimId,
    eventNodeId: identity.eventNodeId,
    connectionId: identity.connectionId,
    expectedDaemonInstanceId,
    expectedBindingEpoch,
  }
}

/** 重试 recover 意图：换新 claimId 并丢弃 intentRevision，仍保留原 claim 与原连接围栏。 */
export function renewRecoverPending(
  pending: Extract<IdePendingClaim, { action: 'recover' }>,
  claimId: string,
): Extract<IdePendingClaim, { action: 'recover' }> {
  const refreshed: Extract<IdePendingClaim, { action: 'recover' }> = {
    ...pending,
    claimId,
  }
  delete refreshed.intentRevision
  return refreshed
}

/**
 * 跨连接迁徙待确认意图：
 * - 无 `intentRevision` 的 `create` / `resume` 确定从未发出 PUT，保留原 `action`、`viewId`、`claimId`
 *   及目标参数，仅更新为新连接的 `eventNodeId` / `connectionId` 重新登记 ACK；
 * - 已持久化 `intentRevision` 的 `create` / `resume`（可能已发出 PUT）以及任意 `recover`
 *   一律转为新连接下的只读 `recover`，绝不自动重放或降级。
 */
export function convertPendingForConnection(
  pending: IdePendingClaim,
  view: IdeViewState,
  identity: IdeConnectionRef,
): IdePendingClaim {
  if (pending.eventNodeId === identity.eventNodeId && pending.connectionId === identity.connectionId) {
    return pending
  }
  if ((pending.action === 'create' || pending.action === 'resume') && pending.intentRevision == null) {
    return {
      ...pending,
      eventNodeId: identity.eventNodeId,
      connectionId: identity.connectionId,
    }
  }
  return toRecoverPending(pending, view, identity)
}

export function toRecoverPending(
  pending: IdePendingClaim,
  view: IdeViewState,
  identity: IdeConnectionRef,
): Extract<IdePendingClaim, { action: 'recover' }> {
  const expectedDaemonInstanceId = pending.action === 'resume'
    ? pending.expectedDaemonInstanceId
    : pending.action === 'recover'
      ? pending.expectedDaemonInstanceId
      : view.daemonInstanceId
  // resume 的输入 epoch 是旧绑定，不能作为原 claim 的结果围栏。
  const expectedBindingEpoch = pending.action === 'resume'
    ? undefined
    : pending.action === 'recover'
      ? pending.expectedBindingEpoch
      : view.bindingEpoch
  const recover = {
    action: 'recover' as const,
    viewId: pending.viewId,
    claimId: createUuid(),
    eventNodeId: identity.eventNodeId,
    connectionId: identity.connectionId,
    originalClaimId: pending.action === 'recover' ? pending.originalClaimId : pending.claimId,
    originalEventNodeId: pending.action === 'recover' ? pending.originalEventNodeId : pending.eventNodeId,
    originalConnectionId: pending.action === 'recover' ? pending.originalConnectionId : pending.connectionId,
  }
  return expectedDaemonInstanceId == null ? recover : {
    ...recover,
    expectedDaemonInstanceId,
    ...(expectedBindingEpoch == null ? {} : { expectedBindingEpoch }),
  }
}

/**
 * 把一次认领失败归类成编排动作。
 *
 * <p>判断顺序即优先级：协议错误最先终止；`VIEW_IN_USE` 只在 open 阶段的 resume 且状态为 409 时
 * 进入等待释放；随后是 Daemon 未就绪、视图消失或属于其他会话；最后在 open 阶段可重新绑定的前提下
 * 原样重发一次或转为只读恢复，否则终止并保留、转为只读恢复或清除待确认意图。
 */
export function classifyIdeClaimFailure(
  error: unknown,
  stage: IdeClaimStage,
  pending: IdePendingClaim,
  allowRebind: boolean,
): IdeClaimFailure {
  if (isIdeProtocolError(error)) {
    return {
      kind: 'protocol-error',
      message: error.message,
      keepPending: pending.intentRevision != null || pending.action === 'recover',
    }
  }
  const reason = ideFailureReason(error)
  if (
    stage === 'open'
    && pending.action === 'resume'
    && error instanceof ApiError
    && error.status === 409
    && reason === 'VIEW_IN_USE'
  ) {
    return { kind: 'waiting-release' }
  }
  if (reason === 'DAEMON_NOT_READY') {
    return { kind: 'waiting-daemon' }
  }
  if (reason === 'VIEW_GONE') {
    return { kind: 'view-gone' }
  }
  if (reason === 'VIEW_OWNED_BY_OTHER_SESSION') {
    return { kind: 'owned-by-other-session' }
  }
  // 无 reason 的 404 可能来自路由层，不能当作权威视图不存在。
  const unclassified404 = stage === 'open' && error instanceof ApiError && error.status === 404 && error.reason == null
  const unknown = unclassified404 || isUnknownIdeFailure(error)
  if (stage === 'open' && (reason === 'STALE_BINDING' || unknown) && allowRebind) {
    if (
      reason !== 'STALE_BINDING'
      && reason !== 'IDE_OUTCOME_UNKNOWN'
      && pending.intentRevision != null
    ) {
      return { kind: 'replay-once' }
    }
    return { kind: 'recover' }
  }
  const clearPending = reason === 'CLAIM_CONFLICT' || reason === 'IDE_CAPACITY_EXCEEDED'
  const intent = clearPending
    ? 'clear'
    : reason === 'STALE_BINDING' || reason === 'IDE_OUTCOME_UNKNOWN'
      ? 'recover'
      : 'keep'
  const mapped = reason === 'VIEW_IN_USE' ? { status: 'error' as const, message: reason } : failureStatus(error)
  const status = unknown || reason === 'STALE_BINDING' ? 'error' : mapped.status
  return {
    kind: 'failed',
    status,
    errorMessage: mapped.message || (unknown ? safeIdeError(error) : undefined),
    intent,
  }
}
