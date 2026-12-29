/* eslint-disable react-refresh/only-export-components */
import { createRoot } from 'react-dom/client'
import { useMemo, useRef, useState } from 'react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { ApplicationEventProvider, useApplicationEvents } from '@/platform/app-events'
import { AccountContext } from '@/features/account/account-context'
import { setLocale } from '@/shared/i18n'
import { PaneLayout } from '@/features/chat-space/panes/PaneLayout'
import { splitPane, closePane, swapPanes, paneIds, type PaneState } from '@/features/chat-space/panes/model'
import { usePaneState } from '@/features/chat-space/panes/usePaneState'
import { bindPane, sameTarget } from '@/features/chat-space/pane-bindings'
import { isPaneTarget, type PaneOpenTarget, type PaneTarget } from '@/features/chat-space/pane-target'
import { IdeBrowserSessionProvider } from '@/features/environment/ide/IdeBrowserSessionProvider'
import { useIdeWorkspace } from '@/features/environment/ide/ide-workspace-context'
import { IdeWorkspaceProvider } from '@/features/environment/ide/IdeWorkspaceProvider'
import { VsCodePaneRenderer } from '@/features/environment/ide/VsCodePaneRenderer'
import { IdePaneCloseContext } from '@/features/environment/ide/ide-pane-close'
import { EnvironmentList } from '@/features/environment/ide/EnvironmentList'
import '@/styles.css'

const CHAT_SPACE_ID = '10000000-0000-4000-8000-000000000001'
setLocale('zh-CN')
const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })

