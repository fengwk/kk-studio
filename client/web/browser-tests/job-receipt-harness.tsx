import type { JobReceipt } from '@/features/thread/runtime/thread-timeline/job-facts'
import { useState } from 'react'
import { createRoot } from 'react-dom/client'
import { MemoryRouter } from 'react-router'
import '@/styles.css'
import { MessageList } from '@/features/thread/runtime/thread-panel/messages/MessageList'
import { buildThreadTimeline } from '@/features/thread/runtime/thread-timeline/thread-timeline'
import { ThreadNavigationContext } from '@/features/thread/runtime/panes/thread-navigation-context'
import { setLocale } from '@/shared/i18n'
import type { HarnessSessionEntryDTO } from '@/shared/api/generated/contracts'

setLocale(new URLSearchParams(window.location.search).get('locale') === 'en-US' ? 'en-US' : 'zh-CN')

/** 结构化后台任务回执。 */
function receiptFacts(options: {
  agent: string
  state: 'completed' | 'error' | 'cancelled'
  threadId: string
  jobId: string
  task: string
  result?: string
  error?: string
  partial?: string
}): JobReceipt {
  return { source: 'KK', jobId: options.jobId, kind: 'SUBAGENT', status: options.state === 'error' ? 'FAILED' : options.state === 'cancelled' ? 'CANCELLED' : 'COMPLETED', title: options.task, toolCallId: null, agent: options.agent, childThreadId: options.threadId, report: options.result ?? options.partial ?? null, error: options.error ?? null }
}

function notificationEntry(
  entryId: string,
  kind: string,
  fields: Record<string, unknown>,
  sourceThreadId = 'child-thread-1',
): HarnessSessionEntryDTO {
  return {
    entryId,
    sessionId: 'session-1',
    parentEntryId: null,
    entryType: 'NOTIFICATION',
    payload: {
      notificationId: `notification-${entryId}`,
      kind,
      sourceThreadId,
      ...fields,
    },
    createdAt: 1785232800,
    usageCost: null,
  }
}

/** 结构化回执独立保留子线程身份。 */
function receiptEntry(
  threadId: string,
  entryId: string,
  jobId: string,
  options: {
    agent: string
    state: 'completed' | 'error' | 'cancelled'
    task: string
    result?: string
    error?: string
    partial?: string
  },
): HarnessSessionEntryDTO {
  return notificationEntry(entryId, 'JOB_RESULT', { job: receiptFacts({ ...options, threadId, jobId }) }, threadId)
}

const LONG_TASK = `${'Refactor the receipt rendering path and verify every delegated run. '.repeat(4)}FINAL_TASK_TAIL_MARKER`

const ENTRIES: HarnessSessionEntryDTO[] = [
  receiptEntry('child-thread-1', 'entry-completed', '101', {
    agent: 'coder',
    state: 'completed',
    task: LONG_TASK,
    result: '## Report\n\n- delivered the change\n- updated the tests',
  }),
  receiptEntry('child-thread-2', 'entry-error', '102', {
    agent: 'explorer',
    state: 'error',
    task: 'Explore the runtime and report back.',
    error: 'provider **failed** while streaming',
    partial: 'partial findings: three call sites',
  }),
  receiptEntry('child-thread-3', 'entry-cancelled', '103', {
    agent: 'coder',
    state: 'cancelled',
    task: 'Cancelled run task preview text.',
    error: 'Cancelled by user',
  }),
  receiptEntry('child-thread-4', 'entry-long-agent', '104', {
    agent: 'explorer-with-an-extremely-long-subagent-identity-name-that-must-wrap-inside-the-card',
    state: 'completed',
    task: LONG_TASK,
    result: 'done',
  }),
  // 同一 subagent 的第二次报告：来源与 entry-completed 相同，仍是独立的一条回执。
  receiptEntry('child-thread-1', 'entry-same-source', '105', {
    agent: 'coder',
    state: 'completed',
    task: 'second run of the same subagent',
    result: 'second report',
  }),
  // 长失败原因：固定错误块收起 3 行 + 提示，展开完整显示。
  receiptEntry('child-thread-5', 'entry-long-error', '106', {
    agent: 'explorer',
    state: 'error',
    task: 'Diagnose the long failure report and summarize the root cause.',
    result: 'diagnostic result text',
    error: [
      'failure line one',
      'failure line two',
      'failure line three',
      'failure line four',
      'failure line five',
      'failure line six',
    ].join('\n'),
    partial: 'partial diagnostics',
  }),
  notificationEntry('entry-budget', 'JOB_WAIT_REMINDER', { waitReminder: { elapsedMinutes: 15, jobs: [{ id: 'tests', kind: 'SHELL', elapsedMinutes: 25, title: 'Tests' }] } }),
  notificationEntry('entry-unknown', 'SOMETHING_ELSE', {}),
]

const MESSAGES = buildThreadTimeline(ENTRIES, [], []).messages

/**
 * 真实 MessageList 与现行 styles：只渲染 NOTIFICATION 时间线，
 * 数据来自 buildThreadTimeline 投影，不依赖后端、模型或任何主机服务。
 */
export function JobReceiptHarnessApp() {
  const [selected, setSelected] = useState('')
  const messageList = (
    <div className="thread-dialogue">
      <div className="thread-blocks">
        <MessageList messages={MESSAGES} />
      </div>
    </div>
  )
  const withoutPane = new URLSearchParams(location.search).has('without-pane')

  return (
    <MemoryRouter>
      <output hidden aria-label="selected thread">{selected}</output>
      {withoutPane ? messageList : (
        <ThreadNavigationContext.Provider value={setSelected}>
          {messageList}
        </ThreadNavigationContext.Provider>
      )}
    </MemoryRouter>
  )
}

const rootEl = document.getElementById('root')
if (rootEl) {
  createRoot(rootEl).render(<JobReceiptHarnessApp />)
}
