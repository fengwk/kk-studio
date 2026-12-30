import { Button } from '@/shared/ui/controls/Button'
import { useContext, useEffect, useRef, useState } from 'react'
import { CircleCheck, CircleSlash, CircleX, LoaderCircle } from 'lucide-react'
import type { JobCardView } from '../../thread-timeline/job-views'
import type { ToolDialogueMessage } from '../../thread-timeline/thread-timeline-types'
import { JobViewsContext, jobAnchorId } from './JobViewsContext'
import { useJobClock } from './job-clock-context'
import { ThreadDisclosure } from './ThreadDisclosure'
import { ThreadInspectionButton } from '../../panes/ThreadInspectionButton'
import { LocalSubagentButton } from '../../local-subagents/LocalSubagentButton'
import { JobReport } from './JobReport'
import { ToolOutputViewport } from './ToolOutputViewport'
import { TaskToolRenderer } from './TaskToolRenderer'
import { canonicalTool } from './tool-message-view'
import { parseToolArguments } from './tool-previews'
import { useI18n } from '@/shared/i18n'
import './job-card.css'

function JobElapsed({ startedAt, endedAt, deadlineAt, active }: { startedAt: number | null; endedAt: number | null; deadlineAt: number | null; active: boolean }) {
  const now = useJobClock()
  if (startedAt == null || (!active && endedAt == null)) return null
  return <span>{formatSeconds(Math.max(0, Math.floor(((endedAt ?? now) - startedAt) / 1000)))}{deadlineAt == null ? null : ` / ${formatSeconds(Math.max(0, Math.round((deadlineAt - startedAt) / 1000)))}`}</span>
}

/** 任务时长：整秒，最多两级单位。 */
function formatSeconds(seconds: number): string {
  const [hours, minutes, rest] = [Math.floor(seconds / 3600), Math.floor(seconds / 60) % 60, seconds % 60]
  if (hours > 0) return `${hours}h${minutes ? ` ${minutes}m` : ''}`
  return minutes > 0 ? `${minutes}m${rest ? ` ${rest}s` : ''}` : `${rest}s`
}

export function JobCard({ job, call, identity }: { job: JobCardView; call?: ToolDialogueMessage; identity: string }) {
  const { t } = useI18n()
  const runtime = useContext(JobViewsContext)
  const [expanded, setExpanded] = useState(false)
  const [pending, setPending] = useState(false)
  const pendingRef = useRef(false)
  const [error, setError] = useState<string | null>(null)
  const active = job.status === 'RUNNING' || job.status === 'STOPPING'
  const failed = ['FAILED', 'TIMED_OUT', 'UNKNOWN'].includes(job.status)
  const status = t(`ai.runtime.job.status.${job.status}`)
  const previousStatus = useRef(job.status)
  const [announcement, setAnnouncement] = useState('')
  useEffect(() => {
    if (previousStatus.current !== job.status) setAnnouncement(status)
    previousStatus.current = job.status
  }, [job.status, status])
  const canonical = call ? canonicalTool(call) : null
  const command = canonical ? parseToolArguments(canonical.arguments).values.command : undefined
  const agent = job.kind === 'SHELL'
    ? `$ ${typeof command === 'string' ? command.split(/\r?\n/)[0] : job.title}`
    : job.agent || t('ai.runtime.job.task')
  const Icon = active ? LoaderCircle : failed ? CircleX : job.status === 'CANCELLED' ? CircleSlash : CircleCheck
  const activity = active ? [job.activity ?? (job.waitingJobs == null ? null : t('ai.runtime.job.waitingJobs', { count: job.waitingJobs })), job.model,
    job.turns == null ? null : t('ai.runtime.job.turns', { count: job.turns }),
    job.toolCalls == null ? null : t('ai.runtime.job.tools', { count: job.toolCalls }),
  ].filter(Boolean).join(' · ') : ''
  async function stop() {
    if (pendingRef.current || !runtime.threadId || !runtime.controlId || !runtime.onCancelJob) return
    pendingRef.current = true
    setPending(true)
    setError(null)
    try { await runtime.onCancelJob({ source: job.source, jobId: job.jobId }) }
    catch (cause) { setError(cause instanceof Error ? cause.message : String(cause)) }
    finally { pendingRef.current = false; setPending(false) }
  }
  return <div id={jobAnchorId(runtime.anchorScope, identity)} tabIndex={-1} className="thread-job-card">
    <span className="thread-job-announcement" aria-live="polite">{announcement}</span>
    <ThreadDisclosure expanded={expanded} onExpandedChange={setExpanded} tone={failed ? 'error' : 'neutral'}
      hasDetails={Boolean(job.report || job.error || (job.kind === 'SHELL' ? typeof command === 'string' && command.includes('\n') : call?.arguments))} label={`${agent} · ${job.title} · ${status}`}
      header={<span className="thread-job-header"><Icon size={14} aria-label={status} /><strong>{agent}</strong>{command === undefined && job.kind === 'SHELL' ? null : <span className="thread-job-title" title={job.title}>{job.title}</span>}<JobElapsed startedAt={job.startedAt} endedAt={job.endedAt} deadlineAt={job.deadlineAt} active={active} /></span>}
      actions={<>
        {job.childThreadId ? <ThreadInspectionButton threadId={job.childThreadId}>{t('ai.runtime.notification.entry.viewSubagentExecution')}</ThreadInspectionButton>
          : job.source === 'NATIVE' && job.kind !== 'SHELL' ? <LocalSubagentButton toolCallId={call?.toolCallId} jobId={job.jobId} /> : null}
        {job.stoppable && active ? <Button variant="secondary" size="compact" className="thread-job-stop" disabled={pending || job.status === 'STOPPING' || !runtime.controlId || !runtime.threadId || !runtime.onCancelJob} onClick={() => void stop()}>{pending || job.status === 'STOPPING' ? t('ai.runtime.job.status.STOPPING') : t('ai.runtime.job.stop')}</Button> : null}
      </>}
      preview={activity ? <div>{activity}</div> : undefined}
      error={error || (failed && job.error) ? <div className="thread-disclosure-error" role="alert">{error ?? job.error?.split(/\r?\n/)[0]}</div> : undefined}
      body={expanded ? <>
        {job.kind === 'SHELL'
          ? typeof command === 'string' && command.includes('\n') ? <ToolOutputViewport bounded={false}>{command}</ToolOutputViewport> : null
          : call ? <TaskToolRenderer message={call} /> : null}
        <JobReport kind={job.kind} report={job.report} />
        {job.error ? <div>{job.error}</div> : null}
      </> : undefined}
    />
  </div>
}
