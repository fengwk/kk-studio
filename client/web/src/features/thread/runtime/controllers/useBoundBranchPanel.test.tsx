import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, renderHook, waitFor } from '@testing-library/react'
import type { ReactNode } from 'react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AccountContext } from '@/features/account/account-context'
import { useBoundBranchPanel } from '@/features/thread/runtime/controllers/useBoundBranchPanel'
import { useThreadProjection, type ThreadProjection } from '@/features/thread/runtime/useThreadProjection'
import { resolveDisplayModel } from '@/features/thread/runtime/thread-panel/thread-display-model'
import type { ComposerPart } from '@/features/thread/composer/composer-parts'

function useTestBoundBranchPanel({
  threadId,
  initialParts,
  projection: explicitProjection,
}: {
  threadId?: string
  initialParts?: ComposerPart[]
  projection?: ThreadProjection
}) {
  const ownProjection = useThreadProjection(threadId ?? '')
  const projection = explicitProjection ?? ownProjection
  return useBoundBranchPanel({ threadId, projection, initialParts, spaceId: 'space-1' })
}
import { createTextPart } from '@/features/thread/composer/composer-parts'
import { queryKeys } from '@/shared/lib/query-keys'
import { agentService } from '@/shared/api/agent-service'
import { ApiError } from '@/shared/api/client'
import { harnessService } from '@/shared/api/harness-service'
import {
  createBuiltinExecution,
  createLocalExecution,
  modelOverrideOfExecution,
} from '@/shared/api/contracts/ai-runtime'
import type {
  AgentDTO,
  ModelDTO,
  HarnessBranchSettingsDTO,
  HarnessThreadDTO,
  HarnessThreadSnapshotDTO,
} from '@/shared/api/generated/contracts'

const THREAD_ID = '286424977992236885'
const THREAD_ID_2 = '2863574239978263278'

const { fakeApplicationEvents } = vi.hoisted(() => {
  const manager = {
    subscribe: () => () => undefined,
    getIdentity: () => null,
    subscribeIdentity: () => () => undefined,
    requestThreadRefresh: () => true,
    requestResourceRefresh: () => true,
    suspendThread: () => true,
    resumeThread: () => true,
  }
  return { fakeApplicationEvents: { useApplicationEvents: () => manager } }
})

vi.mock('@/platform/app-events', () => ({
  useApplicationEvents: fakeApplicationEvents.useApplicationEvents,
  useApplicationEventConnectionState: () => ({ status: 'ready' as const, reason: null }),
}))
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
    setThreadYolo: vi.fn(),
    stopThread: vi.fn(),
    decideApproval: vi.fn(),
  },
}))

function modelChoice(
  overrides: Partial<{ modelId: string; modelName: string; variant: string | null }> = {},
) {
  return {
    modelId: 'model-custom',
    modelName: 'CustomModel',
    variant: 'v1',
    ...overrides,
  }
}

function branchSettings(
  overrides: Partial<HarnessBranchSettingsDTO> = {},
): HarnessBranchSettingsDTO {
  return {
    agentId: 'agent-assistant',
    agentName: 'assistant',
    driver: overrides.execution?.driver ?? 'builtin',
    execution: createBuiltinExecution('model-minimax', 'default', 'MiniMax'),
    modelName: 'MiniMax',
    variant: 'default',
    ...overrides,
  }
}

function threadFixture(
  threadId: string,
  overrides: Partial<HarnessThreadDTO> & { yoloEnabled?: boolean } = {},
): HarnessThreadDTO {
  const { yoloEnabled = false, ...rest } = overrides
  return {
    threadId,
    /** Thread 名称（服务端权威必填非空）。 */
    name: 'thread-name',
    sessionId: 's1',
    headEntryId: 'e-assistant',
    parentThreadId: null,
    rootThreadId: threadId,
    yoloEnabled,
    version: '0',
    status: 'IDLE',
    executionControl: 'RUNNABLE',
    branchSettings: branchSettings(),
    contextWindow: 128_000,
    createdAt: 1767225600,
    updatedAt: 1767312000,
    ...rest,
  }
}

function snapshotOf(
  currentThread: HarnessThreadDTO,
  extras: Partial<HarnessThreadSnapshotDTO> = {},
): HarnessThreadSnapshotDTO {
  return {
    jobs: [],
    thread: currentThread,
    activeControlId: 'turn-1',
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

const agents: AgentDTO[] = [
  'assistant', 'coder', 'writer', 'broken-model-agent', 'broken-variant-agent', 'assistant2',
].map((name) => ({
  id: `agent-${name}`,
  name,
  description: null,
  driver: 'builtin',
  tools: [],
  skillIds: [], useProjectSkills: false, allowDelegation: false,
  subagentIds: [],
  launchArgs: [],
  version: '0',
  createdAt: 0,
  updatedAt: 0,
  sharedSpaceCount: 0,
  defaultModelId: null,
  variant: null,
  systemPrompt: null,
  runtime: null,
  model: null,
  effort: null,
  nativeAgent: null,
}))

const claudeModelEntry: ModelDTO = {
  id: 'model-claude',
  providerName: 'anthropic',
  type: 'MODEL',
  name: 'Claude',
  modelId: 'anthropic/Claude',
  description: null,
  config: {
    limit: { context: 200000, output: 4096 },
    abilities: { tools: true, reasoning: false, midConversationSystemMessages: false, messageLevelEffort: false, inputModalities: ['TEXT'] },
    pricing: {
      base: { input: '0', output: '0', cacheRead: '0', cacheWrite: '0', cacheWriteByTtl: {}, reasoning: null },
      rules: [],
      changes: []
    },
    defaultVariant: 'v1',
    variants: [{ id: 'v1', promptCacheRetention: 'NONE' }, { id: 'fast', promptCacheRetention: 'NONE' }],
  },
  version: '0',
  createdAt: 0,
  updatedAt: 0,
}

const modelEntry: ModelDTO = {
  id: 'model-minimax',
  providerName: 'minimax',
  type: 'MODEL',
  name: 'MiniMax',
  modelId: 'minimax/MiniMax',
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
}

const TEST_ACCOUNT = {
  user: { id: 'u-test', username: 'tester', role: 'USER' as const, profile: {} },
  refresh: async () => {},
  signOut: async () => {},
}

function clientWrapper(client: QueryClient) {
  return function Wrapper({ children }: { children: ReactNode }) {
    return (
      <QueryClientProvider client={client}>
        <AccountContext.Provider value={TEST_ACCOUNT}>{children}</AccountContext.Provider>
      </QueryClientProvider>
    )
  }
}

function createClient() {
  return new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  })
}

