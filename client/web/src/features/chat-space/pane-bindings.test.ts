import { describe, expect, it } from 'vitest'
import { bindBeside, bindPane, canOpenDirectly, newEmpty, reconcileBindings } from './pane-bindings'
import { type PaneOpenTarget, type PaneTarget } from './pane-target'
import { initialPaneState, paneIds, splitPane } from './panes/model'

const thread: PaneTarget = { kind: 'thread', threadId: 'thread' }
const other: PaneOpenTarget = { kind: 'thread', threadId: 'aaaaaaaa-0000-4000-8000-000000000001' }
const bounds = { x: 0, y: 0, width: 1100, height: 800 }
const noUnsent = () => false

function twoPanes() {
  const initial = initialPaneState<PaneTarget>()
  const first = initial.focusedPaneId
  const state = reconcileBindings(splitPane(initial, first, 'X', newEmpty))
  return { first, second: state.focusedPaneId, state }
}

describe('ChatSpace pane bindings', () => {
  it('splits into an atomically bound empty pane that can open directly', () => {
    const initial = initialPaneState<PaneTarget>()
    const first = initial.focusedPaneId
    const split = splitPane(initial, first, 'X', newEmpty)
    const second = split.focusedPaneId

    expect(paneIds(split.layout)).toEqual([first, second])
    expect(split.bindings[second]).toEqual({ kind: 'empty' })
    expect(canOpenDirectly(split, second, noUnsent)).toBe(true)
    expect(initial.bindings[second]).toBeUndefined()
  })

  it('only bypasses selection in an empty pane without unsent input', () => {
    const { state, first } = twoPanes()
    expect(canOpenDirectly(state, first, noUnsent)).toBe(true)
    expect(canOpenDirectly(state, first, () => true)).toBe(false)
    expect(canOpenDirectly(bindPane(state, first, thread), first, noUnsent)).toBe(false)
  })

  it('keeps an existing Thread pane intact when opened in another pane, while moving an identical IDE view', () => {
    const { state, first, second } = twoPanes()
    const ide: PaneTarget = { kind: 'vscode', environmentId: 'environment', viewId: 'view' }
    const bound = bindPane(bindPane(state, first, thread), second, thread)
    expect(bound.bindings[second]).toEqual(thread)
    expect(bound.bindings[first]).toEqual(thread)
    expect(bound.focusedPaneId).toBe(second)
    const movedIde = bindPane(bindPane(state, first, ide), second, ide)
    expect(paneIds(movedIde.layout)).toEqual([second, first])
    expect(movedIde.bindings[first]).toBe(ide)
    expect(movedIde.bindings[second]?.kind).toBe('empty')
    expect(movedIde.focusedPaneId).toBe(first)
  })

  it('opens beside in an empty pane before splitting; preserves unsent input', () => {
    const { state, first, second } = twoPanes()
    const source = bindPane(state, first, thread)
    expect(bindBeside(source, first, other, noUnsent, bounds, false)?.focusedPaneId).toBe(second)
    const next = bindBeside(source, first, other, id => id === second, bounds, false)!
    expect(next.focusedPaneId).not.toBe(second)
    expect(next.bindings[next.focusedPaneId]).toEqual(other)
    expect(next.bindings[second]).toBe(source.bindings[second])
    expect(bindBeside(source, first, other, () => true, { ...bounds, height: 300 }, false)).toBeUndefined()
  })
})
