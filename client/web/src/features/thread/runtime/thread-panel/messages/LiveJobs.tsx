import { useContext } from 'react'
import { useI18n } from '@/shared/i18n'
import { JobViewsContext } from './JobViewsContext'
import { JobCard } from './JobCard'

/** Snapshot jobs remain reachable even when their dispatch is outside loaded history. */
export function LiveJobs() {
  const { t } = useI18n()
  const runtime = useContext(JobViewsContext)
  const anchored = new Set([...runtime.byToolCall.values()].map(job => job.jobId))
  if (!runtime.jobs.some(job => !anchored.has(job.jobId))) return null
  return <details>
    <summary>{t('ai.runtime.job.liveTasks', { count: runtime.jobs.length })}</summary>
    {runtime.jobs.map(job => <JobCard key={job.jobId} identity={`live:${job.jobId}`}
      job={{ ...job, endedAt: null, report: null, error: null }} />)}
  </details>
}
