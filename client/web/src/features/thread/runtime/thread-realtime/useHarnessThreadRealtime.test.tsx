import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, renderHook, waitFor } from '@testing-library/react'
import { useLayoutEffect, type ReactNode } from 'react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms))
}
import { ApplicationEventProvider } from '@/platform/app-events'
import * as streams from '@/features/thread/runtime/thread-realtime/realtime-streams'
import * as apiClient from '@/shared/api/client'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { useHarnessThreadRealtime } from '@/features/thread/runtime/thread-realtime/useHarnessThreadRealtime'
import { buildThreadTimeline } from '@/features/thread/runtime/thread-timeline/thread-timeline-builder'
import type { RealtimeFrameSchedulerOptions } from '@/features/thread/runtime/thread-realtime/realtime-frame-scheduler'
import type {
  HarnessActiveAssistantOutputDTO,
  HarnessGenerationFailureDTO,
  ToolInvocationDTO,
} from '@/shared/api/generated/contracts'

const THREAD_ID = '286424977992236885'
const THREAD_B_ID = '3149642683000000002'
const MODEL_GAP_BUFFER_BYTES = 512 * 1024
const threadResource = { kind: 'thread', id: THREAD_ID } as const

function resource(threadId: string) {
  return { kind: 'thread', id: threadId } as const
}

interface RealtimeProps {
  threadId?: string
  version?: string
  enabled?: boolean
  activeAssistantOutput?: HarnessActiveAssistantOutputDTO | null
  invocations?: ToolInvocationDTO[]
  generationFailures?: HarnessGenerationFailureDTO[]
  schedulerOptions?: Partial<RealtimeFrameSchedulerOptions>
}

function renderRealtime(
  client: QueryClient,
  initialProps: RealtimeProps = {},
  onCommit?: (state: ReturnType<typeof useHarnessThreadRealtime>, props: RealtimeProps) => void,
) {
  const sockets = new FakeApplicationEventChannelHarness()
  const rendered = renderHook(
    (props: RealtimeProps) => {
      const state = useHarnessThreadRealtime(
        props.threadId ?? THREAD_ID,
        props.enabled ?? true,
        props.version ?? '42',
        props.activeAssistantOutput ?? activeAssistantOutput(),
        props.invocations ?? [],
        props.generationFailures ?? [],
        props.schedulerOptions,
      )
      useLayoutEffect(() => { onCommit?.(state, props) })
      return state
    },
    {
      initialProps,
      wrapper: ({ children }: { children: ReactNode }) => (
        <QueryClientProvider client={client}>
          <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
            {children}
          </ApplicationEventProvider>
        </QueryClientProvider>
      ),
    },
  )
  return { ...rendered, sockets }
}

function emitRealtime(sockets: FakeApplicationEventChannelHarness, data: string, threadId = THREAD_ID) {
  const socket = sockets.latest
  if (socket == null) {
    throw new Error('no socket created')
  }
  // 协议 data 是 delta envelope 的 JSON 对象。
  act(() =>
    socket.emitServer({
      type: 'event',
      resource: resource(threadId),
      name: 'realtime',
      data: JSON.parse(data),
    }),
  )
}

const requestStreamCatchup = vi.spyOn(apiClient, 'request')

