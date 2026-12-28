import { expect, it } from 'vitest'
import type { ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { adaptChatSpaceTree } from './chat-space-tree'

const id = (value: number) => `10000000-0000-4000-8000-${String(value).padStart(12, '0')}`

// The group's position is independent of the positions of sessions.
it('lists groups before content and sorts both segments independently', () => {
  const tree: ChatSpaceTreeDTO = {
    treeVersion: '12',
    groups: [
      { id: id(2), parentId: id(1), name: 'Second child', position: 1 },
      { id: id(1), parentId: null, name: 'Root', position: 0 },
      { id: id(3), parentId: id(1), name: 'First child', position: 0 },
    ],
    sessions: [
      { id: id(10), groupId: null, position: 0, threads: [], workspaceMode: 'EXISTING', title: 'Root session', environmentId: id(90), cwd: '/work', createdByUserId: id(90) },
      { id: id(12), groupId: id(1), position: 1, threads: [], workspaceMode: 'EXISTING', title: 'Second session', environmentId: id(90), cwd: '/work', createdByUserId: id(90) },
      { id: id(11), groupId: id(1), position: 0, threads: [], workspaceMode: 'EXISTING', title: 'First session', environmentId: id(90), cwd: '/work', createdByUserId: id(90) },
      { id: id(13), groupId: id(1), position: 2, threads: [], workspaceMode: 'EXISTING', title: 'Planning', environmentId: id(90), cwd: '/project', createdByUserId: id(90) },
      { id: id(14), groupId: id(1), position: 3, threads: [], workspaceMode: 'EXISTING', title: '', environmentId: id(90), cwd: '/fallback', createdByUserId: id(90) },
    ],
  }

  const rows = adaptChatSpaceTree(tree, 'Session')
  expect(rows.map(row => row.name)).toEqual(['Root', 'Root session'])
  expect(rows[0]?.children.map(row => row.name)).toEqual(['First child', 'Second child', 'First session', 'Second session', 'Planning', '/fallback'])
  expect(rows[0]?.children.slice(2, 4).map(row => row.id)).toEqual([id(11), id(12)])
  expect(rows[0]?.children[4]).toMatchObject({ id: id(13), kind: 'session' })
})
