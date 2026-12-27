/* eslint-disable react-refresh/only-export-components */
import { useEffect, useRef, useState } from 'react'
import { createRoot } from 'react-dom/client'
import '@/styles.css'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { SystemContextProvider } from '@/features/thread/runtime/system-context-provider'
import { setLocale } from '@/shared/i18n'
import { ThreadEventView } from '@/features/thread/runtime/thread-panel/ThreadEventView'
import { selectEventAndDismissPreview, useThreadPanelViewState } from '@/features/thread/runtime/thread-panel/useThreadPanelViewState'
import type { ThreadEventRecord } from '@/features/thread/runtime/thread-timeline/thread-events'
import { buildThreadEventTimeline } from '@/features/thread/runtime/thread-timeline/thread-events.fixture'
import type { HarnessSessionEntryDTO } from '@/shared/api/generated/contracts'
import type {
  ThreadProviderRequestPreviewData,
  ThreadRequestSummaryData,
} from '@/features/thread/runtime/thread-timeline/thread-timeline-types'

// 默认中文；视觉矩阵按 ?locale=en-US 覆盖，事件列几何断言与语言无关。
const harnessLocale = new URLSearchParams(window.location.search).get('locale') === 'en-US' ? 'en-US' : 'zh-CN'
setLocale(harnessLocale)

function entryUuid(index: number): string {
  return `00000000-0000-4000-8000-${String(index).padStart(12, '0')}`
}

function createRequestSummary(): ThreadRequestSummaryData {
  const idle = new URLSearchParams(window.location.search).get('idle') === '1'
  return {
    messages: idle
      ? null
      : Array.from({ length: 32 }, (_, index) => ({
          role: index % 2 === 0 ? 'USER' as const : 'ASSISTANT' as const,
          contentCount: (index % 3) + 1,
        })),
  }
}

function createHistoricalPreview(entryId: string): ThreadProviderRequestPreviewData {
  return {
    modelName: 'MiniMax-M2.7',
    sourceHeadEntryId: entryId,
    recordedAt: 1790424000000,
    messages: Array.from({ length: 8 }, (_, index) => ({
      role: index % 2 === 0 ? 'USER' as const : 'ASSISTANT' as const,
      contentCount: (index % 3) + 1,
    })),
  }
}

/** 两个回合之间写入 SYSTEM 的历史，经生产投影生成事件。 */
function betweenTurnEvents(): ThreadEventRecord[] {
  const entry = (entryId: string, entryType: HarnessSessionEntryDTO['entryType'], payload: unknown): HarnessSessionEntryDTO =>
    ({ entryId, sessionId: 'session', parentEntryId: null, entryType, payload, createdAt: 1790424000000, usageCost: null })
  const system = (id: string) => entry(id, 'SYSTEM', { baseline: true, sections: [{ name: '4-skills', bytes: 312 }] })
  const turn = (base: number) => [
    entry(entryUuid(base), 'TURN_START', { reason: 'USER_MESSAGE' }),
    entry(entryUuid(base + 1), 'MESSAGE', { message: { role: 'USER', contents: [{ type: 'text', text: 'hello' }] } }),
    entry(entryUuid(base + 2), 'MESSAGE', { message: { role: 'ASSISTANT', contents: [{ type: 'text', text: 'done' }] } }),
    entry(entryUuid(base + 3), 'TURN_END', { outcome: 'COMPLETED' }),
  ]
  return buildThreadEventTimeline({
    entries: [
      system(entryUuid(101)), ...turn(111), system(entryUuid(102)), ...turn(121),
    ],
    activeAssistantOutput: null, toolInvocations: [],
  })
}