describe('useHarnessThreadRealtime', () => {
  beforeEach(() => {
    requestStreamCatchup.mockReset()
    requestStreamCatchup.mockResolvedValue(undefined)
  })
  afterEach(() => vi.clearAllMocks())

  it('keeps realtime overlays independent from snapshot synchronization', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidate = vi.spyOn(client, 'invalidateQueries')
    const { result, rerender, sockets } = renderRealtime(client, { version: '42' })
    const socket = sockets.openLatest()

    // 实时 overlay 仅消费 realtime 帧，不自行发起 snapshot HTTP。
    act(() => emitRealtime(sockets, realtime(1, 'partial')))
    await waitFor(() => expect(result.current?.modelStream?.text).toBe('partial'))
    expect(invalidate).not.toHaveBeenCalled()

    act(() => socket.emitServer({ type: 'subscribed', resource: threadResource, cursor: '0' }))
    act(() => {
      socket.emitServer({ type: 'resync', resource: threadResource })
      socket.emitServer({ type: 'error', resource: threadResource, code: 'THREAD_SNAPSHOT_FAILED', message: 'boom' })
    })
    expect(invalidate).not.toHaveBeenCalled()
    // durable snapshot 同步由独立共享同步器负责；version prop 不会重建 realtime 订阅。
    rerender({ version: '43' })
    expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource: threadResource }])
  })

  it('requests one catchup per subscription and reconnect while the model is RUNNING', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidate = vi.spyOn(client, 'invalidateQueries')
    const { rerender, sockets } = renderRealtime(client, { activeAssistantOutput: activeAssistantOutput() })
    const socket = sockets.openLatest()
    expect(requestStreamCatchup).not.toHaveBeenCalled()

    act(() => socket.emitServer({ type: 'subscribed', resource: threadResource, cursor: '0' }))
    await waitFor(() =>
      expect(requestStreamCatchup).toHaveBeenCalledWith('POST /api/harness/builtin/threads/{threadId}/stream-catchup', {
        path: { threadId: THREAD_ID },
        body: { invocationId: '93', attempt: 1 },
      }),
    )
    // ACK 只用于追帧，不触发 snapshot HTTP 或 query invalidation。
    expect(invalidate).not.toHaveBeenCalled()
    expect(requestStreamCatchup).toHaveBeenCalledTimes(1)

    // 重连后的 subscribed ack 再次请求一次（新订阅周期），但仍只请求一次。
    act(() => socket.emitServer({ type: 'subscribed', resource: threadResource, cursor: '0' }))
    await waitFor(() => expect(requestStreamCatchup).toHaveBeenCalledTimes(2))
    expect(invalidate).not.toHaveBeenCalled()

    // 非 RUNNING 的模型不再请求追帧，ACK 仍不读 HTTP。
    rerender({ activeAssistantOutput: { ...activeAssistantOutput(), status: 'READY' } })
    act(() => socket.emitServer({ type: 'subscribed', resource: threadResource, cursor: '0' }))
    await sleep(50)
    expect(requestStreamCatchup).toHaveBeenCalledTimes(2)
    expect(invalidate).not.toHaveBeenCalled()
  })

  it('coalesces gap catchups and appends the buffered suffix after a covering checkpoint', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidate = vi.spyOn(client, 'invalidateQueries')
    const { result, rerender, sockets } = renderRealtime(client, { activeAssistantOutput: activeAssistantOutput() })
    sockets.openLatest()

    // 已显示 current seq2；首次观察到 seq5 时缺 3/4，覆盖阈值必须是 5-1=4。
    rerender({
      activeAssistantOutput: {
        ...activeAssistantOutput(),
        sequence: '2',
        contents: [{ type: 'text', text: 'ab' }],
      },
    })
    await waitFor(() => expect(result.current?.modelStream?.text).toBe('ab'))
    emitRealtime(sockets, realtime(5, 'five'))
    emitRealtime(sockets, realtime(5, 'five'))
    emitRealtime(sockets, realtime(6, 'six'))
    emitRealtime(sockets, realtime(7, 'seven'))
    await waitFor(() =>
      expect(requestStreamCatchup).toHaveBeenCalledWith('POST /api/harness/builtin/threads/{threadId}/stream-catchup', {
        path: { threadId: THREAD_ID },
        body: { invocationId: '93', attempt: 1 },
      }),
    )
    expect(requestStreamCatchup).toHaveBeenCalledTimes(1)
    expect(invalidate).not.toHaveBeenCalled()
    expect(result.current?.modelStream?.text).toBe('ab')

    // checkpoint3 只覆盖到缺口的 3，仍缺 4：不触发回读。
    emitRealtime(sockets, checkpoint(3))
    await sleep(0)
    expect(invalidate).not.toHaveBeenCalled()
    // checkpoint4 覆盖 3/4：才回读 snapshot 并以 seq4 为新基线拼接 seq5..7。
    emitRealtime(sockets, checkpoint(4))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(1))

    // 回读暂时仍返回 seq2：保留已显示 "ab"，并把阈值稳定在 5-1=4；
    // 此时 checkpoint3 仍不得触发第二次回读。
    rerender({
      activeAssistantOutput: {
        ...activeAssistantOutput(),
        sequence: '2',
        contents: [{ type: 'text', text: 'ab' }],
      },
    })
    await waitFor(() => expect(result.current?.modelStream?.text).toBe('ab'))
    emitRealtime(sockets, checkpoint(3))
    await sleep(0)
    expect(invalidate).toHaveBeenCalledTimes(1)

    rerender({
      activeAssistantOutput: {
        ...activeAssistantOutput(),
        sequence: '4',
        contents: [{ type: 'text', text: 'abcd' }],
      },
    })
    await waitFor(() =>
      expect(result.current?.modelStream).toMatchObject({
        sequence: 7,
        text: 'abcdfivesixseven',
      }),
    )
    expect(requestStreamCatchup).toHaveBeenCalledTimes(1)

    // 恢复完成后新 delta 直接连续追加，不再请求 catchup。
    emitRealtime(sockets, realtime(8, '-eight'))
    await waitFor(() =>
      expect(result.current?.modelStream?.text).toBe('abcdfivesixseven-eight'),
    )
    expect(requestStreamCatchup).toHaveBeenCalledTimes(1)
  })

  it('does not retry a failed catchup and waits for the next covering checkpoint', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidate = vi.spyOn(client, 'invalidateQueries')
    requestStreamCatchup.mockRejectedValueOnce(new Error('catchup unavailable'))
    const { result, rerender, sockets } = renderRealtime(client, { activeAssistantOutput: activeAssistantOutput() })
    sockets.openLatest()

    emitRealtime(sockets, realtime(3, 'three'))
    await waitFor(() => expect(requestStreamCatchup).toHaveBeenCalledTimes(1))
    await sleep(300)
    // best-effort：失败后不自动重试，也不轮询旧 snapshot。
    expect(requestStreamCatchup).toHaveBeenCalledTimes(1)
    expect(invalidate).not.toHaveBeenCalled()
    expect(result.current?.modelStream).toBeNull()

    // 后续周期 checkpoint 覆盖缺口后，snapshot 基线即可完成追帧。
    emitRealtime(sockets, checkpoint(3))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(1))
    rerender({
      activeAssistantOutput: {
        ...activeAssistantOutput(),
        sequence: '3',
        contents: [{ type: 'text', text: 'recovered' }],
      },
    })
    await waitFor(() => expect(result.current?.modelStream?.text).toBe('recovered'))
    expect(requestStreamCatchup).toHaveBeenCalledTimes(1)
  })

  it.each([
    ['same attempt', '93', 1, true],
    ['new generation', '105', 1, false],
    ['different attempt', '93', 2, false],
    ['invalid attempt', '93', -1, false],
  ] as const)('hands off a WS tool draft on success: %s', async (_, generationId, attempt, keepDraft) => {
    const client = new QueryClient()
    const commits: Array<{ keys: Array<string | undefined>; text?: string; thinking?: string }> = []
    const { result, rerender, sockets } = renderRealtime(client, {}, ({ modelStream }, props) => {
      const output = props.activeAssistantOutput ?? activeAssistantOutput()
      const entries = output.resultEntryId ? [{
        entryId: output.resultEntryId, parentEntryId: output.requestHeadEntryId, sessionId: 'session',
        entryType: 'MESSAGE' as const, createdAt: output.createdAt, usageCost: null,
        payload: { message: { role: 'ASSISTANT', contents: [{
          type: 'tool_call', toolCallId: 'frozen-call', toolName: 'shell', rendererKey: 'shell', argumentsJson: '{}',
        }] } },
      }] : []
      const timeline = buildThreadTimeline(entries, [], [], modelStream, null, [], output)
      commits.push({
        keys: timeline.messages.flatMap((message) => message.role === 'tool' ? [message.cardKey] : []),
        text: modelStream?.text,
        thinking: modelStream?.thinking,
      })
    })
    sockets.openLatest()
    emitRealtime(sockets, realtime(1, 'old streamed text'))
    emitRealtime(sockets, JSON.stringify({
      threadId: THREAD_ID, subjectKind: 'MODEL_INVOCATION', subjectId: '93', attempt: 1, sequence: 2,
      type: 'MODEL_DELTA', payload: { kind: 'TOOL_CALL_DELTA', index: 0, id: null, name: 'shell', argumentsJson: '{}' },
      createdAt: '2026-01-01T00:00:00Z',
    }))
    await waitFor(() => expect(result.current.modelStream?.toolCalls[0]?.id).toBe(''))
    const [draftKey] = commits.at(-1)!.keys
    expect(draftKey).toBe('model-tool:entry-1:1:0')

    // Inspect every commit, including the one before the snapshot reconciliation effect.
    commits.length = 0
    const success = activeAssistantOutput(generationId, {
      status: 'SUCCEEDED', attempt, sequence: '2', contents: [{ type: 'thinking', text: 'settled thought' }],
    })
    rerender({ activeAssistantOutput: success })
    expect(commits.length).toBeGreaterThan(0)
    expect(commits).toEqual(commits.map(() => ({
      keys: keepDraft ? [draftKey] : [],
      text: attempt < 0 ? undefined : '',
      thinking: attempt < 0 ? undefined : 'settled thought',
    })))

    if (keepDraft) {
      commits.length = 0
      rerender({ activeAssistantOutput: { ...success, resultEntryId: 'assistant-result' } })
      expect(commits.length).toBeGreaterThan(0)
      expect(commits.every(({ keys }) => keys.length === 1 && keys[0] === draftKey)).toBe(true)
      expect(result.current.modelStream).toBeNull()
    }
  })

  it('rejects late MODEL_DELTA after a durable terminal result and after the Entry lands', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const frames: FrameRequestCallback[] = []
    const raf = vi.fn((cb: FrameRequestCallback) => frames.push(cb))
    const flush = () => act(() => { for (const cb of frames.splice(0)) cb(performance.now()) })
    const output = activeAssistantOutput('93', { turnStartEntryId: '91', requestHeadEntryId: '92' })
    const props = { activeAssistantOutput: output, schedulerOptions: { raf, caf: vi.fn() } }
    const { result, rerender, sockets } = renderRealtime(client, props)
    sockets.openLatest()
    const checkLate = (text: string) => {
      const before = structuredClone(result.current.modelStream)
      emitRealtime(sockets, realtime(2, text))
      flush()
      expect(raf).toHaveBeenCalledTimes(1)
      expect(requestStreamCatchup).not.toHaveBeenCalled()
      expect(result.current.modelStream).toEqual(before)
    }

    emitRealtime(sockets, realtime(1, 'first'))
    expect(raf).toHaveBeenCalledTimes(1)
    expect(result.current.modelStream).toBeNull()
    flush()
    expect(result.current.modelStream?.text).toBe('first')

    // SUCCEEDED 到达（终止态，尚未有 Entry）：完整的持久投影会
    // 替换 overlay；迟到的 delta 永远不会追加到终止态输出。
    rerender({
      ...props,
      activeAssistantOutput: {
        ...output, sequence: '1',
        status: 'SUCCEEDED',
        contents: [{ type: 'text', text: 'first' }],
      },
    })
    await waitFor(() =>
      expect(result.current?.modelStream?.text).toBe('first'),
    )
    expect(result.current?.modelStream?.status).toBe('done')
    checkLate('-late-after-result')

    // FAILED 也是终止态栅栏：已完成的片段与错误详情保持分离；
    // status 为 'error'，绝不会是 'streaming'。
    rerender({
      ...props,
      activeAssistantOutput: {
        ...output, sequence: '1',
        status: 'FAILED',
        error: { code: 'TRANSIENT', message: 'boom' },
      },
    })
    await waitFor(() => expect(result.current?.modelStream?.status).toBe('error'))
    expect(result.current?.modelStream?.text).toBe('')
    expect(result.current?.modelStream?.errorCode).toBe('TRANSIENT')
    expect(result.current?.modelStream?.errorText).toBe('boom')
    checkLate('-late-after-error')

    // Entry 落地：overlay 被清空，此后的迟到 delta 一律被拒绝。
    rerender({
      ...props,
      activeAssistantOutput: {
        ...output, sequence: '1',
        status: 'SUCCEEDED',
        contents: [{ type: 'text', text: 'first' }],
        resultEntryId: '99',
      },
    })
    await waitFor(() => expect(result.current?.modelStream).toBeNull())
    checkLate('-late-after-entry')
  })

  it('rejects late MODEL_DELTA for failed attempts in READY retry state without updating overlay or triggering gap recovery', async () => {
    // 验证 READY retry 状态收到已失败 attempt 的 delta 时：既不更新 overlay，也不错误启动 gap recovery
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidate = vi.spyOn(client, 'invalidateQueries')
    const retryOutput: HarnessActiveAssistantOutputDTO = {
      ...activeAssistantOutput(),
      status: 'READY',
      attempt: 1,
    }
    const failures = [generationFailure(1, '93', '2')]
    const { result, sockets } = renderRealtime(client, {
      activeAssistantOutput: retryOutput,
      generationFailures: failures,
    })
    sockets.openLatest()

    // 初始状态下 READY 尚无已完成片段，overlay 保持为 null
    expect(result.current?.modelStream).toBeNull()

    // 1. 旧 attempt 1 的 sequence = 1 迟到 delta：不追加 overlay，overlay 保持 null
    emitRealtime(sockets, realtime(1, 'stale-attempt-1', THREAD_ID, '93', 1))
    await sleep(100)
    expect(result.current?.modelStream).toBeNull()

    // 2. 旧 attempt 1 的 sequence = 3 迟到 gap delta：不启动 gap recovery，不触发 snapshot refetch
    emitRealtime(sockets, realtime(3, 'stale-gap-3', THREAD_ID, '93', 1))
    await sleep(250)
    expect(invalidate).not.toHaveBeenCalled()
    expect(requestStreamCatchup).not.toHaveBeenCalled()
    expect(result.current?.modelStream).toBeNull()
  })

  it('stops waiting when the attempt is recorded as failed and ignores its late checkpoint', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidate = vi.spyOn(client, 'invalidateQueries')
    const { result, rerender, sockets } = renderRealtime(client, { activeAssistantOutput: activeAssistantOutput() })
    sockets.openLatest()

    emitRealtime(sockets, realtime(3, 'missing'))
    await waitFor(() => expect(requestStreamCatchup).toHaveBeenCalledTimes(1))

    // attempt 1 已进入 durable failedAttempts：恢复终止，旧 attempt checkpoint 被丢弃。
    rerender({
      activeAssistantOutput: { ...activeAssistantOutput(), status: 'READY' },
      generationFailures: [generationFailure(1, '93', '2')],
    })
    emitRealtime(sockets, checkpoint(3))
    await sleep(300)
    expect(invalidate).not.toHaveBeenCalled()
    expect(requestStreamCatchup).toHaveBeenCalledTimes(1)
    expect(result.current?.modelStream).toBeNull()
  })

  it('allows MODEL_DELTA for active attempt while rejecting late MODEL_DELTA for previously failed attempts', async () => {
    // 验证当前 attempt 2 为活跃流式时，既能拒绝旧 attempt 1 的迟到 delta，又可正常应用当前 attempt 2 的 delta
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const runningAttempt2: HarnessActiveAssistantOutputDTO = {
      ...activeAssistantOutput(),
      status: 'RUNNING',
      attempt: 2,
      sequence: '0',
    }
    const failures = [generationFailure(1, '93', '2')]
    const { result, sockets } = renderRealtime(client, {
      activeAssistantOutput: runningAttempt2,
      generationFailures: failures,
    })
    sockets.openLatest()

    // 1. 旧 attempt 1 的迟到 delta：被拒绝
    emitRealtime(sockets, realtime(1, 'late-attempt-1', THREAD_ID, '93', 1))
    await sleep(100)
    expect(result.current?.modelStream).toBeNull()

    // 2. 当前 attempt 2 的 active delta：正常流式应用
    emitRealtime(sockets, realtime(1, 'active-attempt-2', THREAD_ID, '93', 2))
    await waitFor(() => expect(result.current?.modelStream?.text).toBe('active-attempt-2'))
    expect(result.current?.modelStream?.attempt).toBe(2)
  })

  it('does not reject MODEL_DELTA when failure belongs to a different generation', async () => {
    // 验证 generationFailures 中若属于其他 generationId，不误伤当前 generation 的相同 attempt 序号
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const runningOutput: HarnessActiveAssistantOutputDTO = {
      ...activeAssistantOutput('103'),
      status: 'RUNNING',
      attempt: 1,
      sequence: '0',
    }
    // 属于另一个 generation 的 attempt 1 失败记录
    const otherFailures = [generationFailure(1, '104', '2')]
    const { result, sockets } = renderRealtime(client, {
      activeAssistantOutput: runningOutput,
      generationFailures: otherFailures,
    })
    sockets.openLatest()

    // 当前 generation '103' 的 attempt 1 delta 应当被正常接收与应用
    emitRealtime(sockets, realtime(1, 'hello-current', THREAD_ID, '103', 1))
    await waitFor(() => expect(result.current?.modelStream?.text).toBe('hello-current'))
  })

  it('drops checkpoints for a previous attempt before they trigger snapshot reads', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidate = vi.spyOn(client, 'invalidateQueries')
    const runningAttempt2: HarnessActiveAssistantOutputDTO = {
      ...activeAssistantOutput(),
      status: 'RUNNING',
      attempt: 2,
      sequence: '0',
    }
    const { sockets } = renderRealtime(client, {
      activeAssistantOutput: runningAttempt2,
      generationFailures: [generationFailure(1, '93', '2')],
    })
    sockets.openLatest()

    emitRealtime(sockets, checkpoint(3, THREAD_ID, '93', 1))
    emitRealtime(sockets, realtime(1, 'stale', THREAD_ID, '93', 1))
    await sleep(100)
    expect(invalidate).not.toHaveBeenCalled()
    expect(requestStreamCatchup).not.toHaveBeenCalled()

    // 当前 attempt2 的 checkpoint 才是有效追帧信号。
    emitRealtime(sockets, checkpoint(3, THREAD_ID, '93', 2))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(1))
  })

  it('replaces a higher-sequence streaming overlay with the durable terminal projection', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const { result, rerender, sockets } = renderRealtime(client, { activeAssistantOutput: activeAssistantOutput() })
    sockets.openLatest()

    // 持久化输出在 seq5；lossy realtime delta 流式到达 seq8。
    rerender({
      activeAssistantOutput: {
        ...activeAssistantOutput(),
        sequence: '5',
        contents: [{ type: 'text', text: 'safe five' }],
      },
    })
    await waitFor(() => expect(result.current?.modelStream?.text).toBe('safe five'))
    emitRealtime(sockets, realtime(6, '-six'))
    emitRealtime(sockets, realtime(7, '-seven'))
    emitRealtime(sockets, realtime(8, '-eight'))
    await waitFor(() =>
      expect(result.current?.modelStream?.text).toBe('safe five-six-seven-eight'),
    )
    expect(result.current?.modelStream?.status).toBe('streaming')

    // 输出仍落后于 seq5 时终态 SUCCEEDED 到达：完整的
    // 持久化投影必须无条件取代 seq8 的 lossy realtime overlay。
    rerender({
      activeAssistantOutput: {
        ...activeAssistantOutput(),
        status: 'SUCCEEDED',
        sequence: '5',
        contents: [
          { type: 'text', text: 'durable complete answer' },
          { type: 'thinking', text: 'durable plan' },
        ],
      },
    })
    await waitFor(() =>
      expect(result.current?.modelStream?.text).toBe('durable complete answer'),
    )
    expect(result.current?.modelStream?.thinking).toBe('durable plan')
    expect(result.current?.modelStream?.status).toBe('done')
    // 迟到的 lossy realtime delta 绝不会追加到持久化投影上。
    emitRealtime(sockets, realtime(9, '-late'))
    await waitFor(() =>
      expect(result.current?.modelStream?.text).toBe('durable complete answer'),
    )

    // FAILED：已完成的片段被冻结，status 为 'error'，类型化错误对外可见，不再追加。
    rerender({
      activeAssistantOutput: {
        ...activeAssistantOutput(),
        status: 'FAILED',
        sequence: '5',
        contents: [{ type: 'text', text: 'frozen text' }],
        error: { code: 'INVALID_REQUEST', message: 'provider exploded' },
      },
    })
    await waitFor(() => expect(result.current?.modelStream?.status).toBe('error'))
    expect(result.current?.modelStream?.text).toBe('frozen text')
    expect(result.current?.modelStream?.errorCode).toBe('INVALID_REQUEST')
    expect(result.current?.modelStream?.errorText).toBe('provider exploded')
    emitRealtime(sockets, realtime(6, '-after-error'))
    await waitFor(() =>
      expect(result.current?.modelStream?.text).toBe('frozen text'),
    )

    // 持久化 result Entry 到达：Entry 才是 transcript 的事实来源；overlay 消失。
    rerender({
      activeAssistantOutput: {
        ...activeAssistantOutput(),
        status: 'SUCCEEDED',
        contents: [{ type: 'text', text: 'x' }],
        resultEntryId: 'e-9',
      },
    })
    await waitFor(() => expect(result.current?.modelStream).toBeNull())
  })

  it('deduplicates exact TOOL_PARTIAL redelivery by eventId and resets seen eventIds on attempt change', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const active = toolInvocation()
    const { result, rerender, sockets } = renderRealtime(client, { invocations: [active] })
    sockets.openLatest()

    // 完全相同的 realtime notification 重投递不能追加两次。
    emitRealtime(sockets, toolPartial('one'))
    await waitFor(() => expect(result.current?.toolStreams.get('96')?.text).toBe('one'))
    emitRealtime(sockets, toolPartial('one'))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('one'),
    )
    // 不同的块仍然会追加。
    emitRealtime(sockets, toolPartial('two'))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('onetwo'),
    )

    // attempt 变化会重置已见 eventId 范围：旧 attempt 事件的重投递被忽略，
    // 而新 attempt 上的事件是新块。
    rerender({ invocations: [{ ...active, attempt: 2 }] })
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.attempt).toBe(2),
    )
    emitRealtime(sockets, toolPartial('one', '96', 1))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe(''),
    )
    emitRealtime(sockets, toolPartial('one', '96', 2))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('one'),
    )
  })

  it('evicts only the oldest TOOL_PARTIAL eventId at the capacity boundary (FIFO)', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const active = toolInvocation()
    const { result, sockets } = renderRealtime(client, { invocations: [active] })
    sockets.openLatest()

    // 256 个不同 eventId 恰好填满已见集合；第 257 个只淘汰最旧的一个。
    for (let i = 0; i < 257; i++) {
      emitRealtime(sockets, toolPartial(`chunk-${i}`))
    }
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toContain('chunk-256'),
    )
    const textAfterFill = result.current?.toolStreams.get('96')?.text
    expect(textAfterFill?.length ?? 0).toBeGreaterThan(0)

    // 最近事件（同一 eventId）的重新投递必须被去重。整体 clear() 会忘记
    // 一切并再次追加；FIFO 保留最近 N 个 eventId。
    emitRealtime(sockets, toolPartial('chunk-256'))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe(textAfterFill),
    )

    // 最旧的 eventId 已被淘汰：它的重投递再次成为新块（有界内存，
    // 只有最近 N 个受保护）。
    emitRealtime(sockets, toolPartial('chunk-0'))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe(`${textAfterFill}chunk-0`),
    )
  })

  it('appends same-millisecond identical-payload partials by eventId and ignores non-canonical eventIds', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const active = toolInvocation()
    const { result, sockets } = renderRealtime(client, { invocations: [active] })
    sockets.openLatest()

    // 同一 createdAt、同一 payload，但 eventId 不同：这是两条独立进度，必须各追加一次。
    emitRealtime(sockets, toolPartial('same', '96', 1, '11111111-1111-4111-8111-111111111111'))
    emitRealtime(sockets, toolPartial('same', '96', 1, '22222222-2222-4222-8222-222222222222'))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('samesame'),
    )

    // 同一 eventId 的事件重投递只追加一次。
    const redelivered = toolPartial(
      'same',
      '96',
      1,
      '33333333-3333-4333-8333-333333333333',
    )
    emitRealtime(sockets, redelivered)
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('samesamesame'),
    )
    emitRealtime(sockets, redelivered)
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('samesamesame'),
    )

    // 空 eventId 与非 canonical eventId 的 partial 一律被拒绝：只保留后续合法事件。
    emitRealtime(sockets, toolPartial('bad', '96', 1, ''))
    emitRealtime(sockets, toolPartial('bad', '96', 1, 'not-a-uuid'))
    // 大写与混合大小写 UUID 亦被拒绝（只允许小写规范 canonical UUID）
    emitRealtime(sockets, toolPartial('bad-upper', '96', 1, '44444444-4444-4444-8444-44444444444A'))
    emitRealtime(sockets, toolPartial('bad-mixed', '96', 1, '44444444-4444-4444-8444-44444444444B'))
    emitRealtime(sockets, toolPartial('ok', '96', 1, '44444444-4444-4444-8444-444444444444'))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('samesamesameok'),
    )
  })

  it('restores the durable checkpoint and keeps one subscription across shared-connection reconnects', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidate = vi.spyOn(client, 'invalidateQueries')
    const restored = {
      ...activeAssistantOutput(),
      sequence: '2',
      contents: [
        { type: 'text' as const, text: 'safe' },
        { type: 'thinking' as const, text: 'plan' },
      ],
    }
    const { result, sockets } = renderRealtime(client, { activeAssistantOutput: restored })
    const first = sockets.openLatest()

    await waitFor(() =>
      expect(result.current?.modelStream).toMatchObject({ text: 'safe', thinking: 'plan', sequence: 2 }),
    )

    // 断线重连由共享 Connection 负责：hook 不重建订阅，每个新 socket 上
    // 仍只有一条 subscribe（manager 重发）；重连后的 subscribed ack 触发
    // snapshot 对账，关闭断线窗口。
    for (let attempt = 0; attempt < 2; attempt++) {
      sockets.latest?.fail()
      await waitFor(() => expect(sockets.channels.length).toBe(attempt + 2), { timeout: 2000 })
      const next = sockets.openLatest()
      expect(next.sentMessages()).toEqual([{ type: 'subscribe', resource: threadResource }])
      act(() => next.emitServer({ type: 'subscribed', resource: threadResource, cursor: '0' }))
    }
    expect(first.sentMessages()).toEqual([{ type: 'subscribe', resource: threadResource }])
    // 重连 ACK 不回读；catch-up 由服务端推送。
    expect(invalidate).not.toHaveBeenCalled()
  })

  it('aggregates TOOL_PARTIAL overlays per invocation and clears when the invocation disappears with the durable result Entry', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const active = toolInvocation()
    const { result, rerender, sockets } = renderRealtime(client, { invocations: [active] })
    sockets.openLatest()

    emitRealtime(sockets, toolPartial('partial-one'))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('partial-one'),
    )
    emitRealtime(sockets, toolPartial('partial-two'))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('partial-onepartial-two'),
    )
    // 尚无持久化 result Entry 时的终态 result：overlay 被终态
    // 投影（text/error/attachments）取代，而不是被删除。
    rerender({
      invocations: [
        {
          ...active,
          result: {
            toolCallId: 'call-1',
            contents: [{ type: 'text', text: 'terminal answer' }],
            error: false,
            details: null,
          },
        },
      ],
    })
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('terminal answer'),
    )
    expect(result.current?.toolStreams.get('96')?.error).toBe(false)

    // invocation 仍在 snapshot（终态空结果）：终态投影继续保留 —— ToolResult
    // Entry 写入与 invocation 删除原子提交，只有 invocation 消失 overlay 才清除。
    rerender({
      invocations: [{ ...active, result: { contents: [] } }],
    })
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe(''),
    )

    // 持久 ToolResult Entry 落地：invocation 随同一事务从 snapshot 消失，overlay 清除。
    rerender({ invocations: [] })
    await waitFor(() => expect(result.current?.toolStreams.size).toBe(0))
  })


  it('ignores TOOL_PARTIAL after the terminal projection and for unknown/retry-attempt invocations', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const active = toolInvocation()
    const { result, rerender, sockets } = renderRealtime(client, { invocations: [active] })
    sockets.openLatest()

    emitRealtime(sockets, toolPartial('one'))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('one'),
    )

    // 终态 result 到达 snapshot：其投影取代 overlay。
    rerender({
      invocations: [
        {
          ...active,
          result: {
            toolCallId: 'call-1',
            contents: [{ type: 'text', text: 'terminal answer' }],
            error: false,
            details: null,
          },
        },
      ],
    })
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('terminal answer'),
    )

    // 迟到的 lossy realtime partial 绝不能追加到完整的终态投影上。
    emitRealtime(sockets, toolPartial('-late'))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('terminal answer'),
    )

    // 持久化 snapshot 中未知的 invocation 永不展示。
    emitRealtime(sockets, toolPartial('ghost', 'inv-ghost'))
    await waitFor(() =>
      expect(result.current?.toolStreams.has('inv-ghost')).toBe(false),
    )

    // snapshot 前移后，来自过期 retry attempt 的 partial 被忽略。
    rerender({ invocations: [{ ...active, attempt: 2 }] })
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.attempt).toBe(2),
    )
    emitRealtime(sockets, toolPartial('stale-attempt', '96', 1))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe(''),
    )
  })

  it('projects terminal error (error text) while the durable result Entry is pending', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const active = toolInvocation()
    const { result, rerender, sockets } = renderRealtime(client, { invocations: [active] })
    sockets.openLatest()

    emitRealtime(sockets, toolPartial('partial-one'))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('partial-one'),
    )

    // 无 result Entry 的 error 保持 error overlay 可见（绝不显示为 "done"）。
    rerender({ invocations: [{ ...active, error: { message: 'boom' } }] })
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')).toMatchObject({
        error: true,
        errorText: 'boom',
      }),
    )
  })

  it('keeps the snapshot-seeded terminal tool overlay across the disabled -> ready transition', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    // 稳定引用：过渡 render 期间 reconcile effect 依赖不变，不会重新播种。
    const activeOutput = activeAssistantOutput()
    const noInvocations: ToolInvocationDTO[] = []
    const terminal = toolInvocation({
      result: {
        toolCallId: 'call-1',
        contents: [{ type: 'text', text: 'terminal answer' }],
        error: false,
        details: null,
      },
    })

    // disabled 期不订阅；首次 snapshot（终态 result）与 ready 同批到达：
    // reconcile effect 播种终态 tool overlay，随后订阅 state 尚为
    // null 的过渡 render 不得清空它（下一 render 依赖不变不会重新播种）。
    const { result, rerender, sockets } = renderRealtime(client, {
      enabled: false,
      activeAssistantOutput: activeOutput,
      invocations: noInvocations,
    })
    sockets.openLatest()
    expect(sockets.latest?.sentMessages() ?? []).toHaveLength(0)

    rerender({ enabled: true, activeAssistantOutput: activeOutput, invocations: [terminal] })
    // 订阅初始化完成（wire 上出现 subscribe）后，snapshot-seeded overlay 仍在。
    await waitFor(() =>
      expect(sockets.latest?.sentMessages()).toEqual([
        { type: 'subscribe', resource: threadResource },
      ]),
    )
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('terminal answer'),
    )
  })

  it('bounds the cached suffix and waits for a checkpoint covering the dropped range', async () => {
    vi.useFakeTimers()
    try {
      const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
      const invalidate = vi.spyOn(client, 'invalidateQueries')
      const { result, rerender, sockets } = renderRealtime(client, { activeAssistantOutput: activeAssistantOutput() })
      sockets.openLatest()

      emitRealtime(sockets, realtime(3, 'three'))
      for (let sequence = 4; sequence <= 300; sequence += 1) {
        emitRealtime(sockets, realtime(sequence, `-${sequence}`))
      }
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      // 大量 suffix 只保留有界窗口，绝不会为每个 delta 单独请求。
      expect(requestStreamCatchup).toHaveBeenCalledTimes(1)
      expect(result.current?.modelStream).toBeNull()

      // checkpoint3 只覆盖初始缺口，未覆盖被丢弃的更高水位：保留恢复状态。
      emitRealtime(sockets, checkpoint(3))
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(invalidate).toHaveBeenCalledTimes(1)
      rerender({
        activeAssistantOutput: {
          ...activeAssistantOutput(),
          sequence: '3',
          contents: [{ type: 'text', text: 'base' }],
        },
      })
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(result.current?.modelStream?.text).toBe('base')

      // 下一周期 checkpoint 覆盖全部已观察水位后完成追帧。
      emitRealtime(sockets, checkpoint(300))
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(invalidate).toHaveBeenCalledTimes(2)
      rerender({
        activeAssistantOutput: {
          ...activeAssistantOutput(),
          sequence: '300',
          contents: [{ type: 'text', text: 'complete' }],
        },
      })
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(result.current?.modelStream?.text).toBe('complete')
      expect(requestStreamCatchup).toHaveBeenCalledTimes(1)
    } finally {
      vi.useRealTimers()
    }
  })

  it('accepts a buffered suffix at exactly 512 KiB counted as UTF-8 bytes', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidate = vi.spyOn(client, 'invalidateQueries')
    const { result, rerender, sockets } = renderRealtime(client, {
      activeAssistantOutput: activeAssistantOutputAt(2, 'ab'),
    })
    sockets.openLatest()

    // 131072 个 emoji = 512 KiB UTF-8，但只有 262144 个 UTF-16 code unit：
    // 恰好等于预算时必须保留，不能被 UTF-16 计数误判。
    const exact = '😀'.repeat(MODEL_GAP_BUFFER_BYTES / 4)
    emitRealtime(sockets, realtime(4, exact))
    await waitFor(() => expect(requestStreamCatchup).toHaveBeenCalledTimes(1))

    emitRealtime(sockets, checkpoint(3))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(1))
    rerender({ activeAssistantOutput: activeAssistantOutputAt(3, 'abc') })
    await waitFor(() => expect(result.current?.modelStream?.sequence).toBe(4))
    expect(result.current?.modelStream?.text).toBe(`abc${exact}`)
  })

  it('rejects the suffix when UTF-8 bytes exceed the 512 KiB boundary', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidate = vi.spyOn(client, 'invalidateQueries')
    const { result, rerender, sockets } = renderRealtime(client, {
      activeAssistantOutput: activeAssistantOutputAt(2, 'ab'),
    })
    sockets.openLatest()

    // ASCII 部分 + 一个 emoji 恰好 512 KiB UTF-8；再追加 1 字节即超限。
    const exact = `${'a'.repeat(MODEL_GAP_BUFFER_BYTES - 4)}😀`
    emitRealtime(sockets, realtime(4, exact))
    emitRealtime(sockets, realtime(5, 'x'))
    await waitFor(() => expect(requestStreamCatchup).toHaveBeenCalledTimes(1))

    emitRealtime(sockets, checkpoint(3))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(1))
    rerender({ activeAssistantOutput: activeAssistantOutputAt(3, 'abc') })
    // 超限后 suffix 已丢弃：只显示 checkpoint 基线，不拼接任何缓存片段。
    await waitFor(() => expect(result.current?.modelStream?.sequence).toBe(3))
    expect(result.current?.modelStream?.text).toBe('abc')
  })

  it('keeps the 256-delta suffix limit after switching to byte accounting', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidate = vi.spyOn(client, 'invalidateQueries')
    const { result, rerender, sockets } = renderRealtime(client, {
      activeAssistantOutput: activeAssistantOutputAt(2, 'ab'),
    })
    sockets.openLatest()

    // 257 条小 delta：第 257 条必须触发 overflow，即使字节数远低于预算。
    for (let sequence = 4; sequence <= 260; sequence += 1) {
      emitRealtime(sockets, realtime(sequence, `-${sequence}`))
    }
    await waitFor(() => expect(requestStreamCatchup).toHaveBeenCalledTimes(1))

    emitRealtime(sockets, checkpoint(3))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(1))
    rerender({ activeAssistantOutput: activeAssistantOutputAt(3, 'abc') })
    await waitFor(() => expect(result.current?.modelStream?.sequence).toBe(3))
    expect(result.current?.modelStream?.text).toBe('abc')
  })

  it('releases checkpoint refresh in-flight after settle without a rerender', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidate = vi.spyOn(client, 'invalidateQueries')
    const { result, sockets } = renderRealtime(client, {
      activeAssistantOutput: activeAssistantOutputAt(2, 'ab'),
    })
    sockets.openLatest()

    emitRealtime(sockets, realtime(5, 'five'))
    await waitFor(() => expect(requestStreamCatchup).toHaveBeenCalledTimes(1))
    emitRealtime(sockets, checkpoint(4))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(1))

    // 回读返回与原 snapshot 完全相同（结构共享）：没有 props 变化，effect 不会重跑。
    // promise settled 后必须释放 in-flight，下一 checkpoint 仍能再次回读。
    await act(async () => {
      await sleep(0)
    })
    expect(invalidate).toHaveBeenCalledTimes(1)
    emitRealtime(sockets, checkpoint(6))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(2))
    expect(result.current?.modelStream?.text).toBe('ab')
  })

  it('allows the same checkpoint watermark to refresh again after a rejected refetch', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidate = vi
      .spyOn(client, 'invalidateQueries')
      .mockRejectedValueOnce(new Error('snapshot unavailable'))
    const { result, sockets } = renderRealtime(client, {
      activeAssistantOutput: activeAssistantOutputAt(2, 'ab'),
    })
    sockets.openLatest()

    emitRealtime(sockets, realtime(5, 'five'))
    await waitFor(() => expect(requestStreamCatchup).toHaveBeenCalledTimes(1))
    emitRealtime(sockets, checkpoint(4))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(1))

    // 失败不能变成 unhandled rejection，也不能自动 poll/退避/重试。
    await act(async () => {
      await sleep(600)
    })
    expect(invalidate).toHaveBeenCalledTimes(1)

    // 失败的水位不能记为成功：同一 sequence 的下一 checkpoint 事件仍可回读。
    emitRealtime(sockets, checkpoint(4))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(2))
    expect(result.current?.modelStream?.text).toBe('ab')
  })

  it('re-refreshes the same checkpoint watermark after settle without a rerender', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidate = vi.spyOn(client, 'invalidateQueries')
    const { result, sockets } = renderRealtime(client, {
      activeAssistantOutput: activeAssistantOutputAt(2, 'ab'),
    })
    sockets.openLatest()

    emitRealtime(sockets, realtime(5, 'five'))
    await waitFor(() => expect(requestStreamCatchup).toHaveBeenCalledTimes(1))
    emitRealtime(sockets, checkpoint(4))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(1))

    // snapshot 回读返回同一 reference/旧数据且没有 rerender：上一 promise settled
    // 后，同一 sequence 的周期 checkpoint 事件仍必须再次触发回读。
    await act(async () => {
      await sleep(0)
    })
    emitRealtime(sockets, checkpoint(4))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(2))
    expect(result.current?.modelStream?.text).toBe('ab')
  })

  it('ignores checkpoints at or behind a contiguous overlay and refreshes only when ahead', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidate = vi.spyOn(client, 'invalidateQueries')
    const { result, sockets } = renderRealtime(client, { activeAssistantOutput: activeAssistantOutput() })
    sockets.openLatest()

    // 纯 delta 连续流到 seq3，没有缺口。
    emitRealtime(sockets, realtime(1, 'a'))
    emitRealtime(sockets, realtime(2, 'b'))
    emitRealtime(sockets, realtime(3, 'c'))
    await waitFor(() => expect(result.current?.modelStream?.text).toBe('abc'))

    // 周期 checkpoint 等于/落后已显示水位：无需创建 recovery，也无需回读。
    emitRealtime(sockets, checkpoint(3))
    emitRealtime(sockets, checkpoint(2))
    await act(async () => {
      await sleep(20)
    })
    expect(invalidate).not.toHaveBeenCalled()
    expect(requestStreamCatchup).not.toHaveBeenCalled()

    // durable checkpoint 超过已显示 overlay：需要一次回读。
    emitRealtime(sockets, checkpoint(4))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(1))
  })

  it('coalesces checkpoints while one refresh is in flight and does not auto refresh after settle', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const pendingRefresh = deferredVoid()
    const invalidate = vi
      .spyOn(client, 'invalidateQueries')
      .mockImplementationOnce(() => pendingRefresh.promise)
    const { result, sockets } = renderRealtime(client, {
      activeAssistantOutput: activeAssistantOutputAt(2, 'ab'),
    })
    sockets.openLatest()

    emitRealtime(sockets, realtime(5, 'five'))
    await waitFor(() => expect(requestStreamCatchup).toHaveBeenCalledTimes(1))
    emitRealtime(sockets, checkpoint(4))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(1))

    // 在途期间的多个 checkpoint 只更新水位，不得启动第二次回读。
    emitRealtime(sockets, checkpoint(5))
    emitRealtime(sockets, checkpoint(6))
    await act(async () => {
      await sleep(0)
    })
    expect(invalidate).toHaveBeenCalledTimes(1)

    pendingRefresh.resolve()
    await act(async () => {
      await sleep(50)
    })
    // settle 只释放 in-flight，不自动轮询。
    expect(invalidate).toHaveBeenCalledTimes(1)

    emitRealtime(sockets, checkpoint(7))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(2))
    expect(result.current?.modelStream?.text).toBe('ab')
  })

  it('does not let an old attempt refresh settlement clear a newer attempt refresh', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const firstRefresh = deferredVoid()
    const secondRefresh = deferredVoid()
    const invalidate = vi
      .spyOn(client, 'invalidateQueries')
      .mockImplementationOnce(() => firstRefresh.promise)
      .mockImplementationOnce(() => secondRefresh.promise)
    const { result, rerender, sockets } = renderRealtime(client, {
      activeAssistantOutput: activeAssistantOutputAt(2, 'ab'),
    })
    sockets.openLatest()

    emitRealtime(sockets, realtime(5, 'five', THREAD_ID, '93', 1))
    await waitFor(() => expect(requestStreamCatchup).toHaveBeenCalledTimes(1))
    emitRealtime(sockets, checkpoint(4, THREAD_ID, '93', 1))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(1))

    // attempt 2 建立新的 recovery 与在途回读。
    rerender({ activeAssistantOutput: activeAssistantOutputAt(2, 'ab', 2) })
    await waitFor(() => expect(result.current?.modelStream?.attempt).toBe(2))
    emitRealtime(sockets, realtime(5, 'five', THREAD_ID, '93', 2))
    emitRealtime(sockets, checkpoint(4, THREAD_ID, '93', 2))
    await act(async () => {
      await sleep(0)
    })
    // attempt 2 的同 query 读取先排在 attempt 1 在途读取之后，不并发取消旧请求。
    expect(invalidate).toHaveBeenCalledTimes(1)

    firstRefresh.resolve()
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(2))
    // 旧 attempt 的 promise 完成不得释放新 attempt 的 in-flight。
    await act(async () => {
      await sleep(20)
    })
    emitRealtime(sockets, checkpoint(6, THREAD_ID, '93', 2))
    await act(async () => {
      await sleep(0)
    })
    expect(invalidate).toHaveBeenCalledTimes(2)

    secondRefresh.resolve()
    await act(async () => {
      await sleep(20)
    })
    emitRealtime(sockets, checkpoint(7, THREAD_ID, '93', 2))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(3))
  })

  it('does not let an old thread refresh settlement clear a newer thread refresh', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const firstRefresh = deferredVoid()
    const secondRefresh = deferredVoid()
    const invalidate = vi
      .spyOn(client, 'invalidateQueries')
      .mockImplementationOnce(() => firstRefresh.promise)
      .mockImplementationOnce(() => secondRefresh.promise)
    const { result, rerender, sockets } = renderRealtime(client, {
      activeAssistantOutput: activeAssistantOutputAt(2, 'ab'),
    })
    sockets.openLatest()

    emitRealtime(sockets, realtime(5, 'five'))
    await waitFor(() => expect(requestStreamCatchup).toHaveBeenCalledTimes(1))
    emitRealtime(sockets, checkpoint(4))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(1))

    // 切到另一个 Thread，建立新的 recovery 与在途回读。
    rerender({
      threadId: THREAD_B_ID,
      activeAssistantOutput: activeAssistantOutputAt(2, 'ab', 1, '93'),
    })
    await waitFor(() => expect(result.current?.modelStream?.threadId).toBe(THREAD_B_ID))
    emitRealtime(
      sockets,
      realtime(5, 'five', THREAD_B_ID, '93', 1),
      THREAD_B_ID,
    )
    emitRealtime(
      sockets,
      checkpoint(4, THREAD_B_ID, '93', 1),
      THREAD_B_ID,
    )
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(2))

    // 旧 Thread 的 promise 完成不得释放新 Thread 的 in-flight。
    firstRefresh.resolve()
    await act(async () => {
      await sleep(20)
    })
    emitRealtime(
      sockets,
      checkpoint(6, THREAD_B_ID, '93', 1),
      THREAD_B_ID,
    )
    await act(async () => {
      await sleep(0)
    })
    expect(invalidate).toHaveBeenCalledTimes(2)

    secondRefresh.resolve()
    await act(async () => {
      await sleep(20)
    })
    emitRealtime(
      sockets,
      checkpoint(7, THREAD_B_ID, '93', 1),
      THREAD_B_ID,
    )
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(3))
  })

  it('keeps the displayed suffix when the post-checkpoint snapshot is still behind it', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidate = vi.spyOn(client, 'invalidateQueries')
    const { result, rerender, sockets } = renderRealtime(client, { activeAssistantOutput: activeAssistantOutput() })
    sockets.openLatest()

    rerender({
      activeAssistantOutput: {
        ...activeAssistantOutput(),
        sequence: '5',
        contents: [{ type: 'text', text: 'safe' }],
      },
    })
    await waitFor(() => expect(result.current?.modelStream?.text).toBe('safe'))
    emitRealtime(sockets, realtime(6, '-six'))
    emitRealtime(sockets, realtime(7, '-seven'))
    await waitFor(() =>
      expect(result.current?.modelStream?.text).toBe('safe-six-seven'),
    )

    // seq9 暴露 seq8 缺口并请求 catchup；checkpoint8 覆盖缺口。
    emitRealtime(sockets, realtime(9, 'nine'))
    await waitFor(() => expect(requestStreamCatchup).toHaveBeenCalledTimes(1))
    emitRealtime(sockets, checkpoint(8))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(1))

    // 回读到的 snapshot 仍停在 seq5：保留已显示 seq7，绝不回退或丢字。
    rerender({
      activeAssistantOutput: {
        ...activeAssistantOutput(),
        sequence: '5',
        contents: [{ type: 'text', text: 'safe' }],
      },
    })
    await waitFor(() =>
      expect(result.current?.modelStream?.text).toBe('safe-six-seven'),
    )

    // 下一周期 checkpoint8 + 新 snapshot 追平后，缓存 seq9 才按序拼接。
    emitRealtime(sockets, checkpoint(8))
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(2))
    rerender({
      activeAssistantOutput: {
        ...activeAssistantOutput(),
        sequence: '8',
        contents: [{ type: 'text', text: 'safe-six-seven-eight' }],
      },
    })
    await waitFor(() =>
      expect(result.current?.modelStream?.text).toBe('safe-six-seven-eightnine'),
    )
  })

  it('clears the gap through the terminal projection path when a durable result arrives', async () => {
    vi.useFakeTimers()
    const reconcile = vi.spyOn(streams, 'reconcileSnapshotStreams')
    try {
      const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
      const invalidate = vi.spyOn(client, 'invalidateQueries')
      const output = activeAssistantOutput('93', { turnStartEntryId: '91', requestHeadEntryId: '92' })
      const { result, rerender, sockets } = renderRealtime(client, { activeAssistantOutput: output })
      sockets.openLatest()
      const recovery = reconcile.mock.lastCall![0].modelRecoveryRef

      emitRealtime(sockets, realtime(3, 'missing'))
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(recovery.current?.firstGapSequence).toBe(3)
      expect(requestStreamCatchup).toHaveBeenCalledTimes(1)
      expect(invalidate).not.toHaveBeenCalled()
      rerender({
        activeAssistantOutput: {
          ...output,
          status: 'SUCCEEDED',
          sequence: '2',
          contents: [{ type: 'text', text: 'durable done' }],
        },
      })
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(result.current?.modelStream).toMatchObject({ text: 'durable done', status: 'done' })
      expect(recovery.current).toBeNull()
      emitRealtime(sockets, checkpoint(3))
      await act(async () => { await vi.advanceTimersByTimeAsync(0) })
      expect(invalidate).not.toHaveBeenCalled()
      expect(requestStreamCatchup).toHaveBeenCalledTimes(1)
      expect(result.current.modelStream).toMatchObject({ text: 'durable done', status: 'done' })
    } finally {
      reconcile.mockRestore()
      vi.useRealTimers()
    }
  })

  it('clears the gap when a terminal snapshot arrives without a pending recovery', async () => {
    vi.useFakeTimers()
    try {
      const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
      const invalidate = vi.spyOn(client, 'invalidateQueries')
      const { result, rerender, sockets } = renderRealtime(client, {
        activeAssistantOutput: activeAssistantOutput(),
      })
      sockets.openLatest()

      // gapRef 在非 streaming 分支置位：
      // 先有 gap delta（record gap），再让终态 snapshot 的 sequence 赶上
      // gap.sequence，走「gap != null 且 snapshot.sequence >= gap.sequence」清理。
      emitRealtime(sockets, realtime(3, 'missing'))
      await act(async () => {
        await vi.advanceTimersByTimeAsync(200)
      })
      // 终态 snapshot：sequence 3 的 terminal output。
      rerender({
        activeAssistantOutput: {
          ...activeAssistantOutput(),
          status: 'FAILED',
          sequence: '3',
          contents: [{ type: 'text', text: 'frozen' }],
          error: { code: 'TRANSIENT', message: 'boom' },
        },
      })
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(result.current?.modelStream).toMatchObject({
        text: 'frozen',
        status: 'error',
        errorText: 'boom',
      })
      // 后续 gap delta（同 invocation/attempt）不再触发恢复（gapRef 已清空）。
      const callsBefore = invalidate.mock.calls.length
      emitRealtime(sockets, realtime(4, 'late'))
      await act(async () => {
        await vi.advanceTimersByTimeAsync(200)
      })
      expect(invalidate.mock.calls.length).toBe(callsBefore)
    } finally {
      vi.useRealTimers()
    }
  })

  it('ignores realtime deltas whose snapshot does not match the delta invocation', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidate = vi.spyOn(client, 'invalidateQueries')
    const { result, sockets } = renderRealtime(client, {
      activeAssistantOutput: activeAssistantOutput('93'),
    })
    sockets.openLatest()

    // durable snapshot 的 invocationId 与 delta 不同（或 attempt 不同）：
    // 事件被整体拒绝，不产生 overlay，也不触发 gap 恢复。
    emitRealtime(sockets, realtime(1, 'foreign', THREAD_ID, '104'))
    emitRealtime(sockets, JSON.stringify({
      threadId: THREAD_ID, subjectKind: 'MODEL_INVOCATION', subjectId: '93', attempt: 2, sequence: 1,
      type: 'MODEL_DELTA', payload: { kind: 'TEXT_DELTA', text: 'other-attempt' }, createdAt: '2026-01-01T00:00:00Z',
    }))
    await waitFor(() => expect(result.current?.modelStream).toBeNull())
    // 没有 gap 记录 → 不触发任何 refetch 或 catchup。
    await sleep(300)
    expect(invalidate).not.toHaveBeenCalled()
    expect(requestStreamCatchup).not.toHaveBeenCalled()
  })

  it('ignores TOOL_PARTIAL events from other threads', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const active = toolInvocation()
    const { result, sockets } = renderRealtime(client, { invocations: [active] })
    sockets.openLatest()

    // 事件 threadId 与当前订阅 Thread 不一致：不聚合、不报错。
    // 注意：snapshot seed 会先为同一 invocation 播种空 overlay（threadId 正确），
    // 因此断言的是「空 overlay 未被外来 partial 污染」。
    act(() =>
      sockets.latest!.emitServer({
        type: 'event',
        resource: resource(THREAD_B_ID),
        name: 'realtime',
        data: JSON.parse(toolPartial('x', '96', 1)),
      }),
    )
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')).toMatchObject({
        threadId: THREAD_ID,
        text: '',
        error: false,
      }),
    )
    // 非法 JSON 的 realtime data：parseRealtimeToolPartial 返回 null → 直接忽略。
    act(() =>
      sockets.latest!.emitServer({
        type: 'event',
        resource: resource(THREAD_ID),
        name: 'realtime',
        data: { broken: true },
      }),
    )
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')).toMatchObject({
        text: '',
        error: false,
      }),
    )
  })

  it('reuses the same overlay object when the durable snapshot is re-seeded identically', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const { result, rerender, sockets } = renderRealtime(client, {
      activeAssistantOutput: activeAssistantOutput(),
    })
    sockets.openLatest()

    // 流式 overlay 带 toolCalls draft；再次渲染相同内容的 snapshot 时
    // sameModelStream/sameToolCallDrafts 命中，ref 对象保持稳定（无重渲染抖动）。
    emitRealtime(sockets, JSON.stringify({
      threadId: THREAD_ID, subjectKind: 'MODEL_INVOCATION', subjectId: '93', attempt: 1, sequence: 1,
      type: 'MODEL_DELTA', payload: { kind: 'TOOL_CALL_DELTA', index: 0, id: 'call-1', name: 'shell', argumentsJson: '{"cmd":"ls"}' }, createdAt: '2026-01-01T00:00:00Z',
    }))
    await waitFor(() =>
      expect(result.current?.modelStream?.toolCalls).toEqual([
        { index: 0, id: 'call-1', name: 'shell', argumentsJson: '{"cmd":"ls"}' },
      ]),
    )
    const before = result.current?.modelStream
    rerender({ activeAssistantOutput: { ...activeAssistantOutput(), sequence: '1' } })
    await waitFor(() => expect(result.current?.modelStream).toBe(before))
  })

  it('clears gap state and stops acting after subscription cleanup', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidate = vi.spyOn(client, 'invalidateQueries')
    const { result, rerender, sockets } = renderRealtime(client, { activeAssistantOutput: activeAssistantOutput() })
    sockets.openLatest()

    emitRealtime(sockets, realtime(3, 'missing'))
    await waitFor(() => expect(requestStreamCatchup).toHaveBeenCalledTimes(1))

    // 关闭订阅会清理恢复状态；此后到达的 checkpoint 不得再触发 snapshot 回读。
    rerender({ enabled: false })
    emitRealtime(sockets, checkpoint(3))
    await sleep(200)
    expect(invalidate).not.toHaveBeenCalled()
    expect(requestStreamCatchup).toHaveBeenCalledTimes(1)
    expect(result.current?.modelStream).toBeNull()
  })

  it('coalesces many sequential deltas before a single frame into one render with all text, thinking, and tool content', () => {
    let frameCallback: FrameRequestCallback | null = null
    const raf = vi.fn((cb: FrameRequestCallback) => {
      frameCallback = cb
      return 100
    })
    const caf = vi.fn()
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const toolInv = toolInvocation({ toolName: 'testTool', rendererKey: 'testTool' })
    const { result, sockets } = renderRealtime(client, {
      activeAssistantOutput: activeAssistantOutput(),
      invocations: [toolInv],
      schedulerOptions: { raf, caf },
    })
    sockets.openLatest()

    // 连续发送多个 deltas：text, thinking, tool partial
    emitRealtime(sockets, realtime(1, 'Hello '))
    emitRealtime(sockets, thinkingRealtime(2, 'Thinking part 1. '))
    emitRealtime(sockets, realtime(3, 'World!'))
    emitRealtime(sockets, thinkingRealtime(4, 'Thinking part 2.'))
    emitRealtime(sockets, toolPartial('tool output chunk 1', '96', 1))
    emitRealtime(sockets, toolPartial(' and chunk 2', '96', 1))

    // 帧触发前，React state 仍保持未发布状态，未进行中间字符级/碎片刷新
    expect(result.current.modelStream).toBeNull()
    expect(result.current.toolStreams.get('96')?.text).toBe('')
    expect(raf).toHaveBeenCalledTimes(1)

    // 触发单帧
    act(() => {
      frameCallback!(performance.now())
    })

    // 单次更新立即发布全部累积内容
    expect(result.current.modelStream?.sequence).toBe(4)
    expect(result.current.modelStream?.text).toBe('Hello World!')
    expect(result.current.modelStream?.thinking).toBe('Thinking part 1. Thinking part 2.')
    expect(result.current.toolStreams.get('96')?.text).toBe('tool output chunk 1 and chunk 2')
  })

  it('publishes huge single delta as a whole at the frame, and when done arrives before frame there is no delayed trickle', () => {
    let frameCallback: FrameRequestCallback | null = null
    const raf = vi.fn((cb: FrameRequestCallback) => {
      frameCallback = cb
      return 101
    })
    const caf = vi.fn()
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const { result, rerender, sockets } = renderRealtime(client, {
      activeAssistantOutput: activeAssistantOutput(),
      schedulerOptions: { raf, caf },
    })
    sockets.openLatest()

    const hugeText = 'A'.repeat(5000)
    emitRealtime(sockets, realtime(1, hugeText))
    expect(result.current.modelStream).toBeNull()

    // 帧到达时整块 5000 字符立即全量渲染，绝无逐字 trickle
    act(() => {
      frameCallback!(performance.now())
    })
    expect(result.current.modelStream?.text).toBe(hugeText)

    // 下一个 delta 调度新帧，但在帧触发前，权威快照已变为 COMPLETED
    emitRealtime(sockets, realtime(2, 'B'.repeat(100)))

    const doneInvocation: HarnessActiveAssistantOutputDTO = {
      ...activeAssistantOutput(),
      status: 'SUCCEEDED',
      contents: [{ type: 'text', text: 'Authoritative completed text' }],
    }
    rerender({ activeAssistantOutput: doneInvocation })

    // 快照对账立即生效权威终态
    expect(result.current.modelStream?.status).toBe('done')
    expect(result.current.modelStream?.text).toBe('Authoritative completed text')

    // 此时即使触发旧帧回调，也不会复活旧 delta 或产生 trickle 覆盖
    act(() => {
      if (frameCallback) {
        frameCallback(performance.now())
      }
    })
    expect(result.current.modelStream?.text).toBe('Authoritative completed text')
    expect(result.current.modelStream?.status).toBe('done')
  })

  it.each(['resync', 'version'])('publishes the original pending frame once after %s', signal => {
    const raf = vi.fn((_cb: FrameRequestCallback) => 102)
    const caf = vi.fn()
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidateSpy = vi.spyOn(client, 'invalidateQueries')
    const props = {
      version: '42', invocations: [], generationFailures: [],
      activeAssistantOutput: activeAssistantOutput('93', { turnStartEntryId: '91', requestHeadEntryId: '92' }),
      schedulerOptions: { raf, caf },
    }
    const published = vi.fn()
    const { result, sockets, rerender } = renderRealtime(client, props, state => {
      if (state.modelStream) published(state.modelStream)
    })
    const socket = sockets.openLatest()
    emitRealtime(sockets, realtime(1, 'streaming '))
    emitRealtime(sockets, realtime(2, 'text'))
    expect(raf).toHaveBeenCalledTimes(1)
    const frame = raf.mock.calls[0]![0]
    if (signal === 'resync') {
      act(() => socket.emitServer({ type: 'resync', resource: threadResource }))
    } else {
      rerender({ ...props, version: '43' })
    }
    expect(result.current.modelStream).toBeNull()
    expect(published).not.toHaveBeenCalled()
    expect(caf).not.toHaveBeenCalled()
    act(() => frame(performance.now()))
    expect(published).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ text: 'streaming text', sequence: 2 }))
    expect(raf).toHaveBeenCalledTimes(1)
    expect(invalidateSpy).not.toHaveBeenCalled()
  })

  it('does not rollback un-published latest ref when intermediate unrelated render repeats same snapshot', () => {
    let frameCallback: FrameRequestCallback | null = null
    const raf = vi.fn((cb: FrameRequestCallback) => {
      frameCallback = cb
      return 103
    })
    const caf = vi.fn()
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const initialInvocation = activeAssistantOutput()
    const { result, rerender, sockets } = renderRealtime(client, {
      activeAssistantOutput: initialInvocation,
      schedulerOptions: { raf, caf },
    })
    sockets.openLatest()

    // Delta 1 到达，处于 ref 累积中
    emitRealtime(sockets, realtime(1, 'accumulated content'))

    // 发生无关父组件重新渲染（传入相同的 snapshot 引用与内容）
    rerender({ activeAssistantOutput: { ...initialInvocation } })

    // 审查保证：未发布的最新 ref 不被 snapshot 的 seq 0 回退
    // 触发帧发布后，依然是最新的 'accumulated content'
    act(() => {
      if (frameCallback) {
        frameCallback(performance.now())
      }
    })
    expect(result.current.modelStream?.text).toBe('accumulated content')
    expect(result.current.modelStream?.sequence).toBe(1)
  })

  it('does not drop pending tool partial when model reaches terminal, and vice versa', () => {
    const raf = vi.fn((_cb: FrameRequestCallback) => 104)
    const caf = vi.fn()
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const toolInv = toolInvocation({ toolName: 'testTool', rendererKey: 'testTool' })
    const { result, rerender, sockets } = renderRealtime(client, {
      activeAssistantOutput: activeAssistantOutput(),
      invocations: [toolInv],
      schedulerOptions: { raf, caf },
    })
    sockets.openLatest()

    // Tool 发送 partial，进入 dirty 状态
    emitRealtime(sockets, toolPartial('tool partial data', '96', 1))

    // Model 到达终态快照，但 Tool 依然活跃
    const terminalModel: HarnessActiveAssistantOutputDTO = {
      ...activeAssistantOutput(),
      status: 'SUCCEEDED',
      contents: [{ type: 'text', text: 'Model done' }],
    }
    rerender({ activeAssistantOutput: terminalModel, invocations: [toolInv] })

    // 审查保证：Model 到达终态不能导致 Tool dirty partial 永久丢失！
    expect(result.current.modelStream?.status).toBe('done')
    expect(result.current.modelStream?.text).toBe('Model done')
    // Tool partial 被正确更新
    expect(result.current.toolStreams.get('96')?.text).toBe('tool partial data')
  })

  it('keeps the published tool stream map reference while overlays are unchanged', () => {
    // 下游 timeline/events 的 useMemo 与 selected 跟随 effect 依赖这个 Map：
    // 无关重渲染不得换引用，真实 partial 则必须产生新 Map 并更新内容。
    const raf = vi.fn((_cb: FrameRequestCallback) => 106)
    const caf = vi.fn()
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const toolInv = toolInvocation({ toolName: 'testTool', rendererKey: 'testTool' })
    const props = { activeAssistantOutput: activeAssistantOutput(), invocations: [toolInv] }
    const { result, rerender, sockets } = renderRealtime(client, {
      ...props,
      schedulerOptions: { raf, caf },
    })
    sockets.openLatest()

    // 未到帧的 partial 由 snapshot 对账立即发布。
    emitRealtime(sockets, toolPartial('first chunk', '96', 1))
    rerender({ ...props, invocations: [toolInv] })
    const published = result.current.toolStreams
    expect(published.get('96')?.text).toBe('first chunk')

    rerender({ ...props, invocations: [toolInv] })
    expect(result.current.toolStreams).toBe(published)

    emitRealtime(sockets, toolPartial('second chunk', '96', 1))
    rerender({ ...props, invocations: [toolInv] })
    expect(result.current.toolStreams).not.toBe(published)
    expect(result.current.toolStreams.get('96')?.text).toBe('first chunksecond chunk')
    // 已发布的旧 Map 不被原地修改。
    expect(published.get('96')?.text).toBe('first chunk')
  })

  it('cancels pending frame on thread change and unmount so future frame cannot resurrect state', () => {
    const raf = vi.fn((_cb: FrameRequestCallback) => 105)
    const caf = vi.fn()
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const { result, rerender, unmount, sockets } = renderRealtime(client, {
      activeAssistantOutput: activeAssistantOutput(),
      schedulerOptions: { raf, caf },
    })
    sockets.openLatest()

    emitRealtime(sockets, realtime(1, 'delta before thread switch'))
    expect(raf).toHaveBeenCalled()

    // 切换到新线程
    rerender({ threadId: THREAD_B_ID, activeAssistantOutput: activeAssistantOutput('105') })
    expect(caf).toHaveBeenCalled()
    expect(result.current.modelStream).toBeNull()

    // 再次发送 delta 并卸载组件
    emitRealtime(sockets, realtime(1, 'delta before unmount', THREAD_B_ID, '105'), THREAD_B_ID)
    caf.mockClear()
    unmount()
    expect(caf).toHaveBeenCalled()
  })

  it('handles process.output streaming with contiguous APPEND, duplicate/overlap dedup, and gap healing via SNAPSHOT', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const active = toolInvocation({
      toolName: 'shell',
      rendererKey: 'shell',
      argumentsJson: '{"command":"build.sh"}',
    })
    const { result, sockets } = renderRealtime(client, { invocations: [active] })
    sockets.openLatest()

    // 1. 连续 APPEND
    emitRealtime(sockets, toolProcessOutputPartial('chunk1\n', 'APPEND', 0, 7, 7))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('chunk1\n'),
    )

    // 2. 重复/重叠帧被忽略
    emitRealtime(sockets, toolProcessOutputPartial('chunk1\n', 'APPEND', 0, 7, 7))
    emitRealtime(sockets, toolProcessOutputPartial('unk1\n', 'APPEND', 2, 7, 7))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('chunk1\n'),
    )

    // 3. 连续下一个 APPEND
    emitRealtime(sockets, toolProcessOutputPartial('chunk2\n', 'APPEND', 7, 14, 14))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('chunk1\nchunk2\n'),
    )

    // 4. 出现缺口（startOffset 25 > 14）：不追加
    emitRealtime(sockets, toolProcessOutputPartial('chunk4\n', 'APPEND', 25, 32, 32))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('chunk1\nchunk2\n'),
    )

    // 5. SNAPSHOT 到达：修复缺口并替换为最新完整窗口
    emitRealtime(
      sockets,
      toolProcessOutputPartial('chunk1\nchunk2\nchunk3\nchunk4\n', 'SNAPSHOT', 0, 28, 28),
    )
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe(
        'chunk1\nchunk2\nchunk3\nchunk4\n',
      ),
    )
  })

  it('handles high-volume process.output chunks batching and keeps UI budget bounded', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const active = toolInvocation({
      toolName: 'shell',
      rendererKey: 'shell',
      argumentsJson: '{"command":"generate-lots-of-logs.sh"}',
    })
    const { result, sockets } = renderRealtime(client, { invocations: [active] })
    sockets.openLatest()

    // 连续发射 2200 行输出（超过 2000 行 UI 预算）
    let offset = 0
    for (let i = 0; i < 2200; i++) {
      const line = `log line ${i}\n`
      const len = line.length
      emitRealtime(
        sockets,
        toolProcessOutputPartial(line, 'APPEND', offset, offset + len, offset + len),
      )
      offset += len
    }

    await waitFor(() => {
      const stream = result.current?.toolStreams.get('96')
      expect(stream).toBeDefined()
      expect(stream?.text).toContain('log line 2199')
    })

    const stream = result.current?.toolStreams.get('96')
    expect(stream?.text.startsWith('... [output omitted] ...\n')).toBe(true)
    const lines = stream?.text.split('\n') ?? []
    // 1 marker line + 2000 content lines + 1 trailing empty string from split
    expect(lines.length).toBeLessThanOrEqual(2002)
    expect(lines[lines.length - 2]).toBe('log line 2199')
  })

  it('replaces transient process.output progress immediately when durable terminal result arrives and ignores late progress', async () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const active = toolInvocation({
      toolName: 'shell',
      rendererKey: 'shell',
      argumentsJson: '{"command":"test.sh"}',
    })
    const { result, rerender, sockets } = renderRealtime(client, { invocations: [active] })
    sockets.openLatest()

    emitRealtime(sockets, toolProcessOutputPartial('running step 1\n', 'APPEND', 0, 15, 15))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('running step 1\n'),
    )

    // 持久化终态到达：快照 result 成为权威
    const terminalInvocation: ToolInvocationDTO = {
      ...active,
      result: {
        toolCallId: 'call-1',
        contents: [{ type: 'text', text: 'durable completed result' }],
        error: false,
        details: {},
      },
    }
    rerender({ invocations: [terminalInvocation] })
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('durable completed result'),
    )

    // 终态后到达的迟到 partial 进度被严格忽略
    emitRealtime(sockets, toolProcessOutputPartial('late progress\n', 'APPEND', 15, 29, 29))
    await waitFor(() =>
      expect(result.current?.toolStreams.get('96')?.text).toBe('durable completed result'),
    )
  })
})

