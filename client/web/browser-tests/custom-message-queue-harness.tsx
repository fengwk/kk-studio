import { useState } from 'react'
import { createRoot } from 'react-dom/client'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { MemoryRouter } from 'react-router'
import '@/styles.css'
import { ThreadView } from '@/features/thread/runtime/panes/ChildThreadView'
import { buildThreadTimeline } from '@/features/thread/runtime/thread-timeline/thread-timeline'
import { extractQueuedCustomMessages } from '@/features/thread/runtime/state/queued-custom-messages'
import { ApplicationEventProvider } from '@/platform/app-events'
import { setLocale } from '@/shared/i18n'
import type { ThreadProjection } from '@/features/thread/runtime/useThreadProjection'
import type {
  HarnessSessionEntryDTO,
  HarnessThreadCommandDTO,
} from '@/shared/api/generated/contracts'

setLocale('zh-CN')

export const HARNESS_CHILD_THREAD_ID = '22222222-2222-4333-8444-555555555555'
export const HARNESS_ROOT_THREAD_ID = '11111111-2222-4333-8444-555555555555'

export const INITIAL_TASK_TEXT = '子代理初始任务：分析代码结构'
export const SUPPLEMENTARY_TEXT = '请补充自动化测试覆盖率'

const queryClient = new QueryClient({
  defaultOptions: {
    queries: { retry: false, refetchOnWindowFocus: false },
  },
})

function makeInitialEntries(): HarnessSessionEntryDTO[] {
  return [
    {
      entryId: 'entry-task-1',
      sessionId: 'session-child-1',
      parentEntryId: null,
      entryType: 'CUSTOM_MESSAGE',
      payload: {
        message: {
          role: 'USER',
          contents: [{ type: 'text', text: INITIAL_TASK_TEXT }],
        },
      },
      createdAt: 1774958400,
      usageCost: null,
    },
  ]
}

function makeInitialQueuedCommands(): HarnessThreadCommandDTO[] {
  return [
    {
      threadId: HARNESS_CHILD_THREAD_ID,
      sequence: '2',
      type: 'CUSTOM_MESSAGE',
      state: 'QUEUED',
      idempotencyKey: 'cmd-supp-1',
      payload: {
        message: {
          role: 'USER',
          contents: [{ type: 'text', text: SUPPLEMENTARY_TEXT }],
        },
      },
      cancelledAt: null,
      createdAt: 1774958420,
    },
  ]
}

export function CustomMessageQueueHarness() {
  const [entries, setEntries] = useState<HarnessSessionEntryDTO[]>(makeInitialEntries)
  const [queuedCommands, setQueuedCommands] = useState<HarnessThreadCommandDTO[]>(
    makeInitialQueuedCommands,
  )
  const [currentLocale, setCurrentLocale] = useState<'zh-CN' | 'en-US'>('zh-CN')

  const handleApply = () => {
    setQueuedCommands([])
    setEntries((prev) => [
      ...prev,
      {
        entryId: 'entry-supp-2',
        sessionId: 'session-child-1',
        parentEntryId: 'entry-task-1',
        entryType: 'CUSTOM_MESSAGE',
        payload: {
          message: {
            role: 'USER',
            contents: [{ type: 'text', text: SUPPLEMENTARY_TEXT }],
          },
        },
        createdAt: 1774958460,
        usageCost: null,
      },
    ])
  }

  const handleToggleLocale = () => {
    const next = currentLocale === 'zh-CN' ? 'en-US' : 'zh-CN'
    setLocale(next)
    setCurrentLocale(next)
  }

  const timeline = buildThreadTimeline(
    entries,
    queuedCommands,
    [],
    null,
    new Map(),
    [],
    null,
  )
  const queuedCustomMessages = extractQueuedCustomMessages(queuedCommands)

  const projection: ThreadProjection = {
    jobs: [],
    threadId: HARNESS_CHILD_THREAD_ID,
    sessionId: 'session-child-1',
    thread: {
      threadId: HARNESS_CHILD_THREAD_ID,
      parentThreadId: HARNESS_ROOT_THREAD_ID,
      name: 'worker-subagent',
      sessionId: 'session-child-1',
      headEntryId: entries.at(-1)?.entryId ?? 'head',
      rootThreadId: HARNESS_ROOT_THREAD_ID,
      yoloEnabled: false,
      nextCommandSequence: '3',
      version: '1',
      status: 'RUNNING',
      executionControl: 'RUNNABLE',
      branchSettings: {
        agentId: 'agent-worker',
        agentName: 'worker',
        driver: 'builtin',
        execution: {
          driver: 'builtin',
          settings: { modelId: '11111111-1111-4111-8111-111111111111', variant: 'default' },
          modelName: 'MiniMax',
        },
        modelName: 'MiniMax',
        variant: 'default',
      },
      contextWindow: 128_000,
      createdAt: 1774958400,
      updatedAt: 1774958400,
    },
    bound: true,
    unavailable: false,
    isRoot: false,
    title: 'worker-subagent',
    timeline,
    events: [],
    contextWindow: 128_000,
    branchUsage: null,
    working: true,
    entries,
    messagesLoading: false,
    messagesError: null,
    retrySnapshotSync: () => {},
    bodyRef: { current: null },
    queuedCommands,
    queuedCustomMessages,
    stopReceipts: [],
    unconfirmedExecutions: [],
    activeAssistantOutput: null,
    toolInvocations: [],
    generationFailures: [],
    snapshotQuery: {
      isSuccess: true,
      isLoading: false,
      error: null,
      refetch: async () => {},
    } as never,
  }

  return (
    <div style={{ display: 'flex', flexDirection: 'column', height: '100vh' }}>
      <header
        style={{
          display: 'flex',
          gap: 12,
          padding: '8px 16px',
          background: 'var(--surface-raised, #181d1a)',
          borderBottom: '1px solid var(--border, #2d3830)',
          alignItems: 'center',
          flexShrink: 0,
        }}
      >
        <button
          type="button"
          data-testid="apply-button"
          onClick={handleApply}
          style={{ padding: '4px 10px', cursor: 'pointer' }}
        >
          应用补充要求
        </button>
        <button
          type="button"
          data-testid="toggle-locale-button"
          onClick={handleToggleLocale}
          style={{ padding: '4px 10px', cursor: 'pointer' }}
        >
          切换语言 ({currentLocale})
        </button>
      </header>
      <div style={{ flex: '1 1 auto', minHeight: 0, display: 'flex', flexDirection: 'column' }}>
        <ThreadView
          threadId={HARNESS_CHILD_THREAD_ID}
          projection={projection}
          environment={null}
          onParent={() => {}}
        />
      </div>
    </div>
  )
}

const rootElement = document.getElementById('root')
if (rootElement) {
  createRoot(rootElement).render(
    <QueryClientProvider client={queryClient}>
      <ApplicationEventProvider>
        <MemoryRouter>
          <CustomMessageQueueHarness />
        </MemoryRouter>
      </ApplicationEventProvider>
    </QueryClientProvider>,
  )
}
