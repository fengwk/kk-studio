import { act, fireEvent, render, renderHook, screen, waitFor } from '@testing-library/react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import type { ReactNode } from 'react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useBoundThreadPanelViews } from '@/features/thread/runtime/controllers/useBoundThreadPanelViews'
import type { ThreadEventRecord } from '@/features/thread/runtime/thread-timeline/thread-events'
import type { BoundThreadPanelController } from '@/features/thread/runtime/controllers/useBoundThreadPanelViews'
import { harnessService } from '@/shared/api/harness-service'
import { formatBackendDate } from '@/shared/lib/date-format'
import { createBuiltinExecution } from '@/shared/api/contracts/ai-runtime'
import type { HarnessRequestSummaryDTO } from '@/shared/api/generated/contracts'

vi.mock('@/shared/api/harness-service', () => ({
  harnessService: { getRequestSummary: vi.fn(), previewHistoricalRequest: vi.fn() },
}))

const DEBUG: HarnessRequestSummaryDTO = {
  messages: [{ role: 'USER', contentCount: 1 }],
}

beforeEach(() => {
  vi.clearAllMocks()
})

function boundController(): BoundThreadPanelController {
  return {
    bodyRef: { current: null }, sessionId: 'session',
    events: [{
      id: 'entry:a', entryId: 'a', source: 'entry', turnStartEntryId: null, turnNumber: 1,
      kind: 'TOOL_CALL', title: 'ASSISTANT', status: 'completed', summary: 'tool_call',
      createdAt: 1785232800000, details: [], rawJson: '{}', historicalPreviewEligible: true,
    }],
    thread: {
      threadId: 'thread', name: 'main', sessionId: 'session', headEntryId: 'head',
      parentThreadId: null, rootThreadId: 'thread', yoloEnabled: false,
      nextCommandSequence: '1', version: '1', status: 'RUNNING',
      executionControl: 'RUNNABLE', branchSettings: {
        agentId: 'agent-1',
        agentName: 'agent',
        driver: 'builtin',
        execution: createBuiltinExecution('model-m', 'default', 'm'),
        modelName: 'm',
        variant: 'default',
      }, contextWindow: null, createdAt: 1790504400, updatedAt: 1790504400,
    },
    activeAssistantOutput: {
      generationId: 'generation-1', turnStartEntryId: 'turn', requestHeadEntryId: 'head',
      status: 'READY', attempt: 1, sequence: '0', contents: [],
      error: null, resultEntryId: null, createdAt: 1790504400, updatedAt: 1790504400,
    },
  }
}

it('refreshes authoritative invocation identity, version and head without a working toggle', async () => {
  vi.mocked(harnessService.getRequestSummary).mockResolvedValue(DEBUG)
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const initial = boundController()
  const { result, rerender } = renderHook(
    ({ controller }) => useBoundThreadPanelViews('thread', controller),
    { initialProps: { controller: initial }, wrapper: ({ children }) => (
      <QueryClientProvider client={client}>{children}</QueryClientProvider>
    ) },
  )
  act(() => result.current.switchMode('debug'))
  await waitFor(() => expect(result.current.summary?.messages).toEqual([{ role: 'USER', contentCount: 1 }]))
  const changes: BoundThreadPanelController[] = [
    { ...initial, thread: { ...initial.thread!, version: '2' } },
    { ...initial, thread: { ...initial.thread!, headEntryId: 'head-2' } },
    {
      ...initial,
      activeAssistantOutput: {
        ...initial.activeAssistantOutput!,
        generationId: 'generation-2',
        requestHeadEntryId: 'head-2',
      },
    },
    { ...initial, activeAssistantOutput: null },
    {
      ...initial,
      activeAssistantOutput: {
        ...initial.activeAssistantOutput!,
        generationId: 'generation-3',
        requestHeadEntryId: 'head-3',
      },
    },
  ]
  let expectedCalls = 1
  for (const controller of changes) {
    let finish!: (data: HarnessRequestSummaryDTO) => void
    vi.mocked(harnessService.getRequestSummary).mockImplementationOnce(
      () => new Promise((resolve) => { finish = resolve }),
    )
    rerender({ controller })
    expectedCalls += 1
    expect(result.current.summary).toBeNull()
    await act(async () => finish(DEBUG))
    await waitFor(() => expect(result.current.summary).not.toBeNull())
    expect(harnessService.getRequestSummary).toHaveBeenCalledTimes(expectedCalls)
  }
})

