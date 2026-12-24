import { formatModelLabel } from '@/features/catalog'
import { AlertCircle } from 'lucide-react'
import { Badge } from '@/shared/ui/data/Badge'
import { Code, Mono } from '@/shared/ui/data/Mono'
import { KeyValue, KeyValueRow } from '@/shared/ui/data/KeyValue'
import type { ThreadModelRequestDebugData } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { useI18n } from '@/shared/i18n'

export function ThreadModelRequestDebug({ debug }: { debug: ThreadModelRequestDebugData }) {
  const { t } = useI18n()
  return (
    <div className="thread-model-request-debug">
      {debug.planningError ? (
        <div role="alert" className="thread-debug-planning-error">
          <AlertCircle size={14} aria-hidden="true" />
          <span>{t('ai.runtime.debug.planningError')}: {debug.planningError}</span>
        </div>
      ) : null}

      {debug.historySummary != null ? (
        <div className="thread-debug-section">
          <div className="thread-debug-section-header">
            {t('ai.runtime.debug.inspector.requestBodyJson')}
          </div>
          <Code className="thread-debug-summary-body" tabIndex={0}>
            {JSON.stringify(debug.historySummary, null, 2)}
          </Code>
        </div>
      ) : null}

      <footer className="thread-debug-section thread-debug-environment">
        <KeyValue>
          <KeyValueRow label={t('ai.runtime.debug.inspector.modelName')}>
            <Mono>{formatModelLabel(debug.model.modelName, debug.model.variant)}</Mono>
          </KeyValueRow>
          <KeyValueRow label={t('ai.runtime.debug.plannedToolEnvironment')}>
            <Badge tone="neutral">
              {debug.environmentName || t('ai.runtime.debug.noEnvironmentSelected')}
            </Badge>
          </KeyValueRow>
        </KeyValue>
      </footer>
    </div>
  )
}
