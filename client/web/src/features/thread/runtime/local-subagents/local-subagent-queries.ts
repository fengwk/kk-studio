import { keepPreviousData, useQuery, useQueryClient } from '@tanstack/react-query'
import { localSubagentService } from '@/shared/api/local-subagent-service'
import type { LocalSubagentContentDTO, LocalSubagentDTO } from '@/shared/api/generated/contracts'
import { queryKeys } from '@/shared/lib/query-keys'

const POLL_MILLIS = 1500

/** Thread 版本随子 Agent 出现或改变状态而更新，因此列表只在版本变化时重读。 */
export function useLocalSubagents(threadId: string, version: string | undefined, enabled: boolean) {
  return useQuery({
    queryKey: queryKeys.threads.localSubagents(threadId, version ?? ''),
    queryFn: () => localSubagentService.list(threadId),
    enabled: enabled && version != null,
    placeholderData: keepPreviousData,
    staleTime: Infinity,
  }).data
}

/** 运行中轮询增量；正文不推动 Thread 版本，避免每批文字都刷新主对话。 */
export function useLocalSubagentContent(threadId: string, { runId, subagentId }: LocalSubagentDTO) {
  const client = useQueryClient()
  const queryKey = queryKeys.threads.localSubagentContent(threadId, runId, subagentId)
  return useQuery({
    queryKey,
    queryFn: async () => {
      const known = client.getQueryData<LocalSubagentContentDTO>(queryKey)
      return mergeContent(known, await localSubagentService.content(threadId, runId, subagentId, known?.revision ?? '0'))
    },
    refetchInterval: query => query.state.data?.subagent.status === 'RUNNING' ? POLL_MILLIS : false,
  })
}

/** 工具状态变化会再次返回同一序号的条目，以新内容为准。 */
export function mergeContent(known: LocalSubagentContentDTO | undefined, next: LocalSubagentContentDTO): LocalSubagentContentDTO {
  if (!known) return next
  if (next.items.length === 0) return { ...next, items: known.items }
  const items = new Map(known.items.map(item => [item.index, item]))
  for (const item of next.items) items.set(item.index, item)
  return { ...next, items: [...items.values()].sort((a, b) => a.index - b.index) }
}
