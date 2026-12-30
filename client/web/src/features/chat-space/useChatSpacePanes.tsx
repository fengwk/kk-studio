import { PanelsTopLeft } from 'lucide-react'
import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, useSyncExternalStore, type Dispatch, type SetStateAction } from 'react'
import type { ChatSpaceDTO } from '@/shared/api/generated/contracts'
import { isNotFoundError } from '@/shared/api/client'
import { useI18n } from '@/shared/i18n'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import { QueryClientProvider, useQueries, useQueryClient, type QueryClient } from '@tanstack/react-query'
import { BoundThread } from './workbench/BoundThread'
import { bindBeside, bindPane, canOpenDirectly, newEmpty, reconcileBindings, sameTarget } from './pane-bindings'
import { useResourceSync } from '@/platform/app-events/useResourceSync'
import { resolveThread, tabApi } from './workbench/api'
import { Workbench, single } from './workbench/store'
import type { Tab } from './workbench/model'
import { TabBar } from './workbench/TabBar'
import { type OpenTarget, type PaneFocusIntent, type PaneOpenTarget, type PaneControls, type PaneRenderers, type PaneTarget } from './pane-target'
import { closePane, paneIds, PaneLayout, type PaneState, type Rect } from './panes'

type Bindings = PaneState<PaneTarget>

function closeBinding(state: Bindings, id: string): Bindings {
  const closed = closePane(state, id)
  return closed === state && state.bindings[id]?.kind === 'vscode'
    ? { ...state, bindings: { ...state.bindings, [id]: newEmpty() } }
    : closed
}

function targetKey(target: PaneTarget) {
  switch (target.kind) {
    case 'empty': return 'empty'
    case 'thread': return `thread:${target.threadId}`
    case 'vscode': return `vscode:${target.environmentId}:${target.viewId}`
  }
}