function toolProcessOutputPartial(
  text: string,
  mode: 'APPEND' | 'SNAPSHOT',
  startOffset: number,
  endOffset: number,
  observedBytes: number,
  invocationId = '96',
  attempt = 1,
) {
  return JSON.stringify({
    threadId: THREAD_ID,
    subjectKind: 'TOOL_INVOCATION',
    subjectId: invocationId,
    attempt,
    eventId: partialEventId(`${mode}:${startOffset}:${endOffset}:${observedBytes}:${text}`),
    type: 'TOOL_PARTIAL',
    payload: {
      toolCallId: 'call-1',
      contents: [{ type: 'text', text }],
      error: false,
      details: {
        kind: 'process.output',
        mode,
        startOffset,
        endOffset,
        observedBytes,
      },
    },
    createdAt: '2026-01-01T00:00:00Z',
  })
}

function realtime(
  sequence: number,
  text: string,
  threadId = THREAD_ID,
  invocationId = '93',
  attempt = 1,
) {
  return JSON.stringify({
    threadId, subjectKind: 'MODEL_INVOCATION', subjectId: invocationId, attempt, sequence,
    type: 'MODEL_DELTA', payload: { kind: 'TEXT_DELTA', text }, createdAt: '2026-01-01T00:00:00Z',
  })
}

