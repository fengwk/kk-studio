import { useEffect, useLayoutEffect, useRef, useState, type MutableRefObject } from 'react'
import { useApplicationEvents } from '@/platform/app-events'
import { useMutation, useQueryClient } from '@tanstack/react-query'
import { harnessService } from '@/shared/api/harness-service'
import { isConflictError, isNotFoundError } from '@/shared/api/client'
import { requestThreadSnapshotRefresh } from '@/features/thread/runtime/state/thread-snapshot-cache'
import { compareDecimal } from '@/shared/lib/decimal'
import { queryKeys } from '@/shared/lib/query-keys'
import { translate, type TranslationKey } from '@/shared/i18n'
import {
  clearPendingStop,
  loadPendingStop,
  storePendingStop,
  type PendingStopOperation,
} from '@/features/thread/runtime/state/pending-stop-sidecar'
import { createStopRequestId } from '@/features/thread/thread-commands-plan'
import type {
  HarnessStoppedThreadReceiptDTO,
  HarnessThreadSnapshotDTO,
} from '@/shared/api/generated/contracts'

export type StopOperationPhase = 'idle' | 'requesting' | 'accepted'

/**
 * 由 stopThread（在每次复用前同步执行）与被动清理 effect 共享的 basis 栅栏：
 * 当且仅当权威 snapshot 证明 pending 操作的 basis 已变化（head 或 version 已
 * 前进 => 旧 Turn 已结束或 Thread 已前进）时，该操作会被失效。stopThread
 * 内部的同步失效可以关闭 snapshot 已前进但 effect 尚未 flush 的窗口——
 * 在新 Turn 上的下一次 Stop 必须派生全新 id，绝不能把旧 id 复用给更新后的 version。
 */
export function retireStaleStopPending(
  pending: PendingStopOperation | null,
  thread: { headEntryId: string; version: string } | null,
): PendingStopOperation | null {
  if (pending == null || thread == null) {
    return pending
  }
  if (
    thread.headEntryId !== pending.requestHeadEntryId
    || thread.version !== pending.basisVersion
  ) {
    return null
  }
  return pending
}

interface ThreadStopOperationInput {
  userId: string
  threadId: string
  thread: { headEntryId: string; version: string } | null
  activeControlId?: string | null
  snapshotSyncError?: unknown
  bindingEpochRef: MutableRefObject<number>
  isStillBound: (originThreadId: string, originEpoch: number) => boolean
  setActionError: (message: string | null) => void
  setConflict: () => void
  requireBoundThread: (actionKey: TranslationKey) => boolean
  reportMutationError: (
    error: unknown,
    fallbackKey: TranslationKey,
    targetThreadId?: string,
  ) => void
  applyStopReceipts?: (
    receipts: readonly HarnessStoppedThreadReceiptDTO[],
    boundThreadId: string,
    epoch: number,
    targetUserId?: string,
  ) => Promise<boolean>
  /** Stop 已被接受：丢弃该 Thread 的未决消息（由调用方保证只在绑定未变时调用）。 */
  discardPendingMessage?: () => Promise<boolean>
}

/**
 * Thread 的 Stop 操作：按 Thread 持久化的精确 identity、含混重试、已受理等待权威快照与 basis 栅栏。
 *
 * <p>stopRequestId 一旦铸造就与原始 expectedVersion 绑定：网络结果未知时保留原操作逐字节
 * 重试（{@link stopReplayPending}），绝不用更新后的 snapshot 重新推导；snapshot 证明 basis
 * 已移动（head 或 version 前进）即退役该操作，使新 Turn 上的 Stop 使用全新 id。
 *
 * <p>Stop 被服务端受理后若权威 snapshot 尚未追上回执版本，保持 {@link stopPhase} 为
 * {@code 'accepted'}，避免回执返回到快照落盘之间闪回可再次停止；直到权威快照到达或明确失败才收束。
 */
