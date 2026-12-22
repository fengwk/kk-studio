import { ArrowUpRight, CircleCheck, CircleSlash, CircleX } from 'lucide-react'
import { useState } from 'react'
import type { JobReceipt } from '../../thread-timeline/job-facts'
import { ThreadInspectionButton } from '../../panes/ThreadInspectionButton'
import { ThreadDisclosure } from './ThreadDisclosure'
import { SystemMessageBody } from './SystemMessageBody'
import { discloseText, ERROR_COLLAPSED_LINES } from './disclosure-policy'
import { useI18n } from '@/shared/i18n'
import './subagent-receipt.css'

export function JobReceiptCard({ job }: { job: JobReceipt }) {
  const { t } = useI18n()
  const [expanded, setExpanded] = useState(false)
  const failed = ['FAILED', 'TIMED_OUT', 'UNKNOWN'].includes(job.status)
  const cancelled = job.status === 'CANCELLED'
  const Icon = failed ? CircleX : cancelled ? CircleSlash : CircleCheck
  const agent = job.agent || t(job.kind === 'SHELL' ? 'ai.runtime.job.command' : 'ai.runtime.job.task')
  const state = t(`ai.runtime.job.status.${job.status}`)
  const error = failed && job.error ? discloseText(job.error, expanded ? -1 : ERROR_COLLAPSED_LINES).text : null
  return <ThreadDisclosure
    className={`thread-notification thread-subagent-receipt${cancelled ? ' thread-subagent-receipt-cancelled' : ''}`}
    data-entry-kind="notification" data-notification-kind="JOB_RESULT"
    tone={failed ? 'error' : 'info'} expanded={expanded} onExpandedChange={setExpanded}
    hasDetails={Boolean(job.report || job.error)} label={`${agent} · ${job.title} · ${state}`}
    header={<span className="thread-subagent-receipt-summary">
      <span className={`thread-subagent-receipt-state is-${failed ? 'error' : cancelled ? 'cancelled' : 'completed'}`} title={state} aria-label={state}><Icon aria-hidden="true" /></span>
      {' '}<span className="thread-subagent-receipt-agent">{agent}</span>{' · '}{job.title}
    </span>}
    error={error ? <div className="thread-disclosure-error">{error}</div> : undefined}
    body={expanded ? <>
      {job.report ? <SystemMessageBody content={job.report} /> : null}
      {!failed && job.error ? <div className="thread-subagent-receipt-cancelled">{job.error}</div> : null}
    </> : undefined}
    actions={job.childThreadId ? <ThreadInspectionButton className="thread-subagent-receipt-source" threadId={job.childThreadId}>
      <ArrowUpRight aria-hidden="true" /><span>{t('ai.runtime.notification.entry.viewSubagentExecution')}</span>
    </ThreadInspectionButton> : undefined}
  />
}
