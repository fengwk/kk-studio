import { Code } from '@/shared/ui/data/Mono'
import { useI18n } from '@/shared/i18n'
import type { ThreadRequestSummaryMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'

/** 实时预览与历史请求预览共用的结构摘要展示。 */
export function RequestHistorySummary({
  messages,
  testId,
}: {
  messages: ThreadRequestSummaryMessage[]
  testId?: string
}) {
  const { t } = useI18n()
  return (
    <div className="thread-debug-section">
      <div className="thread-debug-section-header">
        {t('ai.runtime.debug.requestHistorySummaryJson')}
      </div>
      <Code className="thread-debug-summary-body" tabIndex={0} data-testid={testId}>
        {JSON.stringify({ messages }, null, 2)}
      </Code>
    </div>
  )
}
