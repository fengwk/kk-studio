import { useRef, useState } from 'react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { createRoot } from 'react-dom/client'
import { MemoryRouter } from 'react-router'
import '@/styles.css'
// 真实 transcript 滚动与卡片布局由产品样式提供；harness 不复制布局。
import '@/features/thread/runtime/thread-panel/thread-conversation.css'
import { MessageList } from '@/features/thread/runtime/thread-panel/messages/MessageList'
import { CompactionBranchView } from '@/features/thread/runtime/panes/CompactionBranchView'
import { ThreadNavigationContext, type ThreadNavigationOptions } from '@/features/thread/runtime/panes/thread-navigation-context'
import { buildThreadTimeline } from '@/features/thread/runtime/thread-timeline/thread-timeline'
import { useChatTranscriptAutoScroll } from '@/features/thread/runtime/panes/useChatTranscriptAutoScroll'
import { setLocale } from '@/shared/i18n'
import { ApplicationEventProvider } from '@/platform/app-events'
import type { EntryType } from '@/shared/api/contracts/ai-runtime'
import type {
  HarnessBranchSettingsDTO,
  HarnessSessionEntryDTO,
} from '@/shared/api/generated/contracts'

setLocale('zh-CN')

/** 分支视图只从这些规范 UUID 加载：切点是分支 FORK 的父 Entry。 */
const RUNNING_CHILD_ID = '00000000-0000-4000-8000-000000000010'
const RUNNING_CUT_ID = '00000000-0000-4000-8000-000000000011'
const RETAINED_USER_ID = '00000000-0000-4000-8000-000000000002'
const BRANCH_SETTINGS: HarnessBranchSettingsDTO = {
  agentName: 'coder',
  execution: { driver: 'builtin', settings: { modelName: 'gpt', variant: 'high' } },
}

function entry(
  entryId: string,
  entryType: EntryType,
  payload: Record<string, unknown>,
  usageCost: HarnessSessionEntryDTO['usageCost'] = null,
): HarnessSessionEntryDTO {
  return {
    entryId,
    sessionId: 'session-1',
    parentEntryId: null,
    entryType,
    payload,
    createdAt: 1767225600000,
    usageCost,
  }
}

function userEntry(entryId: string, text: string): HarnessSessionEntryDTO {
  return entry(entryId, 'MESSAGE', {
    message: { role: 'USER', contents: [{ type: 'text', text }] },
  })
}

function compactionStart(
  startEntryId: string,
  childThreadId: string,
  cutEntryId: string,
): HarnessSessionEntryDTO {
  return entry(startEntryId, 'TURN_START', {
    reason: 'COMPACTION',
    settings: BRANCH_SETTINGS,
    ownerThreadId: 'thread-1',
    contextWindow: 200000,
    maxOutputTokens: 8192,
    compaction: {
      trigger: 'THRESHOLD',
      execution: { driver: 'builtin', settings: { modelName: 'gpt', variant: 'high' } },
      outputBudget: 4096,
      cutEntryId,
      childThreadId,
      joinInvocationId: '00000000-0000-4000-8000-0000000000ff',
    },
  })
}

function turnEnd(startEntryId: string, outcome: string, continueModel = false): HarnessSessionEntryDTO {
  return entry(`${startEntryId}-end`, 'TURN_END', {
    turnStartEntryId: startEntryId,
    outcome,
    continueModel,
    reason: outcome === 'STOPPED' ? 'USER_STOP' : outcome === 'FAILED' ? 'TURN_FAILED' : null,
  })
}

/**
 * 四种持久状态各一张卡：进行中（未关闭）、已压缩、失败（截断）与已停止。
 * 最新一次成功压缩的切点指向保留消息之前的 Entry，因此首条保留消息前出现分隔线。
 */