it('does not refetch request summary for catalog or model/environment selection changes', async () => {
  vi.mocked(harnessService.getRequestSummary).mockResolvedValue(DEBUG)
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  client.setQueryDefaults(['models'], { gcTime: Infinity })
  client.setQueryData(['models', 'list'], {})
  const initial = boundController()
  const { result, rerender } = renderHook(
    ({ controller }) => useBoundThreadPanelViews('thread', controller),
    { initialProps: { controller: initial }, wrapper: ({ children }) => (
      <QueryClientProvider client={client}>{children}</QueryClientProvider>
    ) },
  )
  act(() => result.current.switchMode('debug'))
  await waitFor(() => expect(result.current.summary).not.toBeNull())
  expect(harnessService.getRequestSummary).toHaveBeenCalledTimes(1)
  await act(async () => { await client.invalidateQueries({ queryKey: ['models'] }) })
  rerender({ controller: { ...initial,
    thread: {
      ...initial.thread!,
      status: 'IDLE',
      branchSettings: { ...initial.thread!.branchSettings, agentId: 'agent-2', modelName: 'model-2' },
    },
    activeAssistantOutput: { ...initial.activeAssistantOutput!, status: 'RUNNING' },
  } })
  expect(harnessService.getRequestSummary).toHaveBeenCalledTimes(1)
})

it('renders structure summary, on-demand historical preview and clears it when closing Debug', async () => {
  vi.mocked(harnessService.getRequestSummary).mockResolvedValue(DEBUG)
  vi.mocked(harnessService.previewHistoricalRequest).mockResolvedValue({
    modelName: 'm',
    messages: [{ role: 'ASSISTANT', contentCount: 2 }],
    sourceHeadEntryId: 'head',
    recordedAt: 1790504400000,
  })
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const controller = boundController()
  function Harness() {
    const views = useBoundThreadPanelViews('thread', controller)
    return <>
      {views.mode === 'debug' ? <button onClick={() => views.switchMode('conversation')}>关闭 Debug</button> : null}
      <button onClick={() => views.switchMode('debug')}>测试 Debug 命令</button>
      {views.mainView.debug}
    </>
  }
  render(<QueryClientProvider client={client}><Harness /></QueryClientProvider>)
  fireEvent.click(screen.getByRole('button', { name: '测试 Debug 命令' }))
  await waitFor(() => expect(screen.getByText(/"contentCount": 1/)).toBeInTheDocument())
  fireEvent.click(screen.getByRole('option'))
  fireEvent.click(screen.getByTestId('historical-request-preview'))
  await waitFor(() => expect(screen.getByTestId('preview-request-body')).toHaveTextContent('"contentCount": 2'))
  expect(screen.getByText('记录时间')).toBeInTheDocument()
  expect(screen.getByText(formatBackendDate(1790504400000))).toBeInTheDocument()
  expect(screen.queryByText('1790504400000')).toBeNull()
  fireEvent.click(screen.getByRole('button', { name: '返回详情' }))
  expect(screen.queryByTestId('preview-request-body')).toBeNull()
  expect(screen.queryByRole('button', { name: '关闭事件详情' })).not.toBeInTheDocument()
  fireEvent.click(screen.getByTestId('historical-request-preview'))
  await waitFor(() => expect(screen.getByTestId('preview-request-body')).toHaveTextContent('"contentCount": 2'))
  fireEvent.click(screen.getByRole('button', { name: '关闭 Debug' }))
  fireEvent.click(screen.getByRole('button', { name: '测试 Debug 命令' }))
  expect(screen.queryByTestId('preview-request-body')).toBeNull()
})

