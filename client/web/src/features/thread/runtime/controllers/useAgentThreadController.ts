import { consumeSubmittedDraft } from '@/features/thread/runtime/state/thread-draft-store'
import { useCallback, useLayoutEffect, useRef, useState } from 'react'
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
  retryBoundPendingMessage,
  saveBoundPendingMessage,
  type BoundPendingMessage,
} from '@/features/thread/runtime/state/pending-request-store'
import type { CommandBatchPlan } from '@/features/thread/thread-commands-plan'
import {
  hasMessageContent,
  partsKey,
  slashQueryOf,
  trimMessageParts,
  type ComposerPart,
} from '@/features/thread/composer/composer-parts'
import { isConflictError, isConflictReason, isDefiniteWriteFailure, PageAccountAbortError } from '@/shared/api/client'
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
const settlementListeners = new Set<(userId: string, threadId: string, key: string, success: boolean) => void>()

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
  const [conflict, setConflict] = useState<(ConflictPresentation & { retryMessageKey?: string }) | null>(null)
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
  const [pendingMessage, renderPendingMessage] = useState<BoundPendingMessage | null>(null)
  const pendingMessageRef = useRef<BoundPendingMessage | null>(null)
  const discardedNoticeRef = useRef<Set<string>>(new Set())
  const revision = useRef(0)
  const setPendingMessage = useCallback((next: BoundPendingMessage | null) => {
    revision.current++
    pendingMessageRef.current = next
    renderPendingMessage(next)
  }, [])
  const replayPending = pendingMessage != null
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
    draftRevisionRef,
    setDraft,
    clearSubmittedParts,
    ownsSubmission,
    acceptSubmission,
    restorePendingDraft,
    applyStopReceipts,
  } = draftRecord

  useLayoutEffect(() => {
    setPendingMessage(null)
    setInFlightSubmissions(0)
    setCompactInFlightCount(0)
    setActionError(null)
    setConflict(null)
    let active = true
    const token = revision.current
    if (threadId && userId) {
      const noticeKey = JSON.stringify([userId, threadId])
      void loadBoundPendingMessage(userId, threadId).then(({ pending, discardedInvalid }) => {
        // 旧 effect 清理了不兼容记录但已失效时，把唯一提示留给当前/后续同绑定活跃 effect 消费一次。
        if (discardedInvalid) discardedNoticeRef.current.add(noticeKey)
        if (active && revision.current === token) {
          setPendingMessage(pending)
          if (discardedNoticeRef.current.delete(noticeKey)) {
            setActionError(translate('ai.runtime.action.pendingDiscardedCheckHistory'))
          }
        }
      }, () => {
        if (active && revision.current === token) setActionError(translate('ai.runtime.action.pendingStorageFailed'))
      })
    }
    return () => {
      active = false
      bindingEpochRef.current++
    }
  }, [threadId, userId, setPendingMessage])

  useLayoutEffect(() => {
    function settled(owner: string, target: string, key: string, success: boolean) {
      if (owner !== userId || target !== threadId) {
        return
      }
      // 同页其他面板的 pending 本地状态可能未同步，是否清空草稿只按草稿自身归属判定。
      if (success) acceptSubmission(key)
      if (pendingMessageRef.current?.idempotencyKey === key) {
        if (success) setConflict(null)
        setPendingMessage(null)
      }
    }
    settlementListeners.add(settled)
    return () => { settlementListeners.delete(settled) }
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
  function reportMutationError(
    error: unknown,
    fallbackKey: TranslationKey,
    targetThreadId = threadId,
    retryMessageKey?: string,
  ) {
    if (error instanceof PageAccountAbortError) return
    if (isConflictError(error)) {
      const presented = presentConflict(error)
      if (presented != null) {
        setConflict({ ...localizeConflictPresentation(error, presented), retryMessageKey })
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

  function notifySettlement(key: string, success: boolean) {
    for (const settle of settlementListeners) settle(userId, threadId, key, success)
  }

  async function executePendingMessage(initial: BoundPendingMessage, retry = false): Promise<void> {
    const epoch = bindingEpochRef.current
    const binding = `${threadId}:${epoch}`
    const current = () => isStillBound(threadId, epoch)
    const draftRevision = draftRevisionRef.current
    const draft = draftRef.current
    const key = initial.idempotencyKey
    revision.current++
    inFlightBindingsRef.current.add(binding)
    setInFlightSubmissions((count) => count + 1)
    setActionError(null)
    setConflict(null)
    try {
      let attempt: number | undefined
      try {
        const claimed = retry
          ? await retryBoundPendingMessage(userId, threadId, key)
          : await saveBoundPendingMessage(userId, threadId, initial)
        if (claimed.discardedInvalid) {
          if (current()) {
            setPendingMessage(null)
            setActionError(t('ai.runtime.action.pendingDiscardedCheckHistory'))
          }
          return
        }
        attempt = claimed.attempt
        if (attempt === undefined) {
          const { pending: stored, discardedInvalid } = await loadBoundPendingMessage(userId, threadId)
          if (current()) {
            setPendingMessage(stored)
            setActionError(t(discardedInvalid
              ? 'ai.runtime.action.pendingDiscardedCheckHistory'
              : stored ? 'ai.runtime.action.operationPending' : 'ai.runtime.action.pendingChanged'))
          }
          return
        }
      } catch {
        if (current()) setActionError(t('ai.runtime.action.storageFailed'))
        return
      }
      if (!current()) {
        if (!retry) await discard(initial, epoch, false, attempt)
        return
      }
      const pending = { ...initial, unknownOutcome: false }
      setPendingMessage(pending)
      if (!retry && draftRevisionRef.current === draftRevision && draftRef.current === draft) {
        clearSubmittedParts(key)
      }
      try {
        await harnessService.sendThreadTurn(threadId, pending.turnRequest, key)
      } catch (error) {
        // 重试未发出不能证明原请求未被接纳。
        const definite = isDefiniteWriteFailure(error, retry)
        if (!current()) void requestThreadSnapshotRefresh(queryClient, applicationEvents, threadId)
        let removed = false
        let retained = false
        let discardedInvalid = false
        try {
          if (definite) {
            const cleared = await clearBoundPendingMessage(userId, threadId, key, attempt)
            removed = cleared.removed
            discardedInvalid = cleared.discardedInvalid
          }
          if (!removed && !discardedInvalid) {
            const loaded = await loadBoundPendingMessage(userId, threadId)
            discardedInvalid = loaded.discardedInvalid
            retained = loaded.pending?.idempotencyKey === key
          }
        } catch {
          if (current() && pendingMessageRef.current?.idempotencyKey === key) {
            setPendingMessage({ ...pending, unknownOutcome: true })
            setActionError(t(definite ? 'ai.runtime.action.storageClearFailed' : 'ai.runtime.action.pendingStorageFailed'))
          }
          await restorePendingDraft(userId, threadId, epoch, pending, false)
          return
        }
        if (discardedInvalid) {
          // 清到的是不兼容记录而非已核实的原请求：结果仍未知，恢复草稿并保留检查历史的明确提示。
          notifySettlement(key, false)
          if (current()) {
            setPendingMessage(null)
            setActionError(t('ai.runtime.action.pendingDiscardedCheckHistory'))
          }
          await restorePendingDraft(userId, threadId, epoch, pending, false)
          return
        }
        if (current() && pendingMessageRef.current?.idempotencyKey === key) {
          if (removed || retained) {
            reportMutationError(error, 'ai.runtime.action.sendFailed', threadId, retained ? key : undefined)
          }
          setPendingMessage(retained ? { ...pending, unknownOutcome: true } : null)
        }
        if (removed) notifySettlement(key, false)
        if (removed || retained) await restorePendingDraft(userId, threadId, epoch, pending, removed)
        return
      }
      try {
        await consumeSubmittedDraft(userId, threadId, key)
      } catch {
        if (current()) setActionError(t('ai.runtime.action.draftSaveFailed'))
      }
      await discard(pending, epoch, true)
      await requestThreadSnapshotRefresh(queryClient, applicationEvents, threadId)
    } finally {
      inFlightBindingsRef.current.delete(binding)
      if (current()) setInFlightSubmissions((count) => Math.max(0, count - 1))
    }
  }

  async function discard(pending: BoundPendingMessage, epoch: number, success: boolean, attempt?: number) {
    const key = pending.idempotencyKey
    try {
      const outcome = await clearBoundPendingMessage(userId, threadId, key, attempt)
      if (outcome.discardedInvalid) {
        notifySettlement(key, false)
        if (isStillBound(threadId, epoch)) {
          setPendingMessage(null)
          setActionError(t('ai.runtime.action.pendingDiscardedCheckHistory'))
        }
        return false
      }
      const { removed } = outcome
      if (removed || attempt === undefined) notifySettlement(key, success)
      return removed
    } catch {
      if (isStillBound(threadId, epoch) && pendingMessageRef.current?.idempotencyKey === key) {
        setPendingMessage({ ...pending, unknownOutcome: true })
        setActionError(t('ai.runtime.action.storageClearFailed'))
      }
      return false
    }
  }

  function submitMessage(payloadParts?: ComposerPart[], localDraftParts?: ComposerPart[]): Promise<void> {
    if (isCurrentBindingInFlight()) {
      return Promise.resolve()
    }
    // 只裁剪请求正文。恢复稿须保留前导空白，否则路径可能变成斜杠命令。
    const parts = payloadParts ?? draftRef.current
    const trimmed = trimMessageParts(parts)
    const localDraft = localDraftParts ?? draftRef.current
    if (!hasMessageContent(trimmed) || slashQueryOf(parts) != null || !thread) {
      return Promise.resolve()
    }
    if (!bound || buildBatch == null) {
      setActionError(t('ai.runtime.action.threadNotLoaded'))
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
    const plan = buildBatch(trimmed)
    if (!plan) return Promise.resolve()
    return executePendingMessage({ ...plan, localDraft, unknownOutcome: false })
  }

  async function retryPendingMessage(): Promise<void> {
    const pending = pendingMessageRef.current
    if (!pending || isCurrentBindingInFlight()) return
    await executePendingMessage(pending, true)
  }

  async function abandonPendingMessage(): Promise<void> {
    const pending = pendingMessageRef.current
    if (!pending || isCurrentBindingInFlight()) return
    const epoch = bindingEpochRef.current
    const binding = `${threadId}:${epoch}`
    inFlightBindingsRef.current.add(binding)
    try {
      if (await discard(pending, epoch, false) && isStillBound(threadId, epoch)) {
        setActionError(t('ai.runtime.action.abandonedPendingNotice'))
        setConflict(null)
      }
    } finally {
      inFlightBindingsRef.current.delete(binding)
    }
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
    activeControlId: projection.snapshotQuery.data?.activeControlId ?? (thread?.status === 'EXIT_PENDING'
      ? projection.unconfirmedExecutions.find(({ kind }) => kind === 'LOCAL_EXECUTION')?.controlId ?? undefined
      : undefined),
    snapshotSyncError: snapshotQuery.error ?? projection.messagesError,
    bindingEpochRef,
    isStillBound,
    setActionError,
    setConflict: () => setConflict(null),
    requireBoundThread,
    reportMutationError,
    applyStopReceipts,
    discardPendingMessage: pendingMessage
      ? () => discard(pendingMessage, bindingEpochRef.current, false)
      : undefined,
  })

  const compactionIdle = thread?.status === 'IDLE' && !snapshotQuery.data?.activeControlId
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
