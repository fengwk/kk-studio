import { useCallback, useLayoutEffect, useRef, useState, type Dispatch, type SetStateAction } from 'react'
import type { ChatSpaceDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import type { TreeRow } from './resource-tree'
import { bindBeside, bindPane, canOpenDirectly, newDraft, reconcileBindings, resolveDraftFolderId, sameTarget } from './pane-bindings'
import { isPaneTarget, type PaneFocusIntent, type PaneOpenTarget, type PaneRendererProps, type PaneRenderers, type PaneTarget } from './pane-target'
import { closePane, paneIds, usePaneState, type PaneState, type Rect } from './panes'

export type OpenTarget = (target: PaneOpenTarget, anchor?: HTMLElement | null) => void

type Bindings = PaneState<PaneTarget>

function isSupportedPaneTarget(value: unknown): value is PaneTarget {
  return isPaneTarget(value) && (value.kind === 'canvas' || value.kind === 'vscode')
}

function targetKey(target: PaneTarget) {
  switch (target.kind) {
    case 'draft': return `draft:${target.draftId}`
    case 'thread': return `thread:${target.threadId}`
    case 'canvas': return `canvas:${target.canvasId}:${target.viewSlot}`
    case 'vscode': return `vscode:${target.environmentId}:${target.viewId}`
  }
}

export function useWorkspacePanes({
  userId,
  space,
  rows,
  roots = [],
  renderers,
  closeView,
  report,
  focusTree,
  draftDirectoryItemId,
}: {
  userId: string
  space: ChatSpaceDTO & { defaultAgentName?: string | null; defaultEnvironmentId?: string | null; defaultYoloEnabled: boolean }
  rows: ReadonlyMap<string, TreeRow>
  roots?: readonly TreeRow[]
  renderers: Partial<PaneRenderers>
  closeView: (viewId: string) => Promise<boolean>
  report: (message: string) => void
  focusTree?: () => void
  draftDirectoryItemId?: string
}) {
  const { t } = useI18n()
  const [stored, store] = usePaneState(userId, space.id, isSupportedPaneTarget)
  const [observedRows, observe] = useState<ReadonlyMap<string, TreeRow>>()
  const defaultDraftFolderId = resolveDraftFolderId(rows, roots, draftDirectoryItemId)
  const createImplicitDraft = useCallback(() => newDraft(defaultDraftFolderId), [defaultDraftFolderId])
  const createImplicitDraftRef = useRef(createImplicitDraft)
  useLayoutEffect(() => {
    createImplicitDraftRef.current = createImplicitDraft
  }, [createImplicitDraft])

  const [lockedDraftIds, setLockedDraftIds] = useState<ReadonlySet<string>>(() => {
    const locked = new Set<string>()
    for (const target of Object.values(stored.bindings)) {
      if (target?.kind === 'draft' && target.folderId !== undefined) {
        locked.add(target.draftId)
      }
    }
    return locked
  })
  const lockedDraftIdsRef = useRef(lockedDraftIds)
  useLayoutEffect(() => {
    lockedDraftIdsRef.current = lockedDraftIds
  }, [lockedDraftIds])
  const lockDraftId = useCallback((draftId: string) => {
    if (!lockedDraftIdsRef.current.has(draftId)) {
      const next = new Set(lockedDraftIdsRef.current)
      next.add(draftId)
      lockedDraftIdsRef.current = next
      setLockedDraftIds(next)
    }
  }, [])

  const state = reconcileBindings(stored, target => observedRows === rows || (
    target.kind === 'thread' ? rows.get(target.threadId)?.kind === 'thread'
      : target.kind !== 'canvas' || rows.get(target.canvasId)?.kind === 'canvas'
  ), createImplicitDraft)
  if (observedRows !== rows) observe(rows)
  if (state !== stored) store(state)
  const [fullscreen, setFullscreen] = useState(false)
  const exitFullscreen = useCallback(() => setFullscreen(false), [])
  const [busy, setBusy] = useState(false)
  const locking = useRef(false)
  const [unsent, setUnsent] = useState<Readonly<Record<string, string>>>({})
  const unsentRef = useRef(unsent)
  useLayoutEffect(() => {
    unsentRef.current = unsent
  }, [unsent])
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
        () => createImplicitDraftRef.current(),
      ))
    }
  }, [store])
  const hasUnsent = useCallback((id: string) => {
    const current = state.bindings[id]
    return current !== undefined && unsent[id] === targetKey(current)
  }, [state.bindings, unsent])

  const syncEmptyDraftsToDirectory = useCallback((directoryItemId: string) => {
    const folderId = resolveDraftFolderId(rows, roots, directoryItemId)
    setState(previous => {
      let nextBindings: Bindings['bindings'] | undefined
      for (const id of paneIds(previous.layout)) {
        const target = previous.bindings[id]
        const populated = target !== undefined && unsentRef.current[id] === targetKey(target)
        if (
          target?.kind === 'draft'
          && !lockedDraftIdsRef.current.has(target.draftId)
          && !populated
          && target.folderId !== folderId
        ) {
          nextBindings ??= { ...previous.bindings }
          nextBindings[id] = folderId
            ? { kind: 'draft', draftId: target.draftId, folderId }
            : { kind: 'draft', draftId: target.draftId }
        }
      }
      return nextBindings ? { ...previous, bindings: nextBindings } : previous
    })
  }, [rows, roots, setState])

  function transition(id: string, update: (previous: Bindings) => Bindings, next?: PaneOpenTarget, replacementAlreadyAuthorized = false) {
    if (locking.current) return
    if (next?.kind === 'draft' && next.folderId !== undefined) {
      lockDraftId(next.draftId)
    }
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
            ? reconcileBindings(update(previous), () => true, () => createImplicitDraftRef.current()) : previous)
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

  const open: OpenTarget = (target, anchor) => {
    if (locking.current) return
    if (target.kind === 'draft' && target.folderId !== undefined) {
      lockDraftId(target.draftId)
    }
    if (canOpenDirectly(state, state.focusedPaneId, hasUnsent)) {
      const paneId = state.focusedPaneId
      setState(previous => bindPane(previous, paneId, target, () => createImplicitDraftRef.current()))
      if (target.kind === 'thread') {
        armFocusIntent(paneId, 'open')
      }
    } else if (
      paneIds(state.layout).length === 1
      && target.kind === 'thread'
      && sameTarget(state.bindings[state.focusedPaneId], target)
    ) {
      // Single pane already displays this Thread: skip PanePicker and preserve binding/draft.
      armFocusIntent(state.focusedPaneId, 'open')
    } else setPick({ target, anchor })
  }

  function describePane(id: string, target: PaneTarget | undefined) {
    if (!target) return { title: '', content: null }
    const key = targetKey(target)
    const props: Omit<PaneRendererProps<PaneTarget>, 'target'> = {
      space,
      active: id === state.focusedPaneId,
      // First sends and confirmed branch/fork actions have already authorized this replacement.
      replace: next => transition(id, previous => bindPane(previous, id, next, () => createImplicitDraftRef.current()), next, true),
      open,
      openBeside: next => {
        if (locking.current) return
        if (next.kind === 'draft' && next.folderId !== undefined) {
          lockDraftId(next.draftId)
        }
        const placed = bindBeside(state, id, next, hasUnsent, bounds.current, fullscreen, () => createImplicitDraftRef.current())
        if (placed) setState(placed)
        else report(t('pane.closeBeforeOpening'))
      },
      focusTree,
      focusIntent: focusIntent?.paneId === id ? { token: focusIntent.token, source: focusIntent.source } : undefined,
      onConsumeFocusIntent: consumeFocusIntent,
      onRequestComposerFocus: () => armFocusIntent(id, 'send'),
      onUnsentChange: value => {
        if (value && target.kind === 'draft') {
          lockDraftId(target.draftId)
          if (target.folderId === undefined && defaultDraftFolderId) {
            setState(previous => {
              const current = previous.bindings[id]
              if (current?.kind !== 'draft' || current.draftId !== target.draftId || current.folderId !== undefined) {
                return previous
              }
              return { ...previous, bindings: { ...previous.bindings, [id]: { ...current, folderId: defaultDraftFolderId } } }
            })
          }
        }
        setUnsent(previous => {
          const next = value
            ? (previous[id] === key ? previous : { ...previous, [id]: key })
            : (previous[id] !== key ? previous : (() => { const copy = { ...previous }; delete copy[id]; return copy })())
          unsentRef.current = next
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
      case 'thread': return { title: renderers.thread ? rows.get(target.threadId)?.name ?? t('pane.thread') : t('workspace.unavailable'), content: renderers.thread && <renderers.thread key={key} {...props} target={target} /> }
      case 'canvas': return { title: rows.get(target.canvasId)?.name ?? t('pane.canvas'), content: renderers.canvas && <renderers.canvas key={key} {...props} target={target} /> }
      case 'vscode': return { title: titles[id]?.key === key ? titles[id].title : 'VS Code', content: renderers.vscode && <renderers.vscode key={key} {...props} target={target} /> }
      case 'draft': {
        const resolvedTarget = target.folderId !== undefined || !defaultDraftFolderId
          ? target
          : { ...target, folderId: defaultDraftFolderId }
        return { title: renderers.draft ? t('pane.newSession') : t('workspace.unavailable'), content: renderers.draft && <renderers.draft key={key} {...props} target={resolvedTarget} /> }
      }
    }
  }

  return {
    open,
    busy,
    exitFullscreen,
    focusedBinding: state.bindings[state.focusedPaneId],
    syncEmptyDraftsToDirectory,
    hasUnsentContent: paneIds(state.layout).some(hasUnsent),
    removeView: (viewId: string) => store(previous => {
      const id = paneIds(previous.layout).find(id => {
        const target = previous.bindings[id]
        return target?.kind === 'vscode' && target.viewId === viewId
      })
      if (!id) return previous
      const closed = closePane(previous, id)
      return closed === previous
        ? bindPane(previous, id, createImplicitDraftRef.current(), () => createImplicitDraftRef.current())
        : closed
    }),
    layoutProps: {
      state, setState, fullscreen, onFullscreenChange: setFullscreen, onSizeChange, describePane,
      suppressContentFocusPaneId: focusIntent?.paneId,
      onClosePane: (id: string) => transition(id, previous => closePane(previous, id)),
      picker: pick && {
        returnFocusTo: pick.anchor,
        onCancel: () => setPick(undefined),
        onSelect: (id: string) => {
          setPick(undefined)
          transition(id, previous => bindPane(previous, id, pick.target, () => createImplicitDraftRef.current()), pick.target)
        },
      },
    },
    confirmation: <ConfirmActionModal pending={false} onClose={() => setConfirm(undefined)} modal={confirm ? {
      title: t('pane.discardUnsent'), description: t('pane.discardUnsentPrompt'), tone: 'danger',
      onConfirm: () => { setConfirm(undefined); confirm.run() },
    } : null} />,
  }
}
