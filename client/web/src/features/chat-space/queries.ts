import { queryOptions } from '@tanstack/react-query'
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
  threadEntries: (threadId: string) => ['chat-space-thread-entries', threadId] as const,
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
