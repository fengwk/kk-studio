import { FolderOpen, PanelsTopLeft } from 'lucide-react'
import { Button } from '@/shared/ui/controls/Button'
import { useCallback, useLayoutEffect, useRef, useState, type Dispatch, type SetStateAction } from 'react'
import type { ChatSpaceDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import type { TreeRow } from './resource-tree'
import { bindBeside, bindPane, canOpenDirectly, newEmpty, reconcileBindings, sameTarget } from './pane-bindings'
import { isPaneTarget, type PaneFocusIntent, type PaneOpenTarget, type PaneRendererProps, type PaneRenderers, type PaneTarget } from './pane-target'
import { closePane, paneIds, usePaneState, type PaneState, type Rect } from './panes'

export type OpenTarget = (target: PaneOpenTarget, anchor?: HTMLElement | null) => void

type Bindings = PaneState<PaneTarget>

function targetKey(target: PaneTarget) {
  switch (target.kind) {
    case 'empty': return 'empty'
    case 'thread': return `thread:${target.threadId}`
    case 'canvas': return `canvas:${target.canvasId}:${target.viewSlot}`
    case 'vscode': return `vscode:${target.environmentId}:${target.viewId}`
  }
}

export function useChatSpacePanes({
  userId,
  space,
  rows,
  renderers,
  closeView,
  report,
  focusTree,
}: {
  userId: string
  space: ChatSpaceDTO
  rows: ReadonlyMap<string, TreeRow>
  renderers: Partial<PaneRenderers>
  closeView: (viewId: string) => Promise<boolean>
  report: (message: string) => void
  focusTree?: () => void
}) {
  const { t } = useI18n()
  const [stored, store] = usePaneState(userId, space.id, isPaneTarget)
  const [observedRows, observe] = useState<ReadonlyMap<string, TreeRow>>()
  const createImplicitEmpty = useCallback(() => newEmpty(), [])
  const createImplicitEmptyRef = useRef(createImplicitEmpty)
  useLayoutEffect(() => {
    createImplicitEmptyRef.current = createImplicitEmpty
  }, [createImplicitEmpty])

  const state = reconcileBindings(stored, target => observedRows === rows || (
    target.kind !== 'canvas' || rows.get(target.canvasId)?.kind === 'canvas'
  ), createImplicitEmpty)
  if (observedRows !== rows) observe(rows)
  if (state !== stored) store(state)
  const [fullscreen, setFullscreen] = useState(false)
  const exitFullscreen = useCallback(() => setFullscreen(false), [])
  const [busy, setBusy] = useState(false)
  const locking = useRef(false)
  const [unsent, setUnsent] = useState<Readonly<Record<string, string>>>({})
  const [titles, setTitles] = useState<Readonly<Record<string, { key: string; title: string }>>>({})
  const [pick, setPick] = useState<{ target: PaneOpenTarget; anchor?: HTMLElement | null }>()
  const [confirm, setConfirm] = useState<{ run: () => void }>()
  const focusSeq = useRef(0)
  const [focusIntent, setFocusIntent] = useState<(PaneFocusIntent & { paneId: string }) | null>(null)
  const armFocusIntent = useCallback((paneId: string, source: PaneFocusIntent['source']) => {
    focusSeq.current += 1
    setFocusIntent({ paneId, token: focusSeq.current, source })
  }, [])
  const consumeFocusIntent = useCallback((token: number) => {
    setFocusIntent(current => (current?.token === token ? null : current))
  }, [])
  const bounds = useRef<Rect>({ x: 0, y: 0, width: 0, height: 0 })
  const onSizeChange = useCallback((box: Rect) => { bounds.current = box }, [])
  const setState = useCallback<Dispatch<SetStateAction<Bindings>>>(action => {
    if (!locking.current) {
      store(previous => reconcileBindings(
        typeof action === 'function' ? action(previous) : action,
        () => true,
        () => createImplicitEmptyRef.current(),
      ))
    }
  }, [store])
  const hasUnsent = useCallback((id: string) => {
    const current = state.bindings[id]
    return current !== undefined && unsent[id] === targetKey(current)
  }, [state.bindings, unsent])

  function transition(id: string, update: (previous: Bindings) => Bindings, next?: PaneOpenTarget, replacementAlreadyAuthorized = false) {
    if (locking.current) return
    const current = state.bindings[id]
    if (next && sameTarget(current, next)) {
      setState(previous => (previous.focusedPaneId === id ? previous : { ...previous, focusedPaneId: id }))
      if (next.kind === 'thread' && !replacementAlreadyAuthorized) {
        armFocusIntent(id, 'open')
      }
      return
    }
    const run = () => {
      if (current?.kind !== 'vscode') {
        setState(update)
        if (next?.kind === 'thread' && !replacementAlreadyAuthorized) {
          armFocusIntent(id, 'open')
        }
        return
      }
      locking.current = true
      setBusy(true)
      void closeView(current.viewId).then(ok => {
        if (ok) {
          store(previous => sameTarget(previous.bindings[id], current)
            ? reconcileBindings(update(previous), () => true, () => createImplicitEmptyRef.current()) : previous)
          if (next?.kind === 'thread' && !replacementAlreadyAuthorized) {
            armFocusIntent(id, 'open')
          }
        }
      }).catch(() => report(t('shared.requestFailed'))).finally(() => {
        locking.current = false
        setBusy(false)
      })
    }
    if (!replacementAlreadyAuthorized && hasUnsent(id)) setConfirm({ run })
    else run()
  }

  function idePane(environmentId: string, viewId: string) {
    return paneIds(state.layout).find(id => sameTarget(state.bindings[id], { kind: 'vscode', environmentId, viewId }))
  }

  const open: OpenTarget = (target, anchor) => {
    if (locking.current) return
    const existing = target.kind === 'vscode' && idePane(target.environmentId, target.viewId)
    if (existing) {
      setState(previous => ({ ...previous, focusedPaneId: existing }))
      return
    }
    if (canOpenDirectly(state, state.focusedPaneId, hasUnsent)) {
      const paneId = state.focusedPaneId
      setState(previous => bindPane(previous, paneId, target, () => createImplicitEmptyRef.current()))
      if (target.kind === 'thread') {
        armFocusIntent(paneId, 'open')
      }
    } else if (
      paneIds(state.layout).length === 1
      && target.kind === 'thread'
      && sameTarget(state.bindings[state.focusedPaneId], target)
    ) {
      // Single pane already displays this Thread: skip PanePicker and preserve its binding.
      armFocusIntent(state.focusedPaneId, 'open')
    } else setPick({ target, anchor })
  }

  function describePane(id: string, target: PaneTarget | undefined) {
    if (!target) return { title: '', content: null }
    const key = targetKey(target)
    const props: Omit<PaneRendererProps<PaneTarget>, 'target'> = {
      space,
      active: id === state.focusedPaneId,
      // Resource replacement is authorized before this callback is invoked.
      replace: next => transition(id, previous => bindPane(previous, id, next, () => createImplicitEmptyRef.current()), next, true),
      open,
      openBeside: next => {
        if (locking.current) return
        const placed = bindBeside(state, id, next, hasUnsent, bounds.current, fullscreen, () => createImplicitEmptyRef.current())
        if (placed) setState(placed)
        else report(t('pane.closeBeforeOpening'))
      },
      focusTree,
      focusIntent: focusIntent?.paneId === id ? { token: focusIntent.token, source: focusIntent.source } : undefined,
      onConsumeFocusIntent: consumeFocusIntent,
      onRequestComposerFocus: () => armFocusIntent(id, 'send'),
      onUnsentChange: value => {
        setUnsent(previous => {
          const next = value
            ? (previous[id] === key ? previous : { ...previous, [id]: key })
            : (previous[id] !== key ? previous : (() => { const copy = { ...previous }; delete copy[id]; return copy })())
          return next
        })
      },
      onTitleChange: title => setTitles(previous => {
        const existing = previous[id]
        if (title == null) {
          if (existing?.key !== key) return previous
          const next = { ...previous }
          delete next[id]
          return next
        }
        if (existing?.key === key && existing.title === title) return previous
        return { ...previous, [id]: { key, title } }
      }),
    }
    switch (target.kind) {
      case 'thread': {
        const branch = rows.get(target.threadId)
        return {
          title: branch?.kind === 'thread' ? branch.name : t('chatSpace.unavailable'),
          content: renderers.thread && <renderers.thread key={key} {...props} target={target} />,
        }
      }
      case 'canvas': return { title: rows.get(target.canvasId)?.name ?? t('pane.canvas'), content: renderers.canvas && <renderers.canvas key={key} {...props} target={target} /> }
      case 'vscode': return {
        title: titles[id]?.key === key ? titles[id].title : 'VS Code',
        connectionEnvironmentId: target.environmentId,
        content: renderers.vscode && <renderers.vscode key={key} {...props} target={target} />,
      }
      case 'empty': return { title: t('pane.empty'), content: <div className="ws-empty-pane">
        <PanelsTopLeft aria-hidden="true" /><strong>{t('pane.openItem')}</strong>
        {focusTree && <Button variant="secondary" onClick={focusTree}><FolderOpen size={16} aria-hidden="true" />{t('pane.browseDirectory')}</Button>}
      </div> }
    }
  }

  return {
    open,
    busy,
    exitFullscreen,
    idePaneLocation: (environmentId: string, viewId: string) => {
      const id = idePane(environmentId, viewId)
      if (id) return id === state.focusedPaneId ? 'current' as const : 'other' as const
    },
    focusedBinding: state.bindings[state.focusedPaneId],
    hasUnsentContent: paneIds(state.layout).some(hasUnsent),
    removeView: (viewId: string) => store(previous => {
      const id = paneIds(previous.layout).find(id => {
        const target = previous.bindings[id]
        return target?.kind === 'vscode' && target.viewId === viewId
      })
      if (!id) return previous
      const closed = closePane(previous, id)
      return closed === previous
        ? { ...previous, bindings: { ...previous.bindings, [id]: createImplicitEmptyRef.current() } }
        : closed
    }),
    layoutProps: {
      state, setState, createSplitBinding: () => createImplicitEmptyRef.current(),
      fullscreen, onFullscreenChange: setFullscreen, onSizeChange, describePane,
      suppressContentFocusPaneId: focusIntent?.paneId,
      onClosePane: (id: string) => transition(id, previous => closePane(previous, id)),
      picker: pick && {
        returnFocusTo: pick.anchor,
        onCancel: () => setPick(undefined),
        onSelect: (id: string) => {
          setPick(undefined)
          transition(id, previous => bindPane(previous, id, pick.target, () => createImplicitEmptyRef.current()), pick.target)
        },
      },
    },
    confirmation: <ConfirmActionModal pending={false} onClose={() => setConfirm(undefined)} modal={confirm ? {
      title: t('pane.discardUnsent'), description: t('pane.discardUnsentPrompt'), tone: 'danger',
      onConfirm: () => { setConfirm(undefined); confirm.run() },
    } : null} />,
  }
}
