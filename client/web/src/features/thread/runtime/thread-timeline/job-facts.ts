import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { parseJobIdentity, type JobIdentity } from '@/shared/api/job-identity'
import { JOB_KIND_VALUES, JOB_STATUS_VALUES, type JobKind, type JobStatus } from '@/shared/api/generated/contracts'
import { isRecord, nonBlank } from '@/shared/lib/value'

export interface JobReceipt extends JobIdentity {
  kind: JobKind
  status: JobStatus
  title: string
  toolCallId: string | null
  agent: string | null
  childThreadId: string | null
  report: string | null
  error: string | null
}
export interface JobWaitReminder {
  elapsedMinutes: number
  jobs: { id: string; kind: JobKind; elapsedMinutes: number; title: string | null }[]
}
export interface JobStarted {
  kind: 'job.started'
  jobId: string
  jobKind: JobKind
  title: string
  threadId?: string
  deadlineAt?: number
}
const nullableString = (value: unknown): value is string | null => value == null || typeof value === 'string'

export function parseJobReceipt(value: unknown): JobReceipt | null {
  if (!isRecord(value)) return null
  const identity = parseJobIdentity(value.source, value.jobId)
  if (identity == null || !nonBlank(value.title)
    || !JOB_KIND_VALUES.includes(value.kind as JobKind) || !JOB_STATUS_VALUES.includes(value.status as JobStatus)
    || value.status === 'RUNNING' || value.status === 'STOPPING'
    || !['toolCallId', 'agent', 'childThreadId', 'report', 'error'].every((key) => nullableString(value[key]))) return null
  return { ...identity, kind: value.kind as JobKind, status: value.status as JobStatus, title: value.title,
    toolCallId: (value.toolCallId ?? null) as string | null, agent: (value.agent ?? null) as string | null,
    childThreadId: (value.childThreadId ?? null) as string | null, report: (value.report ?? null) as string | null, error: (value.error ?? null) as string | null }
}

const elapsed = (value: unknown): value is number =>
  typeof value === 'number' && Number.isSafeInteger(value) && value >= 0

export function parseJobWaitReminder(value: unknown): JobWaitReminder | null {
  if (!isRecord(value) || !elapsed(value.elapsedMinutes) || !Array.isArray(value.jobs) || !value.jobs.length) return null
  const jobs: JobWaitReminder['jobs'] = []
  for (const item of value.jobs) {
    if (!isRecord(item) || !nonBlank(item.id) || !elapsed(item.elapsedMinutes)
      || !JOB_KIND_VALUES.includes(item.kind as JobKind) || !nullableString(item.title)) return null
    jobs.push({ id: item.id, kind: item.kind as JobKind, elapsedMinutes: item.elapsedMinutes, title: item.title ?? null })
  }
  return { elapsedMinutes: value.elapsedMinutes, jobs }
}

// Only KK Task and background Shell emit this tool result. Native jobs have no job.started result.
export function parseJobStarted(value: unknown): JobStarted | null {
  if (!isRecord(value) || value.kind !== 'job.started' || !isCanonicalPositiveSigned64(value.jobId) || !nonBlank(value.title)
    || !JOB_KIND_VALUES.includes(value.jobKind as JobKind)
    || (value.threadId !== undefined && !isCanonicalPositiveSigned64(value.threadId))
    || (value.deadlineAt !== undefined && (typeof value.deadlineAt !== 'number' || !Number.isFinite(value.deadlineAt)))) return null
  return { kind: 'job.started', jobId: value.jobId, jobKind: value.jobKind as JobKind, title: value.title,
    ...(typeof value.threadId === 'string' ? { threadId: value.threadId } : {}),
    ...(typeof value.deadlineAt === 'number' ? { deadlineAt: value.deadlineAt } : {}) }
}
