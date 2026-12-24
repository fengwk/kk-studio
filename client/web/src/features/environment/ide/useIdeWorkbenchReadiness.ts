import { useCallback, useRef, type RefObject } from 'react'
import type { ApplicationEventIdeUseAck } from '@/platform/app-events/manager'
import { applyIdeMobileLayout, type EnvironmentIdeOpenAction } from '@/features/environment/ide/environment-ide-service'
import type { IdeBrowserSessionState } from '@/features/environment/ide/ide-browser-session'
import type { IdeUsageOverride } from '@/features/environment/ide/useIdeUsageProof'
import type { IdeViewState, IdeViewTiming } from '@/features/environment/ide/ide-view-state'

export const DEFAULT_WORKBENCH_READY_TIMEOUT_MS = 30_000

/** 计时轨迹使用单调时钟；一次认领跨 ACK、PUT、iframe load 与工作台 ready 四个阶段。 */
export function monotonicNow(): number {
  return performance.now()
}

export interface IdeWorkbenchReadinessOptions {
  viewsRef: RefObject<Record<string, IdeViewState>>
  mountedRef: RefObject<boolean>
  sessionRef: RefObject<IdeBrowserSessionState>
  updateView: (viewId: string, attempt: number, patch: Partial<IdeViewState>) => IdeViewState | null
  probeViewSession: (viewId: string) => void
  registerUsageNow: (override?: IdeUsageOverride) => Promise<ApplicationEventIdeUseAck>
  usageOverride: (
    environmentId: string,
    viewId: string,
    claimId: string,
    bindingEpoch?: string,
  ) => IdeUsageOverride
  workbenchReadyTimeoutMs: number
  onTimingMetric?: (metric: IdeViewTiming & { environmentId: string; viewId: string }) => void
}

/**
 * iframe 入口加载与工作台就绪：超时、T0–T4 耗时统计上报，以及移动端布局。
 * 每个视图只保留一个超时定时器；卸载或视图丢弃时由调用方清理。
 */
export function useIdeWorkbenchReadiness({
  viewsRef,
  mountedRef,
  sessionRef,
  updateView,
  probeViewSession,
  registerUsageNow,
  usageOverride,
  workbenchReadyTimeoutMs,
  onTimingMetric,
}: IdeWorkbenchReadinessOptions) {
  const timingRef = useRef(new Map<string, IdeViewTiming>())
  const workbenchTimersRef = useRef(new Map<string, ReturnType<typeof setTimeout>>())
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

  const clearAllWorkbenchTimeouts = useCallback((): void => {
    for (const timer of workbenchTimersRef.current.values()) {
      clearTimeout(timer)
    }
    workbenchTimersRef.current.clear()
  }, [])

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

  function startTiming(viewId: string, action: EnvironmentIdeOpenAction, claimId: string): void {
    timingRef.current.set(viewId, { action, claimId, t0: monotonicNow() })
  }

  function beginClaimTiming(
    viewId: string,
    action: EnvironmentIdeOpenAction,
    claimId: string,
  ): IdeViewTiming {
    const existingTrace = timingRef.current.get(viewId)
    const traceStart = existingTrace?.claimId === claimId
      ? existingTrace.t0
      : existingTrace?.t1 === undefined && existingTrace?.t2 === undefined && existingTrace != null
        ? existingTrace.t0
        : monotonicNow()
    const trace: IdeViewTiming = {
      action,
      claimId,
      t0: traceStart,
    }
    timingRef.current.set(viewId, trace)
    return trace
  }

  function recordAckTiming(viewId: string, trace: IdeViewTiming, acceptedAt: number): IdeViewTiming {
    const next: IdeViewTiming = {
      ...trace,
      t1: acceptedAt,
      t1MinusT0Ms: Math.max(0, Math.round(acceptedAt - trace.t0)),
    }
    timingRef.current.set(viewId, next)
    return next
  }

  function recordOpenTiming(
    viewId: string,
    trace: IdeViewTiming,
    bindingEpoch: string,
    confirmedAt: number,
  ): IdeViewTiming {
    const next: IdeViewTiming = {
      ...trace,
      bindingEpoch,
      t2: confirmedAt,
      ...(trace.t1 == null ? {} : { t2MinusT1Ms: Math.max(0, Math.round(confirmedAt - trace.t1)) }),
    }
    timingRef.current.set(viewId, next)
    return next
  }

  function clearTiming(viewId: string): void {
    timingRef.current.delete(viewId)
  }

  function handleIframeLoaded(viewId: string, entryUrl: string): void {
    const before = viewsRef.current[viewId]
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
    const before = viewsRef.current[viewId]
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
    const before = viewsRef.current[viewId]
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

  return {
    startTiming,
    beginClaimTiming,
    recordAckTiming,
    recordOpenTiming,
    clearTiming,
    clearWorkbenchTimeout,
    clearAllWorkbenchTimeouts,
    armWorkbenchTimeout,
    handleIframeLoaded,
    handleIframeError,
    handleWorkbenchReady,
  }
}
