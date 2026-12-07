import type { ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import type { TreeRow } from './resource-tree'

/** The directory has independent group and content sequences, including at its root. */
export function adaptChatSpaceTree(tree: ChatSpaceTreeDTO, sessionLabel: string): TreeRow[] {
  const groups = new Map<string | null, typeof tree.groups>()
  const items = new Map<string | null, typeof tree.items>()
  for (const group of tree.groups) {
    const parentId = group.parentId ?? null
    const siblings = groups.get(parentId) ?? []
    siblings.push(group)
    groups.set(parentId, siblings)
  }
  for (const item of tree.items) {
    const groupId = item.groupId ?? null
    const siblings = items.get(groupId) ?? []
    siblings.push(item)
    items.set(groupId, siblings)
  }
  for (const siblings of groups.values()) siblings.sort((a, b) => a.position - b.position)
  for (const siblings of items.values()) siblings.sort((a, b) => a.position - b.position)

  function rows(parentId: string | null, level: number): TreeRow[] {
    const content = (items.get(parentId) ?? []).flatMap((item): TreeRow[] => {
      if (item.canvasId != null) return [{
        id: item.canvasId, itemId: item.id, kind: 'canvas', name: item.canvasTitle ?? '', parentId, level, children: [],
      }]
      if (item.harnessSessionId != null) {
        const sessionId = item.harnessSessionId
        const name = item.sessionTitle || item.cwd || sessionLabel
        return [{
          id: sessionId, itemId: item.id, kind: 'session', name, parentId, level,
          children: (item.branches ?? []).map(branch => ({
            id: branch.id, kind: 'thread', name: branch.title || name, parentId: sessionId, level: level + 1, children: [],
          })),
        }]
      }
      return []
    })
    const folders = (groups.get(parentId) ?? []).map((group): TreeRow => ({
      id: group.id, kind: 'folder', name: group.name, parentId, level, children: rows(group.id, level + 1),
    }))
    return [...folders, ...content]
  }

  return rows(null, 1)
}