it('closes the historical preview when the already selected event is clicked again', async () => {
  vi.mocked(harnessService.getRequestSummary).mockResolvedValue(DEBUG)
  vi.mocked(harnessService.previewHistoricalRequest).mockResolvedValue({ recordedAt: 1, modelName: 'm', sourceHeadEntryId: 'h', messages: [] })
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const controller = boundController()
  function View() {
    const views = useBoundThreadPanelViews('thread', controller)
    return <><button onClick={() => views.switchMode('debug')}>Debug</button>{views.mainView.debug}</>
  }
  render(<QueryClientProvider client={client}><View /></QueryClientProvider>)
  fireEvent.click(screen.getByRole('button', { name: 'Debug' }))
  const row = await waitFor(() => {
    const element = document.querySelector('[data-event-id="entry:a"]')
    expect(element).not.toBeNull()
    return element!
  })
  fireEvent.click(row)
  fireEvent.click(await screen.findByTestId('historical-request-preview'))
  await screen.findByTestId('thread-debug-historical-preview')
  fireEvent.click(row)
  expect(screen.queryByTestId('thread-debug-historical-preview')).toBeNull()
})

/** 换 Thread 时清掉 Debug 视图状态，同一 Thread 重渲染则保留。 */
describe('useBoundThreadPanelViews view identity', () => {
  function renderViews(initialProps: { threadId: string }) {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const controller: BoundThreadPanelController = {
      bodyRef: { current: null },
      events: [] as ThreadEventRecord[],
      sessionId: 'session',
      thread: undefined,
      activeAssistantOutput: null,
    }
    return renderHook(
      ({ threadId }: { threadId: string }) => useBoundThreadPanelViews(threadId, controller),
      {
        initialProps,
        wrapper: ({ children }: { children: ReactNode }) => (
          <QueryClientProvider client={client}>{children}</QueryClientProvider>
        ),
      },
    )
  }

  /** 进入 Debug 并选中一条历史事件。 */
  function openDebugSelection(result: { current: ReturnType<typeof useBoundThreadPanelViews> }) {
    act(() => result.current.switchMode('debug'))
    act(() => result.current.selectEvent('entry:a'))
  }

  it('resets mode and selection when the bound Thread changes', () => {
    const { result, rerender } = renderViews({ threadId: 'thread-a' })
    openDebugSelection(result)
    expect(result.current.mode).toBe('debug')
    expect(result.current.selectedEventId).toBe('entry:a')

    rerender({ threadId: 'thread-b' })

    expect(result.current.mode).toBe('conversation')
    expect(result.current.selectedEventId).toBeNull()
    expect(result.current.initialConversationScrollTop).toBeNull()
    expect(result.current.mainView.debug).toBeUndefined()
  })

  it('keeps the debug view while the identity is unchanged', () => {
    const { result, rerender } = renderViews({ threadId: 'thread-a' })
    openDebugSelection(result)

    rerender({ threadId: 'thread-a' })

    expect(result.current.mode).toBe('debug')
    expect(result.current.selectedEventId).toBe('entry:a')
  })
})

// Local 判定只看分支 Driver：Local Thread 不发请求摘要，直接显示占位。
it('does not request a request summary for a Local branch and shows placeholder', async () => {
  vi.mocked(harnessService.getRequestSummary).mockClear()
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const controller = boundController()
  controller.thread!.branchSettings = { ...controller.thread!.branchSettings, driver: 'local', execution: null }
  const { result } = renderHook(() => useBoundThreadPanelViews('thread', controller), {
    wrapper: ({ children }) => <QueryClientProvider client={client}>{children}</QueryClientProvider>,
  })
  await act(async () => result.current.switchMode('debug'))
  expect(harnessService.getRequestSummary).not.toHaveBeenCalled()
  expect(result.current.summary).toBeNull()
})
