import { JOB_KIND_VALUES, JOB_STATUS_VALUES, type JobKind, type JobStatus } from '@/shared/api/generated/contracts'
import { isRecord } from '@/shared/lib/value'

export interface JobReceipt {
  jobId: string
  kind: JobKind
  status: JobStatus
  title: string
  toolCallId: string | null
  agent: string | null
  childThreadId: string | null
  report: string | null
  error: string | null
}
export interface JobStarted {
  kind: 'job.started'
  jobId: string
  jobKind: JobKind
  title: string
  agent?: string
  threadId?: string
  deadlineAt?: number
}
const nonBlank = (value: unknown): value is string => typeof value === 'string' && value.trim().length > 0
const nullableString = (value: unknown): value is string | null => value == null || typeof value === 'string'

export function parseJobReceipt(value: unknown): JobReceipt | null {
  if (!isRecord(value) || !nonBlank(value.jobId) || !nonBlank(value.title)
    || !JOB_KIND_VALUES.includes(value.kind as JobKind) || !JOB_STATUS_VALUES.includes(value.status as JobStatus)
    || value.status === 'RUNNING' || value.status === 'STOPPING'
    || !['toolCallId', 'agent', 'childThreadId', 'report', 'error'].every((key) => nullableString(value[key]))) return null
  return { jobId: value.jobId, kind: value.kind as JobKind, status: value.status as JobStatus, title: value.title,
    toolCallId: (value.toolCallId ?? null) as string | null, agent: (value.agent ?? null) as string | null,
    childThreadId: (value.childThreadId ?? null) as string | null, report: (value.report ?? null) as string | null, error: (value.error ?? null) as string | null }
}

export function parseJobStarted(value: unknown): JobStarted | null {
  if (!isRecord(value) || value.kind !== 'job.started' || !nonBlank(value.jobId) || !nonBlank(value.title)
    || !JOB_KIND_VALUES.includes(value.jobKind as JobKind)
    || (value.agent !== undefined && typeof value.agent !== 'string')
    || (value.threadId !== undefined && typeof value.threadId !== 'string')
    || (value.deadlineAt !== undefined && (typeof value.deadlineAt !== 'number' || !Number.isFinite(value.deadlineAt)))) return null
  return { kind: 'job.started', jobId: value.jobId, jobKind: value.jobKind as JobKind, title: value.title,
    ...(typeof value.agent === 'string' ? { agent: value.agent } : {}),
    ...(typeof value.threadId === 'string' ? { threadId: value.threadId } : {}),
    ...(typeof value.deadlineAt === 'number' ? { deadlineAt: value.deadlineAt } : {}) }
}
