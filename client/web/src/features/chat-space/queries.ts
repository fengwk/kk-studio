import { queryOptions } from '@tanstack/react-query'
import { request } from '@/shared/api/client'
import { dropDataOnRejection } from '@/shared/api/query-rejection'
import { listUsableAgents, listUsableEnvironments, listChatSpaceMembers, listChatSpaces } from './chat-space-api'

/** React Query keys shared by the ChatSpace shell and pane renderers. */
export const chatSpaceKeys = {
  spaces: (userId: string) => ['chat-spaces', userId] as const,
  space: (spaceId: string) => ['chat-spaces', 'space', spaceId] as const,
  tree: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'tree'] as const,
  members: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'members'] as const,
  schedules: (userId: string) => ['schedules', userId] as const,
  agents: (spaceId?: string) => ['workbench-assets', 'agents', spaceId] as const,
  environments: (spaceId?: string) => ['workbench-assets', 'environments', spaceId] as const,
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

/** Spaces the user currently belongs to. */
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

/** Agents available to the current account. */
export function chatSpaceAgentsQuery(spaceId?: string) {
  return queryOptions({
    queryKey: chatSpaceKeys.agents(spaceId),
    queryFn: dropDataOnRejection(listUsableAgents),
  })
}

/** Environments available to the current account. */
export function chatSpaceEnvironmentsQuery(spaceId?: string) {
  return queryOptions({
    queryKey: chatSpaceKeys.environments(spaceId),
    queryFn: dropDataOnRejection(listUsableEnvironments),
  })
}
