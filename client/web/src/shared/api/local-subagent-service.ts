import { request } from '@/shared/api/client'
import type { LocalSubagentContentDTO, LocalSubagentDTO } from '@/shared/api/generated/contracts'

/** 原生子 Agent 执行过程的只读查询。 */
export const localSubagentService = {
  list: (threadId: string): Promise<LocalSubagentDTO[]> =>
    request('GET /api/harness/threads/{threadId}/local-subagents', { path: { threadId } }),
  content: (threadId: string, runId: string, subagentId: string, afterRevision: string): Promise<LocalSubagentContentDTO> =>
    request('GET /api/harness/threads/{threadId}/local-subagents/content', {
      path: { threadId }, query: { runId, subagentId, afterRevision },
    }),
}
