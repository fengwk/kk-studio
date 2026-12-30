import '@/test-support/deployment-fixture'
import { useChatSpacePanes } from '@/features/chat-space/useChatSpacePanes'
import { ApplicationEventProvider } from '@/platform/app-events'
import { createRoot } from 'react-dom/client'
import { useState } from 'react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { initialPaneState } from '@/features/chat-space/panes/model'
import { PaneLayout } from '@/features/chat-space/panes'
import { Button } from '@/shared/ui/controls/Button'
import { setLocale } from '@/shared/i18n'
import '@/styles.css'

setLocale('en-US')
type Target = { title: string }
const client = new QueryClient()

export function Harness() {
  const [spaceId, setSpaceId] = useState('first')
  const [state, setState] = useState(initialPaneState<Target>)
  const [fullscreen, setFullscreen] = useState(false)
  const [pending, setPending] = useState<Target>()
  const [drafts, setDrafts] = useState<Record<string, string>>({})
  const bind = (paneId: string, target: Target) => setState(current => ({
    ...current, bindings: { ...current.bindings, [paneId]: target }, focusedPaneId: paneId,
  }))
  const open = (title: string) => {
    const target = { title }, id = state.focusedPaneId
    if (!state.bindings[id] && !drafts[id]) bind(id, target)
    else setPending(target)
  }
  return <div className="harness" data-space={spaceId}>
    <nav aria-label="Space actions">
      <Button variant="secondary" onClick={() => open('Alpha')}>Open Alpha</Button>
      <Button variant="secondary" onClick={() => open('Beta')}>Open Beta</Button>
      <Button variant="secondary" onClick={() => setSpaceId(spaceId === 'first' ? 'second' : 'first')}>Switch space</Button>
    </nav>
    <main>
      <PaneLayout state={state} setState={setState} fullscreen={fullscreen} onFullscreenChange={setFullscreen}
        describePane={(id, target) => ({ title: target?.title ?? 'New view', content: <div className="demo-view">
          <iframe title={`Fixture ${id}`} srcDoc="<!doctype html><title>Persistent fixture</title>" />
          {!target && <textarea aria-label="Draft" placeholder="Start writing" value={drafts[id] ?? ''} onChange={event => {
            const value = event.currentTarget.value
            setDrafts(previous => ({ ...previous, [id]: value }))
          }} />}
        </div> })}
        picker={pending ? { onSelect: id => { bind(id, pending); setPending(undefined) }, onCancel: () => setPending(undefined) } : undefined} />
    </main>
  </div>
}

export function WorkbenchHarness() {
  const [notice, report] = useState('')
  const panes = useChatSpacePanes({
    userId: '101', spaces: [{ id: '1', title: 'Fixture', version: '1' }],
    renderers: {}, closeView: async () => true, report,
  })
  return <>{notice && <div role="alert">{notice}</div>}{panes.render(null)}{panes.confirmation}</>
}

createRoot(document.getElementById('root')!).render(location.search === '?tabs'
  ? <ApplicationEventProvider enabled={false}><QueryClientProvider client={client}><WorkbenchHarness /></QueryClientProvider></ApplicationEventProvider>
  : <Harness />)
