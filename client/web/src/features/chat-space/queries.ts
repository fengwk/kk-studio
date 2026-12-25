import { queryOptions } from '@tanstack/react-query'
import { dropDataOnRejection } from '@/shared/api/query-rejection'
import { listChatSpaceAgents, listChatSpaceEnvironments } from './chat-space-api'

/** React Query keys shared by the ChatSpace shell and pane renderers. */
export const chatSpaceKeys = {
  spaces: (userId: string) => ['chat-spaces', userId] as const,
  space: (spaceId: string) => ['chat-spaces', 'space', spaceId] as const,
  tree: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'tree'] as const,
  schedules: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'schedules'] as const,
  agents: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'agents'] as const,
  environments: (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'environments'] as const,
  threadEntries: (threadId: string) => ['chat-space-thread-entries', threadId] as const,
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
