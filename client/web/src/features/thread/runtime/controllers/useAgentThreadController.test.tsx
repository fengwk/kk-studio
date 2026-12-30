import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, renderHook, waitFor } from '@testing-library/react'
import { Activity, type ReactNode } from 'react'
import { beforeEach, describe, expect, it, onTestFinished, vi } from 'vitest'
import { AccountContext } from '@/features/account/account-context'
import { useAgentThreadController } from '@/features/thread/runtime/controllers/useAgentThreadController'
import { useThreadDraftRecord } from '@/features/thread/runtime/thread-draft/useThreadDraftRecord'
import { retireStaleStopPending } from '@/features/thread/runtime/thread-draft/useThreadStopOperation'
import { useThreadProjection, type ThreadProjection } from '@/features/thread/runtime/useThreadProjection'
import {
  buildMessageBatchPlan,
  type CommandBatchPlan,
} from '@/features/thread/thread-commands-plan'
import { branchDraftFromThread, type BranchDraft } from '@/features/thread/thread-settings'
import {
  createAttachmentPart,
  createTextPart,
  partsToMessageContents,
  type ComposerPart,
} from '@/features/thread/composer/composer-parts'
import {
  applyStopReceipt,
  loadThreadDraft,
  restoreThreadDraftParts,
  saveThreadDraftParts,
  type DraftSaveOutcome,
  type StopReceiptMergeResult,
  type ThreadDraftRecord,
} from '@/features/thread/runtime/state/thread-draft-store'
import { loadPendingStop, pendingStopStorageKey } from '@/features/thread/runtime/state/pending-stop-sidecar'
import { canSubmitParts } from '@/features/thread/composer/attachment-uploads'
import { loadBoundPendingMessage, saveBoundPendingMessage } from '@/features/thread/runtime/state/pending-request-store'
import { openThreadDatabase, PENDING_STORE } from '@/features/thread/runtime/state/thread-database'
import { setLocale, translate as t } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import { draftText } from '@/test-support/composer-fixtures'

function useTestController(
  threadId: string,
  initialParts: ComposerPart[] = [],
  buildBatch: ((parts: ComposerPart[]) => CommandBatchPlan | null) | null = null,
  injectedProjection?: ThreadProjection,
) {
  const ownProjection = useThreadProjection(threadId)
  const projection = injectedProjection ?? ownProjection
  return useAgentThreadController(projection, initialParts, buildBatch)
}
import { ApplicationEventProvider } from '@/platform/app-events'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { agentService } from '@/shared/api/agent-service'
import { ApiError, executeFetch } from '@/shared/api/client'
import { bindPageAccount, releasePageAccount } from '@/shared/api/session-expiry'
import { harnessService } from '@/shared/api/harness-service'
import { createBuiltinExecution } from '@/shared/api/contracts/ai-runtime'
import type {
  AgentDTO,
  HarnessTurnReceiptDTO,
  HarnessBranchSettingsDTO,
  HarnessCancelledInputDTO,
  HarnessSessionEntryDTO,
  HarnessStoppedThreadReceiptDTO,
  HarnessThreadCompactResultDTO,
  HarnessThreadDTO,
  HarnessThreadSnapshotDTO,
  HarnessThreadStopResultDTO,
  ToolInvocationDTO,
} from '@/shared/api/generated/contracts'

/** 控制器 Thread id：资源订阅经严格 codec，必须是 canonical UUID。 */
const THREAD_ID = '286424977992236885'
const THREAD_ID_2 = '2863574239978263278'
const WIRE_HEAD_ID = '286424977992236886'
const WIRE_ACTIVE_CONTROL_ID = '3149849097982921147'
const ASSISTANT_AGENT_ID = '286424977992236888'
const MODEL_ID = '286424977992236889'

vi.mock('@/shared/api/agent-service', () => ({
  agentService: {
    listAgents: vi.fn(),
    listModels: vi.fn(),
    listProviders: vi.fn(),
  },
}))
vi.mock('@/shared/api/harness-service', () => ({
  harnessService: {
    getThreadSnapshot: vi.fn(),
    sendThreadTurn: vi.fn(),
    compactThread: vi.fn(),
    stopThread: vi.fn(),
    decideApproval: vi.fn(),
  },
}))
/**
 * 存储边界 mock 只用于确定性地控制 IndexedDB 事务时机与失败：默认透传真实实现，
 * 且每个用例开始前都会被重置回真实实现（见 resetDraftStoreToReal），因此它不会
 * 改变其余控制器用例观察到的草稿持久化行为。
 */
vi.mock('@/features/thread/runtime/state/thread-draft-store', async (importOriginal) => {
  const actual =
    await importOriginal<typeof import('@/features/thread/runtime/state/thread-draft-store')>()
  return {
    ...actual,
    applyStopReceipt: vi.fn(actual.applyStopReceipt),
    loadThreadDraft: vi.fn(actual.loadThreadDraft),
    restoreThreadDraftParts: vi.fn(actual.restoreThreadDraftParts),
    saveThreadDraftParts: vi.fn(actual.saveThreadDraftParts),
  }
})

const applyStopReceiptMock = vi.mocked(applyStopReceipt)
const loadThreadDraftMock = vi.mocked(loadThreadDraft)
const restoreThreadDraftPartsMock = vi.mocked(restoreThreadDraftParts)
const saveThreadDraftPartsMock = vi.mocked(saveThreadDraftParts)

function branchSettings(
  overrides: Partial<HarnessBranchSettingsDTO> = {},
): HarnessBranchSettingsDTO {
  return {
    agentId: ASSISTANT_AGENT_ID,
    agentName: 'assistant',
    driver: 'builtin',
    execution: createBuiltinExecution(MODEL_ID, 'default', 'MiniMax'),
    modelName: 'MiniMax',
    variant: 'default',
    ...overrides,
  }
}

function threadFixture(
  overrides: Partial<HarnessThreadDTO> & { yoloEnabled?: boolean } = {},
): HarnessThreadDTO {
  const { yoloEnabled = false, ...rest } = overrides
  return {
    /** Thread 名称（服务端权威必填非空）。 */
    name: 'thread-name',
    threadId: THREAD_ID,
    sessionId: 's1',
    headEntryId: '101',
    parentThreadId: null,
    rootThreadId: THREAD_ID, yoloEnabled,
    version: '0',
    status: 'IDLE',
    executionControl: 'RUNNABLE',
    branchSettings: branchSettings(),
    contextWindow: 128_000,
    createdAt: 0,
    updatedAt: 0,
    ...rest,
  }
}

function snapshotOf(
  currentThread: HarnessThreadDTO,
  extras: Partial<HarnessThreadSnapshotDTO> = {},
): HarnessThreadSnapshotDTO {
  return {
    jobs: [],
    activeControlId: '2863499179984473770',
    thread: currentThread,
    baseEntryId: null,
    entries: [],
    queuedCommands: [],
    activeAssistantOutput: null,
    toolInvocations: [],
    generationFailures: [],
    stopReceipts: [],
    unconfirmedExecutions: [],
    ...extras,
  }
}

function wireSnapshotOf(
  currentThread: HarnessThreadDTO,
  extras: Partial<HarnessThreadSnapshotDTO> = {},
): HarnessThreadSnapshotDTO {
  const wireThread = {
    ...currentThread,
    sessionId: '286424977992236887',
    headEntryId: WIRE_HEAD_ID,
    rootThreadId: THREAD_ID,
  }
  return {
    ...snapshotOf(wireThread, extras),
    thread: wireThread,
    entries: [{
      entryId: WIRE_HEAD_ID,
      sessionId: wireThread.sessionId,
      parentEntryId: null,
      entryType: 'ROOT',
      payload: {},
      createdAt: 0,
      usageCost: null,
    }],
  }
}

function acceptedResponse(currentThread = threadFixture()): HarnessTurnReceiptDTO {
  return {
    sessionId: currentThread.sessionId,
    threadId: currentThread.threadId,
    commandSequence: '1',
    controlId: '103',
  }
}

function toolInvocationFixture(overrides: Partial<ToolInvocationDTO> = {}): ToolInvocationDTO {
  return {
    id: 'tool-1',
    threadId: 'thread-1',
    turnStartEntryId: '103',
    assistantEntryId: 'a1',
    callIndex: 0,
    status: 'READY',
    attempt: 1,
    toolCallId: 'call-1',
    queuedBehindToolCallId: null,
    toolName: 'demo',
    rendererKey: 'demo',
    environmentId: null,
    requiredEnvironmentId: null,
    waitingForEnvironment: false,
    requiredEnvironmentName: null,
    environmentWaitFreshnessAt: null,
    argumentsJson: '{}',
    approval: {},
    result: null,
    error: null,
    createdAt: 0,
    updatedAt: 0,
    ...overrides,
  }
}

const assistantAgentEntry: AgentDTO = {
  id: ASSISTANT_AGENT_ID,
  name: 'assistant',
  driver: 'builtin',
  defaultModelId: 'minimax-model-id',
  variant: 'default',
  tools: [],
  skillIds: [], useProjectSkills: false, allowDelegation: false,
  subagentIds: [],
  launchArgs: [],
  sharedSpaceCount: 0,
  version: '0',
  createdAt: 0,
  updatedAt: 0,
}

let realtimeSockets: FakeApplicationEventChannelHarness

const TEST_USER_ID = 'u-test'
const TEST_ACCOUNT = {
  user: { id: TEST_USER_ID, username: 'tester', role: 'USER' as const, profile: {} },
  refresh: async () => {},
  signOut: async () => {},
}

function wrapper({ children }: { children: ReactNode }) {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  })
  return (
    <QueryClientProvider client={client}>
      <AccountContext.Provider value={TEST_ACCOUNT}>
        <ApplicationEventProvider url="ws://test/ws/client" channelFactory={realtimeSockets.factory}>
          {children}
        </ApplicationEventProvider>
      </AccountContext.Provider>
    </QueryClientProvider>
  )
}

function clientWrapper(client: QueryClient) {
  return function Wrapper({ children }: { children: ReactNode }) {
    return (
      <QueryClientProvider client={client}>
        <AccountContext.Provider value={TEST_ACCOUNT}>
          <ApplicationEventProvider url="ws://test/ws/client" channelFactory={realtimeSockets.factory}>
            {children}
          </ApplicationEventProvider>
        </AccountContext.Provider>
      </QueryClientProvider>
    )
  }
}

function buildBatchFor(
  currentThread: HarnessThreadDTO,
  _base: BranchDraft,
  draft: BranchDraft,
): (parts: ComposerPart[]) => CommandBatchPlan | null {
  return (parts) =>
    buildMessageBatchPlan({ thread: currentThread, draft, parts })
}

/** 可控 promise：用于确定性地让回执合并晚于重绑或用户编辑完成。 */
function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason?: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

function cancelledUserMessage(sequence: number, text: string): HarnessCancelledInputDTO {
  return {
    sequence: String(sequence),
    idempotencyKey: `idempotency-${sequence}`,
    type: 'USER_MESSAGE',
    payload: {
      message: { role: 'USER', contents: [{ type: 'text', text }] },
    },
  }
}

const WIRE_STOP_REQUEST_ID = '88888888-2222-4333-8444-555555555555'

function stopReceipt(
  forThreadId: string,
  stopRequestId: string,
  cancelledInputs: HarnessCancelledInputDTO[],
): HarnessStoppedThreadReceiptDTO {
  return {
    threadId: forThreadId,
    stopRequestId,
    stopBoundaryEntryId: '2577149261986026393',
    cancelledCommandCount: cancelledInputs.length,
    cancelledInputs,
  }
}

function recordOf(
  forThreadId: string,
  parts: ThreadDraftRecord['parts'],
  appliedStopRequestIds: string[] = [],
): ThreadDraftRecord {
  return { threadId: forThreadId, parts, appliedStopRequestIds }
}

/** 经快照补偿通道投递一条回执（走真实已有的回执应用入口）。 */
async function deliverReceipt(
  receipt: HarnessStoppedThreadReceiptDTO,
  forThreadId: string,
): Promise<void> {
  const socket = realtimeSockets.latest
  if (socket == null) {
    throw new Error('Thread snapshot socket is not available')
  }
  await act(async () => {
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValueOnce(
      wireSnapshotOf(threadFixture({ threadId: forThreadId, version: '1' }), { stopReceipts: [receipt] }),
    )
    socket.open()
    socket.emitServer({
      type: 'snapshot-ref',
      resource: { kind: 'thread', id: forThreadId },
      fingerprint: 'a'.repeat(64),
      version: '1',
    })
    await Promise.resolve()
  })
}

/** 需要显式触发快照重取的用例用同一个 client。 */
function testClient() {
  return new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  })
}

async function readDraftText(forThreadId: string): Promise<string> {
  return draftText((await loadThreadDraft(TEST_USER_ID, forThreadId))?.parts ?? [])
}

/** 让存储边界 mock 回到真实实现；只有显式覆盖的用例才模拟事务延迟或失败。 */
async function resetDraftStoreToReal() {
  const actual =
    await vi.importActual<typeof import('@/features/thread/runtime/state/thread-draft-store')>(
      '@/features/thread/runtime/state/thread-draft-store',
    )
  applyStopReceiptMock.mockReset().mockImplementation(actual.applyStopReceipt)
  loadThreadDraftMock.mockReset().mockImplementation(actual.loadThreadDraft)
  restoreThreadDraftPartsMock.mockReset().mockImplementation(actual.restoreThreadDraftParts)
  saveThreadDraftPartsMock.mockReset().mockImplementation(actual.saveThreadDraftParts)
}

/**
 * 控制器测试基座：两个 describe 共用同一份 mock 默认值与真实存储实现，
 * 每个用例都从干净、未被上一个用例覆盖的状态开始。
 */
async function resetControllerTestEnvironment() {
  vi.clearAllMocks()
  localStorage.clear()
  setLocale('en-US')
  await resetDraftStoreToReal()
  realtimeSockets = new FakeApplicationEventChannelHarness()
  vi.mocked(agentService.listAgents).mockResolvedValue([assistantAgentEntry])
  vi.mocked(agentService.listModels).mockResolvedValue([
      {
        id: 'minimax-model-id',
        providerName: 'minimax',
        type: 'MODEL',
        name: 'MiniMax',
        modelId: 'MiniMax',
        description: null,
        config: {
          limit: { context: 128000, output: 8192 },
          abilities: { tools: true, reasoning: false, midConversationSystemMessages: false, messageLevelEffort: false, inputModalities: ['TEXT'] },
          pricing: {
            base: { input: '0', output: '0', cacheRead: '0', cacheWrite: '0', cacheWriteByTtl: {}, reasoning: null },
            rules: [],
            changes: []
          },
          defaultVariant: 'default',
          variants: [{ id: 'default', promptCacheRetention: 'NONE' }],
        },
        version: '0',
        createdAt: 0,
        updatedAt: 0,
      },
  ])
  vi.mocked(harnessService.getThreadSnapshot).mockImplementation(async (threadId) =>
    snapshotOf(threadFixture({ threadId })))
  vi.mocked(harnessService.sendThreadTurn).mockResolvedValue(
    acceptedResponse(),
  )
  vi.mocked(harnessService.compactThread).mockResolvedValue({
    thread: threadFixture({ version: '1' }),
    controlId: '104',
    compactionStartEntryId: 't1',
    childThreadId: null,
  })
  vi.mocked(harnessService.stopThread).mockResolvedValue({
    status: 'STOPPED',
    thread: threadFixture(),
    stoppedThreads: [],
  } as HarnessThreadStopResultDTO)
  vi.mocked(harnessService.decideApproval).mockImplementation(
    async (_threadId, invocationId) => toolInvocationFixture({ id: invocationId }),
  )
}

