import {
  useCallback,
  useEffect,
  useRef,
  useState,
} from 'react'
import { ApiError } from '@/shared/api/client'
import { useApplicationEvents } from '@/platform/app-events'
import type { ApplicationEventIdeUseAck } from '@/platform/app-events/manager'
import type { ApplicationEventConnectionIdentity } from '@/platform/app-events/protocol'
import { createUuid, isCanonicalUuid } from '@/shared/lib/uuid'
import {
  type IdePendingClaim,
  type IdeSessionLoadResult,
  type IdeSessionStorage,
} from '@/features/environment/ide/ide-session-state'
import {
  applyIdeMobileLayout,
  openIdeView,
} from '@/features/environment/ide/environment-ide-service'
import {
  buildOpenRequest,
  IdeProtocolError,
  isIdeProtocolError,
  validateOpenResponse,
} from '@/features/environment/ide/ide-contract'
import { compareDecimal } from '@/features/environment/ide/ide-decimal'
import { useIdeViewStore } from '@/features/environment/ide/useIdeViewStore'
import { useIdeOperationQueue } from '@/features/environment/ide/useIdeOperationQueue'
import { useIdePendingShellIntent } from '@/features/environment/ide/useIdePendingShellIntent'
import { useIdeCloseCommands } from '@/features/environment/ide/useIdeCloseCommands'
import { useIdeTerminalCommands } from '@/features/environment/ide/useIdeTerminalCommands'
import { useIdeDirectoryCommand } from '@/features/environment/ide/useIdeDirectoryCommand'
import {
  useIdeSessionWriter,
  useIdeUsageProof,
} from '@/features/environment/ide/useIdeUsageProof'
import {
  isBoundToConnection,
  retainAvailableViews,
  type IdeViewState,
  type IdeViewTiming,
} from '@/features/environment/ide/ide-view-state'
import { useIdeSessionRenewal } from '@/features/environment/ide/useIdeSessionRenewal'
import {
  failureStatus,
  ideFailureReason,
  isUnknownIdeFailure,
  safeIdeError,
} from '@/features/environment/ide/ide-failure'
import {
  isIdeBrowserSessionReady,
  type IdeBrowserSessionState,
} from '@/features/environment/ide/ide-browser-session'

export const DEFAULT_WORKBENCH_READY_TIMEOUT_MS = 30_000

export interface UseIdeClaimReconciliationOptions {
  userId: string
  chatSpaceId: string
  storage?: IdeSessionStorage
  initial: IdeSessionLoadResult
  session: IdeBrowserSessionState
  getEnvironmentMap: () => Map<string, { ready: boolean }>
  onStorageStatusChange: (unavailable: boolean) => void
  workbenchReadyTimeoutMs?: number
  onTimingMetric?: (metric: IdeViewTiming & { environmentId: string; viewId: string }) => void
}

interface ReconcileOptions {
  allowRebind: boolean
}

function monotonicNow(): number {
  return performance.now()
}

/**
 * 跨连接迁徙待确认意图：
 * - 无 `intentRevision` 的 `create` / `resume` 确定从未发出 PUT，保留原 `action`、`viewId`、`claimId`
 *   及目标参数，仅更新为新连接的 `eventNodeId` / `connectionId` 重新登记 ACK；
 * - 已持久化 `intentRevision` 的 `create` / `resume`（可能已发出 PUT）以及任意 `recover`
 *   一律转为新连接下的只读 `recover`，绝不自动重放或降级。
 */
