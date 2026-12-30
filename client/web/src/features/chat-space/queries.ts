import { mutationOptions, queryOptions, type QueryClient } from '@tanstack/react-query'
import type { ChatSpaceMergeCreateDTO, ChatSpaceMergeDTO, ChatSpaceMergeStateDTO } from '@/shared/api/generated/contracts'
import { queryKeys } from '@/shared/lib/query-keys'
import { request } from '@/shared/api/client'
import { dropDataOnRejection } from '@/shared/api/query-rejection'
import { getThreadMerge, listChatSpaceAgents, listChatSpaceEnvironments, listChatSpaceMembers, listChatSpaces, startThreadMerge } from './chat-space-api'

/** React Query keys shared by the ChatSpace shell and pane renderers. */
export const chatSpaceKeys = {
  spaces: (userId: string) => ['chat-spaces', userId] as const,
  space: (spaceId: string) => ['chat-spaces', 'space', spaceId] as const,
  tree: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'tree'] as const,
  members: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'members'] as const,
  schedules: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'schedules'] as const,
  agents: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'agents'] as const,
  environments: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'environments'] as const,
  threadMerges: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'thread-merges'] as const,
  threadMerge: (spaceId: string, threadId: string) => [...chatSpaceKeys.threadMerges(spaceId), threadId] as const,
  threadMergeDraft: (spaceId: string, targetThreadId: string) => [...chatSpaceKeys.space(spaceId), 'thread-merge-drafts', targetThreadId] as const,
  workspaceCapability: (spaceId: string, environmentId: string) => [...chatSpaceKeys.space(spaceId), 'environments', environmentId, 'workspace-capability'] as const,
  threadWorkspace: (spaceId: string, threadId: string) => [...chatSpaceKeys.space(spaceId), 'threads', threadId, 'workspace'] as const,
  workspaceCheckpoint: (spaceId: string, threadId: string, turnEndEntryId: string) => [...chatSpaceKeys.threadWorkspace(spaceId, threadId), 'checkpoints', turnEndEntryId] as const,
}

export function workspaceCapabilityQuery(spaceId: string, environmentId: string) {
  return queryOptions({
    queryKey: chatSpaceKeys.workspaceCapability(spaceId, environmentId),
    queryFn: ({ signal }) => request('GET /api/chat-spaces/{spaceId}/environments/{environmentId}/workspace-capability', {
      path: { spaceId, environmentId },
    }, { signal }),
    enabled: Boolean(environmentId),
    retry: false,
  })
}

export function threadWorkspaceQuery(spaceId: string, threadId: string) {
  return queryOptions({
    queryKey: chatSpaceKeys.threadWorkspace(spaceId, threadId),
    queryFn: dropDataOnRejection(signal => request('GET /api/chat-spaces/{spaceId}/threads/{threadId}/workspace', {
      path: { spaceId, threadId },
    }, { signal })),
    enabled: Boolean(threadId),
    retry: false,
  })
}

/** Spaces the user currently belongs to, including archived ones. */
export function chatSpacesQuery(userId: string) {
  return queryOptions({
    queryKey: chatSpaceKeys.spaces(userId),
    queryFn: ({ signal }) => listChatSpaces(signal),
  })
}

export function chatSpaceMembersQuery(spaceId: string) {
  return queryOptions({
    queryKey: chatSpaceKeys.members(spaceId),
    queryFn: dropDataOnRejection(signal => listChatSpaceMembers(spaceId, signal)),
  })
}

/** Agents the current user may use in this space. */
export function chatSpaceAgentsQuery(spaceId: string) {
  return queryOptions({
    queryKey: chatSpaceKeys.agents(spaceId),
    queryFn: dropDataOnRejection(signal => listChatSpaceAgents(spaceId, signal)),
  })
}

/** Environments the current user may use in this space. */
export function chatSpaceEnvironmentsQuery(spaceId: string) {
  return queryOptions({
    queryKey: chatSpaceKeys.environments(spaceId),
    queryFn: dropDataOnRejection(signal => listChatSpaceEnvironments(spaceId, signal)),
  })
}

