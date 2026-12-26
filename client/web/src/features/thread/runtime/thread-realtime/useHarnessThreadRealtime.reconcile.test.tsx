import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, renderHook } from '@testing-library/react'
import type { ReactNode } from 'react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApplicationEventProvider } from '@/platform/app-events'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import * as apiClient from '@/shared/api/client'
import type {
  HarnessActiveAssistantOutputDTO,
  HarnessGenerationFailureDTO,
  ToolInvocationDTO,
} from '@/shared/api/generated/contracts'

const reconcileSpy = vi.hoisted(() => vi.fn())

vi.mock('@/features/thread/runtime/thread-realtime/realtime-streams', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/features/thread/runtime/thread-realtime/realtime-streams')>()
  return {
    ...actual,
    reconcileSnapshotStreams: (...args: Parameters<typeof actual.reconcileSnapshotStreams>) => {
      reconcileSpy(...args)
      return actual.reconcileSnapshotStreams(...args)
    },
  }
})

import { useHarnessThreadRealtime } from '@/features/thread/runtime/thread-realtime/useHarnessThreadRealtime'
import type { RealtimeFrameSchedulerOptions } from '@/features/thread/runtime/thread-realtime/realtime-frame-scheduler'
import {
  reconcileSnapshotStreams,
  type RealtimeStreamContext,
} from '@/features/thread/runtime/thread-realtime/realtime-streams'
import { createRealtimeFrameScheduler } from '@/features/thread/runtime/thread-realtime/realtime-frame-scheduler'
import type { RealtimeModelStream } from '@/features/thread/runtime/thread-realtime/model-stream'
import type { RealtimeToolStream } from '@/features/thread/runtime/thread-realtime/tool-stream'
import type { ModelRecovery } from '@/features/thread/runtime/thread-realtime/model-recovery'

const THREAD_ID = '11111111-2222-4333-8444-555555555555'
const threadResource = { kind: 'thread', id: THREAD_ID } as const

