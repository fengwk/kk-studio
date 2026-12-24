import {
  useEffect,
  useRef,
  useState,
} from 'react'
import { useApplicationEvents } from '@/platform/app-events'
import type { ApplicationEventIdeUseAck } from '@/platform/app-events/manager'
import type { ApplicationEventConnectionIdentity } from '@/platform/app-events/protocol'
import { createUuid, isCanonicalUuid } from '@/shared/lib/uuid'
import {
  type IdePendingClaim,
  type IdeSessionLoadResult,
  type IdeSessionStorage,
} from '@/features/environment/ide/ide-session-state'
import { openIdeView } from '@/features/environment/ide/environment-ide-service'
import {
  buildOpenRequest,
  IdeProtocolError,
  validateOpenResponse,
  type IdeBindingResult,
} from '@/features/environment/ide/ide-contract'
import { compareDecimal } from '@/shared/lib/decimal'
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
  classifyIdeClaimFailure,
  convertPendingForConnection,
  createPendingClaim,
  renewRecoverPending,
  resumePendingClaim,
  toRecoverPending,
  type IdeClaimStage,
  type IdeConnectionRef,
  type IdeReconcileOptions,
  type IdeReconcileReason,
} from '@/features/environment/ide/ide-claim'
import { useIdeReleaseRetry } from '@/features/environment/ide/useIdeReleaseRetry'
import {
  DEFAULT_WORKBENCH_READY_TIMEOUT_MS,
  monotonicNow,
  useIdeWorkbenchReadiness,
} from '@/features/environment/ide/useIdeWorkbenchReadiness'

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

type IdeBindingFields = Pick<IdeViewState,
  | 'daemonInstanceId'
  | 'daemonPublicKey'
  | 'p2p'
  | 'bindingEpoch'
  | 'directory'
  | 'workspacePath'
>

type ConnectionChangeOutcome =
  | { kind: 'pending'; pending: IdePendingClaim; view: IdeViewState }
  | { kind: 'binding'; binding: IdeBindingFields }

interface ClaimRun {
  viewId: string
  attempt: number
  view: IdeViewState
  currentIdentity: ApplicationEventConnectionIdentity
  browserSessionId: string
  pending: IdePendingClaim
  trace: IdeViewTiming
}

interface OpenedClaim {
  current: IdeViewState
  validated: IdeBindingResult
  trace: IdeViewTiming
}

