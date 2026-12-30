import type { SpaceTreeDTO } from '@/shared/api/generated/contracts'
import type { TreeRow } from './resource-tree'

/** The directory has independent folder and content sequences, including at its root. */
export function adaptSpaceTree(tree: SpaceTreeDTO, sessionLabel: string): TreeRow[] {
  const folders = new Map<string | null, typeof tree.folders>()
  const sessions = new Map<string | null, typeof tree.sessions>()
  for (const folder of tree.folders) {
    const parentId = folder.parentId ?? null
    const siblings = folders.get(parentId) ?? []
    siblings.push(folder)
    folders.set(parentId, siblings)
  }
  for (const session of tree.sessions) {
    const folderId = session.folderId ?? null
    const siblings = sessions.get(folderId) ?? []
    siblings.push(session)
    sessions.set(folderId, siblings)
  }
  for (const siblings of folders.values()) siblings.sort((a, b) => a.position - b.position)
  for (const siblings of sessions.values()) siblings.sort((a, b) => a.position - b.position)

  function rows(parentId: string | null, level: number): TreeRow[] {
    const content = (sessions.get(parentId) ?? []).map((session): TreeRow => {
      const name = session.title || session.cwd || sessionLabel
      return {
        id: session.id, kind: 'session', name, parentId, level,
        children: session.threads.map(thread => ({
          id: thread.id, kind: 'thread', name: thread.title || name, parentId: session.id, level: level + 1, children: [],
        })),
      }
    })
    const folderRows = (folders.get(parentId) ?? []).map((folder): TreeRow => ({
      id: folder.id, kind: 'folder', name: folder.name, parentId, level, children: rows(folder.id, level + 1),
    }))
    return [...folderRows, ...content]
  }

  return rows(null, 1)
}
