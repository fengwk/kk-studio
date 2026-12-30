import { createContext } from 'react'
import type { HarnessJobDTO } from '@/shared/api/generated/contracts'
import type { JobIdentity } from '@/shared/api/job-identity'
import type { JobViews } from '../../thread-timeline/job-views'

export interface JobRuntime { jobs: readonly HarnessJobDTO[]; threadId?: string; controlId?: string | null; onCancelJob?: (job: JobIdentity) => Promise<void> }
export const JobViewsContext = createContext<JobViews & JobRuntime & { anchorScope?: string }>({ byToolCall: new Map(), anchoredReceipts: new Set(), receiptTargets: new Map(), jobs: [] })
export const jobAnchorId = (scope: string | undefined, key: string) => `job-card-${scope ?? ""}-${encodeURIComponent(key)}`
