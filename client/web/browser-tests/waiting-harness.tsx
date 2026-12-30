import { useRef, useState } from 'react'
import { createRoot } from 'react-dom/client'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { MemoryRouter } from 'react-router'
import { AccountContext } from '@/features/account/account-context'
import { ThreadPane } from '@/features/thread/runtime/panes/ThreadPane'
import type { ThreadProjection } from '@/features/thread/runtime/useThreadProjection'
import type { HarnessJobDTO, ThreadRuntimeStatus } from '@/shared/api/generated/contracts'
import { setLocale } from '@/shared/i18n'
import '@/styles.css'

const params = new URLSearchParams(location.search)
setLocale(params.get('locale') === 'en-US' ? 'en-US' : 'zh-CN')
const owner = params.get('owner') !== 'false'
const job: HarnessJobDTO = { waitingJobs: null, source: 'KK', jobId: '101', kind: 'SHELL', status: 'RUNNING', title: 'Build and test', toolCallId: 'call', agent: null, model: null, activity: 'npm test', turns: null, toolCalls: null, childThreadId: null, startedAt: Date.now(), deadlineAt: null, stoppable: true }
export function App() {
  const [status, setStatus] = useState<ThreadRuntimeStatus>('RUNNING')
  const live = params.get('count') === '2' ? [job, { ...job, jobId: '102', title: 'Second task' }] : [job]
  const [jobs, setJobs] = useState(live)
  const [input, setInput] = useState('')
  const [sent, setSent] = useState('')
  const bodyRef = useRef<HTMLDivElement>(null)
  const projection = {
    threadId: 'thread', sessionId: '', unavailable: false, thread: { status, executionControl: 'RUNNABLE' },
    timeline: { messages: [], queuedMessages: [], compactionInProgress: false }, jobs,
    entries: [], toolInvocations: [], unconfirmedExecutions: [], activeAssistantOutput: null,
    snapshotQuery: { data: { activeControlId: status === 'IDLE' ? null : 'turn', currentActorId: 'me' } },
    queuedCustomMessages: [], messagesLoading: false, bodyRef,
  } as unknown as ThreadProjection
  return <><nav aria-label="Fixture controls">{(['RUNNING', 'WAITING', 'IDLE'] as const).map(value => <button key={value} onClick={() => { setStatus(value); setJobs(value === 'IDLE' ? [] : live) }}>{value}</button>)}<button onClick={() => setJobs([])}>No jobs</button></nav>
    <div style={{ height: 'calc(100dvh - 50px)', maxWidth: 960, margin: 'auto', display: 'flex' }}>
    <ThreadPane projection={projection} environment={null} views={{ initialConversationScrollTop: null }}
      heading={<h1>Background execution</h1>}
      activity={{ onStop: () => { setJobs([]); setStatus('IDLE') } }}
      controls={owner ? <form onSubmit={event => { event.preventDefault(); setSent(input); setInput(''); setStatus('RUNNING') }}><label>Message<textarea aria-label="Message" value={input} onChange={event => setInput(event.target.value)} /></label><button>Send</button><output>{sent}</output></form> : undefined} />
    </div></>
}
const client = new QueryClient()
createRoot(document.getElementById('root')!).render(<QueryClientProvider client={client}><MemoryRouter><AccountContext.Provider value={{ user: { id: owner ? 'me' : 'other' } as never, refresh: async () => {}, signOut: async () => {} }}><App /></AccountContext.Provider></MemoryRouter></QueryClientProvider>)
