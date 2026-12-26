import { queryOptions } from '@tanstack/react-query'
import type { ChatSpaceTreeDelta } from '@/platform/app-events/chat-space-protocol'
import type { ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import type { TreeRow } from './resource-tree'
import { chatSpaceKeys } from './queries'
import { getChatSpaceTree } from './chat-space-api'

export function applyChatSpaceTreeDelta(
  current: ChatSpaceTreeDTO,
  delta: ChatSpaceTreeDelta,
  cursor: string,
): ChatSpaceTreeDTO {
  const groups = new Map(current.groups.map(group => [group.id, group]))
  const sessions = new Map(current.sessions.map(item => [item.id, item]))
  for (const id of delta.removedGroupIds) groups.delete(id)
  for (const id of delta.removedSessionIds) sessions.delete(id)
  for (const group of delta.groups) groups.set(group.id, group)
  for (const item of delta.sessions) sessions.set(item.id, item)
  return { treeVersion: cursor, groups: [...groups.values()], sessions: [...sessions.values()] }
}

/** Reflect a confirmed rename immediately before the WebSocket tree delta arrives. */
export function applyChatSpaceTreeRename(
  current: ChatSpaceTreeDTO,
  row: Pick<TreeRow, 'id' | 'kind'>,
  name: string,
  treeVersion: string,
): ChatSpaceTreeDTO {
  if (BigInt(treeVersion) < BigInt(current.treeVersion)) return current
  if (row.kind === 'folder') {
    return {
      ...current,
      treeVersion,
      groups: current.groups.map(group => group.id === row.id ? { ...group, name } : group),
    }
  }
  if (row.kind === 'session') {
    return {
      ...current,
      treeVersion,
      sessions: current.sessions.map(item => item.id === row.id ? { ...item, title: name } : item),
    }
  }
  return current
}

/** Read-only view of the tree that the space's event stream maintains; an independent read could roll it back. */
export function chatSpaceTreeQuery(spaceId: string) {
  return queryOptions({
    queryKey: chatSpaceKeys.tree(spaceId),
    // Cold loads come from the WebSocket baseline; HTTP is reserved for snapshot-ref fallback.
    queryFn: ({ signal }) => getChatSpaceTree(spaceId, signal),
    enabled: false,
  })
}
