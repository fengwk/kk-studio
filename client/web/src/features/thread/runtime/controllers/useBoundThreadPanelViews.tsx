import { useEffect, useMemo, useRef } from 'react'
import { useI18n } from '@/shared/i18n'
import {
  ThreadEventView,
  useThreadPanelViewState,
  type ThreadPanelMainView,
} from '@/features/thread/runtime/thread-panel'
import { selectEventAndDismissPreview } from '@/features/thread/runtime/thread-panel/useThreadPanelViewState'
import { useRequestSummary, useHistoricalRequestPreview } from '@/features/thread/runtime/queries/useRequestSummary'
import type { ThreadProjection } from '@/features/thread/runtime/useThreadProjection'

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

  const localThread = controller.thread?.branchSettings?.driver === 'local'
  const summaryEnabled = mode === 'debug' && controller.thread != null && !localThread

  // 请求摘要只取决于线程历史：身份由版本、head 与当前活动调用身份构成，
  // 不跟随目录、模型或环境草稿变化；连续 model -> tool -> 下一 model 期间调用身份改变仍会刷新。
  const summaryIdentity = useMemo(
    () =>
      [
        controller.thread?.version ?? '',
        controller.thread?.headEntryId ?? '',
        controller.activeAssistantOutput?.generationId ?? '',
        controller.activeAssistantOutput?.requestHeadEntryId ?? '',
      ].join('|'),
    [controller.activeAssistantOutput, controller.thread],
  )

  const {
    summary,
    loading: summaryLoading,
    error: summaryError,
  } = useRequestSummary(threadId, summaryEnabled, summaryIdentity)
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
          onSelectedEventIdChange={selectEventAndDismissPreview(selectEvent, historicalPreview.dismiss)}
          bodyRef={eventsBodyRef}
          initialScrollTop={initialEventsScrollTop}
          summary={summary}
          summaryLoading={summaryLoading}
          summaryError={summaryError ? t('ai.runtime.debug.previewLoadFailed') : null}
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
    summary,
    mainView,
  }
}
