import { useRef, useState } from 'react'
import { createRoot } from 'react-dom/client'
import { MemoryRouter } from 'react-router'
import '@/styles.css'
import { setLocale } from '@/shared/i18n'
import { ActiveThreadTree } from '@/features/thread/runtime/panes/ActiveThreadTree'
import { projectThreadTree, type ActiveThreadTreeNode } from '@/features/thread/runtime/thread-panel/active-thread-tree'
import { ThreadPanel } from '@/features/thread/runtime/thread-panel/ThreadPanel'
import { ThreadNavigationContext } from '@/features/thread/runtime/panes/thread-navigation-context'
import { Button } from '@/shared/ui/controls/Button'

setLocale('zh-CN')

const node = (
  threadId: string,
  parentThreadId: string | null,
  agentName: string,
  status: 'RUNNING' | 'WAITING' | 'IDLE' = 'IDLE',
): ActiveThreadTreeNode => ({
  threadId,
  headEntryId: '00000000-0000-4000-8000-000000000001',
  version: '0',
  currentActorId: null,
  kind: parentThreadId == null ? 'USER' : 'SUBAGENT',
  parentThreadId,
  agentName,
  name: 'main',
  agentId: `agent-${threadId}`,
  driver: 'builtin',
  executionControl: 'RUNNABLE',
  outcome: null,
  updatedAt: 1774958400,
  status,
  execution: {
    driver: 'builtin',
    settings: { modelId: '11111111-1111-4111-8111-111111111111', variant: 'default' },
    modelName: 'Known-model',
  },
  modelName: 'Known-model',
  variant: 'default',
  turnCount: 7,
  toolCallCount: 12,
})

export function Harness() {
  const [selected, setSelected] = useState('root')
  const [active, setActive] = useState(true)
  const bodyRef = useRef<HTMLDivElement>(null)
  const projection = projectThreadTree([
    node('root', null, 'Root'),
    {
      ...node('planner', 'root', 'Planner'),
      driver: 'local',
      execution: {
        driver: 'local',
        settings: { model: 'openai/gpt-6.2-sol', effort: 'max' },
        modelName: 'openai/gpt-6.2-sol',
      },
      modelName: 'openai/gpt-6.2-sol',
      variant: 'max',
    },
    {
      ...node('worker', 'planner', 'Explorer', active ? 'WAITING' : 'IDLE'),
      driver: 'local',
      execution: null,
      modelName: null,
      variant: null,
    },
    node(
      'deep',
      'worker',
      'A deliberately long agent identity that must truncate on narrow screens',
      active ? 'RUNNING' : 'IDLE',
    ),
    node('finished', 'root', 'Finished task'),
  ])
  const tree = {
    ...projection,
    activeCount: active ? 2 : 0,
    rootThreadId: 'root',
    isLoading: false,
    isError: false,
    refreshFailed: false,
    refetch: () => undefined,
  }
  const transcript = {
    messages: [],
    queuedMessages: [],
    loading: false,
    error: null,
    bodyRef,
    initialScrollTop: null,
  }

  return <MemoryRouter><ThreadNavigationContext.Provider value={setSelected}>
    <main style={{ width: '100%', maxWidth: 760, height: 'min(800px, 100vh)', margin: '0 auto', padding: 8, boxSizing: 'border-box' }}>
      <Button variant="secondary" onClick={() => setActive(false)}>finish</Button>
      <output aria-label="selected">{selected}</output>
      <ThreadPanel transcript={transcript} activity={{
        working: false,
        widgets: <ActiveThreadTree tree={tree} currentThreadId={selected} />,
      }} />
    </main>
  </ThreadNavigationContext.Provider></MemoryRouter>
}

createRoot(document.getElementById('root')!).render(<Harness />)
