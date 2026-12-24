import { useEffect, useState, type KeyboardEvent, type RefObject } from 'react'
import { AlertCircle, ArrowLeft } from 'lucide-react'
import { Badge } from '@/shared/ui/data/Badge'
import { Button } from '@/shared/ui/controls/Button'
import { KeyValue, KeyValueRow } from '@/shared/ui/data/KeyValue'
import { Code, Mono } from '@/shared/ui/data/Mono'
import { ThreadEventDetail } from '@/features/thread/runtime/thread-panel/ThreadEventDetail'
import type { ThreadEventRecord } from '@/features/thread/runtime/thread-timeline/thread-events'
import type { ThreadProviderRequestPreviewData } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { formatByteCount } from '@/shared/lib/format-bytes'
import { formatRawJsonText } from '@/features/thread/runtime/thread-timeline/payload-json'
import { useI18n } from '@/shared/i18n'

/**
 * Debug 详情列：按优先级展示历史请求预览或选中事件详情。
 *
 * 历史预览（只读、由事件列表按需读取）优先于事件详情；两者都没有时给出「未选择」占位。
 */
export function ThreadDebugDetailColumn({
  tabId,
  tabPanelId,
  wide,
  selectedRecord,
  historicalPreview,
  historicalPreviewError,
  historicalPreviewLoading,
  closeButtonRef,
  detailPanelRef,
  onClose,
  onDismissHistoricalPreview,
  onRequestHistoricalPreview,
}: {
  tabId: string
  tabPanelId: string
  wide: boolean
  selectedRecord: ThreadEventRecord | null
  historicalPreview: ThreadProviderRequestPreviewData | null
  historicalPreviewError: string | null
  historicalPreviewLoading: boolean
  closeButtonRef: RefObject<HTMLButtonElement | null>
  detailPanelRef?: RefObject<HTMLElement | null>
  onClose: () => void
  onDismissHistoricalPreview?: () => void
  onRequestHistoricalPreview?: (entryId: string) => void
}) {
  const { t } = useI18n()
  const previewOpen = historicalPreview != null
  const [prevPreviewOpen, setPrevPreviewOpen] = useState(previewOpen)
  const [returningFromPreview, setReturningFromPreview] = useState(false)
  if (previewOpen !== prevPreviewOpen) {
    setPrevPreviewOpen(previewOpen)
    setReturningFromPreview(!previewOpen && prevPreviewOpen)
  }

  useEffect(() => {
    if (historicalPreview != null) {
      closeButtonRef.current?.focus({ preventScroll: true })
    }
  }, [historicalPreview, closeButtonRef])

  return (
    <section
      id={tabPanelId}
      role={wide ? undefined : 'tabpanel'}
      aria-labelledby={wide ? undefined : tabId}
      aria-label={wide ? t('ai.runtime.debug.tabDetail') : undefined}
      tabIndex={-1}
      className="thread-debug-col thread-debug-col-detail"
    >
      {historicalPreview != null ? (
        <HistoricalRequestPreview
          preview={historicalPreview}
          onClose={() => onDismissHistoricalPreview?.()}
          closeButtonRef={closeButtonRef}
        />
      ) : selectedRecord ? (
        <>
          {historicalPreviewError ? (
            <div role="alert" className="thread-debug-planning-error thread-debug-preview-error">
              <AlertCircle size={14} aria-hidden="true" />
              <span>{historicalPreviewError}</span>
            </div>
          ) : null}
          <ThreadEventDetail
            record={selectedRecord}
            onClose={onClose}
            panelRef={detailPanelRef}
            autoFocusPanel={!wide}
            restorePreviewFocus={returningFromPreview}
            onRequestHistoricalPreview={onRequestHistoricalPreview}
            historicalPreviewLoading={historicalPreviewLoading}
          />
        </>
      ) : (
        <div className="thread-debug-placeholder" data-testid="thread-debug-placeholder">
          <p>{t('ai.runtime.debug.noSelection')}</p>
        </div>
      )}
    </section>
  )
}

function HistoricalRequestPreview({
  preview,
  onClose,
  closeButtonRef,
}: {
  preview: ThreadProviderRequestPreviewData
  onClose: () => void
  closeButtonRef: RefObject<HTMLButtonElement | null>
}) {
  const { t } = useI18n()

  function handleKeyDown(event: KeyboardEvent<HTMLElement>) {
    if (event.nativeEvent.isComposing || event.keyCode === 229) {
      return
    }
    if (event.key === 'Escape') {
      event.preventDefault()
      event.stopPropagation()
      onClose()
    }
  }

  return (
    <section
      tabIndex={-1}
      className="thread-event-detail thread-debug-historical-preview"
      aria-label={t('ai.runtime.debug.inspector.historicalPreviewTitle')}
      data-testid="thread-debug-historical-preview"
      onKeyDown={handleKeyDown}
    >
      <div className="thread-debug-back-row">
        <Button
          ref={closeButtonRef}
          variant="secondary"
          size="compact"
          onClick={onClose}
        >
          <ArrowLeft size={14} aria-hidden="true" />
          <span>{t('ai.runtime.debug.backToDetail')}</span>
        </Button>
      </div>
      <div className="thread-debug-preview-badge">
        <Badge tone="neutral">{preview.kind}</Badge>
      </div>
      <KeyValue>
        <KeyValueRow label={t('ai.runtime.debug.inspector.modelName')}>
          <Mono>{preview.modelName || '—'}</Mono>
        </KeyValueRow>
        <KeyValueRow label={t('ai.runtime.debug.inspector.bodyByteSize')}>
          <Mono>{formatByteCount(preview.bodyByteSize)} ({preview.bodyByteSize} B)</Mono>
        </KeyValueRow>
        <KeyValueRow label={t('ai.runtime.debug.inspector.recordedAt')}>
          <Mono>{preview.generatedAt}</Mono>
        </KeyValueRow>
        <KeyValueRow label={t('ai.runtime.debug.inspector.sourceHeadEntryId')}>
          <Mono>{preview.sourceHeadEntryId || '—'}</Mono>
        </KeyValueRow>
        {preview.notice ? (
          <KeyValueRow label={t('ai.runtime.debug.inspector.previewNotice')}>
            {preview.notice}
          </KeyValueRow>
        ) : null}
      </KeyValue>
      <div className="thread-debug-payload-section">
        <span className="thread-debug-payload-title">
          {t('ai.runtime.debug.inspector.requestBodyJson')}
        </span>
        <Code
          className="thread-event-detail-payload"
          tabIndex={0}
          data-testid="preview-request-body"
        >
          {formatRawJsonText(preview.bodyJson)}
        </Code>
      </div>
    </section>
  )
}
