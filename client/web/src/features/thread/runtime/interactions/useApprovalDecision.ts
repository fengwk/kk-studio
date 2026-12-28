import { useState } from 'react'
import { useApplicationEvents } from '@/platform/app-events'
import { useQueryClient } from '@tanstack/react-query'
import { isConflictError } from '@/shared/api/client'
import { harnessService } from '@/shared/api/harness-service'
import { useI18n } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import { interactionService } from '@/shared/api/interaction-service'
import type { HarnessThreadSnapshotDTO, InteractionLocalApproval } from '@/shared/api/generated/contracts'
import { requestThreadSnapshotRefresh } from '@/features/thread/runtime/state/thread-snapshot-cache'
import { createUuid } from '@/shared/lib/uuid'
import { reconcileInteractionConflict } from './interaction-conflict'

/**
 * 一次审批决定的提交与重试语义。
 *
 * <p>同一 (thread, invocation, decision) 复用冻结的 decisionId，因此网络失败后的重复
 * 提交在服务端仍是同一次决定；其他错误可原样重试。409 先回读最新待处理事实：事项已不在
 * 待处理列表就当作已由其他端处理（交给 onSuccess 移除），仍在待处理就解除锁定并丢弃被拒的
 * 决定身份，等待用户重新确认；只有回读无法判断时才保留只读围栏。提交前会拒绝在只读完成态、
 * 在途、或缺少 mutation review 的放行请求。
 */
export function useApprovalDecision({
  threadId,
  invocationId,
  local,
  onSuccess,
}: {
  threadId: string
  invocationId: string
  local?: Pick<InteractionLocalApproval, 'runId' | 'approvalId'>
  onSuccess?: () => void
}) {
  const { t } = useI18n()
  const queryClient = useQueryClient()
  const applicationEvents = useApplicationEvents()
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [isNonRecoverable, setIsNonRecoverable] = useState(false)
  // 幂等 decisionId
  const [decisionIdMap] = useState(() => new Map<string, string>())

  async function decide({
    decision,
    denyReason,
    decided,
    mutationReviewMissing,
  }: {
    decision: 'ALLOW' | 'DENY'
    denyReason: string
    decided: boolean
    mutationReviewMissing: boolean
  }): Promise<void> {
    if (busy || isNonRecoverable || decided) {
      return
    }
    if (decision === 'ALLOW' && mutationReviewMissing) {
      return
    }
    setBusy(true)
    setError(null)

    const key = `${threadId}:${invocationId}:${decision}`
    let decisionId = decisionIdMap.get(key)
    if (!decisionId) {
      decisionId = createUuid()
      decisionIdMap.set(key, decisionId)
    }

    try {
      const body = {
        decision,
        decisionId,
        reason: decision === 'DENY' ? denyReason.trim() || null : null,
      }
      if (local) {
        await interactionService.decideLocalApproval(threadId, local.runId, local.approvalId, body)
      } else {
        const snapshotKey = queryKeys.threads.snapshot(threadId)
        const snapshot = queryClient.getQueryData<HarnessThreadSnapshotDTO>(snapshotKey)
          ?? await harnessService.getThreadSnapshot(threadId)
        const controlId = snapshot.activeControlId
        if (!controlId) throw new Error(t('ai.runtime.action.threadNotLoaded'))
        await harnessService.decideApproval(threadId, invocationId, { ...body, controlId })
      }
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: queryKeys.interactions.all }),
        requestThreadSnapshotRefresh(queryClient, applicationEvents, threadId),
      ])
      onSuccess?.()
    } catch (err: unknown) {
      if (isConflictError(err)) {
        const outcome = await reconcileInteractionConflict({
          queryClient,
          applicationEvents,
          threadId,
          toolInvocationId: invocationId,
        })
        if (outcome === 'resolved') {
          onSuccess?.()
        } else if (outcome === 'pending') {
          // 回读证明仍待处理：解除锁定，且不重放服务端已拒绝的旧决定身份。
          decisionIdMap.delete(key)
          setError(t('ai.interaction.conflictStillPending'))
        } else {
          setIsNonRecoverable(true)
          setError(t('ai.interaction.nonRecoverable'))
        }
      } else {
        const msg = err instanceof Error ? err.message : t('ai.common.operationFailed')
        setError(msg)
      }
    } finally {
      setBusy(false)
    }
  }

  return { busy, error, isNonRecoverable, decide }
}
