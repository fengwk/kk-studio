import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { MemoryRouter } from 'react-router'
import type { ReactNode } from 'react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ThreadView } from '@/features/thread/runtime/panes/ChildThreadView'
import type { ThreadProjection } from '@/features/thread/runtime/useThreadProjection'
import { extractQueuedCustomMessages } from '@/features/thread/runtime/state/queued-custom-messages'
import { buildThreadTimeline } from '@/features/thread/runtime/thread-timeline/thread-timeline'
import { ApplicationEventProvider } from '@/platform/app-events'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { setLocale } from '@/shared/i18n'
import { AccountContext } from '@/features/account/account-context'
import { ApiError } from '@/shared/api/client'
import { harnessService } from '@/shared/api/harness-service'
import * as threadSnapshotCache from '@/features/thread/runtime/state/thread-snapshot-cache'
import type { HarnessThreadSnapshotDTO } from '@/shared/api/generated/contracts'

const CHILD_THREAD_ID = '22222222-2222-4333-8444-555555555555'
const ROOT_THREAD_ID = '11111111-2222-4333-8444-555555555555'
const EXECUTION_ID = '33333333-2222-4333-8444-555555555555'
const ACTOR_ID = 'actor-1'

vi.mock('@/shared/api/harness-service', () => ({
  harnessService: {
    abandonExecution: vi.fn(),
  },
}))

