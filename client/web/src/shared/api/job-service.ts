import { executeFetch } from './client'

/** Temporary typed route until the server-generated route declaration includes job cancellation. */
export function cancelJob(threadId: string, jobId: string, turnId: string): Promise<void> {
  return executeFetch<void>(`/api/harness/threads/${encodeURIComponent(threadId)}/jobs/${encodeURIComponent(jobId)}/cancel`, {
    method: 'POST', body: { turnId },
  })
}
