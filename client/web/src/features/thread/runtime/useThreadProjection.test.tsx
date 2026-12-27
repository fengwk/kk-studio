import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, renderHook, waitFor } from '@testing-library/react'
import type { ReactNode } from 'react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { agentService } from '@/shared/api/agent-service'
import { harnessService } from '@/shared/api/harness-service'
import { getLocale, setLocale, translate } from '@/shared/i18n'
import { ApplicationEventProvider } from '@/platform/app-events'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import * as timeline from './thread-timeline/thread-timeline-builder'
import * as events from './thread-timeline/thread-events'
import * as usage from './thread-timeline/turn-usage'
import { useThreadProjection } from './useThreadProjection'
import type { HarnessActiveAssistantOutputDTO, HarnessThreadSnapshotDTO } from '@/shared/api/generated/contracts'

const THREAD_ID = 'subagent-thread-101'
const ROOT_THREAD_ID = 'root-thread-001'
const LIVE_THREAD_ID = '11111111-2222-4333-8444-555555555555'
const LIVE_ROOT_THREAD_ID = '22222222-2222-4333-8444-555555555555'
const SESSION_ID = '55555555-2222-4333-8444-555555555555'
const ENTRY_ID = '33333333-2222-4333-8444-555555555555'
const GENERATION_ID = '44444444-2222-4333-8444-555555555555'
const AGENT_ID = '66666666-2222-4333-8444-555555555555'

