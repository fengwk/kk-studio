import { useLayoutEffect, useRef, useState, useSyncExternalStore } from 'react'
import { useApplicationEvents } from '@/platform/app-events'
import { useQueryClient, type QueryClient } from '@tanstack/react-query'
import { isConflictError, isTerminalClientError } from '@/shared/api/client'
import { pageIdentity } from '@/shared/api/session-expiry'
import { harnessService } from '@/shared/api/harness-service'
import { useI18n } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import { interactionService } from '@/shared/api/interaction-service'
import type { HarnessThreadSnapshotDTO, InteractionLocalApproval } from '@/shared/api/generated/contracts'
import { isThreadSnapshotUnavailable, requestThreadSnapshotRefresh } from '@/features/thread/runtime/state/thread-snapshot-cache'
import { createUuid } from '@/shared/lib/uuid'
import { reconcileInteractionConflict } from './interaction-conflict'

function createPendingApprovals() {
  const targets = new Set<string>()
  const listeners = new Set<() => void>()
  return {
    has: (target: string) => targets.has(target),
    set(target: string, pending: boolean) {
      if (pending) targets.add(target)
      else targets.delete(target)
      for (const listener of listeners) listener()
    },
    subscribe(listener: () => void) {
      listeners.add(listener)
      return () => { listeners.delete(listener) }
    },
  }
}

// The root and status panels share a ChatSpace QueryClient. Store only in-flight targets.
const pendingByClient = new WeakMap<QueryClient, ReturnType<typeof createPendingApprovals>>()
function pendingApprovals(client: QueryClient) {
  let pending = pendingByClient.get(client)
  if (!pending) {
    pending = createPendingApprovals()
    pendingByClient.set(client, pending)
  }
  return pending
}

export function approvalTarget(threadId: string, invocationId: string, local?: Pick<InteractionLocalApproval, 'runId' | 'approvalId'>) {
  return JSON.stringify(local ? ['local', threadId, local.runId, local.approvalId] : ['builtin', threadId, invocationId])
}

/**
 * 一次审批决定的提交与重试语义。
 *
 * <p>同一目标在所有面板间同步互斥。当前卡片在不确定失败后原样重试会复用决定身份。
 * 409 先回读最新待处理事实：事项已不在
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
  const target = approvalTarget(threadId, invocationId, local)
  const pending = pendingApprovals(queryClient)
  const busy = useSyncExternalStore(pending.subscribe, () => pending.has(target))
  const [error, setError] = useState<string | null>(null)
  const [isNonRecoverable, setIsNonRecoverable] = useState(false)
  const attempts = useRef<Partial<Record<'ALLOW' | 'DENY', { decisionId: string; reason: string | null }>>>({})
  const lifetime = useRef<{ account: typeof pageIdentity } | null>(null)
  useLayoutEffect(() => {
    lifetime.current = { account: pageIdentity }
    return () => { lifetime.current = null }
  }, [queryClient, target])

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
    const origin = lifetime.current
    const snapshotKey = queryKeys.threads.snapshot(threadId)
    const active = () => {
      const query = queryClient.getQueryCache().find({ queryKey: snapshotKey, exact: true })
      return origin != null && origin === lifetime.current && origin.account === pageIdentity
        && (query == null || !isThreadSnapshotUnavailable(query))
    }
    if (!active() || pending.has(target) || isNonRecoverable || decided || (decision === 'ALLOW' && mutationReviewMissing)) return
    pending.set(target, true)
    setError(null)

    try {
      const reason = decision === 'DENY' ? denyReason.trim() || null : null
      const previous = attempts.current[decision]
      const attempt = previous?.reason === reason ? previous : { decisionId: createUuid(), reason }
      attempts.current[decision] = attempt
      const body = { decision, ...attempt }
      if (local) {
        await interactionService.decideLocalApproval(threadId, local.runId, local.approvalId, body)
      } else {
        const snapshot = queryClient.getQueryData<HarnessThreadSnapshotDTO>(snapshotKey)
          ?? await harnessService.getThreadSnapshot(threadId)
        if (!active()) return
        const controlId = snapshot.activeControlId
        if (!controlId) throw new Error(t('ai.runtime.action.threadNotLoaded'))
        await harnessService.decideApproval(threadId, invocationId, { ...body, controlId })
      }
      if (!active()) return
      attempts.current = {}
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: queryKeys.interactions.all }),
        requestThreadSnapshotRefresh(queryClient, applicationEvents, threadId),
      ])
      if (active()) onSuccess?.()
    } catch (err: unknown) {
      if (!active()) return
      if (isConflictError(err)) {
        const outcome = await reconcileInteractionConflict({
          queryClient,
          applicationEvents,
          threadId,
          toolInvocationId: invocationId,
        })
        if (!active()) return
        if (outcome === 'resolved') {
          attempts.current = {}
          onSuccess?.()
        } else if (outcome === 'pending') {
          // 回读证明仍待处理：解除锁定，且不重放服务端已拒绝的旧决定身份。
          delete attempts.current[decision]
          setError(t('ai.interaction.conflictStillPending'))
        } else {
          setIsNonRecoverable(true)
          setError(t('ai.interaction.nonRecoverable'))
        }
      } else {
        if (isTerminalClientError(err)) delete attempts.current[decision]
        const msg = err instanceof Error ? err.message : t('ai.common.operationFailed')
        setError(msg)
      }
    } finally {
      pending.set(target, false)
    }
  }

  return { busy, error, isNonRecoverable, decide }
}
