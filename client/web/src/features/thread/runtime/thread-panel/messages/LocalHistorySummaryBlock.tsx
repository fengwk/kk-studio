import { Terminal } from 'lucide-react'
import type {
  LocalHistorySummary,
  LocalHistorySummaryNativeToolSummary,
  LocalHistorySummaryPresence,
  LocalHistorySummaryStatus,
} from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import './local-history-summary.css'

/** Read-only rendering of the server's explicitly shared Local history projection. */
export function LocalHistorySummaryBlock({ summary }: { summary: LocalHistorySummary }) {
  const { t } = useI18n()
  const shownCount = summary.nativeTools.length
  const extraCount = Math.max(0, summary.nativeToolCallCount - shownCount)

  return (
    <section className="thread-local-history" aria-label={t('ai.runtime.localHistory.label')}>
      {summary.sharedContextInjected ? (
        <p className="thread-local-history-context">{t('ai.runtime.localHistory.injectedContext')}</p>
      ) : null}
      {summary.nativeToolCallCount > 0 || shownCount > 0 ? (
        <div className="thread-local-history-tools">
          <h3 className="thread-local-history-heading">
            <Terminal aria-hidden="true" />
            {t('ai.runtime.localHistory.tools')}
          </h3>
          {shownCount > 0 ? (
            <ul className="thread-local-history-list" aria-label={t('ai.runtime.localHistory.toolList')}>
              {summary.nativeTools.map((tool, index) => (
                <li className="thread-local-history-item" key={`${tool.toolName}-${index}`}>
                  <div className="thread-local-history-item-heading">
                    <strong>{formatToolName(tool.toolName)}</strong>
                    <span className={`thread-local-history-status status-${tool.status.toLowerCase()}`}>
                      {statusLabel(tool.status, t)}
                    </span>
                  </div>
                  <dl className="thread-local-history-details">
                    <SummaryDetail label={t('ai.runtime.localHistory.input')} value={presenceLabel(tool.inputSummary, t)} />
                    <SummaryDetail label={t('ai.runtime.localHistory.output')} value={presenceLabel(tool.outputSummary, t)} />
                    {tool.exitCode != null ? (
                      <SummaryDetail label={t('ai.runtime.localHistory.exitCode')} value={String(tool.exitCode)} />
                    ) : null}
                    {tool.fileChangeCount > 0 ? (
                      <SummaryDetail
                        label={t('ai.runtime.localHistory.fileChanges')}
                        value={String(tool.fileChangeCount)}
                      />
                    ) : null}
                  </dl>
                </li>
              ))}
            </ul>
          ) : null}
          {extraCount > 0 ? (
            <p className="thread-local-history-more">{t('ai.runtime.localHistory.more', { count: extraCount })}</p>
          ) : null}
        </div>
      ) : null}
    </section>
  )
}

function SummaryDetail({ label, value }: { label: string; value: string }) {
  return (
    <div className="thread-local-history-detail">
      <dt>{label}</dt>
      <dd>{value}</dd>
    </div>
  )
}

function formatToolName(name: LocalHistorySummaryNativeToolSummary['toolName']): string {
  if (name === 'MCP') return 'MCP'
  return name.toLowerCase().replaceAll('_', ' ').replace(/\b\w/gu, (letter) => letter.toUpperCase())
}

function presenceLabel(presence: LocalHistorySummaryPresence, t: ReturnType<typeof useI18n>['t']): string {
  switch (presence) {
    case 'RECORDED':
      return t('ai.runtime.localHistory.recorded')
    case 'EMPTY':
      return t('ai.runtime.localHistory.empty')
    case 'NOT_RECORDED':
      return t('ai.runtime.localHistory.notRecorded')
  }
}

function statusLabel(status: LocalHistorySummaryStatus, t: ReturnType<typeof useI18n>['t']): string {
  switch (status) {
    case 'RUNNING':
      return t('ai.runtime.localHistory.status.running')
    case 'COMPLETED':
      return t('ai.runtime.localHistory.status.completed')
    case 'FAILED':
      return t('ai.runtime.localHistory.status.failed')
    case 'CANCELLED':
      return t('ai.runtime.localHistory.status.cancelled')
    case 'UNKNOWN':
      return t('ai.runtime.localHistory.status.unknown')
  }
}
