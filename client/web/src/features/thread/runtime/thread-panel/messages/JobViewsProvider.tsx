import { JobClock } from './JobClock'
import { useState, type ReactNode } from 'react'
import type { DialogueMessage } from '../../thread-timeline/thread-timeline-types'
import { createJobViewResolver } from '../../thread-timeline/job-views'
import { JobViewsContext, type JobRuntime } from './JobViewsContext'
const EMPTY_JOBS = [] as const
export function JobViewsProvider({ messages, runtime, children }: { messages: DialogueMessage[]; runtime?: JobRuntime; children: ReactNode }) {
  const [resolve] = useState(createJobViewResolver)
  const jobs = runtime?.jobs ?? EMPTY_JOBS
  const views = resolve(messages, jobs)
  return <JobViewsContext.Provider value={{ ...views, ...runtime, jobs }}><JobClock active={jobs.length > 0}>{children}</JobClock></JobViewsContext.Provider>
}