describe('useAgentThreadController', () => {
  beforeEach(resetControllerTestEnvironment)

  it('restores the saved Thread draft when StrictMode replays the mount effect', async () => {
    // StrictMode 清理第一次读取后仍须重新读取，才能在刷新后恢复已保存的输入。
    await saveThreadDraftParts(TEST_USER_ID, THREAD_ID, [createTextPart('saved draft')], [])
    const { result } = renderHook(() => useTestController(THREAD_ID), {
      wrapper,
      reactStrictMode: true,
    })
    await waitFor(() => expect(draftText(result.current.draft)).toBe('saved draft'))
  })

  it('submits a turn with the snapshot cursor and selected model without owner or target fields', async () => {
    const currentThread = threadFixture({
      branchSettings: branchSettings({ agentName: 'assistant' }),
    })
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(snapshotOf(currentThread))

    const base = branchDraftFromThread(currentThread)
    const draft: BranchDraft = {
      ...base,
      execution: createBuiltinExecution(MODEL_ID, 'thinking', 'MiniMax'),
      yoloEnabled: true,
    }
    const { result } = renderHook(
      () =>
        useTestController(
          currentThread.threadId,
          [],
          buildBatchFor(currentThread, base, draft),
        ),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    act(() => result.current.setDraft([createTextPart('hello world')]))
    await act(async () => {
      await result.current.submitMessage()
    })

    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1))
    const calls = vi.mocked(harnessService.sendThreadTurn).mock.calls
    expect(calls[0]?.[0]).toBe(THREAD_ID)
    const batchArg = calls[0]?.[1]
    expect(batchArg).toBeDefined()
    if (batchArg == null) {
      return
    }
    expect(batchArg).toMatchObject({
      expectedHeadEntryId: '101',
      agentId: ASSISTANT_AGENT_ID,
      modelOverride: { type: 'BUILTIN', modelId: MODEL_ID, variant: 'thinking' },
      contents: [{ type: 'TEXT', text: 'hello world' }],
    })
    // 既有 Thread 的写入不携带产品 owner 或 target。
    expect(batchArg).not.toHaveProperty('owner')
    expect(batchArg).not.toHaveProperty('target')
    expect(batchArg).not.toHaveProperty('commands')
    const idempotencyKey = calls[0]?.[2]
    expect(idempotencyKey).toBeTruthy()
    expect(draftText(result.current.draft)).toBe('')
  })

  it('reports a 409 from send as threadStateChanged and invalidates the snapshot', async () => {
    vi.mocked(harnessService.sendThreadTurn).mockRejectedValueOnce(
      new ApiError('expected version mismatch', 409),
    )
    const currentThread = threadFixture()
    const base = branchDraftFromThread(currentThread)
    const draft = base
    const snapshotCallsBefore = vi.mocked(harnessService.getThreadSnapshot).mock.calls.length

    const { result } = renderHook(
      () =>
        useTestController(
          currentThread.threadId,
          [],
          buildBatchFor(currentThread, base, draft),
        ),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    act(() => result.current.setDraft([createTextPart('stale message')]))
    await act(async () => {
      await result.current.submitMessage()
    })

    await waitFor(() =>
      expect(result.current.conflict?.reason).toBe('CONFLICT'),
    )
    expect(result.current.conflict?.detail).toContain('expected version mismatch')
    // 失效 snapshot 查询，以重新拉取当前 version。
    await waitFor(() =>
      expect(vi.mocked(harnessService.getThreadSnapshot).mock.calls.length).toBeGreaterThan(
        snapshotCallsBefore,
      ),
    )
    // 失败的 draft 会被恢复，用户无需重新输入即可重试。
    expect(draftText(result.current.draft)).toBe('stale message')
  })

  it('checks slash mode before trimming a submitted path', async () => {
    const thread = threadFixture()
    const base = branchDraftFromThread(thread)
    const { result } = renderHook(
      () => useTestController(thread.threadId, [], buildBatchFor(thread, base, base)),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    const send = vi.mocked(harnessService.sendThreadTurn)
    const part = createTextPart('/tmp/a  ')
    const command = [part]
    act(() => result.current.setDraft(command))
    await act(() => result.current.submitMessage(command, command))
    expect(send).not.toHaveBeenCalled()

    const original = '  /tmp/a  '
    const parts = [{ ...part, text: original }]
    const request = expect.objectContaining({ contents: [{ type: 'TEXT', text: '/tmp/a' }] })
    send.mockRejectedValueOnce(new ApiError('rejected', 400))
    act(() => result.current.setDraft(parts))
    await act(() => result.current.submitMessage(parts, parts))
    expect(send).toHaveBeenCalledExactlyOnceWith(THREAD_ID, request, expect.any(String))
    expect(result.current.pendingMessage).toBeNull()
    expect(result.current.draft).toEqual(parts)
    expect(await readDraftText(THREAD_ID)).toBe(original)

    // 不改动恢复的草稿，直接重发；明确拒绝后的提交不是原请求的幂等重放。
    await act(() => result.current.submitMessage())
    expect(send).toHaveBeenCalledTimes(2)
    expect(send).toHaveBeenNthCalledWith(2, THREAD_ID, request, expect.any(String))
    expect(send.mock.calls[1]![2]).not.toBe(send.mock.calls[0]![2])
    expect(result.current.draft).toEqual([])
    expect(await readDraftText(THREAD_ID)).toBe('')
  })

  it('sends a pure USER_MESSAGE without cursor and never auto-retries a stale response', async () => {
    const currentThread = threadFixture()
    vi.mocked(harnessService.sendThreadTurn).mockRejectedValueOnce(
      new ApiError('stale', 409, 'conflict', undefined, 'TURN_HEAD_CHANGED'),
    )
    const base = branchDraftFromThread(currentThread)

    const { result } = renderHook(
      () => useTestController(currentThread.threadId, [], buildBatchFor(currentThread, base, base)),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    act(() => result.current.setDraft([createTextPart('cursorless')]))
    await act(async () => {
      await result.current.submitMessage()
    })

    expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1)
    const [sentThreadId, request, idempotencyKey] = vi.mocked(harnessService.sendThreadTurn).mock.calls[0]!
    expect(sentThreadId).toBe(THREAD_ID)
    expect(request).toMatchObject({
      expectedHeadEntryId: '101',
      agentId: ASSISTANT_AGENT_ID,
      contents: [{ type: 'TEXT', text: 'cursorless' }],
    })
    expect(idempotencyKey).toBeTruthy()
    expect(draftText(result.current.draft)).toBe('cursorless')
  })

  it('builds a turn submission with cursor, model selection, and an idempotency key', () => {
    const currentThread = threadFixture()
    const base = branchDraftFromThread(currentThread)
    const plan = buildMessageBatchPlan({
      thread: currentThread,
      draft: { ...base, execution: createBuiltinExecution(MODEL_ID, 'thinking', 'MiniMax') },
      parts: [createTextPart('hello')],
      createCommandId: () => 'turn-idempotency',
    })
    expect(plan.turnRequest).toEqual({
      expectedHeadEntryId: '101',
      agentId: ASSISTANT_AGENT_ID,
      modelOverride: { type: 'BUILTIN', modelId: MODEL_ID, variant: 'thinking' },
      contents: [{ type: 'TEXT', text: 'hello' }],
    })
    expect(plan.idempotencyKey).toBe('turn-idempotency')
  })

  it('restores the local-id draft, not the resolved payload, after a send failure with attachments', async () => {
    vi.mocked(harnessService.sendThreadTurn).mockRejectedValueOnce(
      new ApiError('network down', 0),
    )
    const currentThread = threadFixture()
    const base = branchDraftFromThread(currentThread)
    const draft = base

    const { result } = renderHook(
      () =>
        useTestController(
          currentThread.threadId,
          [],
          buildBatchFor(currentThread, base, draft),
        ),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    const localPart = createAttachmentPart('local-1', 'a.png')
    const resolvedPart = { ...localPart, tempReceiptId: '1' }
    const textPart = createTextPart('hello')
    act(() => result.current.setDraft([textPart, localPart]))
    await act(async () => {
      await result.current.submitMessage([textPart, resolvedPart], [textPart, localPart])
    })

    await waitFor(() => expect(result.current.actionError).toBeTruthy())
    // 恢复的是本地草稿（客户端 localId），而不是提交 payload 中的 tempReceiptId。
    expect(result.current.draft).toEqual([
      expect.objectContaining({ type: 'text', text: 'hello' }) as Record<string, string>,
      expect.objectContaining({ type: 'attachment', localId: 'local-1', filename: 'a.png' }) as Record<string, string>,
    ])
    expect((result.current.draft[1] as { tempReceiptId?: unknown }).tempReceiptId).toBeUndefined()
    const turnRequest = vi.mocked(harnessService.sendThreadTurn).mock.calls[0]?.[1]
    expect(turnRequest?.contents).toEqual([
      { type: 'TEXT', text: 'hello' },
      { type: 'TEMP_ATTACHMENT', receiptId: '1' },
    ])
    vi.mocked(harnessService.sendThreadTurn)
      .mockRejectedValueOnce(new Error('still unknown'))
      .mockResolvedValueOnce(acceptedResponse(currentThread))
    const recovered = result.current.draft
    await act(() => result.current.retryPendingMessage())
    expect(result.current.draft).toEqual(recovered)
    expect((await loadThreadDraft(TEST_USER_ID, THREAD_ID))?.parts).toEqual([textPart])
    await act(() => result.current.submitMessage([textPart, resolvedPart], recovered))
    expect(vi.mocked(harnessService.sendThreadTurn).mock.calls[2]?.[1]).toBe(turnRequest)
    expect(result.current.draft).toEqual([])
    expect((await loadThreadDraft(TEST_USER_ID, THREAD_ID))?.parts).toEqual([])
  })

  it('keeps a rejected attachment usable in its original panel', async () => {
    const thread = threadFixture()
    const base = branchDraftFromThread(thread)
    const { result } = renderHook(() => useTestController(THREAD_ID, [], buildBatchFor(thread, base, base)), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    const attachment = createAttachmentPart('local-1', 'a.png')
    act(() => result.current.setDraft([attachment]))
    vi.mocked(harnessService.sendThreadTurn).mockRejectedValueOnce(new ApiError('rejected', 400))
    await act(() => result.current.submitMessage([createAttachmentPart('local-1', 'a.png', '1')], [attachment]))
    expect(result.current.actionError).toBe('rejected')
    expect(result.current.draft).toEqual([attachment])
    expect((await loadThreadDraft(TEST_USER_ID, THREAD_ID))?.parts).toEqual([])
  })

  it.each(['attachment only', 'mixed text', 'edited'])('keeps temporary receipts out of the remounted editor: %s', async (scenario) => {
    const thread = threadFixture()
    const base = branchDraftFromThread(thread)
    const text = scenario === 'attachment only' ? [] : [createTextPart('original')]
    const attachment = createAttachmentPart('previous-panel', 'a.png')
    const key = 'interrupted-send'
    const request = {
      expectedHeadEntryId: thread.headEntryId,
      agentId: ASSISTANT_AGENT_ID,
      contents: partsToMessageContents([...text, createAttachmentPart('previous-panel', 'a.png', '1')]),
    }
    // 刷新时第一次请求在途：编辑区已清空，持久草稿仍归该请求所有。
    await saveThreadDraftParts(TEST_USER_ID, THREAD_ID, [], [], key)
    await saveBoundPendingMessage(TEST_USER_ID, THREAD_ID, {
      threadId: THREAD_ID, idempotencyKey: key, turnRequest: request, localDraft: [...text, attachment],
    })
    const { result } = renderHook(() => useTestController(THREAD_ID, [], buildBatchFor(thread, base, base)), { wrapper })
    await waitFor(() => expect(result.current.pendingMessage?.unknownOutcome).toBe(true))
    vi.mocked(harnessService.sendThreadTurn)
      .mockRejectedValueOnce(new Error('offline'))
      .mockRejectedValueOnce(new ApiError('attachment expired', 400))
    await act(() => result.current.retryPendingMessage())
    expect(result.current.draft).toEqual(text)
    expect(result.current.actionError).toBe('offline')
    expect(result.current.pendingMessage?.turnRequest).toEqual(request)
    expect(request.contents).toContainEqual({ type: 'TEMP_ATTACHMENT', receiptId: '1' })
    const expected = scenario === 'edited' ? [createTextPart('keep this edit')] : text
    if (scenario === 'edited') act(() => result.current.setDraft(expected))
    await act(() => result.current.retryPendingMessage())
    expect(harnessService.sendThreadTurn).toHaveBeenNthCalledWith(2, THREAD_ID, request, key)
    expect(result.current.pendingMessage).toBeNull()
    expect(result.current.actionError).toContain('attachment expired')
    expect(result.current.actionError).toContain(t('ai.runtime.action.reattachFiles'))
    expect(result.current.draft).toEqual(expected)
    expect((await loadThreadDraft(TEST_USER_ID, THREAD_ID))?.parts).toEqual(expected)
    expect(canSubmitParts([...result.current.draft, createTextPart('next')], [])).toBe(true)
  })

  it('reuses the same batch object when a retry carries identical content and draft', async () => {
    const currentThread = threadFixture()
    const base = branchDraftFromThread(currentThread)
    const draft = base
    vi.mocked(harnessService.sendThreadTurn)
      .mockRejectedValueOnce(new Error('queue full'))
      .mockResolvedValueOnce(acceptedResponse(currentThread))

    const { result } = renderHook(
      () =>
        useTestController(
          currentThread.threadId,
          [],
          buildBatchFor(currentThread, base, draft),
        ),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    act(() => result.current.setDraft([createTextPart('retry me')]))
    await act(async () => {
      await result.current.submitMessage()
    })
    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1))
    const firstBatch = vi.mocked(harnessService.sendThreadTurn).mock.calls[0]?.[1]
    expect(firstBatch).toBeDefined()
    expect(draftText(result.current.draft)).toBe('retry me')

    await act(async () => {
      await result.current.submitMessage()
    })
    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(2))
    const secondBatch = vi.mocked(harnessService.sendThreadTurn).mock.calls[1]?.[1]
    // 身份匹配：完全复用上一次提交的 batch 对象（逐字节相同）。
    expect(secondBatch).toBe(firstBatch)
  })

  it('retains the original write through uncertain responses until explicit rejection', async () => {
    const thread = threadFixture()
    const base = branchDraftFromThread(thread)
    const send = vi.mocked(harnessService.sendThreadTurn)
    for (const status of [401, 408, 429, 503, 409]) send.mockRejectedValueOnce(new ApiError('failed', status))
    const { result } = renderHook(() => useTestController(THREAD_ID, [], buildBatchFor(thread, base, base)), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    act(() => result.current.setDraft([createTextPart('retry after sign-in')]))
    await act(() => result.current.submitMessage())
    const first = send.mock.calls[0]!
    expect(first[2]).toBeTruthy()
    for (let retry = 1; retry <= 4; retry++) {
      expect((await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending).toMatchObject({
        turnRequest: first[1], idempotencyKey: first[2], unknownOutcome: true,
      })
      await act(() => result.current.retryPendingMessage())
      expect(send.mock.calls[retry]).toStrictEqual(first)
    }
    expect(result.current.pendingMessage).toBeNull()
    expect((await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending).toBeNull()
    expect(draftText(result.current.draft)).toBe('retry after sign-in')
  })

  it('an unsent local account-lock abort restores draft without action error or unknown-outcome retry marker', async () => {
    const thread = threadFixture()
    const base = branchDraftFromThread(thread)
    const fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)
    bindPageAccount(null)
    try {
      vi.mocked(harnessService.sendThreadTurn).mockImplementation(() =>
        executeFetch('/api/threads/test/turns', { method: 'POST', body: {} }))
      const { result } = renderHook(
        () => useTestController(THREAD_ID, [], buildBatchFor(thread, base, base)),
        { wrapper },
      )
      await waitFor(() => expect(result.current.disabled).toBe(false))
      act(() => result.current.setDraft([createTextPart('never sent')]))
      await act(async () => { await result.current.submitMessage() })

      expect(fetchMock).not.toHaveBeenCalled()
      expect(result.current.actionError).toBeNull()
      expect(result.current.pendingMessage).toBeNull()
      expect((await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending).toBeNull()
      expect(draftText(result.current.draft)).toBe('never sent')
    } finally {
      vi.unstubAllGlobals()
      releasePageAccount()
    }
  })

  it('an in-flight identity-change abort keeps idempotent retry recovery without raw abort error text', async () => {
    const thread = threadFixture()
    const base = branchDraftFromThread(thread)
    let releaseFetch!: (value: Response) => void
    const fetchMock = vi.fn(() => new Promise<Response>((resolve) => { releaseFetch = resolve }))
    vi.stubGlobal('fetch', fetchMock)
    bindPageAccount(TEST_USER_ID)
    try {
      vi.mocked(harnessService.sendThreadTurn).mockImplementation(() =>
        executeFetch('/api/threads/test/turns', { method: 'POST', body: {} }))
      const { result } = renderHook(
        () => useTestController(THREAD_ID, [], buildBatchFor(thread, base, base)),
        { wrapper },
      )
      await waitFor(() => expect(result.current.disabled).toBe(false))
      act(() => result.current.setDraft([createTextPart('in flight')]))
      let submit!: Promise<void>
      act(() => { submit = result.current.submitMessage() })
      await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(1))

      act(() => { bindPageAccount(null) })
      await act(async () => {
        releaseFetch(Response.json({ ok: true }))
        await submit
      })

      expect(result.current.actionError).toBeNull()
      expect(result.current.pendingMessage?.unknownOutcome).toBe(true)
      expect(draftText(result.current.draft)).toBe('in flight')

      // 页面账户仍锁定：这次重试没有发出，但不能据此清除第一次已经发出的请求。
      const original = result.current.pendingMessage
      await act(() => result.current.retryPendingMessage())
      expect(fetchMock).toHaveBeenCalledTimes(1)
      expect(result.current.actionError).toBeNull()
      expect(result.current.pendingMessage).toEqual(original)
      expect((await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending).toEqual(original)
      expect(draftText(result.current.draft)).toBe('in flight')
    } finally {
      vi.unstubAllGlobals()
      releasePageAccount()
    }
  })

  it('restores an owned empty editor draft in memory when IndexedDB restore fails', async () => {
    const thread = threadFixture()
    const base = branchDraftFromThread(thread)
    vi.mocked(harnessService.sendThreadTurn).mockRejectedValueOnce(new Error('unknown outcome'))
    restoreThreadDraftPartsMock.mockRejectedValueOnce(new Error('IndexedDB transaction failed'))
    const { result } = renderHook(
      () => useTestController(THREAD_ID, [], buildBatchFor(thread, base, base)),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    act(() => result.current.setDraft([createTextPart('do not lose me')]))
    await act(async () => { await result.current.submitMessage() })

    expect(draftText(result.current.draft)).toBe('do not lose me')
    expect(result.current.actionError).not.toBe(t('ai.runtime.action.draftRestoreFailed'))
  })

  it.each(['accept', 'abandon'])('settles the same submission in sibling panels: %s', async (operation) => {
    const thread = threadFixture()
    const base = branchDraftFromThread(thread)
    vi.mocked(harnessService.sendThreadTurn).mockRejectedValueOnce(new Error('unknown outcome'))
    const first = renderHook(
      () => useTestController(THREAD_ID, [], buildBatchFor(thread, base, base)),
      { wrapper },
    )
    await waitFor(() => expect(first.result.current.disabled).toBe(false))
    const parts = [createTextPart('shared recovered draft')]
    act(() => first.result.current.setDraft(parts))
    await act(async () => { await first.result.current.submitMessage() })
    expect(draftText(first.result.current.draft)).toBe('shared recovered draft')

    const sibling = renderHook(
      () => useTestController(THREAD_ID, [], buildBatchFor(thread, base, base)),
      { wrapper },
    )
    await waitFor(() => expect(sibling.result.current.draft).toEqual(parts))
    await waitFor(() => expect(sibling.result.current.pendingMessage?.idempotencyKey).toBe(first.result.current.pendingMessage?.idempotencyKey))
    if (operation === 'abandon') {
      await act(() => sibling.result.current.abandonPendingMessage())
      expect(sibling.result.current.pendingMessage).toBeNull()
      expect(sibling.result.current.draft).toEqual(parts)
      expect(first.result.current.pendingMessage).toBeNull()
      await act(() => first.result.current.retryPendingMessage())
      expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1)
      expect((await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending).toBeNull()
      return
    }

    vi.mocked(harnessService.sendThreadTurn).mockResolvedValueOnce(acceptedResponse(thread))
    await act(async () => { await first.result.current.retryPendingMessage() })

    expect(first.result.current.draft).toEqual([])
    expect(sibling.result.current.draft).toEqual([])
    sibling.unmount()
    first.unmount()
  })

  it('replays the exact batch when the draft changes after an unknown outcome', async () => {
    const currentThread = threadFixture()
    const base = branchDraftFromThread(currentThread)
    let draft: BranchDraft = {
      ...base,
      execution: createBuiltinExecution(MODEL_ID, 'thinking', 'MiniMax'),
    }
    const buildBatch = (parts: ComposerPart[]) =>
      buildMessageBatchPlan({ thread: currentThread, draft, parts })
    vi.mocked(harnessService.sendThreadTurn)
      .mockImplementationOnce(async () => {
        draft = base
        throw new Error('unknown outcome')
      })
      .mockResolvedValue(acceptedResponse(currentThread))

    const { result } = renderHook(
      () =>
        useTestController(
          currentThread.threadId,
          [],
          buildBatch,
        ),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    act(() => result.current.setDraft([createTextPart('retry me')]))
    await act(async () => {
      await result.current.submitMessage()
    })
    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1))
    const firstRequest = vi.mocked(harnessService.sendThreadTurn).mock.calls[0]?.[1]
    expect(firstRequest).toMatchObject({
      modelOverride: { type: 'BUILTIN', modelId: MODEL_ID, variant: 'thinking' },
      contents: [{ type: 'TEXT', text: 'retry me' }],
    })

    await act(async () => {
      await result.current.submitMessage()
    })
    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(2))
    const secondRequest = vi.mocked(harnessService.sendThreadTurn).mock.calls[1]?.[1]
    // A retry reuses the exact turn payload and idempotency key.
    expect(secondRequest).toBe(firstRequest)
    expect(vi.mocked(harnessService.sendThreadTurn).mock.calls[1]?.[2])
      .toBe(vi.mocked(harnessService.sendThreadTurn).mock.calls[0]?.[2])
    expect(result.current.draft).toEqual([])
    expect((await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending).toBeNull()
    expect((await loadThreadDraft(TEST_USER_ID, THREAD_ID))?.parts).toEqual([])
    await act(() => result.current.submitMessage())
    expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(2)
  })

  it.each(['untouched', 'before remount', 'during retry', 'remount during retry'])('consumes only the recovered revision after remount: %s', async (edit) => {
    const thread = threadFixture()
    const base = branchDraftFromThread(thread)
    const mount = () => renderHook(() => useTestController(THREAD_ID, [], buildBatchFor(thread, base, base)), { wrapper })
    const gate = deferred<HarnessTurnReceiptDTO>()
    vi.mocked(harnessService.sendThreadTurn).mockRejectedValueOnce(new Error('unknown')).mockReturnValueOnce(gate.promise)
    const first = mount()
    await waitFor(() => expect(first.result.current.disabled).toBe(false))
    const parts = [createTextPart('same')]
    act(() => first.result.current.setDraft(parts))
    await act(() => first.result.current.submitMessage())
    if (edit === 'before remount') {
      act(() => first.result.current.setDraft(parts))
    }
    first.unmount()
    const second = mount()
    await waitFor(() => expect(second.result.current.draft).toEqual(parts))
    await waitFor(() => expect(second.result.current.pendingMessage?.unknownOutcome).toBe(true))
    let retry!: Promise<void>
    act(() => { retry = second.result.current.retryPendingMessage() })
    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(2))
    if (edit === 'remount during retry') {
      second.unmount()
    }
    const { result } = edit === 'remount during retry' ? mount() : second
    await waitFor(() => expect(result.current.draft).toEqual(parts))
    if (edit === 'during retry') {
      act(() => result.current.setDraft(parts))
    }
    await act(async () => {
      gate.resolve(acceptedResponse(thread))
      await retry
    })
    const expected = edit === 'untouched' || edit === 'remount during retry' ? [] : parts
    expect(result.current.draft).toEqual(expected)
    expect((await loadThreadDraft(TEST_USER_ID, THREAD_ID))?.parts).toEqual(expected)
    expect(result.current.pendingMessage).toBeNull()
  })

  it('mints a new batch when the draft diverges from the failed replay', async () => {
    const currentThread = threadFixture()
    const base = branchDraftFromThread(currentThread)
    const draft = base
    vi.mocked(harnessService.sendThreadTurn)
      .mockRejectedValueOnce(new Error('queue full'))
      .mockResolvedValue(acceptedResponse(currentThread))

    const { result } = renderHook(
      () =>
        useTestController(
          currentThread.threadId,
          [],
          buildBatchFor(currentThread, base, draft),
        ),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    act(() => result.current.setDraft([createTextPart('retry me')]))
    await act(async () => {
      await result.current.submitMessage()
    })
    const firstId = vi.mocked(harnessService.sendThreadTurn).mock.calls[0]?.[2]

    // unknown 状态下不允许直接通过修改草稿解锁原回放身份（勿用生成新 key 解锁）；
    // 用户必须先显式调用 abandonPendingMessage 放弃旧未决消息，然后再提交新内容铸造新 key。
    await act(async () => {
      await result.current.abandonPendingMessage()
    })
    act(() => result.current.setDraft([createTextPart('changed content')]))
    await act(async () => {
      await result.current.submitMessage()
    })
    const secondId = vi.mocked(harnessService.sendThreadTurn).mock.calls[1]?.[2]
    expect(secondId).toBeTruthy()
    expect(secondId).not.toBe(firstId)
  })

  it('surfaces a clear error when the server rejects a deleted override model', async () => {
    vi.mocked(harnessService.sendThreadTurn).mockRejectedValueOnce(
      new ApiError('validation', 400, 'validation', undefined, undefined, 'model override is unavailable'),
    )
    const currentThread = threadFixture()
    const base = branchDraftFromThread(currentThread)
    const { result } = renderHook(
      () => useTestController(currentThread.threadId, [], buildBatchFor(currentThread, base, base)),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))
    act(() => result.current.setDraft([createTextPart('hello')]))
    await act(async () => {
      await result.current.submitMessage()
    })
    await waitFor(() => expect(result.current.actionError).toMatch(/selected model is no longer available|所选模型已不可用/))
  })

  it('surfaces non-conflict send failures with the draft restored', async () => {
    vi.mocked(harnessService.sendThreadTurn).mockRejectedValueOnce(new Error('queue full'))
    const currentThread = threadFixture()
    const base = branchDraftFromThread(currentThread)
    const draft = base

    const { result } = renderHook(
      () =>
        useTestController(
          currentThread.threadId,
          [],
          buildBatchFor(currentThread, base, draft),
        ),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    act(() => result.current.setDraft([createTextPart('retry me')]))
    await act(async () => {
      await result.current.submitMessage()
    })
    await waitFor(() => expect(result.current.actionError).toContain('queue full'))
    expect(draftText(result.current.draft)).toBe('retry me')
  })

  it('clears the draft on a successful send', async () => {
    const currentThread = threadFixture()
    const base = branchDraftFromThread(currentThread)
    const draft = base

    const { result } = renderHook(
      () =>
        useTestController(
          currentThread.threadId,
          [],
          buildBatchFor(currentThread, base, draft),
        ),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    act(() => result.current.setDraft([createTextPart('hello world')]))
    await act(async () => {
      await result.current.submitMessage()
    })
    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1))
    expect(draftText(result.current.draft)).toBe('')
  })

  it.each([false, true])('stops and retries with a stable stopRequestId (storage denied: %s)', async (denied) => {
    if (denied) {
      const storage = vi.spyOn(globalThis, 'localStorage', 'get').mockImplementation(() => {
        throw new DOMException('Storage disabled', 'SecurityError')
      })
      onTestFinished(() => storage.mockRestore())
    }
    vi.mocked(harnessService.stopThread)
      .mockRejectedValueOnce(new Error('network unavailable'))
      .mockResolvedValueOnce({
        status: 'STOPPED',
        thread: threadFixture(),
        stoppedThreads: [],
      } as HarnessThreadStopResultDTO)

    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))

    await act(async () => {
      await result.current.stopThread()
    })
    expect(result.current.actionError).toContain('network unavailable')
    expect(harnessService.stopThread).toHaveBeenCalledTimes(1)
    const firstStopArg = vi.mocked(harnessService.stopThread).mock.calls[0]?.[1]
    expect(firstStopArg).toBeDefined()
    expect(firstStopArg?.stopRequestId).toMatch(/\S/)
    expect(firstStopArg?.expectedVersion).toBe('0')
    expect(result.current.stopReplayPending).toBe(true)
    expect(result.current.stopPending).toBe(false)

    await act(async () => {
      await result.current.stopThread()
    })
    expect(harnessService.stopThread).toHaveBeenCalledTimes(2)
    const secondStopArg = vi.mocked(harnessService.stopThread).mock.calls[1]?.[1]
    expect(result.current.actionError).toBeNull()
    expect(result.current.stopReplayPending).toBe(false)
    expect(secondStopArg).toEqual(firstStopArg)
    // 稳定的幂等键在瞬态失败后仍然保留。
    expect(secondStopArg?.stopRequestId).toBe(firstStopArg?.stopRequestId)
    expect(secondStopArg?.expectedVersion).toBe('0')

    await act(async () => { await result.current.stopThread() })
    const freshId = vi.mocked(harnessService.stopThread).mock.calls[2]?.[1]?.stopRequestId
    expect(freshId).toMatch(/\S/)
    expect(freshId).not.toBe(firstStopArg?.stopRequestId)
  })

  it('restores cancelled text and resources once after an ambiguous Stop retry', async () => {
    vi.mocked(harnessService.stopThread)
      .mockRejectedValueOnce(new Error('response lost'))
      .mockResolvedValueOnce({
        status: 'REPLAYED',
        thread: threadFixture(),
        stoppedThreads: [
          {
            threadId: THREAD_ID,
            stopRequestId: 'stop-replay',
            stopBoundaryEntryId: null,
            cancelledCommandCount: 2,
            cancelledInputs: [
              {
                sequence: '1',
                idempotencyKey: 'c1',
                type: 'USER_MESSAGE',
                payload: {
                  message: { role: 'USER', contents: [{ type: 'text', text: 'cancelled' }] },
                },
              },
              {
                sequence: '2',
                idempotencyKey: 'c2',
                type: 'USER_MESSAGE',
                payload: {
                  message: {
                    role: 'USER',
                    contents: [{
                      type: 'resource',
                      fileToken: '00000000-0000-0000-0000-000000000001',
                      name: 'a.txt',
                      preview: 'p',
                    }],
                  },
                },
              },
            ],
          },
        ],
      } as HarnessThreadStopResultDTO)
    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    act(() => result.current.setDraft([createTextPart('current')]))

    await act(async () => {
      await result.current.stopThread()
    })
    expect(draftText(result.current.draft)).toBe('current')

    await act(async () => {
      await result.current.stopThread()
    })
    expect(partsToMessageContents(result.current.draft)).toEqual([
      { type: 'TEXT', text: 'cancelled\n\n' },
      {
        type: 'RESOURCE',
        fileToken: '00000000-0000-0000-0000-000000000001',
        name: 'a.txt',
        preview: 'p',
      },
      { type: 'TEXT', text: '\n\ncurrent' },
    ])
    expect(localStorage.getItem(pendingStopStorageKey(TEST_USER_ID, THREAD_ID))).toBeNull()
  })

  it('applies concurrent replay-equivalent Stop responses at most once', async () => {
    vi.mocked(harnessService.stopThread).mockResolvedValue({
      status: 'REPLAYED',
      thread: threadFixture(),
      stoppedThreads: [
        {
          threadId: THREAD_ID,
          stopRequestId: 'stop-concurrent',
          stopBoundaryEntryId: 'e-turn-end',
          cancelledCommandCount: 1,
          cancelledInputs: [
            {
              sequence: '1',
              idempotencyKey: 'c1',
              type: 'USER_MESSAGE',
              payload: {
                message: { role: 'USER', contents: [{ type: 'text', text: 'cancelled' }] },
              },
            },
          ],
        },
      ],
    } as HarnessThreadStopResultDTO)
    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))

    await act(async () => {
      await Promise.all([
        result.current.stopThread(),
        result.current.stopThread(),
      ])
    })

    expect(harnessService.stopThread).toHaveBeenCalledTimes(2)
    expect(vi.mocked(harnessService.stopThread).mock.calls[0]?.[1]?.stopRequestId).toBe(
      vi.mocked(harnessService.stopThread).mock.calls[1]?.[1]?.stopRequestId,
    )
    expect(draftText(result.current.draft)).toBe('cancelled')
  })

  it('restores the persisted pending Stop identity after remount', async () => {
    vi.mocked(harnessService.stopThread).mockRejectedValueOnce(new Error('response lost'))
    const first = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(first.result.current.disabled).toBe(false))

    await act(async () => {
      await first.result.current.stopThread()
    })
    const firstBody = vi.mocked(harnessService.stopThread).mock.calls[0]?.[1]
    expect(localStorage.getItem(pendingStopStorageKey(TEST_USER_ID, THREAD_ID))).not.toBeNull()
    first.unmount()

    vi.mocked(harnessService.stopThread).mockResolvedValue({
      status: 'REPLAYED',
      thread: threadFixture(),
      stoppedThreads: [],
    } as HarnessThreadStopResultDTO)
    const second = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(second.result.current.disabled).toBe(false))
    await waitFor(() => expect(second.result.current.stopReplayPending).toBe(true))

    await act(async () => {
      await second.result.current.stopThread()
    })
    const replayBody = vi.mocked(harnessService.stopThread).mock.calls[1]?.[1]
    expect(replayBody).toEqual(firstBody)
    expect(localStorage.getItem(pendingStopStorageKey(TEST_USER_ID, THREAD_ID))).toBeNull()
  })

  it('retires an ambiguous stop when the snapshot proves the old Turn ended and mints a fresh id', async () => {
    // 第一次 Stop 实际上已经在服务端生效，只是响应丢失了。
    vi.mocked(harnessService.stopThread).mockRejectedValue(new Error('response lost'))
    const turn1 = threadFixture()
    const turn2 = threadFixture({ headEntryId: 'e-turn1-end', version: '2' })
    // 挂载时的拉取读取的是 Turn 1；由失败 Stop 触发的失效拉取会读取
    // 已前进的 Turn 2 snapshot（说明那次含糊的 Stop 实际上已经在服务端落地）。
    vi.mocked(harnessService.getThreadSnapshot)
      .mockResolvedValueOnce(wireSnapshotOf(turn1))
      .mockResolvedValue(wireSnapshotOf(turn2, { activeControlId: WIRE_ACTIVE_CONTROL_ID }))
    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))

    await act(async () => {
      await result.current.stopThread()
    })
    expect(result.current.stopReplayPending).toBe(true)
    expect(harnessService.stopThread).toHaveBeenCalledTimes(1)
    const firstStopArg = vi.mocked(harnessService.stopThread).mock.calls[0]?.[1]
    expect(firstStopArg?.expectedVersion).toBe('0')

    // 权威 snapshot 推进到 Turn 2（head + version 均已变化）：含糊的
    // 操作自动失效；realtime version 信号触发一次 refetch。
    realtimeSockets.openLatest()
    act(() => realtimeSockets.latest?.emitServer({
      type: 'snapshot-ref',
      resource: { kind: 'thread', id: THREAD_ID },
      fingerprint: 'a'.repeat(64),
      version: '2',
    }))
    await waitFor(() => expect(result.current.thread?.version).toBe('2'))
    await waitFor(() => expect(result.current.stopReplayPending).toBe(false))

    // 在新 Turn 上发起的 Stop 必须使用全新的 id + 当前 version，绝不能把
    // 旧 id 拼接到更新的 version 上。
    vi.mocked(harnessService.stopThread).mockResolvedValue({
      status: 'STOPPED',
      thread: threadFixture({ headEntryId: 'e-turn1-end', version: '2' }),
      stoppedThreads: [],
    } as HarnessThreadStopResultDTO)
    await act(async () => {
      await result.current.stopThread()
    })
    const secondStopArg = vi.mocked(harnessService.stopThread).mock.calls[1]?.[1]
    expect(secondStopArg?.stopRequestId).not.toBe(firstStopArg?.stopRequestId)
    expect(secondStopArg?.expectedVersion).toBe('2')
  })

  it('keeps the exact stop body for the retry while the snapshot basis is unchanged', async () => {
    vi.mocked(harnessService.stopThread)
      .mockRejectedValueOnce(new Error('network unavailable'))
      .mockResolvedValueOnce({
        status: 'STOPPED',
        thread: threadFixture(),
        stoppedThreads: [],
      } as HarnessThreadStopResultDTO)
    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))

    await act(async () => {
      await result.current.stopThread()
    })
    const firstStopArg = vi.mocked(harnessService.stopThread).mock.calls[0]?.[1]
    expect(result.current.stopReplayPending).toBe(true)

    // snapshot refetch 返回完全相同的 basis（head/version 未变）：重试必须
    // 发送与原始完全一致的请求体，而不是基于更新后的 snapshot 重新推导请求体。
    await act(async () => {
      await result.current.stopThread()
    })
    const secondStopArg = vi.mocked(harnessService.stopThread).mock.calls[1]?.[1]
    expect(secondStopArg?.stopRequestId).toBe(firstStopArg?.stopRequestId)
    expect(secondStopArg?.expectedVersion).toBe(firstStopArg?.expectedVersion)
    expect(result.current.stopReplayPending).toBe(false)
  })

  it('clears the ambiguous stop after a known 409 and mints a new operation on the next stop', async () => {
    vi.mocked(harnessService.stopThread)
      .mockRejectedValueOnce(new ApiError('stale version', 409))
      .mockResolvedValueOnce({
        status: 'STOPPED',
        thread: threadFixture(),
        stoppedThreads: [],
      } as HarnessThreadStopResultDTO)
    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))

    await act(async () => {
      await result.current.stopThread()
    })
    expect(result.current.stopReplayPending).toBe(false)

    await act(async () => {
      await result.current.stopThread()
    })
    const firstStopArg = vi.mocked(harnessService.stopThread).mock.calls[0]?.[1]
    const secondStopArg = vi.mocked(harnessService.stopThread).mock.calls[1]?.[1]
    expect(secondStopArg?.stopRequestId).not.toBe(firstStopArg?.stopRequestId)
    expect(secondStopArg?.expectedVersion).toBe('0')
  })

  it('retireStaleStopPending retires exactly when the authoritative basis moved', () => {
    const pending = {
      stopRequestId: 's-1',
      expectedVersion: '0',
      controlId: '103',
      requestHeadEntryId: '101',
      basisVersion: '0',
    }
    // basis 匹配时：精确重试继续生效。
    expect(
      retireStaleStopPending(pending, { headEntryId: '101', version: '0' }),
    ).toBe(pending)
    // head 已移动（旧 Turn 已结束）：操作被失效。
    expect(
      retireStaleStopPending(pending, { headEntryId: '102', version: '0' }),
    ).toBeNull()
    // version 已移动（Thread 已前进）：操作被失效。
    expect(
      retireStaleStopPending(pending, { headEntryId: '101', version: '1' }),
    ).toBeNull()
    // 无 pending 操作或无已加载的 Thread：no-op。
    expect(retireStaleStopPending(null, { headEntryId: '101', version: '0' })).toBeNull()
    expect(retireStaleStopPending(pending, null)).toBe(pending)
  })

  it('re-mints immediately when stopThread runs after the snapshot basis moved (synchronous fence)', async () => {
    // 第一次 Stop 实际上已经在服务端生效，但响应丢失：含混的操作携带
    // Turn-1 basis 保持 pending。
    vi.mocked(harnessService.stopThread).mockRejectedValue(new Error('response lost'))
    const turn1 = threadFixture()
    const turn2 = threadFixture({ headEntryId: 'e-turn1-end', version: '2' })
    vi.mocked(harnessService.getThreadSnapshot)
      .mockResolvedValueOnce(wireSnapshotOf(turn1))
      .mockResolvedValue(wireSnapshotOf(turn2, { activeControlId: WIRE_ACTIVE_CONTROL_ID }))
    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))

    await act(async () => {
      await result.current.stopThread()
    })
    expect(result.current.stopReplayPending).toBe(true)
    const firstStopArg = vi.mocked(harnessService.stopThread).mock.calls[0]?.[1]
    expect(firstStopArg?.expectedVersion).toBe('0')

    // Query snapshot 推进到 Turn 2（head + version 均已变化）并完成渲染。stopThread
    // 不得依赖被动清理 effect 的 flush：它自身的同步栅栏会失效陈旧 basis，
    // 并基于当前 version 派生一个新的 id。（在 RTL 下 effect 会随 commit 一同 flush，
    // 因此上述栅栏契约由前面的 retireStaleStopPending 单元测试固化。）
    realtimeSockets.openLatest()
    act(() => realtimeSockets.latest?.emitServer({
      type: 'snapshot-ref',
      resource: { kind: 'thread', id: THREAD_ID },
      fingerprint: 'a'.repeat(64),
      version: '2',
    }))
    await waitFor(() => expect(result.current.thread?.version).toBe('2'))
    vi.mocked(harnessService.stopThread).mockResolvedValue({
      status: 'STOPPED',
      thread: turn2,
      stoppedThreads: [],
    } as HarnessThreadStopResultDTO)
    await act(async () => {
      await result.current.stopThread()
    })
    const secondStopArg = vi.mocked(harnessService.stopThread).mock.calls[1]?.[1]
    expect(secondStopArg?.stopRequestId).not.toBe(firstStopArg?.stopRequestId)
    expect(secondStopArg?.expectedVersion).toBe('2')
    expect(result.current.stopReplayPending).toBe(false)
  })

  it('mints a fresh stopRequestId after a successful stop', async () => {
    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))

    await act(async () => {
      await result.current.stopThread()
    })
    await act(async () => {
      await result.current.stopThread()
    })
    expect(harnessService.stopThread).toHaveBeenCalledTimes(2)
    const firstId = vi.mocked(harnessService.stopThread).mock.calls[0]?.[1]?.stopRequestId
    const secondId = vi.mocked(harnessService.stopThread).mock.calls[1]?.[1]?.stopRequestId
    expect(firstId).toBeTruthy()
    expect(secondId).toBeTruthy()
    expect(secondId).not.toBe(firstId)
  })

  it('requests a wire snapshot after a successful stop without a snapshot GET', async () => {
    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    const socket = realtimeSockets.openLatest()
    const initialCalls = vi.mocked(harnessService.getThreadSnapshot).mock.calls.length
    await act(async () => {
      await result.current.stopThread()
    })
    expect(socket.sentMessages()).toContainEqual({
      type: 'refresh', resource: { kind: 'thread', id: THREAD_ID },
    })
    expect(vi.mocked(harnessService.getThreadSnapshot).mock.calls).toHaveLength(initialCalls)
  })

  it('exposes runtime facts from the snapshot branch settings', async () => {
    vi.mocked(agentService.listAgents).mockResolvedValue([
      {
        id: ASSISTANT_AGENT_ID,
        name: 'assistant',
        driver: 'builtin',
        defaultModelId: 'minimax-model-id',
        variant: 'default',
        tools: [],
        skillIds: [], useProjectSkills: false, allowDelegation: false,
        subagentIds: [],
        launchArgs: [],
        sharedSpaceCount: 0,
        version: '1',
        createdAt: 0,
        updatedAt: 0,
      },
    ])
    const currentThread = threadFixture({
      branchSettings: branchSettings({ agentName: 'assistant' }),
    })
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(snapshotOf(currentThread))

    const client = new QueryClient()
    client.setQueryData(['models', 'list'], await agentService.listModels())
    const { result } = renderHook(() => useTestController(currentThread.threadId), {
      wrapper: clientWrapper(client),
    })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    expect(result.current.contextWindow).toBe(128000)
    expect(result.current.thread?.headEntryId).toBe('101')
  })

  it('derives Branch Usage from the current snapshot entries and their read-time cost projection', async () => {
    const currentThread = threadFixture()
    const entry = (
      entryId: string,
      entryType: HarnessSessionEntryDTO['entryType'],
      payload: Record<string, unknown>,
    ): HarnessSessionEntryDTO => ({
      entryId,
      sessionId: 's1',
      parentEntryId: null,
      entryType,
      payload,
      createdAt: 0,
      usageCost: null,
    })
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(
      snapshotOf(currentThread, {
        entries: [
          entry('103', 'TURN_START', { reason: 'USER_MESSAGE' }),
          {
            ...entry('assistant-1', 'MESSAGE', {
              message: { role: 'ASSISTANT', contents: [{ type: 'text', text: 'done' }] },
              assistantMetadata: {
                usage: {
                  inputTokens: 1_200,
                  outputTokens: 80,
                  cacheReadTokens: 300,
                  cacheWriteTokens: 40,
                  reasoningTokens: 20,
                  providerTotalTokens: 1_640,
                },
              },
            }),
            // 费用只来自读取投影，不来自 payload 内的任何 cost 字段
            usageCost: { currency: 'USD', amount: '0.25', estimated: false },
          },
          entry('end-1', 'TURN_END', { outcome: 'COMPLETED', continueModel: false }),
        ],
      }),
    )

    const { result } = renderHook(() => useTestController(currentThread.threadId), {
      wrapper,
    })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    expect(result.current.branchUsage).toEqual({
      input: 1_200,
      output: 80,
      cacheRead: 300,
      cacheWrite: 40,
      reasoning: 20,
      providerTotal: 1_640,
      cost: { currency: 'USD', amount: '0.25' },
      decodeTokens: null,
      decodeDurationMillis: null,
      contextInputTokens: 1_540,
      missingSteps: 0,
      excludesJobs: false,
    })
  })

  it('clears the exact replay on 409 so the retry mints fresh command ids without cursors', async () => {
    vi.mocked(harnessService.sendThreadTurn).mockRejectedValueOnce(
      new ApiError('conflict', 409, 'conflict', undefined, 'IDEMPOTENCY_KEY_REUSED'),
    )
    const currentThread = threadFixture()
    vi.mocked(harnessService.sendThreadTurn).mockResolvedValueOnce(
      acceptedResponse(currentThread),
    )
    const base = branchDraftFromThread(currentThread)

    const { result } = renderHook(
      () => useTestController(currentThread.threadId, [], buildBatchFor(currentThread, base, base)),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    act(() => result.current.setDraft([createTextPart('retry me')]))
    await act(async () => {
      await result.current.submitMessage()
      await result.current.submitMessage()
    })

    const calls = vi.mocked(harnessService.sendThreadTurn).mock.calls
    expect(calls).toHaveLength(2)
    const second = calls[1]?.[1]
    expect(second).toEqual({
      expectedHeadEntryId: '101',
      agentId: ASSISTANT_AGENT_ID,
      modelOverride: { type: 'BUILTIN', modelId: MODEL_ID, variant: 'default' },
      contents: [{ type: 'TEXT', text: 'retry me' }],
    })
    expect(calls[1]?.[2]).not.toBe(calls[0]?.[2])
  })

  it('falls back to the generic requestFailed message for a non-Error, non-string send rejection', async () => {
    vi.mocked(harnessService.sendThreadTurn).mockRejectedValueOnce(null)
    const currentThread = threadFixture()
    const base = branchDraftFromThread(currentThread)
    const { result } = renderHook(
      () =>
        useTestController(
          currentThread.threadId,
          [],
          buildBatchFor(currentThread, base, base),
        ),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))
    act(() => result.current.setDraft([createTextPart('hello')]))
    await act(async () => {
      await result.current.submitMessage()
    })
    await waitFor(() => expect(result.current.actionError).toBeTruthy())
    // 非法 error payload（null）→ 通用失败文案（本文件 beforeEach 设置语言为 en-US）。
    expect(result.current.actionError).toBe('Request failed')
    act(() => result.current.dismissActionError())
    expect(result.current.actionError).toBeNull()
  })

  it('surfaces a raw string rejection from stop without wrapping it', async () => {
    vi.mocked(harnessService.stopThread).mockRejectedValueOnce('plain string failure')
    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    await act(async () => {
      await result.current.stopThread()
    })
    expect(result.current.actionError).toBe('plain string failure')
  })

  it('no-ops stop before the thread snapshot has loaded', async () => {
    vi.mocked(harnessService.getThreadSnapshot).mockReturnValue(
      new Promise<HarnessThreadSnapshotDTO>(() => undefined),
    )
    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await act(async () => {
      await result.current.stopThread()
    })
    expect(harnessService.stopThread).not.toHaveBeenCalled()
    await act(async () => {
      await result.current.compactThread()
    })
    expect(harnessService.compactThread).not.toHaveBeenCalled()
    expect(result.current.actionError).toBeNull()
  })

  it('targets the active execution while WAITING and disallows compaction', async () => {
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(snapshotOf(
      threadFixture({ status: 'WAITING' }), { activeControlId: 'waiting-turn' },
    ))
    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    await act(async () => { await result.current.compactThread() })
    expect(harnessService.compactThread).not.toHaveBeenCalled()
    await act(async () => { await result.current.stopThread() })
    expect(harnessService.stopThread).toHaveBeenCalledWith(THREAD_ID,
      expect.objectContaining({ controlId: 'waiting-turn' }))
  })

  it('keeps stopPending in accepted phase until the authoritative snapshot catches up', async () => {
    const runningThread = threadFixture({ version: '4', status: 'RUNNING', executionControl: 'RUNNABLE' })
    const acceptedThread = threadFixture({
      version: '5',
      headEntryId: 'h-stopped',
      status: 'EXIT_PENDING',
      executionControl: 'STOPPED',
    })
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValueOnce(snapshotOf(runningThread))
    vi.mocked(harnessService.stopThread).mockResolvedValueOnce({
      status: 'STOPPED',
      thread: acceptedThread,
      stoppedThreads: [],
    } as HarnessThreadStopResultDTO)

    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))

    await act(async () => {
      await result.current.stopThread()
    })

    // 服务端已受理 Stop (v5)，但当前缓存快照仍停留在 v4：stopPending 必须保持为 true，不能闪回可再次停止。
    expect(result.current.stopPhase).toBe('accepted')
    expect(result.current.stopPending).toBe(true)

    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValueOnce(
      wireSnapshotOf(acceptedThread, { activeControlId: null }),
    )
    realtimeSockets.openLatest()
    act(() => realtimeSockets.latest?.emitServer({
      type: 'snapshot-ref',
      resource: { kind: 'thread', id: THREAD_ID },
      fingerprint: 'a'.repeat(64),
      version: '5',
    }))

    await waitFor(() => expect(result.current.thread?.version).toBe('5'))
    expect(result.current.stopPhase).toBe('idle')
    expect(result.current.stopPending).toBe(false)
  })

  it('reports threadNotLoaded without a batch builder and silently no-ops a null plan', async () => {
    const currentThread = threadFixture()
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(snapshotOf(currentThread))
    // 缺省 buildBatch（null）：submit 给出 threadNotLoaded 并阻止发送。
    const { result } = renderHook(() => useTestController(currentThread.threadId), {
      wrapper,
    })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    act(() => result.current.setDraft([createTextPart('hello')]))
    await act(async () => {
      await result.current.submitMessage()
    })
    expect(result.current.actionError).toContain('Thread')
    expect(harnessService.sendThreadTurn).not.toHaveBeenCalled()

    // buildBatch 返回 null（不可构建的 payload）：静默 no-op，draft 原样保留。
    const { result: nullPlan } = renderHook(
      () =>
        useTestController(
          currentThread.threadId,
          [],
          () => null,
        ),
      { wrapper },
    )
    await waitFor(() => expect(nullPlan.current.disabled).toBe(false))
    act(() => nullPlan.current.setDraft([createTextPart('keep me')]))
    await act(async () => {
      await nullPlan.current.submitMessage()
    })
    expect(nullPlan.current.actionError).toBeNull()
    expect(draftText(nullPlan.current.draft)).toBe('keep me')
    expect(harnessService.sendThreadTurn).not.toHaveBeenCalled()
  })

  it('never overwrites a newer composer draft when an earlier send fails', async () => {
    vi.mocked(harnessService.sendThreadTurn).mockRejectedValueOnce(new Error('queue full'))
    const currentThread = threadFixture()
    const base = branchDraftFromThread(currentThread)
    const { result } = renderHook(
      () =>
        useTestController(
          currentThread.threadId,
          [],
          buildBatchFor(currentThread, base, base),
        ),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))
    act(() => result.current.setDraft([createTextPart('first attempt')]))
    await act(async () => {
      const pendingSubmit = result.current.submitMessage()
      result.current.setDraft([createTextPart('newer draft')])
      await pendingSubmit
    })
    await waitFor(() => expect(result.current.actionError).toContain('queue full'))
    // 失败时 composer 已有更新内容：绝不覆盖为失败快照；同时 unknown 状态下锁定原身份，必须显式放弃
    expect(draftText(result.current.draft)).toBe('newer draft')
    expect(result.current.replayPending).toBe(true)
    await act(async () => {
      await result.current.abandonPendingMessage()
    })
    expect(result.current.replayPending).toBe(false)
  })

  it('waits for commit and cancels an unsent claim on unmount', async () => {
    const thread = threadFixture()
    const base = branchDraftFromThread(thread)
    const { result, unmount } = renderHook(() => useTestController(THREAD_ID, [], buildBatchFor(thread, base, base)), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    const parts = [createTextPart('keep me')]
    act(() => result.current.setDraft(parts))
    let submit!: Promise<void>
    act(() => {
      submit = result.current.submitMessage()
      void result.current.submitMessage()
    })
    expect(result.current.draft).toEqual(parts)
    expect(harnessService.sendThreadTurn).not.toHaveBeenCalled()
    unmount()
    await submit
    expect(harnessService.sendThreadTurn).not.toHaveBeenCalled()
    expect((await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending).toBeNull()
    expect((await loadThreadDraft(TEST_USER_ID, THREAD_ID))?.parts).toEqual(parts)
  })

  it.each(['sent', 'new edit'])('preserves a draft edited before the claim commits: %s', async text => {
    const thread = threadFixture()
    const base = branchDraftFromThread(thread)
    const { result } = renderHook(() => useTestController(THREAD_ID, [], buildBatchFor(thread, base, base)), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    const edited = [createTextPart(text)]
    await act(async () => {
      result.current.setDraft([createTextPart('sent')])
      const submission = result.current.submitMessage()
      result.current.setDraft(edited)
      await submission
    })
    expect(harnessService.sendThreadTurn).toHaveBeenCalledExactlyOnceWith(THREAD_ID,
      expect.objectContaining({ contents: [{ type: 'TEXT', text: 'sent' }] }), expect.any(String))
    expect(result.current.draft).toEqual(edited)
    expect((await loadThreadDraft(TEST_USER_ID, THREAD_ID))?.parts).toEqual(edited)
    expect((await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending).toBeNull()
  })

  it('preserves input and the retry identity when storage fails at send, retry or abandon', async () => {
    const thread = threadFixture()
    const base = branchDraftFromThread(thread)
    const { result } = renderHook(() => useTestController(THREAD_ID, [], buildBatchFor(thread, base, base)), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    const parts = [createTextPart('keep me')]
    act(() => result.current.setDraft(parts))
    await loadThreadDraft(TEST_USER_ID, THREAD_ID)
    vi.stubGlobal('indexedDB', undefined)
    try {
      await act(() => result.current.submitMessage())
      expect(result.current.actionError).toBe(t('ai.runtime.action.storageFailed'))
      expect(result.current.draft).toEqual(parts)
      expect(harnessService.sendThreadTurn).not.toHaveBeenCalled()
    } finally {
      vi.unstubAllGlobals()
    }
    vi.mocked(harnessService.sendThreadTurn).mockRejectedValueOnce(new Error('offline'))
    await act(() => result.current.submitMessage())
    const pending = result.current.pendingMessage
    expect(pending?.unknownOutcome).toBe(true)
    vi.stubGlobal('indexedDB', undefined)
    try {
      await act(() => result.current.retryPendingMessage())
      expect(result.current.actionError).toBe(t('ai.runtime.action.storageFailed'))
      await act(() => result.current.abandonPendingMessage())
      expect(result.current.actionError).toBe(t('ai.runtime.action.storageClearFailed'))
      expect(result.current.pendingMessage).toEqual(pending)
      expect(result.current.draft).toEqual(parts)
      expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1)
    } finally {
      vi.unstubAllGlobals()
    }
    expect((await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending).toEqual(pending)
  })

  it('blocks overlapping in-flight submission and prevents second submit from overwriting first pending', async () => {
    let releaseFirst!: (val: HarnessTurnReceiptDTO) => void
    vi.mocked(harnessService.sendThreadTurn)
      .mockImplementationOnce(
        () =>
          new Promise<HarnessTurnReceiptDTO>((resolve) => {
            releaseFirst = resolve
          }),
      )
      .mockResolvedValueOnce(acceptedResponse())
    const currentThread = threadFixture()
    const base = branchDraftFromThread(currentThread)
    const { result } = renderHook(
      () =>
        useTestController(
          currentThread.threadId,
          [],
          buildBatchFor(currentThread, base, base),
        ),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))
    act(() => result.current.setDraft([createTextPart('first')]))
    act(() => {
      // 启动第一个请求进入飞行状态
      void result.current.submitMessage()
    })
    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1))

    // 在第一个请求飞行中：试图发送第二个请求，被同步 ref 阻止，不能覆盖首请求
    act(() => result.current.setDraft([createTextPart('second')]))
    act(() => {
      void result.current.submitMessage()
    })
    expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1)

    // 释放首个请求成功返回
    await act(async () => {
      releaseFirst(acceptedResponse(currentThread))
    })
    await waitFor(() => expect(result.current.pending).toBe(false))

    // 首请求完成后，新请求可以正常发送
    await act(async () => {
      await result.current.submitMessage()
    })
    expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(2)
  })

  it('keeps the exact cursor-free request in the unknown-outcome sidecar', async () => {
    vi.mocked(harnessService.sendThreadTurn).mockRejectedValueOnce(
      new TypeError('Network drop'),
    )
    const currentThread = threadFixture()
    const base = branchDraftFromThread(currentThread)
    const { result } = renderHook(
      () => useTestController(currentThread.threadId, [], buildBatchFor(currentThread, base, base)),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    act(() => result.current.setDraft([createTextPart('unknown request')]))
    await act(async () => {
      await result.current.submitMessage()
    })

    expect(result.current.pendingMessage?.unknownOutcome).toBe(true)
    expect(result.current.pendingMessage?.turnRequest).toMatchObject({
      expectedHeadEntryId: '101',
      contents: [{ type: 'TEXT', text: 'unknown request' }],
    })
  })

  it('atomically drops an incompatible legacy pending record, warns about unknown outcome, and allows a deliberate new send without touching the draft', async () => {
    const currentThread = threadFixture({ status: 'IDLE' })
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(
      snapshotOf(currentThread, { activeControlId: null }),
    )
    const contents = [{ type: 'TEXT' as const, text: 'legacy append' }]
    await saveBoundPendingMessage(TEST_USER_ID, THREAD_ID, {
      threadId: THREAD_ID,
      turnRequest: { controlId: 'control-legacy', contents },
      idempotencyKey: 'legacy-key',
      localDraft: [createTextPart('legacy append')],
    })
    const db = await openThreadDatabase(indexedDB, TEST_USER_ID)
    await new Promise<void>((resolve, reject) => {
      const tx = db.transaction(PENDING_STORE, 'readwrite')
      tx.objectStore(PENDING_STORE).put({
        threadId: THREAD_ID,
        turnRequest: { turnId: 'control-legacy', contents },
        idempotencyKey: 'legacy-key',
        localDraft: [createTextPart('legacy append')],
        attempt: 1,
      })
      tx.oncomplete = () => resolve()
      tx.onerror = tx.onabort = () => reject(tx.error ?? new Error('put failed'))
    })
    await saveThreadDraftParts(TEST_USER_ID, THREAD_ID, [createTextPart('independent draft')], [])

    const base = branchDraftFromThread(currentThread)
    const { result } = renderHook(
      () => useTestController(THREAD_ID, [], buildBatchFor(currentThread, base, base)),
      { wrapper },
    )
    await waitFor(() => expect(result.current.actionError).toBe(
      t('ai.runtime.action.pendingDiscardedCheckHistory'),
    ))
    expect(result.current.actionError).toMatch(/outcome is unknown/i)
    expect(result.current.actionError).toMatch(/history/i)
    await waitFor(() => expect(draftText(result.current.draft)).toBe('independent draft'))

    // 挂载清理绝不自动重发旧追加，也不立即生成新请求。
    expect(harnessService.sendThreadTurn).not.toHaveBeenCalled()
    expect(result.current.replayPending).toBe(false)
    expect(await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).toEqual({ pending: null, discardedInvalid: false })

    // 清理完成后，用户显式发送新消息即可正常提交，且发送的是当前输入而非旧追加。
    await act(async () => result.current.submitMessage())
    expect(harnessService.sendThreadTurn).toHaveBeenCalledExactlyOnceWith(
      THREAD_ID,
      expect.objectContaining({
        expectedHeadEntryId: '101',
        contents: [{ type: 'TEXT', text: 'independent draft' }],
      }),
      expect.any(String),
    )
    expect(vi.mocked(harnessService.sendThreadTurn).mock.calls[0]?.[1]).not.toHaveProperty('controlId')
  })

  it('restores the draft and explains unknown outcome when send-failure reconciliation discards an incompatible clear target', async () => {
    let rejectSend!: (error: unknown) => void
    vi.mocked(harnessService.sendThreadTurn).mockImplementationOnce(
      () => new Promise<HarnessTurnReceiptDTO>((_resolve, reject) => { rejectSend = reject }),
    )
    const currentThread = threadFixture({ status: 'IDLE' })
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(
      snapshotOf(currentThread, { activeControlId: null }),
    )
    const base = branchDraftFromThread(currentThread)
    const { result } = renderHook(
      () => useTestController(THREAD_ID, [], buildBatchFor(currentThread, base, base)),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))
    act(() => result.current.setDraft([createTextPart('draft lost by clear')]))
    let submission!: Promise<void>
    act(() => { submission = result.current.submitMessage() })
    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1))

    // 在途期间其他标签页把 sidecar 写成不兼容形状：本次 definite 失败的 clear 会删掉它并报告 discardedInvalid。
    const db = await openThreadDatabase(indexedDB, TEST_USER_ID)
    await new Promise<void>((resolve, reject) => {
      const tx = db.transaction(PENDING_STORE, 'readwrite')
      tx.objectStore(PENDING_STORE).put({
        threadId: THREAD_ID,
        turnRequest: { turnId: 'other-incompatible', contents: [{ type: 'TEXT', text: 'other' }] },
        idempotencyKey: 'other-key', localDraft: [], attempt: 1,
      })
      tx.oncomplete = () => resolve()
      tx.onerror = tx.onabort = () => reject(tx.error)
    })
    await act(async () => {
      rejectSend(new ApiError('rejected', 400))
      await submission
    })

    expect(result.current.pendingMessage).toBeNull()
    expect(result.current.replayPending).toBe(false)
    expect(result.current.actionError).toBe(t('ai.runtime.action.pendingDiscardedCheckHistory'))
    expect(draftText(result.current.draft)).toBe('draft lost by clear')
    await waitFor(async () => expect(draftText((await loadThreadDraft(TEST_USER_ID, THREAD_ID))?.parts ?? [])).toBe('draft lost by clear'))
    expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1)
  })

  it('restores the draft and explains unknown outcome when post-failure load discards an incompatible pending record', async () => {
    let rejectSend!: (error: unknown) => void
    vi.mocked(harnessService.sendThreadTurn).mockImplementationOnce(
      () => new Promise<HarnessTurnReceiptDTO>((_resolve, reject) => { rejectSend = reject }),
    )
    const currentThread = threadFixture({ status: 'IDLE' })
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(
      snapshotOf(currentThread, { activeControlId: null }),
    )
    const base = branchDraftFromThread(currentThread)
    const { result } = renderHook(
      () => useTestController(THREAD_ID, [], buildBatchFor(currentThread, base, base)),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))
    act(() => result.current.setDraft([createTextPart('draft lost by load')]))
    let submission!: Promise<void>
    act(() => { submission = result.current.submitMessage() })
    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1))

    const db = await openThreadDatabase(indexedDB, TEST_USER_ID)
    await new Promise<void>((resolve, reject) => {
      const tx = db.transaction(PENDING_STORE, 'readwrite')
      tx.objectStore(PENDING_STORE).put({
        threadId: THREAD_ID,
        turnRequest: { controlId: 'mixed', turnId: 'legacy', contents: [{ type: 'TEXT', text: 'mixed' }] },
        idempotencyKey: 'mixed-key', localDraft: [], attempt: 1,
      })
      tx.oncomplete = () => resolve()
      tx.onerror = tx.onabort = () => reject(tx.error)
    })
    await act(async () => {
      rejectSend(new Error('network lost'))
      await submission
    })

    expect(result.current.pendingMessage).toBeNull()
    expect(result.current.replayPending).toBe(false)
    expect(result.current.actionError).toBe(t('ai.runtime.action.pendingDiscardedCheckHistory'))
    expect(draftText(result.current.draft)).toBe('draft lost by load')
    expect(await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).toEqual({ pending: null, discardedInvalid: false })
    expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1)
  })

  it('keeps the incompatible-cleanup warning across StrictMode remount and consumes it once', async () => {
    const currentThread = threadFixture({ status: 'IDLE' })
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(
      snapshotOf(currentThread, { activeControlId: null }),
    )
    const db = await openThreadDatabase(indexedDB, TEST_USER_ID)
    await new Promise<void>((resolve, reject) => {
      const tx = db.transaction(PENDING_STORE, 'readwrite')
      tx.objectStore(PENDING_STORE).put({
        threadId: THREAD_ID,
        turnRequest: { turnId: 'strict-old', contents: [{ type: 'TEXT', text: 'old' }] },
        idempotencyKey: 'strict-key', localDraft: [], attempt: 1,
      })
      tx.oncomplete = () => resolve()
      tx.onerror = tx.onabort = () => reject(tx.error)
    })
    await saveThreadDraftParts(TEST_USER_ID, THREAD_ID, [createTextPart('strict draft')], [])

    const base = branchDraftFromThread(currentThread)
    const { result, rerender } = renderHook(
      ({ tid }: { tid: string }) => useTestController(tid, [], buildBatchFor(currentThread, base, base)),
      { wrapper, reactStrictMode: true, initialProps: { tid: THREAD_ID } },
    )
    await waitFor(() => expect(result.current.actionError).toBe(
      t('ai.runtime.action.pendingDiscardedCheckHistory'),
    ))
    expect(draftText(result.current.draft)).toBe('strict draft')
    expect(harnessService.sendThreadTurn).not.toHaveBeenCalled()

    rerender({ tid: THREAD_ID_2 })
    await waitFor(() => expect(result.current.actionError).toBeNull())
    rerender({ tid: THREAD_ID })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    await act(async () => { await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID) })
    expect(result.current.actionError).toBeNull()
  })

  it('hands the warning to a later active binding when the cleanup effect became inactive while viewing another thread', async () => {
    const currentThread = threadFixture({ status: 'IDLE' })
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(
      snapshotOf(currentThread, { activeControlId: null }),
    )
    const db = await openThreadDatabase(indexedDB, TEST_USER_ID)
    await new Promise<void>((resolve, reject) => {
      const tx = db.transaction(PENDING_STORE, 'readwrite')
      tx.objectStore(PENDING_STORE).put({
        threadId: THREAD_ID,
        turnRequest: { turnId: 'switch-old', contents: [{ type: 'TEXT', text: 'old' }] },
        idempotencyKey: 'switch-key', localDraft: [], attempt: 1,
      })
      tx.oncomplete = () => resolve()
      tx.onerror = tx.onabort = () => reject(tx.error)
    })

    const base = branchDraftFromThread(currentThread)
    const { result, rerender } = renderHook(
      ({ tid }: { tid: string }) => useTestController(tid, [], buildBatchFor(currentThread, base, base)),
      { wrapper, initialProps: { tid: THREAD_ID } },
    )
    // 在 A 的异步读取落定前切到 B，使 A 的旧 effect 在清理提交时已处于 inactive。
    rerender({ tid: THREAD_ID_2 })
    await waitFor(async () => expect(await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).toEqual({ pending: null, discardedInvalid: false }))
    await act(async () => { await new Promise((resolve) => setTimeout(resolve, 0)) })

    rerender({ tid: THREAD_ID })
    await waitFor(() => expect(result.current.actionError).toBe(
      t('ai.runtime.action.pendingDiscardedCheckHistory'),
    ))
    expect(harnessService.sendThreadTurn).not.toHaveBeenCalled()
  })

  it('retries a controlId append verbatim when activeControlId is gone and never converts its rejection to a Start', async () => {
    const currentThread = threadFixture({ status: 'IDLE' })
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(
      snapshotOf(currentThread, { activeControlId: null }),
    )
    const appendRequest = {
      controlId: 'control-1',
      contents: [{ type: 'TEXT' as const, text: 'pending append' }],
    }
    await saveBoundPendingMessage(TEST_USER_ID, THREAD_ID, {
      threadId: THREAD_ID,
      turnRequest: appendRequest,
      idempotencyKey: 'append-key',
      localDraft: [createTextPart('pending append')],
    })

    const base = branchDraftFromThread(currentThread)
    const { result } = renderHook(
      () => useTestController(THREAD_ID, [], buildBatchFor(currentThread, base, base)),
      { wrapper },
    )
    await waitFor(() => expect(result.current.replayPending).toBe(true))

    vi.mocked(harnessService.sendThreadTurn).mockRejectedValueOnce(new Error('offline again'))
    await act(async () => result.current.retryPendingMessage())
    expect(harnessService.sendThreadTurn).toHaveBeenNthCalledWith(1, THREAD_ID, appendRequest, 'append-key')
    expect(result.current.replayPending).toBe(true)

    vi.mocked(harnessService.sendThreadTurn).mockRejectedValueOnce(
      new ApiError('control inactive', 409, 'conflict', undefined, 'TURN_TARGET_INACTIVE'),
    )
    await act(async () => result.current.retryPendingMessage())
    expect(harnessService.sendThreadTurn).toHaveBeenNthCalledWith(2, THREAD_ID, appendRequest, 'append-key')
    expect(result.current.replayPending).toBe(false)
    expect((await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending).toBeNull()
  })

  it('persists edit drafts to the thread record and skips persistence for history sources', async () => {
    const currentThread = threadFixture()
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(snapshotOf(currentThread))
    const { result } = renderHook(() => useTestController(currentThread.threadId), {
      wrapper,
    })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    act(() => result.current.setDraft([createTextPart('edit draft')]))
    // edit 来源写入该 Thread 的持久记录（IndexedDB 事务）。
    await waitFor(async () =>
      expect(draftText((await loadThreadDraft(TEST_USER_ID, THREAD_ID))?.parts ?? [])).toBe('edit draft'),
    )
    // history 来源（上下键浏览）不写记录：持久值原样保留。
    act(() => result.current.setDraft([createTextPart('history draft')], 'history'))
    expect(draftText(result.current.draft)).toBe('history draft')
    await waitFor(async () =>
      expect(draftText((await loadThreadDraft(TEST_USER_ID, THREAD_ID))?.parts ?? [])).toBe('edit draft'),
    )
  })

  it('starts a pure bound turn with its snapshot cursor and no owner/target', () => {
    const currentThread = threadFixture()
    const base = branchDraftFromThread(currentThread)
    const messagePlan = buildMessageBatchPlan({
      thread: currentThread,
      draft: base,
      parts: [createTextPart('hello')],
      createCommandId: () => 'message-id',
    })
    expect(messagePlan.turnRequest).not.toHaveProperty('owner')
    expect(messagePlan.turnRequest).not.toHaveProperty('target')
    expect(messagePlan.turnRequest).toEqual({
      expectedHeadEntryId: '101',
      agentId: currentThread.branchSettings!.agentId,
      modelOverride: { type: 'BUILTIN', modelId: MODEL_ID, variant: 'default' },
      contents: [{ type: 'TEXT', text: 'hello' }],
    })
  })

  it.each([
    ['THREAD_STOPPED', 'ai.runtime.command.disabled.compaction.threadStopped'],
    ['THREAD_BUSY', 'ai.runtime.command.disabled.compaction.threadBusy'],
    ['OWNERSHIP_BARRIER', 'ai.runtime.command.disabled.compaction.ownershipBarrier'],
    ['NO_RESOLVED_CONTEXT', 'ai.runtime.command.disabled.compaction.noResolvedContext'],
    ['EXECUTION_UNSUPPORTED', 'ai.runtime.command.disabled.compaction.executionUnsupported'],
    ['NOTHING_TO_COMPACT', 'ai.runtime.command.disabled.compaction.nothingToCompact'],
    ['UNKNOWN_REASON', 'ai.runtime.action.compactUnavailable'],
    ['XTHREAD_BUSY', 'ai.runtime.action.compactUnavailable'],
    ['THREAD_BUSY_EXTRA', 'ai.runtime.action.compactUnavailable'],
  ] as const)('localizes compaction conflict %s and preserves its detail', async (code, key) => {
    const idle = threadFixture({ sessionId: '12' })
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(snapshotOf(idle, { activeControlId: null }))
    const detail = `thread cannot be compacted manually: ${code}.`
    vi.mocked(harnessService.compactThread).mockRejectedValueOnce(
      new ApiError(detail, 409, 'conflict', undefined, 'MANUAL_COMPACTION_UNAVAILABLE'),
    )
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper: clientWrapper(client) })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    await act(async () => { await result.current.compactThread() })
    expect(harnessService.compactThread).toHaveBeenCalledTimes(1)
    expect(result.current.conflict).toMatchObject({
      reason: 'MANUAL_COMPACTION_UNAVAILABLE', detail: `${t(key)} (${detail})`,
    })
  })

  it('runs manual compaction with the bound Thread head, blocks busy, non-root and concurrent calls, and surfaces localized 409 conflict', async () => {
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(
      snapshotOf(threadFixture({ version: '7' }), { activeControlId: null }),
    )
    let resolveCompact!: (value: HarnessThreadCompactResultDTO) => void
    vi.mocked(harnessService.compactThread).mockImplementationOnce(
      () => new Promise<HarnessThreadCompactResultDTO>((resolve) => {
        resolveCompact = resolve
      }),
    )

    const client = new QueryClient({
      defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
    })
    const invalidateSpy = vi.spyOn(client, 'invalidateQueries')
    const { result } = renderHook(() => useTestController(THREAD_ID), {
      wrapper: clientWrapper(client),
    })
    await waitFor(() => expect(result.current.disabled).toBe(false))

    // pending 防重入：并发两次调用只发出一次 POST /compact 且携带绑定 Thread 的 head。
    let p1!: Promise<void>
    let p2!: Promise<void>
    act(() => {
      p1 = result.current.compactThread()
      p2 = result.current.compactThread()
    })
    expect(result.current.compactPending).toBe(true)
    await waitFor(() => expect(harnessService.compactThread).toHaveBeenCalledTimes(1))
    expect(harnessService.compactThread).toHaveBeenCalledWith(THREAD_ID, {
      expectedHeadEntryId: '101',
    })

    await act(async () => {
      resolveCompact({
        thread: threadFixture({ version: '8' }),
        controlId: '108',
        compactionStartEntryId: 'turn-8',
        childThreadId: null,
      })
      await Promise.all([p1, p2])
    })
    expect(result.current.compactPending).toBe(false)
    expect(invalidateSpy).toHaveBeenCalledWith(
      expect.objectContaining({ queryKey: ['threads', 'snapshot', THREAD_ID] }),
    )
    expect(invalidateSpy).toHaveBeenCalledWith(
      expect.objectContaining({ queryKey: ['threads', 'compaction-availability', THREAD_ID] }),
    )

    // 409 MANUAL_COMPACTION_UNAVAILABLE 与 STALE_VERSION 分别暴露到 conflict（且不静默丢失）。
    vi.mocked(harnessService.compactThread).mockRejectedValueOnce(
      new ApiError(
        'thread cannot be compacted manually: THREAD_BUSY',
        409,
        'conflict',
        undefined,
        'MANUAL_COMPACTION_UNAVAILABLE',
      ),
    )
    await act(async () => {
      await result.current.compactThread()
    })
    expect(result.current.conflict?.reason).toBe('MANUAL_COMPACTION_UNAVAILABLE')
    expect(result.current.conflict?.detail).toContain('THREAD_BUSY')
    act(() => result.current.dismissConflict())

    vi.mocked(harnessService.compactThread).mockRejectedValueOnce(
      new ApiError('stale compact version', 409, 'conflict', undefined, 'STALE_VERSION'),
    )
    await act(async () => {
      await result.current.compactThread()
    })
    expect(result.current.conflict?.reason).toBe('STALE_VERSION')
    expect(result.current.conflict?.detail).toContain('stale compact version')

    // A live turn blocks the request even when the controller is called directly.
    act(() => client.setQueryData(queryKeys.threads.snapshot(THREAD_ID), snapshotOf(threadFixture({
      version: '8', status: 'RUNNING',
    }))))
    await waitFor(() => expect(result.current.thread?.status).toBe('RUNNING'))
    await act(async () => { await result.current.compactThread() })
    expect(harnessService.compactThread).toHaveBeenCalledTimes(3)

    // 非执行根 Thread 不允许触发压缩。
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(
      snapshotOf(threadFixture({ threadId: THREAD_ID_2, parentThreadId: THREAD_ID }), { activeControlId: null }),
    )
    const child = renderHook(() => useTestController(THREAD_ID_2), {
      wrapper: clientWrapper(client),
    })
    await waitFor(() => expect(child.result.current.disabled).toBe(false))
    await act(async () => {
      await child.result.current.compactThread()
    })
    expect(harnessService.compactThread).toHaveBeenCalledTimes(3)
    expect(child.result.current.actionError).toBeTruthy()
    invalidateSpy.mockRestore()
  })

  it('guards a late stop success after rebind: invalidates the old thread but never mutates the new panel', async () => {
    let releaseStop: ((result: HarnessThreadStopResultDTO) => void) | null = null
    vi.mocked(harnessService.stopThread).mockImplementation(
      () =>
        new Promise<HarnessThreadStopResultDTO>((resolve) => {
          releaseStop = resolve
        }),
    )
    vi.mocked(harnessService.getThreadSnapshot).mockImplementation((threadId) =>
      Promise.resolve(snapshotOf(threadFixture({ threadId }))),
    )
    const client = new QueryClient({
      defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
    })
    const invalidateSpy = vi.spyOn(client, 'invalidateQueries')
    const { result, rerender } = renderHook(
      ({ tid }: { tid: string }) => useTestController(tid),
      { wrapper: clientWrapper(client), initialProps: { tid: THREAD_ID } },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))
    await act(async () => {
      void result.current.stopThread()
    })
    expect(result.current.stopReplayPending).toBe(true)
    rerender({ tid: THREAD_ID_2 })
    await act(async () => {
      releaseStop?.({
        status: 'STOPPED',
        thread: threadFixture({ threadId: THREAD_ID }),
        stoppedThreads: [],
      } as HarnessThreadStopResultDTO)
    })
    // 旧 Thread 的 snapshot 被失效；旧 sidecar 保留供返回后精确回放。
    expect(invalidateSpy).toHaveBeenCalledWith(
      expect.objectContaining({ queryKey: ['threads', 'snapshot', THREAD_ID] }),
    )
    expect(localStorage.getItem(pendingStopStorageKey(TEST_USER_ID, THREAD_ID))).not.toBeNull()
    // 新面板未受影响：无错误、无 cancelled 消息、无 replay 阻塞。
    expect(result.current.actionError).toBeNull()
    expect(draftText(result.current.draft)).toBe('')
    expect(result.current.stopReplayPending).toBe(false)
    invalidateSpy.mockRestore()
  })

  it('fences a late stop failure after rebind: known 409 clears the old sidecar without touching the new panel', async () => {
    let rejectStop: ((error: unknown) => void) | null = null
    vi.mocked(harnessService.stopThread).mockImplementation(
      () =>
        new Promise<HarnessThreadStopResultDTO>((_, reject) => {
          rejectStop = reject
        }),
    )
    vi.mocked(harnessService.getThreadSnapshot).mockImplementation((threadId) =>
      Promise.resolve(snapshotOf(threadFixture({ threadId }))),
    )
    const { result, rerender } = renderHook(
      ({ tid }: { tid: string }) => useTestController(tid),
      { wrapper, initialProps: { tid: THREAD_ID } },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))
    await act(async () => {
      void result.current.stopThread()
    })
    expect(localStorage.getItem(pendingStopStorageKey(TEST_USER_ID, THREAD_ID))).not.toBeNull()
    rerender({ tid: THREAD_ID_2 })
    await act(async () => {
      rejectStop?.(new ApiError('stale version', 409))
    })
    // 已知 409：旧 sidecar 被清除；迟到的错误不污染新面板。
    expect(localStorage.getItem(pendingStopStorageKey(TEST_USER_ID, THREAD_ID))).toBeNull()
    expect(result.current.actionError).toBeNull()
    expect(result.current.stopReplayPending).toBe(false)
  })

  it('fences a late non-conflict stop failure after rebind: no error surfaces on the new panel', async () => {
    let rejectStop: ((error: unknown) => void) | null = null
    vi.mocked(harnessService.stopThread).mockImplementation(
      () =>
        new Promise<HarnessThreadStopResultDTO>((_, reject) => {
          rejectStop = reject
        }),
    )
    vi.mocked(harnessService.getThreadSnapshot).mockImplementation((threadId) =>
      Promise.resolve(snapshotOf(threadFixture({ threadId }))),
    )
    const { result, rerender } = renderHook(
      ({ tid }: { tid: string }) => useTestController(tid),
      { wrapper, initialProps: { tid: THREAD_ID } },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))
    await act(async () => {
      void result.current.stopThread()
    })
    rerender({ tid: THREAD_ID_2 })
    await act(async () => {
      rejectStop?.(new Error('network lost'))
    })
    // 不确定失败保留旧 sidecar 供精确回放；新面板零污染。
    expect(localStorage.getItem(pendingStopStorageKey(TEST_USER_ID, THREAD_ID))).not.toBeNull()
    expect(result.current.actionError).toBeNull()
    expect(result.current.stopReplayPending).toBe(false)
  })

  it('treats RUNNING as working and IDLE with STOPPED control as idle', async () => {
    // RUNNING 表示活动未收敛；本例停止快照的活动事实是 IDLE，而非由 STOPPED 推断空闲。
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(
      snapshotOf(threadFixture({ threadId: THREAD_ID, status: 'RUNNING' })),
    )
    const { result } = renderHook(
      () => useTestController(THREAD_ID),
      { wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))
    expect(result.current.thread?.status).toBe('RUNNING')
    expect(result.current.working).toBe(true)

    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(
      snapshotOf(
        threadFixture({
          threadId: THREAD_ID_2,
          status: 'IDLE',
          executionControl: 'STOPPED',
        }),
      ),
    )
    const { result: result2 } = renderHook(
      () => useTestController(THREAD_ID_2),
      { wrapper },
    )
    await waitFor(() => expect(result2.current.disabled).toBe(false))
    expect(result2.current.thread?.status).toBe('IDLE')
    expect(result2.current.thread?.executionControl).toBe('STOPPED')
    expect(result2.current.working).toBe(false)
  })

  it('deferred send success: switches to thread B with draft/pending/inflight, late success clears origin sidecar without polluting B', async () => {
    // 测试意图：验证 Thread A 发送在途时切换至 Thread B，Thread B 具有自己的草稿与在途提交；
    // Thread A 发送成功返回后，只清除 Thread A 的持久化 sidecar，绝不清除或污染 Thread B 的草稿、pending 与 in-flight 锁
    const threadA = threadFixture({ threadId: THREAD_ID })
    const threadB = threadFixture({ threadId: THREAD_ID_2 })
    vi.mocked(harnessService.getThreadSnapshot).mockImplementation(async (tid) => {
      return snapshotOf(tid === THREAD_ID ? threadA : threadB)
    })

    const baseA = branchDraftFromThread(threadA)
    const baseB = branchDraftFromThread(threadB)

    let resolveSendA!: () => void
    const sendPromiseA = new Promise<HarnessTurnReceiptDTO>((resolve) => {
      resolveSendA = () => resolve(acceptedResponse(threadA))
    })
    let resolveSendB!: () => void
    const sendPromiseB = new Promise<HarnessTurnReceiptDTO>((resolve) => {
      resolveSendB = () => resolve(acceptedResponse(threadB))
    })

    vi.mocked(harnessService.sendThreadTurn).mockImplementation(async (threadId) => {
      if (threadId === THREAD_ID) {
        return sendPromiseA
      }
      return sendPromiseB
    })

    const { result, rerender } = renderHook(
      ({ tid }: { tid: string }) =>
        useTestController(tid, [], (parts) => {
          const curThread = tid === THREAD_ID_2 ? threadB : threadA
          const curBase = tid === THREAD_ID_2 ? baseB : baseA
          return buildBatchFor(curThread, curBase, curBase)(parts)
        }),
      { wrapper, initialProps: { tid: THREAD_ID } },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    // Thread A 提交消息
    act(() => result.current.setDraft([createTextPart('message A')]))
    let submitPromiseA!: Promise<void>
    act(() => {
      submitPromiseA = result.current.submitMessage()
    })
    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1))
    expect(result.current.pending).toBe(true)
    expect((await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending).not.toBeNull()

    // 切换至 Thread B
    rerender({ tid: THREAD_ID_2 })
    await waitFor(() => expect(result.current.thread?.threadId).toBe(THREAD_ID_2))

    // Thread B 不应该继承 Thread A 的 pending 状态
    expect(result.current.pending).toBe(false)

    // Thread B 输入草稿并提交消息
    act(() => result.current.setDraft([createTextPart('draft B')]))
    let submitPromiseB!: Promise<void>
    act(() => {
      submitPromiseB = result.current.submitMessage()
    })
    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(2))
    expect(result.current.pending).toBe(true)
    expect((await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID_2)).pending).not.toBeNull()

    // 此时 Thread A 的请求迟到返回成功
    await act(async () => {
      resolveSendA()
      await submitPromiseA
    })

    // 关键断言：
    // 1. Thread A 的 sidecar 成功被清理
    expect((await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending).toBeNull()
    // 2. Thread B 的 pending 状态与草稿绝未被 Thread A 的迟到成功清除或破坏
    expect(result.current.pending).toBe(true)
    expect((await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID_2)).pending).not.toBeNull()

    // 解决 Thread B 的请求
    await act(async () => {
      resolveSendB()
      await submitPromiseB
    })
    expect(result.current.pending).toBe(false)
    expect((await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID_2)).pending).toBeNull()
  })

  it('deferred send definite failure: switches to thread B, late definite failure clears origin sidecar and preserves origin draft without polluting B', async () => {
    // 测试意图：验证 Thread A 发送在途时切换至 Thread B，Thread A 遭遇确切业务失败（400）；
    // 迟到失败应清除 Thread A 的 pending sidecar，并将失败草稿保存在 Thread A 的 storage 中，
    // 绝不在 Thread B 面板上展示错误，也绝不覆盖 Thread B 当前编辑的草稿。
    const threadA = threadFixture({ threadId: THREAD_ID })
    const threadB = threadFixture({ threadId: THREAD_ID_2 })
    vi.mocked(harnessService.getThreadSnapshot).mockImplementation(async (tid) => {
      return snapshotOf(tid === THREAD_ID ? threadA : threadB)
    })

    let rejectSendA!: (err: unknown) => void
    const sendPromiseA = new Promise<HarnessTurnReceiptDTO>((_resolve, reject) => {
      rejectSendA = reject
    })

    vi.mocked(harnessService.sendThreadTurn).mockImplementation(async (threadId) => {
      if (threadId === THREAD_ID) {
        return sendPromiseA
      }
      return acceptedResponse(threadB)
    })

    const { result, rerender } = renderHook(
      ({ tid }: { tid: string }) =>
        useTestController(tid, [], (parts) => {
          const curThread = tid === THREAD_ID_2 ? threadB : threadA
          const curBase = branchDraftFromThread(curThread)
          return buildBatchFor(curThread, curBase, curBase)(parts)
        }),
      { wrapper, initialProps: { tid: THREAD_ID } },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    // Thread A 发送
    act(() => result.current.setDraft([createTextPart('failed msg A')]))
    let submitPromiseA!: Promise<void>
    act(() => {
      submitPromiseA = result.current.submitMessage()
    })
    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1))

    // 切换至 Thread B
    rerender({ tid: THREAD_ID_2 })
    await waitFor(() => expect(result.current.thread?.threadId).toBe(THREAD_ID_2))

    // 用户在 Thread B 输入新草稿
    act(() => result.current.setDraft([createTextPart('active draft on B')]))

    // Thread A 确切失败（400）
    await act(async () => {
      rejectSendA(new ApiError('message rejected', 400))
      await submitPromiseA.catch(() => undefined)
    })

    // 关键断言：
    // 1. Thread B 界面无错误
    expect(result.current.actionError).toBeNull()
    // 2. Thread B 的草稿仍是 active draft on B，未被 Thread A 失败草稿覆盖
    expect(draftText(result.current.draft)).toBe('active draft on B')
    // 3. Thread A 的 pending sidecar 被清除
    expect((await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending).toBeNull()
    // 4. Thread A 自己的持久记录中安全写回了失败草稿（不污染 Thread B）
    await waitFor(async () =>
      expect(draftText((await loadThreadDraft(TEST_USER_ID, THREAD_ID))?.parts ?? [])).toBe('failed msg A'),
    )
    expect(draftText((await loadThreadDraft(TEST_USER_ID, THREAD_ID_2))?.parts ?? [])).toBe('active draft on B')
  })

  it('deferred send unknown failure: switches to thread B, late unknown failure marks unknown sidecar and does not surface error on B', async () => {
    // 测试意图：验证 Thread A 发送在途时切换至 Thread B，Thread A 遭遇网络异常等未知结果（非确切失败）；
    // 迟到失败应保留 Thread A 的 unknown sidecar 供重试，绝不在 Thread B 暴露错误，也绝不覆盖 Thread B 草稿
    const threadA = threadFixture({ threadId: THREAD_ID })
    const threadB = threadFixture({ threadId: THREAD_ID_2 })
    vi.mocked(harnessService.getThreadSnapshot).mockImplementation(async (tid) => {
      return snapshotOf(tid === THREAD_ID ? threadA : threadB)
    })

    let rejectSendA!: (err: unknown) => void
    const sendPromiseA = new Promise<HarnessTurnReceiptDTO>((_resolve, reject) => {
      rejectSendA = reject
    })

    vi.mocked(harnessService.sendThreadTurn).mockImplementation(async (threadId) => {
      if (threadId === THREAD_ID) {
        return sendPromiseA
      }
      return acceptedResponse(threadB)
    })

    const { result, rerender } = renderHook(
      ({ tid }: { tid: string }) =>
        useTestController(tid, [], (parts) => {
          const curThread = tid === THREAD_ID_2 ? threadB : threadA
          const curBase = branchDraftFromThread(curThread)
          return buildBatchFor(curThread, curBase, curBase)(parts)
        }),
      { wrapper, initialProps: { tid: THREAD_ID } },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    // Thread A 发送
    act(() => result.current.setDraft([createTextPart('unknown msg A')]))
    let submitPromiseA!: Promise<void>
    act(() => {
      submitPromiseA = result.current.submitMessage()
    })
    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1))

    // 切换至 Thread B
    rerender({ tid: THREAD_ID_2 })
    await waitFor(() => expect(result.current.thread?.threadId).toBe(THREAD_ID_2))
    act(() => result.current.setDraft([createTextPart('B draft text')]))

    // Thread A 网络断开
    await act(async () => {
      rejectSendA(new TypeError('Network lost'))
      await submitPromiseA.catch(() => undefined)
    })

    // 断言：
    // 1. Thread B 无错误
    expect(result.current.actionError).toBeNull()
    // 2. Thread B 草稿完好
    expect(draftText(result.current.draft)).toBe('B draft text')
    // 3. Thread A sidecar 标记 unknownOutcome
    const pendingA = (await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending
    expect(pendingA).not.toBeNull()
    expect(pendingA?.unknownOutcome).toBe(true)
  })

  it('deferred send without cursor: switching to thread B never triggers an automatic retry', async () => {
    const threadA = threadFixture({ threadId: THREAD_ID, headEntryId: '101' })
    const threadB = threadFixture({ threadId: THREAD_ID_2 })
    vi.mocked(harnessService.getThreadSnapshot).mockImplementation(async (tid) =>
      snapshotOf(tid === THREAD_ID_2 ? threadB : threadA))

    vi.mocked(harnessService.sendThreadTurn).mockRejectedValueOnce(
      new ApiError('stale cursor', 409, 'conflict', undefined, 'TURN_HEAD_CHANGED'),
    )

    const { result, rerender } = renderHook(
      ({ tid }: { tid: string }) => {
        const curThread = tid === THREAD_ID_2 ? threadB : threadA
        const curBase = branchDraftFromThread(curThread)
        return useTestController(tid, [], buildBatchFor(curThread, curBase, curBase))
      },
      { wrapper, initialProps: { tid: THREAD_ID } },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    act(() => result.current.setDraft([createTextPart('retry msg')]))
    let submitPromise!: Promise<void>
    act(() => {
      submitPromise = result.current.submitMessage()
    })
    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1))
    rerender({ tid: THREAD_ID_2 })
    await waitFor(() => expect(result.current.thread?.threadId).toBe(THREAD_ID_2))
    await act(async () => {
      await submitPromise.catch(() => undefined)
    })

    expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1)
    expect(vi.mocked(harnessService.sendThreadTurn).mock.calls[0]?.[1]).toHaveProperty('expectedHeadEntryId', '101')
  })

  it('A -> B -> A switching: stale operation from epoch 0 does not clear or overwrite new state in epoch 2', async () => {
    // 测试意图：验证 A -> B -> A 重新绑定后，epoch 计数递增；来自 epoch 0 的旧迟到操作
    // 绝不清除 epoch 2 的 pendingMessage、绝不覆盖 epoch 2 的新草稿、也绝不释放 epoch 2 的锁
    const threadA = threadFixture({ threadId: THREAD_ID })
    const threadB = threadFixture({ threadId: THREAD_ID_2 })
    vi.mocked(harnessService.getThreadSnapshot).mockImplementation(async (tid) => {
      return snapshotOf(tid === THREAD_ID ? threadA : threadB)
    })

    let resolveSendEpoch0!: () => void
    const sendPromiseEpoch0 = new Promise<HarnessTurnReceiptDTO>((resolve) => {
      resolveSendEpoch0 = () => resolve(acceptedResponse(threadA))
    })
    let resolveSendEpoch2!: () => void
    const sendPromiseEpoch2 = new Promise<HarnessTurnReceiptDTO>((resolve) => {
      resolveSendEpoch2 = () => resolve(acceptedResponse(threadA))
    })

    let callCount = 0
    vi.mocked(harnessService.sendThreadTurn).mockImplementation(async () => {
      callCount += 1
      if (callCount === 1) {
        return sendPromiseEpoch0
      }
      return sendPromiseEpoch2
    })

    const { result, rerender } = renderHook(
      ({ tid }: { tid: string }) =>
        useTestController(tid, [], (parts) => {
          const curThread = tid === THREAD_ID_2 ? threadB : threadA
          const curBase = branchDraftFromThread(curThread)
          return buildBatchFor(curThread, curBase, curBase)(parts)
        }),
      { wrapper, initialProps: { tid: THREAD_ID } },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    // epoch 0: Thread A 发送
    act(() => result.current.setDraft([createTextPart('message in epoch 0')]))
    let submitPromiseEpoch0!: Promise<void>
    act(() => {
      submitPromiseEpoch0 = result.current.submitMessage()
    })
    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1))
    expect(result.current.pending).toBe(true)

    // 切到 Thread B (epoch 1)
    rerender({ tid: THREAD_ID_2 })
    await waitFor(() => expect(result.current.thread?.threadId).toBe(THREAD_ID_2))
    expect(result.current.pending).toBe(false)

    // 切回 Thread A (epoch 2)
    rerender({ tid: THREAD_ID })
    await waitFor(() => expect(result.current.thread?.threadId).toBe(THREAD_ID))

    // 验证：维持既有未决 sidecar，不允许直接发送新消息
    await waitFor(() => expect(result.current.replayPending).toBe(true))
    act(() => result.current.setDraft([createTextPart('blocked message')]))
    await act(async () => {
      await result.current.submitMessage()
    })
    expect(result.current.actionError).not.toBeNull()

    // 显式放弃未决消息，然后发起 epoch 2 的新请求
    await act(async () => result.current.abandonPendingMessage())
    expect(result.current.replayPending).toBe(false)

    act(() => result.current.setDraft([createTextPart('message in epoch 2')]))
    let submitPromiseEpoch2!: Promise<void>
    act(() => {
      submitPromiseEpoch2 = result.current.submitMessage()
    })
    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(2))
    expect(result.current.pending).toBe(true)
    const newSidecar = (await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending
    expect(newSidecar).not.toBeNull()
    expect(draftText(newSidecar?.localDraft ?? [])).toBe('message in epoch 2')

    // 真实 deferred 旧结果与新请求交叠：来自 epoch 0 的请求迟到返回
    await act(async () => {
      resolveSendEpoch0()
      await submitPromiseEpoch0
    })

    // 关键断言：
    // 1. 旧 operation 成功绝不能清除 epoch 2 的新 sidecar (storage 清理比较了 request identity)
    const preservedSidecar = (await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending
    expect(preservedSidecar).not.toBeNull()
    expect(draftText(preservedSidecar?.localDraft ?? [])).toBe('message in epoch 2')
    // 2. 旧 operation 的 finally 绝不能释放 epoch 2 的新 lock 或误扣减 counter
    expect(result.current.pending).toBe(true)
    expect(result.current.replayPending).toBe(true)

    // 结束 epoch 2 的请求
    await act(async () => {
      resolveSendEpoch2()
      await submitPromiseEpoch2
    })
    expect(result.current.pending).toBe(false)
    expect((await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending).toBeNull()
  })

  it('A -> B -> A switching: stale failed operation does not overwrite new sidecar or new stored draft', async () => {
    // 测试意图：验证 A -> B -> A 切回后发出新请求，来自旧 epoch 0 的失败操作（无论 definite 还是 unknown）
    // 绝不覆盖同 Thread 当前已存在的新 sidecar，也绝不覆盖同 Thread 正在编辑的新草稿
    const threadA = threadFixture({ threadId: THREAD_ID })
    const threadB = threadFixture({ threadId: THREAD_ID_2 })
    vi.mocked(harnessService.getThreadSnapshot).mockImplementation(async (tid) => {
      return snapshotOf(tid === THREAD_ID ? threadA : threadB)
    })

    let rejectSendEpoch0!: (err: unknown) => void
    const sendPromiseEpoch0 = new Promise<HarnessTurnReceiptDTO>((_resolve, reject) => {
      rejectSendEpoch0 = reject
    })
    let resolveSendEpoch2!: () => void
    const sendPromiseEpoch2 = new Promise<HarnessTurnReceiptDTO>((resolve) => {
      resolveSendEpoch2 = () => resolve(acceptedResponse(threadA))
    })

    let callCount = 0
    vi.mocked(harnessService.sendThreadTurn).mockImplementation(async () => {
      callCount += 1
      if (callCount === 1) {
        return sendPromiseEpoch0
      }
      return sendPromiseEpoch2
    })

    const { result, rerender } = renderHook(
      ({ tid }: { tid: string }) =>
        useTestController(tid, [], (parts) => {
          const curThread = tid === THREAD_ID_2 ? threadB : threadA
          const curBase = branchDraftFromThread(curThread)
          return buildBatchFor(curThread, curBase, curBase)(parts)
        }),
      { wrapper, initialProps: { tid: THREAD_ID } },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    // epoch 0 发送
    act(() => result.current.setDraft([createTextPart('old message in epoch 0')]))
    let submitPromiseEpoch0!: Promise<void>
    act(() => {
      submitPromiseEpoch0 = result.current.submitMessage()
    })
    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1))

    // 切到 Thread B 再切回 Thread A
    rerender({ tid: THREAD_ID_2 })
    await waitFor(() => expect(result.current.thread?.threadId).toBe(THREAD_ID_2))
    rerender({ tid: THREAD_ID })
    await waitFor(() => expect(result.current.thread?.threadId).toBe(THREAD_ID))

    // 放弃旧未决并发送 epoch 2 新请求
    await waitFor(() => expect(result.current.replayPending).toBe(true))
    await act(async () => result.current.abandonPendingMessage())
    act(() => result.current.setDraft([createTextPart('new message in epoch 2')]))
    let submitPromiseEpoch2!: Promise<void>
    act(() => {
      submitPromiseEpoch2 = result.current.submitMessage()
    })
    await waitFor(() => expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(2))

    // 此时 epoch 0 遭遇未知异常（网络断开）失败
    await act(async () => {
      rejectSendEpoch0(new TypeError('network failed'))
      await submitPromiseEpoch0.catch(() => undefined)
    })

    // 关键断言：
    // 1. 旧 unknown 失败绝不覆盖同 Thread 正在在途的新 sidecar
    const storedSidecar = (await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending
    expect(storedSidecar).not.toBeNull()
    expect(draftText(storedSidecar?.localDraft ?? [])).toBe('new message in epoch 2')
    // 2. 当前 UI 内存中的新在途 pending 依然处于正常在途状态，未被旧 failure 污染
    expect(result.current.pendingMessage?.unknownOutcome).toBe(false)
    expect(draftText(result.current.pendingMessage?.localDraft ?? [])).toBe('new message in epoch 2')
    // 3. 新在途操作不受旧 failure 影响，lock 未被释放
    expect(result.current.pending).toBe(true)

    // 解决 epoch 2
    await act(async () => {
      resolveSendEpoch2()
      await submitPromiseEpoch2
    })
    expect(result.current.pending).toBe(false)
    expect((await loadBoundPendingMessage(TEST_USER_ID, THREAD_ID)).pending).toBeNull()
  })

  it('A -> B -> A switching: stale compact success from epoch 0 does not clear current conflict in epoch 2', async () => {
    const threadA = threadFixture({ threadId: THREAD_ID })
    const threadB = threadFixture({ threadId: THREAD_ID_2 })
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    vi.mocked(harnessService.getThreadSnapshot).mockImplementation(async (tid) => {
      return snapshotOf(tid === THREAD_ID ? threadA : threadB, { activeControlId: null })
    })

    let resolveCompactEpoch0!: (res: HarnessThreadCompactResultDTO) => void
    const compactPromiseEpoch0 = new Promise<HarnessThreadCompactResultDTO>((resolve) => {
      resolveCompactEpoch0 = resolve
    })
    vi.mocked(harnessService.compactThread).mockImplementationOnce(async () => compactPromiseEpoch0)

    const { result, rerender } = renderHook(
      ({ tid }: { tid: string }) => useTestController(tid),
      { wrapper: clientWrapper(client), initialProps: { tid: THREAD_ID } },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    let compactActionEpoch0!: Promise<void>
    act(() => {
      compactActionEpoch0 = result.current.compactThread()
    })
    await waitFor(() => expect(harnessService.compactThread).toHaveBeenCalledTimes(1))

    rerender({ tid: THREAD_ID_2 })
    await waitFor(() => expect(result.current.thread?.threadId).toBe(THREAD_ID_2))
    rerender({ tid: THREAD_ID })
    await waitFor(() => expect(result.current.thread?.threadId).toBe(THREAD_ID))

    vi.mocked(harnessService.compactThread).mockRejectedValueOnce(
      new ApiError('stale conflict', 409, 'conflict', undefined, 'STALE_VERSION'),
    )
    await act(async () => { await result.current.compactThread() })
    expect(result.current.conflict?.reason).toBe('STALE_VERSION')

    await act(async () => {
      resolveCompactEpoch0({
        thread: threadFixture({ threadId: THREAD_ID, version: '1' }),
        controlId: '104',
        compactionStartEntryId: 't1',
        childThreadId: null,
      })
      await compactActionEpoch0
    })

    expect(result.current.conflict?.reason).toBe('STALE_VERSION')
  })

})