function createEvents(): ThreadEventRecord[] {
  if (new URLSearchParams(window.location.search).has('betweenTurns')) return betweenTurnEvents()
  return Array.from({ length: 48 }, (_, i) => ({
    id: `ev-${i + 1}`,
    source: 'entry' as const,
    entryId: entryUuid(i + 1),
    turnStartEntryId: null,
    turnNumber: Math.floor(i / 4) + 1,
    kind: (['TOOL_CALL', 'ASSISTANT_MESSAGE', 'TOOL_RESULT', 'TURN_START'] as const)[i % 4]!,
    historicalPreviewEligible: i % 4 === 1,
    // 前几轮没有技能，之后由同一条 SYSTEM 提供。
    turnSkills: i < 4 ? null : { sessionId: 'session', entryId: entryUuid(200), bytes: 312 },
    createdAt: new Date(Date.now() - (48 - i) * 1000).getTime(),
    status: (i === 2 ? 'running' : i === 7 ? 'failed' : 'completed') as ThreadEventRecord['status'],
    title: i % 4 === 0 ? `TOOL_CALL · Step ${i + 1}` : i % 4 === 1 ? `ASSISTANT · Turn ${i + 1}` : i % 4 === 2 ? `TOOL_RESULT · Step ${i + 1}` : `TURN_START · Turn ${i + 1}`,
    summary: `Detailed summary for event step ${i + 1} processing runtime prompt context and status update verification with token usage details.`,
    details: [
      { label: 'Entry ID', value: `id-${i + 1}-bcc4af8f-8515-4471-ba56` },
      { label: 'Status', value: i === 2 ? 'RUNNING' : i === 7 ? 'FAILED' : 'COMPLETED' },
      { label: 'Tokens Input', value: `${(i + 1) * 312} tokens` },
      { label: 'Tokens Output', value: `${(i + 1) * 45} tokens` },
      { label: 'Model', value: 'minimax-m2.7' },
      { label: 'Latency', value: '1.24s' },
      { label: 'Prompt Cache Read', value: '8,420 tokens' },
      { label: 'Prompt Cache Write', value: '1,120 tokens' },
      { label: 'Finish Reason', value: 'stop' },
      { label: 'Execution Lane', value: 'lane-compute-isolated' },
      { label: 'Thread Workspace', value: '/opt/projects/kk-studio/worktree' },
      { label: 'Environment ID', value: 'env-default-production' },
    ],
    rawJson: JSON.stringify({
      step: i + 1,
      type: i % 4 === 0 ? 'TOOL_CALL' : 'MESSAGE',
      trace: {
        id: `tr-${i + 1}-9988776655`,
        durationMs: 1240,
        content: `Detailed execution payload content for step ${i + 1} explaining the inner operations of the runtime agent pane. This extensive trace output contains multiple sentences describing the tool parameters, execution environment details, response timings, error recovery flags, and serialized response payloads to verify that the detail column has sufficient height and scrolls smoothly without horizontal overflows.`,
        nestedData: {
          invocations: Array.from({ length: 12 }, (_, j) => ({
            id: `sub-step-${j + 1}`,
            status: 'success',
            meta: `Sub operation execution details for nested unit ${j + 1}`,
          })),
        },
      },
    }, null, 2),
  }))
}

