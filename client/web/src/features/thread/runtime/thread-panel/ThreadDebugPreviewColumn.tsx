import { AlertCircle } from 'lucide-react'
import { ThreadModelRequestDebug } from '@/features/thread/runtime/thread-panel/ThreadModelRequestDebug'
import type { ThreadModelRequestDebugData } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { useI18n } from '@/shared/i18n'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'

/**
 * Debug 预览列：本次调用的请求结构摘要、模型选择与环境。
 *
 * loading/error 是独立的读取状态，不被吞成「暂无请求预览数据」空态。
 */
export function ThreadDebugPreviewColumn({
  tabId,
  tabPanelId,
  wide,
  debug,
  loading,
  error,
}: {
  tabId: string
  tabPanelId: string
  wide: boolean
  debug?: ThreadModelRequestDebugData | null
  loading: boolean
  error: string | null
}) {
  const { t } = useI18n()
  return (
    <section
      id={tabPanelId}
      role={wide ? undefined : 'tabpanel'}
      aria-labelledby={wide ? undefined : tabId}
      aria-label={wide ? t('ai.runtime.debug.tabPreview') : undefined}
      className="thread-debug-col thread-debug-col-preview"
    >
      {debug ? (
        <ThreadModelRequestDebug debug={debug} />
      ) : loading ? (
        <div className="thread-debug-placeholder" data-testid="thread-debug-preview-loading">
          <LoadingIndicator label={t('ai.runtime.debug.previewLoading')} />
        </div>
      ) : error ? (
        <div
          role="alert"
          className="thread-debug-placeholder thread-debug-preview-load-error"
          data-testid="thread-debug-preview-error"
        >
          <AlertCircle size={14} aria-hidden="true" />
          <p>{error}</p>
        </div>
      ) : (
        <div className="thread-debug-placeholder">
          <p>{t('ai.runtime.debug.noPreview')}</p>
        </div>
      )}
    </section>
  )
}
