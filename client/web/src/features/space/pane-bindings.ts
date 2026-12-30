import { type PaneOpenTarget, type PaneTarget } from './pane-target'
import { canSplit, needsSinglePane, paneIds, projectLayout, splitPane, swapPanes, type PaneState, type Rect } from './panes/model'

type BindingState = PaneState<PaneTarget>
type Unsent = (paneId: string) => boolean
type EmptyFactory = () => Extract<PaneTarget, { kind: 'empty' }>

export function newEmpty(): Extract<PaneTarget, { kind: 'empty' }> {
  return { kind: 'empty' }
}

export function reconcileBindings(
  state: BindingState,
  createEmpty: EmptyFactory = newEmpty,
): BindingState {
  let bindings = state.bindings
  const views = new Set<string>()
  const ids = paneIds(state.layout)
  // Prefer the focused copy when restoring an invalid layout with duplicate view IDs.
  for (const id of [state.focusedPaneId, ...ids.filter(id => id !== state.focusedPaneId)]) {
    const target = bindings[id]
    if (!target || (target.kind === 'vscode' && views.has(target.viewId))) {
      bindings = { ...bindings, [id]: createEmpty() }
    } else if (target.kind === 'vscode') {
      views.add(target.viewId)
    }
  }
  return bindings === state.bindings ? state : { ...state, bindings }
}

export function sameTarget(a: PaneTarget | undefined, b: PaneOpenTarget): boolean {
  switch (b.kind) {
    case 'thread': return a?.kind === b.kind && a.threadId === b.threadId
    case 'vscode': return a?.kind === b.kind && a.environmentId === b.environmentId && a.viewId === b.viewId
  }
}

export function bindPane(
  state: BindingState,
  paneId: string,
  target: PaneOpenTarget,
  createEmpty: EmptyFactory = newEmpty,
): BindingState {
  const ids = paneIds(state.layout)
  if (!ids.includes(paneId)) return state
  if (target.kind === 'vscode') {
    const source = ids.find(id => id !== paneId && sameTarget(state.bindings[id], target))
    if (source) {
      // Move the leaf, not its renderer: the host keyed by source remains mounted.
      return {
        ...swapPanes(state, source, paneId),
        bindings: { ...state.bindings, [paneId]: createEmpty() },
        focusedPaneId: source,
      }
    }
  }
  return { ...state, focusedPaneId: paneId, bindings: { ...state.bindings, [paneId]: target } }
}

export function canOpenDirectly(state: BindingState, paneId: string, unsent: Unsent): boolean {
  return state.bindings[paneId]?.kind === 'empty' && !unsent(paneId)
}

export function bindBeside(state: BindingState, sourceId: string, target: PaneOpenTarget, unsent: Unsent,
  bounds: Rect, fullscreen: boolean, createEmpty: EmptyFactory = newEmpty): BindingState | undefined {
  const ids = paneIds(state.layout)
  if (!ids.includes(sourceId)) return undefined
  const empty = ids.find(id => id !== sourceId && canOpenDirectly(state, id, unsent))
  if (empty) return bindPane(state, empty, target, createEmpty)
  const rect = needsSinglePane(state.layout, bounds) ? undefined
    : fullscreen ? bounds : projectLayout(state.layout, bounds).panes.get(sourceId)
  const axis = canSplit(state.layout, 'X', rect) ? 'X' : canSplit(state.layout, 'Y', rect) ? 'Y' : undefined
  if (!axis) return undefined
  const next = splitPane(state, sourceId, axis)
  return bindPane(next, next.focusedPaneId, target, createEmpty)
}
