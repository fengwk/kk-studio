import { JobClock } from './JobClock'
import { useId, useMemo, useState, type ReactNode } from 'react'
import type { DialogueMessage } from '../../thread-timeline/thread-timeline-types'
import { createJobViewResolver } from '../../thread-timeline/job-views'
import { JobViewsContext, type JobRuntime } from './JobViewsContext'
const EMPTY_JOBS = [] as const
export function JobViewsProvider({ messages, runtime, children }: { messages: DialogueMessage[]; runtime?: JobRuntime; children: ReactNode }) {
  const anchorScope = useId()
  const [resolve] = useState(createJobViewResolver)
  const { jobs = EMPTY_JOBS, threadId, controlId, onCancelJob } = runtime ?? {}
  const views = resolve(messages, jobs)
  const value = useMemo(() => ({ ...views, anchorScope, jobs, threadId, controlId, onCancelJob }),
    [views, anchorScope, jobs, threadId, controlId, onCancelJob])
  return <JobViewsContext.Provider value={value}><JobClock active={jobs.length > 0}>{children}</JobClock></JobViewsContext.Provider>
}
