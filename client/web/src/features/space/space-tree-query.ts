import { queryOptions } from '@tanstack/react-query'
import type { SpaceTreeDelta, SpaceTreeSnapshot } from '@/platform/app-events/space-protocol'
import { spaceKeys } from './queries'
import { getSpaceTree } from './space-api'

export function applySpaceTreeDelta(
  current: SpaceTreeSnapshot,
  delta: SpaceTreeDelta,
): SpaceTreeSnapshot {
  const folders = new Map(current.folders.map(folder => [folder.id, folder]))
  const sessions = new Map(current.sessions.map(item => [item.id, item]))
  for (const id of delta.removedFolderIds) folders.delete(id)
  for (const id of delta.removedSessionIds) sessions.delete(id)
  for (const folder of delta.folders) folders.set(folder.id, folder)
  for (const item of delta.sessions) sessions.set(item.id, item)
  return { folders: [...folders.values()], sessions: [...sessions.values()] }
}

/** Read-only view of the tree that the space's event stream maintains; an independent read could roll it back. */
export function spaceTreeQuery(spaceId: string) {
  return queryOptions({
    queryKey: spaceKeys.tree(spaceId),
    // Cold loads come from the WebSocket baseline; HTTP is reserved for snapshot-ref fallback.
    queryFn: ({ signal }) => getSpaceTree(spaceId, signal),
    enabled: false,
  })
}
