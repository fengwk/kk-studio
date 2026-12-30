import { useContext } from 'react'
import { useI18n } from '@/shared/i18n'
import { jobIdentityKey } from '@/shared/api/job-identity'
import { JobViewsContext } from './JobViewsContext'
import { JobCard } from './JobCard'

/** Snapshot jobs remain reachable even when their dispatch is outside loaded history. */
export function LiveJobs() {
  const { t } = useI18n()
  const runtime = useContext(JobViewsContext)
  const anchored = new Set([...runtime.byToolCall.values()].map(jobIdentityKey))
  const missing = runtime.jobs.filter(job => !anchored.has(jobIdentityKey(job)))
  if (missing.length === 0) return null
  return <details className="thread-live-jobs">
    <summary>{t('ai.runtime.job.liveTasks', { count: missing.length })}</summary>
    {missing.map(job => <JobCard key={jobIdentityKey(job)} identity={`live:${jobIdentityKey(job)}`}
      job={{ ...job, endedAt: null, report: null, error: null }} />)}
  </details>
}
