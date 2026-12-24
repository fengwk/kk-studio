import { formatModelLabel } from '@/features/catalog'
import { Badge } from '@/shared/ui/data/Badge'
import { KeyValue, KeyValueRow } from '@/shared/ui/data/KeyValue'
import { Mono } from '@/shared/ui/data/Mono'
import { RequestHistorySummary } from '@/features/thread/runtime/thread-panel/RequestHistorySummary'
import type { ThreadModelRequestDebugData } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { useI18n } from '@/shared/i18n'

export function ThreadModelRequestDebug({ debug }: { debug: ThreadModelRequestDebugData }) {
  const { t } = useI18n()
  return (
    <div className="thread-model-request-debug">
      <KeyValue className="thread-debug-meta">
        <KeyValueRow label={t('ai.runtime.debug.modelLabel')}>
          <Mono>{formatModelLabel(debug.model.modelName, debug.model.variant)}</Mono>
        </KeyValueRow>
        <KeyValueRow label={t('ai.runtime.debug.environmentLabel')}>
          <Badge tone="neutral">
            {debug.environmentName || t('ai.runtime.debug.noEnvironmentSelected')}
          </Badge>
        </KeyValueRow>
      </KeyValue>

      {debug.historySummary != null ? (
        <RequestHistorySummary summary={debug.historySummary} />
      ) : (
        <div className="thread-debug-placeholder" data-testid="thread-debug-summary-empty">
          <p>{t('ai.runtime.debug.noSummary')}</p>
        </div>
      )}
    </div>
  )
}
