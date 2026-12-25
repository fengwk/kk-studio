import type { RefObject } from 'react'
import type { ApplicationEventIdeUseAck } from '@/platform/app-events/manager'
import type { ApplicationEventConnectionIdentity } from '@/platform/app-events/protocol'
import { createUuid } from '@/shared/lib/uuid'
import type { IdePendingClaim } from '@/features/environment/ide/ide-session-state'
import { openIdeView } from '@/features/environment/ide/environment-ide-service'
import {
  buildOpenRequest,
  IdeProtocolError,
  validateOpenResponse,
  type IdeBindingResult,
} from '@/features/environment/ide/ide-contract'
import { compareDecimal } from '@/shared/lib/decimal'
import type { useIdeViewStore } from '@/features/environment/ide/useIdeViewStore'
import type {
  useIdeSessionWriter,
  useIdeUsageProof,
} from '@/features/environment/ide/useIdeUsageProof'
import {
  IDE_ENTRY_STATE_CLEARED,
  type IdeViewState,
  type IdeViewTiming,
} from '@/features/environment/ide/ide-view-state'
import type { useIdeSessionRenewal } from '@/features/environment/ide/useIdeSessionRenewal'
import type { IdeBrowserSessionState } from '@/features/environment/ide/ide-browser-session'
import {
  classifyIdeClaimFailure,
  convertPendingForConnection,
  resumePendingClaim,
  toRecoverPending,
  type IdeClaimStage,
  type IdeConnectionRef,
  type IdeReconcileOptions,
  type IdeReconcileReason,
} from '@/features/environment/ide/ide-claim'
import type { useIdeReleaseRetry } from '@/features/environment/ide/useIdeReleaseRetry'
import {
  monotonicNow,
  type useIdeWorkbenchReadiness,
} from '@/features/environment/ide/useIdeWorkbenchReadiness'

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

interface IdeClaimExecutionOptions {
  events: { getIdentity: () => ApplicationEventConnectionIdentity | null }
  views: Pick<ReturnType<typeof useIdeViewStore>, 'viewsRef' | 'updateView'>
  session: Pick<ReturnType<typeof useIdeSessionWriter>, 'writeSession'>
  usage: Pick<ReturnType<typeof useIdeUsageProof>, 'registerUsageNow' | 'registerUsageQuiet' | 'usageOverride'>
  readiness: Pick<ReturnType<typeof useIdeWorkbenchReadiness>,
    | 'beginClaimTiming'
    | 'recordAckTiming'
    | 'recordOpenTiming'
    | 'armWorkbenchTimeout'
    | 'clearWorkbenchTimeout'
  >
  renewal: Pick<ReturnType<typeof useIdeSessionRenewal>, 'clearViewSessionTimer'>
  releaseRetry: Pick<ReturnType<typeof useIdeReleaseRetry>, 'stopReleaseRetry' | 'scheduleReleaseRetry'>
  refs: {
    mountedRef: RefObject<boolean>
    identityRef: RefObject<ApplicationEventConnectionIdentity | null>
    sessionRef: RefObject<IdeBrowserSessionState>
    pageSuspendedRef: RefObject<boolean>
    actionsRef: RefObject<{ reconcileAll: () => void } | null>
  }
  helpers: {
    getView: (viewId: string) => IdeViewState | undefined
    canRun: (viewId: string) => boolean
    sessionReady: () => boolean
    setWaitingReady: (viewId: string, attempt: number, reason?: 'daemon' | 'environment') => void
    reconcile: (viewId: string, reason: IdeReconcileReason) => void
  }
}

/** 执行一次认领：登记意图、打开视图、落实结果或失败。 */
export function useIdeClaimExecution({
  events,
  views,
  session,
  usage,
  readiness,
  renewal,
  releaseRetry,
  refs,
  helpers,
}: IdeClaimExecutionOptions) {
  const { viewsRef, updateView } = views
  const { writeSession } = session
  const { registerUsageNow, registerUsageQuiet, usageOverride } = usage
  const {
    beginClaimTiming,
    recordAckTiming,
    recordOpenTiming,
    armWorkbenchTimeout,
    clearWorkbenchTimeout,
  } = readiness
  const { clearViewSessionTimer } = renewal
  const { stopReleaseRetry, scheduleReleaseRetry } = releaseRetry
  const {
    mountedRef,
    identityRef,
    sessionRef,
    pageSuspendedRef,
    actionsRef,
  } = refs
  const {
    getView,
    canRun,
    sessionReady,
    setWaitingReady,
    reconcile,
  } = helpers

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

  return { executePending }
}
