import { createContext } from 'react'
import type { HarnessJobDTO } from '@/shared/api/generated/contracts'
import type { JobViews } from '../../thread-timeline/job-views'

export interface JobRuntime { jobs: readonly HarnessJobDTO[]; threadId?: string; controlId?: string | null; onCancelJob?: (jobId: string) => Promise<void> }
export const JobViewsContext = createContext<JobViews & JobRuntime>({ byToolCall: new Map(), anchoredReceipts: new Set(), receiptTargets: new Map(), jobs: [] })
export const jobAnchorId = (key: string) => `job-card-${encodeURIComponent(key)}`