async function send(result: { current: ReturnType<typeof useBoundBranchPanel> }) {
  await act(async () => {
    await result.current.controller.submitMessage([createTextPart('hello world')])
  })
}

describe('useBoundBranchPanel', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.stubGlobal('fetch', vi.fn(async (url: string) => {
      if (url !== '/api/chat-spaces/space-1/agents') throw new Error(`Unexpected request: ${url}`)
      return Response.json([])
    }))
    vi.mocked(agentService.listAgents).mockResolvedValue(agents)
    vi.mocked(agentService.listModels).mockResolvedValue([modelEntry, claudeModelEntry])
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(
      snapshotOf(threadFixture(THREAD_ID)),
    )
    vi.mocked(harnessService.sendThreadTurn).mockResolvedValue({
      sessionId: 's1', threadId: THREAD_ID, commandSequence: '1', controlId: 'turn-1',
    })
    // 直接控制面默认回显请求值（同值 no-op 由服务端保证，这里仅回显）。
    vi.mocked(harnessService.setThreadYolo).mockImplementation((threadId, data) =>
      Promise.resolve(threadFixture(threadId, { yoloEnabled: data.yoloEnabled })),
    )
  })

  afterEach(() => vi.unstubAllGlobals())

  it('initializes the draft from the snapshot and appends only message content to an active turn', async () => {
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(createClient()),
    })

    await waitFor(() => expect(result.current.controller.thread?.threadId).toBe(THREAD_ID))
    expect(result.current.branchState?.base.agentId).toBe('agent-assistant')
    expect(result.current.draft?.agentId).toBe('agent-assistant')
    expect(result.current.draft?.execution).toEqual(
      createBuiltinExecution('model-minimax', 'default', 'MiniMax'),
    )
    expect(result.current.branchState?.base.agentId).toBe('agent-assistant')
    expect(result.current.draft).toEqual(result.current.branchState?.base)

    await send(result)

    expect(harnessService.sendThreadTurn).toHaveBeenCalledTimes(1)
    const [sentThreadId, request, idempotencyKey] = vi.mocked(harnessService.sendThreadTurn).mock.calls[0]!
    expect(sentThreadId).toBe(THREAD_ID)
    expect(request).toEqual({ controlId: 'turn-1', contents: [{ type: 'TEXT', text: 'hello world' }] })
    expect(idempotencyKey).toBeTruthy()
    expect(request).not.toHaveProperty('agentId')
    expect(request).not.toHaveProperty('modelOverride')
  })

  it('keeps Agent and model selections local until a turn is submitted', async () => {
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(createClient()),
    })

    await waitFor(() => expect(result.current.branchState).not.toBeNull())
    expect(result.current.draft).toEqual(result.current.branchState?.base)

    act(() => {
      result.current.selectAgent('agent-coder')
    })
    act(() => result.current.selectModel(modelChoice({ modelId: 'model-gpt5', modelName: 'GPT-5', variant: 'v2' })))

    expect(result.current.draft).toEqual({
      agentId: 'agent-coder',
      execution: createBuiltinExecution('model-gpt5', 'v2', 'GPT-5'),
      yoloEnabled: false,
    })
    expect(modelOverrideOfExecution(result.current.draft?.execution ?? null)).toEqual({
      type: 'BUILTIN', modelId: 'model-gpt5', variant: 'v2',
    })
    expect(result.current.branchState?.base.agentId).toBe('agent-assistant')
    expect(result.current.draft).not.toEqual(result.current.branchState?.base)
    expect(harnessService.sendThreadTurn).not.toHaveBeenCalled()
    expect(harnessService.setThreadYolo).not.toHaveBeenCalled()
  })

  it('clears an explicit override when choosing another Agent', async () => {
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(createClient()),
    })
    await waitFor(() => expect(result.current.branchState).not.toBeNull())

    act(() => result.current.selectModel(modelChoice()))
    expect(result.current.draft?.execution).not.toBeNull()
    act(() => result.current.selectAgent('agent-coder'))

    expect(result.current.draft).toEqual({
      agentId: 'agent-coder',
      execution: null,
      yoloEnabled: false,
    })
    expect(result.current.selectedAgent?.id).toBe('agent-coder')
  })

  it('switches to a Local Agent without synthesizing a default execution, then records an explicit Local override', async () => {
    const localAgent: AgentDTO = {
      ...agents[0]!,
      id: 'agent-local',
      name: 'local-agent',
      driver: 'local',
      defaultModelId: null,
      variant: null,
      runtime: 'claude',
      model: 'sonnet',
      effort: 'high',
    }
    vi.mocked(agentService.listAgents).mockResolvedValue([...agents, localAgent])
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(createClient()),
    })
    await waitFor(() => expect(result.current.branchState).not.toBeNull())

    act(() => result.current.selectAgent('agent-local'))
    expect(result.current.draft).toEqual({
      agentId: 'agent-local',
      execution: null,
      yoloEnabled: false,
    })
    expect(result.current.selectedAgent?.id).toBe('agent-local')

    act(() => result.current.selectLocalModel('opus', 'low'))
    expect(result.current.draft?.execution).toEqual(createLocalExecution('opus', 'low'))
  })

  it('optimistically updates yolo through the active turn without touching local model edits', async () => {
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(createClient()),
    })

    await waitFor(() => expect(result.current.branchState).not.toBeNull())
    act(() => {
      result.current.selectModel(modelChoice())
      result.current.setYoloEnabled(true)
    })
    // 乐观：draft 立即变脏（yolo 目标值 + 未发送的模型设置），base 保持快照。
    expect(result.current.draft?.yoloEnabled).toBe(true)
    expect(modelOverrideOfExecution(result.current.draft?.execution ?? null)).toEqual({ type: 'BUILTIN', modelId: 'model-custom', variant: 'v1' })
    expect(result.current.branchState?.base.yoloEnabled).toBe(false)

    await act(async () => {
      await Promise.resolve()
    })
    // 成功：base + draft 的 yolo 对齐服务器权威值；未发送的模型编辑原样保留。
    expect(result.current.branchState?.base.yoloEnabled).toBe(true)
    expect(result.current.draft?.yoloEnabled).toBe(true)
    expect(modelOverrideOfExecution(result.current.draft?.execution ?? null)).toEqual({ type: 'BUILTIN', modelId: 'model-custom', variant: 'v1' })
    expect(result.current.yoloError).toBeNull()
    expect(harnessService.setThreadYolo).toHaveBeenCalledWith(THREAD_ID, {
      yoloEnabled: true,
      controlId: 'turn-1',
    })

    await send(result)
    expect(harnessService.sendThreadTurn).toHaveBeenCalledWith(
      THREAD_ID,
      { controlId: 'turn-1', contents: [{ type: 'TEXT', text: 'hello world' }] },
      expect.any(String),
    )
    // 当前 turn 的 Agent/model configuration 由服务端拥有，不接受客户端 overrides。
    expect(vi.mocked(harnessService.sendThreadTurn).mock.calls[0]![1]).not.toHaveProperty('agentId')
    expect(vi.mocked(harnessService.sendThreadTurn).mock.calls[0]![1]).not.toHaveProperty('modelOverride')
  })

  it('reverts the optimistic yolo edit and surfaces yoloError when the direct API fails', async () => {
    vi.mocked(harnessService.setThreadYolo).mockRejectedValueOnce(
      new Error('STALE_VERSION: version 2 does not match expected 0'),
    )
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(createClient()),
    })

    await waitFor(() => expect(result.current.branchState).not.toBeNull())
    act(() => {
      result.current.setYoloEnabled(true)
    })
    expect(result.current.draft?.yoloEnabled).toBe(true)

    await act(async () => {
      await Promise.resolve()
    })
    // 失败：draft 回滚到 base 值，错误暴露给面板；base 零触碰。
    expect(result.current.draft?.yoloEnabled).toBe(false)
    expect(result.current.branchState?.base.yoloEnabled).toBe(false)
    expect(result.current.yoloError).toContain('STALE_VERSION')

    act(() => {
      result.current.dismissYoloError()
    })
    expect(result.current.yoloError).toBeNull()
  })

  it.each([
    { status: 403, message: '你没有权限更改此设置。' },
    { status: 409, message: '线程状态已变化，无法更新此设置。请刷新后重试。' },
  ])('maps permission update HTTP $status to inline error text', async ({ status, message }) => {
    const { ApiError } = await import('@/shared/api/client')
    vi.mocked(harnessService.setThreadYolo).mockRejectedValueOnce(new ApiError('error', status))
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(createClient()),
    })

    await waitFor(() => expect(result.current.branchState).not.toBeNull())
    act(() => result.current.setYoloEnabled(true))
    await waitFor(() => expect(result.current.yoloError).toBe(message))
    expect(result.current.draft?.yoloEnabled).toBe(false)
  })

  it('updates permission while idle with a null controlId and adopts the authoritative response', async () => {
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(
      snapshotOf(threadFixture(THREAD_ID), { activeControlId: null }),
    )
    vi.mocked(harnessService.setThreadYolo).mockImplementation((threadId, data) =>
      Promise.resolve(threadFixture(threadId, { yoloEnabled: data.yoloEnabled, version: '1' })),
    )
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(createClient()),
    })

    await waitFor(() => expect(result.current.branchState).not.toBeNull())
    act(() => result.current.setYoloEnabled(true))
    await waitFor(() => expect(harnessService.setThreadYolo).toHaveBeenCalledTimes(1))
    expect(vi.mocked(harnessService.setThreadYolo).mock.calls[0]![1]).toEqual({
      yoloEnabled: true,
      controlId: null,
    })
    await waitFor(() => expect(result.current.branchState?.base.yoloEnabled).toBe(true))
    expect(result.current.draft?.yoloEnabled).toBe(true)
  })

  it('adopts the authoritative thread returned by /yolo across sequential toggles', async () => {
    let responseVersion = 0
    vi.mocked(harnessService.setThreadYolo).mockImplementation((threadId, data) => {
      responseVersion += 1
      return Promise.resolve(
        threadFixture(threadId, {
          yoloEnabled: data.yoloEnabled,
          version: String(responseVersion),
        }),
      )
    })
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(createClient()),
    })

    await waitFor(() => expect(result.current.branchState).not.toBeNull())
    act(() => {
      result.current.setYoloEnabled(true)
    })
    await act(async () => {
      await Promise.resolve()
    })
    expect(vi.mocked(harnessService.setThreadYolo).mock.calls[0]![1]).toEqual({
      yoloEnabled: true,
      controlId: 'turn-1',
    })
    expect(result.current.branchState?.base.yoloEnabled).toBe(true)

    act(() => {
      result.current.setYoloEnabled(false)
    })
    await act(async () => {
      await Promise.resolve()
    })
    expect(vi.mocked(harnessService.setThreadYolo).mock.calls[1]![1]).toEqual({
      yoloEnabled: false,
      controlId: 'turn-1',
    })
    expect(result.current.draft?.yoloEnabled).toBe(false)
    expect(result.current.branchState?.base.yoloEnabled).toBe(false)
  })

  it('serializes rapid yolo toggles and preserves the newer draft while pending (latest wins)', async () => {
    const releases: Array<() => void> = []
    const calls: Array<{ yoloEnabled: boolean }> = []
    let responseVersion = 0
    vi.mocked(harnessService.setThreadYolo).mockImplementation((threadId, data) => {
      calls.push({ yoloEnabled: data.yoloEnabled })
      responseVersion += 1
      const version = String(responseVersion)
      // 两个请求都 deferred，便于断言第二个请求返回前的中间状态。
      return new Promise<HarnessThreadDTO>((resolve) => {
        releases.push(() =>
          resolve(
            threadFixture(threadId, {
              yoloEnabled: data.yoloEnabled,
              version,
            }),
          ),
        )
      })
    })
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(createClient()),
    })

    await waitFor(() => expect(result.current.branchState).not.toBeNull())
    act(() => {
      result.current.setYoloEnabled(true)
      result.current.setYoloEnabled(false)
    })
    // 快速连点串行：第一个（true）请求返回前只有它在网；false 仅记录为最新意图。
    expect(calls).toEqual([{ yoloEnabled: true }])
    expect(result.current.draft?.yoloEnabled).toBe(false)

    await act(async () => {
      releases[0]?.()
    })
    await waitFor(() => expect(calls.length).toBe(2))
    expect(calls[1]).toEqual({ yoloEnabled: false })
    // 第一个请求（true）成功：权威/base 采纳 true，但最新意图 false 的乐观 draft 不被压回 true。
    expect(result.current.branchState?.base.yoloEnabled).toBe(true)
    expect(result.current.draft?.yoloEnabled).toBe(false)

    await act(async () => {
      releases[1]?.()
    })
    await act(async () => {
      await Promise.resolve()
    })
    // latest wins：最终 draft 与 base 均为 false。
    expect(result.current.draft?.yoloEnabled).toBe(false)
    expect(result.current.branchState?.base.yoloEnabled).toBe(false)
    expect(result.current.yoloError).toBeNull()
  })

  it('ignores a regressing snapshot arriving after /yolo success (exact decimal version comparison beyond Number.MAX_SAFE_INTEGER)', async () => {
    // 2^53 相邻的两个 version：Number() 会把它们舍入为相同 double 而误判回退，
    // 只有 BigInt 精确比较才能真正识别低 version 的迟到 snapshot。
    const BIG_LOW = '9007199254740992'
    const BIG_AUTH = '9007199254740993'
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(
      snapshotOf(threadFixture(THREAD_ID, { version: BIG_LOW })),
    )
    vi.mocked(harnessService.setThreadYolo).mockImplementation((threadId, data) =>
      Promise.resolve(
        threadFixture(threadId, {
          yoloEnabled: data.yoloEnabled,
          version: BIG_AUTH,
        }),
      ),
    )
    const client = createClient()
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(client),
    })

    await waitFor(() => expect(result.current.branchState).not.toBeNull())
    expect(result.current.branchState?.base.yoloEnabled).toBe(false)

    act(() => {
      result.current.setYoloEnabled(true)
    })
    await act(async () => {
      await Promise.resolve()
    })
    // /yolo 成功：base/draft 对齐 true，权威 version 推进到 BIG_AUTH。
    expect(result.current.draft?.yoloEnabled).toBe(true)
    expect(result.current.branchState?.base.yoloEnabled).toBe(true)

    // 注入迟到的低 version snapshot（yolo=false + 不同 settings），模拟 /yolo 前失效快照晚到。
    await act(async () => {
      client.setQueryData(
        queryKeys.threads.snapshot(THREAD_ID),
        snapshotOf(
          threadFixture(THREAD_ID, {
            yoloEnabled: false,
            version: BIG_LOW,
            branchSettings: branchSettings({ agentId: 'agent-stale', agentName: 'stale' }),
          }),
        ),
      )
    })
    // 回退 snapshot 被整体忽略：base/draft 不被改写、权威 version 不下降。
    expect(result.current.draft?.yoloEnabled).toBe(true)
    expect(result.current.branchState?.base.yoloEnabled).toBe(true)
    expect(result.current.branchState?.base.agentId).toBe('agent-assistant')

    act(() => {
      result.current.setYoloEnabled(false)
    })
    await act(async () => {
      await Promise.resolve()
    })
    expect(vi.mocked(harnessService.setThreadYolo).mock.calls[1]![1]).toEqual({
      yoloEnabled: false,
      controlId: 'turn-1',
    })
    expect(result.current.branchState?.base.yoloEnabled).toBe(false)
  })

  it('keeps the newer optimistic draft and suppresses yoloError when a superseded request fails', async () => {
    let rejectFirst: ((error: Error) => void) | null = null
    let releaseSecond: (() => void) | null = null
    const calls: Array<{ yoloEnabled: boolean }> = []
    vi.mocked(harnessService.setThreadYolo).mockImplementation((threadId, data) => {
      calls.push({ yoloEnabled: data.yoloEnabled })
      if (calls.length === 1) {
        return new Promise<HarnessThreadDTO>((_, reject) => {
          rejectFirst = reject
        })
      }
      return new Promise<HarnessThreadDTO>((resolve) => {
        releaseSecond = () =>
          resolve(threadFixture(threadId, { yoloEnabled: true, version: '1' }))
      })
    })
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(createClient()),
    })

    await waitFor(() => expect(result.current.branchState).not.toBeNull())
    // base=false 上先发一个过期中间值 false 请求，随即押注最新意图 true。
    act(() => {
      result.current.setYoloEnabled(false)
      result.current.setYoloEnabled(true)
    })
    expect(calls).toEqual([{ yoloEnabled: false }])
    expect(result.current.draft?.yoloEnabled).toBe(true)

    await act(async () => {
      rejectFirst?.(new Error('network gone'))
    })
    await waitFor(() => expect(calls.length).toBe(2))
    // 过期中间请求失败：最新意图 true 被保留（不回滚到 base false），且不产生瞬时错误；
    // 第二个请求已发出但尚未返回。
    expect(calls[1]).toEqual({ yoloEnabled: true })
    expect(result.current.draft?.yoloEnabled).toBe(true)
    expect(result.current.branchState?.base.yoloEnabled).toBe(false)
    expect(result.current.yoloError).toBeNull()

    await act(async () => {
      releaseSecond?.()
    })
    await act(async () => {
      await Promise.resolve()
    })
    // 最新意图成功：最终一致，全程无瞬时错误/回滚。
    expect(result.current.draft?.yoloEnabled).toBe(true)
    expect(result.current.branchState?.base.yoloEnabled).toBe(true)
    expect(result.current.yoloError).toBeNull()
  })

  it.each(['success', 'failure'])('settles a yolo write queued across rebind on the new thread: %s', async outcome => {
    let release!: () => void
    const gate = new Promise<void>(resolve => { release = resolve })
    vi.mocked(harnessService.getThreadSnapshot).mockImplementation(async id =>
      snapshotOf(threadFixture(id, { yoloEnabled: id === THREAD_ID_2 })))
    const write = vi.mocked(harnessService.setThreadYolo).mockImplementation(async (id, data) => {
      if (id === THREAD_ID) await gate
      else if (outcome === 'failure') throw new Error('new write failed')
      return threadFixture(id, { version: '1', yoloEnabled: data.yoloEnabled })
    })
    const client = createClient()
    const { result, rerender, unmount } = renderHook(
      ({ threadId }) => useTestBoundBranchPanel({ threadId }),
      { wrapper: clientWrapper(client), initialProps: { threadId: THREAD_ID } },
    )
    try {
      await waitFor(() => expect(result.current.draft?.yoloEnabled).toBe(false))
      act(() => result.current.setYoloEnabled(true))
      rerender({ threadId: THREAD_ID_2 })
      await waitFor(() => expect(result.current.branchState?.base.yoloEnabled).toBe(true))
      act(() => result.current.setYoloEnabled(false))
      expect(result.current.draft?.yoloEnabled).toBe(false)
      expect(write).toHaveBeenCalledTimes(1)
      await act(async () => { release() })
      expect(write.mock.calls.map(([id, data]) => [id, data.yoloEnabled])).toEqual([
        [THREAD_ID, true], [THREAD_ID_2, false],
      ])
      expect(result.current.yoloError).toBe(outcome === 'failure' ? 'new write failed' : null)
      expect(result.current.branchState?.base.yoloEnabled).toBe(outcome === 'failure')
      expect(result.current.draft?.yoloEnabled).toBe(outcome === 'failure')
    } finally {
      release()
      unmount()
      client.clear()
    }
  })

  it('fences late yolo responses after rebind: old-thread failure neither surfaces yoloError nor mutates the new draft', async () => {
    let rejectOld: ((error: Error) => void) | null = null
    vi.mocked(harnessService.setThreadYolo).mockImplementation((threadId, data) => {
      if (threadId === THREAD_ID) {
        return new Promise<HarnessThreadDTO>((_, reject) => {
          rejectOld = reject
        })
      }
      return Promise.resolve(threadFixture(threadId, { yoloEnabled: data.yoloEnabled }))
    })
    vi.mocked(harnessService.getThreadSnapshot).mockImplementation((threadId) =>
      Promise.resolve(
        threadId === THREAD_ID_2
          ? snapshotOf(
              threadFixture(THREAD_ID_2, {
                yoloEnabled: true,
                branchSettings: branchSettings({ agentId: 'agent-assistant2', agentName: 'assistant2' }),
              }),
            )
          : snapshotOf(threadFixture(THREAD_ID)),
      ),
    )
    const client = createClient()
    const { result, rerender } = renderHook(
      ({ threadId }: { threadId: string }) => useTestBoundBranchPanel({ threadId }),
      { wrapper: clientWrapper(client), initialProps: { threadId: THREAD_ID } },
    )

    await waitFor(() => expect(result.current.branchState).not.toBeNull())
    act(() => {
      result.current.setYoloEnabled(true)
    })
    expect(result.current.draft?.yoloEnabled).toBe(true)

    rerender({ threadId: THREAD_ID_2 })
    await waitFor(() => expect(result.current.draft?.agentId).toBe('agent-assistant2'))
    // 重绑后新面板干净，无陈旧错误。
    expect(result.current.yoloError).toBeNull()

    // 旧 Thread 的请求在重绑之后才被拒绝：generation 已失效。
    await act(async () => {
      rejectOld?.(new Error('STALE_VERSION: old thread gone'))
    })
    await act(async () => {
      await Promise.resolve()
    })
    // 迟到失败不污染新面板：无 yoloError，draft/base 保持新 Thread 权威值。
    expect(result.current.yoloError).toBeNull()
    expect(result.current.draft?.yoloEnabled).toBe(true)
    expect(result.current.draft?.agentId).toBe('agent-assistant2')
  })

  it('resets the pane-local draft on thread rebind and re-initializes from the new snapshot', async () => {
    vi.mocked(harnessService.getThreadSnapshot).mockImplementation((threadId) =>
      Promise.resolve(
        threadId === THREAD_ID_2
          ? snapshotOf(
              threadFixture(THREAD_ID_2, {
                yoloEnabled: true,
                branchSettings: branchSettings({
                  agentId: 'agent-assistant2',
                  agentName: 'assistant2',
                  execution: createBuiltinExecution('model-claude', 'v1', 'Claude'),
                }),
              }),
            )
          : snapshotOf(threadFixture(THREAD_ID)),
      ),
    )
    const client = createClient()
    const { result, rerender } = renderHook(
      ({ threadId }: { threadId: string }) => useTestBoundBranchPanel({ threadId }),
      { wrapper: clientWrapper(client), initialProps: { threadId: THREAD_ID } },
    )

    await waitFor(() => expect(result.current.branchState).not.toBeNull())
    act(() => {
      result.current.selectModel(modelChoice())
      result.current.setYoloEnabled(true)
    })
    expect(result.current.draft).not.toEqual(result.current.branchState?.base)

    rerender({ threadId: THREAD_ID_2 })
    await waitFor(() =>
      expect(result.current.branchState?.base.agentId).toBe('agent-assistant2'),
    )
    // 旧 Thread 的 draft 编辑绝不泄漏：draft 完全来自新 snapshot，且恢复干净。
    expect(result.current.draft).toEqual({
      agentId: 'agent-assistant2',
      execution: createBuiltinExecution('model-claude', 'v1', 'Claude'),
      yoloEnabled: true,
    })
    expect(result.current.draft).toEqual(result.current.branchState?.base)
  })

  it('fails closed during the rebind gap: old draft is not exposed and cannot be submitted until the new snapshot arrives', async () => {
    let resolveNewSnapshot: ((snapshot: HarnessThreadSnapshotDTO) => void) | null = null
    vi.mocked(harnessService.getThreadSnapshot).mockImplementation((threadId) => {
      if (threadId === THREAD_ID) {
        return Promise.resolve(snapshotOf(threadFixture(THREAD_ID)))
      }
      // 新 Thread 的 snapshot deferred：模拟重绑后 snapshot 未到达的窗口。
      return new Promise((resolve) => {
        resolveNewSnapshot = resolve
      })
    })
    const client = createClient()
    const { result, rerender } = renderHook(
      ({ threadId }: { threadId: string }) => useTestBoundBranchPanel({ threadId }),
      { wrapper: clientWrapper(client), initialProps: { threadId: THREAD_ID } },
    )

    await waitFor(() => expect(result.current.branchState).not.toBeNull())
    act(() => {
      result.current.selectModel(modelChoice())
      result.current.setYoloEnabled(true)
    })
    expect(modelOverrideOfExecution(result.current.draft?.execution ?? null)).toEqual({ type: 'BUILTIN', modelId: 'model-custom', variant: 'v1' })
    expect(result.current.draft).not.toEqual(result.current.branchState?.base)

    rerender({ threadId: THREAD_ID_2 })

    // render-time fail-closed：新 snapshot 未到前，旧 state 不暴露、composer 门控全 null。
    expect(result.current.branchState).toBeNull()
    expect(result.current.draft).toBeUndefined()
    expect(result.current.branchState).toBeNull()
    expect(result.current.draft).toEqual(result.current.branchState?.base)
    // 即使是旧 Thread 的 snapshot 也绝不会被当作新 Thread 的状态初始化。
    expect(result.current.controller.thread).toBeUndefined()
    act(() => {
      result.current.selectModel(modelChoice())
    })
    expect(result.current.draft).toBeUndefined()

    // submit 绝不把旧 draft 发到新 Thread。
    await act(async () => {
      await result.current.controller.submitMessage([createTextPart('hello world')])
    })

    // 新 snapshot 到达后，从新 Thread 重新初始化，旧编辑不泄漏。
    await act(async () => {
      resolveNewSnapshot?.(
        snapshotOf(
          threadFixture(THREAD_ID_2, {
            yoloEnabled: true,
            branchSettings: branchSettings({
              agentId: 'agent-assistant2',
              agentName: 'assistant2',
              execution: createBuiltinExecution('model-claude', 'v1', 'Claude'),
            }),
          }),
        ),
      )
    })
    await waitFor(() => expect(result.current.draft?.agentId).toBe('agent-assistant2'))
    expect(result.current.draft).toEqual({
      agentId: 'agent-assistant2',
      execution: createBuiltinExecution('model-claude', 'v1', 'Claude'),
      yoloEnabled: true,
    })
    expect(result.current.draft).toEqual(result.current.branchState?.base)
  })

  it('surfaces raw string and fallback yolo rejection payloads and dismisses them', async () => {
    vi.mocked(harnessService.setThreadYolo).mockRejectedValueOnce('plain string failure')
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(createClient()),
    })

    await waitFor(() => expect(result.current.branchState).not.toBeNull())
    act(() => {
      result.current.setYoloEnabled(true)
    })
    await act(async () => {
      await Promise.resolve()
    })
    // string 拒绝：原样暴露；draft 回滚到 base。
    expect(result.current.yoloError).toBe('plain string failure')
    expect(result.current.draft?.yoloEnabled).toBe(false)
    act(() => result.current.dismissYoloError())
    expect(result.current.yoloError).toBeNull()

    // 非法 error payload（null）→ 回退 updateYoloFailed。
    vi.mocked(harnessService.setThreadYolo).mockRejectedValueOnce(null)
    act(() => {
      result.current.setYoloEnabled(true)
    })
    await act(async () => {
      await Promise.resolve()
    })
    expect(result.current.yoloError).toBe('更新 YOLO 失败')
  })

  it('ignores yolo toggles while no snapshot is bound yet', async () => {
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(createClient()),
    })
    act(() => {
      result.current.setYoloEnabled(true)
    })
    await act(async () => {
      await Promise.resolve()
    })
    expect(harnessService.setThreadYolo).not.toHaveBeenCalled()
    expect(result.current.yoloError).toBeNull()
  })

  it('follows the base from a newer snapshot while preserving the local draft', async () => {
    const client = createClient()
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(client),
    })

    await waitFor(() => expect(result.current.branchState).not.toBeNull())
    act(() => {
      result.current.selectModel(modelChoice())
    })
    expect(modelOverrideOfExecution(result.current.draft?.execution ?? null)).toEqual({ type: 'BUILTIN', modelId: 'model-custom', variant: 'v1' })

    // 更新的权威 snapshot（settings 变化 + version 前进）：base 跟随，draft 保留本地编辑。
    await act(async () => {
      client.setQueryData(
        queryKeys.threads.snapshot(THREAD_ID),
        snapshotOf(
          threadFixture(THREAD_ID, {
            version: '1',
            branchSettings: branchSettings({ agentName: 'updated' }),
          }),
        ),
      )
    })
    await waitFor(() => expect(result.current.branchState?.base.agentId).toBe('agent-assistant'))
    expect(modelOverrideOfExecution(result.current.draft?.execution ?? null)).toEqual({ type: 'BUILTIN', modelId: 'model-custom', variant: 'v1' })
    expect(result.current.draft).not.toEqual(result.current.branchState?.base)
  })

  it('keeps a newer SSE policy when an older yolo response returns later', async () => {
    // 测试意图：更高 version 的 SSE 已改变策略后，较旧 /yolo 响应既不降 version，也不覆盖 base/draft。
    let resolveYolo: ((thread: HarnessThreadDTO) => void) | null = null
    vi.mocked(harnessService.setThreadYolo).mockImplementation(
      () => new Promise<HarnessThreadDTO>((resolve) => {
        resolveYolo = resolve
      }),
    )
    const client = createClient()
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(client),
    })

    await waitFor(() => expect(result.current.branchState).not.toBeNull())
    act(() => {
      result.current.selectModel(modelChoice())
      result.current.setYoloEnabled(true)
    })
    await act(async () => {
      client.setQueryData(
        queryKeys.threads.snapshot(THREAD_ID),
        snapshotOf(threadFixture(THREAD_ID, { version: '2', yoloEnabled: false })),
      )
    })
    await act(async () => {
      resolveYolo?.(threadFixture(THREAD_ID, { version: '1', yoloEnabled: true }))
    })

    expect(result.current.branchState?.base.yoloEnabled).toBe(false)
    expect(result.current.draft?.yoloEnabled).toBe(false)
    expect(modelOverrideOfExecution(result.current.draft?.execution ?? null)).toEqual({ type: 'BUILTIN', modelId: 'model-custom', variant: 'v1' })
    expect(result.current.yoloError).toBeNull()
  })

  it('follows an external YOLO policy change without discarding unsent model edits', async () => {
    const client = createClient()
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(client),
    })
    await waitFor(() => expect(result.current.branchState).not.toBeNull())
    act(() => result.current.selectModel(modelChoice()))
    await act(async () => {
      client.setQueryData(
        queryKeys.threads.snapshot(THREAD_ID),
        snapshotOf(threadFixture(THREAD_ID, { version: '2', yoloEnabled: true })),
      )
    })
    await waitFor(() => expect(result.current.branchState?.base.yoloEnabled).toBe(true))
    expect(result.current.draft?.yoloEnabled).toBe(true)
    expect(modelOverrideOfExecution(result.current.draft?.execution ?? null)).toEqual({ type: 'BUILTIN', modelId: 'model-custom', variant: 'v1' })
    expect(harnessService.setThreadYolo).not.toHaveBeenCalled()
  })

  it('records the explicit model override on the next branch head and stays clean once adopted', async () => {
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(
      snapshotOf(threadFixture(THREAD_ID), { activeControlId: null }),
    )
    const client = createClient()
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(client),
    })
    await waitFor(() => expect(result.current.branchState).not.toBeNull())

    act(() => result.current.selectModel(modelChoice({ modelId: 'model-one', modelName: 'OneTurnModel', variant: 'thinking' })))
    await send(result)
    expect(vi.mocked(harnessService.sendThreadTurn).mock.calls[0]![1]).toMatchObject({
      modelOverride: { type: 'BUILTIN', modelId: 'model-one', variant: 'thinking' },
    })
    expect(result.current.draft).not.toEqual(result.current.branchState?.base)

    await act(async () => {
      client.setQueryData(
        queryKeys.threads.snapshot(THREAD_ID),
        snapshotOf(threadFixture(THREAD_ID, {
          headEntryId: 'entry-after-override',
          version: '1',
          branchSettings: branchSettings({
            execution: createBuiltinExecution('model-one', 'thinking', 'OneTurnModel'),
            modelName: 'OneTurnModel',
            variant: 'thinking',
          }),
        }), { activeControlId: null }),
      )
    })
    await waitFor(() => expect(result.current.branchState?.headEntryId).toBe('entry-after-override'))
    expect(result.current.draft?.execution).toEqual(createBuiltinExecution('model-one', 'thinking', 'OneTurnModel'))
    expect(result.current.draft).toEqual(result.current.branchState?.base)
  })

  it('adopts the settings recorded at an earlier fork/replay head on the same thread', async () => {
    const client = createClient()
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(client),
    })
    await waitFor(() => expect(result.current.branchState).not.toBeNull())
    act(() => result.current.selectAgent('agent-coder'))
    expect(result.current.draft?.agentId).toBe('agent-coder')

    await act(async () => {
      client.setQueryData(
        queryKeys.threads.snapshot(THREAD_ID),
        snapshotOf(threadFixture(THREAD_ID, {
          headEntryId: 'earlier-entry',
          version: '1',
          branchSettings: branchSettings({
            agentId: 'agent-assistant',
            agentName: 'assistant',
            execution: createBuiltinExecution('model-claude', 'fast', 'Claude'),
          }),
        })),
      )
    })
    await waitFor(() => expect(result.current.branchState?.headEntryId).toBe('earlier-entry'))
    expect(result.current.draft).toEqual({
      agentId: 'agent-assistant',
      execution: createBuiltinExecution('model-claude', 'fast', 'Claude'),
      yoloEnabled: false,
    })
    expect(result.current.selectedAgent?.id).toBe('agent-assistant')
    expect(result.current.draft).toEqual(result.current.branchState?.base)
  })

  it('keeps a personal Agent eligible for overrides when the space directory is newer than the catalog', async () => {
    vi.mocked(agentService.listAgents).mockResolvedValue([])
    vi.mocked(fetch).mockResolvedValueOnce(Response.json([
      { id: 'agent-assistant', name: 'assistant', driver: 'builtin', ownerId: TEST_ACCOUNT.user.id, sharedInSpace: false },
      { id: 'agent-peer', name: 'peer', driver: 'builtin', ownerId: 'other', sharedInSpace: true },
    ]))
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(createClient()),
    })
    await waitFor(() => expect(result.current.selectedAgent?.id).toBe('agent-assistant'))
    expect(result.current.selectedAgent?.owned).toBe(true)
    act(() => result.current.selectAgent('agent-peer'))
    expect(result.current.selectedAgent?.owned).toBe(false)
  })

  it.each([null, 'RUNNING', 'WAITING'] as const)('sends an owned Local override only on turn start (status: %s)', async (status) => {
    const controlId = status ? 'turn-1' : null
    const recordedExecution = createLocalExecution('sonnet', 'high')
    vi.mocked(agentService.listAgents).mockResolvedValue([{
      ...agents[0]!, id: 'agent-local', name: 'local', driver: 'local', model: 'sonnet', effort: 'high',
    }])
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(snapshotOf(threadFixture(THREAD_ID, {
      status: status ?? 'IDLE',
      branchSettings: branchSettings({ agentId: 'agent-local', agentName: 'local', driver: 'local', execution: recordedExecution }),
    }), { activeControlId: controlId }))
    const client = createClient()
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(client),
    })
    await waitFor(() => expect(result.current.selectedAgent?.id).toBe('agent-local'))
    expect(result.current.draft?.execution).toEqual(recordedExecution)
    // Even a previously staged override must not leak into a running-turn payload.
    act(() => result.current.selectLocalModel('opus', 'low'))
    await send(result)
    expect(vi.mocked(harnessService.sendThreadTurn).mock.calls[0]?.[1]).toEqual({
      ...(controlId ? { controlId } : {
        expectedHeadEntryId: 'e-assistant', agentId: 'agent-local',
        modelOverride: { type: 'LOCAL', model: 'opus', effort: 'low' },
      }),
      contents: [{ type: 'TEXT', text: 'hello world' }],
    })
    if (controlId) return

    const completedExecution = createLocalExecution('opus', 'low')
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(snapshotOf(threadFixture(THREAD_ID, {
      version: '2', headEntryId: 'local-completed',
      branchSettings: branchSettings({ agentId: 'agent-local', agentName: 'local', driver: 'local', execution: completedExecution }),
    }), { activeControlId: null }))
    await act(() => client.invalidateQueries({ queryKey: queryKeys.threads.snapshot(THREAD_ID) }))
    await waitFor(() => expect(result.current.branchState?.headEntryId).toBe('local-completed'))
    expect(result.current.draft?.execution).toEqual(completedExecution)
    expect(result.current.draft).toEqual(result.current.branchState?.base)
  })

  it('starts a turn using the selected owned Agent ID and builtin model override', async () => {
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(
      snapshotOf(threadFixture(THREAD_ID), { activeControlId: null }),
    )
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(createClient()),
    })
    await waitFor(() => expect(result.current.branchState).not.toBeNull())

    act(() => {
      result.current.selectAgent('agent-coder')
    })
    act(() => result.current.selectModel(modelChoice({ modelId: 'model-gpt5', modelName: 'GPT-5', variant: 'v2' })))
    expect(harnessService.sendThreadTurn).not.toHaveBeenCalled()

    await send(result)
    expect(harnessService.sendThreadTurn).toHaveBeenCalledWith(
      THREAD_ID,
      {
        expectedHeadEntryId: 'e-assistant',
        agentId: 'agent-coder',
        modelOverride: { type: 'BUILTIN', modelId: 'model-gpt5', variant: 'v2' },
        contents: [{ type: 'TEXT', text: 'hello world' }],
      },
      expect.any(String),
    )
  })
  it('clears the explicit override when returning to Agent default', async () => {
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(snapshotOf(threadFixture(THREAD_ID, {
      branchSettings: branchSettings({ execution: null }),
    }), { activeControlId: null }))
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(createClient()),
    })
    await waitFor(() => expect(result.current.branchState).not.toBeNull())
    act(() => result.current.selectModel(modelChoice()))
    expect(result.current.draft?.execution).not.toBeNull()
    expect(result.current.draft).not.toEqual(result.current.branchState?.base)
    act(() => result.current.clearModelOverride())
    expect(result.current.draft?.execution).toBeNull()
    expect(result.current.draft).toEqual(result.current.branchState?.base)
  })

  it('drops a persisted override for a shared Agent once ownership is known and sends no override', async () => {
    vi.mocked(agentService.listAgents).mockResolvedValue([])
    vi.mocked(fetch).mockImplementation(async () => Response.json([
      { id: 'agent-shared', name: 'shared', driver: 'builtin', ownerId: 'other', sharedInSpace: true },
    ]))
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(snapshotOf(threadFixture(THREAD_ID, {
      branchSettings: branchSettings({
        agentId: 'agent-shared',
        agentName: 'shared',
        execution: createBuiltinExecution('model-shared', 'high', 'Shared model'),
      }),
    }), { activeControlId: null }))
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(createClient()),
    })
    await waitFor(() => expect(result.current.selectedAgent?.owned).toBe(false))
    expect(result.current.draft?.execution).toBeNull()
    expect(result.current.branchState?.base.execution).toBeNull()
    expect(result.current.draft).toEqual(result.current.branchState?.base)

    await send(result)
    expect(vi.mocked(harnessService.sendThreadTurn).mock.calls[0]?.[1]).toEqual({
      expectedHeadEntryId: 'e-assistant',
      agentId: 'agent-shared',
      contents: [{ type: 'TEXT', text: 'hello world' }],
    })
  })

  it('keeps the selected Agent and model label when the Agent directory refetch fails', async () => {
    const client = createClient()
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(client),
    })
    const models = [{ id: 'model-minimax', name: 'MiniMax' }] as never
    const modelLabel = () => resolveDisplayModel({
      activeTurn: false,
      threadSettings: branchSettings(),
      draft: result.current.draft,
      selectedAgent: result.current.selectedAgent,
      selectedAgentResolved: result.current.selectedAgentResolved,
      models,
      agentDefaultLabel: 'd',
    }).modelLabel
    await waitFor(() => expect(modelLabel()).toContain('MiniMax'))
    vi.mocked(agentService.listAgents).mockRejectedValue(new Error('offline'))
    await act(async () => {
      await client.refetchQueries({ queryKey: queryKeys.agents.list })
    })
    await waitFor(() => expect(client.getQueryCache()
      .find({ queryKey: queryKeys.agents.list })?.state.status).toBe('error'))
    expect(result.current.selectedAgent?.id).toBe('agent-assistant')
    expect(modelLabel()).toContain('MiniMax')
  })

  it('drops the Agent and model choices once the server rejects the Agent directories', async () => {
    const client = createClient()
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(client),
    })
    await waitFor(() => expect(result.current.selectedAgent?.id).toBe('agent-assistant'))
    await waitFor(() => expect(result.current.agentOptionsLoaded).toBe(true))
    expect(result.current.selectedAgentResolved).toBe(true)

    vi.mocked(agentService.listAgents).mockRejectedValue(new ApiError('forbidden', 403))
    vi.mocked(fetch).mockImplementation(async () => Response.json({ title: 'not found' }, { status: 404 }))
    await act(async () => { await client.refetchQueries() })

    await waitFor(() => expect(result.current.selectedAgent).toBeUndefined())
    expect(result.current.selectedAgentResolved).toBe(false)
    expect(result.current.agentOptionsLoaded).toBe(false)
    expect(result.current.agentOptions).toEqual([])
    expect(result.current.draft?.agentId).toBe('agent-assistant')
  })

  it('does not submit a turn while the Agent is deleted', async () => {
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(snapshotOf(threadFixture(THREAD_ID, {
      branchSettings: branchSettings({
        agentId: 'agent-deleted',
        agentName: null,
        driver: null,
        execution: null,
        modelName: null,
        variant: null,
      }),
    }), { activeControlId: null }))
    const { result } = renderHook(() => useTestBoundBranchPanel({ threadId: THREAD_ID }), {
      wrapper: clientWrapper(createClient()),
    })
    await waitFor(() => expect(result.current.agentOptionsLoaded).toBe(true))
    await send(result)
    expect(harnessService.sendThreadTurn).not.toHaveBeenCalled()
  })

})