function mockChildSnapshot(overrides: Partial<HarnessThreadSnapshotDTO> = {}): HarnessThreadSnapshotDTO {
  return {
    jobs: [],
    version: '1',
    thread: {
      threadId: CHILD_THREAD_ID,
      parentThreadId: ROOT_THREAD_ID,
      name: 'worker-subagent',
      sessionId: 'session-child',
      headEntryId: 'entry-1',
      rootThreadId: ROOT_THREAD_ID,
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
    entries: [
      {
        entryId: 'entry-1',
        sessionId: 'session-child',
        parentEntryId: null,
        entryType: 'CUSTOM_MESSAGE',
        payload: {
          message: {
            role: 'USER',
            contents: [{ type: 'text', text: '历史初始任务' }],
          },
        },
        createdAt: 1774958400,
        usageCost: null,
      },
    ],
    queuedCommands: [
      {
        threadId: CHILD_THREAD_ID,
        sequence: '2',
        type: 'CUSTOM_MESSAGE',
        state: 'QUEUED',
        idempotencyKey: 'cmd-supp-1',
        payload: {
          message: {
            role: 'USER',
            contents: [{ type: 'text', text: '请优先补充边界测试用例' }],
          },
        },
        cancelledAt: null,
        createdAt: 1774958450,
      },
    ],
    baseEntryId: null,
    activeAssistantOutput: null,
    toolInvocations: [],
    generationFailures: [],
    stopReceipts: [],
    unconfirmedExecutions: [],
    ...overrides,
  }
}

function createMockProjection(snapshot: HarnessThreadSnapshotDTO): ThreadProjection {
  const queuedCustomMessages = extractQueuedCustomMessages(snapshot.queuedCommands)
  return {
    jobs: [],
    threadId: snapshot.thread.threadId,
    sessionId: snapshot.thread.sessionId,
    thread: snapshot.thread,
    bound: true,
    unavailable: false,
    isRoot: false,
    title: snapshot.thread.name,
    timeline: buildThreadTimeline(snapshot.entries, snapshot.queuedCommands, snapshot.toolInvocations),
    events: [],
    contextWindow: snapshot.thread.contextWindow,
    branchUsage: null,
    working: snapshot.thread.status !== 'IDLE',
    entries: snapshot.entries,
    messagesLoading: false,
    messagesError: null,
    retrySnapshotSync: vi.fn(),
    bodyRef: { current: null },
    queuedCommands: snapshot.queuedCommands,
    queuedCustomMessages,
    stopReceipts: snapshot.stopReceipts,
    unconfirmedExecutions: snapshot.unconfirmedExecutions,
    activeAssistantOutput: snapshot.activeAssistantOutput,
    toolInvocations: snapshot.toolInvocations,
    generationFailures: snapshot.generationFailures,
    snapshotQuery: {
      isSuccess: true,
      isLoading: false,
      error: null,
      refetch: vi.fn(),
    } as never,
  }
}

describe('ChildThreadView 只读子观察面板 QUEUED CUSTOM_MESSAGE', () => {
  let queryClient: QueryClient
  let sockets: FakeApplicationEventChannelHarness

  beforeEach(() => {
    sockets = new FakeApplicationEventChannelHarness()
    queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    vi.mocked(harnessService.abandonExecution).mockReset()
    act(() => setLocale('zh-CN'))
  })

  afterEach(() => {
    cleanup()
    queryClient.clear()
    vi.restoreAllMocks()
    act(() => setLocale('zh-CN'))
  })

  const makeWrapper = (userId = ACTOR_ID) => ({ children }: { children: ReactNode }) => (
    <QueryClientProvider client={queryClient}>
      <AccountContext.Provider value={{
        user: { id: userId, username: 'tester', role: 'USER' },
        refresh: async () => {},
        signOut: async () => {},
      }}>
        <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
          <MemoryRouter>
            {children}
          </MemoryRouter>
        </ApplicationEventProvider>
      </AccountContext.Provider>
    </QueryClientProvider>
  )
  const wrapper = makeWrapper()

  it('在子观察面板正确接线并展示只读待处理补充要求，包含实际文本与稳定 sequence', () => {
    const snapshot = mockChildSnapshot()
    const projection = createMockProjection(snapshot)

    render(
      <ThreadView
        threadId={CHILD_THREAD_ID}
        projection={projection}
        environment={null}
        onParent={vi.fn()}
      />,
      { wrapper },
    )

    // 验证子观察面板只读标识
    expect(screen.getByText('只读查看')).toBeInTheDocument()

    // 验证待处理补充要求展示
    expect(screen.getByText('待处理补充要求')).toBeInTheDocument()
    expect(screen.getByText('请优先补充边界测试用例')).toBeInTheDocument()

    // 验证 sequence 稳定标识
    const item = screen.getByText('请优先补充边界测试用例').closest('li')
    expect(item).toHaveAttribute('data-sequence', '2')

    // 验证只读约束：不渲染 Composer / 输入框 / 写删重排按钮
    expect(screen.queryByRole('textbox')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /send|发送/i })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /delete|remove|cancel|删除|取消/i })).not.toBeInTheDocument()
  })

  it('shows abandon from the snapshot to its actor in a child pane and submits its exact version after confirmation', async () => {
    const base = mockChildSnapshot()
    const summary = {
      executionId: EXECUTION_ID,
      kind: 'LOCAL_TURN' as const,
      registeredAt: 1774958460,
      turnId: 'turn-1',
      actorId: ACTOR_ID,
      expectedVersion: '9',
    }
    const snapshot: HarnessThreadSnapshotDTO = {
      ...base,
      thread: { ...base.thread, status: 'EXIT_PENDING', executionControl: 'STOPPED' },
      unconfirmedExecutions: [summary],
    }
    vi.mocked(harnessService.abandonExecution).mockResolvedValue(snapshot)
    const renderSnapshot = (data: HarnessThreadSnapshotDTO) => (
      <ThreadView threadId={CHILD_THREAD_ID} projection={createMockProjection(data)}
        environment={null} onParent={vi.fn()} />
    )
    const { rerender } = render(renderSnapshot(snapshot), { wrapper })
    const abandonButton = screen.getByRole('button', { name: /放弃等待：本地 Agent/ })
    fireEvent.click(abandonButton)
    expect(await screen.findByRole('alertdialog')).toBeVisible()

    // A new version revokes the old confirmation; it cannot silently change the request.
    rerender(renderSnapshot({ ...snapshot, unconfirmedExecutions: [{ ...summary, expectedVersion: '10' }] }))
    await waitFor(() => expect(screen.queryByRole('alertdialog')).not.toBeInTheDocument())
    expect(harnessService.abandonExecution).not.toHaveBeenCalled()
    fireEvent.click(abandonButton)
    const dialog = await screen.findByRole('alertdialog')
    fireEvent.click(within(dialog).getByRole('button', { name: '放弃等待' }))

    await waitFor(() => expect(harnessService.abandonExecution).toHaveBeenCalledWith(
      CHILD_THREAD_ID,
      EXECUTION_ID,
      { expectedVersion: '10' },
    ))
  })

  it('keeps a visible snapshot summary read-only for an account other than its actor', () => {
    const base = mockChildSnapshot()
    const snapshot: HarnessThreadSnapshotDTO = {
      ...base,
      thread: { ...base.thread, status: 'EXIT_PENDING', executionControl: 'STOPPED' },
      unconfirmedExecutions: [{
        executionId: EXECUTION_ID,
        kind: 'LOCAL_TURN',
        registeredAt: 1774958460,
        turnId: 'turn-1',
        actorId: ACTOR_ID,
        expectedVersion: '9',
      }],
    }
    render(
      <ThreadView threadId={CHILD_THREAD_ID} projection={createMockProjection(snapshot)}
        environment={null} onParent={vi.fn()} />,
      { wrapper: makeWrapper('another-actor') },
    )

    expect(screen.getByText('本地 Agent')).toBeVisible()
    expect(screen.queryByRole('button', { name: /放弃等待/ })).not.toBeInTheDocument()
  })

  it.each([
    {
      status: 403,
      reason: 'ABANDON_REJECTED_UNKNOWN',
      message: '放弃等待失败：请求失败',
    },
    {
      status: 404,
      reason: 'RESOURCE_NOT_FOUND',
      message: '放弃等待失败：该执行已不可用。',
    },
    {
      status: 409,
      reason: 'STALE_VERSION',
      message: '放弃等待失败：当前 Thread 版本已过期，请刷新后重试。',
    },
    {
      status: 409,
      reason: 'EXIT_ABANDON_NOT_APPLICABLE',
      message: '放弃等待失败：当前会话无法放弃等待该执行。',
    },
    {
      status: 409,
      reason: 'TURN_AUTHORIZATION_CHANGED',
      message: '放弃等待失败：回合授权已变化，请刷新后重试。',
    },
    {
      status: 409,
      reason: 'TURN_PLACEMENT_CHANGED',
      message: '放弃等待失败：回合授权已变化，请刷新后重试。',
    },
    {
      status: 409,
      reason: 'ASSET_OWNER_CHANGED',
      message: '放弃等待失败：回合授权已变化，请刷新后重试。',
    },
  ])('shows a localized message for abandon reason $reason and refreshes authoritative facts', async ({
    status,
    reason,
    message,
  }) => {
    const base = mockChildSnapshot()
    const snapshot: HarnessThreadSnapshotDTO = {
      ...base,
      thread: { ...base.thread, status: 'EXIT_PENDING', executionControl: 'STOPPED' },
      unconfirmedExecutions: [{
        executionId: EXECUTION_ID,
        kind: 'LOCAL_TURN',
        registeredAt: 1774958460,
        turnId: 'turn-1',
        actorId: ACTOR_ID,
        expectedVersion: '9',
      }],
    }
    const refresh = vi.spyOn(threadSnapshotCache, 'requestThreadSnapshotRefresh')
      .mockResolvedValue(undefined)
    vi.mocked(harnessService.abandonExecution).mockRejectedValueOnce(
      new ApiError(
        'Abandon was rejected',
        status,
        status === 403 ? 'unauthorized' : status === 404 ? 'not_found' : 'conflict',
        undefined,
        reason,
      ),
    )
    render(
      <ThreadView threadId={CHILD_THREAD_ID} projection={createMockProjection(snapshot)}
        environment={null} onParent={vi.fn()} />,
      { wrapper },
    )
    fireEvent.click(screen.getByRole('button', { name: /放弃等待：本地 Agent/ }))
    const dialog = await screen.findByRole('alertdialog')
    fireEvent.click(within(dialog).getByRole('button', { name: '放弃等待' }))

    expect(await screen.findByRole('alert')).toHaveTextContent(message)
    expect(screen.getByRole('alert')).not.toHaveTextContent(reason)
    expect(screen.getByRole('alert')).not.toHaveTextContent('Abandon was rejected')
    expect(refresh).toHaveBeenCalledWith(expect.anything(), expect.anything(), CHILD_THREAD_ID)
  })

  it('支持中英语言切换（zh-CN 待处理补充要求 / en-US Pending supplementary requirement）', () => {
    const snapshot = mockChildSnapshot()
    const projection = createMockProjection(snapshot)

    render(
      <ThreadView
        threadId={CHILD_THREAD_ID}
        projection={projection}
        environment={null}
        onParent={vi.fn()}
      />,
      { wrapper },
    )

    expect(screen.getByText('待处理补充要求')).toBeInTheDocument()

    act(() => setLocale('en-US'))
    expect(screen.getByText('Pending supplementary requirement')).toBeInTheDocument()
    expect(screen.getByText('请优先补充边界测试用例')).toBeInTheDocument()
  })

  it('当命令被后端应用后，快照中不再为 QUEUED 时补充要求移除，历史沿用 durable 不另复制', () => {
    const initialSnapshot = mockChildSnapshot()
    const initialProjection = createMockProjection(initialSnapshot)

    const { rerender } = render(
      <ThreadView
        threadId={CHILD_THREAD_ID}
        projection={initialProjection}
        environment={null}
        onParent={vi.fn()}
      />,
      { wrapper },
    )

    expect(screen.getByText('待处理补充要求')).toBeInTheDocument()

    // 模拟后端应用完毕：queuedCommands 中状态变为 APPLIED 或移除，entries 中新增物化的 durable CUSTOM_MESSAGE
    const appliedSnapshot = mockChildSnapshot({
      queuedCommands: [
        {
          threadId: CHILD_THREAD_ID,
          sequence: '2',
          type: 'CUSTOM_MESSAGE',
          state: 'APPLIED',
          idempotencyKey: 'cmd-supp-1',
          payload: {
            message: {
              role: 'USER',
              contents: [{ type: 'text', text: '请优先补充边界测试用例' }],
            },
          },
          cancelledAt: null,
          createdAt: 1774958450,
        },
      ],
      entries: [
        initialSnapshot.entries[0]!,
        {
          entryId: 'entry-2',
          sessionId: 'session-child',
          parentEntryId: 'entry-1',
          entryType: 'CUSTOM_MESSAGE',
          payload: {
            message: {
              role: 'USER',
              contents: [{ type: 'text', text: '请优先补充边界测试用例' }],
            },
          },
          createdAt: 1774958490,
          usageCost: null,
        },
      ],
    })
    const appliedProjection = createMockProjection(appliedSnapshot)

    rerender(
      <ThreadView
        threadId={CHILD_THREAD_ID}
        projection={appliedProjection}
        environment={null}
        onParent={vi.fn()}
      />,
    )

    // 待处理补充要求区域自动移除
    expect(screen.queryByText('待处理补充要求')).not.toBeInTheDocument()
    expect(screen.getAllByText('请优先补充边界测试用例')).toHaveLength(1)
    expect(screen.getByText('请优先补充边界测试用例').closest('.thread-block-user')).not.toBeNull()
  })

  it('does not expose abandon for a stopped child snapshot without Stop response proof', () => {
    // A persisted STOPPED snapshot is not evidence that this pane received the matching Stop response.
    const base = mockChildSnapshot()
    const stopped: HarnessThreadSnapshotDTO = {
      ...base,
      version: '7',
      activeTurnId: 'turn-child',
      thread: {
        ...base.thread,
        version: '7',
        status: 'EXIT_PENDING',
        executionControl: 'STOPPED',
      },
      unconfirmedExecutions: [{
        executionId: 'execution-child',
        turnId: 'turn-child',
        actorId: 'actor-child',
        expectedVersion: '7',
        kind: 'LOCAL_TURN',
        registeredAt: 1767225600000,
      }],
    }
    const projection = createMockProjection(stopped)

    render(
      <ThreadView
        threadId={CHILD_THREAD_ID}
        projection={projection}
        environment={null}
        onParent={vi.fn()}
      />,
      { wrapper },
    )

    expect(screen.getByRole('heading', { name: '尚未确认退出的执行' })).toBeInTheDocument()
    expect(screen.getByText('本地 Agent')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /放弃等待/ })).not.toBeInTheDocument()
  })
})

