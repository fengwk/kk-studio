import { consumeSubmittedDraft } from '@/features/thread/runtime/state/thread-draft-store'
import { useCallback, useEffect, useRef, useState } from 'react'
import { useAccount } from '@/features/account/account-context'
import { useApplicationEvents } from '@/platform/app-events'
import { useMutation, useQueryClient } from '@tanstack/react-query'
import type { ThreadProjection } from '@/features/thread/runtime/useThreadProjection'
import { extractManualCompactionDisabledReason, manualCompactionDisabledReasonKey } from '@/features/thread/runtime/thread-panel/thread-commands'
import { useThreadStopOperation } from '@/features/thread/runtime/thread-draft/useThreadStopOperation'
import { useThreadDraftRecord } from '@/features/thread/runtime/thread-draft/useThreadDraftRecord'
import {
  clearBoundPendingMessage,
  loadBoundPendingMessage,
  saveBoundPendingMessage,
  samePendingRequestIdentity,
  type BoundPendingMessage,
} from '@/features/thread/runtime/state/pending-request-store'
import { isDefiniteAcceptanceFailure } from '@/features/thread/thread-commands-request'
import type { CommandBatchPlan } from '@/features/thread/thread-commands-plan'
import {
  hasMessageContent,
  partsKey,
  slashQueryOf,
  trimMessageParts,
  type ComposerPart,
} from '@/features/thread/composer/composer-parts'
import { isConflictError, isConflictReason, PageAccountAbortError } from '@/shared/api/client'
import { harnessService } from '@/shared/api/harness-service'
import { requestThreadSnapshotRefresh } from '@/features/thread/runtime/state/thread-snapshot-cache'
import { queryKeys } from '@/shared/lib/query-keys'
import { translate, useI18n, type TranslationKey } from '@/shared/i18n'
import { errorDetailMessage } from '@/shared/lib/user-facing-error'
import {
  presentConflict,
  type ConflictPresentation,
} from '@/shared/conflict/conflict-presenter'

function errorMessage(error: unknown): string {
  const detail = errorDetailMessage(error)
  if (detail != null) {
    if (/model override is (?:unavailable|invalid)/i.test(detail)) {
      return translate('ai.runtime.action.modelUnavailable')
    }
    return detail
  }
  if (error instanceof Error && error.message.trim()) {
    return error.message
  }
  if (typeof error === 'string' && error.trim()) {
    return error
  }
  return translate('ai.runtime.action.requestFailed')
}

// 请求可能由已经卸载的面板发出；同页重挂的面板只结算仍匹配的 pending。
const acceptanceListeners = new Set<(userId: string, threadId: string, key: string) => void>()