function SinglePaneHarness({
  paneId = 'pane-1',
  style = {},
}: {
  paneId?: string
  style?: React.CSSProperties
}) {
  const [events, setEvents] = useState<ThreadEventRecord[]>(createEvents)
  const [requestSummary] = useState<ThreadRequestSummaryData>(createRequestSummary)
  const transcriptRef = useRef<HTMLDivElement>(null)
  const view = useThreadPanelViewState(paneId, transcriptRef, events)
  const exerciseViewState = new URLSearchParams(window.location.search).get('viewState') === '1'
  const { switchMode } = view
  useEffect(() => {
    if (exerciseViewState) {
      switchMode('debug')
    }
  }, [exerciseViewState, switchMode])
  const [composerText, setComposerText] = useState('')
  const [historicalPreview, setHistoricalPreview] = useState<ThreadProviderRequestPreviewData | null>(null)

  return (
    <section
      data-testid={paneId}
      className="chat-pane focused"
      style={{
        height: '100%',
        display: 'flex',
        flexDirection: 'column',
        overflow: 'hidden',
        borderRight: '1px solid var(--border)',
        ...style,
      }}
    >
      <section
        className="chat-shell thread-panel"
        style={{ flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column', overflow: 'hidden' }}
      >
        <main
          className="chat-main thread-panel-main"
          style={{ flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column', overflow: 'hidden' }}
        >
          <header
            className="agent-pane-thread-heading"
            style={{ flexShrink: 0, padding: '10px 16px', borderBottom: '1px solid var(--border)' }}
          >
            <h2 className="agent-pane-thread-title" style={{ margin: 0, fontSize: 'var(--font-size-sm)' }}>
              Thread ({paneId})
            </h2>
            {exerciseViewState ? (
              <>
                <button onClick={() => switchMode('conversation')}>Conversation</button>
                <button onClick={() => switchMode('debug')}>Debug</button>
                <button onClick={() => setEvents((current) => [...current])}>Refresh history</button>
              </>
            ) : null}
          </header>

          {/* 核心生产 React 组件：ThreadEventView */}
          {(!exerciseViewState || view.mode === 'debug') ? (
            <ThreadEventView
              events={events}
              selectedEventId={view.selectedEventId}
              onSelectedEventIdChange={selectEventAndDismissPreview(
                view.selectEvent,
                () => setHistoricalPreview(null),
              )}
              bodyRef={view.eventsBodyRef}
              initialScrollTop={view.initialEventsScrollTop}
              summary={requestSummary}
              historicalPreview={historicalPreview}
              onRequestHistoricalPreview={(entryId) => setHistoricalPreview(createHistoricalPreview(entryId))}
              onDismissHistoricalPreview={() => setHistoricalPreview(null)}
            />
          ) : <div ref={transcriptRef}>Conversation fixture</div>}

          {/* 底部 Composer */}
          <div
            className="thread-composer"
            data-testid={`${paneId}-composer`}
            style={{
              flexShrink: 0,
              padding: '12px 16px',
              borderTop: '1px solid var(--border)',
              background: 'var(--surface)',
            }}
          >
            <div style={{ display: 'flex', gap: '8px', alignItems: 'center' }}>
              <input
                type="text"
                data-testid={`${paneId}-composer-input`}
                placeholder={harnessLocale === 'en-US' ? 'Enter task (/ for commands)' : '输入任务 (/打开命令)'}
                value={composerText}
                onChange={(e) => setComposerText(e.target.value)}
                style={{
                  flex: 1,
                  padding: '8px 12px',
                  borderRadius: '6px',
                  border: '1px solid var(--border)',
                  background: 'var(--bg)',
                  color: 'var(--fg)',
                }}
              />
              <button
                type="button"
                data-testid={`${paneId}-composer-submit`}
                style={{
                  padding: '8px 16px',
                  borderRadius: '6px',
                  background: 'var(--accent)',
                  color: '#000',
                  fontWeight: 600,
                  border: 'none',
                  cursor: 'pointer',
                }}
              >
                {harnessLocale === 'en-US' ? 'Send' : '发送'}
              </button>
            </div>
          </div>
        </main>
      </section>
    </section>
  )
}

function App() {
  const urlParams = new URLSearchParams(window.location.search)
  const isMulti = urlParams.get('multi') === '1'
  const customPaneWidth = urlParams.get('paneWidth')
  const [dynamicWidth, setDynamicWidth] = useState<number | null>(null)

  return (
    <div style={{ width: '100%', height: '100%', display: 'flex', flexDirection: 'column' }}>
      {/* 测试动态调整宽度的控制器 */}
      <div
        data-testid="test-controls"
        style={{
          display: 'none',
          padding: '4px 8px',
          background: '#222',
          borderBottom: '1px solid #444',
          gap: '8px',
        }}
      >
        <button
          type="button"
          data-testid="btn-resize-narrow"
          onClick={() => setDynamicWidth(750)}
        >
          Resize to 750px
        </button>
        <button
          type="button"
          data-testid="btn-resize-wide"
          onClick={() => setDynamicWidth(1250)}
        >
          Resize to 1250px
        </button>
      </div>

      <div
        className="app-root"
        style={{
          flex: 1,
          width: '100%',
          minHeight: 0,
          display: 'flex',
          alignItems: 'stretch',
          justifyContent: 'flex-start',
        }}
      >
        {isMulti ? (
          <>
            <SinglePaneHarness paneId="pane-1" style={{ flex: 1, minWidth: 0 }} />
            <SinglePaneHarness paneId="pane-2" style={{ flex: 1, minWidth: 0 }} />
          </>
        ) : (
          <SinglePaneHarness
            paneId="pane-main"
            style={{
              width: dynamicWidth ? `${dynamicWidth}px` : customPaneWidth || '100%',
              flex: (!dynamicWidth && !customPaneWidth) ? 1 : 'none',
              minWidth: 0,
            }}
          />
        )}
      </div>
    </div>
  )
}

const rootEl = document.getElementById('root')
if (rootEl) {
  createRoot(rootEl).render(
    <QueryClientProvider client={new QueryClient()}><SystemContextProvider><App /></SystemContextProvider></QueryClientProvider>,
  )
}
