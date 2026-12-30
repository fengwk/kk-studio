import { queryOptions } from '@tanstack/react-query'
import { request } from '@/shared/api/client'
import { dropDataOnRejection } from '@/shared/api/query-rejection'
import { listChatSpaceAgents, listChatSpaceEnvironments, listChatSpaceMembers, listChatSpaces } from './chat-space-api'

/** React Query keys shared by the ChatSpace shell and pane renderers. */
export const chatSpaceKeys = {
  spaces: (userId: string) => ['chat-spaces', userId] as const,
  space: (spaceId: string) => ['chat-spaces', 'space', spaceId] as const,
  tree: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'tree'] as const,
  members: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'members'] as const,
  schedules: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'schedules'] as const,
  agents: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'agents'] as const,
  environments: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'environments'] as const,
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