export const THREAD_MERGE_POLL_MS = 2_000

export function threadMergePollInterval(state: ChatSpaceMergeStateDTO | undefined): number | false {
  return state?.active ? THREAD_MERGE_POLL_MS : false
}

function isMergeInProgress(status: ChatSpaceMergeDTO['status']): boolean {
  return status === 'PREPARING' || status === 'EXECUTING'
}

export function threadMergeQuery(spaceId: string, threadId: string, enabled = true) {
  return queryOptions({
    queryKey: chatSpaceKeys.threadMerge(spaceId, threadId),
    queryFn: ({ signal }) => getThreadMerge(spaceId, threadId, signal),
    enabled: enabled && Boolean(spaceId && threadId),
    retry: false,
    refetchOnMount: 'always',
    refetchOnWindowFocus: true,
    refetchInterval: query => threadMergePollInterval(query.state.data),
  })
}

export type ThreadMergeStartVariables = {
  spaceId: string
  threadId: string
  body: ChatSpaceMergeCreateDTO
  idempotencyKey: string
}

export function threadMergeMutationOptions() {
  return mutationOptions({
    mutationFn: ({ spaceId, threadId, body, idempotencyKey }: ThreadMergeStartVariables) =>
      startThreadMerge(spaceId, threadId, body, idempotencyKey),
    retry: false,
  })
}

export function applyThreadMergeReceipt(queryClient: QueryClient, spaceId: string, merge: ChatSpaceMergeDTO): void {
  const active = isMergeInProgress(merge.status) ? merge : null
  const update = (current: ChatSpaceMergeStateDTO | undefined): ChatSpaceMergeStateDTO => ({
    active,
    last: active ? current?.last ?? null : merge,
  })
  queryClient.setQueryData<ChatSpaceMergeStateDTO>(chatSpaceKeys.threadMerge(spaceId, merge.targetThreadId), update)
  queryClient.setQueryData<ChatSpaceMergeStateDTO>(chatSpaceKeys.threadMerge(spaceId, merge.sourceThreadId), update)
  void queryClient.invalidateQueries({ queryKey: chatSpaceKeys.threadMerge(spaceId, merge.targetThreadId), exact: true })
  void queryClient.invalidateQueries({ queryKey: chatSpaceKeys.threadMerge(spaceId, merge.sourceThreadId), exact: true })
  if (!active) {
    void queryClient.invalidateQueries({ queryKey: queryKeys.threads.snapshot(merge.targetThreadId) })
  }
}

export function isThreadMergeQueryKey(queryKey: readonly unknown[], spaceId: string): boolean {
  const prefix = chatSpaceKeys.threadMerges(spaceId)
  return queryKey.length === prefix.length + 1 && prefix.every((part, index) => queryKey[index] === part)
}

/** Read active merge participants from cached status queries without starting any fetch or polling. */
export function cachedActiveMergeThreadIds(queryClient: QueryClient, spaceId: string): string[] {
  const ids = new Set<string>()
  for (const query of queryClient.getQueryCache().findAll({ queryKey: chatSpaceKeys.threadMerges(spaceId) })) {
    const data = query.state.data as ChatSpaceMergeStateDTO | undefined
    if (data?.active) {
      ids.add(data.active.sourceThreadId)
      ids.add(data.active.targetThreadId)
    }
  }
  return [...ids].sort()
}

type ThreadMergePendingAttempt = { body: ChatSpaceMergeCreateDTO; key: string }

export interface ThreadMergeDraftState {
  targetThreadId: string
  sourceThreadId: string
  instructions: string
  /** Unconfirmed attempt bound to this exact target, body and key. */
  attempt: ThreadMergePendingAttempt | null
}

export function initialThreadMergeDraft(targetThreadId: string): ThreadMergeDraftState {
  return { targetThreadId, sourceThreadId: '', instructions: '', attempt: null }
}
