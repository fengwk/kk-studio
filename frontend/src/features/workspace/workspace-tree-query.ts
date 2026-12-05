import { queryOptions, type QueryClient } from '@tanstack/react-query'
import type { ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { workspaceKeys } from './queries'
import { getChatSpaceTree } from './workspace-api'

export function workspaceTreeQuery(query: QueryClient, workspaceId: string) {
  const queryKey = workspaceKeys.tree(workspaceId)
  return queryOptions({ queryKey, queryFn: async ({ signal }) => {
    const snapshot = await getChatSpaceTree(workspaceId, signal)
    const current = query.getQueryData<ChatSpaceTreeDTO>(queryKey)
    return current && BigInt(current.treeVersion) > BigInt(snapshot.treeVersion) ? current : snapshot
  } })
}
