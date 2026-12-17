import { useQuery } from '@tanstack/react-query'
import { request } from '@/shared/api/client'

/** Fetch available Local models only while the Local picker is open. */
export function useThreadLocalModels(threadId: string, agentId: string, enabled: boolean) {
  return useQuery({
    queryKey: ['harness-local-models', threadId, agentId],
    enabled,
    queryFn: ({ signal }) => request('GET /api/harness/threads/{threadId}/local-models', {
      path: { threadId },
      query: { agentId },
    }, { signal }),
  })
}
