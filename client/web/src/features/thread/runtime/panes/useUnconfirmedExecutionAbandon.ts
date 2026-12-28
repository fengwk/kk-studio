import { useContext, useEffect, useRef, useState } from 'react'
import { ArchivedSpaceContext } from '../archived-space-context'
import { useAccount } from '@/features/account/account-context'
import { useApplicationEvents } from '@/platform/app-events'
import { useQueryClient } from '@tanstack/react-query'
import { ApiError, isConflictError } from '@/shared/api/client'
import { harnessService } from '@/shared/api/harness-service'
import { queryKeys } from '@/shared/lib/query-keys'
import { requestThreadSnapshotRefresh } from '@/features/thread/runtime/state/thread-snapshot-cache'
import { useI18n, type TranslationKey } from '@/shared/i18n'
import type {
  HarnessThreadSnapshotDTO,
  ThreadExecutionControl,
} from '@/shared/api/generated/contracts'

type UnconfirmedExecution = HarnessThreadSnapshotDTO['unconfirmedExecutions'][number]

function abandonReasonMessageKey(reason?: string): TranslationKey {
  switch (reason) {
    case 'EXIT_ABANDON_NOT_APPLICABLE': return 'ai.runtime.unconfirmedExecutions.failedNotApplicable'
    case 'RESOURCE_NOT_FOUND': return 'ai.runtime.unconfirmedExecutions.failedNotFound'
    case 'STALE_VERSION': return 'ai.runtime.action.versionConflict'
    case 'TURN_PLACEMENT_CHANGED':
    case 'ASSET_OWNER_CHANGED':
    case 'TURN_AUTHORIZATION_CHANGED': return 'ai.runtime.unconfirmedExecutions.failedAuthorizationChanged'
    default: return 'shared.requestFailed'
  }
}

function sameExecution(left: UnconfirmedExecution, right: UnconfirmedExecution): boolean {
  return left.executionId === right.executionId
    && left.kind === right.kind
    && left.registeredAt === right.registeredAt
    && left.controlId === right.controlId
    && left.actorId === right.actorId
    && left.expectedVersion === right.expectedVersion
}

/**
 * 逐项“放弃等待”的状态机：确认目标、在途执行、错误与权威回读。
 *
 * 每次请求只处理用户选定的那一代执行，并使用该快照摘要的版本 CAS。目标在确认前
 * 若从权威列表消失或任一归属/版本事实变化，就关闭确认，不将操作转移到新执行。
 */
export function useUnconfirmedExecutionAbandon({
  threadId,
  rootThreadId,
  executionControl,
  executions,
}: {
  threadId: string
  rootThreadId: string
  executionControl: ThreadExecutionControl
  executions: readonly UnconfirmedExecution[]
}) {
  const { t } = useI18n()
  const { user } = useAccount()
  const archived = useContext(ArchivedSpaceContext)
  const userId = user?.id
  const queryClient = useQueryClient()
  const applicationEvents = useApplicationEvents()
  const [selection, setTarget] = useState<UnconfirmedExecution | null>(null)
  const [pendingExecutionId, setPendingExecutionId] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const inFlightRef = useRef(false)
  const pending = pendingExecutionId != null

  function canAbandon(execution: UnconfirmedExecution): boolean {
    return !archived && executionControl === 'STOPPED' && userId != null && execution.actorId === userId
  }

  // A new snapshot can change ownership/version while the confirm dialog is open.
  const target = selection != null && canAbandon(selection) && executions.some(item => sameExecution(item, selection))
    ? selection : null
  useEffect(() => {
    if (selection != null && target == null) setTarget(null)
  }, [selection, target])

  async function refreshFacts(): Promise<void> {
    const refreshes = [requestThreadSnapshotRefresh(queryClient, applicationEvents, threadId)]
    if (rootThreadId) {
      applicationEvents.requestResourceRefresh({ kind: 'thread-tree', id: rootThreadId })
      refreshes.push(queryClient.invalidateQueries({
        queryKey: queryKeys.threads.tree(rootThreadId), exact: true, refetchType: 'none',
      }).then(() => undefined))
    }
    await Promise.all(refreshes)
  }

  async function confirmAbandon(): Promise<void> {
    if (target == null || inFlightRef.current) return
    const { executionId, expectedVersion } = target
    inFlightRef.current = true
    setPendingExecutionId(executionId)
    setError(null)
    try {
      await harnessService.abandonExecution(threadId, executionId, { expectedVersion })
      setTarget(null)
      // 迟到的 abandon 响应不能覆盖更新的持久状态，只请求既有权威快照回读。
      await refreshFacts()
    } catch (requestError: unknown) {
      setTarget(null)
      const apiError = requestError instanceof ApiError ? requestError : undefined
      setError(t('ai.runtime.unconfirmedExecutions.failed', {
        error: t(abandonReasonMessageKey(apiError?.reason)),
      }))
      if (isConflictError(requestError) || apiError?.status === 403 || apiError?.status === 404) {
        await refreshFacts()
      }
    } finally {
      inFlightRef.current = false
      setPendingExecutionId(null)
    }
  }

  return {
    target,
    setTarget,
    pending,
    error,
    setError,
    canAbandon,
    confirmAbandon,
  }
}