function checkpoint(
  sequence: number,
  threadId = THREAD_ID,
  invocationId = '93',
  attempt = 1,
) {
  return JSON.stringify({
    threadId,
    subjectKind: 'MODEL_INVOCATION',
    subjectId: invocationId,
    attempt,
    sequence,
    type: 'MODEL_CHECKPOINT',
    createdAt: '2026-01-01T00:00:00Z',
  })
}

function thinkingRealtime(
  sequence: number,
  thinking: string,
  threadId = THREAD_ID,
  invocationId = '93',
  attempt = 1,
) {
  return JSON.stringify({
    threadId,
    subjectKind: 'MODEL_INVOCATION',
    subjectId: invocationId,
    attempt,
    sequence,
    type: 'MODEL_DELTA',
    payload: { kind: 'THINKING_DELTA', text: thinking },
    createdAt: '2026-01-01T00:00:00Z',
  })
}

function generationFailure(
  attempt = 1,
  generationId = '93',
  sequence = '2',
): HarnessGenerationFailureDTO {
  return {
    generationId,
    turnStartEntryId: 'entry-1',
    requestHeadEntryId: 'entry-1',
    attempt,
    sequence,
    text: 'partial',
    thinking: '',
    errorCode: 'TRANSIENT',
    errorMessage: 'failure',
    failedAt: 1767225600,
    retryAt: 1767225602,
  }
}

