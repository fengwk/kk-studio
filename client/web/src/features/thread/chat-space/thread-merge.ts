import { queryOptions, useQuery, type QueryClient } from '@tanstack/react-query'
import { getThreadMerge } from '@/features/chat-space/chat-space-api'
import { chatSpaceKeys } from '@/features/chat-space/queries'
import type {
  ChatSpaceMergeDTO,
  ChatSpaceMergeStateDTO,
  ChatSpaceMergeStatus,
} from '@/shared/api/generated/contracts'

export const THREAD_MERGE_POLL_MS = 2_000
export const MERGE_INSTRUCTIONS_MAX = 8192

export const threadMergeKey = (spaceId: string, threadId: string) =>
  [...chatSpaceKeys.space(spaceId), 'threads', threadId, 'merge'] as const

export function threadMergePollInterval(state: ChatSpaceMergeStateDTO | undefined): number | false {
  return state?.active ? THREAD_MERGE_POLL_MS : false
}

export function isMergeInProgress(status: ChatSpaceMergeStatus): boolean {
  return status === 'PREPARING' || status === 'EXECUTING'
}

export function threadMergeQuery(spaceId: string, threadId: string, enabled = true) {
  return queryOptions({
    queryKey: threadMergeKey(spaceId, threadId),
    queryFn: ({ signal }) => getThreadMerge(spaceId, threadId, signal),
    enabled: enabled && Boolean(spaceId && threadId),
    retry: false,
    refetchOnMount: 'always',
    refetchOnWindowFocus: true,
    refetchInterval: query => threadMergePollInterval(query.state.data),
  })
}

export function useThreadMerge(spaceId: string, threadId: string, enabled = true) {
  return useQuery(threadMergeQuery(spaceId, threadId, enabled))
}

/** Update both participants immediately, then let their active queries confirm from the server. */
export function applyThreadMergeReceipt(queryClient: QueryClient, spaceId: string, merge: ChatSpaceMergeDTO): void {
  const active = isMergeInProgress(merge.status) ? merge : null
  const state = (current: ChatSpaceMergeStateDTO | undefined): ChatSpaceMergeStateDTO => ({
    active,
    last: active ? current?.last ?? null : merge,
  })
  queryClient.setQueryData<ChatSpaceMergeStateDTO>(threadMergeKey(spaceId, merge.targetThreadId), state)
  queryClient.setQueryData<ChatSpaceMergeStateDTO>(threadMergeKey(spaceId, merge.sourceThreadId), state)
  void queryClient.invalidateQueries({ queryKey: threadMergeKey(spaceId, merge.targetThreadId) })
  void queryClient.invalidateQueries({ queryKey: threadMergeKey(spaceId, merge.sourceThreadId) })
}

