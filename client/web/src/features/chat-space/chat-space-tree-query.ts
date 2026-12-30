import { queryOptions } from '@tanstack/react-query'
import type { ChatSpaceTreeDelta, ChatSpaceTreeSnapshot } from '@/platform/app-events/chat-space-protocol'
import { chatSpaceKeys } from './queries'
import { getChatSpaceTree } from './chat-space-api'

export function applyChatSpaceTreeDelta(
  current: ChatSpaceTreeSnapshot,
  delta: ChatSpaceTreeDelta,
): ChatSpaceTreeSnapshot {
  const groups = new Map(current.groups.map(group => [group.id, group]))
  const sessions = new Map(current.sessions.map(item => [item.id, item]))
  for (const id of delta.removedGroupIds) groups.delete(id)
  for (const id of delta.removedSessionIds) sessions.delete(id)
  for (const group of delta.groups) groups.set(group.id, group)
  for (const item of delta.sessions) sessions.set(item.id, item)
  return { groups: [...groups.values()], sessions: [...sessions.values()] }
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