function bindingFields(validated: IdeBindingResult): IdeBindingFields {
  return {
    daemonInstanceId: validated.daemonInstanceId,
    daemonPublicKey: validated.daemonPublicKey,
    p2p: validated.p2p,
    bindingEpoch: validated.bindingEpoch,
    directory: validated.directory,
    workspacePath: validated.workspacePath,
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

  const { clearReleaseRetries, stopReleaseRetry, scheduleReleaseRetry } = useIdeReleaseRetry({
    canRun,
    reconcile,
  })

  const { runExclusive, invalidateOperations } = useIdeOperationQueue(identityRef, mountedRef)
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
      readiness.clearWorkbenchTimeout(viewId)
      reconcile(viewId, 'restore')
    },
    onProbeFailureOrStopped: (viewId) => {
      readiness.clearWorkbenchTimeout(viewId)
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
  const { closeView: closeEnvironmentRaw, dismissCloseError } = useIdeCloseCommands({
    viewsRef,
    sessionRef,
    updateView,
    commitViews,
    forgetView: (_daemonInstanceId, viewId) => {
      discardViewResources(viewId)
    },
    writeSession,
    registerUsageNow,
    registerUsageQuiet,
  })
  const closeEnvironment: typeof closeEnvironmentRaw = async (viewId, discard) => {
    const result = await closeEnvironmentRaw(viewId, discard)
    if (result.ok) {
      discardViewResources(viewId)
    }
    return result
  }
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

  /**
   * 连接已更换（或会话失效）时的统一处理：保留或转换待确认意图，或写入新绑定；
   * 持久化后按新连接重新认领。
   */
  function settleConnectionChanged(
    viewId: string,
    attempt: number,
    appliedIdentity: ApplicationEventConnectionIdentity | null,
    outcome: ConnectionChangeOutcome,
  ): void {
    if (outcome.kind === 'binding') {
      updateView(viewId, attempt, {
        status: appliedIdentity == null ? 'waiting-ready' : 'reconciling',
        pending: undefined,
        ...outcome.binding,
        errorMessage: undefined,
      })
    } else {
      const nextPending = appliedIdentity == null
        ? outcome.pending
        : convertPendingForConnection(outcome.pending, outcome.view, appliedIdentity)
      updateView(viewId, attempt, {
        status: appliedIdentity == null ? 'waiting-ready' : 'reconciling',
        mode: nextPending.action,
        claimId: nextPending.claimId,
        pending: nextPending,
        errorMessage: undefined,
      })
    }
    writeSession()
    if (
      appliedIdentity != null
      && identityRef.current?.connectionId === appliedIdentity.connectionId
      && sessionReady()
      && !pageSuspendedRef.current
    ) {
      reconcile(viewId, 'connection')
    }
  }

  async function settleFailure(
    viewId: string,
    attempt: number,
    error: unknown,
    stage: IdeClaimStage,
    pending: IdePendingClaim,
    requestIdentity: IdeConnectionRef,
    options: IdeReconcileOptions,
  ): Promise<void> {
    if (!mountedRef.current) {
      return
    }
    const current = getView(viewId)
    if (current == null || current.attempt !== attempt) {
      return
    }
    const failure = classifyIdeClaimFailure(error, stage, pending, options.allowRebind)
    if (failure.kind === 'protocol-error') {
      updateView(viewId, attempt, {
        status: 'error',
        pending: failure.keepPending ? pending : undefined,
        errorMessage: failure.message,
        closeInFlight: false,
      })
      writeSession()
      return
    }
    if (failure.kind !== 'waiting-release') {
      const appliedIdentity = events.getIdentity()
      if (
        appliedIdentity == null
        || appliedIdentity.eventNodeId !== requestIdentity.eventNodeId
        || appliedIdentity.connectionId !== requestIdentity.connectionId
      ) {
        settleConnectionChanged(viewId, attempt, appliedIdentity, {
          kind: 'pending',
          pending,
          view: current,
        })
        return
      }
      stopReleaseRetry(viewId)
    }
    switch (failure.kind) {
      case 'waiting-release': {
        clearWorkbenchTimeout(viewId)
        clearViewSessionTimer(viewId)
        updateView(viewId, attempt, {
          status: 'waiting-release',
          mode: 'resume',
          pending: undefined,
          errorMessage: undefined,
          ...IDE_ENTRY_STATE_CLEARED,
          closeInFlight: false,
        })
        writeSession()
        registerUsageQuiet()
        scheduleReleaseRetry(viewId, attempt)
        return
      }
      case 'waiting-daemon': {
        setWaitingReady(viewId, attempt, 'daemon')
        writeSession()
        registerUsageQuiet()
        return
      }
      case 'view-gone':
      case 'owned-by-other-session': {
        clearWorkbenchTimeout(viewId)
        clearViewSessionTimer(viewId)
        updateView(viewId, attempt, {
          status: failure.kind === 'view-gone' ? 'gone' : 'detached',
          errorMessage: undefined,
          ...IDE_ENTRY_STATE_CLEARED,
          pending: undefined,
          closeInFlight: false,
        })
        writeSession()
        registerUsageQuiet()
        return
      }
      case 'replay-once': {
        updateView(viewId, attempt, { status: 'reconciling', errorMessage: undefined })
        await executePending(attempt, pending, { allowRebind: false })
        return
      }
      case 'recover': {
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
      case 'failed': {
        const preservedPending = failure.intent === 'clear'
          ? undefined
          : failure.intent === 'recover'
            ? toRecoverPending(pending, current, requestIdentity)
            : pending
        updateView(viewId, attempt, {
          status: failure.status,
          ...(preservedPending == null
            ? { pending: undefined }
            : {
                mode: preservedPending.action,
                claimId: preservedPending.claimId,
                pending: preservedPending,
              }),
          errorMessage: failure.errorMessage,
          closeInFlight: false,
        })
        writeSession()
        if (stage === 'open' && (failure.status === 'detached' || failure.status === 'gone' || failure.status === 'error')) {
          registerUsageQuiet()
        }
        if (identityRef.current == null) {
          actionsRef.current?.reconcileAll()
        }
        return
      }
    }
  }

  /** 准备并持久化待确认意图：挂载校验、连接转换、计时起表与视图落盘。 */
  function preparePendingClaim(attempt: number, initialPending: IdePendingClaim): ClaimRun | null {
    const viewId = initialPending.viewId
    const view = viewsRef.current[viewId]
    if (view == null || view.attempt !== attempt) {
      return null
    }
    if (!canRun(viewId)) {
      setWaitingReady(viewId, attempt)
      return null
    }
    const currentIdentity = identityRef.current
    const browserSessionId = sessionRef.current.browserSessionId
    if (currentIdentity == null || !sessionReady() || pageSuspendedRef.current) {
      setWaitingReady(viewId, attempt)
      return null
    }
    const effectivePending = convertPendingForConnection(initialPending, view, currentIdentity)
    const trace = beginClaimTiming(viewId, effectivePending.action, effectivePending.claimId)
    if (!preparePending(attempt, effectivePending)) {
      return null
    }
    return {
      viewId,
      attempt,
      view,
      currentIdentity,
      browserSessionId,
      pending: effectivePending,
      trace,
    }
  }

  /** 登记使用证明并取得权威 intentRevision；已有修订号时沿用原意图。 */
  async function registerClaimIntent(
    run: ClaimRun,
    options: IdeReconcileOptions,
  ): Promise<ClaimRun | null> {
    if (run.pending.intentRevision != null) {
      return run
    }
    const { viewId, attempt, pending, currentIdentity } = run
    let ack: ApplicationEventIdeUseAck
    try {
      ack = await registerUsageNow()
    } catch (error) {
      if (mountedRef.current) {
        await settleFailure(viewId, attempt, error, 'ack', pending, currentIdentity, options)
      }
      return null
    }
    if (!mountedRef.current) {
      return null
    }
    const appliedIdentity = events.getIdentity()
    const latest = viewsRef.current[viewId]
    if (latest == null || latest.attempt !== attempt) {
      return null
    }
    if (
      appliedIdentity == null
      || appliedIdentity.eventNodeId !== currentIdentity.eventNodeId
      || appliedIdentity.connectionId !== currentIdentity.connectionId
      || sessionRef.current.browserSessionId !== run.browserSessionId
      || !sessionReady()
      || pageSuspendedRef.current
    ) {
      settleConnectionChanged(viewId, attempt, appliedIdentity, {
        kind: 'pending',
        pending,
        view: latest,
      })
      return null
    }
    try {
      const persisted = persistIntentRevision(attempt, pending, ack)
      if (persisted == null) {
        return null
      }
      return {
        ...run,
        pending: persisted,
        trace: recordAckTiming(viewId, run.trace, ack.acceptedAt),
      }
    } catch (error) {
      if (mountedRef.current) {
        await settleFailure(viewId, attempt, error, 'ack', pending, currentIdentity, options)
      }
      return null
    }
  }

  /** 打开并校验视图：PUT 回执确认后记录绑定纪元与 T2。 */
  async function openClaimView(
    run: ClaimRun,
    request: ReturnType<typeof buildOpenRequest>,
  ): Promise<OpenedClaim | null> {
    const response = await openIdeView(run.view.environmentId, run.viewId, request)
    const confirmedAt = monotonicNow()
    if (!mountedRef.current) {
      return null
    }
    const validated = validateOpenResponse(run.view.environmentId, run.viewId, request, response)
    const current = viewsRef.current[run.viewId]
    if (current == null || current.attempt !== run.attempt) {
      return null
    }
    return {
      current,
      validated,
      trace: recordOpenTiming(run.viewId, run.trace, validated.bindingEpoch, confirmedAt),
    }
  }

  /** 落实打开结果：跨连接写入新绑定、requiresResume 二次认领，或进入 ready 并起工作台超时。 */
  async function applyOpenOutcome(
    run: ClaimRun,
    request: ReturnType<typeof buildOpenRequest>,
    opened: OpenedClaim,
    options: IdeReconcileOptions,
  ): Promise<void> {
    const { viewId, attempt, view } = run
    const { current, validated, trace } = opened
    const ownerEnvironmentId = view.environmentId
    const latestIdentity = events.getIdentity()
    if (
      latestIdentity == null
      || latestIdentity.eventNodeId !== request.eventNodeId
      || latestIdentity.connectionId !== request.connectionId
    ) {
      settleConnectionChanged(viewId, attempt, latestIdentity, {
        kind: 'binding',
        binding: bindingFields(validated),
      })
      return
    }
    if (validated.requiresResume) {
      updateView(viewId, attempt, {
        status: 'reconciling',
        pending: undefined,
        ...bindingFields(validated),
        errorMessage: undefined,
      })
      writeSession()
      await executePending(attempt, resumePendingClaim(
        viewId,
        createUuid(),
        request,
        validated.daemonInstanceId,
        validated.bindingEpoch,
      ), options)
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
      ...bindingFields(validated),
      eventNodeId: request.eventNodeId,
      connectionId: request.connectionId,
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
  }

  async function executePending(
    attempt: number,
    initialPending: IdePendingClaim,
    options: IdeReconcileOptions,
  ): Promise<void> {
    const prepared = preparePendingClaim(attempt, initialPending)
    if (prepared == null) {
      return
    }
    const registered = await registerClaimIntent(prepared, options)
    if (registered == null) {
      return
    }
    let request: ReturnType<typeof buildOpenRequest>
    try {
      request = buildOpenRequest(registered.pending, registered.browserSessionId, registered.view.chatSpaceId)
    } catch (error) {
      if (mountedRef.current) {
        await settleFailure(registered.viewId, registered.attempt, error, 'open', registered.pending, registered.currentIdentity, options)
      }
      return
    }
    try {
      const opened = await openClaimView(registered, request)
      if (opened == null) {
        return
      }
      await applyOpenOutcome(registered, request, opened, options)
    } catch (error) {
      if (mountedRef.current) {
        await settleFailure(registered.viewId, registered.attempt, error, 'open', registered.pending, registered.currentIdentity, options)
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
      startTiming(
        viewId,
        current?.pending?.action ?? current?.mode ?? 'create',
        isCanonicalUuid(claimId) ? claimId : createUuid(),
      )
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
      })
    }
    const view = getView(viewId)
    if (!alreadyMounted && view != null && view.status !== 'gone' && view.status !== 'detached') {
      if (canRun(viewId)) reconcile(viewId, 'focus')
      else if (view.status === 'reconciling') setWaitingReady(viewId, view.attempt)
    }
  }

  /** 丢弃一个视图的本地运行记录：挂载标记、重试与超时定时器、计时轨迹。 */
  function discardViewResources(viewId: string): void {
    stopReleaseRetry(viewId)
    mountedViews.current.delete(viewId)
    clearWorkbenchTimeout(viewId)
    clearViewSessionTimer(viewId)
    clearTiming(viewId)
  }

  function releaseFrame(viewId: string): void {
    discardViewResources(viewId)
    const current = getView(viewId)
    if (current != null) {
      // The URL bootstraps a single document. The remote view remains claimable by ID.
      startViewAttempt({
        ...current,
        ...IDE_ENTRY_STATE_CLEARED,
      })
    }
  }

  async function reconcileNow(
    viewId: string,
    reason: IdeReconcileReason,
    options: IdeReconcileOptions = { allowRebind: true },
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
    startTiming(
      viewId,
      view.pending?.action ?? (view.daemonInstanceId != null ? 'resume' : 'create'),
      view.pending?.claimId ?? view.claimId,
    )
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
    void reconcile(viewId, 'retry')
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
