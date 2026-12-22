import { executeFetch } from './client'

/** System section endpoint is provided by the server context slice; integration is pending. */
export function getSystemSection(sessionId: string, entryId: string, section: string, signal?: AbortSignal): Promise<{ text: string }> {
  const parts = [sessionId, entryId, section].map(encodeURIComponent)
  return executeFetch(`/api/harness/sessions/${parts[0]}/entries/${parts[1]}/system/${parts[2]}`, { signal })
}