function toolPartial(
  text: string,
  invocationId = '96',
  attempt = 1,
  eventId = partialEventId(text),
) {
  return JSON.stringify({
    threadId: THREAD_ID, subjectKind: 'TOOL_INVOCATION', subjectId: invocationId, attempt,
    eventId,
    type: 'TOOL_PARTIAL', payload: { toolCallId: 'call-1', contents: [{ type: 'text', text }], error: null, details: null },
    createdAt: '2026-01-01T00:00:00Z',
  })
}

/**
 * 由 partial 内容确定性地派生 canonical UUID：同一内容反复构造出同一条事件（重投递语义），
 * 不同内容得到不同 eventId。需要精确控制 identity 的用例显式传入 eventId。
 */
function partialEventId(text: string): string {
  const hex = [0x811c9dc5, 0x01000193, 0x9e3779b9, 0x85ebca6b]
    .map((seed) => hash32(`${seed}:${text}`).toString(16).padStart(8, '0'))
    .join('')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20, 32)}`
}

function hash32(value: string): number {
  let hash = 0x811c9dc5
  for (let index = 0; index < value.length; index += 1) {
    hash ^= value.charCodeAt(index)
    hash = Math.imul(hash, 0x01000193) >>> 0
  }
  return hash >>> 0
}

/** 带已完成文本片段的公共输出夹具：sequence 是 canonical 十进制字符串。 */
function activeAssistantOutputAt(
  sequence: number,
  text: string,
  attempt = 1,
  generationId = '93',
): HarnessActiveAssistantOutputDTO {
  return activeAssistantOutput(generationId, {
    attempt,
    sequence: String(sequence),
    contents: [{ type: 'text', text }],
  })
}

function deferredVoid(): { promise: Promise<void>; resolve: () => void } {
  let resolve!: () => void
  const promise = new Promise<void>((done) => {
    resolve = done
  })
  return { promise, resolve }
}

/** 公共 active assistant output 夹具：默认是一个尚无输出的 RUNNING generation。 */
function activeAssistantOutput(
  generationId = '93',
  overrides: Partial<HarnessActiveAssistantOutputDTO> = {},
): HarnessActiveAssistantOutputDTO {
  return {
    generationId,
    turnStartEntryId: 'entry-1',
    requestHeadEntryId: 'entry-1',
    status: 'RUNNING',
    attempt: 1,
    sequence: '0',
    contents: [],
    error: null,
    resultEntryId: null,
    createdAt: 1767225600,
    updatedAt: 1767225600,
    ...overrides,
  }
}

function toolInvocation(overrides: Partial<ToolInvocationDTO> = {}): ToolInvocationDTO {
  return {
    id: '96',
    threadId: '97',
    turnStartEntryId: 'turn-1',
    assistantEntryId: 'entry-2',
    callIndex: 0,
    status: 'RUNNING',
    attempt: 1,
    toolCallId: 'call-1',
    queuedBehindToolCallId: null,
    toolName: 'web-search',
    rendererKey: 'web-search',
    environmentId: null,
    requiredEnvironmentId: null,
    waitingForEnvironment: false,
    requiredEnvironmentName: null,
    environmentWaitFreshnessAt: null,
    argumentsJson: '{}',
    approval: null,
    result: null,
    error: null,
    createdAt: 1767225600,
    updatedAt: 1767225600,
    ...overrides,
  }
}
