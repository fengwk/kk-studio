import { useEffect, useMemo, useRef } from 'react'
import { useI18n } from '@/shared/i18n'
import {
  ThreadEventView,
  useThreadPanelViewState,
  type ThreadPanelMainView,
} from '@/features/thread/runtime/thread-panel'
import { useModelRequestDebug, useHistoricalRequestPreview } from '@/features/thread/runtime/queries/useModelRequestDebug'
import type { ThreadProjection } from '@/features/thread/runtime/useThreadProjection'
import type { HarnessModelRequestDebugRequestDTO } from '@/shared/api/generated/contracts'

/**
 * Bound Thread 只读视图需要的投影字段；生产 root/readOnly 都传入完整 {@link ThreadProjection}
 * （它是本契约的超集），因此无需另建 controller 或订阅。
 */
export type BoundThreadPanelController = Pick<
  ThreadProjection,
  'bodyRef' | 'events' | 'sessionId' | 'thread' | 'activeAssistantOutput'
>

/** Bound Thread 共用的 Conversation/Debug 只读视图状态。 */
export function useBoundThreadPanelViews(threadId: string, controller: BoundThreadPanelController) {
  const { t } = useI18n()
  const viewKey = threadId
  const {
    mode,
    switchMode: internalSwitchMode,
    selectedEventId,
    selectEvent,
    eventsBodyRef,
    initialConversationScrollTop,
    initialEventsScrollTop,
  } = useThreadPanelViewState(viewKey, controller.bodyRef, controller.events)

  const branchSettings = controller.thread?.branchSettings
  const debugLocal = branchSettings?.driver === 'local'
  const debugModelName = !debugLocal ? branchSettings?.modelName ?? null : null
  const debugModelVariant = !debugLocal ? branchSettings?.variant ?? null : null
  const debugEnvironmentName = null

  const debugRequest = useMemo<HarnessModelRequestDebugRequestDTO | null>(() => {
    if (!debugModelName) {
      return null
    }
    return {
      model: {
        modelName: debugModelName,
        variant: debugModelVariant,
      },
      environmentName: debugEnvironmentName,
    }
  }, [debugModelName, debugModelVariant, debugEnvironmentName])

  // Debug 请求投影的读取身份：调用 id/phase/requestHead、head 与规划 settings/目录事实。
  // working 一直为 true 的连续 model -> tool -> 下一 model 期间，调用身份已经改变，
  // 因此 revision 必须由这些事实构成，而不是 working 的一次 true/false。
  const debugRevision = useMemo(() => {
    const settings = controller.thread?.branchSettings
    const model = debugRequest?.model
    const environmentName = debugRequest?.environmentName ?? null
    return [
      viewKey,
      controller.thread?.threadId ?? '',
      controller.thread?.version ?? '',
      controller.thread?.status ?? '',
      controller.thread?.headEntryId ?? '',
      controller.activeAssistantOutput?.generationId ?? '',
      controller.activeAssistantOutput?.status ?? '',
      controller.activeAssistantOutput?.requestHeadEntryId ?? '',
      model?.modelName ?? '',
      model?.variant ?? '',
      settings?.agentId ?? '',
      environmentName ?? '',
    ].join('|')
  }, [controller.activeAssistantOutput, controller.thread, debugRequest, viewKey])

  const {
    debug,
    loading: debugLoading,
    error: debugError,
  } = useModelRequestDebug(threadId, mode === 'debug', debugRevision, debugRequest)
  const historicalPreview = useHistoricalRequestPreview(controller.sessionId, viewKey)
  const lastSelectedRef = useRef(selectedEventId)
  useEffect(() => {
    if (lastSelectedRef.current !== selectedEventId) {
      lastSelectedRef.current = selectedEventId
      historicalPreview.dismiss()
    }
  }, [selectedEventId, historicalPreview])

  const switchMode = (nextMode: 'conversation' | 'debug') => {
    historicalPreview.dismiss()
    internalSwitchMode(nextMode)
  }

  const mainView: ThreadPanelMainView = {
    debug:
      mode === 'debug' ? (
        <ThreadEventView
          events={controller.events}
          selectedEventId={selectedEventId}
          onSelectedEventIdChange={selectEvent}
          bodyRef={eventsBodyRef}
          initialScrollTop={initialEventsScrollTop}
          debug={debug}
          debugLoading={debugLoading}
          debugError={debugError ? t('ai.runtime.debug.previewLoadFailed') : null}
          historicalPreview={historicalPreview.preview}
          historicalPreviewLoading={historicalPreview.loading}
          historicalPreviewError={
            historicalPreview.error ? t('ai.runtime.debug.previewFailed') : null
          }
          onRequestHistoricalPreview={historicalPreview.request}
          onDismissHistoricalPreview={historicalPreview.dismiss}
        />
      ) : undefined,
  }
  return {
    viewKey,
    mode,
    switchMode,
    selectedEventId,
    selectEvent,
    eventsBodyRef,
    initialConversationScrollTop,
    initialEventsScrollTop,
    debug,
    mainView,
  }
}
