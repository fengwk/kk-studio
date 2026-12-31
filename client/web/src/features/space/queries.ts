import { queryOptions } from '@tanstack/react-query'
import { assetPrefix } from '@/platform/workbench-assets'
import { request } from '@/shared/api/client'
import { dropDataOnRejection } from '@/shared/api/query-rejection'
import { listUsableAgents, listUsableEnvironments, listSpaceMembers, listSpaces } from './space-api'

/** React Query keys shared by the Space shell and pane renderers. */
export const spaceKeys = {
  spaces: (userId: string) => ['spaces', userId] as const,
  space: (spaceId: string) => ['spaces', 'space', spaceId] as const,
  tree: (spaceId: string) => [...spaceKeys.space(spaceId), 'tree'] as const,
  members: (spaceId: string) => [...spaceKeys.space(spaceId), 'members'] as const,
  schedules: (userId: string) => ['schedules', userId] as const,
  agents: (spaceId?: string) => [...assetPrefix('agents'), spaceId] as const,
  environments: (spaceId?: string) => [...assetPrefix('environments'), spaceId] as const,
  workspaceCapability: (spaceId: string, environmentId: string) => [...spaceKeys.space(spaceId), 'environments', environmentId, 'workspace-capability'] as const,
  threadWorkspace: (spaceId: string, threadId: string) => [...spaceKeys.space(spaceId), 'threads', threadId, 'workspace'] as const,
  workspaceCheckpoint: (spaceId: string, threadId: string, turnEndEntryId: string) => [...spaceKeys.threadWorkspace(spaceId, threadId), 'checkpoints', turnEndEntryId] as const,
}

export function workspaceCapabilityQuery(spaceId: string, environmentId: string) {
  return queryOptions({
    queryKey: spaceKeys.workspaceCapability(spaceId, environmentId),
    queryFn: ({ signal }) => request('GET /api/spaces/{spaceId}/environments/{environmentId}/workspace-capability', {
      path: { spaceId, environmentId },
    }, { signal }),
    enabled: Boolean(environmentId),
    retry: false,
  })
}

export function threadWorkspaceQuery(spaceId: string, threadId: string) {
  return queryOptions({
    queryKey: spaceKeys.threadWorkspace(spaceId, threadId),
    queryFn: dropDataOnRejection(signal => request('GET /api/spaces/{spaceId}/threads/{threadId}/workspace', {
      path: { spaceId, threadId },
    }, { signal })),
    enabled: Boolean(threadId),
    retry: false,
  })
}

/** Spaces the user currently belongs to. */
export function spacesQuery(userId: string) {
  return queryOptions({
    queryKey: spaceKeys.spaces(userId),
    queryFn: ({ signal }) => listSpaces(signal),
  })
}

export function spaceMembersQuery(spaceId: string) {
  return queryOptions({
    queryKey: spaceKeys.members(spaceId),
    queryFn: dropDataOnRejection(signal => listSpaceMembers(spaceId, signal)),
  })
}

/** Agents available to the current account. */
export function spaceAgentsQuery(spaceId?: string) {
  return queryOptions({
    queryKey: spaceKeys.agents(spaceId),
    queryFn: dropDataOnRejection(listUsableAgents),
  })
}

/** Environments available to the current account. */
export function spaceEnvironmentsQuery(spaceId?: string) {
  return queryOptions({
    queryKey: spaceKeys.environments(spaceId),
    queryFn: dropDataOnRejection(listUsableEnvironments),
  })
}
