import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { useContext, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { AccountContext } from '@/features/account/account-context'
import { useApplicationEvents } from '@/platform/app-events'
import { isConflictError, isConflictReason } from '@/shared/api/client'
import {
  presentConflict,
  type ConflictPresentation,
} from '@/shared/conflict/conflict-presenter'
import {
  projectCompactionBranch,
  type CompactionBranchProjection,
} from '@/features/thread/runtime/state/compaction-branch'
import {
  useThreadStopOperation,
  type StopOperationPhase,
} from '@/features/thread/runtime/thread-draft/useThreadStopOperation'
import { isExitPendingStatus, isThreadActiveStatus } from '@/shared/lib/thread-execution-status'
import { useI18n, type TranslationKey } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import {
  fetchThreadSnapshot,
  isThreadSnapshotUnavailable,
  requestThreadSnapshotRefresh,
} from '@/features/thread/runtime/state/thread-snapshot-cache'
import { useThreadSnapshotSync } from '@/features/thread/runtime/state/thread-snapshot-sync'
import { useHarnessThreadRealtime } from '@/features/thread/runtime/thread-realtime/useHarnessThreadRealtime'
import { buildThreadTimeline } from '@/features/thread/runtime/thread-timeline/thread-timeline'
import type { DialogueMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import type {
  HarnessThreadDTO,
  HarnessThreadSnapshotDTO,
  ToolInvocationDTO,
} from '@/shared/api/generated/contracts'

const NO_TOOLS: ToolInvocationDTO[] = []

interface CompactionBranchState {
  thread: HarnessThreadDTO | null
  branch: CompactionBranchProjection | null
  messages: DialogueMessage[]
  unconfirmedExecutions: HarnessThreadSnapshotDTO['unconfirmedExecutions']
  isLoading: boolean
  isError: boolean
  unavailable: boolean
  refetch: () => void
  /** 分支仍在执行：决定 Stop 是否可用。 */
  running: boolean
  stop: () => void
  stopPending: boolean
  stopPhase: StopOperationPhase
  stopReplayPending: boolean
  stopError: string | null
  dismissStopError: () => void
  conflict: ConflictPresentation | null
  dismissConflict: () => void
}

function errorMessage(error: unknown, fallback: string): string {
  if (error instanceof Error && error.message.trim()) {
    return error.message
  }
  if (typeof error === 'string' && error.trim()) {
    return error
  }
  return fallback
}

/**
 * 压缩执行视图的数据入口：只投影 `afterEntryId` 之后的分支自己的 Entry。
 *
 * 从共享 Thread 快照投影压缩分支；实时变化由 Thread 同步器推送。Stop 复用与主 Thread
 * 相同的 {@link useThreadStopOperation}，保留原 stopRequestId 重试、用户/Thread 隔离、
 * 旧 binding 守卫以及“已受理等待权威快照”收敛态。
 */
export function useCompactionBranch(threadId: string, afterEntryId: string): CompactionBranchState {
  const { t } = useI18n()
  const account = useContext(AccountContext)
  const userId = account?.user?.id ?? ''
  const queryClient = useQueryClient()
  const applicationEvents = useApplicationEvents()

  const boundThreadIdRef = useRef(threadId)
  const boundUserIdRef = useRef(userId)
  const bindingEpochRef = useRef(0)
  useLayoutEffect(() => {
    if (boundThreadIdRef.current !== threadId || boundUserIdRef.current !== userId) {
      boundThreadIdRef.current = threadId
      boundUserIdRef.current = userId
      bindingEpochRef.current += 1
    }
  }, [threadId, userId])
  const isStillBound = (originThreadId: string, originEpoch: number) =>
    boundThreadIdRef.current === originThreadId && bindingEpochRef.current === originEpoch

  const [stopError, setStopError] = useState<string | null>(null)
  const [conflict, setConflict] = useState<ConflictPresentation | null>(null)

  useEffect(() => {
    setStopError(null)
    setConflict(null)
  }, [threadId, userId])

  const queryKey = queryKeys.threads.snapshot(threadId)
  const query = useQuery({
    queryKey,
    queryFn: ({ signal }) => fetchThreadSnapshot(queryClient, threadId, { signal }),
    enabled: (q) => isCanonicalPositiveSigned64(threadId) && isCanonicalPositiveSigned64(afterEntryId)
      && !isThreadSnapshotUnavailable(q),
  })
  const snapshotSync = useThreadSnapshotSync(threadId, query.data != null)

  function reportMutationError(
    error: unknown,
    fallbackKey: TranslationKey,
    targetThreadId = threadId,
  ) {
    if (isConflictError(error)) {
      const presented = presentConflict(error)
      if (presented != null) {
        const detail = isConflictReason(error, 'STALE_VERSION')
          ? (presented.detail && !presented.detail.includes(t('ai.runtime.action.versionConflict'))
            ? `${t('ai.runtime.action.versionConflict')} (${presented.detail})`
            : t('ai.runtime.action.versionConflict'))
          : presented.detail
        setConflict({ reason: presented.reason, detail })
      } else {
        setStopError(
          t('ai.runtime.action.threadStateChanged', {
            action: t(fallbackKey),
            error: errorMessage(error, t('ai.runtime.compactionBranch.stopFailed')),
          }),
        )
      }
      void requestThreadSnapshotRefresh(queryClient, applicationEvents, targetThreadId)
      return
    }
    setConflict(null)
    setStopError(errorMessage(error, t('ai.runtime.compactionBranch.stopFailed')))
  }

  const {
    stopThread,
    stopPending,
    stopPhase,
    stopReplayPending,
  } = useThreadStopOperation({
    userId,
    threadId,
    thread: query.data?.thread ?? null,
    activeControlId: query.data?.activeControlId ?? null,
    snapshotSyncError: query.error ?? snapshotSync.error,
    bindingEpochRef,
    isStillBound,
    setActionError: setStopError,
    setConflict: () => setConflict(null),
    requireBoundThread: () => {
      if (query.data?.thread != null) {
        return true
      }
      setStopError(t('ai.runtime.compactionBranch.stopFailed'))
      return false
    },
    reportMutationError,
  })

  const snapshot = query.data
  const entries = snapshot?.entries
  const branch = useMemo(() => {
    const cutIndex = entries?.findIndex((entry) => entry.entryId === afterEntryId) ?? -1
    return entries != null && cutIndex >= 0
      ? projectCompactionBranch(entries.slice(cutIndex + 1))
      : null
  }, [afterEntryId, entries])
  const output = !snapshotSync.unavailable && branch != null ? snapshot?.activeAssistantOutput ?? null : null
  const { modelStream } = useHarnessThreadRealtime(
    threadId,
    !snapshotSync.unavailable && branch != null,
    snapshot?.thread.version,
    output,
    NO_TOOLS,
    snapshot?.generationFailures,
  )
  // 持久正文接管时立即移除上一帧；禁用的工具和内部指令不进入对话。
  const stream = modelStream != null && output != null && output.resultEntryId == null
    && modelStream.invocationId === output.generationId && modelStream.attempt === output.attempt
    && modelStream.status !== 'error'
    ? modelStream : null
  const messages = buildThreadTimeline(branch?.assistantEntries ?? [], [], [], stream, null,
    snapshot?.generationFailures, output).messages.filter((message) =>
    message.role === 'assistant' && message.text.trim() !== '')
  const unconfirmedExecutions = !snapshotSync.unavailable && isExitPendingStatus(snapshot?.thread.status)
    ? snapshot?.unconfirmedExecutions ?? []
    : []

  return {
    thread: query.data?.thread ?? null,
    branch,
    messages,
    unconfirmedExecutions,
    isLoading: query.isLoading,
    // 找不到切点时，不把完整历史当成分支内容。
    isError: query.isError || snapshotSync.error != null || (query.data != null && branch == null),
    unavailable: snapshotSync.unavailable,
    refetch: snapshotSync.retry,
    running: !snapshotSync.unavailable && isThreadActiveStatus(query.data?.thread.status),
    stop: () => { void stopThread() },
    stopPending,
    stopPhase,
    stopReplayPending,
    stopError,
    dismissStopError: () => setStopError(null),
    conflict,
    dismissConflict: () => setConflict(null),
  }
}
