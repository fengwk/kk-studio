import { renderHook } from '@testing-library/react'
import { expect, it } from 'vitest'
import { scopedStorageKey } from '@/shared/deployment-scope'
import { reconcileBindings } from '../pane-bindings'
import { isPaneTarget, type PaneTarget } from '../pane-target'
import { initialPaneState, splitPane } from './model'
import { discardClonedPaneLayouts, usePaneState } from './usePaneState'

it('restores a single focused IDE binding on refresh but no copied runtime IDs after clone detection', () => {
  const target = { kind: 'vscode', environmentId: '2701131776000000001', viewId: 'a1000000-0000-4000-8000-000000000001' } as const
  const first = initialPaneState<PaneTarget>()
  const split = splitPane(first, first.focusedPaneId, 'X')
  const key = scopedStorageKey('chat-space-panes:["101","201"]')
  const raw = JSON.stringify({ version: 2, ...split, bindings: { [first.focusedPaneId]: target, [split.focusedPaneId]: target } })
  sessionStorage.setItem(key, raw)
  const useRestoredState = () => reconcileBindings(usePaneState('101', '201', isPaneTarget)[0])
  const refreshed = renderHook(useRestoredState)
  expect(refreshed.result.current.bindings).toEqual({ [first.focusedPaneId]: { kind: 'empty' }, [split.focusedPaneId]: target })
  refreshed.unmount()
  discardClonedPaneLayouts('101')
  const clone = renderHook(useRestoredState)
  expect(clone.result.current.focusedPaneId).not.toBe(split.focusedPaneId)
  expect(Object.values(clone.result.current.bindings)).toEqual([{ kind: 'empty' }])
  clone.unmount()
  sessionStorage.removeItem(key)
})