export function useChatSpacePanes({
  userId,
  spaces,
  spaceClient,
  renderers,
  closeView,
  report,
  focusTree,
  initialIdePane,
}: {
  userId: string
  spaces: ChatSpaceDTO[]
  spaceClient?: (id: string) => QueryClient
  renderers: Partial<PaneRenderers>
  closeView: (viewId: string) => Promise<boolean>
  report: (message: string) => void
  focusTree?: () => void
  initialIdePane?: { target: Extract<PaneTarget, { kind: 'vscode' }>; consume: () => void }
}) {
  const { t } = useI18n()
  const failure = () => report(t('shared.requestFailed'))
  const workbench = useMemo(() => new Workbench(tabApi, userId), [userId])
  const { tabs, selected, loaded, busy } = useSyncExternalStore(workbench.subscribe, workbench.snapshot)
  useResourceSync({ kind: 'workbench-tabs' }, { sync: workbench.sync, syncOn: name => name === 'changed' })
  useEffect(() => { void workbench.sync() }, [workbench])
  const consumed = useRef<string | undefined>(undefined)
  useEffect(() => {
    if (!loaded || busy || !initialIdePane || consumed.current === initialIdePane.target.viewId) return
    consumed.current = initialIdePane.target.viewId
    void workbench.create(initialIdePane.target)
    initialIdePane.consume()
  }, [initialIdePane, workbench, loaded, busy])
  const parent = useQueryClient()
  const mounted = tabs.filter(tab => workbench.visited.has(tab.id)).sort((a, b) => a.id.localeCompare(b.id))
  const threadIds = [...new Set(mounted.flatMap(tab => Object.values(tab.state.bindings)
    .flatMap(target => target?.kind === 'thread' ? [target.threadId] : [])))]
  const locations = useQueries({ queries: threadIds.map(threadId => ({
    queryKey: ['workbench-thread', userId, threadId],
    queryFn: ({ signal }: { signal: AbortSignal }) => resolveThread(threadId, signal),
    retry: false,
  })) })
  const boundSpaces = new Set(locations.flatMap(result => result.data ? [result.data.spaceId] : []))
  const active = tabs.find(tab => tab.id === selected)
  const [empty] = useState(() => single())
  const state = active?.state ?? empty
  const store = useCallback<Dispatch<SetStateAction<Bindings>>>(action => {
    if (active) workbench.update(active, action)
  }, [active, workbench])
  const [fullscreen, setFullscreen] = useState(false)
  const exitFullscreen = useCallback(() => setFullscreen(false), [])
  const locking = useRef(false)
  const [unsent, setUnsent] = useState<Readonly<Record<string, string>>>({})
  const [titles, setTitles] = useState<Readonly<Record<string, { key: string; title: string }>>>({})
  const [pick, setPick] = useState<{ target: PaneOpenTarget; anchor?: HTMLElement | null }>()
  const [confirm, setConfirm] = useState<{ run: () => void }>()
  const focusSeq = useRef(0)
  const [focusIntent, setFocusIntent] = useState<(PaneFocusIntent & { paneId: string }) | null>(null)
  const armFocusIntent = useCallback((paneId: string) => {
    focusSeq.current += 1
    setFocusIntent({ paneId, token: focusSeq.current })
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
        newEmpty,
      ))
    }
  }, [store])
  useLayoutEffect(() => {
    setFullscreen(false)
    setPick(undefined)
    setFocusIntent(null)
  }, [selected])
  function dirty(tab: Tab, id: string) {
    const current = tab.state.bindings[id]
    return current !== undefined && unsent[`${tab.id}:${id}`] === targetKey(current)
  }
  useLayoutEffect(() => { workbench.configure(failure, dirty) })
  const hasUnsent = (id: string) => !!active && dirty(active, id)

  function guard(affected: Tab[], run: () => void, onlyPane?: string) {
    if (locking.current || busy) return
    const entries = affected.flatMap(tab => (onlyPane ? [onlyPane] : paneIds(tab.state.layout)).map(id => ({ tab, id })))
    const proceed = async () => {
      locking.current = true
      try {
        for (const { tab, id } of entries) {
          const target = tab.state.bindings[id]
          if (workbench.visited.has(tab.id) && target?.kind === 'vscode' && !await closeView(target.viewId)) return
        }
        run()
      } catch { failure() } finally { locking.current = false }
    }
    if (entries.some(({ tab, id }) => dirty(tab, id))) setConfirm({ run: proceed })
    else void proceed()
  }

  function transition(id: string, update: (previous: Bindings) => Bindings, next?: PaneOpenTarget, replacementAlreadyAuthorized = false) {
    if (locking.current || active?.blocked || busy) return
    const current = state.bindings[id]
    if (next && sameTarget(current, next)) {
      setState(previous => (previous.focusedPaneId === id ? previous : { ...previous, focusedPaneId: id }))
      if (next.kind === 'thread' && !replacementAlreadyAuthorized) {
        armFocusIntent(id)
      }
      return
    }
    const run = () => {
      if (current?.kind !== 'vscode') {
        setState(update)
        if (next?.kind === 'thread' && !replacementAlreadyAuthorized) {
          armFocusIntent(id)
        }
        return
      }
      locking.current = true
      void closeView(current.viewId).then(ok => {
        if (ok) {
          store(previous => sameTarget(previous.bindings[id], current)
            ? reconcileBindings(update(previous), newEmpty) : previous)
          if (next?.kind === 'thread' && !replacementAlreadyAuthorized) {
            armFocusIntent(id)
          }
        }
      }).catch(() => report(t('shared.requestFailed'))).finally(() => {
        locking.current = false
      })
    }
    if (!replacementAlreadyAuthorized && hasUnsent(id)) setConfirm({ run })
    else run()
  }

  function idePane(environmentId: string, viewId: string) {
    return paneIds(state.layout).find(id => sameTarget(state.bindings[id], { kind: 'vscode', environmentId, viewId }))
  }

  function openBeside(id: string, target: PaneOpenTarget) {
    if (locking.current) return
    const placed = bindBeside(state, id, target, hasUnsent, bounds.current, fullscreen, newEmpty)
    if (placed) setState(placed)
    else report(t('pane.closeBeforeOpening'))
  }

  const open: OpenTarget = (target, anchor, placement) => {
    if (locking.current) return
    if (!active) {
      if (loaded && !busy) void workbench.create(target)
      else failure()
      return
    }
    const existing = target.kind === 'vscode' && idePane(target.environmentId, target.viewId)
    if (existing) {
      setState(previous => ({ ...previous, focusedPaneId: existing }))
      return
    }
    if (placement === 'beside') {
      openBeside(state.focusedPaneId, target)
    } else if (canOpenDirectly(state, state.focusedPaneId, hasUnsent)) {
      const paneId = state.focusedPaneId
      setState(previous => bindPane(previous, paneId, target, newEmpty))
      if (target.kind === 'thread') {
        armFocusIntent(paneId)
      }
    } else if (
      paneIds(state.layout).length === 1
      && target.kind === 'thread'
      && sameTarget(state.bindings[state.focusedPaneId], target)
    ) {
      // Single pane already displays this Thread: skip PanePicker and preserve its binding.
      armFocusIntent(state.focusedPaneId)
    } else setPick({ target, anchor })
  }

  function describePane(tab: Tab, id: string, target: PaneTarget | undefined) {
    const localId = `${tab.id}:${id}`
    if (!target) return { title: '', content: null }
    const key = targetKey(target)
    const props: Omit<PaneControls<PaneTarget>, 'target'> = {
      active: tab === active && id === state.focusedPaneId,
      // Resource replacement is authorized before this callback is invoked.
      replace: next => tab === active && transition(id, previous => bindPane(previous, id, next, newEmpty), next, true),
      open: (next, anchor) => { if (tab === active) open(next, anchor) },
      openBeside: next => tab === active && openBeside(id, next),
      focusTree,
      focusIntent: tab === active && focusIntent?.paneId === id ? { token: focusIntent.token } : undefined,
      onConsumeFocusIntent: consumeFocusIntent,
      onUnsentChange: value => {
        setUnsent(previous => {
          const next = value
            ? (previous[localId] === key ? previous : { ...previous, [localId]: key })
            : (previous[localId] !== key ? previous : (() => { const copy = { ...previous }; delete copy[localId]; return copy })())
          return next
        })
      },
      onTitleChange: title => setTitles(previous => {
        const existing = previous[localId]
        if (title == null) {
          if (existing?.key !== key) return previous
          const next = { ...previous }
          delete next[localId]
          return next
        }
        if (existing?.key === key && existing.title === title) return previous
        return { ...previous, [localId]: { key, title } }
      }),
    }
    switch (target.kind) {
      case 'thread': {
        const location = locations[threadIds.indexOf(target.threadId)]
        const binding = isNotFoundError(location?.error) ? undefined : location?.data
        const space = spaces.find(item => item.id === binding?.spaceId)
        const fallback = t(location?.isPending ? 'chatSpace.loading' : 'chatSpace.unavailable')
        return {
          title: space && titles[localId]?.key === key ? titles[localId].title : fallback,
          content: binding && space && renderers.thread
            ? <QueryClientProvider key={key} client={spaceClient?.(space.id) ?? parent}>
                <BoundThread Renderer={renderers.thread} {...props} space={space} sessionId={binding.sessionId} target={target} />
              </QueryClientProvider>
            : <div className="ws-empty-pane">{fallback}</div>,
        }
      }
      case 'vscode': return {
        title: titles[localId]?.key === key ? titles[localId].title : 'VS Code',
        connectionEnvironmentId: target.environmentId,
        content: renderers.vscode && <renderers.vscode key={key} {...props} target={target} />,
      }
      case 'empty': return { title: t('pane.empty'), content: <div className="ws-empty-pane">
        <PanelsTopLeft aria-hidden="true" /><strong>{t('pane.openItem')}</strong>
      </div> }
    }
  }

  const layoutProps = {
      state, setState, createSplitBinding: newEmpty,
      fullscreen, onFullscreenChange: setFullscreen, onSizeChange,
      suppressContentFocusPaneId: focusIntent?.paneId,
      onClosePane: (id: string) => transition(id, previous => closeBinding(previous, id)),
      picker: pick && {
        returnFocusTo: pick.anchor,
        onCancel: () => setPick(undefined),
        onSelect: (id: string) => {
          setPick(undefined)
          transition(id, previous => bindPane(previous, id, pick.target, newEmpty), pick.target)
        },
      },
  }
  return {
    open, exitFullscreen, layoutProps, boundSpaces, ready: loaded && !busy,
    focusedBinding: active?.state.bindings[state.focusedPaneId],
    hasUnsentContent: tabs.some(tab => paneIds(tab.state.layout).some(id => dirty(tab, id))),
    removeView: (viewId: string) => {
      for (const tab of tabs) {
        const id = paneIds(tab.state.layout).find(id => {
          const target = tab.state.bindings[id]
          return target?.kind === 'vscode' && target.viewId === viewId
        })
        if (id) workbench.update(tab, previous => closeBinding(previous, id))
      }
    },
    render: (leading: React.ReactNode, emptyContent?: React.ReactNode) => <div className="ws-workbench">
      {!fullscreen && <div className="ws-tab-bar">{leading}<TabBar store={workbench}
        close={items => guard(items, () => items[0]?.blocked ? workbench.release(items[0]) : workbench.remove(items))}
        move={destination => active && guard([active], () => workbench.move(active, state.focusedPaneId, destination), state.focusedPaneId)} />
      </div>}
      {emptyContent}
      {mounted.map(tab =>
        <div className="ws-tab-body" key={tab.id} hidden={tab !== active}>
          <PaneLayout {...layoutProps} state={tab.state} fullscreen={tab === active && fullscreen}
            picker={tab === active ? layoutProps.picker : undefined} onSizeChange={tab === active ? onSizeChange : undefined}
            setState={tab === active ? setState : () => undefined}
            describePane={(id, target) => describePane(tab, id, target)} />
        </div>)}
    </div>,
    confirmation: <ConfirmActionModal pending={false} onClose={() => setConfirm(undefined)} modal={confirm ? {
      title: t('pane.discardUnsent'), description: t('pane.discardUnsentPrompt'), tone: 'danger',
      onConfirm: () => { setConfirm(undefined); confirm.run() },
    } : null} />,
  }
}
