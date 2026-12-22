import { request } from './client'

export function cancelJob(threadId: string, jobId: string, turnId: string): Promise<void> {
  return request('POST /api/harness/threads/{threadId}/jobs/{jobId}/cancel', {
    path: { threadId, jobId }, body: { turnId },
  })
}