function createSnapshot(queuedCommands: HarnessThreadSnapshotDTO['queuedCommands'] = []): HarnessThreadSnapshotDTO {
  return {
    jobs: [],
    thread: {
      threadId: THREAD_ID,
      parentThreadId: ROOT_THREAD_ID,
      name: 'subagent',
      sessionId: 'session-1',
      headEntryId: 'head-1',
      rootThreadId: ROOT_THREAD_ID,
      yoloEnabled: false,
      version: '1',
      status: 'IDLE',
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
    baseEntryId: null,
    entries: [],
    queuedCommands,
    activeAssistantOutput: null,
    toolInvocations: [],
    generationFailures: [],
    stopReceipts: [],
    unconfirmedExecutions: [],
  }
}

describe('useThreadProjection queuedCustomMessages derivation', () => {
  let sockets: FakeApplicationEventChannelHarness
  let client: QueryClient

  beforeEach(() => {
    sockets = new FakeApplicationEventChannelHarness()
    client = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity } } })
    vi.spyOn(agentService, 'listAgents').mockResolvedValue([])
  })

  afterEach(() => {
    cleanup()
    client.clear()
    vi.restoreAllMocks()
  })

  const wrapper = ({ children }: { children: ReactNode }) => (
    <QueryClientProvider client={client}>
      <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
        {children}
      </ApplicationEventProvider>
    </QueryClientProvider>
  )

  it('从 snapshot queuedCommands 派生只读 QUEUED CUSTOM_MESSAGE，不进入可编辑 timeline.queuedMessages', async () => {
    vi.spyOn(harnessService, 'getThreadSnapshot').mockResolvedValue(
      createSnapshot([
        {
          threadId: THREAD_ID,
          sequence: '1',
          type: 'CUSTOM_MESSAGE',
          state: 'QUEUED',
          idempotencyKey: 'custom-1',
          payload: {
            message: {
              role: 'USER',
              contents: [{ type: 'text', text: '补充要求：增加边界测试' }],
            },
          },
          cancelledAt: null,
          createdAt: 1774958410,
        },
        {
          threadId: THREAD_ID,
          sequence: '2',
          type: 'USER_MESSAGE',
          state: 'QUEUED',
          idempotencyKey: 'user-1',
          payload: {
            message: {
              role: 'USER',
              contents: [{ type: 'text', text: '用户正常输入' }],
            },
          },
          cancelledAt: null,
          createdAt: 1774958420,
        },
      ]),
    )

    const { result } = renderHook(() => useThreadProjection(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.snapshotQuery.isSuccess).toBe(true))

    // queuedCustomMessages 包含只读派生内容
    expect(result.current.queuedCustomMessages).toEqual([
      {
        id: 'custom-1',
        sequence: '1',
        text: '补充要求：增加边界测试',
        contents: [{ type: 'text', text: '补充要求：增加边界测试' }],
      },
    ])

    // 不进入可编辑 timeline.queuedMessages
    expect(result.current.timeline.queuedMessages.some((msg) => msg.text.includes('补充要求'))).toBe(false)
  })

  it('应用后（非 QUEUED）快照更新，派生列表中自动移除该补充要求', async () => {
    const getSnapshot = vi.spyOn(harnessService, 'getThreadSnapshot').mockResolvedValue(
      createSnapshot([
        {
          threadId: THREAD_ID,
          sequence: '1',
          type: 'CUSTOM_MESSAGE',
          state: 'QUEUED',
          idempotencyKey: 'custom-1',
          payload: {
            message: {
              role: 'USER',
              contents: [{ type: 'text', text: '待处理补充要求' }],
            },
          },
          cancelledAt: null,
          createdAt: 1774958410,
        },
      ]),
    )

    const { result } = renderHook(() => useThreadProjection(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.snapshotQuery.isSuccess).toBe(true))
    expect(result.current.queuedCustomMessages).toHaveLength(1)

    // 模拟应用后快照更新：该命令状态变为 APPLIED
    getSnapshot.mockResolvedValue(
      createSnapshot([
        {
          threadId: THREAD_ID,
          sequence: '1',
          type: 'CUSTOM_MESSAGE',
          state: 'APPLIED',
          idempotencyKey: 'custom-1',
          payload: {
            message: {
              role: 'USER',
              contents: [{ type: 'text', text: '待处理补充要求' }],
            },
          },
          cancelledAt: null,
          createdAt: 1774958410,
        },
      ]),
    )

    await result.current.snapshotQuery.refetch()
    await waitFor(() => expect(result.current.queuedCustomMessages).toHaveLength(0))
  })

  function createLiveSnapshot() {
    const activeOutput: HarnessActiveAssistantOutputDTO = {
      generationId: GENERATION_ID,
      turnStartEntryId: ENTRY_ID,
      requestHeadEntryId: ENTRY_ID,
      status: 'RUNNING',
      attempt: 1,
      sequence: '0',
      contents: [],
      error: null,
      resultEntryId: null,
      createdAt: 0,
      updatedAt: 0,
    }
    const initial = createSnapshot()
    initial.thread.threadId = LIVE_THREAD_ID
    initial.thread.rootThreadId = LIVE_THREAD_ID
    initial.thread.parentThreadId = LIVE_ROOT_THREAD_ID
    initial.thread.sessionId = SESSION_ID
    initial.thread.branchSettings = { ...initial.thread.branchSettings, agentId: AGENT_ID }
    initial.thread.version = '1'
    initial.thread.status = 'RUNNING'
    initial.thread.headEntryId = ENTRY_ID
    initial.entries = [{
      entryId: ENTRY_ID,
      sessionId: SESSION_ID,
      parentEntryId: null,
      entryType: 'ROOT',
      payload: {},
      createdAt: 0,
      usageCost: null,
    }]
    initial.activeAssistantOutput = activeOutput
    return initial
  }

  it('projects 10,000 saved entries once across 100 separately published model frames', async () => {
    const initial = createLiveSnapshot()
    initial.entries = Array.from({ length: 10_000 }, (_, i) => ({
      ...initial.entries[0]!,
      entryId: i === 9999 ? ENTRY_ID : `entry-${i}`,
      parentEntryId: i ? `entry-${i - 1}` : null,
      entryType: 'MESSAGE',
      payload: { message: { role: 'USER', contents: [{ type: 'text', text: `message-${i}` }] } },
    }))
    vi.spyOn(harnessService, 'getThreadSnapshot').mockResolvedValue(initial)
    const builds = [vi.spyOn(timeline, 'prepareThreadTimeline'), vi.spyOn(events, 'scanDurableEntries'),
      vi.spyOn(usage, 'aggregateEntryUsage')]
    const { result } = renderHook(() => useThreadProjection(LIVE_THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.snapshotQuery.isSuccess).toBe(true))
    const socket = sockets.openLatest()
    const frames: FrameRequestCallback[] = []
    vi.spyOn(window, 'requestAnimationFrame').mockImplementation(cb => frames.push(cb))
    const prefix = result.current
    expect(prefix.timeline.messages).toHaveLength(10_000)
    for (let sequence = 1; sequence <= 100; sequence++) {
      act(() => {
        socket.emitServer({
          type: 'event', resource: { kind: 'thread', id: LIVE_THREAD_ID }, name: 'realtime',
          data: {
            threadId: LIVE_THREAD_ID, subjectKind: 'MODEL_INVOCATION', subjectId: GENERATION_ID,
            attempt: 1, sequence, type: 'MODEL_DELTA', payload: { kind: 'TEXT_DELTA', text: 'x' },
            createdAt: '2026-01-01T00:00:00Z',
          },
        })
        for (const cb of frames.splice(0)) cb(performance.now())
      })
      expect(result.current.timeline.messages.at(-1)).toMatchObject({ text: 'x'.repeat(sequence) })
      expect(result.current.timeline.messages[9999]).toBe(prefix.timeline.messages[9999])
      expect(result.current.events[9999]).toBe(prefix.events[9999])
      expect(result.current.events.at(-1)).not.toBe(prefix.events.at(-1))
    }
    for (const build of builds) {
      expect(build.mock.calls.filter(([entries]) => entries === prefix.entries)).toHaveLength(1)
    }
  })

  it('refreshes memoized timeline and event projections when locale changes', async () => {
    const previousLocale = getLocale()
    const initial = createLiveSnapshot()
    initial.activeAssistantOutput = null
    initial.entries = [{
      ...initial.entries[0]!,
      entryId: ENTRY_ID,
      entryType: 'ASSISTANT_ERROR',
      payload: { error: { code: 'CANCELLED' } },
    }]
    vi.spyOn(harnessService, 'getThreadSnapshot').mockResolvedValue(initial)
    try {
      setLocale('en-US')
      const { result } = renderHook(() => useThreadProjection(LIVE_THREAD_ID), { wrapper })
      await waitFor(() => expect(result.current.snapshotQuery.isSuccess).toBe(true))
      await waitFor(() => expect(result.current.timeline.messages.some((message) => 'title' in message && message.title === 'Stopped')).toBe(true))
      const enLabel = translate('ai.runtime.event.detail.errorMessage')
      expect(result.current.events.some((event) => event.details.some((row) => row.label === enLabel))).toBe(true)

      act(() => { setLocale('zh-CN') })
      expect(result.current.timeline.messages.some((message) => 'title' in message && message.title === '已停止')).toBe(true)
      const zhLabel = translate('ai.runtime.event.detail.errorMessage')
      expect(zhLabel).not.toBe(enLabel)
      expect(result.current.events.some((event) => event.details.some((row) => row.label === zhLabel))).toBe(true)
    } finally {
      setLocale(previousLocale)
    }
  })

  it('keeps realtime updates enabled and clears the refetch error when a live snapshot arrives', async () => {
    const initial = createLiveSnapshot()
    const getSnapshot = vi.spyOn(harnessService, 'getThreadSnapshot').mockResolvedValueOnce(initial)
    const { result } = renderHook(() => useThreadProjection(LIVE_THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.snapshotQuery.isSuccess).toBe(true))
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages().some(
      (message) => message.type === 'subscribe',
    )).toBe(true))

    getSnapshot.mockRejectedValueOnce(new Error('snapshot unavailable'))
    await act(async () => {
      await result.current.snapshotQuery.refetch().catch(() => undefined)
    })
    await waitFor(() => expect(result.current.snapshotQuery.status).toBe('error'))
    expect(result.current.thread?.threadId).toBe(LIVE_THREAD_ID)

    await act(async () => socket.emitServer({
      type: 'event',
      resource: { kind: 'thread', id: LIVE_THREAD_ID },
      name: 'realtime',
      data: {
        threadId: LIVE_THREAD_ID,
        subjectKind: 'MODEL_INVOCATION',
        subjectId: GENERATION_ID,
        attempt: 1,
        sequence: 1,
        type: 'MODEL_DELTA',
        payload: { kind: 'TEXT_DELTA', text: 'after refetch failure' },
        createdAt: '2026-01-01T00:00:00Z',
      },
    }))
    await waitFor(() => expect(result.current.timeline.messages.some(
      (message) => message.role === 'assistant' && message.text === 'after refetch failure',
    )).toBe(true))

    const live = {
      ...initial,
      thread: { ...initial.thread, version: '2' },
    }
    await act(async () => socket.emitServer({
      type: 'event',
      resource: { kind: 'thread', id: LIVE_THREAD_ID },
      name: 'snapshot',
      data: live,
    }))
    await waitFor(() => expect(result.current.snapshotQuery.error).toBeNull())
    expect(result.current.snapshotQuery.data?.thread.version).toBe('2')
    expect(result.current.messagesError).toBeNull()
  })
})
