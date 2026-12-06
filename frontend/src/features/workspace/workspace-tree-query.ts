import { queryOptions } from '@tanstack/react-query'
import type { ChatSpaceTreeDelta } from '@/shared/app-events/protocol'
import type { ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { workspaceKeys } from './queries'
import { getChatSpaceTree } from './workspace-api'

export function applyChatSpaceTreeDelta(
  current: ChatSpaceTreeDTO,
  delta: ChatSpaceTreeDelta,
  cursor: string,
): ChatSpaceTreeDTO {
  const groups = new Map(current.groups.map(group => [group.id, group]))
  const items = new Map(current.items.map(item => [item.id, item]))
  for (const id of delta.removedGroupIds) groups.delete(id)
  for (const id of delta.removedItemIds) items.delete(id)
  for (const group of delta.groups) groups.set(group.id, group)
  for (const item of delta.items) items.set(item.id, item)
  return { treeVersion: cursor, groups: [...groups.values()], items: [...items.values()] }
}

export function workspaceTreeQuery(workspaceId: string) {
  return queryOptions({
    queryKey: workspaceKeys.tree(workspaceId),
    // Cold loads come from the WebSocket baseline; HTTP is reserved for snapshot-ref fallback.
    queryFn: ({ signal }) => getChatSpaceTree(workspaceId, signal),
    enabled: false,
  })
}