function makeActiveOutput(
  overrides: Partial<HarnessActiveAssistantOutputDTO> = {},
): HarnessActiveAssistantOutputDTO {
  return {
    generationId: 'gen-1',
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

function makeInvocation(
  overrides: Partial<ToolInvocationDTO> = {},
): ToolInvocationDTO {
  return {
    id: 'inv-1',
    threadId: THREAD_ID,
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

interface Props {
  activeAssistantOutput: HarnessActiveAssistantOutputDTO | null
  invocations: ToolInvocationDTO[]
  generationFailures?: HarnessGenerationFailureDTO[]
  schedulerOptions?: Partial<RealtimeFrameSchedulerOptions>
}

describe('useHarnessThreadRealtime snapshot reconciliation efficiency & invariants', () => {
  const requestSpy = vi.spyOn(apiClient, 'request')

  beforeEach(() => {
    reconcileSpy.mockClear()
    requestSpy.mockReset()
    requestSpy.mockResolvedValue(undefined)
  })

  afterEach(() => {
    vi.clearAllMocks()
  })

  it('does not retrigger snapshot reconciliation on transient MODEL_DELTA or TOOL_PARTIAL rAF flushes', () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const sockets = new FakeApplicationEventChannelHarness()
    const frames: FrameRequestCallback[] = []
    let nextHandle = 1
    const raf = (cb: FrameRequestCallback) => {
      frames.push(cb)
      return nextHandle++
    }
    const caf = () => {}
    const flushFrame = () => {
      const pending = frames.splice(0)
      act(() => {
        for (const cb of pending) cb(performance.now())
      })
    }

    const activeOutput = makeActiveOutput()
    const invocations = [makeInvocation()]
    const failures: HarnessGenerationFailureDTO[] = []

    const { result, rerender } = renderHook(
      (props: Props) =>
        useHarnessThreadRealtime(
          THREAD_ID,
          true,
          '10',
          props.activeAssistantOutput,
          props.invocations,
          props.generationFailures ?? failures,
          props.schedulerOptions,
        ),
      {
        initialProps: {
          activeAssistantOutput: activeOutput,
          invocations,
          schedulerOptions: { raf, caf },
        },
        wrapper: ({ children }: { children: ReactNode }) => (
          <QueryClientProvider client={client}>
            <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
              {children}
            </ApplicationEventProvider>
          </QueryClientProvider>
        ),
      },
    )
    const socket = sockets.openLatest()
    expect(reconcileSpy).toHaveBeenCalledTimes(1)

    // Emit multiple transient MODEL_DELTA frames and flush each via rAF.
    for (let seq = 1; seq <= 4; seq += 1) {
      act(() => {
        socket.emitServer({
          type: 'event',
          resource: threadResource,
          name: 'realtime',
          data: {
            threadId: THREAD_ID,
            subjectKind: 'MODEL_INVOCATION',
            subjectId: 'gen-1',
            attempt: 1,
            sequence: seq,
            type: 'MODEL_DELTA',
            payload: { kind: 'TEXT_DELTA', text: `chunk-${seq} ` },
            createdAt: '2026-07-28T10:00:00Z',
          },
        })
      })
      flushFrame()
    }
    expect(result.current.modelStream?.text).toBe('chunk-1 chunk-2 chunk-3 chunk-4 ')
    expect(reconcileSpy).toHaveBeenCalledTimes(1)

    // Emit multiple transient TOOL_PARTIAL frames and flush each via rAF.
    for (let idx = 1; idx <= 3; idx += 1) {
      act(() => {
        socket.emitServer({
          type: 'event',
          resource: threadResource,
          name: 'realtime',
          data: {
            threadId: THREAD_ID,
            subjectKind: 'TOOL_INVOCATION',
            subjectId: 'inv-1',
            attempt: 1,
            eventId: `00000000-0000-4000-8000-00000000000${idx}`,
            type: 'TOOL_PARTIAL',
            payload: {
              toolCallId: 'call-1',
              contents: [{ type: 'text', text: `line-${idx}\n` }],
              error: null,
              details: null,
            },
            createdAt: '2026-07-28T10:00:01Z',
          },
        })
      })
      flushFrame()
    }
    expect(result.current.toolStreams.get('inv-1')?.text).toBe('line-1\nline-2\nline-3\n')
    expect(reconcileSpy).toHaveBeenCalledTimes(1)

    // Updating authoritative snapshot props triggers exactly one reconciliation and applies terminal state.
    const terminalOutput = makeActiveOutput({
      status: 'SUCCEEDED',
      sequence: '4',
      contents: [{ type: 'text', text: 'final authoritative text' }],
      resultEntryId: null,
    })
    rerender({
      activeAssistantOutput: terminalOutput,
      invocations,
      schedulerOptions: { raf, caf },
    })
    expect(reconcileSpy).toHaveBeenCalledTimes(2)
    expect(result.current.modelStream?.status).toBe('done')
    expect(result.current.modelStream?.text).toBe('final authoritative text')

    // Once the persisted assistant Entry lands (resultEntryId set), one more reconcile clears the overlay.
    rerender({
      activeAssistantOutput: { ...terminalOutput, resultEntryId: 'entry-1' },
      invocations,
      schedulerOptions: { raf, caf },
    })
    expect(reconcileSpy).toHaveBeenCalledTimes(3)
    expect(result.current.modelStream).toBeNull()
  })

  it('avoids cloning toolStreamsRef map when snapshot reconciliation produces no tool stream changes', () => {
    const scheduler = createRealtimeFrameScheduler({ raf: () => 1, caf: () => {} })
    const existingStream: RealtimeToolStream = {
      threadId: THREAD_ID,
      invocationId: 'inv-1',
      attempt: 1,
      toolCallId: 'call-1',
      text: 'streamed partial',
      error: false,
      createdAt: 1767225600,
    }
    const initialMap = new Map<string, RealtimeToolStream>([['inv-1', existingStream]])
    const iterSpy = vi.spyOn(initialMap, Symbol.iterator)

    const modelStreamRef = { current: null as RealtimeModelStream | null }
    const publishedModelStreamRef = { current: null as RealtimeModelStream | null }
    const toolStreamsRef = { current: initialMap }
    const publishedToolStreamsRef = { current: initialMap as ReadonlyMap<string, RealtimeToolStream> }
    const activeOutput = makeActiveOutput()
    const invocations = [makeInvocation()]
    const ctx: RealtimeStreamContext = {
      threadId: THREAD_ID,
      scheduler,
      modelStreamRef,
      publishedModelStreamRef,
      toolStreamsRef,
      publishedToolStreamsRef,
      snapshotModelStreamRef: { current: null },
      activeOutputRef: { current: activeOutput },
      toolInvocationsRef: { current: invocations },
      generationFailuresRef: { current: [] },
      modelRecoveryRef: { current: null as ModelRecovery | null },
      toolPartialSeenEventIdsRef: { current: new Map() },
      clearModelRecovery: () => {},
    } as RealtimeStreamContext
    const publishModelStream = vi.fn((next: RealtimeModelStream | null) => {
      publishedModelStreamRef.current = next
    })
    const publishToolStreams = vi.fn((next: ReadonlyMap<string, RealtimeToolStream>) => {
      publishedToolStreamsRef.current = next
    })

    reconcileSnapshotStreams(ctx, {
      activeAssistantOutput: activeOutput,
      toolInvocations: invocations,
      generationFailures: [],
      publishModelStream,
      publishToolStreams,
    })

    expect(toolStreamsRef.current).toBe(initialMap)
    expect(iterSpy).not.toHaveBeenCalled()
    expect(publishToolStreams).not.toHaveBeenCalled()

    // When the invocation settles with a terminal result, a new Map snapshot is produced and published.
    const terminalInvocation = makeInvocation({
      status: 'SUCCEEDED',
      result: {
        toolCallId: 'call-1',
        contents: [{ type: 'text', text: 'done' }],
        error: false,
        details: null,
      },
    })
    reconcileSnapshotStreams(ctx, {
      activeAssistantOutput: activeOutput,
      toolInvocations: [terminalInvocation],
      generationFailures: [],
      publishModelStream,
      publishToolStreams,
    })

    expect(toolStreamsRef.current).not.toBe(initialMap)
    expect(toolStreamsRef.current.get('inv-1')?.text).toBe('done')
    expect(publishToolStreams).toHaveBeenCalledTimes(1)
  })

  it('publishes pending rAF delta/partial immediately when an authoritative snapshot arrives before rAF fires', () => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const sockets = new FakeApplicationEventChannelHarness()
    const frames: FrameRequestCallback[] = []
    let nextHandle = 1
    const raf = vi.fn((cb: FrameRequestCallback) => {
      frames.push(cb)
      return nextHandle++
    })
    const caf = vi.fn()

    const initialOutput = makeActiveOutput()
    const invocation = makeInvocation()
    const { result, rerender } = renderHook(
      (props: Props) =>
        useHarnessThreadRealtime(
          THREAD_ID,
          true,
          '10',
          props.activeAssistantOutput,
          props.invocations,
          [],
          props.schedulerOptions,
        ),
      {
        initialProps: {
          activeAssistantOutput: initialOutput,
          invocations: [invocation],
          schedulerOptions: { raf, caf },
        },
        wrapper: ({ children }: { children: ReactNode }) => (
          <QueryClientProvider client={client}>
            <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
              {children}
            </ApplicationEventProvider>
          </QueryClientProvider>
        ),
      },
    )
    const socket = sockets.openLatest()

    // Queue pending rAF updates for both model and tool without firing rAF yet.
    act(() => {
      socket.emitServer({
        type: 'event',
        resource: threadResource,
        name: 'realtime',
        data: {
          threadId: THREAD_ID,
          subjectKind: 'MODEL_INVOCATION',
          subjectId: 'gen-1',
          attempt: 1,
          sequence: 1,
          type: 'MODEL_DELTA',
          payload: { kind: 'TEXT_DELTA', text: 'pending-delta' },
          createdAt: '2026-07-28T10:00:00Z',
        },
      })
      socket.emitServer({
        type: 'event',
        resource: threadResource,
        name: 'realtime',
        data: {
          threadId: THREAD_ID,
          subjectKind: 'TOOL_INVOCATION',
          subjectId: 'inv-1',
          attempt: 1,
          eventId: '00000000-0000-4000-8000-000000000099',
          type: 'TOOL_PARTIAL',
          payload: {
            toolCallId: 'call-1',
            contents: [{ type: 'text', text: 'pending-tool-output' }],
            error: null,
            details: null,
          },
          createdAt: '2026-07-28T10:00:01Z',
        },
      })
    })
    expect(result.current.modelStream).toBeNull()
    expect(result.current.toolStreams.get('inv-1')?.text).toBe('')

    // Snapshot arrives matching seq=1 and same RUNNING invocation BEFORE rAF fires:
    // both pending updates must be published synchronously without waiting for rAF.
    rerender({
      activeAssistantOutput: makeActiveOutput({
        sequence: '1',
        contents: [{ type: 'text', text: 'pending-delta' }],
      }),
      invocations: [makeInvocation()],
      schedulerOptions: { raf, caf },
    })
    expect(result.current.modelStream?.text).toBe('pending-delta')
    expect(result.current.toolStreams.get('inv-1')?.text).toBe('pending-tool-output')
    expect(caf).toHaveBeenCalled()
  })
})
