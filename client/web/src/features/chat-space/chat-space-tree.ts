import type { ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import type { TreeRow } from './resource-tree'

/** The directory has independent group and content sequences, including at its root. */
export function adaptChatSpaceTree(tree: ChatSpaceTreeDTO, sessionLabel: string): TreeRow[] {
  const groups = new Map<string | null, typeof tree.groups>()
  const sessions = new Map<string | null, typeof tree.sessions>()
  for (const group of tree.groups) {
    const parentId = group.parentId ?? null
    const siblings = groups.get(parentId) ?? []
    siblings.push(group)
    groups.set(parentId, siblings)
  }
  for (const session of tree.sessions) {
    const groupId = session.groupId ?? null
    const siblings = sessions.get(groupId) ?? []
    siblings.push(session)
    sessions.set(groupId, siblings)
  }
  for (const siblings of groups.values()) siblings.sort((a, b) => a.position - b.position)
  for (const siblings of sessions.values()) siblings.sort((a, b) => a.position - b.position)

  function rows(parentId: string | null, level: number): TreeRow[] {
    const content = (sessions.get(parentId) ?? []).map((session): TreeRow => {
      const name = session.title || session.cwd || sessionLabel
      return {
        id: session.id, kind: 'session', name, parentId, level,
        children: session.branches.map(branch => ({
          id: branch.id, kind: 'thread', name: branch.title || name, parentId: session.id, level: level + 1, children: [],
        })),
      }
    })
    const folders = (groups.get(parentId) ?? []).map((group): TreeRow => ({
      id: group.id, kind: 'folder', name: group.name, parentId, level, children: rows(group.id, level + 1),
    }))
    return [...folders, ...content]
  }

  return rows(null, 1)
}
