import {
  useEffect,
  useRef,
  useState,
} from 'react'
import { useApplicationEvents } from '@/platform/app-events'
import type { ApplicationEventConnectionIdentity } from '@/platform/app-events/protocol'
import type { EnvironmentStatus } from '@/shared/api/generated/contracts'
import { createUuid, isCanonicalUuid } from '@/shared/lib/uuid'
import {
  type IdeSessionLoadResult,
  type IdeSessionStorage,
} from '@/features/environment/ide/ide-session-state'
import { useIdeViewStore } from '@/features/environment/ide/useIdeViewStore'
import { useIdeOperationQueue } from '@/features/environment/ide/useIdeOperationQueue'
import { useIdeCloseCommands } from '@/features/environment/ide/useIdeCloseCommands'
import { useIdeDirectoryCommand } from '@/features/environment/ide/useIdeDirectoryCommand'
import {
  useIdeSessionWriter,
  useIdeUsageProof,
} from '@/features/environment/ide/useIdeUsageProof'
import {
  IDE_ENTRY_STATE_CLEARED,
  isBoundToConnection,
  retainAvailableViews,
  type IdeViewState,
  type IdeViewTiming,
} from '@/features/environment/ide/ide-view-state'
import { useIdeSessionRenewal } from '@/features/environment/ide/useIdeSessionRenewal'
import { safeIdeError } from '@/features/environment/ide/ide-failure'
import {
  isIdeBrowserSessionReady,
  type IdeBrowserSessionState,
} from '@/features/environment/ide/ide-browser-session'
import {
  convertPendingForConnection,
  createPendingClaim,
  renewRecoverPending,
  resumePendingClaim,
  type IdeReconcileOptions,
  type IdeReconcileReason,
} from '@/features/environment/ide/ide-claim'
import { useIdeReleaseRetry } from '@/features/environment/ide/useIdeReleaseRetry'
import {
  DEFAULT_WORKBENCH_READY_TIMEOUT_MS,
  useIdeWorkbenchReadiness,
} from '@/features/environment/ide/useIdeWorkbenchReadiness'
import { useIdeClaimExecution } from '@/features/environment/ide/useIdeClaimExecution'
import { useIdeMountedViews } from '@/features/environment/ide/useIdeMountedViews'

export interface UseIdeClaimReconciliationOptions {
  userId: string
  storage?: IdeSessionStorage
  initial: IdeSessionLoadResult
  session: IdeBrowserSessionState
  getEnvironmentMap: () => Map<string, { status: EnvironmentStatus }>
  onStorageStatusChange: (unavailable: boolean) => void
  workbenchReadyTimeoutMs?: number
  onTimingMetric?: (metric: IdeViewTiming & { environmentId: string; viewId: string }) => void
}

/**
 * IDE 视图恢复与绑定状态机。
 *
 * <p>热路径仅需单次阻塞 WS ACK（`ide-use` -> `ide-use-accepted` 写入 `intentRevision`）
 * 与单次 `PUT /views/{viewId}`（无前置 GET）；尚未持久化 `intentRevision` 的 `create` /
 * `resume` 跨连接保留原操作与 `claimId` 重新登记 ACK，已持久化 `intentRevision` 或已处于
 * `recover` 则在新连接转入只读 `recover`，已知原视图只发 `resume`，绝不自动创建替代窗口。
 */
