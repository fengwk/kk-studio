import { describe, expect, it } from 'vitest'
import { indexRows, resolveTreeDrop, visibleRows, type TreeRow } from './resource-tree'

const roots: TreeRow[] = [
  {
    id: 'root', name: 'In Progress', kind: 'folder', parentId: null, level: 1, itemId: undefined,
    children: [
      { id: 'session', name: 'Conversation', kind: 'session', parentId: 'root', level: 2, children: [] },
      { id: 'canvas', name: 'Drawing', kind: 'canvas', parentId: 'root', level: 2, children: [] },
      { id: 'child', name: 'Child', kind: 'folder', parentId: 'root', level: 2, children: [] },
    ],
  },
  { id: 'other', name: 'Other', kind: 'folder', parentId: null, level: 1, children: [] },
]
const index = indexRows(roots)
const ids = (rows: { id: string }[]) => rows.map(row => row.id)

describe('ChatSpace tree rows', () => {
  it('shows only name matches and their ancestry, without changing expansion', () => {
    const expanded = new Set(['root'])
    expect(ids(visibleRows(roots, expanded, ' drawing '))).toEqual(['root', 'canvas'])
    expect(ids(visibleRows(roots, expanded, 'missing'))).toEqual([])
    expect(ids(visibleRows(roots, expanded, ''))).toEqual(['root', 'session', 'canvas', 'child', 'other'])
  })

  it('uses drop zones for folder nesting and reorder, rejecting cycles', () => {
    expect(resolveTreeDrop(roots, index, 'other', 'child', 0.5)).toEqual({ parentId: 'child', beforeId: null, position: 'into' })
    expect(resolveTreeDrop(roots, index, 'child', 'root', 0.9)).toEqual({ parentId: null, beforeId: 'other', position: 'after' })
    expect(resolveTreeDrop(roots, index, 'root', 'child', 0.5)).toBeUndefined()
    expect(resolveTreeDrop(roots.slice(0, 1), index, 'root', 'other', 0.5)).toBeUndefined()
  })

  it('inserts resources relative to other resources or at the top of a folder', () => {
    expect(resolveTreeDrop(roots, index, 'canvas', 'session', 0.2)).toEqual({ parentId: 'root', beforeId: 'session', position: 'before' })
    expect(resolveTreeDrop(roots, index, 'canvas', 'root', 0.5)).toEqual({ parentId: 'root', beforeId: 'session', position: 'into' })
    expect(resolveTreeDrop(roots, index, 'canvas', 'other', 0.5)).toEqual({ parentId: 'other', beforeId: null, position: 'into' })
    expect(resolveTreeDrop(roots, index, 'session', null, 0.5)).toEqual({ parentId: null, beforeId: null, position: 'into' })
    expect(resolveTreeDrop(roots, index, 'root', null, 0.5)).toBeUndefined()
  })
})
