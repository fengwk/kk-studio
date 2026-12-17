import { expect, it } from 'vitest'
import type { ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { adaptChatSpaceTree } from './chat-space-tree'

const id = (value: number) => `10000000-0000-4000-8000-${String(value).padStart(12, '0')}`

// The group's position is independent of the positions of sessions and Canvases.
it('lists groups before content and sorts both segments independently', () => {
  const tree: ChatSpaceTreeDTO = {
    treeVersion: '12',
    groups: [
      { id: id(2), parentId: id(1), name: 'Second child', position: 1 },
      { id: id(1), parentId: null, name: 'Root', position: 0 },
      { id: id(3), parentId: id(1), name: 'First child', position: 0 },
    ],
    items: [
      { id: id(10), groupId: null, position: 0, kind: 'CANVAS', harnessSessionId: null, canvasId: id(20), canvasTitle: 'Root canvas', environmentId: null, cwd: null, createdByUserId: id(90) },
      { id: id(12), groupId: id(1), position: 1, kind: 'CANVAS', harnessSessionId: null, canvasId: id(22), canvasTitle: 'Second canvas', environmentId: null, cwd: null, createdByUserId: id(90) },
      { id: id(11), groupId: id(1), position: 0, kind: 'CANVAS', harnessSessionId: null, canvasId: id(21), canvasTitle: 'First canvas', environmentId: null, cwd: null, createdByUserId: id(90) },
      { id: id(13), groupId: id(1), position: 2, kind: 'SESSION', harnessSessionId: id(31), canvasId: null, canvasTitle: null, sessionTitle: 'Planning', environmentId: null, cwd: '/project', createdByUserId: id(90) },
      { id: id(14), groupId: id(1), position: 3, kind: 'SESSION', harnessSessionId: id(32), canvasId: null, canvasTitle: null, sessionTitle: null, environmentId: null, cwd: '/fallback', createdByUserId: id(90) },
    ],
  }

  const rows = adaptChatSpaceTree(tree, 'Session')
  expect(rows.map(row => row.name)).toEqual(['Root', 'Root canvas'])
  expect(rows[0]?.children.map(row => row.name)).toEqual(['First child', 'Second child', 'First canvas', 'Second canvas', 'Planning', '/fallback'])
  expect(rows[0]?.children.slice(2, 4).map(row => row.itemId)).toEqual([id(11), id(12)])
  expect(rows[0]?.children[4]).toMatchObject({ id: id(31), kind: 'session', itemId: id(13) })
})
