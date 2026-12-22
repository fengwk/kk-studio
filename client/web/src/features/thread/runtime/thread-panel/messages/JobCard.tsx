import { formatDurationMillis } from '@/shared/lib/duration-format'
import { useContext, useEffect, useRef, useState } from 'react'
import { CircleCheck, CircleSlash, CircleX, LoaderCircle } from 'lucide-react'
import type { JobCardView } from '../../thread-timeline/job-views'
import type { ToolDialogueMessage } from '../../thread-timeline/thread-timeline-types'
import { JobViewsContext, jobAnchorId } from './JobViewsContext'
import { ThreadDisclosure } from './ThreadDisclosure'
import { ThreadInspectionButton } from '../../panes/ThreadInspectionButton'
import { SystemMessageBody } from './SystemMessageBody'
import { TaskToolRenderer } from './TaskToolRenderer'
import { canonicalTool } from './tool-message-view'
import { parseToolArguments } from './tool-previews'
import { useI18n } from '@/shared/i18n'
import './job-card.css'

function JobElapsed({ startedAt, endedAt, active }: { startedAt: number | null; endedAt: number | null; active: boolean }) {
  const [now, setNow] = useState(Date.now)
  useEffect(() => {
    if (!active) return
    let timer: ReturnType<typeof setInterval> | undefined
    const sync = () => {
      clearInterval(timer)
      if (!document.hidden) {
        setNow(Date.now())
        timer = setInterval(() => setNow(Date.now()), 1000)
      }
    }
    document.addEventListener('visibilitychange', sync)
    sync()
    return () => { clearInterval(timer); document.removeEventListener('visibilitychange', sync) }
  }, [active])
  if (startedAt == null || (!active && endedAt == null)) return null
  return <span>{formatDurationMillis(Math.max(0, Math.floor(((endedAt ?? now) - startedAt) / 1000)) * 1000)}</span>
}

export function JobCard({ job, call, identity }: { job: JobCardView; call: ToolDialogueMessage; identity: string }) {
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
  const canonical = canonicalTool(call)
  const command = parseToolArguments(canonical.arguments).values.command
  const agent = job.kind === 'SHELL' ? `$ ${typeof command === 'string' ? command.split(/\r?\n/)[0] : job.title}` : job.agent || t('ai.runtime.job.task')
  const Icon = active ? LoaderCircle : failed ? CircleX : job.status === 'CANCELLED' ? CircleSlash : CircleCheck
  const activity = active ? [job.activity, job.model,
    job.turns == null ? null : t('ai.runtime.job.turns', { count: job.turns }),
    job.toolCalls == null ? null : t('ai.runtime.job.tools', { count: job.toolCalls }),
  ].filter(Boolean).join(' · ') : ''
  async function stop() {
    if (pendingRef.current || !runtime.threadId || !runtime.turnId || !runtime.onCancelJob) return
    pendingRef.current = true
    setPending(true)
    setError(null)
    try { await runtime.onCancelJob(job.jobId) }
    catch (cause) { setError(cause instanceof Error ? cause.message : String(cause)) }
    finally { pendingRef.current = false; setPending(false) }
  }
  return <div id={jobAnchorId(identity)} tabIndex={-1} className="thread-job-card">
    <span className="thread-job-announcement" aria-live="polite">{announcement}</span>
    <ThreadDisclosure expanded={expanded} onExpandedChange={setExpanded} tone={failed ? 'error' : 'neutral'}
      hasDetails={Boolean(job.report || call.arguments)} label={`${agent} · ${job.title} · ${status}`}
      header={<span className="thread-job-header"><Icon size={14} aria-label={status} /><strong>{agent}</strong><span className="thread-job-title" title={job.title}>{job.title}</span><JobElapsed startedAt={job.startedAt} endedAt={job.endedAt} active={active} /></span>}
      actions={<>
        {job.childThreadId ? <ThreadInspectionButton threadId={job.childThreadId}>{t('ai.runtime.notification.entry.viewSubagentExecution')}</ThreadInspectionButton> : null}
        {job.stoppable && active ? <button type="button" disabled={pending || job.status === 'STOPPING' || !runtime.turnId || !runtime.threadId || !runtime.onCancelJob} onClick={() => void stop()}>{pending || job.status === 'STOPPING' ? t('ai.runtime.job.status.STOPPING') : t('ai.runtime.job.stop')}</button> : null}
      </>}
      preview={activity ? <div>{activity}</div> : undefined}
      error={error || (failed && job.error) ? <div className="thread-disclosure-error" role="alert">{error ?? job.error?.split(/\r?\n/)[0]}</div> : undefined}
      body={expanded ? <><TaskToolRenderer message={call} />{job.report ? <SystemMessageBody content={job.report} /> : null}{job.error ? <div>{job.error}</div> : null}</> : undefined}
    />
  </div>
}
