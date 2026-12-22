import { useContext } from 'react'
import { useI18n } from '@/shared/i18n'
import { JobViewsContext } from './JobViewsContext'
import { JobCard } from './JobCard'

/** Snapshot jobs remain reachable even when their dispatch is outside loaded history. */
export function LiveJobs() {
  const { t } = useI18n()
  const runtime = useContext(JobViewsContext)
  const anchored = new Set([...runtime.byToolCall.values()].map(job => job.jobId))
  const missing = runtime.jobs.filter(job => !anchored.has(job.jobId))
  if (missing.length === 0) return null
  return <details className="thread-live-jobs">
    <summary>{t('ai.runtime.job.liveTasks', { count: missing.length })}</summary>
    {missing.map(job => <JobCard key={job.jobId} identity={`live:${job.jobId}`}
      job={{ ...job, endedAt: null, report: null, error: null }} />)}
  </details>
}
