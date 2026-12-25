import type { RefObject } from 'react'
import type { EnvironmentIdeCloseViewDTO } from '@/shared/api/generated/contracts'
import type { IdeBrowserSessionState } from '@/features/environment/ide/ide-browser-session'
import { ideFailureReason, isUnknownIdeFailure, safeIdeError } from '@/features/environment/ide/ide-failure'
import { closeIdeView } from '@/features/environment/ide/environment-ide-service'
import { isSameBinding, type IdeViewState } from '@/features/environment/ide/ide-view-state'

export interface IdeCloseResult {
  ok: boolean
  requiresForceConfirmation: boolean
  message?: string
}

interface IdeViewCommandsOptions {
  viewsRef: RefObject<Record<string, IdeViewState>>
  sessionRef: RefObject<IdeBrowserSessionState>
  updateView: (
    viewId: string,
    attempt: number,
    patch: Partial<IdeViewState>,
  ) => IdeViewState | null
  commitViews: (next: Record<string, IdeViewState>) => void
  /** 关闭成功后丢弃该视图的本地运行记录：挂载标记、定时器与计时。 */
  forgetView: (viewId: string) => void
  writeSession: () => boolean
  registerUsageNow: (override: {
    environmentId: string
    viewId: string
    claimId: string
    bindingEpoch?: string
  }) => Promise<unknown>
  registerUsageQuiet: () => void
}

/** 单 view 的关闭与错误提示；服务端坐标始终由该 view 的归属和绑定提供。 */
export function useIdeCloseCommands({
  viewsRef,
  sessionRef,
  updateView,
  commitViews,
  forgetView,
  writeSession,
  registerUsageNow,
  registerUsageQuiet,
}: IdeViewCommandsOptions) {
  async function closeView(viewId: string, discard: boolean): Promise<IdeCloseResult> {
    const view = viewsRef.current[viewId]
    if (view == null) {
      forgetView(viewId)
      return { ok: true, requiresForceConfirmation: false }
    }
    if (
      view.status === 'detached'
      || view.status === 'waiting-release'
      || view.status === 'gone'
      || ((view.status === 'waiting-ready' || view.status === 'error')
        && view.daemonInstanceId == null
        && view.pending == null)
    ) {
      const next = { ...viewsRef.current }
      delete next[viewId]
      forgetView(viewId)
      commitViews(next)
      writeSession()
      registerUsageQuiet()
      return { ok: true, requiresForceConfirmation: false }
    }
    if (
      view.bindingEpoch == null
      || view.daemonInstanceId == null
      || view.closeInFlight
      || view.status === 'binding'
      || view.status === 'reconciling'
    ) {
      return { ok: false, requiresForceConfirmation: false, message: 'view-not-ready' }
    }
    updateView(viewId, view.attempt, { closeInFlight: true, closeError: undefined })
    try {
      await registerUsageNow({
        environmentId: view.environmentId,
        viewId: view.viewId,
        claimId: view.claimId,
        bindingEpoch: view.bindingEpoch,
      })
      const afterUsage = viewsRef.current[viewId]
      if (
        afterUsage == null
        || afterUsage.attempt !== view.attempt
        || !afterUsage.closeInFlight
        || !isSameBinding(afterUsage, view)
      ) {
        return { ok: false, requiresForceConfirmation: false, message: 'binding-changed' }
      }
      const body: EnvironmentIdeCloseViewDTO = {
        browserSessionId: sessionRef.current.browserSessionId,
        bindingEpoch: view.bindingEpoch,
        expectedDaemonInstanceId: view.daemonInstanceId,
        discard,
      }
      await closeIdeView(view.environmentId, view.viewId, body)
      const current = viewsRef.current[viewId]
      if (current?.attempt !== view.attempt || !isSameBinding(current, view)) {
        return { ok: false, requiresForceConfirmation: false, message: 'binding-changed' }
      }
      const next = { ...viewsRef.current }
      delete next[viewId]
      forgetView(view.viewId)
      commitViews(next)
      writeSession()
      registerUsageQuiet()
      return { ok: true, requiresForceConfirmation: false }
    } catch (error) {
      const current = viewsRef.current[viewId]
      if (current?.attempt !== view.attempt || !isSameBinding(current, view)) {
        return { ok: false, requiresForceConfirmation: false, message: 'binding-changed' }
      }
      const reason = ideFailureReason(error)
      if (reason === 'IDE_CLOSE_CANCELLED') {
        updateView(viewId, view.attempt, { closeInFlight: false })
        return { ok: false, requiresForceConfirmation: false }
      }
      const outcomeUnknown = isUnknownIdeFailure(error) || reason === 'IDE_OUTCOME_UNKNOWN'
      const controlUnavailable = reason === 'IDE_CONTROL_UNAVAILABLE'
      const requiresForceConfirmation = !discard && (outcomeUnknown || controlUnavailable)
      const closeError = controlUnavailable
        ? 'close-control-unavailable'
        : outcomeUnknown
          ? 'close-result-unknown'
          : safeIdeError(error) || 'close-failed'
      updateView(viewId, view.attempt, { closeInFlight: false, closeError })
      return {
        ok: false,
        requiresForceConfirmation,
        message: closeError,
      }
    }
  }

  function dismissCloseError(viewId: string): void {
    const view = viewsRef.current[viewId]
    if (view == null || view.closeError == null) {
      return
    }
    updateView(viewId, view.attempt, { closeError: undefined })
  }

  return { closeView, dismissCloseError }
}
