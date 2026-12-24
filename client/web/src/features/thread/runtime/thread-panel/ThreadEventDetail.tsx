import { useContext, useEffect, useRef, type KeyboardEvent, type RefObject } from 'react'
import { KeyValue, KeyValueRow } from '@/shared/ui/data/KeyValue'
import { Code } from '@/shared/ui/data/Mono'
import { Eye, LoaderCircle } from 'lucide-react'
import type { ThreadEventRecord } from '@/features/thread/runtime/thread-timeline/thread-events'
import { useI18n } from '@/shared/i18n'
import { SKILLS_SECTION } from '@/shared/lib/system-section-labels'
import { SystemSectionContext } from '@/features/thread/runtime/thread-panel/messages/system-section-context'
import { Button } from '@/shared/ui/controls/Button'

/**
 * 只读 Event 详情视图：位于 Debug 视图详情列。
 * 展示选中事件的结构化详情字段与原始 payload JSON，由详情列单列整体纵向滚动。
 *
 * 选中的是历史 ASSISTANT 模型调用 Entry，或携带真实模型输出 metadata 的 COMPACTION 结果时，
 * 额外提供按需读取「该次调用之前的请求前缀」的入口：它只是一次只读 GET 预览，不会发生任何写入或重放。
 */
export function ThreadEventDetail({
  record,
  onClose,
  panelRef,
  autoFocusPanel = true,
  restorePreviewFocus = false,
  onRequestHistoricalPreview,
  historicalPreviewLoading = false,
}: {
  record: ThreadEventRecord
  onClose: () => void
  panelRef?: RefObject<HTMLElement | null>
  autoFocusPanel?: boolean
  restorePreviewFocus?: boolean
  onRequestHistoricalPreview?: (entryId: string) => void
  historicalPreviewLoading?: boolean
}) {
  const { t } = useI18n()
  const renderSection = useContext(SystemSectionContext)
  const internalPanelRef = useRef<HTMLElement | null>(null)
  const resolvedPanelRef = panelRef ?? internalPanelRef
  const previewBtnRef = useRef<HTMLButtonElement>(null)

  useEffect(() => {
    if (restorePreviewFocus) {
      const target = previewBtnRef.current ?? resolvedPanelRef.current
      target?.focus({ preventScroll: true })
      return
    }
    if (autoFocusPanel) {
      resolvedPanelRef.current?.focus({ preventScroll: true })
    }
  }, [autoFocusPanel, resolvedPanelRef, restorePreviewFocus])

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

  const entryId = record.entryId
  // 历史入口以模型输出来源（assistantMetadata）判定，与后端准入一致：普通与含 tool_call 的
  // ASSISTANT、带 metadata 的压缩输出同样可读取；错误/中止/失败重试不可，但绝不因此断言从未调用。
  const canPreviewHistoricalRequest =
    record.historicalPreviewEligible === true &&
    entryId != null &&
    onRequestHistoricalPreview != null
  const historicalPreviewUnsupported =
    !canPreviewHistoricalRequest &&
    record.entryId != null &&
    (record.kind === 'ASSISTANT_ERROR' ||
      record.kind === 'ASSISTANT_ABORTED' ||
      record.kind === 'MODEL_ATTEMPT_FAILURE')

  return (
    <section
      ref={resolvedPanelRef}
      tabIndex={-1}
      data-ui-focus="none"
      className="thread-event-detail"
      aria-label={t('ai.runtime.event.detailTitle')}
      onKeyDown={handleKeyDown}
    >
      {record.details.length > 0 ? (
        <KeyValue>
          {record.details.map((row, index) => (
            <KeyValueRow key={`${row.label}-${index}`} label={row.label}>
              {row.value}
            </KeyValueRow>
          ))}
        </KeyValue>
      ) : null}
      {record.turnSkills !== undefined ? (
        <section className="thread-event-turn-skills" aria-label={t('ai.runtime.debug.turnSkills')}>
          <h4>{t('ai.runtime.debug.turnSkills')}</h4>
          {record.turnSkills === null
            ? <span className="thread-debug-empty-text">{t('ai.runtime.debug.none')}</span>
            : renderSection?.({ ...record.turnSkills, name: SKILLS_SECTION, label: t('ai.context.skills') })}
        </section>
      ) : null}
      {canPreviewHistoricalRequest ? (
        <div className="thread-event-detail-actions">
          <Button
            ref={previewBtnRef}
            variant="secondary"
            data-testid="historical-request-preview"
            title={t('ai.runtime.debug.historicalRequestHint')}
            aria-label={t('ai.runtime.debug.historicalRequestHint')}
            disabled={historicalPreviewLoading}
            onClick={() => onRequestHistoricalPreview(entryId)}
          >
            {historicalPreviewLoading ? (
              <LoaderCircle size={12} className="spin" aria-hidden="true" />
            ) : (
              <Eye size={12} aria-hidden="true" />
            )}
            <span>{t('ai.runtime.debug.historicalRequest')}</span>
          </Button>
        </div>
      ) : null}
      {historicalPreviewUnsupported ? (
        <div className="thread-event-detail-actions">
          <span className="thread-debug-empty-text">
            {t('ai.runtime.debug.historicalUnavailable')}
          </span>
        </div>
      ) : null}
      <Code className="thread-event-detail-payload" tabIndex={0}>{record.rawJson ?? record.summary}</Code>
    </section>
  )
}
