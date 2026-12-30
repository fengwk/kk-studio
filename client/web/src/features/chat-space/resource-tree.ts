export type TreeRow = {
  id: string
  name: string
  parentId: string | null
  level: number
  children: TreeRow[]
  kind: 'folder' | 'session' | 'thread'
}

export function indexRows(rows: TreeRow[]): Map<string, TreeRow> {
  const index = new Map<string, TreeRow>()
  function visit(row: TreeRow) {
    index.set(row.id, row)
    row.children.forEach(visit)
  }
  rows.forEach(visit)
  return index
}

export function visibleRows(rows: TreeRow[], expanded: ReadonlySet<string>, filter: string): TreeRow[] {
  const search = filter.trim().toLowerCase()
  function visit(row: TreeRow): TreeRow[] {
    if (!search) return [row, ...(expanded.has(row.id) ? row.children.flatMap(visit) : [])]
    const descendants = row.children.flatMap(visit)
    return descendants.length || row.name.toLowerCase().includes(search) ? [row, ...descendants] : []
  }
  return rows.flatMap(visit)
}

export type TreeDrop = { parentId: string | null; beforeId: string | null; afterId?: string; position: 'before' | 'after' | 'into' }

/** Resolve the visible drop marker and the same-kind anchor in server order, not display order. */
export function resolveTreeDrop(roots: TreeRow[], index: ReadonlyMap<string, TreeRow>, sourceId: string, targetId: string | null,
  relativeY: number): TreeDrop | undefined {
  const source = index.get(sourceId)
  if (!source || source.kind === 'thread') return
  if (targetId === null) return source.parentId !== null ? { parentId: null, beforeId: null, position: 'into' } : undefined
  const target = index.get(targetId)
  if (!target || target.kind === 'thread' || source === target) return
  const folder = source.kind === 'folder'
  if (folder && target.kind !== 'folder') return
  const into = target.kind === 'folder' && (!folder || relativeY >= 0.25 && relativeY <= 0.75)
  const parentId = into ? target.id : target.parentId
  for (let id = parentId; id; id = index.get(id)?.parentId ?? null) if (id === source.id) return
  if (folder && source.parentId === null && parentId !== null && roots.length === 1) return
  const siblings = (parentId ? index.get(parentId)?.children ?? [] : roots)
    .filter(row => (row.kind === 'folder') === folder && row.id !== sourceId)
  const position = into ? 'into' : relativeY < 0.5 ? 'before' : 'after'
  if (position === 'after') return { parentId, beforeId: null, afterId: target.id, position }
  const beforeId = into ? (!folder && source.parentId === parentId ? siblings[0]?.id ?? null : null)
    : target.id
  return { parentId, beforeId, position }
}
