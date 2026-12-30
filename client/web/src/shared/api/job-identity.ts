import type { HarnessJobDTO } from './generated/contracts'
import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { nonBlank } from '@/shared/lib/value'

export type JobIdentity = Pick<HarnessJobDTO, 'source' | 'jobId'>

export function parseJobIdentity(source: unknown, jobId: unknown): JobIdentity | null {
  if (source === 'KK' && isCanonicalPositiveSigned64(jobId)) return { source, jobId }
  if (source === 'NATIVE' && nonBlank(jobId)) return { source, jobId }
  return null
}

export function jobIdentityKey({ source, jobId }: JobIdentity): string {
  return `${source}:${jobId}`
}
