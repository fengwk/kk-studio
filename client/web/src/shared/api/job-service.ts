import { translate } from '@/shared/i18n'
import { isConflictReason, request } from './client'

export function cancelJob(threadId: string, jobId: string, controlId: string): Promise<void> {
  return request('POST /api/harness/threads/{threadId}/jobs/{jobId}/cancel', {
    path: { threadId, jobId }, body: { controlId },
  }).catch((error: unknown) => {
    if (isConflictReason(error, 'JOB_STOP_UNSUPPORTED')) throw new Error(translate('shared.jobStopUnsupported'))
    throw error
  })
}