export function useIdeClaimReconciliation({
  userId,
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
  const actionsRef = useRef<{ reconcileAll: () => void } | null>(null)

  const { views, viewsRef, commitViews, updateView, startAttempt } =
    useIdeViewStore(mountedRef, initial)

  const { clearReleaseRetries, stopReleaseRetry, scheduleReleaseRetry } = useIdeReleaseRetry({
    canRun,
    reconcile,
  })

  const { runExclusive, invalidateOperations } = useIdeOperationQueue(identityRef, mountedRef)
  const { writeSession } = useIdeSessionWriter({
    userId,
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
      readiness.clearWorkbenchTimeout(viewId)
      reconcile(viewId, 'restore')
    },
    onProbeFailureOrStopped: (viewId) => {
      readiness.clearWorkbenchTimeout(viewId)
    },
    onAuthorizationRevoked: (viewId) => {
      const current = getView(viewId)
      if (current == null) {
        return
      }
      // Revoke the frame, not the mounted pane that owns the explicit retry action.
      stopReleaseRetry(viewId)
      clearWorkbenchTimeout(viewId)
      clearViewSessionTimer(viewId)
      clearTiming(viewId)
      startViewAttempt({
        ...current,
        status: 'error',
        errorMessage: 'ENVIRONMENT_ACCESS_REVOKED',
        ...IDE_ENTRY_STATE_CLEARED,
        pending: undefined,
        closeInFlight: false,
      })
      writeSession()
      registerUsageQuiet()
    },
  })
  const readiness = useIdeWorkbenchReadiness({
    viewsRef,
    mountedRef,
    sessionRef,
    updateView,
    probeViewSession,
    registerUsageNow,
    usageOverride,
    workbenchReadyTimeoutMs,
    onTimingMetric,
  })
  const { startTiming, beginClaimTiming, recordAckTiming, recordOpenTiming, clearTiming,
    clearWorkbenchTimeout, clearAllWorkbenchTimeouts, armWorkbenchTimeout,
    handleIframeLoaded, handleIframeError, handleWorkbenchReady } = readiness
  const { mountedViews, ensureView, discardViewResources, releaseFrame } = useIdeMountedViews({
    recoveryError: initial.recoveryError,
    views: { viewsRef, startAttempt },
    readiness: { startTiming, clearTiming, clearWorkbenchTimeout },
    releaseRetry: { stopReleaseRetry },
    renewal: { clearViewSessionTimer },
    reconciliation: { canRun, reconcile, setWaitingReady },
  })
  const { closeView: closeEnvironment, dismissCloseError } = useIdeCloseCommands({
    viewsRef,
    sessionRef,
    updateView,
    commitViews,
    forgetView: discardViewResources,
    writeSession,
    registerUsageNow,
    registerUsageQuiet,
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
  const { executePending } = useIdeClaimExecution({
    events,
    views: { viewsRef, updateView },
    session: { writeSession },
    usage: { registerUsageNow, registerUsageQuiet, usageOverride },
    readiness: { beginClaimTiming, recordAckTiming, recordOpenTiming, armWorkbenchTimeout, clearWorkbenchTimeout },
    renewal: { clearViewSessionTimer },
    releaseRetry: { stopReleaseRetry, scheduleReleaseRetry },
    refs: { mountedRef, identityRef, sessionRef, pageSuspendedRef, actionsRef },
    helpers: { getView, canRun, sessionReady, setWaitingReady, reconcile },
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
  }, [clearAllWorkbenchTimeouts, clearReleaseRetries])

  useEffect(() => events.subscribeIdentity(setIdentity), [events])

  function getView(viewId: string): IdeViewState | undefined {
    return viewsRef.current[viewId]
  }

  function startViewAttempt(seed: Omit<IdeViewState, 'attempt'>): number {
    return startAttempt(seed.viewId, seed)
  }

  function sessionReady(): boolean {
    return isIdeBrowserSessionReady(sessionRef.current.status)
  }

  function environmentReady(environmentId: string): boolean {
    const environment = getEnvironmentMap().get(environmentId)
    return environment?.status === 'READY'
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

  async function reconcileNow(
    viewId: string,
    reason: IdeReconcileReason,
    options: IdeReconcileOptions = { allowRebind: true },
  ): Promise<void> {
    const view = getView(viewId)
    if (view == null || !mountedViews.current.has(viewId)) {
      return
    }
    const revoked = view.errorMessage === 'ENVIRONMENT_ACCESS_REVOKED'
    if (revoked && (reason !== 'retry' || !canRun(viewId))) {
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
        return
      }
      const claimId = createUuid()
      const resumePending = resumePendingClaim(
        viewId,
        claimId,
        currentIdentity,
        view.daemonInstanceId,
        view.bindingEpoch,
      )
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
      const createPending = createPendingClaim(viewId, claimId, currentIdentity, view.directory)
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
    reason: IdeReconcileReason,
    options: IdeReconcileOptions = { allowRebind: true },
    waitingAttempt?: number,
  ): void {
    runExclusive(async () => {
      // 排队期间挂载或重连可能已完成绑定，等待唤醒只对原来的等待轮次有效。
      if (waitingAttempt != null) {
        const view = getView(viewId)
        const expectedStatus = reason === 'retry' ? 'waiting-release' : 'waiting-ready'
        if (view?.attempt !== waitingAttempt || view.status !== expectedStatus || !canRun(viewId)) return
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
    if (view == null || !mountedViews.current.has(viewId) || view.status === 'waiting-release') {
      return
    }
    clearWorkbenchTimeout(viewId)
    clearViewSessionTimer(viewId)
    startTiming(
      viewId,
      view.pending?.action ?? (view.daemonInstanceId != null ? 'resume' : 'create'),
      view.pending?.claimId ?? view.claimId,
    )
    if (view.errorMessage === 'ENVIRONMENT_ACCESS_REVOKED') {
      // Keep the revocation visible until this explicit request reaches the queue head.
      reconcile(viewId, 'retry', { allowRebind: false })
      return
    }
    if (view.status === 'error' && view.pending?.action === 'recover') {
      const refreshed = renewRecoverPending(view.pending, createUuid())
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
    reconcile(viewId, 'retry', { allowRebind: false })
  }

  function reconcileEnvironments(available: Set<string>): void {
    const retained = retainAvailableViews(viewsRef.current, available)
    if (retained != null) {
      for (const viewId of Object.keys(viewsRef.current)) {
        if (!retained[viewId]) discardViewResources(viewId)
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
              reconcile(viewId, 'connection', { allowRebind: true }, view.attempt)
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
        && view.errorMessage !== 'ENVIRONMENT_ACCESS_REVOKED'
        && (view.status !== 'error' || view.pending != null || view.daemonInstanceId != null)
      ) {
        startTiming(
          viewId,
          view.pending?.action ?? (view.daemonInstanceId != null ? 'resume' : 'create'),
          view.pending?.claimId ?? view.claimId,
        )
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
  actionsRef.current = { reconcileAll }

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
    reconcileView: (viewId: string, reason: IdeReconcileReason) =>
      reconcile(viewId, reason),
    identity,
    ensureView,
    releaseFrame,
    retryClaim,
    closeEnvironment,
    dismissCloseError,
    changeDirectory,
    handleIframeLoaded,
    handleIframeError,
    handleWorkbenchReady,
    reprobeSession: probeViewSession,
    reconcileEnvironments,
    writeSession,
    withdrawUsage,
    restoreUsage,
    reconcileAll,
  }
}