function PaneHarness() {
  const { environments } = useIdeWorkspace()
  const [state, setState] = usePaneState('ide-pane-harness', 'ide-pane-space', isPaneTarget)
  const [fullscreen, setFullscreen] = useState(false)
  const [closing, setClosing] = useState(false)
  const [titles, setTitles] = useState<Readonly<Record<string, { key: string; title: string }>>>({})
  const [pick, setPick] = useState<{ target: PaneOpenTarget; anchor?: HTMLElement | null }>()
  const locking = useRef(false)
  const events = useApplicationEvents()
  const guards = useRef(new Map<string, () => Promise<boolean>>())
  const closeContext = useMemo(() => ({
    register: (id: string, close: () => Promise<boolean>) => {
      guards.current.set(id, close)
      return () => { if (guards.current.get(id) === close) guards.current.delete(id) }
    },
    remove: (viewId: string) => setState(current => {
      const pane = paneIds(current.layout).find(id => {
        const target = current.bindings[id]
        return target?.kind === 'vscode' && target.viewId === viewId
      })
      if (!pane) return current
      const bindings = { ...current.bindings }
      delete bindings[pane]
      return { ...current, bindings }
    }),
  }), [setState])

  function transition(id: string, update: (previous: PaneState<PaneTarget>) => PaneState<PaneTarget>, next?: PaneOpenTarget) {
    if (locking.current) return
    const current = state.bindings[id]
    if (next && sameTarget(current, next)) {
      setState(previous => ({ ...previous, focusedPaneId: id }))
      return
    }
    if (current?.kind !== 'vscode') {
      setState(update)
      return
    }
    locking.current = true
    void (guards.current.get(current.viewId)?.() ?? Promise.resolve(false)).then(ok => {
      if (ok) {
        setState(previous => sameTarget(previous.bindings[id], current) ? update(previous) : previous)
      }
    }).finally(() => {
      locking.current = false
    })
  }

  const open = (target: PaneOpenTarget, anchor?: HTMLElement | null) => {
    if (locking.current) return
    if (state.bindings[state.focusedPaneId] == null) {
      setState(previous => bindPane(previous, previous.focusedPaneId, target))
    } else {
      setPick({ target, anchor })
    }
  }

  async function closeIde() {
    const target = state.bindings[state.focusedPaneId]
    if (target?.kind !== 'vscode') return
    setClosing(true)
    try {
      if (await guards.current.get(target.viewId)?.()) closeContext.remove(target.viewId)
    } finally {
      setClosing(false)
    }
  }

  const ids = paneIds(state.layout)
  return <IdePaneCloseContext.Provider value={closeContext}>
    <main className="ide-harness">
      <aside className="ide-harness-sidebar">
        <EnvironmentList spaceId={CHAT_SPACE_ID} environments={environments} userId="u-harness" open={open} />
      </aside>
      <div className="ide-harness-stage">
        <PaneLayout
          state={state}
          setState={setState}
          fullscreen={fullscreen}
          onFullscreenChange={setFullscreen}
          onClosePane={id => transition(id, previous => closePane(previous, id))}
          picker={pick && {
            returnFocusTo: pick.anchor,
            onCancel: () => setPick(undefined),
            onSelect: id => {
              setPick(undefined)
              transition(id, previous => bindPane(previous, id, pick.target), pick.target)
            },
          }}
          describePane={(id, target) => {
            const key = target?.kind === 'vscode' ? `vscode:${target.environmentId}:${target.viewId}` : 'empty'
            return {
              title: target?.kind === 'vscode' ? (titles[id]?.key === key ? titles[id].title : 'VS Code') : '新会话',
              connectionEnvironmentId: target?.kind === 'vscode' ? target.environmentId : undefined,
              content: target?.kind === 'vscode' ? <VsCodePaneRenderer
                space={{} as never}
                target={target}
                active={id === state.focusedPaneId}
                replace={next => transition(id, previous => bindPane(previous, id, next), next)}
                open={open}
                openBeside={() => {}}
                onUnsentChange={() => {}}
                onTitleChange={title => setTitles(previous => {
                  const existing = previous[id]
                  if (title == null) {
                    if (existing?.key !== key) return previous
                    const next = { ...previous }
                    delete next[id]
                    return next
                  }
                  if (existing?.key === key && existing.title === title) return previous
                  return { ...previous, [id]: { key, title } }
                })}
              /> : null,
            }
          }}
        />
      </div>
    </main>
    <div className="ide-harness-controls" aria-label="测试操作">
      <button data-testid="split-pane" onClick={() => setState(current => splitPane(current, current.focusedPaneId, 'X'))}>Split</button>
      <button data-testid="close-sibling" onClick={() => setState(current => {
        const sibling = paneIds(current.layout).find(id => current.bindings[id] == null)
        return sibling ? closePane(current, sibling) : current
      })}>Close empty sibling</button>
      <button data-testid="swap-panes" onClick={() => { if (ids.length === 2) setState(current => swapPanes(current, ids[0]!, ids[1]!)) }}>Swap</button>
      <button data-testid="last-pane" onClick={() => setState(current => ({ ...current, focusedPaneId: paneIds(current.layout).at(-1)! }))}>Last</button>
      <button data-testid="toggle-fullscreen" onClick={() => setFullscreen(value => !value)}>Fullscreen</button>
      <button data-testid="close-ide" disabled={closing} onClick={() => void closeIde()}>Close IDE</button>
      <button data-testid="reconnect" onClick={() => { events.disconnect(); events.connect() }}>Reconnect</button>
    </div>
  </IdePaneCloseContext.Provider>
}

createRoot(document.getElementById('root')!).render(
  <QueryClientProvider client={queryClient}>
    <AccountContext.Provider value={{ user: { id: 'u-harness', username: 'harness', role: 'USER' }, refresh: async () => {}, signOut: async () => {} }}>
      <ApplicationEventProvider>
        <IdeBrowserSessionProvider userId="u-harness">
          <IdeWorkspaceProvider userId="u-harness" chatSpaceId={CHAT_SPACE_ID}><PaneHarness /></IdeWorkspaceProvider>
        </IdeBrowserSessionProvider>
      </ApplicationEventProvider>
    </AccountContext.Provider>
  </QueryClientProvider>,
)
