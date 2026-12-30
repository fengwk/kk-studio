import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import type { ComponentType } from 'react'
import type { ChatSpaceDTO } from '@/shared/api/generated/contracts'
import { createUuid, isCanonicalUuid } from '@/shared/lib/uuid'
import { hasExactKeys, isRecord } from '@/shared/lib/value'

/**
 * What one ChatSpace pane shows. IDE view IDs are local to the mounted workbench.
 *
 * - `empty`: a pane with no resource open.
 * - `thread`: a public Thread.
 * - `vscode`: one VS Code workbench view of an environment.
 */
export type PaneTarget =
  | { kind: 'empty' }
  | { kind: 'thread'; threadId: string }
  | { kind: 'vscode'; environmentId: string; viewId: string; directory?: string }

type IdeTarget = Extract<PaneTarget, { kind: 'vscode' }>
const freshViews = new WeakSet<IdeTarget>()

export function createIdeTarget(environmentId: string, directory?: string): IdeTarget {
  const target: IdeTarget = { kind: 'vscode', environmentId, viewId: createUuid() }
  if (directory !== undefined) target.directory = directory
  freshViews.add(target)
  return target
}

/** Only the original local object may start a create, and only once. */
export function consumeFreshView(target: IdeTarget) {
  return freshViews.delete(target) ? { directory: target.directory } : undefined
}

export type PaneOpenTarget = Exclude<PaneTarget, { kind: 'empty' }>
export type OpenTarget = (target: PaneOpenTarget, anchor?: HTMLElement | null, placement?: 'beside') => void

type PaneTargetKind = PaneTarget['kind']

export function isIdeBinding(value: unknown): value is Omit<IdeTarget, 'viewId'> {
  return isRecord(value) && value.kind === 'vscode' && isCanonicalPositiveSigned64(value.environmentId)
    && (hasExactKeys(value, ['kind', 'environmentId'])
      || (hasExactKeys(value, ['kind', 'environmentId', 'directory']) && typeof value.directory === 'string' && !!value.directory.trim()))
}

export function isPaneTarget(value: unknown): value is PaneTarget {
  if (!isRecord(value)) return false
  switch (value.kind) {
    case 'empty':
      return hasExactKeys(value, ['kind'])
    case 'thread':
      return hasExactKeys(value, ['kind', 'threadId']) && isCanonicalPositiveSigned64(value.threadId)
    case 'vscode': {
      const { viewId, ...binding } = value
      return isCanonicalUuid(viewId) && isIdeBinding(binding)
    }
    default:
      return false
  }
}

/** One-shot focus handoff for opening a Thread composer. */
export type PaneFocusIntent = {
  token: number
}

/** What the ChatSpace gives the component that renders one pane target. */
export type PaneRendererProps<T extends PaneTarget> = PaneControls<T> & (T extends { kind: 'thread' } ? { space: ChatSpaceDTO } : object)

export type PaneControls<T extends PaneTarget> = {
  target: T
  /** The pane is the focused pane. */
  active: boolean
  /** Replace this pane's target in place. */
  replace: (next: PaneOpenTarget) => void
  /** Open another target through the ChatSpace open flow (directly, or after the pane picker). */
  open: (next: PaneOpenTarget, anchor?: HTMLElement | null) => void
  /** Open another target without replacing this pane: in an empty pane, otherwise in a new pane split from this one. */
  openBeside: (next: PaneOpenTarget) => void
  /** Report whether the pane holds unsent input; the ChatSpace confirms before replacing or closing it. */
  onUnsentChange: (unsent: boolean) => void
  /** Report a dynamic display title for this pane's header; cleared when the target changes. */
  onTitleChange?: (title: string | undefined) => void
  /** One-shot focus request targeting this pane's composer once ready and uncontested. */
  focusIntent?: PaneFocusIntent
  /** Acknowledge consumption or invalidation of a focus request token. */
  onConsumeFocusIntent?: (token: number) => void
  /** Reveal and focus the ChatSpace directory tree. */
  focusTree?: () => void
}

/** One renderer per target kind. The application layer composes them; the ChatSpace does not import renderers. */
export type PaneRenderers = {
  [K in PaneTargetKind]: ComponentType<PaneRendererProps<Extract<PaneTarget, { kind: K }>>>
}
