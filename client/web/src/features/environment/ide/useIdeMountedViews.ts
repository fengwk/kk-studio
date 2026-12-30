import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { useRef } from 'react'
import { createUuid, isCanonicalUuid } from '@/shared/lib/uuid'
import type { useIdeViewStore } from '@/features/environment/ide/useIdeViewStore'
import type { useIdeReleaseRetry } from '@/features/environment/ide/useIdeReleaseRetry'
import type { useIdeSessionRenewal } from '@/features/environment/ide/useIdeSessionRenewal'
import type { useIdeWorkbenchReadiness } from '@/features/environment/ide/useIdeWorkbenchReadiness'
import {
  IDE_ENTRY_STATE_CLEARED,
  type IdeViewState,
} from '@/features/environment/ide/ide-view-state'
import type { IdeReconcileReason } from '@/features/environment/ide/ide-claim'

interface IdeMountedViewsOptions {
  chatSpaceId: string
  recoveryError: boolean
  views: Pick<ReturnType<typeof useIdeViewStore>, 'viewsRef' | 'startAttempt'>
  readiness: Pick<ReturnType<typeof useIdeWorkbenchReadiness>, 'startTiming' | 'clearTiming' | 'clearWorkbenchTimeout'>
  releaseRetry: Pick<ReturnType<typeof useIdeReleaseRetry>, 'stopReleaseRetry'>
  renewal: Pick<ReturnType<typeof useIdeSessionRenewal>, 'clearViewSessionTimer'>
  reconciliation: {
    canRun: (viewId: string) => boolean
    reconcile: (viewId: string, reason: IdeReconcileReason) => void
    setWaitingReady: (viewId: string, attempt: number, reason?: 'daemon' | 'environment') => void
  }
}

/** 视图的挂载标记与本地运行资源释放。 */
export function useIdeMountedViews({
  chatSpaceId,
  recoveryError,
  views,
  readiness,
  releaseRetry,
  renewal,
  reconciliation,
}: IdeMountedViewsOptions) {
  const { viewsRef, startAttempt } = views
  const { startTiming, clearTiming, clearWorkbenchTimeout } = readiness
  const { stopReleaseRetry } = releaseRetry
  const { clearViewSessionTimer } = renewal
  const { canRun, reconcile, setWaitingReady } = reconciliation
  const mountedViews = useRef(new Set<string>())

  function getView(viewId: string): IdeViewState | undefined {
    return viewsRef.current[viewId]
  }

  function ensureView(
    environmentId: string,
    viewId: string,
    newView?: { directory?: string },
  ): void {
    if (recoveryError || !isCanonicalPositiveSigned64(environmentId) || !isCanonicalUuid(viewId)) return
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
      startAttempt(current.viewId, {
        ...current,
        ...IDE_ENTRY_STATE_CLEARED,
      })
    }
  }

  return { mountedViews, ensureView, discardViewResources, releaseFrame }
}
