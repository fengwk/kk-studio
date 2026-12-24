import { createUuid } from '@/shared/lib/uuid'
import type { ApplicationEventConnectionIdentity } from '@/platform/app-events/protocol'
import type { IdePendingClaim } from '@/features/environment/ide/ide-session-state'
import type { IdeViewState } from '@/features/environment/ide/ide-view-state'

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
