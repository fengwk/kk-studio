import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AccountContext } from '@/features/account/account-context'
import { DraftPaneRenderer } from '@/features/thread/workspace'
import type { PaneOpenTarget } from '@/features/workspace/pane-target'
import { ApiError, request } from '@/shared/api/client'
import type {
  AgentDTO,
  EnvironmentSummaryDTO,
  HarnessThreadSnapshotDTO,
  ModelSummaryDTO,
  StudioAccountDTO,
} from '@/shared/api/generated/contracts'
import { ApplicationEventProvider } from '@/shared/app-events'
import { queryKeys } from '@/shared/lib/query-keys'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'

vi.mock('@/shared/api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/shared/api/client')>()
  return { ...actual, request: vi.fn() }
})

const mockedRequest = vi.mocked(request)
const draftId = '10000000-0000-4000-8000-000000000003'
const sendStorageKey = `kk-studio.session-send:workspace-draft:${JSON.stringify(['u1', 'space-1', draftId])}`

const READY_AGENTS: AgentDTO[] = [
  {
    id: 'agent-default', name: 'default-agent', description: null, driver: 'builtin',
    tools: [], skills: [], subagentIds: [], launchArgs: [], archived: false,
    sharedSpaceCount: 0, version: '1', createdAt: 0, updatedAt: 0, defaultModelId: 'model-gpt-test', variant: 'high',
  },
]

const READY_MODELS: ModelSummaryDTO[] = [
  { name: 'gpt-test', type: 'MODEL', variantIds: ['high', 'low'], defaultVariant: 'high' },
  { name: 'team-group', type: 'GROUP', variantIds: ['fast'], defaultVariant: 'fast' },
]

const READY_ENVS: EnvironmentSummaryDTO[] = [
  { id: 'env-1', name: 'local-env', status: 'READY', ready: true, capabilities: [] },
]

function createdThreadSnapshot(sessionId: string, threadId: string): HarnessThreadSnapshotDTO {
  return {
    version: '1',
    thread: {
      threadId,
      sessionId,
      rootThreadId: threadId,
      parentThreadId: null,
      name: 'main',
      headEntryId: 'root-entry',
      yoloEnabled: false,
      nextCommandSequence: '1',
      version: '1',
      status: 'IDLE',
      executionControl: 'RUNNABLE',
      branchSettings: {
        agentName: 'default-agent', execution: { driver: 'builtin', settings: {} },
      },
      createdAt: 0,
      updatedAt: 0,
    },
    baseEntryId: null,
    entries: [{
      entryId: 'root-entry', sessionId, parentEntryId: null,
      entryType: 'ROOT', payload: {}, createdAt: 0, usageCost: null,
    }],
    queuedCommands: [],
    activeAssistantOutput: null,
    generationFailures: [],
    toolInvocations: [],
    stopReceipts: [],
    unconfirmedExecutions: [],
  }
}

function renderDraftPane({
  user = { id: 'u1', username: 'alice', role: 'USER' },
  defaultAgentName = 'default-agent' as string | null,
  defaultEnvironmentId = 'env-1' as string | null,
  replace = vi.fn<(next: PaneOpenTarget) => void>(),
  onUnsentChange = vi.fn<(unsent: boolean) => void>(),
  focusTree,
}: {
  user?: StudioAccountDTO | null
  defaultAgentName?: string | null
  defaultEnvironmentId?: string | null
  replace?: (next: PaneOpenTarget) => void
  onUnsentChange?: (unsent: boolean) => void
  focusTree?: () => void
} = {}) {
  const sockets = new FakeApplicationEventChannelHarness()
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity } } })
  const utils = render(
    <QueryClientProvider client={queryClient}>
      <AccountContext.Provider value={{ user, refresh: async () => {}, signOut: async () => {} }}>
        <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
          <MemoryRouter>
            <DraftPaneRenderer
              space={{
                id: 'space-1',
                archivedAt: null,
                title: 'Workspace',
                version: '1',
                treeVersion: '1',
                defaultAgentName,
                defaultEnvironmentId,
                defaultYoloEnabled: false,
              }}
              target={{ kind: 'draft', draftId, folderId: 'folder-1' }}
              active
              replace={replace}
              open={vi.fn()}
              openBeside={vi.fn()}
              onUnsentChange={onUnsentChange}
              focusTree={focusTree}
            />
          </MemoryRouter>
        </ApplicationEventProvider>
      </AccountContext.Provider>
    </QueryClientProvider>,
  )
  return { ...utils, queryClient, replace, onUnsentChange }
}

