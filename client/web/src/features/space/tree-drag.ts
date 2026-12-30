import type { TreeDrop, TreeRow } from './resource-tree'

export type DragCancellation = 'sourceMissing' | 'sourceMoved' | 'targetMissing' | 'targetMoved' | 'orderChanged' | 'invalidDrop'

const HOLD_MS = 380
const MOVE_TOLERANCE = 8
const SCROLL_EDGE = 40

type DropActions = {
  resolve: (sourceId: string, targetId: string | null, relativeY: number) => TreeDrop | undefined
  move: (sourceId: string, drop: TreeDrop) => void
  lookup: (id: string) => TreeRow | undefined
  peers: (row: TreeRow) => string[]
  cancel: (reason: DragCancellation) => void
}

type Point = { clientX: number; clientY: number }
type Placement = { row: TreeRow; peers: string[] }

function orderChanged({ row, peers }: Placement, latest: string[]) {
  // Index shifts from inserts/removals alone do not move a row relative to surviving peers.
  const previous = peers.indexOf(row.id)
  const before = new Set(peers.slice(0, previous))
  const after = new Set(peers.slice(previous + 1))
  const i = latest.indexOf(row.id)
  return latest.slice(0, i).some(id => after.has(id)) || latest.slice(i + 1).some(id => before.has(id))
}