describe('子线程只读环境展示', () => {
  let queryClient: QueryClient
  let sockets: FakeApplicationEventChannelHarness

  beforeEach(() => {
    sockets = new FakeApplicationEventChannelHarness()
    queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    act(() => setLocale('zh-CN'))
  })

  afterEach(() => {
    cleanup()
    queryClient.clear()
    vi.restoreAllMocks()
    act(() => setLocale('zh-CN'))
  })

  const wrapper = ({ children }: { children: ReactNode }) => (
    <QueryClientProvider client={queryClient}>
      <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
        <MemoryRouter>
          {children}
        </MemoryRouter>
      </ApplicationEventProvider>
    </QueryClientProvider>
  )

  function childProjection(): ThreadProjection {
    return createMockProjection(mockChildSnapshot())
  }

  // 没有会话放置时，子线程在两种语言下都明确显示未选择。
  it('shows the unplaced state in both locales', () => {
    const projection = childProjection()
    render(
      <ThreadView threadId={CHILD_THREAD_ID} projection={projection} environment={null}
        onParent={vi.fn()} />,
      { wrapper },
    )

    const label = screen.getByText('环境：未选择 · 跟随主对话')
    expect(label).toHaveClass('thread-readonly-environment')
    expect(label.textContent).not.toMatch(/[()（）]/u)

    act(() => setLocale('en-US'))
    expect(screen.getByText('Environment: not selected · Follows the main conversation')).toBeInTheDocument()
  })

  it('执行根没有环境时显示“环境：未选择 · 跟随主对话”', () => {
    render(
      <ThreadView
        threadId={CHILD_THREAD_ID}
        projection={childProjection()}
        environment={null}
        onParent={vi.fn()}
      />,
      { wrapper },
    )

    expect(screen.getByText('环境：未选择 · 跟随主对话')).toBeInTheDocument()
  })

  it('执行根自身的只读视图不显示跟随主对话', () => {
    const snapshot = mockChildSnapshot()
    snapshot.thread.parentThreadId = null
    const projection = createMockProjection(snapshot)
    render(
      <ThreadView threadId={CHILD_THREAD_ID} projection={projection} environment={null}
        onParent={vi.fn()} />,
      { wrapper },
    )

    expect(screen.queryByText(/跟随主对话/u)).toBeNull()
  })
})