function convertPendingForConnection(
  pending: IdePendingClaim,
  view: IdeViewState,
  identity: Pick<ApplicationEventConnectionIdentity, 'eventNodeId' | 'connectionId'>,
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

function toRecoverPending(
  pending: IdePendingClaim,
  view: IdeViewState,
  identity: Pick<ApplicationEventConnectionIdentity, 'eventNodeId' | 'connectionId'>,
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
 * IDE 视图恢复与绑定状态机。
 *
 * <p>热路径仅需单次阻塞 WS ACK（`ide-use` -> `ide-use-accepted` 写入 `intentRevision`）
 * 与单次 `PUT /views/{viewId}`，不再前置 GET；尚未持久化 `intentRevision` 的 `create` /
 * `resume` 跨连接保留原操作与 `claimId` 重新登记 ACK，已持久化 `intentRevision` 或已处于
 * `recover` 则在新连接转入只读 `recover`，已知原视图只发 `resume`，绝不自动创建替代窗口。
 */
export function useIdeClaimReconciliation({
  userId,
  chatSpaceId,
  storage,
  initial,
  session,
  getEnvironmentMap,
  onStorageStatusChange,
  workbenchReadyTimeoutMs = DEFAULT_WORKBENCH_READY_TIMEOUT_MS,
  onTimingMetric,
}: UseIdeClaimReconciliationOptions) {
  const events = useApplicationEvents()
  const [identity, setIdentity] = useState<ApplicationEventConnectionIdentity | null>(
    () => events.getIdentity(),
  )

  const identityRef = useRef(identity)
  const mountedRef = useRef(false)
  const pageSuspendedRef = useRef(false)
  const sessionRef = useRef(session)
  const lastSessionStatusRef = useRef(session.status)
  const lastIdentityRef = useRef<string | null>(null)
  const lastEnvironmentReadyRef = useRef(new Map<string, boolean>())
  const actionsRef = useRef<{
    reconcileAll: () => void
    withdrawUsage: () => void
    restoreUsage: () => void
  } | null>(null)

  const { views, viewsRef, commitViews, updateView, startAttempt } =
    useIdeViewStore(mountedRef, initial)

  const mountedViews = useRef(new Set<string>())
  const timingRef = useRef(new Map<string, IdeViewTiming>())
  const workbenchTimersRef = useRef(new Map<string, ReturnType<typeof setTimeout>>())
  const releaseRetries = useRef(new Map<string, { timer?: ReturnType<typeof setTimeout>; delay: number }>())

  const clearReleaseRetries = useCallback(() => {
    for (const { timer } of releaseRetries.current.values()) clearTimeout(timer)
    releaseRetries.current.clear()
  }, [])

  function stopReleaseRetry(viewId: string) {
    clearTimeout(releaseRetries.current.get(viewId)?.timer)
    releaseRetries.current.delete(viewId)
  }

  function scheduleReleaseRetry(viewId: string, attempt: number) {
    const previous = releaseRetries.current.get(viewId)
    if (previous?.timer != null || !canRun(viewId)) return
    const delay = previous == null ? 500 : Math.min(previous.delay * 2, 8000)
    const timer = setTimeout(() => {
      releaseRetries.current.set(viewId, { delay })
      reconcile(viewId, 'retry', { allowRebind: true }, attempt)
    }, delay)
    releaseRetries.current.set(viewId, { timer, delay })
  }
  const onTimingMetricRef = useRef(onTimingMetric)
  // eslint-disable-next-line react-hooks/refs -- 渲染期同步回调镜像
  onTimingMetricRef.current = onTimingMetric

  function clearWorkbenchTimeout(viewId: string): void {
    const timer = workbenchTimersRef.current.get(viewId)
    if (timer !== undefined) {
      clearTimeout(timer)
      workbenchTimersRef.current.delete(viewId)
    }
  }

  function clearAllWorkbenchTimeouts(): void {
    for (const timer of workbenchTimersRef.current.values()) {
      clearTimeout(timer)
    }
    workbenchTimersRef.current.clear()
  }

  function armWorkbenchTimeout(viewId: string, attempt: number, entryUrl: string): void {
    clearWorkbenchTimeout(viewId)
    const timer = setTimeout(() => {
      workbenchTimersRef.current.delete(viewId)
      if (!mountedRef.current) {
        return
      }
      const current = viewsRef.current[viewId]
      if (
        current == null
        || current.attempt !== attempt
        || current.status !== 'ready'
        || current.entryUrl !== entryUrl
        || current.workbenchReady
      ) {
        return
      }
      updateView(viewId, attempt, { workbenchError: 'workbench-timeout' })
    }, workbenchReadyTimeoutMs)
    workbenchTimersRef.current.set(viewId, timer)
  }

  function getView(viewId: string): IdeViewState | undefined {
    return viewsRef.current[viewId]
  }

  function startViewAttempt(seed: Omit<IdeViewState, 'attempt'>): number {
    return startAttempt(seed.viewId, seed)
  }

  const { runExclusive, invalidateOperations } = useIdeOperationQueue(identityRef, mountedRef)
  const {
    remember: rememberPendingShellIntent,
    take: takePendingShellIntent,
  } = useIdePendingShellIntent()
  const { writeSession } = useIdeSessionWriter({
    userId,
    chatSpaceId,
    storage,
    sessionRef,
    viewsRef,
    mountedRef,
    preserveSession: initial.recoveryError,
    onStorageStatusChange,
  })
  const {
    registerUsageNow,
    registerUsageQuiet,
    usageOverride,
    withdrawUsage: withdrawUsageProof,
  } = useIdeUsageProof({
    identityRef,
    sessionRef,
    viewsRef,
    sessionReady,
    isPageSuspended: () => pageSuspendedRef.current,
    setPageSuspended: (suspended) => {
      pageSuspendedRef.current = suspended
    },
    registerUsage: (usage) => events.registerUsage(usage),
  })
  const {
    probeViewSession,
    reprobeActiveViews,
    retryUnavailableViewsForEnvironment,
    clearViewSessionTimer,
    clearAllSessionTimers,
  } = useIdeSessionRenewal({
    viewsRef,
    mountedRef,
    sessionReady,
    updateView,
    onBindingConflict: (viewId) => {
      clearWorkbenchTimeout(viewId)
      reconcile(viewId, 'restore')
    },
    onProbeFailureOrStopped: (viewId) => {
      clearWorkbenchTimeout(viewId)
    },
    onAuthorizationRevoked: (viewId) => {
      releaseFrame(viewId)
      const current = getView(viewId)
      if (current == null) {
        return
      }
      updateView(viewId, current.attempt, {
        status: 'error',
        errorMessage: 'CHAT_SPACE_ACCESS_REVOKED',
        entryUrl: undefined,
        entryExpiresAt: undefined,
        iframeLoaded: false,
        workbenchReady: false,
        workbenchError: undefined,
        cookieStatus: 'idle',
        sessionExpiresAt: undefined,
        pending: undefined,
        closeInFlight: false,
      })
      writeSession()
      registerUsageQuiet()
    },
  })
  const { closeView: closeEnvironmentRaw, dismissCloseError } = useIdeCloseCommands({
    viewsRef,
    sessionRef,
    updateView,
    commitViews,
    forgetView: (_daemonInstanceId, viewId) => {
      clearWorkbenchTimeout(viewId)
      clearViewSessionTimer(viewId)
      timingRef.current.delete(viewId)
    },
    writeSession,
    registerUsageNow,
    registerUsageQuiet,
  })
  const closeEnvironment: typeof closeEnvironmentRaw = async (viewId, discard) => {
    const result = await closeEnvironmentRaw(viewId, discard)
    if (result.ok) {
      stopReleaseRetry(viewId)
      clearWorkbenchTimeout(viewId)
      clearViewSessionTimer(viewId)
      timingRef.current.delete(viewId)
    }
    return result
  }
  const { setPendingShell, maybeRunPendingShell } = useIdeTerminalCommands({
    viewsRef,
    sessionRef,
    identityRef,
    updateView,
    registerUsageNow,
    rememberPendingShellIntent,
  })
  const { changeDirectory } = useIdeDirectoryCommand({
    viewsRef,
    sessionRef,
    identityRef,
    updateView,
    writeSession,
    registerUsageNow,
    reconcile,
  })

  // eslint-disable-next-line react-hooks/refs -- 渲染期同步镜像，供异步队列读取最新会话与连接身份
  identityRef.current = identity
  // eslint-disable-next-line react-hooks/refs -- 渲染期同步镜像，供异步队列读取最新会话与连接身份
  sessionRef.current = session

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      clearAllWorkbenchTimeouts()
      clearReleaseRetries()
    }
  }, [clearReleaseRetries])

  useEffect(() => events.subscribeIdentity(setIdentity), [events])

  function sessionReady(): boolean {
    return isIdeBrowserSessionReady(sessionRef.current.status)
  }

  function environmentReady(environmentId: string): boolean {
    const environment = getEnvironmentMap().get(environmentId)
    return environment?.ready === true
  }

  function canRun(viewId: string): boolean {
    const view = getView(viewId)
    return view != null && mountedViews.current.has(viewId) && sessionReady() && identityRef.current != null
      && !pageSuspendedRef.current && environmentReady(view.environmentId)
  }

  function setWaitingReady(
    viewId: string,
    attempt: number,
    reason: 'daemon' | 'environment' = 'environment',
  ): void {
    updateView(viewId, attempt, {
      status: 'waiting-ready',
      waitingReason: reason,
      errorMessage: undefined,
    })
  }

  function preparePending(
    attempt: number,
    pending: IdePendingClaim,
  ): boolean {
    const current = viewsRef.current[pending.viewId]
    if (current == null || current.attempt !== attempt) {
      return false
    }
    const nextDaemon = pending.action === 'resume' || pending.action === 'recover'
      ? (pending.expectedDaemonInstanceId ?? current.daemonInstanceId)
      : current.daemonInstanceId
    const nextEpoch = pending.action === 'resume' || pending.action === 'recover'
      ? (pending.expectedBindingEpoch ?? current.bindingEpoch)
      : current.bindingEpoch
    const nextDirectory = pending.action === 'create' && pending.directory != null
      ? pending.directory
      : current.directory
    const next = updateView(pending.viewId, attempt, {
      mode: pending.action,
      claimId: pending.claimId,
      pending,
      status: 'binding',
      ...(nextDaemon == null ? {} : { daemonInstanceId: nextDaemon }),
      ...(nextEpoch == null ? {} : { bindingEpoch: nextEpoch }),
      ...(nextDirectory == null ? {} : { directory: nextDirectory }),
      errorMessage: undefined,
    })
    if (next == null) {
      return false
    }
    const saved = writeSession()
    if (!saved) {
      updateView(pending.viewId, attempt, {
        status: 'error',
        errorMessage: 'storageUnavailable',
      })
      return false
    }
    return true
  }

  function persistIntentRevision(
    attempt: number,
    pending: IdePendingClaim,
    ack: ApplicationEventIdeUseAck,
  ): IdePendingClaim | null {
    const matched = ack.intents.find(
      (item) => item.viewId === pending.viewId && item.claimId === pending.claimId,
    )
    if (matched == null || compareDecimal(matched.intentRevision, ack.revision) > 0) {
      throw new IdeProtocolError('Invalid IDE ACK intents')
    }
    const nextPending: IdePendingClaim = {
      ...pending,
      intentRevision: matched.intentRevision,
    }
    if (updateView(pending.viewId, attempt, { pending: nextPending }) == null) {
      return null
    }
    if (!writeSession()) {
      updateView(pending.viewId, attempt, {
        status: 'error',
        errorMessage: 'storageUnavailable',
      })
      return null
    }
    return nextPending
  }

  function convertStalePendingForIdentity(
    identitySnapshot: ApplicationEventConnectionIdentity,
  ): void {
    let changed = false
    const nextViews: Record<string, IdeViewState> = { ...viewsRef.current }
    for (const [viewId, view] of Object.entries(nextViews)) {
      if (view.pending == null) {
        continue
      }
      if (
        view.pending.eventNodeId !== identitySnapshot.eventNodeId
        || view.pending.connectionId !== identitySnapshot.connectionId
      ) {
        const converted = convertPendingForConnection(view.pending, view, identitySnapshot)
        nextViews[viewId] = {
          ...view,
          mode: converted.action,
          claimId: converted.claimId,
          pending: converted,
          status: view.status === 'ready' ? 'reconciling' : view.status,
          errorMessage: undefined,
        }
        changed = true
      }
    }
    if (changed) {
      commitViews(nextViews)
      writeSession()
    }
  }

  async function settleFailure(
    viewId: string,
    attempt: number,
    error: unknown,
    kind: 'ack' | 'open',
    pending: IdePendingClaim,
    requestIdentity: Pick<ApplicationEventConnectionIdentity, 'eventNodeId' | 'connectionId'>,
    options: ReconcileOptions,
  ): Promise<void> {
    if (!mountedRef.current) {
      return
    }
    const current = getView(viewId)
    if (current == null || current.attempt !== attempt) {
      return
    }
    if (isIdeProtocolError(error)) {
      const keepPending = pending.intentRevision != null || pending.action === 'recover'
      updateView(viewId, attempt, {
        status: 'error',
        pending: keepPending ? pending : undefined,
        errorMessage: error.message,
        closeInFlight: false,
      })
      writeSession()
      return
    }
    const reason = ideFailureReason(error)
    const waitingRelease = kind === 'open' && pending.action === 'resume'
      && error instanceof ApiError && error.status === 409 && reason === 'VIEW_IN_USE'
    const appliedIdentity = events.getIdentity()
    if (!waitingRelease && (
      appliedIdentity == null
      || appliedIdentity.eventNodeId !== requestIdentity.eventNodeId
      || appliedIdentity.connectionId !== requestIdentity.connectionId
    )) {
      const nextPending = appliedIdentity == null
        ? pending
        : convertPendingForConnection(pending, current, appliedIdentity)
      updateView(viewId, attempt, {
        status: appliedIdentity == null ? 'waiting-ready' : 'reconciling',
        mode: nextPending.action,
        claimId: nextPending.claimId,
        pending: nextPending,
        errorMessage: undefined,
      })
      writeSession()
      if (
        appliedIdentity != null
        && identityRef.current?.connectionId === appliedIdentity.connectionId
        && sessionReady()
        && !pageSuspendedRef.current
      ) {
        reconcile(viewId, 'connection')
      }
      return
    }
    if (!waitingRelease) stopReleaseRetry(viewId)
    if (waitingRelease) {
      clearWorkbenchTimeout(viewId)
      clearViewSessionTimer(viewId)
      updateView(viewId, attempt, {
        status: 'waiting-release',
        mode: 'resume',
        pending: undefined,
        errorMessage: undefined,
        entryUrl: undefined,
        entryExpiresAt: undefined,
        iframeLoaded: false,
        workbenchReady: false,
        workbenchError: undefined,
        cookieStatus: 'idle',
        sessionExpiresAt: undefined,
        closeInFlight: false,
      })
      writeSession()
      registerUsageQuiet()
      scheduleReleaseRetry(viewId, attempt)
      return
    }
    if (reason === 'DAEMON_NOT_READY') {
      setWaitingReady(viewId, attempt, 'daemon')
      writeSession()
      registerUsageQuiet()
      return
    }
    const gone = reason === 'VIEW_GONE'
    if (gone || reason === 'VIEW_OWNED_BY_OTHER_SESSION') {
      clearWorkbenchTimeout(viewId)
      clearViewSessionTimer(viewId)
      updateView(viewId, attempt, {
        status: gone ? 'gone' : 'detached',
        errorMessage: undefined,
        entryUrl: undefined,
        entryExpiresAt: undefined,
        iframeLoaded: false,
        workbenchReady: false,
        workbenchError: undefined,
        cookieStatus: 'idle',
        sessionExpiresAt: undefined,
        pending: undefined,
        closeInFlight: false,
      })
      writeSession()
      registerUsageQuiet()
      return
    }
    // An unclassified HTTP 404 can come from routing, not from the authoritative view.
    const unclassified404 = kind === 'open' && error instanceof ApiError && error.status === 404 && error.reason == null
    const unknown = unclassified404 || isUnknownIdeFailure(error)
    if (kind === 'open' && (reason === 'STALE_BINDING' || unknown) && options.allowRebind) {
      if (
        reason !== 'STALE_BINDING'
        && reason !== 'IDE_OUTCOME_UNKNOWN'
        && pending.intentRevision != null
      ) {
        updateView(viewId, attempt, { status: 'reconciling', errorMessage: undefined })
        await executePending(attempt, pending, { allowRebind: false })
        return
      }
      const recoverPending = toRecoverPending(pending, current, requestIdentity)
      updateView(viewId, attempt, {
        status: 'reconciling',
        mode: 'recover',
        claimId: recoverPending.claimId,
        pending: recoverPending,
        errorMessage: undefined,
      })
      await executePending(attempt, recoverPending, { allowRebind: false })
      return
    }
    const clearPending = reason === 'CLAIM_CONFLICT' || reason === 'IDE_CAPACITY_EXCEEDED'
    const preservedPending = clearPending
      ? undefined
      : (reason === 'STALE_BINDING' || reason === 'IDE_OUTCOME_UNKNOWN')
          ? toRecoverPending(pending, current, requestIdentity)
          : pending
    const mapped = reason === 'VIEW_IN_USE' ? { status: 'error' as const, message: reason } : failureStatus(error)
    const status = unknown || reason === 'STALE_BINDING' ? 'error' : mapped.status
    updateView(viewId, attempt, {
      status,
      ...(preservedPending == null
        ? { pending: undefined }
        : {
            mode: preservedPending.action,
            claimId: preservedPending.claimId,
            pending: preservedPending,
          }),
      errorMessage: mapped.message || (unknown ? safeIdeError(error) : undefined),
      closeInFlight: false,
    })
    writeSession()
    if (kind === 'open' && (status === 'detached' || status === 'gone' || status === 'error')) {
      registerUsageQuiet()
    }
    if (identityRef.current == null) {
      actionsRef.current?.reconcileAll()
    }
  }

  async function executePending(
    attempt: number,
    initialPending: IdePendingClaim,
    options: ReconcileOptions,
  ): Promise<void> {
    const viewId = initialPending.viewId
    const view = viewsRef.current[viewId]
    if (view == null || view.attempt !== attempt) {
      return
    }
    if (!canRun(viewId)) {
      setWaitingReady(viewId, attempt)
      return
    }
    const currentIdentity = identityRef.current
    const browserSessionId = sessionRef.current.browserSessionId
    if (currentIdentity == null || !sessionReady() || pageSuspendedRef.current) {
      setWaitingReady(viewId, attempt)
      return
    }
    const effectivePending = convertPendingForConnection(initialPending, view, currentIdentity)
    const ownerEnvironmentId = view.environmentId
    const existingTrace = timingRef.current.get(viewId)
    const traceStart = existingTrace?.claimId === effectivePending.claimId
      ? existingTrace.t0
      : existingTrace?.t1 === undefined && existingTrace?.t2 === undefined && existingTrace != null
        ? existingTrace.t0
        : monotonicNow()
    let trace: IdeViewTiming = {
      action: effectivePending.action,
      claimId: effectivePending.claimId,
      t0: traceStart,
    }
    timingRef.current.set(viewId, trace)
    if (!preparePending(attempt, effectivePending)) {
      return
    }

    let pendingWithRevision = effectivePending
    if (pendingWithRevision.intentRevision == null) {
      let ack: ApplicationEventIdeUseAck
      try {
        ack = await registerUsageNow()
      } catch (error) {
        if (mountedRef.current) {
          await settleFailure(viewId, attempt, error, 'ack', effectivePending, currentIdentity, options)
        }
        return
      }
      if (!mountedRef.current) {
        return
      }
      const appliedIdentity = events.getIdentity()
      const latest = viewsRef.current[viewId]
      if (latest == null || latest.attempt !== attempt) {
        return
      }
      if (
        appliedIdentity == null
        || appliedIdentity.eventNodeId !== currentIdentity.eventNodeId
        || appliedIdentity.connectionId !== currentIdentity.connectionId
        || sessionRef.current.browserSessionId !== browserSessionId
        || !sessionReady()
        || pageSuspendedRef.current
      ) {
        const nextPending = appliedIdentity == null
          ? effectivePending
          : convertPendingForConnection(effectivePending, latest, appliedIdentity)
        updateView(viewId, attempt, {
          status: appliedIdentity == null ? 'waiting-ready' : 'reconciling',
          mode: nextPending.action,
          claimId: nextPending.claimId,
          pending: nextPending,
          errorMessage: undefined,
        })
        writeSession()
        if (
          appliedIdentity != null
          && identityRef.current?.connectionId === appliedIdentity.connectionId
          && sessionReady()
          && !pageSuspendedRef.current
        ) {
          reconcile(viewId, 'connection')
        }
        return
      }
      try {
        const persisted = persistIntentRevision(attempt, effectivePending, ack)
        if (persisted == null) {
          return
        }
        pendingWithRevision = persisted
        trace = {
          ...trace,
          t1: ack.acceptedAt,
          t1MinusT0Ms: Math.max(0, Math.round(ack.acceptedAt - trace.t0)),
        }
        timingRef.current.set(viewId, trace)
      } catch (error) {
        if (mountedRef.current) {
          await settleFailure(viewId, attempt, error, 'ack', effectivePending, currentIdentity, options)
        }
        return
      }
    }

    let request: ReturnType<typeof buildOpenRequest>
    try {
      request = buildOpenRequest(pendingWithRevision, browserSessionId, view.chatSpaceId)
    } catch (error) {
      if (mountedRef.current) {
        await settleFailure(viewId, attempt, error, 'open', pendingWithRevision, currentIdentity, options)
      }
      return
    }

    try {
      const response = await openIdeView(ownerEnvironmentId, viewId, request)
      const confirmedAt = monotonicNow()
      if (!mountedRef.current) {
        return
      }
      const validated = validateOpenResponse(ownerEnvironmentId, viewId, request, response)
      const current = viewsRef.current[viewId]
      if (current == null || current.attempt !== attempt) {
        return
      }
      trace = {
        ...trace,
        bindingEpoch: validated.bindingEpoch,
        t2: confirmedAt,
        ...(trace.t1 == null ? {} : { t2MinusT1Ms: Math.max(0, Math.round(confirmedAt - trace.t1)) }),
      }
      timingRef.current.set(viewId, trace)
      const latestIdentity = events.getIdentity()
      if (
        latestIdentity == null
        || latestIdentity.eventNodeId !== request.eventNodeId
        || latestIdentity.connectionId !== request.connectionId
      ) {
        updateView(viewId, attempt, {
          status: latestIdentity == null ? 'waiting-ready' : 'reconciling',
          pending: undefined,
          daemonInstanceId: validated.daemonInstanceId,
          daemonPublicKey: validated.daemonPublicKey,
          p2p: validated.p2p,
          bindingEpoch: validated.bindingEpoch,
          directory: validated.directory,
          workspacePath: validated.workspacePath,
          errorMessage: undefined,
        })
        writeSession()
        if (
          latestIdentity != null
          && identityRef.current?.connectionId === latestIdentity.connectionId
          && sessionReady()
          && !pageSuspendedRef.current
        ) {
          reconcile(viewId, 'connection')
        }
        return
      }
      if (validated.requiresResume) {
        updateView(viewId, attempt, {
          status: 'reconciling',
          pending: undefined,
          daemonInstanceId: validated.daemonInstanceId,
          daemonPublicKey: validated.daemonPublicKey,
          p2p: validated.p2p,
          bindingEpoch: validated.bindingEpoch,
          directory: validated.directory,
          workspacePath: validated.workspacePath,
          errorMessage: undefined,
        })
        writeSession()
        await executePending(attempt, {
          action: 'resume',
          viewId,
          claimId: createUuid(),
          eventNodeId: request.eventNodeId,
          connectionId: request.connectionId,
          expectedDaemonInstanceId: validated.daemonInstanceId,
          expectedBindingEpoch: validated.bindingEpoch,
        }, options)
        return
      }
      stopReleaseRetry(viewId)
      const entryChanged = current.entryUrl !== validated.entryUrl
      if (entryChanged) {
        clearViewSessionTimer(viewId)
      }
      updateView(viewId, attempt, {
        status: 'ready',
        mode: request.action,
        claimId: validated.claimId,
        pending: undefined,
        viewId: validated.viewId,
        daemonInstanceId: validated.daemonInstanceId,
        daemonPublicKey: validated.daemonPublicKey,
        p2p: validated.p2p,
        bindingEpoch: validated.bindingEpoch,
        eventNodeId: request.eventNodeId,
        connectionId: request.connectionId,
        directory: validated.directory,
        workspacePath: validated.workspacePath,
        entryUrl: validated.entryUrl,
        entryExpiresAt: validated.entryExpiresAt,
        iframeLoaded: entryChanged ? false : current.iframeLoaded,
        workbenchReady: entryChanged ? false : current.workbenchReady,
        workbenchError: undefined,
        ...(entryChanged ? { cookieStatus: 'idle', sessionExpiresAt: undefined } : {}),
        timing: trace,
        errorMessage: undefined,
        closeError: undefined,
        closeInFlight: false,
      })
      writeSession()
      if ((entryChanged || !current.workbenchReady) && validated.entryUrl != null) {
        armWorkbenchTimeout(viewId, attempt, validated.entryUrl)
      }
      registerUsageQuiet(usageOverride(
        ownerEnvironmentId,
        viewId,
        validated.claimId,
        validated.bindingEpoch,
      ))
      maybeRunPendingShell(viewId)
    } catch (error) {
      if (mountedRef.current) {
        await settleFailure(viewId, attempt, error, 'open', pendingWithRevision, currentIdentity, options)
      }
    }
  }

  function ensureView(
    environmentId: string,
    viewId: string,
    newView?: { directory?: string },
  ): void {
    if (initial.recoveryError || !isCanonicalUuid(environmentId) || !isCanonicalUuid(viewId)) return
    const current = getView(viewId)
    if (current != null && current.environmentId !== environmentId) return
    const alreadyMounted = mountedViews.current.has(viewId)
    mountedViews.current.add(viewId)
    if (current == null || !alreadyMounted) {
      const claimId = current?.pending?.claimId ?? current?.claimId ?? createUuid()
      timingRef.current.set(viewId, {
        action: current?.pending?.action ?? current?.mode ?? 'create',
        claimId: isCanonicalUuid(claimId) ? claimId : createUuid(),
        t0: monotonicNow(),
      })
    }
    if (current == null) {
      startAttempt(viewId, {
        environmentId,
        viewId,
        chatSpaceId,
        mode: 'create',
        status: newView == null ? 'detached' : 'waiting-ready',
        claimId: createUuid(),
        ...(newView?.directory == null ? {} : { directory: newView.directory }),
        iframeLoaded: false,
        workbenchReady: false,
        cookieStatus: 'idle',
        pendingShell: takePendingShellIntent(viewId),
      })
    }
    const view = getView(viewId)
    if (!alreadyMounted && view != null && view.status !== 'gone' && view.status !== 'detached') {
      if (canRun(viewId)) reconcile(viewId, 'focus')
      else if (view.status === 'reconciling') setWaitingReady(viewId, view.attempt)
    }
  }

  function releaseFrame(viewId: string): void {
    stopReleaseRetry(viewId)
    mountedViews.current.delete(viewId)
    clearWorkbenchTimeout(viewId)
    clearViewSessionTimer(viewId)
    timingRef.current.delete(viewId)
    const current = getView(viewId)
    if (current != null) {
      // The URL bootstraps a single document. The remote view remains claimable by ID.
      startViewAttempt({
        ...current,
        entryUrl: undefined,
        entryExpiresAt: undefined,
        iframeLoaded: false,
        workbenchReady: false,
        workbenchError: undefined,
        cookieStatus: 'idle',
        sessionExpiresAt: undefined,
      })
    }
  }

  async function reconcileNow(
    viewId: string,
    reason: 'focus' | 'connection' | 'restore' | 'queued' | 'read-stale' | 'outcome-unknown' | 'directory' | 'retry',
    options: ReconcileOptions = { allowRebind: true },
  ): Promise<void> {
    const view = getView(viewId)
    if (view == null) {
      return
    }
    if (!canRun(viewId)) {
      const attempt = startViewAttempt({
        ...view,
        status: 'waiting-ready',
        errorMessage: undefined,
      })
      setWaitingReady(viewId, attempt)
      return
    }
    const currentIdentity = identityRef.current
    if (currentIdentity == null) {
      const attempt = startViewAttempt({
        ...view,
        status: 'waiting-ready',
        errorMessage: undefined,
      })
      setWaitingReady(viewId, attempt)
      return
    }
    if (view.pending != null) {
      const nextPending = convertPendingForConnection(view.pending, view, currentIdentity)
      const attempt = startViewAttempt({
        ...view,
        mode: nextPending.action,
        status: 'reconciling',
        claimId: nextPending.claimId,
        pending: nextPending,
        errorMessage: undefined,
      })
      await executePending(attempt, nextPending, options)
      return
    }
    if (view.daemonInstanceId != null && view.bindingEpoch != null) {
      if (reason === 'focus' && isBoundToConnection(
        view,
        currentIdentity.eventNodeId,
        currentIdentity.connectionId,
      )) {
        registerUsageQuiet()
        maybeRunPendingShell(viewId)
        return
      }
      const claimId = createUuid()
      const resumePending: IdePendingClaim = {
        action: 'resume',
        viewId,
        claimId,
        eventNodeId: currentIdentity.eventNodeId,
        connectionId: currentIdentity.connectionId,
        expectedDaemonInstanceId: view.daemonInstanceId,
        expectedBindingEpoch: view.bindingEpoch,
      }
      const attempt = startViewAttempt({
        ...view,
        mode: 'resume',
        status: 'reconciling',
        claimId,
        pending: resumePending,
        errorMessage: undefined,
      })
      await executePending(attempt, resumePending, options)
      return
    }
    if (view.mode === 'create') {
      const claimId = isCanonicalUuid(view.claimId) ? view.claimId : createUuid()
      const createPending: IdePendingClaim = {
        action: 'create',
        viewId,
        claimId,
        eventNodeId: currentIdentity.eventNodeId,
        connectionId: currentIdentity.connectionId,
        ...(view.directory == null ? {} : { directory: view.directory }),
      }
      const attempt = startViewAttempt({
        ...view,
        mode: 'create',
        status: 'reconciling',
        claimId,
        pending: createPending,
        errorMessage: undefined,
      })
      await executePending(attempt, createPending, options)
    }
  }

  function reconcile(
    viewId: string,
    reason: 'focus' | 'connection' | 'restore' | 'queued' | 'read-stale' | 'outcome-unknown' | 'directory' | 'retry',
    options: ReconcileOptions = { allowRebind: true },
    releaseAttempt?: number,
  ): void {
    runExclusive(async () => {
      if (releaseAttempt != null) {
        const view = getView(viewId)
        if (view?.attempt !== releaseAttempt || view.status !== 'waiting-release' || !canRun(viewId)) return
      }
      try {
        await reconcileNow(viewId, reason, options)
      } catch (error) {
        const current = getView(viewId)
        if (current != null) {
          updateView(viewId, current.attempt, {
            status: 'error',
            errorMessage: safeIdeError(error),
          })
        }
      }
    })
  }

  function retryClaim(viewId: string): void {
    const view = getView(viewId)
    if (view == null || view.status === 'waiting-release') {
      return
    }
    clearWorkbenchTimeout(viewId)
    clearViewSessionTimer(viewId)
    timingRef.current.set(viewId, {
      action: view.pending?.action ?? (view.daemonInstanceId != null ? 'resume' : 'create'),
      claimId: view.pending?.claimId ?? view.claimId,
      t0: monotonicNow(),
    })
    if (view.status === 'error' && view.pending?.action === 'recover') {
      const refreshed: IdePendingClaim = {
        ...view.pending,
        claimId: createUuid(),
      }
      delete refreshed.intentRevision
      startViewAttempt({
        ...view,
        status: canRun(viewId) ? 'reconciling' : 'waiting-ready',
        claimId: refreshed.claimId,
        pending: refreshed,
        workbenchError: undefined,
        cookieStatus: 'idle',
        errorMessage: undefined,
      })
    } else if (view.pending == null && view.daemonInstanceId == null && view.mode === 'create') {
      const claimId = createUuid()
      startViewAttempt({
        ...view,
        status: canRun(viewId) ? 'reconciling' : 'waiting-ready',
        claimId,
        workbenchError: undefined,
        cookieStatus: 'idle',
        errorMessage: undefined,
      })
    } else {
      updateView(viewId, view.attempt, {
        workbenchError: undefined,
        cookieStatus: 'idle',
        errorMessage: undefined,
      })
    }
    void reconcile(viewId, 'retry')
  }

  function reprobeSession(viewId: string): void {
    probeViewSession(viewId)
  }

  function handleIframeLoaded(viewId: string, entryUrl: string): void {
    const before = getView(viewId)
    if (
      before == null
      || before.status !== 'ready'
      || before.entryUrl !== entryUrl
      || before.iframeLoaded
    ) {
      return
    }
    const t3 = monotonicNow()
    const trace = before.timing
    const timing = trace == null ? undefined : {
      ...trace,
      t3,
      ...(trace.t2 == null ? {} : { t3MinusT2Ms: Math.round(t3 - trace.t2) }),
      ...(trace.t4 == null ? {} : { t4MinusT3Ms: Math.round(trace.t4 - t3) }),
    }
    updateView(viewId, before.attempt, {
      iframeLoaded: true,
      workbenchError: undefined,
      timing,
    })
    if (timing?.t4 != null) {
      reportTiming(before, timing)
    }
    if (!before.workbenchReady) {
      armWorkbenchTimeout(viewId, before.attempt, entryUrl)
    }
    probeViewSession(viewId)
  }

  function handleIframeError(viewId: string, entryUrl: string): void {
    const before = getView(viewId)
    if (
      before == null
      || before.status !== 'ready'
      || before.entryUrl !== entryUrl
      || before.workbenchReady
    ) {
      return
    }
    clearWorkbenchTimeout(viewId)
    updateView(viewId, before.attempt, { workbenchError: 'iframe-error' })
  }

  function handleWorkbenchReady(viewId: string, entryUrl: string, bindingEpoch: string): void {
    const before = getView(viewId)
    if (
      before == null
      || before.status !== 'ready'
      || before.entryUrl !== entryUrl
      || before.bindingEpoch !== bindingEpoch
      || before.closeInFlight
      || before.workbenchReady
    ) {
      return
    }
    clearWorkbenchTimeout(viewId)
    const t4 = monotonicNow()
    const trace = before.timing
    const timing = trace == null ? undefined : {
      ...trace,
      t4,
      ...(trace.t3 == null ? {} : { t4MinusT3Ms: Math.round(t4 - trace.t3) }),
      totalMs: Math.round(t4 - trace.t0),
    }
    updateView(viewId, before.attempt, {
      workbenchReady: true,
      workbenchError: undefined,
      timing,
    })
    if (timing?.t3 != null) {
      reportTiming(before, timing)
    }
    if (
      before.bindingEpoch != null
      && before.daemonInstanceId != null
      && window.matchMedia('(max-width: 760px)').matches
    ) {
      void (async () => {
        try {
          await registerUsageNow(usageOverride(
            before.environmentId,
            before.viewId,
            before.claimId,
            before.bindingEpoch,
          ))
          await applyIdeMobileLayout(before.environmentId, before.viewId, {
            browserSessionId: sessionRef.current.browserSessionId,
            bindingEpoch: before.bindingEpoch!,
            expectedDaemonInstanceId: before.daemonInstanceId!,
          })
        } catch {
          // 布局增强失败不回滚已建立的绑定，也不影响用户继续编辑。
        }
      })()
    }
    maybeRunPendingShell(viewId)
  }

  // load 与工作台原生 ready 独立到达；收到后一个事件时只记录一次完整阶段。
  function reportTiming(view: IdeViewState, trace: IdeViewTiming): void {
    const { environmentId, viewId, bindingEpoch } = view
    console.info('[ide-timing]', {
      environmentId,
      viewId,
      bindingEpoch,
      claimId: trace.claimId,
      action: trace.action,
      stage: 'T4_WORKBENCH_READY',
      t1MinusT0Ms: trace.t1MinusT0Ms,
      t2MinusT1Ms: trace.t2MinusT1Ms,
      t3MinusT2Ms: trace.t3MinusT2Ms,
      t4MinusT3Ms: trace.t4MinusT3Ms,
      totalMs: trace.totalMs,
    })
    onTimingMetricRef.current?.({ ...trace, environmentId, viewId })
  }

  function reconcileEnvironments(available: Set<string>): void {
    const retained = retainAvailableViews(viewsRef.current, available)
    if (retained != null) {
      for (const viewId of Object.keys(viewsRef.current)) {
        if (!retained[viewId]) stopReleaseRetry(viewId)
      }
      commitViews(retained)
      writeSession()
      registerUsageQuiet()
    }
    const previousReady = lastEnvironmentReadyRef.current
    for (const environmentId of available) {
      const ready = environmentReady(environmentId)
      if (ready && sessionReady() && identityRef.current != null) {
        retryUnavailableViewsForEnvironment(environmentId)
        const viewIds = Object.values(viewsRef.current)
          .filter((view) => view.environmentId === environmentId)
          .map((view) => view.viewId)
        for (const viewId of viewIds) {
          const view = viewsRef.current[viewId]
          if (view?.status === 'waiting-release') scheduleReleaseRetry(viewId, view.attempt)
          if (view?.status === 'waiting-ready' && mountedViews.current.has(viewId)) {
            const wasReady = previousReady.get(environmentId)
            if (view.waitingReason !== 'daemon' || wasReady === false) {
              reconcile(viewId, 'connection')
            }
          }
        }
      }
      previousReady.set(environmentId, ready)
    }
    for (const environmentId of [...previousReady.keys()]) {
      if (!available.has(environmentId)) {
        previousReady.delete(environmentId)
      }
    }
  }

  function reconcileAll(): void {
    if (!sessionReady()) {
      return
    }
    const currentIdentity = identityRef.current
    if (currentIdentity != null) {
      convertStalePendingForIdentity(currentIdentity)
    }
    for (const viewId of mountedViews.current) {
      const view = getView(viewId)
      if (
        view != null
        && view.status !== 'detached'
        && view.status !== 'gone'
        && (view.status !== 'error' || view.pending != null || view.daemonInstanceId != null)
      ) {
        timingRef.current.set(viewId, {
          action: view.pending?.action ?? (view.daemonInstanceId != null ? 'resume' : 'create'),
          claimId: view.pending?.claimId ?? view.claimId,
          t0: monotonicNow(),
        })
        void reconcile(viewId, 'restore')
      }
    }
  }

  function withdrawUsage(): void {
    clearReleaseRetries()
    clearAllWorkbenchTimeouts()
    clearAllSessionTimers()
    withdrawUsageProof(() => identityRef.current != null && sessionReady())
  }

  function restoreUsage(): void {
    pageSuspendedRef.current = false
    if (identityRef.current != null && sessionReady()) {
      registerUsageQuiet()
      reprobeActiveViews()
    }
  }

  // eslint-disable-next-line react-hooks/refs -- 渲染期闭包镜像，供父组件挂载的生命周期引用使用
  actionsRef.current = {
    reconcileAll,
    withdrawUsage,
    restoreUsage,
  }

  useEffect(() => {
    invalidateOperations()
    clearReleaseRetries()
    clearAllWorkbenchTimeouts()
    clearAllSessionTimers()
    // eslint-disable-next-line react-hooks/exhaustive-deps -- 仅在物理连接换代时打断旧队列并清理失效定时器
  }, [identity?.connectionId])

  useEffect(() => {
    if (identity == null) {
      lastIdentityRef.current = null
      return
    }
    if (!sessionReady()) {
      return
    }
    const key = identity.connectionId
    if (lastIdentityRef.current === key) {
      return
    }
    lastIdentityRef.current = key
    actionsRef.current?.reconcileAll()
  }, [identity, session.browserSessionId, session.status])

  useEffect(() => {
    const previous = lastSessionStatusRef.current
    lastSessionStatusRef.current = session.status
    if (isIdeBrowserSessionReady(session.status) && previous === 'suspended') {
      actionsRef.current?.reconcileAll()
    }
  }, [session.status])

  return {
    views,
    viewsRef,
    reconcileView: (viewId: string, reason: 'focus' | 'connection' | 'restore' | 'queued' | 'read-stale' | 'outcome-unknown' | 'directory' | 'retry') =>
      reconcile(viewId, reason),
    identity,
    ensureView,
    releaseFrame,
    retryClaim,
    closeEnvironment,
    dismissCloseError,
    changeDirectory,
    setPendingShell: (viewId: string) => setPendingShell(viewId, viewId),
    maybeRunPendingShell,
    handleIframeLoaded,
    handleIframeError,
    handleWorkbenchReady,
    reprobeSession,
    reconcileEnvironments,
    writeSession,
    withdrawUsage,
    restoreUsage,
    reconcileAll,
  }
}