describe('DraftPaneRenderer', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  afterEach(() => {
    cleanup()
    vi.restoreAllMocks()
  })

  it('submits a new session, clears draft, and replaces the pane with the created thread', async () => {
    const user = userEvent.setup()
    const snapshot = createdThreadSnapshot('sess-1', 'thread-new')
    mockedRequest.mockImplementation((async (endpoint: string, params: { body?: unknown }) => {
      if (endpoint === 'GET /api/platform/agents') return READY_AGENTS
      if (endpoint === 'GET /api/platform/model-summaries') return READY_MODELS
      if (endpoint === 'GET /api/platform/environment-summaries') return READY_ENVS
      if (endpoint === 'POST /api/workspaces/{workspaceId}/sessions') {
        // The complete wire body and key must already be durable when the request starts.
        expect(sessionStorage.getItem(sendStorageKey)).toBe(JSON.stringify({ key: draftId, body: params.body, rejected: false }))
        return { sessionId: 'sess-1', threadId: 'thread-new', commandId: 'cmd-1', treeVersion: '1' }
      }
      if (endpoint === 'GET /api/harness/threads/{threadId}') return snapshot
      throw new Error(`Unexpected endpoint: ${endpoint}`)
    }) as unknown as typeof request)

    const { replace, onUnsentChange, queryClient } = renderDraftPane()
    const editor = await screen.findByRole('textbox')
    await user.type(editor, 'Hello workspace')
    await waitFor(() => expect(onUnsentChange).toHaveBeenCalledWith(true))
    await user.click(screen.getByRole('button', { name: '发送消息' }))

    await waitFor(() => expect(replace).toHaveBeenCalledWith({ kind: 'thread', threadId: 'thread-new' }))
    expect(onUnsentChange).toHaveBeenCalledWith(false)
    expect(sessionStorage.getItem(sendStorageKey)).toBeNull()
    // Ensure prefetch used the current endpoint and produced a full, cached baseline.
    await waitFor(() => expect(queryClient.getQueryData(queryKeys.threads.snapshot('thread-new'))).toEqual(snapshot))
    expect(mockedRequest).toHaveBeenCalledWith('GET /api/platform/agents', {})
    expect(mockedRequest).toHaveBeenCalledWith(
      'POST /api/workspaces/{workspaceId}/sessions',
      expect.objectContaining({
        path: { workspaceId: 'space-1' },
        body: expect.objectContaining({
          folderId: 'folder-1',
          agentName: 'agent-default',
          modelSelection: null,
          yoloEnabled: false,
        }),
      }),
      { idempotencyKey: draftId },
    )
  })

  it('replays the first-send key with the uploaded Temp receipt and target Environment', async () => {
    const body = {
      folderId: 'folder-1', agentName: 'agent-default', environmentId: 'env-1',
      message: [{ type: 'TEMP_ATTACHMENT', receiptId: '22222222-2222-4222-8222-222222222222' }],
      modelSelection: null, yoloEnabled: false,
    }
    sessionStorage.setItem(sendStorageKey, JSON.stringify({ key: draftId, body, rejected: false }))
    const snapshot = createdThreadSnapshot('sess-temp', 'thread-temp')
    mockedRequest.mockImplementation((async (endpoint: string) => {
      if (endpoint === 'GET /api/platform/agents') return READY_AGENTS
      if (endpoint === 'GET /api/platform/model-summaries') return READY_MODELS
      if (endpoint === 'GET /api/platform/environment-summaries') return READY_ENVS
      if (endpoint === 'POST /api/workspaces/{workspaceId}/sessions') {
        return { sessionId: 'sess-temp', threadId: 'thread-temp', commandId: 'cmd-temp', treeVersion: '1' }
      }
      if (endpoint === 'GET /api/harness/threads/{threadId}') return snapshot
      throw new Error(`Unexpected endpoint: ${endpoint}`)
    }) as unknown as typeof request)

    const { replace } = renderDraftPane()
    await userEvent.setup().click(await screen.findByRole('button', { name: '重试' }))

    await waitFor(() => expect(replace).toHaveBeenCalledWith({ kind: 'thread', threadId: 'thread-temp' }))
    expect(mockedRequest).toHaveBeenCalledWith(
      'POST /api/workspaces/{workspaceId}/sessions',
      { path: { workspaceId: 'space-1' }, body },
      { idempotencyKey: draftId },
    )
  })

  it('restores the editable draft independently of the first-send record and isolates across users', async () => {
    mockedRequest.mockResolvedValue([])
    localStorage.setItem(`kk-studio.composer-draft:workspace-draft:${JSON.stringify(['u1', 'space-1', draftId])}`, JSON.stringify({
      parts: [{ type: 'text', text: 'Previous unsent draft' }],
    }))
    localStorage.setItem(`kk-studio.composer-draft:workspace-draft:${JSON.stringify(['u2', 'space-1', draftId])}`, JSON.stringify({
      parts: [{ type: 'text', text: 'Other user draft' }],
    }))

    const { onUnsentChange, unmount } = renderDraftPane()
    expect(await screen.findByRole('textbox')).toHaveTextContent('Previous unsent draft')
    expect(onUnsentChange).toHaveBeenCalledWith(true)
    unmount()

    renderDraftPane({ user: { id: 'u3', username: 'charlie', role: 'USER' } })
    expect(await screen.findByRole('textbox')).toHaveTextContent('')
  })

  it('does not send when saving the replay record fails', async () => {
    const user = userEvent.setup()
    mockedRequest.mockImplementation(async (endpoint: string) => {
      if (endpoint === 'GET /api/platform/agents') return READY_AGENTS
      if (endpoint === 'GET /api/platform/model-summaries') return READY_MODELS
      if (endpoint === 'GET /api/platform/environment-summaries') return READY_ENVS
      throw new Error(`Unexpected endpoint: ${endpoint}`)
    })
    const setItem = Storage.prototype.setItem
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(function (this: Storage, key, value) {
      if (this === sessionStorage && key === sendStorageKey) throw new DOMException('Storage full', 'QuotaExceededError')
      setItem.call(this, key, value)
    })

    renderDraftPane()
    const editor = await screen.findByRole('textbox')
    await user.type(editor, 'Keep this draft')
    await user.click(screen.getByRole('button', { name: '发送消息' }))

    // A quota error leaves the composer intact and prevents any session POST.
    expect(await screen.findByText('无法保存发送记录，未发送消息；请重试。')).toBeInTheDocument()
    expect(editor).toHaveTextContent('Keep this draft')
    expect(mockedRequest.mock.calls.map(([endpoint]) => endpoint)).not.toContain('POST /api/workspaces/{workspaceId}/sessions')
  })

  it.each([
    new ApiError('network lost', 0, 'network_error'),
    new ApiError('timed out', undefined, 'timeout'),
    new ApiError('unavailable', 503),
    // 非应用 400 在 client 中只有 HTTP fallback code，不代表业务明确拒绝。
    new ApiError('generic bad request', 400, 'validation'),
    // 未知冲突码在非 409 状态下不构成明确拒绝。
    new ApiError('other conflict', 502, 'conflict', undefined, 'OTHER_CONFLICT'),
  ])('shows retry after $message and unlocks on INVALID_FOLDER', async (failure) => {
    const user = userEvent.setup()
    let sessionCall = 0
    mockedRequest.mockImplementation((async (endpoint: string) => {
      if (endpoint === 'GET /api/platform/agents') return READY_AGENTS
      if (endpoint === 'GET /api/platform/model-summaries') return READY_MODELS
      if (endpoint === 'GET /api/platform/environment-summaries') return READY_ENVS
      if (endpoint === 'POST /api/workspaces/{workspaceId}/sessions') {
        sessionCall += 1
        if (sessionCall === 1) throw failure
        if (sessionCall === 2) throw new ApiError('invalid folder', 400, 'validation', undefined, 'INVALID_FOLDER', 'Folder is unavailable')
        return { sessionId: 'sess-2', threadId: 'thread-recovered', commandId: 'cmd-2', treeVersion: '2' }
      }
      if (endpoint === 'GET /api/harness/threads/{threadId}') return createdThreadSnapshot('sess-2', 'thread-recovered')
      throw new Error(`Unexpected endpoint: ${endpoint}`)
    }) as unknown as typeof request)

    const { replace } = renderDraftPane()
    const editor = await screen.findByRole('textbox')
    await user.type(editor, 'Test retry')
    await user.click(screen.getByRole('button', { name: '发送消息' }))

    // 未获明确回执时锁定编辑，只允许重放原请求。
    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('未收到发送结果')
    const frozen = sessionStorage.getItem(sendStorageKey)
    expect(JSON.parse(frozen!)).toMatchObject({ key: draftId, rejected: false })
    await user.click(screen.getByRole('button', { name: '重试' }))

    // A definite rejection unlocks editing without removing the record before success.
    await waitFor(() => expect(screen.getByText('此目录已不可用。请选择其他目录后再发送。')).toBeInTheDocument())
    const posts = mockedRequest.mock.calls.filter(([endpoint]) => endpoint === 'POST /api/workspaces/{workspaceId}/sessions')
    expect(posts).toHaveLength(2)
    expect(posts[1]).toEqual(posts[0])
    expect(JSON.parse(sessionStorage.getItem(sendStorageKey)!)).toEqual({ ...JSON.parse(frozen!), rejected: true })

    await user.type(editor, ' corrected')
    await user.click(screen.getByRole('button', { name: '发送消息' }))
    await waitFor(() => expect(replace).toHaveBeenCalledWith({ kind: 'thread', threadId: 'thread-recovered' }))
    const corrected = mockedRequest.mock.calls.filter(([endpoint]) => endpoint === 'POST /api/workspaces/{workspaceId}/sessions')
    expect(corrected).toHaveLength(3)
    expect(corrected[2]).toEqual([
      'POST /api/workspaces/{workspaceId}/sessions',
      expect.objectContaining({ body: expect.objectContaining({ message: [{ type: 'TEXT', text: 'Test retry corrected' }] }) }),
      { idempotencyKey: expect.any(String) },
    ])
    expect(corrected[2]![2]).not.toEqual({ idempotencyKey: draftId })
  })

  it('rotates the key after a confirmed idempotency conflict', async () => {
    const user = userEvent.setup()
    const post = vi.fn()
      .mockRejectedValueOnce(new ApiError('key reused', 409, 'conflict', undefined, 'IDEMPOTENCY_KEY_REUSED'))
      .mockResolvedValueOnce({ sessionId: 'sess-conflict', threadId: 'thread-conflict', commandId: 'cmd-conflict', treeVersion: '1' })
    mockedRequest.mockImplementation((async (endpoint: string, params: unknown, options: unknown) => {
      if (endpoint === 'GET /api/platform/agents') return READY_AGENTS
      if (endpoint === 'GET /api/platform/model-summaries') return READY_MODELS
      if (endpoint === 'GET /api/platform/environment-summaries') return READY_ENVS
      if (endpoint === 'POST /api/workspaces/{workspaceId}/sessions') return post(params, options)
      throw new Error(`Unexpected endpoint: ${endpoint}`)
    }) as typeof request)
    const { replace } = renderDraftPane()
    const editor = await screen.findByRole('textbox')
    await user.type(editor, 'Original message')
    await user.click(screen.getByRole('button', { name: '发送消息' }))
    await waitFor(() => expect(JSON.parse(sessionStorage.getItem(sendStorageKey)!).conflicted).toBe(true))

    await user.type(editor, ' corrected')
    await user.click(screen.getByRole('button', { name: '发送消息' }))
    await waitFor(() => expect(replace).toHaveBeenCalledWith({ kind: 'thread', threadId: 'thread-conflict' }))
    expect(post).toHaveBeenCalledTimes(2)
    expect(post.mock.calls[0]![1]).toEqual({ idempotencyKey: draftId })
    expect(post.mock.calls[1]![1]).not.toEqual({ idempotencyKey: draftId })
  })

  // The frozen key can be the original draft ID or one rotated after a confirmed conflict.
  it.each([draftId, '10000000-0000-4000-8000-000000000011'])('keeps the frozen send %s intact when retry requires login', async (key) => {
    const body = { agentName: 'removed-agent', message: [{ type: 'TEXT', text: 'May already be accepted' }], yoloEnabled: true }
    const frozen = JSON.stringify({ key, body, rejected: false })
    sessionStorage.setItem(sendStorageKey, frozen)
    const post = vi.fn()
      .mockRejectedValueOnce(new ApiError('login required', 401, 'unauthorized', undefined, 'NOT_AUTHENTICATED'))
      .mockResolvedValueOnce({ threadId: 'thread-recovered' })
    mockedRequest.mockImplementation((async (endpoint: string, params: unknown, options: unknown) => {
      if (endpoint === 'GET /api/platform/agents') return READY_AGENTS
      if (endpoint === 'GET /api/platform/model-summaries') return READY_MODELS
      if (endpoint === 'GET /api/platform/environment-summaries') return READY_ENVS
      if (endpoint === 'POST /api/workspaces/{workspaceId}/sessions') return post(params, options)
      throw new Error(`Unexpected endpoint: ${endpoint}`)
    }) as typeof request)

    const user = userEvent.setup()
    const { replace } = renderDraftPane()
    const picker = await screen.findByRole('button', { name: '会话 Agent' })
    expect(picker).toBeDisabled()
    await user.click(await screen.findByRole('button', { name: '重试' }))
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1))
    const retry = await screen.findByRole('button', { name: '重试' })
    expect(sessionStorage.getItem(sendStorageKey)).toBe(frozen)
    await user.click(retry)

    await waitFor(() => expect(replace).toHaveBeenCalledWith({ kind: 'thread', threadId: 'thread-recovered' }))
    expect(post.mock.calls).toEqual(Array.from({ length: 2 }, () => [
      { path: { workspaceId: 'space-1' }, body }, { idempotencyKey: key },
    ]))
    expect(sessionStorage.getItem(sendStorageKey)).toBeNull()
  })

  it('lets a member choose a usable Agent without a workspace default and freezes it in the request', async () => {
    const user = userEvent.setup()
    let failAgents = true
    mockedRequest.mockImplementation(async (endpoint: string) => {
      if (endpoint === 'GET /api/platform/agents') {
        if (failAgents) throw new Error('agents down')
        return [
          ...READY_AGENTS,
          { ...READY_AGENTS[0]!, id: 'agent-unavailable', name: 'unavailable-agent', archived: true },
          { ...READY_AGENTS[0]!, id: 'agent-reviewer', name: 'reviewer', variant: 'low' },
          { ...READY_AGENTS[0]!, id: 'agent-external', name: 'external-agent', driver: 'codex', defaultModelId: null, variant: null },
        ]
      }
      if (endpoint === 'POST /api/workspaces/{workspaceId}/sessions') throw new ApiError('unavailable', 503)
      if (endpoint === 'GET /api/platform/model-summaries') return READY_MODELS
      if (endpoint === 'GET /api/platform/environment-summaries') return []
      throw new Error(`Unexpected endpoint: ${endpoint}`)
    })

    renderDraftPane({ defaultAgentName: null })
    expect(await screen.findByRole('alert')).toHaveTextContent('请求失败')
    failAgents = false
    await user.click(screen.getByRole('button', { name: '重试' }))

    await user.type(screen.getByRole('textbox'), 'Review this workspace')
    const send = screen.getByRole('button', { name: '发送消息' })
    expect(send).toBeDisabled()
    const picker = await screen.findByRole('button', { name: '会话 Agent' })
    await user.click(picker)
    expect(screen.queryByRole('option', { name: 'unavailable-agent' })).not.toBeInTheDocument()
    await user.click(screen.getByRole('option', { name: 'external-agent' }))
    expect(screen.getByRole('button', { name: '模型与预设' })).toBeDisabled()
    await user.click(picker)
    await user.click(screen.getByRole('option', { name: 'reviewer' }))
    expect(screen.getByRole('button', { name: '模型与预设' })).toBeDisabled()
    await user.click(send)
    expect(await screen.findByRole('alert')).toHaveTextContent('未收到发送结果')
    expect(picker).toBeDisabled()
    expect(JSON.parse(sessionStorage.getItem(sendStorageKey)!)).toMatchObject({
      key: draftId, body: { agentName: 'agent-reviewer', modelSelection: null },
    })
  })

  it('offers Agent settings to an admin when the directory is empty', async () => {
    mockedRequest.mockImplementation((async (endpoint: string) => {
      if (endpoint === 'GET /api/platform/agents') return []
      if (endpoint === 'GET /api/platform/model-summaries') return []
      if (endpoint === 'GET /api/platform/environment-summaries') return []
      return {}
    }) as unknown as typeof request)
    renderDraftPane({
      user: { id: 'admin-1', username: 'admin', role: 'ADMIN' },
      defaultAgentName: null,
      defaultEnvironmentId: null,
    })
    await waitFor(() => expect(screen.getByRole('link', { name: 'Agent 设置' })).toHaveAttribute('href', '/settings/agents'))
  })

  it('supports /tree on an empty draft when focusTree is available without exposing /compact or sending a message', async () => {
    const user = userEvent.setup()
    const focusTree = vi.fn()
    mockedRequest.mockImplementation((async (endpoint: string) => {
      if (endpoint === 'GET /api/platform/agents') return READY_AGENTS
      if (endpoint === 'GET /api/platform/model-summaries') return READY_MODELS
      if (endpoint === 'GET /api/platform/environment-summaries') return READY_ENVS
      throw new Error(`Unexpected endpoint: ${endpoint}`)
    }) as unknown as typeof request)

    const { onUnsentChange } = renderDraftPane({ focusTree })
    const editor = await screen.findByRole('textbox')
    await user.click(screen.getByRole('button', { name: '打开命令表' }))
    expect(screen.queryByRole('option', { name: /compact/i })).toBeNull()
    expect(screen.getByRole('option', { name: /tree/i })).toBeInTheDocument()

    await user.type(editor, '/tree')
    await user.keyboard('{Enter}')

    expect(focusTree).toHaveBeenCalledTimes(1)
    expect(editor).toHaveTextContent('')
    expect(onUnsentChange).toHaveBeenLastCalledWith(false)
    expect(mockedRequest).not.toHaveBeenCalledWith('POST /api/workspaces/{workspaceId}/sessions', expect.anything(), expect.anything())
  })

  it('never sends /tree as a regular message when focusTree is unavailable', async () => {
    const user = userEvent.setup()
    mockedRequest.mockImplementation((async (endpoint: string) => {
      if (endpoint === 'GET /api/platform/agents') return READY_AGENTS
      if (endpoint === 'GET /api/platform/model-summaries') return READY_MODELS
      if (endpoint === 'GET /api/platform/environment-summaries') return READY_ENVS
      throw new Error(`Unexpected endpoint: ${endpoint}`)
    }) as unknown as typeof request)

    renderDraftPane()
    const editor = await screen.findByRole('textbox')
    await user.type(editor, '/tree')
    await user.keyboard('{Enter}')

    expect(mockedRequest).not.toHaveBeenCalledWith('POST /api/workspaces/{workspaceId}/sessions', expect.anything(), expect.anything())
  })
})