export function useThreadStopOperation({
  userId,
  threadId,
  thread,
  activeControlId,
  snapshotSyncError = null,
  bindingEpochRef,
  isStillBound,
  setActionError,
  setConflict,
  requireBoundThread,
  reportMutationError,
  applyStopReceipts,
  discardPendingMessage,
}: ThreadStopOperationInput) {
  const queryClient = useQueryClient()
  const applicationEvents = useApplicationEvents()
  const pendingStopRef = useRef<PendingStopOperation | null>(null)
  const latestThreadRef = useRef(thread)
  useLayoutEffect(() => {
    latestThreadRef.current = thread
  }, [thread])

  const bindingScope = `${userId}:${threadId}`
  const [bindingWindow, setBindingWindow] = useState({ scope: bindingScope, epoch: 0 })
  if (bindingWindow.scope !== bindingScope) {
    setBindingWindow({ scope: bindingScope, epoch: bindingWindow.epoch + 1 })
  }
  const currentBindingKey = `${bindingScope}:${bindingWindow.epoch}`

  // 当含混的 Stop 操作尚待重试或失效时为 true：仍可用原 stopRequestId + expectedVersion 重试。
  const [stopReplayPending, setStopReplayPending] = useState(false)
  const [inFlight, setInFlight] = useState<{ key: string; count: number } | null>(null)
  const [acceptedStop, setAcceptedStop] = useState<{ key: string; expectedVersion: string } | null>(null)

  // 重新绑定时只加载当前用户与 Thread 的精确 identity，并重置非当前绑定的瞬态等待标记。
  useEffect(() => {
    const restoredStop = loadPendingStop(userId, threadId)
    pendingStopRef.current = restoredStop
    setStopReplayPending(restoredStop != null)
  }, [threadId, userId])

  const stopMutation = useMutation({
    mutationFn: ({
      operationThreadId,
      body,
    }: {
      operationThreadId: string
      body: { stopRequestId: string; expectedVersion: string; controlId: string }
    }) => harnessService.stopThread(operationThreadId, body),
  })

  const stopRequesting = inFlight?.key === currentBindingKey && inFlight.count > 0
  const hasAcceptedForBinding = acceptedStop?.key === currentBindingKey
  const snapshotCaughtUp = thread != null
    && acceptedStop != null
    && compareDecimal(thread.version, acceptedStop.expectedVersion) >= 0
  const stopAcceptedUnconfirmed = hasAcceptedForBinding && !snapshotCaughtUp
  const stopAcceptedPending = stopAcceptedUnconfirmed && snapshotSyncError == null
  const stopPhase: StopOperationPhase = stopRequesting
    ? 'requesting'
    : stopAcceptedPending
      ? 'accepted'
      : 'idle'
  // stopPending 只表示「请求在途」或「已受理等待权威快照」；持久未知结果 (stopReplayPending)
  // 允许用户继续按原键重试，不能锁死操作入口。
  const stopPending = stopRequesting || stopAcceptedPending

  function decrementInFlight(operationBindingKey: string) {
    setInFlight((current) => {
      if (current?.key !== operationBindingKey) {
        return current
      }
      return current.count > 1 ? { key: operationBindingKey, count: current.count - 1 } : null
    })
  }

  function stopThread(): Promise<void> {
    if (!thread || !requireBoundThread('ai.runtime.action.stopFailed')) {
      return Promise.resolve()
    }
    const controlId = activeControlId
    if (!controlId) {
      setActionError(translate('ai.runtime.action.threadNotLoaded'))
      return Promise.resolve()
    }
    setActionError(null)
    setConflict()
    const operationUserId = userId
    const operationThreadId = threadId
    const operationEpoch = bindingEpochRef.current
    const operationBindingKey = currentBindingKey
    const isCurrentBound = () => isStillBound(operationThreadId, operationEpoch)
    // 同步 basis 栅栏：绝不复用 basis 已不再匹配「当前」渲染 snapshot 的待决操作
    //（head/version 已移动 => 旧 Turn 已结束或 Thread 已前进）。在这里——而不仅仅在
    // 被动清理 effect 中——退役，可以关闭「snapshot 已前进但 effect 尚未 flush」时
    // 调用 Stop 的窗口。
    const pending = retireStaleStopPending(pendingStopRef.current, thread)
    if (pending !== pendingStopRef.current) {
      pendingStopRef.current = pending
      setStopReplayPending(false)
      clearPendingStop(operationUserId, threadId)
    }
    // 含混重试：复用「精确」的先前操作（相同的 stopRequestId + 原始
    // expectedVersion + basis）。全新的 Stop 会针对当前 snapshot 铸造新操作；
    // 原始 expectedVersion 绝不会从更新的 snapshot 重新推导。
    const operation = pending ?? {
      stopRequestId: createStopRequestId(),
      expectedVersion: thread.version,
      requestHeadEntryId: thread.headEntryId,
      basisVersion: thread.version,
      controlId,
    }
    if (pending == null) {
      pendingStopRef.current = operation
      setStopReplayPending(true)
      storePendingStop(operationUserId, operationThreadId, operation)
    }

    setInFlight((current) => ({
      key: operationBindingKey,
      count: (current?.key === operationBindingKey ? current.count : 0) + 1,
    }))

    return stopMutation
      .mutateAsync({
        operationThreadId,
        body: {
          stopRequestId: operation.stopRequestId,
          expectedVersion: operation.expectedVersion,
          controlId: operation.controlId,
        },
      })
      .then(async (result) => {
        if (!isCurrentBound()) {
          // 导航门控正常情况下不会发生；若宿主强制重绑，保留旧 Thread sidecar，
          // 让用户返回后用同一 id replay，并从快照回执恢复草稿。
          decrementInFlight(operationBindingKey)
          await requestThreadSnapshotRefresh(queryClient, applicationEvents, operationThreadId)
          return
        }
        // Stop 成功（或服务器重放了完全相同的先前 Stop）：完整受影响集合的持久回执
        // 按 (threadId, stopRequestId) 原子幂等合并；子 Thread 草稿只写它自己的记录。
        const receipts = result.stoppedThreads ?? []
        if (applyStopReceipts != null) {
          // Stop 已成功：即便回执合并失败也只报「草稿未恢复」，绝不把它当成 Stop 失败。
          await applyStopReceipts(receipts, operationThreadId, operationEpoch, operationUserId)
        }
        // await 期间宿主可能已强制重绑：A 的 late completion 只能清理 A 自己的 sidecar，
        // 绝不改动当前绑定的待决标记（那可能已经是 B 刚发起、结果未知的 Stop）。
        clearPendingStop(operationUserId, operationThreadId)
        if (isCurrentBound()) {
          pendingStopRef.current = null
          setStopReplayPending(false)
          if (discardPendingMessage) {
            await discardPendingMessage()
            if (!isCurrentBound()) {
              decrementInFlight(operationBindingKey)
              await requestThreadSnapshotRefresh(queryClient, applicationEvents, operationThreadId)
              return
            }
          }
          const cachedSnapshot = queryClient.getQueryData<HarnessThreadSnapshotDTO>(
            queryKeys.threads.snapshot(operationThreadId),
          )
          const liveThread = cachedSnapshot?.thread ?? latestThreadRef.current
          if (
            liveThread == null
            || compareDecimal(liveThread.version, result.thread.version) < 0
          ) {
            setAcceptedStop({
              key: operationBindingKey,
              expectedVersion: result.thread.version,
            })
          } else {
            setAcceptedStop((current) => (current?.key === operationBindingKey ? null : current))
          }
          decrementInFlight(operationBindingKey)
        }
        await requestThreadSnapshotRefresh(queryClient, applicationEvents, operationThreadId)
      })
      .catch((error: unknown) => {
        const stillBound = isCurrentBound()
        decrementInFlight(operationBindingKey)
        if (stillBound) {
          setAcceptedStop((current) => (current?.key === operationBindingKey ? null : current))
        }
        if (isConflictError(error) || isNotFoundError(error)) {
          // 已知 409/404：操作未被接受（version 过期 / 未静默 / id 被复用 / 已不存在）。
          // 清除它；下一次 stop 会针对刷新的 snapshot 铸造新操作。
          clearPendingStop(operationUserId, operationThreadId)
          if (stillBound) {
            pendingStopRef.current = null
            setStopReplayPending(false)
          }
        }
        // 网络/不确定的失败会保留精确操作，用于逐字节重试。
        if (stillBound) {
          reportMutationError(error, 'ai.runtime.action.stopFailed', operationThreadId)
        }
      })
  }

  // 权威 snapshot 的 basis 协调：当存在含混的 Stop 操作时，一旦 snapshot 证明其 basis
  // 已变化（head 或 version 已移动 => 旧 Turn 已结束或 Thread 已前进），就退役该操作，
  // 使在新 Turn 上发起的 Stop 始终使用全新 id。该 effect 只在确有操作待决时起作用——
  // hook 初始挂载从不清理任何东西。stopThread 本身在每次复用前同步执行同一栅栏。
  useEffect(() => {
    const pending = retireStaleStopPending(pendingStopRef.current, thread ?? null)
    if (pending !== pendingStopRef.current) {
      pendingStopRef.current = pending
      setStopReplayPending(false)
      clearPendingStop(userId, threadId)
    }
  }, [thread, threadId, userId])

  useEffect(() => {
    if (
      acceptedStop != null
      && (acceptedStop.key !== currentBindingKey || snapshotCaughtUp)
    ) {
      setAcceptedStop(null)
    }
  }, [acceptedStop, currentBindingKey, snapshotCaughtUp])

  return {
    stopThread,
    stopPending,
    stopPhase,
    stopReplayPending,
    // A read error can end the waiting indicator, but cannot make the old turn writable.
    stopBlocksInput: stopRequesting || stopReplayPending || stopAcceptedUnconfirmed,
  }
}