const HARNESS_ENTRIES: HarnessSessionEntryDTO[] = [
  userEntry('00000000-0000-4000-8000-000000000001', '压缩前的用户提问'),
  // 切点本身是上一条已关闭回合的结束事实；成功压缩从这里继续保留后续 Entry。
  entry('00000000-0000-4000-8000-00000000000a', 'TURN_END', {
    turnStartEntryId: '00000000-0000-4000-8000-000000000009',
    outcome: 'COMPLETED',
    continueModel: true,
  }),
  userEntry(RETAINED_USER_ID, '保留的最近消息'),
  compactionStart(
    '00000000-0000-4000-8000-000000000020',
    '00000000-0000-4000-8000-000000000021',
    '00000000-0000-4000-8000-00000000000a',
  ),
  entry('00000000-0000-4000-8000-000000000022', 'COMPACTION', {
    summaryText: '## 会话摘要\n\n- 已完成的压缩摘要内容。',
  }),
  turnEnd('00000000-0000-4000-8000-000000000020', 'COMPLETED'),
  compactionStart(
    '00000000-0000-4000-8000-000000000030',
    '00000000-0000-4000-8000-000000000032',
    '00000000-0000-4000-8000-00000000000a',
  ),
  entry('00000000-0000-4000-8000-000000000031', 'ASSISTANT_ERROR', {
    error: { code: 'COMPACTION_OUTPUT_TRUNCATED', message: 'summary was truncated' },
  }),
  turnEnd('00000000-0000-4000-8000-000000000030', 'FAILED'),
  compactionStart(
    '00000000-0000-4000-8000-000000000040',
    '00000000-0000-4000-8000-000000000041',
    '00000000-0000-4000-8000-00000000000a',
  ),
  entry('00000000-0000-4000-8000-000000000042', 'ASSISTANT_ERROR', {
    error: { code: 'CANCELLED', message: 'compaction branch was stopped' },
  }),
  turnEnd('00000000-0000-4000-8000-000000000040', 'STOPPED'),
  // 最后一条压缩回合保持打开：卡片显示进行中。
  compactionStart(
    '00000000-0000-4000-8000-000000000050',
    RUNNING_CHILD_ID,
    RUNNING_CUT_ID,
  ),
]

function TranscriptRoute() {
  const bodyRef = useRef<HTMLDivElement>(null)
  const messages = buildThreadTimeline(HARNESS_ENTRIES, [], []).messages
  useChatTranscriptAutoScroll(bodyRef, undefined, 'compaction-lifecycle-harness')
  return (
    <div style={{ display: 'flex', flexDirection: 'column', height: '100vh' }}>
      <div ref={bodyRef} className="thread-dialogue">
        <div className="thread-blocks">
          <MessageList messages={messages} />
        </div>
      </div>
    </div>
  )
}

function HarnessPane() {
  const [inspection, setInspection] = useState<{
    threadId: string
    options?: ThreadNavigationOptions
  } | null>(null)
  const openThread = (threadId: string, options?: ThreadNavigationOptions) => {
    setInspection({ threadId, options })
  }

  return (
    <ThreadNavigationContext.Provider value={openThread}>
      <div style={{ height: '100vh' }}>
        {inspection == null ? (
          <TranscriptRoute />
        ) : (
          <CompactionBranchView
            threadId={inspection.threadId}
            afterEntryId={inspection.options?.afterEntryId ?? ''}
            onBack={() => setInspection(null)}
          />
        )}
      </div>
    </ThreadNavigationContext.Provider>
  )
}

const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })

export function CompactionLifecycleHarnessApp() {
  return (
    <QueryClientProvider client={queryClient}>
      <ApplicationEventProvider>
        <MemoryRouter>
          <HarnessPane />
        </MemoryRouter>
      </ApplicationEventProvider>
    </QueryClientProvider>
  )
}

const rootEl = document.getElementById('root')
if (rootEl) {
  createRoot(rootEl).render(<CompactionLifecycleHarnessApp />)
}
