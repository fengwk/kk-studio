import { translate } from '@/shared/i18n'
import { isConflictReason, request } from './client'
import { parseJobIdentity, type JobIdentity } from './job-identity'

export async function cancelJob(threadId: string, { source, jobId }: JobIdentity, controlId: string): Promise<void> {
  if (parseJobIdentity(source, jobId) == null || new TextEncoder().encode(jobId).length > 256 || /\p{Cc}/u.test(jobId)) {
    throw new TypeError('Invalid job identity')
  }
  return request('POST /api/harness/threads/{threadId}/jobs/cancel', {
    path: { threadId }, body: { controlId, source, jobId },
  }).catch((error: unknown) => {
    if (isConflictReason(error, 'JOB_STOP_UNSUPPORTED')) throw new Error(translate('shared.jobStopUnsupported'))
    throw error
  })
}
