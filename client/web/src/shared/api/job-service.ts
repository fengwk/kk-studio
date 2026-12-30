import { translate } from '@/shared/i18n'
import { isConflictReason, request } from './client'
import { parseJobIdentity, type JobIdentity } from './job-identity'

export async function cancelJob(threadId: string, { source, jobId }: JobIdentity, controlId: string): Promise<void> {
  if (parseJobIdentity(source, jobId) == null || new TextEncoder().encode(jobId).length > 256) {
    throw new TypeError('Invalid job identity')
  }
  // A browser normalizes these path segments even when the dots are percent-encoded.
  if (jobId === '.' || jobId === '..') throw new TypeError('Job ID cannot be sent in the cancellation URL')
  return request('POST /api/harness/threads/{threadId}/jobs/{jobId}/cancel', {
    path: { threadId, jobId }, body: { controlId, source },
  }).catch((error: unknown) => {
    if (isConflictReason(error, 'JOB_STOP_UNSUPPORTED')) throw new Error(translate('shared.jobStopUnsupported'))
    throw error
  })
}
