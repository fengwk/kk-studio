import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { createUuid, isCanonicalUuid } from '@/shared/lib/uuid'
import { hasExactKeys, isRecord } from '@/shared/lib/value'
import { isPaneTarget, type PaneTarget } from '../pane-target'
import { MAX_PANES, paneIds, type Layout, type PaneState } from '../panes/model'

export type State = PaneState<PaneTarget>
type Binding = Exclude<PaneTarget, { kind: 'vscode' }> | Omit<Extract<PaneTarget, { kind: 'vscode' }>, 'viewId'>
type Document = { layout: Layout; bindings: Record<string, Binding> }
export type Tab = { id: string; title: string | null; position: number; version: string; state: State; blocked?: boolean }
export type Patch = { title?: string | null; position?: number; layout?: Document }
export interface TabApi {
  list(): Promise<unknown>
  create(body: { layout: Document }): Promise<unknown>
  patch(id: string, body: Patch & { expectedVersion: string }): Promise<unknown>
  remove(id: string, expectedVersion: string): Promise<void>
}

function validLayout(value: unknown, seen = new Set<string>()): value is Layout {
  if (!isRecord(value) || seen.size >= MAX_PANES * 2 - 1) return false
  const id = value.paneId ?? value.splitId
  if (!isCanonicalUuid(id) || seen.has(id)) return false
  seen.add(id)
  return 'paneId' in value ? Object.keys(value).length === 1
    : (value.axis === 'X' || value.axis === 'Y') && typeof value.ratio === 'number'
      && value.ratio > 0 && value.ratio < 1 && Object.keys(value).length === 5
      && validLayout(value.first, seen) && validLayout(value.second, seen)
}

export function encode({ layout, bindings }: State): Document {
  const saved: Document['bindings'] = {}
  for (const id of paneIds(layout)) {
    const target = bindings[id]
    if (!isPaneTarget(target)) throw new Error('Invalid pane binding')
    if (target.kind === 'vscode') {
      const { environmentId, directory } = target
      saved[id] = { kind: 'vscode', environmentId, ...(directory === undefined ? {} : { directory }) }
    } else saved[id] = target
  }
  return { layout, bindings: saved }
}

function hydrate(value: unknown, previous?: PaneTarget): PaneTarget {
  if (isRecord(value) && value.kind === 'vscode' && !('viewId' in value)) {
    const target = { ...value, viewId: createUuid() }
    if (isPaneTarget(target) && target.kind === 'vscode') {
      return previous?.kind === 'vscode' && previous.environmentId === target.environmentId
        && previous.directory === target.directory ? previous : target
    }
  } else if (isPaneTarget(value) && value.kind !== 'vscode') return value
  throw new Error('Invalid shared binding')
}

export function restore(raw: unknown, previous?: Tab): Tab {
  if (!isRecord(raw) || !hasExactKeys(raw, ['id', 'position', 'title', 'version', 'layout'])
    || !isCanonicalPositiveSigned64(raw.id) || (raw.version !== '0' && !isCanonicalPositiveSigned64(raw.version))
    || typeof raw.position !== 'number' || !Number.isSafeInteger(raw.position) || raw.position < 0
    || !(raw.title === null || typeof raw.title === 'string') || !isRecord(raw.layout)
    || !hasExactKeys(raw.layout, ['layout', 'bindings']) || !validLayout(raw.layout.layout)
    || !isRecord(raw.layout.bindings)) throw new Error('Invalid tab')
  const { id, position, title, version } = raw
  const { layout, bindings } = raw.layout
  const ids = paneIds(layout)
  if (!hasExactKeys(bindings, ids)) throw new Error('Invalid pane set')
  const old = previous?.id === id ? previous.state : undefined
  const focusedPaneId = old && ids.includes(old.focusedPaneId) ? old.focusedPaneId : ids[0]!
  const state: State = { layout, bindings: {}, focusedPaneId }
  for (const key of ids) state.bindings[key] = hydrate(bindings[key], old?.bindings[key])
  return { id, position, title, version, state }
}