/**
 * 草稿恢复与回执合并的行为契约。
 *
 * IndexedDB 事务时机与失败无法在 jsdom 中确定性地延迟或失败，因此这些用例逐个
 * 覆盖存储边界 mock；草稿保存、快照与 Stop 流程仍走真实实现。每个用例开始时
 * mock 都已重置回真实实现（resetControllerTestEnvironment），覆盖不会泄漏。
 */
describe('useAgentThreadController draft restore', () => {
  beforeEach(resetControllerTestEnvironment)

  it('never writes a late receipt merge into a thread bound after the Stop started', async () => {
    const gate = deferred<StopReceiptMergeResult>()
    applyStopReceiptMock.mockReturnValue(gate.promise)
    vi.mocked(harnessService.stopThread).mockResolvedValue({
      status: 'STOPPED',
      thread: threadFixture(),
      stoppedThreads: [stopReceipt(THREAD_ID, 'stop-late', [cancelledUserMessage(1, 'cancelled')])],
    } as HarnessThreadStopResultDTO)

    const { result, rerender } = renderHook(
      ({ threadId }: { threadId: string }) => useTestController(threadId),
      { initialProps: { threadId: THREAD_ID }, wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))
    act(() => result.current.setDraft([createTextPart('draft on A')]))

    let stopPromise: Promise<void> | undefined
    act(() => {
      stopPromise = result.current.stopThread()
    })
    await waitFor(() => expect(applyStopReceiptMock).toHaveBeenCalledTimes(1))

    // Stop 响应已返回、回执合并仍在途时重绑到另一个 Thread 并输入自己的草稿。
    rerender({ threadId: THREAD_ID_2 })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    act(() => result.current.setDraft([createTextPart('draft on B')]))

    await act(async () => {
      gate.resolve(recordOf(THREAD_ID, [createTextPart('cancelled')], ['stop-late']))
      await stopPromise
    })

    // 旧 Thread 的合并结果绝不写进新 Thread 的编辑区。
    expect(draftText(result.current.draft)).toBe('draft on B')
    expect(await readDraftText(THREAD_ID_2)).toBe('draft on B')
    expect(await readDraftText(THREAD_ID)).toBe('draft on A')
  })

  it('keeps the newly bound thread stop marker when the previous thread stop completes late', async () => {
    // 测试意图：A 的 Stop 已成功但回执合并仍挂起时宿主强制切到 B，B 立刻发起自己的 Stop
    // 且结果未知（保留 pending 与 sidecar）。A 的 late completion 只能清理 A 自己的 sidecar，
    // 绝不能让 B 看起来「没有未决 Stop」，否则 B 的下一次 Stop 会铸新 id 而不是精确重放。
    const gate = deferred<StopReceiptMergeResult>()
    applyStopReceiptMock.mockReturnValue(gate.promise)
    vi.mocked(harnessService.stopThread)
      // A：真实响应已返回，回执合并被 gate 扣住
      .mockResolvedValueOnce({
        status: 'STOPPED',
        thread: threadFixture(),
        stoppedThreads: [stopReceipt(THREAD_ID, 'stop-a', [cancelledUserMessage(1, 'cancelled on A')])],
      } as HarnessThreadStopResultDTO)
      // B：网络未知失败，pending 与 sidecar 必须保留
      .mockRejectedValueOnce(new Error('network connection lost'))

    const { result, rerender } = renderHook(
      ({ threadId }: { threadId: string }) => useTestController(threadId),
      { initialProps: { threadId: THREAD_ID }, wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))

    let stopOnA: Promise<void> | undefined
    act(() => {
      stopOnA = result.current.stopThread()
    })
    await waitFor(() => expect(applyStopReceiptMock).toHaveBeenCalledTimes(1))

    // 宿主强制重绑到 B：B 的 snapshot 与 A 的 basis 不同，A 的待决操作在这里退役。
    rerender({ threadId: THREAD_ID_2 })
    await waitFor(() => expect(result.current.disabled).toBe(false))

    // B 发起自己的 Stop，结果未知：pending 与 sidecar 保留下来供精确重放。
    await act(async () => {
      await result.current.stopThread()
    })
    await waitFor(() => expect(result.current.stopReplayPending).toBe(true))
    const pendingOnB = loadPendingStop(TEST_USER_ID, THREAD_ID_2)
    expect(pendingOnB).not.toBeNull()

    // 放行 A 的迟到回执合并：只能清理 A 自己的 sidecar 与状态，不得触碰 B 的待决标记。
    await act(async () => {
      gate.resolve(recordOf(THREAD_ID, [createTextPart('cancelled on A')], ['stop-a']))
      await stopOnA
    })

    expect(result.current.stopReplayPending).toBe(true)
    expect(loadPendingStop(TEST_USER_ID, THREAD_ID_2)).toEqual(pendingOnB)
    // A 自己的未知操作本来就不存在（它已成功），其 sidecar 保持为空。
    expect(loadPendingStop(TEST_USER_ID, THREAD_ID)).toBeNull()
  })

  it('keeps a newer parent draft conflict when a mixed Stop batch finishes its child late', async () => {
    const parent = stopReceipt(THREAD_ID, 'stop-tree', [])
    const child = stopReceipt(THREAD_ID_2, parent.stopRequestId, [])
    const newer = stopReceipt(THREAD_ID, WIRE_STOP_REQUEST_ID, [cancelledUserMessage(1, 'newer')])
    const gate = deferred<void>()
    const store = await vi.importActual<typeof import('@/features/thread/runtime/state/thread-draft-store')>(
      '@/features/thread/runtime/state/thread-draft-store',
    )
    applyStopReceiptMock.mockImplementation(async (userId, receipt) => {
      if (receipt.threadId === THREAD_ID_2) await gate.promise
      return store.applyStopReceipt(userId, receipt)
    })
    vi.mocked(harnessService.stopThread).mockResolvedValueOnce({
      status: 'STOPPED', thread: threadFixture(), stoppedThreads: [parent, child],
    } as HarnessThreadStopResultDTO)
    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper: clientWrapper(testClient()) })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    let stop: Promise<void> | undefined
    act(() => { stop = result.current.stopThread() })
    await waitFor(() => expect(applyStopReceiptMock).toHaveBeenCalledWith(TEST_USER_ID, child))

    // 父回执已处理、子回执尚未完成时，另一标签先恢复新内容，当前编辑被拒写。
    const protectedRecord = await store.applyStopReceipt(TEST_USER_ID, newer)
    expect(protectedRecord.appliedStopRequestIds).toEqual([parent.stopRequestId, newer.stopRequestId])
    act(() => result.current.setDraft([createTextPart('local')]))
    const conflict = t('ai.runtime.action.draftWriteConflict')
    await waitFor(() => expect(result.current.draftRestoreError).toBe(conflict))
    await act(async () => {
      gate.resolve()
      await stop
    })
    expect(result.current.draftRestoreError).toBe(conflict)
    expect(draftText(result.current.draft)).toBe('local')
    expect(await loadThreadDraft(TEST_USER_ID, THREAD_ID)).toEqual(protectedRecord)

    await deliverReceipt(newer, THREAD_ID)
    await waitFor(() => expect(result.current.draftRestoreError).toBeNull())
    expect(draftText(result.current.draft)).toBe('newer\n\nlocal')
    expect(await readDraftText(THREAD_ID)).toBe('newer\n\nlocal')
  })

  it('keeps a newer user edit when the receipt merge resolves late and still persists both', async () => {
    const gate = deferred<StopReceiptMergeResult>()
    applyStopReceiptMock.mockReturnValue(gate.promise)
    vi.mocked(harnessService.stopThread).mockResolvedValue({
      status: 'STOPPED',
      thread: threadFixture(),
      stoppedThreads: [stopReceipt(THREAD_ID, 'stop-edit', [cancelledUserMessage(1, 'cancelled')])],
    } as HarnessThreadStopResultDTO)

    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    act(() => result.current.setDraft([createTextPart('draft before stop')]))

    let stopPromise: Promise<void> | undefined
    act(() => {
      stopPromise = result.current.stopThread()
    })
    await waitFor(() => expect(applyStopReceiptMock).toHaveBeenCalledTimes(1))

    // 合并入队之后用户继续编辑：迟到的合并结果不得覆盖这段新输入。
    act(() => result.current.setDraft([createTextPart('newer user edit')]))

    await act(async () => {
      gate.resolve(recordOf(THREAD_ID, [createTextPart('cancelled\n\n')], ['stop-edit']))
      await stopPromise
    })

    expect(draftText(result.current.draft)).toBe('cancelled\n\nnewer user edit')
    await waitFor(async () => {
      expect(await readDraftText(THREAD_ID)).toBe('cancelled\n\nnewer user edit')
    })
  })

  it('merges concurrent HTTP and snapshot deliveries once when the editor has newer input', async () => {
    const gate = deferred<StopReceiptMergeResult>()
    const receipt = stopReceipt(THREAD_ID, WIRE_STOP_REQUEST_ID, [cancelledUserMessage(1, 'cancelled')])
    applyStopReceiptMock.mockReturnValue(gate.promise)
    vi.mocked(harnessService.stopThread).mockResolvedValue({
      status: 'STOPPED', thread: threadFixture(), stoppedThreads: [receipt],
    } as HarnessThreadStopResultDTO)
    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))

    let stopping: Promise<void> | undefined
    act(() => { stopping = result.current.stopThread() })
    await waitFor(() => expect(applyStopReceiptMock).toHaveBeenCalledTimes(1))
    await deliverReceipt(receipt, THREAD_ID)
    await waitFor(() => expect(applyStopReceiptMock).toHaveBeenCalledTimes(2))
    act(() => result.current.setDraft([createTextPart('new edit')]))
    await act(async () => {
      gate.resolve(recordOf(THREAD_ID, [createTextPart('cancelled')], [receipt.stopRequestId]))
      await stopping
    })
    expect(draftText(result.current.draft)).toBe('cancelled\n\nnew edit')
  })

  it.each([false, true])('settles Stop across Activity visibility changes (reopen before merge: %s)', async (reopenBeforeMerge) => {
    const gate = deferred<StopReceiptMergeResult>()
    const receipt = stopReceipt(THREAD_ID, WIRE_STOP_REQUEST_ID, [])
    applyStopReceiptMock.mockReturnValue(gate.promise)
    vi.mocked(harnessService.stopThread).mockResolvedValue({
      status: 'STOPPED', thread: threadFixture(), stoppedThreads: [receipt],
    } as HarnessThreadStopResultDTO)
    let mode: 'visible' | 'hidden' = 'visible'
    const { result, rerender } = renderHook(() => useTestController(THREAD_ID), {
      wrapper: ({ children }) => wrapper({ children: <Activity mode={mode}>{children}</Activity> }),
    })
    await waitFor(() => expect(result.current.disabled).toBe(false))

    let stopping: Promise<void> | undefined
    act(() => { stopping = result.current.stopThread() })
    await waitFor(() => expect(applyStopReceiptMock).toHaveBeenCalledTimes(1))
    expect(result.current.stopPhase).toBe('requesting')
    mode = 'hidden'
    rerender()
    if (reopenBeforeMerge) {
      mode = 'visible'
      rerender()
      expect(result.current.disabled).toBe(false)
      act(() => result.current.setDraft([createTextPart('edit while Stop is settling')]))
    }
    await act(async () => {
      gate.resolve(recordOf(THREAD_ID, [], [receipt.stopRequestId]))
      await stopping
    })
    if (!reopenBeforeMerge) {
      mode = 'visible'
      rerender()
    }
    await waitFor(() => expect(result.current.stopPhase).toBe('idle'))
    expect(result.current.stopPending).toBe(false)
    expect(result.current.stopBlocksInput).toBe(false)
    if (reopenBeforeMerge) {
      expect(draftText(result.current.draft)).toBe('edit while Stop is settling')
    }
  })

  it('aligns the editor with the record of a receipt already merged by another tab', async () => {
    // 另一个标签页已完成合并：这里只能拿到既有记录，仍以记录对齐，且同一回执集合只处理一次。
    applyStopReceiptMock.mockResolvedValue(
      recordOf(THREAD_ID, [createTextPart('cancelled once\n\nother tab draft')], ['stop-shared']),
    )
    const receipt = stopReceipt(THREAD_ID, 'stop-shared', [cancelledUserMessage(1, 'cancelled once')])
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(
      snapshotOf(threadFixture(), { stopReceipts: [receipt] }),
    )

    const { result, rerender } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    expect(draftText(result.current.draft)).toBe('cancelled once\n\nother tab draft')

    rerender()
    await act(async () => {
      await Promise.resolve()
    })
    expect(applyStopReceiptMock).toHaveBeenCalledTimes(1)
  })

  it('neither reverts nor duplicates an editor edit when the same receipt arrives twice', async () => {
    // Stop 响应与快照双通道投递同一回执：第二次投递在用户继续编辑之后才落地，
    // 既不得把编辑区回退到记录里的旧内容，也不得重复追加回填文本。
    const receipt = stopReceipt(
      THREAD_ID,
      'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
      [cancelledUserMessage(1, 'cancelled')],
    )
    // 初始 HTTP 快照没有回执；相同回执稍后通过权威 WS snapshot 到达。
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValueOnce(snapshotOf(threadFixture()))
    vi.mocked(harnessService.stopThread).mockResolvedValue({
      status: 'STOPPED',
      thread: threadFixture(),
      stoppedThreads: [receipt],
    } as HarnessThreadStopResultDTO)
    const secondDelivery = deferred<ThreadDraftRecord>()
    applyStopReceiptMock
      // Stop 响应通道：本次事务完成合并，记录包含回填内容与当时的草稿。
      .mockResolvedValueOnce(
        recordOf(THREAD_ID, [createTextPart('cancelled\n\ndraft before stop')], [receipt.stopRequestId]),
      )
      // 快照通道：重复投递（在途）。
      .mockReturnValueOnce(secondDelivery.promise)

    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    const socket = realtimeSockets.openLatest()
    act(() => result.current.setDraft([createTextPart('draft before stop')]))

    await act(async () => {
      await result.current.stopThread()
    })
    expect(draftText(result.current.draft)).toBe('cancelled\n\ndraft before stop')
    expect(applyStopReceiptMock).toHaveBeenCalledTimes(1)
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValueOnce(
      wireSnapshotOf(threadFixture({ version: '1' }), { stopReceipts: [receipt] }),
    )
    act(() => socket.emitServer({
      type: 'snapshot-ref',
      resource: { kind: 'thread', id: THREAD_ID },
      fingerprint: 'a'.repeat(64),
      version: '1',
    }))
    await waitFor(() => expect(applyStopReceiptMock).toHaveBeenCalledTimes(2))
    // 重复投递仍在途时用户继续编辑。
    act(() => result.current.setDraft([
      createTextPart('cancelled\n\ndraft before stop\n\nnewer edit'),
    ]))

    await act(async () => {
      // 重复投递返回的是合并当时的记录（不含随后编辑）。
      secondDelivery.resolve(
        recordOf(THREAD_ID, [createTextPart('cancelled\n\ndraft before stop')], [receipt.stopRequestId]),
      )
      await Promise.resolve()
    })

    const text = draftText(result.current.draft)
    expect(text).toBe('cancelled\n\ndraft before stop\n\nnewer edit')
    expect(text.match(/cancelled/g) ?? []).toHaveLength(1)
  })

  it('counts a late failed duplicate as restored only on the observed branch', async () => {
    const parent = stopReceipt(THREAD_ID, WIRE_STOP_REQUEST_ID, [cancelledUserMessage(1, 'parent')])
    const child = stopReceipt(THREAD_ID_2, parent.stopRequestId, [])
    const input = {
      userId: TEST_USER_ID, threadId: THREAD_ID, initialParts: [], stopReceipts: [],
      boundThreadIdRef: { current: THREAD_ID }, bindingEpochRef: { current: 1 },
      isStillBound: () => true, setActionError: vi.fn(),
    }
    const { result } = renderHook(() => useThreadDraftRecord(input))
    const gate = deferred<StopReceiptMergeResult>()
    applyStopReceiptMock.mockReturnValueOnce(gate.promise)
    await act(async () => {
      const late = result.current.applyStopReceipts([parent], THREAD_ID, 1)
      expect(await result.current.applyStopReceipts([parent], THREAD_ID, 1)).toBe(true)
      gate.reject(new Error('late transaction failed'))
      expect(await late).toBe(true)
    })
    expect(result.current.draftRestoreError).toBeNull()
    expect(draftText(result.current.draft).trim()).toBe('parent')
    applyStopReceiptMock.mockRejectedValueOnce(new Error('child transaction failed'))
    await act(async () => {
      expect(await result.current.applyStopReceipts([child], THREAD_ID, 1)).toBe(false)
    })
    expect(result.current.draftRestoreError).toBe(t('ai.runtime.action.draftRestoreFailed'))
  })

  it.each([
    { parentFailed: true, snapshotFailed: false },
    { parentFailed: false, snapshotFailed: false },
    { parentFailed: false, snapshotFailed: true },
  ])('keeps a failed child across parent snapshot compensation %o', async ({ parentFailed, snapshotFailed }) => {
    const parent = stopReceipt(THREAD_ID, WIRE_STOP_REQUEST_ID, [cancelledUserMessage(1, 'parent')])
    const child = stopReceipt(THREAD_ID_2, parent.stopRequestId, [cancelledUserMessage(2, 'child')])
    const store = await vi.importActual<typeof import('@/features/thread/runtime/state/thread-draft-store')>(
      '@/features/thread/runtime/state/thread-draft-store',
    )
    const compensated = deferred<void>()
    if (parentFailed) {
      applyStopReceiptMock.mockRejectedValueOnce(new Error('parent transaction failed'))
    } else {
      applyStopReceiptMock.mockImplementationOnce(store.applyStopReceipt)
    }
    applyStopReceiptMock.mockRejectedValueOnce(new Error('child transaction failed'))
      .mockImplementationOnce(async (userId, receipt) => {
        if (snapshotFailed) {
          compensated.resolve()
          throw new Error('duplicate snapshot transaction failed')
        }
        const record = await store.applyStopReceipt(userId, receipt)
        compensated.resolve()
        return record
      })
    vi.mocked(harnessService.stopThread).mockResolvedValueOnce({
      status: 'STOPPED', thread: threadFixture(), stoppedThreads: [parent, child],
    } as HarnessThreadStopResultDTO)
    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper: clientWrapper(testClient()) })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    await act(async () => { await result.current.stopThread() })
    const failure = t('ai.runtime.action.draftRestoreFailed')
    expect(result.current.draftRestoreError).toBe(failure)
    await deliverReceipt(parent, THREAD_ID)
    await waitFor(() => expect(applyStopReceiptMock).toHaveBeenCalledTimes(3))
    await act(async () => { await compensated.promise })
    expect(draftText(result.current.draft).trim()).toBe('parent')
    expect(result.current.draftRestoreError).toBe(failure)
    expect(await readDraftText(THREAD_ID_2)).toBe('')

    act(() => result.current.retryDraftRestore())
    await waitFor(() => expect(result.current.draftRestoreError).toBeNull())
    expect(applyStopReceiptMock).toHaveBeenCalledTimes(4)
    expect(applyStopReceiptMock).toHaveBeenLastCalledWith(TEST_USER_ID, child)
    expect((await readDraftText(THREAD_ID_2)).trim()).toBe('child')
    expect(draftText(result.current.draft).trim()).toBe('parent')
  })

  it('retains failures from distinct Stop requests only until rebind', async () => {
    const first = stopReceipt(THREAD_ID, 'stop-first', [cancelledUserMessage(1, 'first')])
    const second = stopReceipt(THREAD_ID, WIRE_STOP_REQUEST_ID, [cancelledUserMessage(2, 'second')])
    applyStopReceiptMock.mockRejectedValue(new Error('transaction failed'))
    vi.mocked(harnessService.stopThread).mockResolvedValueOnce({
      status: 'STOPPED', thread: threadFixture(), stoppedThreads: [first],
    } as HarnessThreadStopResultDTO)
    const { result, rerender } = renderHook(
      ({ threadId }) => useTestController(threadId),
      { initialProps: { threadId: THREAD_ID }, wrapper: clientWrapper(testClient()) },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))
    await act(async () => { await result.current.stopThread() })
    await deliverReceipt(second, THREAD_ID)
    await waitFor(() => expect(applyStopReceiptMock).toHaveBeenCalledTimes(2))
    await act(async () => { result.current.retryDraftRestore() })
    expect(applyStopReceiptMock.mock.calls.slice(2)).toEqual([[TEST_USER_ID, first], [TEST_USER_ID, second]])
    expect(result.current.draftRestoreError).toBe(t('ai.runtime.action.draftRestoreFailed'))

    rerender({ threadId: THREAD_ID_2 })
    expect(result.current.draftRestoreError).toBeNull()
    await act(async () => { result.current.retryDraftRestore() })
    expect(applyStopReceiptMock).toHaveBeenCalledTimes(4)
  })

  it('surfaces a failed receipt merge, keeps the receipt, and restores it on manual retry', async () => {
    applyStopReceiptMock.mockRejectedValueOnce(new Error('IndexedDB transaction failed'))
    vi.mocked(harnessService.stopThread).mockResolvedValue({
      status: 'STOPPED',
      thread: threadFixture(),
      stoppedThreads: [
        stopReceipt(THREAD_ID, 'stop-retry', [cancelledUserMessage(1, 'cancelled once')]),
      ],
    } as HarnessThreadStopResultDTO)

    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    act(() => result.current.setDraft([createTextPart('draft before stop')]))

    await act(async () => {
      await result.current.stopThread()
    })

    // Stop 已完成（不是 stopFailed），只有草稿恢复失败对用户可见。
    expect(result.current.pendingMessage).toBeNull()
    expect(result.current.actionError).toBeNull()
    expect(result.current.draftRestoreError).toBe(t('ai.runtime.action.draftRestoreFailed'))
    expect(draftText(result.current.draft)).toBe('draft before stop')

    applyStopReceiptMock.mockResolvedValue(
      recordOf(THREAD_ID, [createTextPart('cancelled once\n\n')], ['stop-retry']),
    )
    await act(async () => {
      result.current.retryDraftRestore()
    })
    await waitFor(() => expect(result.current.draftRestoreError).toBeNull())
    expect(applyStopReceiptMock).toHaveBeenCalledTimes(2)
    expect(draftText(result.current.draft)).toBe('cancelled once\n\n')
  })

  it('does not auto-retry a failed snapshot receipt but allows another manual retry', async () => {
    applyStopReceiptMock.mockRejectedValue(new Error('IndexedDB transaction failed'))
    const receipt = stopReceipt(THREAD_ID, 'stop-auto', [cancelledUserMessage(1, 'cancelled once')])
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(
      snapshotOf(threadFixture(), { stopReceipts: [receipt] }),
    )

    const { result, rerender } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() =>
      expect(result.current.draftRestoreError).toBe(t('ai.runtime.action.draftRestoreFailed')))
    expect(applyStopReceiptMock).toHaveBeenCalledTimes(1)

    rerender()
    rerender()
    await act(async () => {
      await Promise.resolve()
    })
    expect(applyStopReceiptMock).toHaveBeenCalledTimes(1)

    applyStopReceiptMock.mockResolvedValue(
      recordOf(THREAD_ID, [createTextPart('cancelled once')], ['stop-auto']),
    )
    await act(async () => {
      result.current.retryDraftRestore()
    })
    await waitFor(() => expect(result.current.draftRestoreError).toBeNull())
    expect(applyStopReceiptMock).toHaveBeenCalledTimes(2)
    expect(draftText(result.current.draft)).toBe('cancelled once')
  })

  it('ignores a stale-save completion that lands after the binding moved to another thread', async () => {
    // 旧 Thread 的在途整份写入随后被判陈旧：绝不改新 Thread 的 refs、提示与回执收尾。
    const gate = deferred<DraftSaveOutcome>()
    saveThreadDraftPartsMock.mockReturnValueOnce(gate.promise)

    const { result, rerender } = renderHook(
      ({ threadId }: { threadId: string }) => useTestController(threadId),
      { initialProps: { threadId: THREAD_ID }, wrapper },
    )
    await waitFor(() => expect(result.current.disabled).toBe(false))
    act(() => result.current.setDraft([createTextPart('old thread edit')]))

    rerender({ threadId: THREAD_ID_2 })
    await waitFor(() => expect(result.current.disabled).toBe(false))
    act(() => result.current.setDraft([createTextPart('new thread edit')]))

    await act(async () => {
      gate.resolve({
        status: 'STALE',
        record: recordOf(THREAD_ID, [createTextPart('cancelled\n\n')], ['stop-old']),
      })
      await Promise.resolve()
    })

    expect(result.current.draftRestoreError).toBeNull()
    expect(result.current.actionError).toBeNull()
    expect(draftText(result.current.draft)).toBe('new thread edit')
  })

  it('does not advance the observed generation when the loaded record content is not adopted', async () => {
    // 记录尚未到达时用户已开始编辑：不能只推进 generation 而不采纳内容，否则后续整份写入
    // 会把记录里已恢复的文本永久覆盖掉。这里必须保留原 generation + 提示，等待回执通道同步。
    const gate = deferred<ThreadDraftRecord | null>()
    loadThreadDraftMock.mockReturnValueOnce(gate.promise)

    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    act(() => result.current.setDraft([createTextPart('typed before load')]))

    await act(async () => {
      gate.resolve(recordOf(THREAD_ID, [createTextPart('cancelled\n\nrestored')], ['stop-before-load']))
      await Promise.resolve()
    })

    expect(draftText(result.current.draft)).toBe('typed before load')
    expect(result.current.draftRestoreError).toBe(t('ai.runtime.action.draftWriteConflict'))
    // 写入仍携带未推进的 generation：存储层因此拒绝覆盖已恢复内容。
    expect(saveThreadDraftPartsMock).toHaveBeenLastCalledWith(
      TEST_USER_ID,
      THREAD_ID,
      [expect.objectContaining({ type: 'text', text: 'typed before load' })],
      [],
    )
  })

  it('does not let an older completion clear a newer unsaved composer edit', async () => {
    // 同一字段的写入 completion 乱序：旧 completion 成功不得把更新的未落盘编辑标成已保存。
    const olderSave = deferred<DraftSaveOutcome>()
    const client = testClient()
    const receipt = stopReceipt(THREAD_ID, WIRE_STOP_REQUEST_ID, [cancelledUserMessage(1, 'cancelled')])
    const { result } = renderHook(() => useTestController(THREAD_ID), {
      wrapper: clientWrapper(client),
    })
    await waitFor(() => expect(result.current.disabled).toBe(false))

    saveThreadDraftPartsMock.mockReturnValueOnce(olderSave.promise)
    act(() => result.current.setDraft([createTextPart('first edit')]))
    saveThreadDraftPartsMock.mockRejectedValueOnce(new Error('quota exceeded'))
    act(() => result.current.setDraft([createTextPart('second edit')]))
    await waitFor(() => expect(result.current.actionError).toBe(t('ai.runtime.action.draftSaveFailed')))

    // 旧写入随后「成功」：不得清掉更新编辑的未保存标记。
    await act(async () => {
      olderSave.resolve({ status: 'SAVED' })
      await Promise.resolve()
    })

    // 回执到达时仍必须与当前输入合并（若被标成已保存，这里会用记录覆盖编辑区）。
    applyStopReceiptMock.mockResolvedValue(
      recordOf(THREAD_ID, [createTextPart('cancelled\n\n')], [WIRE_STOP_REQUEST_ID]),
    )
    await deliverReceipt(receipt, THREAD_ID)

    await waitFor(() => expect(draftText(result.current.draft)).toBe('cancelled\n\nsecond edit'))
  })

  it('carries the observed receipt generation on every draft write', async () => {
    // 已观察 generation 只来自 loadThreadDraft / applyStopReceipt 的 record：写入必须原样携带，
    // 存储层才能拒绝尚未观察新回执的陈旧覆盖写。
    loadThreadDraftMock.mockResolvedValueOnce(
      recordOf(THREAD_ID, [createTextPart('loaded draft')], ['stop-loaded']),
    )

    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))

    act(() => result.current.setDraft([createTextPart('edited draft')]))
    await waitFor(() =>
      expect(saveThreadDraftPartsMock).toHaveBeenCalledWith(
        TEST_USER_ID,
        THREAD_ID,
        [expect.objectContaining({ type: 'text', text: 'edited draft' })],
        ['stop-loaded'],
      ))
  })

  it('keeps the edit, prompts, then merges restored input from the WS snapshot receipt', async () => {
    // 另一处已合并了本 UI 尚未观察到的恢复内容：陈旧的整份写入被拒。
    // 编辑必须保留在 UI、明确提示；快照随后带来该回执时，经已有恢复通道把恢复内容合并回来
    // （generation 同步补齐），两者都落盘。
    const receipt = stopReceipt(THREAD_ID, WIRE_STOP_REQUEST_ID, [cancelledUserMessage(1, 'cancelled')])
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValueOnce(snapshotOf(threadFixture()))
    saveThreadDraftPartsMock.mockResolvedValueOnce({
      status: 'STALE',
      record: recordOf(THREAD_ID, [createTextPart('cancelled\n\n')], [WIRE_STOP_REQUEST_ID]),
    })
    applyStopReceiptMock.mockResolvedValue(
      recordOf(THREAD_ID, [createTextPart('cancelled\n\n')], [WIRE_STOP_REQUEST_ID]),
    )
    const client = new QueryClient({
      defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
    })

    const { result } = renderHook(() => useTestController(THREAD_ID), {
      wrapper: clientWrapper(client),
    })
    await waitFor(() => expect(result.current.disabled).toBe(false))

    act(() => result.current.setDraft([createTextPart('local edit')]))
    await waitFor(() =>
      expect(result.current.draftRestoreError).toBe(t('ai.runtime.action.draftWriteConflict')))
    expect(draftText(result.current.draft)).toBe('local edit')

    // WS 权威快照带来该回执：恢复内容与本地输入一起进入编辑区并按补齐后的 generation 落盘。
    await deliverReceipt(receipt, THREAD_ID)

    await waitFor(() => expect(draftText(result.current.draft)).toBe('cancelled\n\nlocal edit'))
    await waitFor(() => expect(result.current.draftRestoreError).toBeNull())
    expect(saveThreadDraftPartsMock).toHaveBeenLastCalledWith(
      TEST_USER_ID,
      THREAD_ID,
      [expect.objectContaining({ type: 'text', text: 'cancelled\n\nlocal edit' })],
      [WIRE_STOP_REQUEST_ID],
    )
  })

  it('keeps the prompt and the edit when a rejected save has no receipt to resync from', async () => {
    // 没有可用于重建恢复内容的回执：不写记录、不改 generation，保留编辑并保持提示等待重试。
    saveThreadDraftPartsMock.mockResolvedValue({
      status: 'STALE',
      record: recordOf(THREAD_ID, [createTextPart('cancelled\n\n')], ['stop-elsewhere']),
    })

    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))

    act(() => result.current.setDraft([createTextPart('local edit')]))
    await waitFor(() =>
      expect(result.current.draftRestoreError).toBe(t('ai.runtime.action.draftWriteConflict')))
    expect(draftText(result.current.draft)).toBe('local edit')

    // 后续编辑仍会尝试写入（不被永久阻塞），且仍携带未补齐的 generation。
    act(() => result.current.setDraft([createTextPart('local edit 2')]))
    await waitFor(() => expect(saveThreadDraftPartsMock).toHaveBeenCalledTimes(2))
    expect(saveThreadDraftPartsMock).toHaveBeenLastCalledWith(
      TEST_USER_ID,
      THREAD_ID,
      [expect.objectContaining({ type: 'text', text: 'local edit 2' })],
      [],
    )
    expect(draftText(result.current.draft)).toBe('local edit 2')
  })

  it('reports a draft save failure instead of pretending the draft is persisted', async () => {
    saveThreadDraftPartsMock.mockRejectedValueOnce(new Error('quota exceeded'))

    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.disabled).toBe(false))

    act(() => result.current.setDraft([createTextPart('unsaved edit')]))
    await waitFor(() => expect(result.current.actionError).toBe(t('ai.runtime.action.draftSaveFailed')))
  })

  it('reports a draft load failure instead of showing a possibly stale editor', async () => {
    loadThreadDraftMock.mockRejectedValueOnce(new Error('IndexedDB open failed'))

    const { result } = renderHook(() => useTestController(THREAD_ID), { wrapper })
    await waitFor(() => expect(result.current.actionError).toBe(t('ai.runtime.action.draftLoadFailed')))
  })
})
