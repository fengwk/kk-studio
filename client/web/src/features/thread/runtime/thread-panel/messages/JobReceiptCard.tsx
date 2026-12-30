import { JobViewsContext, jobAnchorId } from './JobViewsContext'
import { ArrowUpRight, CircleCheck, CircleSlash, CircleX } from 'lucide-react'
import { useContext, useState } from 'react'
import type { JobReceipt } from '../../thread-timeline/job-facts'
import { ThreadInspectionButton } from '../../panes/ThreadInspectionButton'
import { LocalSubagentButton } from '../../local-subagents/LocalSubagentButton'
import { ThreadDisclosure } from './ThreadDisclosure'
import { JobReport } from './JobReport'
import { discloseText, ERROR_COLLAPSED_LINES } from './disclosure-policy'
import { useI18n } from '@/shared/i18n'
import './job-receipt.css'

export function JobReceiptCard({ job, messageId }: { job: JobReceipt; messageId?: string }) {
  const { t } = useI18n()
  const [expanded, setExpanded] = useState(false)
  const views = useContext(JobViewsContext)
  const failed = ['FAILED', 'TIMED_OUT', 'UNKNOWN'].includes(job.status)
  const cancelled = job.status === 'CANCELLED'
  const Icon = failed ? CircleX : cancelled ? CircleSlash : CircleCheck
  const agent = job.agent || t(job.kind === 'SHELL' ? 'ai.runtime.job.command' : 'ai.runtime.job.task')
  const state = t(`ai.runtime.job.status.${job.status}`)
  const error = failed && job.error ? discloseText(job.error, expanded ? -1 : ERROR_COLLAPSED_LINES).text : null
  if (messageId && views.anchoredReceipts.has(messageId)) {
    return <button type="button" className="thread-job-receipt-link" onClick={() => {
      const key = views.receiptTargets.get(messageId)
      const element = key ? document.getElementById(jobAnchorId(views.anchorScope, key)) : null
      element?.scrollIntoView({ block: 'nearest', behavior: 'smooth' })
      element?.focus({ preventScroll: true })
    }}><Icon size={14} aria-hidden="true" />{agent} · {job.title} · {state}</button>
  }
  return <ThreadDisclosure
    className={`thread-notification thread-job-receipt${cancelled ? ' thread-job-receipt-cancelled' : ''}`}
    data-entry-kind="notification" data-notification-kind="JOB_RESULT"
    tone={failed ? 'error' : 'info'} expanded={expanded} onExpandedChange={setExpanded}
    hasDetails={Boolean(job.report || job.error)} label={`${agent} · ${job.title} · ${state}`}
    header={<span className="thread-job-receipt-summary">
      <span className={`thread-job-receipt-state is-${failed ? 'error' : cancelled ? 'cancelled' : 'completed'}`} title={state} aria-label={state}><Icon aria-hidden="true" /></span>
      {' '}<span className="thread-job-receipt-agent">{agent}</span>{' · '}{job.title}
    </span>}
    error={error ? <div className="thread-disclosure-error">{error}</div> : undefined}
    body={expanded ? <>
      <JobReport kind={job.kind} report={job.report} />
      {!failed && job.error ? <div className="thread-job-receipt-cancelled">{job.error}</div> : null}
    </> : undefined}
    actions={job.childThreadId ? <ThreadInspectionButton className="thread-job-receipt-source" threadId={job.childThreadId}>
      <ArrowUpRight aria-hidden="true" /><span>{t('ai.runtime.notification.entry.viewSubagentExecution')}</span>
    </ThreadInspectionButton> : job.source === 'NATIVE' && job.kind !== 'SHELL' ? <LocalSubagentButton toolCallId={job.toolCallId} jobId={job.jobId} /> : undefined}
  />
}