export function useAgentThreadController(
  projection: ThreadProjection,
  initialParts: ComposerPart[] = [],
  buildBatch: ((parts: ComposerPart[]) => CommandBatchPlan | null) | null = null,
) {
  const { t } = useI18n()
  const { user } = useAccount()
  const userId = user?.id ?? ''
  const applicationEvents = useApplicationEvents()
  const threadId = projection.threadId
  const boundThreadIdRef = useRef(threadId)
  const boundUserIdRef = useRef(userId)
  const bindingEpochRef = useRef(0)
  if (boundThreadIdRef.current !== threadId || boundUserIdRef.current !== userId) {
    boundThreadIdRef.current = threadId
    boundUserIdRef.current = userId
    bindingEpochRef.current += 1
  }
  const isStillBound = (originThreadId: string, originEpoch: number) =>
    boundThreadIdRef.current === originThreadId && bindingEpochRef.current === originEpoch

  const [actionError, setActionError] = useState<string | null>(null)
  const [conflict, setConflict] = useState<ConflictPresentation | null>(null)
  const [compactInFlightCount, setCompactInFlightCount] = useState(0)
  const compactInFlightBindingsRef = useRef(new Set<string>())
  // 维护局部的 in-flight 计数与按绑定隔离的在途标识，保证跨 Thread 与重叠调用下状态准确。
  const [inFlightSubmissions, setInFlightSubmissions] = useState(0)
  const inFlightBindingsRef = useRef(new Set<string>())
  function isCurrentBindingInFlight(): boolean {
    return inFlightBindingsRef.current.has(`${boundThreadIdRef.current}:${bindingEpochRef.current}`)
  }

  // Bound thread 持久化 pending 消息：发送前先写入 storage，网络未知结果后保留，
  // reload/remount 后恢复，支持逐字节 retry 与明确放弃。
  const [pendingMessage, renderPendingMessage] = useState<BoundPendingMessage | null>(
    () => (threadId ? loadBoundPendingMessage(userId, threadId) : null),
  )
  const pendingMessageRef = useRef<BoundPendingMessage | null>(pendingMessage)
  // 命令读取的值须同步更新，不能等 React 提交渲染。
  const setPendingMessage = useCallback((next: BoundPendingMessage | null) => {
    pendingMessageRef.current = next
    renderPendingMessage(next)
  }, [])
  const replayPending = pendingMessage != null

  const initializedReplayThreadRef = useRef<string | null>(null)
  const queryClient = useQueryClient()

  // 命令与控制面仅消费 required 投影。
  const { thread, queuedCommands, stopReceipts, snapshotQuery } = projection
  const bound = projection.bound


  const draftRecord = useThreadDraftRecord({
    userId,
    threadId,
    initialParts,
    boundThreadIdRef,
    bindingEpochRef,
    isStillBound,
    stopReceipts,
    setActionError,
  })
  const {
    draftRef,
    setDraft,
    clearSubmittedParts,
    ownsSubmission,
    acceptSubmission,
    restorePendingDraft,
    applyStopReceipts,
  } = draftRecord

  useEffect(() => {
    const scopeKey = `${userId}:${threadId}`
    if (initializedReplayThreadRef.current === scopeKey) {
      return
    }
    initializedReplayThreadRef.current = scopeKey

    const restoredPending = threadId ? loadBoundPendingMessage(userId, threadId) : null
    setPendingMessage(restoredPending)

    setInFlightSubmissions(0)
    setCompactInFlightCount(0)
    setActionError(null)
    setConflict(null)
  }, [threadId, userId, setPendingMessage])

  useEffect(() => {
    function accepted(owner: string, target: string, key: string) {
      if (owner !== userId || target !== threadId) {
        return
      }
      // 同页其他面板的 pending 本地状态可能未同步，是否清空草稿只按草稿自身归属判定。
      acceptSubmission(key)
      if (pendingMessageRef.current?.idempotencyKey === key) {
        setConflict(null)
        setPendingMessage(null)
      }
    }
    acceptanceListeners.add(accepted)
    return () => { acceptanceListeners.delete(accepted) }
  }, [acceptSubmission, setPendingMessage, threadId, userId])

  const compactMutation = useMutation({
    mutationFn: ({
      operationThreadId,
      expectedHeadEntryId,
    }: {
      operationThreadId: string
      expectedHeadEntryId: string
    }) => harnessService.compactThread(operationThreadId, { expectedHeadEntryId }),
  })

  function localizeConflictPresentation(
    error: unknown,
    presented: ConflictPresentation,
  ): ConflictPresentation {
    if (isConflictReason(error, 'TURN_HEAD_CHANGED')) {
      return { ...presented, detail: t('ai.runtime.action.turnHeadChanged') }
    }
    if (isConflictReason(error, 'TURN_BUSY')) {
      return { ...presented, detail: t('ai.runtime.action.turnBusy') }
    }
    if (isConflictReason(error, 'TURN_TARGET_INACTIVE')) {
      return { ...presented, detail: t('ai.runtime.action.turnInactive') }
    }
    if (isConflictReason(error, 'MANUAL_COMPACTION_UNAVAILABLE')) {
      const reasonCode = extractManualCompactionDisabledReason(presented.detail)
      const localized = t(manualCompactionDisabledReasonKey(reasonCode))
      return {
        reason: presented.reason,
        detail: presented.detail && !presented.detail.includes(localized)
          ? `${localized} (${presented.detail})`
          : localized,
      }
    }
    if (isConflictReason(error, 'STALE_VERSION')) {
      const localized = t('ai.runtime.action.versionConflict')
      return {
        reason: presented.reason,
        detail: presented.detail && !presented.detail.includes(localized)
          ? `${localized} (${presented.detail})`
          : localized,
      }
    }
    return presented
  }

  /**
   * 409 意味着本地 version 已过期或 Thread 未处于静默状态。给出明确提示并重新拉取
   * 目标 Thread，使下一次尝试携带当前的 version。
   */
  function reportMutationError(error: unknown, fallbackKey: TranslationKey, targetThreadId = threadId) {
    if (error instanceof PageAccountAbortError) return
    if (isConflictError(error)) {
      const presented = presentConflict(error)
      if (presented != null) {
        setConflict(localizeConflictPresentation(error, presented))
      } else {
        setActionError(
          t('ai.runtime.action.threadStateChanged', {
            action: t(fallbackKey),
            error: errorMessage(error),
          }),
        )
      }
      void requestThreadSnapshotRefresh(queryClient, applicationEvents, targetThreadId)
      void queryClient.invalidateQueries({
        queryKey: queryKeys.threads.compactionAvailability(targetThreadId),
      })
      return
    }
    setConflict(null)
    setActionError(errorMessage(error))
  }

  async function executePendingMessage(initialPending: BoundPendingMessage): Promise<void> {
    const originUserId = userId
    const originThreadId = threadId
    const originEpoch = bindingEpochRef.current
    const originBindingKey = `${originThreadId}:${originEpoch}`
    const currentPending = initialPending
    const currentIdempotencyKey = initialPending.idempotencyKey

    inFlightBindingsRef.current.add(originBindingKey)
    setInFlightSubmissions((count) => count + 1)

    const isCurrentBound = () => isStillBound(originThreadId, originEpoch)

    try {
      await harnessService.sendThreadTurn(
        originThreadId,
        currentPending.turnRequest,
        currentPending.idempotencyKey,
      )
      try {
        await consumeSubmittedDraft(originUserId, originThreadId, currentIdempotencyKey)
      } catch {
        if (isCurrentBound()) {
          setActionError(t('ai.runtime.action.draftSaveFailed'))
        }
      }
      clearBoundPendingMessage(originUserId, originThreadId, currentIdempotencyKey)
      for (const accepted of acceptanceListeners) {
        accepted(originUserId, originThreadId, currentIdempotencyKey)
      }
      await requestThreadSnapshotRefresh(queryClient, applicationEvents, originThreadId)
      return
    } catch (error: unknown) {
      // 确切已发 request / currentPending 贯穿错误处理，绝不使用旧闭包覆盖
      const stillBound = isCurrentBound()
      const identityAbort = error instanceof PageAccountAbortError
      if (stillBound) {
        reportMutationError(error, 'ai.runtime.action.sendFailed', originThreadId)
      } else {
        void requestThreadSnapshotRefresh(queryClient, applicationEvents, originThreadId)
      }
      // 页面锁定在发出前中止的请求从未离开浏览器，直接清掉待决标记并把草稿还给用户。
      if (isDefiniteAcceptanceFailure(error) || (identityAbort && error.unsent)) {
        clearBoundPendingMessage(originUserId, originThreadId, currentIdempotencyKey)
        if (stillBound) {
          const existingStored = loadBoundPendingMessage(originUserId, originThreadId)
          if (existingStored == null || samePendingRequestIdentity(existingStored.idempotencyKey, currentIdempotencyKey)) {
            setPendingMessage(null)
          }
        }
        // 失败草稿写回该 Thread 自己的持久记录：非当前绑定的 Thread 也不会污染当前输入框。
        await restorePendingDraft(originUserId, originThreadId, originEpoch, currentPending)
      } else {
        const unknownPending: BoundPendingMessage = {
          ...currentPending,
          unknownOutcome: true,
        }
        // 关键防护：仅当 storage 中的 pending 仍匹配本次 request（或为空）时，才持久化 unknown sidecar
        // 绝不覆盖同 Thread 后续新发起的 sidecar
        const existingStored = loadBoundPendingMessage(originUserId, originThreadId)
        if (existingStored == null || samePendingRequestIdentity(existingStored.idempotencyKey, currentIdempotencyKey)) {
          try {
            saveBoundPendingMessage(originUserId, originThreadId, unknownPending)
          } catch {
            // best-effort writeback for unknown mark
          }
        }
        if (stillBound && (existingStored == null || samePendingRequestIdentity(existingStored.idempotencyKey, currentIdempotencyKey))) {
          setPendingMessage(unknownPending)
        }
        await restorePendingDraft(originUserId, originThreadId, originEpoch, currentPending)
      }
    } finally {
      inFlightBindingsRef.current.delete(originBindingKey)
      if (isCurrentBound()) {
        setInFlightSubmissions((count) => Math.max(0, count - 1))
      }
    }
  }

  function submitMessage(payloadParts?: ComposerPart[], localDraftParts?: ComposerPart[]): Promise<void> {
    if (isCurrentBindingInFlight()) {
      return Promise.resolve()
    }
    const trimmed = trimMessageParts(payloadParts ?? draftRef.current)
    const localDraft = trimMessageParts(localDraftParts ?? draftRef.current)
    if (!hasMessageContent(trimmed) || slashQueryOf(trimmed) != null || !thread) {
      return Promise.resolve()
    }
    if (!bound || buildBatch == null) {
      setActionError(t('ai.runtime.action.threadNotLoaded'))
      return Promise.resolve()
    }
    const plan = buildBatch(trimmed)
    if (plan == null) {
      return Promise.resolve()
    }
    if (pendingMessageRef.current?.unknownOutcome) {
      if (ownsSubmission(pendingMessageRef.current.idempotencyKey)
        || partsKey(localDraft) === partsKey(pendingMessageRef.current.localDraft)) {
        return retryPendingMessage()
      }
      setActionError(t('ai.runtime.action.operationPending'))
      return Promise.resolve()
    }
    setActionError(null)
    setConflict(null)

    const boundPending: BoundPendingMessage = {
      threadId,
      turnRequest: plan.turnRequest,
      idempotencyKey: plan.idempotencyKey,
      targetDraft: plan.targetDraft,
      localDraft,
      unknownOutcome: false,
    }
    try {
      saveBoundPendingMessage(userId, threadId, boundPending)
    } catch {
      setActionError(t('ai.runtime.action.storageFailed'))
      return Promise.resolve()
    }
    setPendingMessage(boundPending)
    clearSubmittedParts(boundPending.idempotencyKey)

    return executePendingMessage(boundPending)
  }

  function retryPendingMessage(): Promise<void> {
    if (isCurrentBindingInFlight()) {
      return Promise.resolve()
    }
    const pending = pendingMessageRef.current ?? (threadId ? loadBoundPendingMessage(userId, threadId) : null)
    if (pending == null) {
      return Promise.resolve()
    }
    setActionError(null)
    setConflict(null)
    const retryingPending: BoundPendingMessage = {
      ...pending,
      unknownOutcome: false,
    }
    try {
      saveBoundPendingMessage(userId, threadId, retryingPending)
    } catch {
      setActionError(t('ai.runtime.action.storageFailed'))
      return Promise.resolve()
    }
    setPendingMessage(retryingPending)

    return executePendingMessage(retryingPending)
  }

  function abandonPendingMessage(): void {
    if (isCurrentBindingInFlight()) {
      return
    }
    const current = pendingMessageRef.current
    if (current == null) {
      return
    }
    const success = clearBoundPendingMessage(userId, threadId, current.idempotencyKey)
    if (!success) {
      setActionError(t('ai.runtime.action.storageClearFailed'))
      return
    }
    setPendingMessage(null)
    setActionError(t('ai.runtime.action.abandonedPendingNotice'))
    setConflict(null)
  }

  /** 在持久的 Thread snapshot 加载完成前，拦截 mailbox 操作。 */
  function requireBoundThread(actionKey: TranslationKey): boolean {
    if (bound) {
      return true
    }
    setActionError(t('ai.runtime.action.threadNotLoaded', { action: t(actionKey) }))
    return false
  }

  const {
    stopThread,
    stopPending,
    stopPhase,
    stopReplayPending,
    stopBlocksInput,
  } = useThreadStopOperation({
    userId,
    threadId,
    thread: thread ?? null,
    activeTurnId: projection.snapshotQuery.data?.activeTurnId ?? (thread?.status === 'EXIT_PENDING'
      ? projection.unconfirmedExecutions.find(({ kind }) => kind === 'LOCAL_TURN')?.turnId ?? undefined
      : undefined),
    snapshotSyncError: snapshotQuery.error ?? projection.messagesError,
    bindingEpochRef,
    isStillBound,
    setActionError,
    setConflict: () => setConflict(null),
    requireBoundThread,
    reportMutationError,
    applyStopReceipts,
    discardPendingMessage: () => {
      const cleared = pendingMessageRef.current
      if (cleared != null) {
        clearBoundPendingMessage(userId, threadId, cleared.idempotencyKey)
        setPendingMessage(null)
      }
    },
  })

  const compactionIdle = thread?.status === 'IDLE' && !snapshotQuery.data?.activeTurnId
    && projection.unconfirmedExecutions.length === 0 && !stopBlocksInput
    && inFlightSubmissions === 0 && pendingMessage == null

  function compactThread(): Promise<void> {
    if (!thread || !requireBoundThread('ai.runtime.action.compactFailed')) {
      return Promise.resolve()
    }
    if (thread.parentThreadId != null || !compactionIdle) {
      setActionError(t('ai.runtime.action.compactUnavailable'))
      return Promise.resolve()
    }
    const operationThreadId = threadId
    const operationEpoch = bindingEpochRef.current
    const operationBindingKey = `${operationThreadId}:${operationEpoch}`
    if (compactInFlightBindingsRef.current.has(operationBindingKey)) {
      return Promise.resolve()
    }
    compactInFlightBindingsRef.current.add(operationBindingKey)
    setCompactInFlightCount((count) => count + 1)
    setActionError(null)
    setConflict(null)

    return compactMutation
      .mutateAsync({
        operationThreadId,
        expectedHeadEntryId: thread.headEntryId,
      })
      .then(async () => {
        if (isStillBound(operationThreadId, operationEpoch)) {
          setConflict(null)
        }
        await requestThreadSnapshotRefresh(queryClient, applicationEvents, operationThreadId)
        await queryClient.invalidateQueries({
          queryKey: queryKeys.threads.compactionAvailability(operationThreadId),
        })
      })
      .catch((error: unknown) => {
        if (isStillBound(operationThreadId, operationEpoch)) {
          reportMutationError(error, 'ai.runtime.action.compactFailed', operationThreadId)
        }
      })
      .finally(() => {
        compactInFlightBindingsRef.current.delete(operationBindingKey)
        if (isStillBound(operationThreadId, operationEpoch)) {
          setCompactInFlightCount((count) => Math.max(0, count - 1))
        }
      })
  }

  return {
    ...projection,
    messagesLoading: snapshotQuery.isLoading,
    messagesError: snapshotQuery.error ?? projection.messagesError,
    draft: draftRecord.draft,
    draftRestoreError: draftRecord.draftRestoreError,
    retryDraftRestore: draftRecord.retryDraftRestore,
    queuedCommands,
    // 重叠提交通过本地计数保持 pending 准确，而不是仅依赖 mutation observer。
    pending: inFlightSubmissions > 0,
    // Thread 必须先加载完成才能接受消息。
    disabled: !bound,
    actionError,
    dismissActionError: () => setActionError(null),
    conflict,
    dismissConflict: () => setConflict(null),
    setDraft,
    submitMessage,
    stopThread,
    compactThread,
    compactPending: compactInFlightCount > 0,
    compactionIdle,
    stopPending,
    stopPhase,
    stopBlocksInput,
    // 等待精确重试的含混 Stop 操作会阻塞面板切换。
    stopReplayPending,
    replayPending,
    pendingMessage,
    retryPendingMessage,
    abandonPendingMessage,
  }
}