/** Bind native mouse dragging and a touch hold that does not intercept ordinary scrolling. */
export function bindTreeDrag(tree: HTMLElement, { resolve, move, lookup, peers, cancel }: DropActions) {
  const listeners = new AbortController()
  let source: (Placement & { element: HTMLElement }) | undefined
  let landing: { target?: Placement; y: number; drop: TreeDrop } | undefined
  let marker: HTMLElement | undefined
  let hold: ReturnType<typeof setTimeout> | undefined
  let touch: { id: number; start: Point } | undefined
  let frame: number | undefined
  let point: Point | undefined

  const rowAt = (target: EventTarget | null) => {
    const row = target instanceof Element ? target.closest<HTMLElement>('[data-tree-row]') : null
    return row && tree.contains(row) ? row : undefined
  }
  const movableRow = (target: EventTarget | null) => {
    if (!(target instanceof Element) || target.closest('button, input, a, [data-tree-action]')) return
    const row = rowAt(target)
    return row?.hasAttribute('data-tree-movable') ? row : undefined
  }
  function begin(element: HTMLElement) {
    const id = element.dataset.treeRow
    const row = id ? lookup(id) : undefined
    if (!row) return false
    source = { element, row, peers: peers(row) }
    element.dataset.treeDragging = ''
    tree.dataset.treeDragging = ''
    return true
  }

  function cancelDrag(reason: DragCancellation) {
    reset()
    cancel(reason)
  }

  function refresh() {
    if (!source) return
    const current = lookup(source.row.id)
    if (!current || current.kind !== source.row.kind) return cancelDrag('sourceMissing')
    if (current.parentId !== source.row.parentId) return cancelDrag('sourceMoved')
    if (orderChanged(source, peers(current))) return cancelDrag('orderChanged')
    if (!landing) return
    if (landing.target) {
      const target = lookup(landing.target.row.id)
      if (!target || target.kind !== landing.target.row.kind) return cancelDrag('targetMissing')
      if (target.parentId !== landing.target.row.parentId) return cancelDrag('targetMoved')
      if (orderChanged(landing.target, peers(target))) return cancelDrag('orderChanged')
    }
    const drop = resolve(current.id, landing.target?.row.id ?? null, landing.y)
    if (!marker || !tree.contains(marker) || !drop || drop.parentId !== landing.drop.parentId) return cancelDrag('invalidDrop')
    landing.drop = drop
  }

  function mark(row?: HTMLElement, position?: TreeDrop['position']) {
    if (marker && marker !== row) delete marker.dataset.treeDrop
    marker = row
    if (marker && position) marker.dataset.treeDrop = position
  }

  function findDrop({ clientX, clientY }: Point) {
    const target = document.elementFromPoint(clientX, clientY)
    const row = rowAt(target)
    const root = target?.closest<HTMLElement>('[data-tree-root-drop]')
    const id = source?.row.id
    const targetRow = row?.dataset.treeRow ? lookup(row.dataset.treeRow) : undefined
    const rect = row?.getBoundingClientRect()
    const y = rect?.height ? (clientY - rect.top) / rect.height : 0.5
    const drop = id && targetRow && rect?.height ? resolve(id, targetRow.id, y)
      : id && root && tree.contains(root) ? resolve(id, null, y) : undefined
    landing = drop ? { target: targetRow && { row: targetRow, peers: peers(targetRow) }, y, drop } : undefined
    mark(drop ? row ?? root ?? undefined : undefined, drop?.position)
    return drop
  }

  function reset() {
    clearTimeout(hold)
    if (frame !== undefined) cancelAnimationFrame(frame)
    if (source) delete source.element.dataset.treeDragging
    delete tree.dataset.treeDragging
    mark()
    source = touch = frame = point = hold = landing = undefined
  }

  function commit(at: Point) {
    refresh()
    const id = source?.row.id
    // Commit the last marked location, not a row that shifted beneath the pointer.
    const drop = point ? landing?.drop : findDrop(at)
    reset()
    if (id && drop) move(id, drop)
  }

  function scroll() {
    frame = undefined
    if (!point || !source) return
    const { top, bottom, height, left, right } = tree.getBoundingClientRect()
    const { clientX, clientY } = point
    if (clientX < left || clientX > right || clientY < top || clientY > bottom) return
    const edge = Math.min(SCROLL_EDGE, height / 3)
    const delta = clientY < top + edge ? clientY - (top + edge) : Math.max(0, clientY - (bottom - edge))
    if (!delta) return
    const before = tree.scrollTop
    tree.scrollTop += delta / 3
    if (tree.scrollTop !== before) {
      findDrop(point)
      frame = requestAnimationFrame(scroll)
    }
  }

  function track(at: Point) {
    if (point?.clientX === at.clientX && point.clientY === at.clientY) return landing?.drop
    point = { clientX: at.clientX, clientY: at.clientY }
    const drop = findDrop(point)
    frame ??= requestAnimationFrame(scroll)
    return drop
  }

  const options = { signal: listeners.signal }
  tree.addEventListener('dragstart', event => {
    const row = movableRow(event.target)
    if (!row || touch || !event.dataTransfer || !row.dataset.treeRow) {
      if (rowAt(event.target)) event.preventDefault()
      return
    }
    if (!begin(row)) { event.preventDefault(); return }
    event.dataTransfer.effectAllowed = 'move'
    event.dataTransfer.setData('text/plain', row.dataset.treeRow)
  }, options)
  tree.addEventListener('dragover', event => {
    if (!source || touch || !track(event)) return
    event.preventDefault()
    if (event.dataTransfer) event.dataTransfer.dropEffect = 'move'
  }, options)
  tree.addEventListener('dragleave', event => {
    if (event.relatedTarget instanceof Node && tree.contains(event.relatedTarget)) return
    if (!event.relatedTarget && tree.contains(document.elementFromPoint(event.clientX, event.clientY))) return
    point = landing = undefined
    mark()
  }, options)
  tree.addEventListener('drop', event => {
    if (!source || touch) return
    event.preventDefault()
    commit(event)
  }, options)
  tree.addEventListener('dragend', reset, options)

  tree.addEventListener('touchstart', event => {
    if (event.touches.length !== 1) { reset(); return }
    const row = movableRow(event.target), first = event.touches[0]
    if (!row || !first || source) return
    touch = { id: first.identifier, start: { clientX: first.clientX, clientY: first.clientY } }
    hold = setTimeout(() => {
      if (!tree.contains(row) || !row.hasAttribute('data-tree-movable') || !begin(row)) reset()
    }, HOLD_MS)
  }, { ...options, passive: true })
  tree.addEventListener('touchmove', event => {
    if (!touch) return
    const current = Array.from(event.touches).find(item => item.identifier === touch?.id)
    if (!current || event.touches.length !== 1) { reset(); return }
    if (!source) {
      if (Math.hypot(current.clientX - touch.start.clientX, current.clientY - touch.start.clientY) > MOVE_TOLERANCE) reset()
      return
    }
    event.preventDefault()
    track(current)
  }, { ...options, passive: false })
  tree.addEventListener('touchend', event => {
    if (!touch) return
    const current = Array.from(event.changedTouches).find(item => item.identifier === touch?.id)
    if (!current) return
    if (!source) { reset(); return }
    event.preventDefault()
    commit(current)
  }, { ...options, passive: false })
  tree.addEventListener('touchcancel', reset, options)
  tree.addEventListener('contextmenu', event => {
    if (!touch) return
    event.preventDefault()
    event.stopImmediatePropagation()
  }, { ...options, capture: true })

  return {
    refresh,
    dispose: () => { listeners.abort(); reset() },
  }
}
