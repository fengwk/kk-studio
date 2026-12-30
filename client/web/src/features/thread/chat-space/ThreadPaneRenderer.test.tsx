import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import * as tempAttachments from '@/platform/app-events/temp-attachments'
import { fakeTempUpload, fileOf } from '@/test-support/composer-fixtures'
import { AccountContext } from '@/features/account/account-context'
import { createResourcePart, createTextPart } from '@/features/thread/composer/composer-parts'
import { loadThreadDraft, saveThreadDraftParts } from '@/features/thread/runtime/state/thread-draft-store'
import { clearBoundPendingMessage, loadBoundPendingMessage, retryBoundPendingMessage, saveBoundPendingMessage } from '../runtime/state/pending-request-store'
import { ThreadPaneRenderer } from '@/features/thread/chat-space'
import type { PaneFocusIntent, PaneOpenTarget } from '@/features/chat-space/pane-target'
import { chatSpaceKeys } from '@/features/chat-space/queries'
import { agentService } from '@/shared/api/agent-service'
import { ApiError } from '@/shared/api/client'
import * as apiClient from '@/shared/api/client'
import type { ChatSpaceEnvironmentDTO, ChatSpaceMergeDTO, ChatSpaceTreeDTO, HarnessThreadSnapshotDTO } from '@/shared/api/generated/contracts'
import { testChatSpaceEnvironment } from '@/test-support/environment-test-fixtures'
import { harnessService } from '@/shared/api/harness-service'
import { interactionService } from '@/shared/api/interaction-service'
import { ApplicationEventProvider } from '@/platform/app-events'
import { queryKeys } from '@/shared/lib/query-keys'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'

const THREAD = '286424977992236885'
const CHILD_THREAD = '2004411895992236885'
const SESSION = '572756130992236885'
const ROOT_ENTRY = '859087283992236885'
const MESSAGE_ENTRY = '1718080742992236885'
const TURN_END_ENTRY = '2290743048992236885'
const HEAD_MESSAGE_ENTRY = '2577074201992236885'
const HEAD_TURN_END_ENTRY = '2863405354992236885'
const BRANCH_AGENT_ID = '3149736507992236885'
const BRANCHED_THREAD_ID = '3436067660992236885'

function treeNode(threadId: string, parentThreadId: string | null = null) {
  return {
    threadId,
    kind: parentThreadId == null ? 'USER' as const : 'SUBAGENT' as const,
    parentThreadId,
    name: 'Main',
    agentId: 'agent-assistant',
    agentName: 'agent',
    driver: 'builtin',
    execution: null,
    modelName: 'MiniMax',
    variant: 'default',
    status: 'IDLE' as const,
    executionControl: 'RUNNABLE' as const,
    turnCount: 0,
    toolCallCount: 0,
    outcome: null,
    updatedAt: 0,
  }
}

/** 一个已发送过用户消息、当前空闲的 Thread：ArrowUp 可以召回这条消息。 */
function idleThreadWithSentMessage(): HarnessThreadSnapshotDTO {
  const root = {
    entryId: ROOT_ENTRY,
    sessionId: SESSION,
    parentEntryId: null,
    entryType: 'ROOT',
    payload: {},
    createdAt: 0,
    usageCost: null,
  } satisfies HarnessThreadSnapshotDTO['entries'][number]
  return {
    jobs: [],
    activeControlId: null,
    thread: {
      threadId: THREAD,
      name: 'Thread',
      sessionId: SESSION,
      headEntryId: MESSAGE_ENTRY,
      parentThreadId: null,
      rootThreadId: THREAD,
      yoloEnabled: false,
      version: '1',
      status: 'IDLE',
      executionControl: 'RUNNABLE',
      branchSettings: {
        agentId: 'agent-assistant',
        agentName: 'agent',
        driver: 'builtin',
        execution: null,
        modelName: 'MiniMax',
        variant: 'default',
      },
      contextWindow: 128_000,
      createdAt: 0,
      updatedAt: 0,
    },
    baseEntryId: null,
    entries: [root, {
      ...root,
      entryId: MESSAGE_ENTRY,
      parentEntryId: ROOT_ENTRY,
      entryType: 'MESSAGE',
      payload: { message: { role: 'USER', contents: [{ type: 'text', text: 'sent earlier' }] } },
    }, {
      ...root,
      entryId: TURN_END_ENTRY,
      parentEntryId: MESSAGE_ENTRY,
      entryType: 'TURN_END',
      payload: { reason: 'COMPLETED' },
    }],
    queuedCommands: [],
    activeAssistantOutput: null,
    generationFailures: [],
    toolInvocations: [],
    stopReceipts: [],
    unconfirmedExecutions: [],
  }
}

let sockets: FakeApplicationEventChannelHarness
let queryClient: QueryClient

beforeEach(() => {
  sockets = new FakeApplicationEventChannelHarness()
  queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity } } })
  vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('fixture does not use network')))
  vi.spyOn(agentService, 'listAgents').mockResolvedValue([])
  vi.spyOn(agentService, 'listModels').mockResolvedValue([])
  vi.spyOn(harnessService, 'getThreadSnapshot').mockResolvedValue(idleThreadWithSentMessage())
})

afterEach(() => {
  cleanup()
  queryClient.clear()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

function renderThreadPane({
  threadId = THREAD,
  replace = vi.fn<(next: PaneOpenTarget) => void>(),
  onUnsentChange = vi.fn<(unsent: boolean) => void>(),
  seedSnapshot = true,
  active = true,
  focusIntent,
  onConsumeFocusIntent,
  focusTree,
  openBeside = () => {},
}: {
  threadId?: string
  replace?: (next: PaneOpenTarget) => void
  onUnsentChange?: (unsent: boolean) => void
  seedSnapshot?: boolean
  active?: boolean
  focusIntent?: PaneFocusIntent
  onConsumeFocusIntent?: (token: number) => void
  focusTree?: () => void
  openBeside?: (next: PaneOpenTarget) => void
} = {}) {
  const noop = () => {}
  if (seedSnapshot) {
    queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), idleThreadWithSentMessage())
  }
  // The thread tree is filled by realtime events; these renderer tests seed it directly.
  if (queryClient.getQueryData(queryKeys.threads.tree(threadId)) == null) {
    queryClient.setQueryData(queryKeys.threads.tree(threadId), [treeNode(threadId)])
  }
  const pane = (archivedAt?: number) => (
    <QueryClientProvider client={queryClient}>
      <AccountContext.Provider value={{
        user: { id: 'u-test', username: 'tester', role: 'USER' },
        refresh: async () => {},
        signOut: async () => {},
      }}>
        <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
          <MemoryRouter>
            <ThreadPaneRenderer
              space={{ id: 'space', title: 'Space', version: '1', archivedAt }}
              target={{ kind: 'thread', threadId }}
              active={active}
              replace={replace}
              open={noop}
              openBeside={openBeside}
              onUnsentChange={onUnsentChange}
              focusIntent={focusIntent}
              onConsumeFocusIntent={onConsumeFocusIntent}
              focusTree={focusTree}
            />
          </MemoryRouter>
        </ApplicationEventProvider>
      </AccountContext.Provider>
    </QueryClientProvider>
  )
  const utils = render(pane())
  return { ...utils, replace, onUnsentChange, setArchived: (archived: boolean) => utils.rerender(pane(archived ? 1 : undefined)) }
}

function placeCaretAtStart(editor: HTMLElement) {
  const range = document.createRange()
  range.selectNodeContents(editor)
  range.collapse(true)
  window.getSelection()?.removeAllRanges()
  window.getSelection()?.addRange(range)
}

describe('ThreadPaneRenderer', () => {
  // Both lists can contain the same name. Only the placed ID's status in this space is authoritative.
  it.each([
    { scenario: 'a shared environment online', ownerId: 'other-user', ready: true, sameName: false },
    { scenario: 'a shared environment offline with an online same-name personal environment', ownerId: 'other-user', ready: false, sameName: true },
    { scenario: 'a personal environment offline', ownerId: 'u-test', ready: false, sameName: false },
    { scenario: 'a placed environment no longer in the space list', ownerId: 'other-user', ready: false, sameName: true, missing: true },
  ])('shows $scenario in the footer', async ({ ownerId, ready, sameName, missing }) => {
    const placed = testChatSpaceEnvironment({
      id: 'placed', name: 'Workshop', ownerId, sharedInSpace: ownerId !== 'u-test',
      status: ready ? 'READY' : 'OFFLINE',
    })
    const personal = testChatSpaceEnvironment({
      id: 'personal', name: sameName ? 'Workshop' : 'My own environment', ownerId: 'u-test',
    })
    // The workbench caches the directory's WebSocket baseline before opening the pane.
    queryClient.setQueryData(chatSpaceKeys.tree('space'), {
      groups: [], sessions: [{ workspaceMode: 'EXISTING', id: SESSION, position: 0, title: 'My Session',
        threads: [], environmentId: placed.id, cwd: '/workspace', createdByUserId: 'u-test' }],
    } satisfies ChatSpaceTreeDTO)
    vi.mocked(fetch).mockImplementation(async (url) => {
      const json = (value: unknown) => new Response(JSON.stringify(value), { headers: { 'Content-Type': 'application/json' } })
      if (url === '/api/chat-spaces/space/environments') return json(missing ? [personal] : [personal, placed])
      throw new Error(`Unexpected request: ${String(url)}`)
    })

    renderThreadPane()
    const footer = screen.getByRole('contentinfo', { name: 'Thread 状态' })
    const status = missing ? '环境不可用' : ready ? 'Workshop' : 'Workshop · 不可用'
    expect(await within(footer).findByText(status, { exact: true })).toBeVisible()
  })

  it.each(['从此处分支', '复制会话'])('closes %s on archive without losing the draft or history', async name => {
    const user = userEvent.setup()
    await saveThreadDraftParts('u-test', THREAD, [createTextPart('keep this draft')], [])
    queryClient.setQueryData(chatSpaceKeys.tree('space'), {
      groups: [], sessions: [{ workspaceMode: 'EXISTING', id: SESSION, position: 0, title: 'Session', threads: [],
        environmentId: 'env', cwd: '/workspace', createdByUserId: 'u-test' }],
    } satisfies ChatSpaceTreeDTO)
    const { setArchived, onUnsentChange } = renderThreadPane()
    await waitFor(() => expect(screen.getByRole('textbox')).toHaveTextContent('keep this draft'))
    await user.click(screen.getByRole('button', { name }))
    expect(await screen.findByRole('dialog')).toBeVisible()
    setArchived(true)
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(screen.queryByRole('button', { name })).toBeNull()
    expect(screen.queryByRole('textbox')).toBeNull()
    expect(screen.getByText('sent earlier')).toBeVisible()
    expect(onUnsentChange).toHaveBeenLastCalledWith(true)
    setArchived(false)
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(screen.getByRole('textbox')).toHaveTextContent('keep this draft')
  })

  it.each(['RUNNING', 'WAITING'] as const)('allows stopping a %s turn without offering input in an archived space', async status => {
    const snapshot = idleThreadWithSentMessage()
    snapshot.thread.status = status
    snapshot.currentActorId = 'u-test'
    snapshot.activeControlId = 'running'
    queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), snapshot)
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(snapshot)
    const stop = vi.spyOn(harnessService, 'stopThread').mockRejectedValue(new Error('network drop'))
    renderThreadPane({ seedSnapshot: false }).setArchived(true)
    expect(screen.queryByRole('textbox')).toBeNull()
    expect(screen.queryByRole('button', { name: '权限模式' })).toBeNull()
    if (status === 'WAITING') expect(screen.getByText('等待后台任务回执')).toBeVisible()
    await userEvent.click(screen.getByRole('button', { name: '停止全部' }))
    await waitFor(() => expect(stop).toHaveBeenCalledOnce())
  })

  it('uses the branch real cwd for uploads when a managed session cwd is null', async () => {
    const { tempUpload } = fakeTempUpload()
    vi.spyOn(tempAttachments, 'bindTempAttachmentUpload').mockReturnValue(tempUpload)
    queryClient.setQueryData(chatSpaceKeys.tree('space'), {
      groups: [], sessions: [{
        workspaceMode: 'MANAGED', id: SESSION, position: 0, title: 'Managed',
        threads: [{ id: THREAD, title: 'Main', cwd: '/managed/branch-cwd' }],
        environmentId: 'env', cwd: null, createdByUserId: 'u-test',
      }],
    } satisfies ChatSpaceTreeDTO)
    renderThreadPane()
    await waitFor(() => expect(tempAttachments.bindTempAttachmentUpload).toHaveBeenCalledWith(
      expect.anything(), expect.objectContaining({ cwd: '/managed/branch-cwd' }),
    ))
  })

  it('keeps draft attachment retry identity through archive and restore', async () => {
    const user = userEvent.setup()
    const { tempUpload } = fakeTempUpload({ failTimes: 1 })
    const bindSpy = vi.spyOn(tempAttachments, 'bindTempAttachmentUpload').mockReturnValue(tempUpload)
    queryClient.setQueryData(chatSpaceKeys.tree('space'), {
      groups: [], sessions: [{ workspaceMode: 'EXISTING', id: SESSION, position: 0, title: 'Session', threads: [],
        environmentId: 'env', cwd: '/workspace', createdByUserId: 'u-test' }],
    } satisfies ChatSpaceTreeDTO)
    const { setArchived } = renderThreadPane()
    await user.upload(document.querySelector<HTMLInputElement>('input[type="file"]')!, fileOf('draft.txt', 'text/plain'))
    expect(bindSpy).toHaveBeenCalledWith(expect.anything(), expect.objectContaining({ sessionId: SESSION, threadId: THREAD }))
    const retry = { name: '重试上传 draft.txt' }
    expect(await screen.findByRole('button', retry)).toBeEnabled()
    setArchived(true)
    expect(screen.queryByRole('button', retry)).toBeNull()
    expect(tempUpload).toHaveBeenCalledOnce()
    setArchived(false)
    await user.click(screen.getByRole('button', retry))
    expect(tempUpload).toHaveBeenCalledTimes(2)
    expect(tempUpload.mock.calls[1]?.[0]).toBe(tempUpload.mock.calls[0]?.[0])
  })

  it('does not offer to stop another actor’s archived turn', () => {
    const snapshot = idleThreadWithSentMessage()
    snapshot.thread.status = 'RUNNING'
    snapshot.currentActorId = 'other'
    snapshot.activeControlId = 'running'
    queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), snapshot)
    renderThreadPane({ seedSnapshot: false }).setArchived(true)
    expect(screen.queryByRole('button', { name: '停止全部' })).toBeNull()
  })

  it('preserves an unknown submission without offering replay while archived', async () => {
    const pending = {
      threadId: THREAD, idempotencyKey: 'unknown-turn', unknownOutcome: true,
      turnRequest: { expectedHeadEntryId: MESSAGE_ENTRY, agentId: 'agent-assistant', contents: [{ type: 'TEXT' as const, text: 'draft' }] },
      localDraft: [createTextPart('draft')],
    }
    await saveBoundPendingMessage('u-test', THREAD, pending)
    try {
      const { setArchived, onUnsentChange } = renderThreadPane()
      setArchived(true)
      await waitFor(() => expect(onUnsentChange).toHaveBeenLastCalledWith(true))
      expect(screen.queryByRole('button', { name: '重试' })).toBeNull()
      expect((await loadBoundPendingMessage('u-test', THREAD)).pending).toEqual(pending)
      setArchived(false)
      expect(screen.getByRole('button', { name: '重试' })).toBeEnabled()
    } finally {
      await clearBoundPendingMessage('u-test', THREAD, pending.idempotencyKey)
    }
  })

  it('hides the fork action when the source session has no current placement', async () => {
    renderThreadPane()
    expect(screen.getByText('未选择环境', { exact: true })).toBeVisible()
    expect(screen.queryByRole('button', { name: '从此处分支' })).toBeNull()
    expect(screen.queryByRole('button', { name: '复制会话' })).toBeNull()
  })

  it('reports unavailable attachment uploads when the session has no placement', async () => {
    const user = userEvent.setup()
    const { container } = renderThreadPane()
    const input = container.querySelector<HTMLInputElement>('input[type="file"]')!
    await user.upload(input, new File(['original'], 'photo.png', { type: 'image/png' }))

    expect(await screen.findByText('photo.png 上传失败：会话的 Environment 暂不可上传附件')).toBeVisible()
    expect(screen.queryByRole('list', { name: '附件' })).toBeNull()
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).includes('/storage/uploads'))).toBe(false)
  })

  it('keeps the stored Thread draft when the user browses sent messages with ArrowUp', async () => {
    // 浏览历史只改变编辑区显示；刷新后应恢复的是用户自己写的草稿，而不是召回的旧消息。
    const draftParts = [createTextPart('my unsent draft')]
    await saveThreadDraftParts('u-test', THREAD, draftParts, [])
    renderThreadPane()
    const editor = screen.getByRole('textbox')
    await waitFor(() => expect(editor).toHaveTextContent('my unsent draft'))

    placeCaretAtStart(editor)
    fireEvent.keyDown(editor, { key: 'ArrowUp' })

    await waitFor(() => expect(editor).toHaveTextContent('sent earlier'))
    await waitFor(async () =>
      expect((await loadThreadDraft('u-test', THREAD))?.parts).toEqual(draftParts),
    )
  })

  it('leaves Debug on Escape and hands focus back to the composer with the draft and latest queue', async () => {
    // 没有选中事件时，Debug 里的 Esc 直接回到对话并可以立即继续输入；内层已处理的 Esc 不退出。
    const user = userEvent.setup()
    const snapshot = idleThreadWithSentMessage()
    const queued = (sequence: string, text: string): HarnessThreadSnapshotDTO['queuedCommands'][number] => ({
      threadId: THREAD, sequence, type: 'USER_MESSAGE', state: 'QUEUED', idempotencyKey: `input-${sequence}`,
      payload: { message: { role: 'USER', contents: [{ type: 'text', text }] } }, cancelledAt: null, createdAt: 1,
    })
    snapshot.queuedCommands = [queued('1', 'old input')]
    queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), snapshot)
    renderThreadPane({ seedSnapshot: false })
    expect(screen.getByText('old input')).toBeVisible()
    await user.type(screen.getByRole('textbox'), 'draft')
    await user.click(await screen.findByRole('button', { name: '打开命令表' }))
    await user.click(screen.getByRole('option', { name: /调试/ }))
    const close = await screen.findByRole('button', { name: '关闭 Debug' })
    expect(screen.queryByRole('list', { name: '等待处理的消息' })).toBeNull()
    act(() => queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), {
      ...snapshot, thread: { ...snapshot.thread, version: '2' }, queuedCommands: [queued('2', 'new input')],
    }))

    const consumed = new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true })
    consumed.preventDefault()
    close.dispatchEvent(consumed)
    expect(screen.getByRole('button', { name: '关闭 Debug' })).toBeInTheDocument()

    fireEvent.keyDown(close, { key: 'Escape' })
    await waitFor(() => expect(screen.queryByRole('button', { name: '关闭 Debug' })).toBeNull())
    await waitFor(() => expect(screen.getByRole('textbox')).toHaveFocus())
    expect(screen.getByRole('textbox')).toHaveTextContent('draft')
    await waitFor(() => expect(screen.getByRole('list', { name: '等待处理的消息' })).toHaveTextContent('new input'))
    expect(screen.queryByText('old input')).toBeNull()
  })

  it('confirms unsent input before forking from TURN_END, then toggles debug and inspects a child thread', async () => {
    const user = userEvent.setup()
    await saveThreadDraftParts('u-test', THREAD, [createTextPart('unsent draft')], [])
    queryClient.setQueryData(chatSpaceKeys.tree('space'), {
      groups: [], sessions: [{ workspaceMode: 'EXISTING', id: SESSION, position: 0, title: 'My Session', threads: [],
        environmentId: 'env-current', cwd: '/workspace', createdByUserId: 'u-test' }],
    } satisfies ChatSpaceTreeDTO)
    queryClient.setQueryData(queryKeys.threads.snapshot(CHILD_THREAD), {
      ...idleThreadWithSentMessage(),
      thread: {
        ...idleThreadWithSentMessage().thread,
        threadId: CHILD_THREAD,
        name: 'Child worker',
        parentThreadId: THREAD,
        rootThreadId: THREAD,
      },
    })
    const treeNodes = [
      {
        threadId: THREAD,
        kind: 'USER' as const,
        parentThreadId: null,
        name: 'Main',
        agentId: 'agent-assistant',
        agentName: 'agent',
        driver: 'builtin',
        execution: null,
        modelName: 'MiniMax',
        variant: 'default',
        status: 'RUNNING' as const,
        executionControl: 'RUNNABLE' as const,
        turnCount: 1,
        toolCallCount: 0,
        outcome: null,
        updatedAt: 0,
      },
      {
        threadId: CHILD_THREAD,
        kind: 'SUBAGENT' as const,
        parentThreadId: THREAD,
        name: 'Child worker',
        agentId: 'agent-assistant',
        agentName: 'agent',
        driver: 'builtin',
        execution: null,
        modelName: 'MiniMax',
        variant: 'default',
        status: 'RUNNING' as const,
        executionControl: 'RUNNABLE' as const,
        turnCount: 1,
        toolCallCount: 0,
        outcome: null,
        updatedAt: 0,
      },
    ]
    queryClient.setQueryData(queryKeys.threads.tree(THREAD), treeNodes)
    let forkCallCount = 0
    const reqSpy = vi.spyOn(apiClient, 'request').mockImplementation((async (endpoint: string) => {
      if (endpoint === 'GET /api/chat-spaces/{spaceId}/tree') return {
        groups: [],
        sessions: [{
      workspaceMode: 'EXISTING',
          id: SESSION, position: 0, title: 'My Session', threads: [],
          environmentId: 'env-current', cwd: '/workspace', createdByUserId: 'u-test',
        }],
      }
      if (endpoint === 'GET /api/chat-spaces/{spaceId}/environments/{environmentId}/workspace-capability') return { available: true }
      if (endpoint === 'GET /api/chat-spaces/{spaceId}/environments') return [
        testChatSpaceEnvironment({ id: 'env-current', name: 'Current environment', ownerId: 'u-test', sharedInSpace: true }),
      ]
      if (endpoint === 'GET /api/harness/builtin/threads/{threadId}/request-summary') return {
        messages: [{ role: 'USER', contentCount: 1 }],
      }
      if (endpoint === 'GET /api/chat-spaces/{spaceId}/agents') return []
      if (endpoint === 'POST /api/chat-spaces/{spaceId}/forks') {
        forkCallCount += 1
        if (forkCallCount === 1) throw new Error('fork outcome unknown')
        return { sessionId: 'fork-session', threadId: 'fork-thread' }
      }
      return {}
    }) as unknown as typeof apiClient.request)

    const replace = vi.fn()
    renderThreadPane({ replace })
    await waitFor(() => expect(screen.getByRole('textbox')).toHaveTextContent('unsent draft'))

    // Open fork dialog -> suggested title uses the current session title.
    await user.click(await screen.findByRole('button', { name: '复制会话' }))
    expect(screen.getByLabelText('会话名称')).toHaveValue('My Session · 副本')
    expect(screen.getByRole('button', { name: '创建' })).toBeDisabled()
    await user.click(screen.getByRole('checkbox', { name: /未发送/ }))
    await user.click(screen.getByRole('button', { name: '创建' }))
    await user.click(await screen.findByRole('button', { name: '重试创建' }))
    await waitFor(() => expect(replace).toHaveBeenCalledWith({ kind: 'thread', threadId: 'fork-thread' }))
    const forkCalls = reqSpy.mock.calls.filter(([endpoint]) => endpoint === 'POST /api/chat-spaces/{spaceId}/forks')
    expect(forkCalls).toHaveLength(2)
    expect(forkCalls[0]).toEqual(['POST /api/chat-spaces/{spaceId}/forks', {
      path: { spaceId: 'space' },
      body: {
        sourceSessionId: SESSION, sourceThreadId: THREAD, turnEndEntryId: TURN_END_ENTRY,
        title: 'My Session · 副本', environmentId: 'env-current', workspaceMode: 'MANAGED',
      },
    }, { idempotencyKey: expect.any(String) }])
    expect(forkCalls[1]).toEqual(forkCalls[0])
    expect(screen.queryByLabelText('会话名称')).toBeNull()

    // Switch to debug mode via command palette button and close debug mode
    await user.click(screen.getByRole('button', { name: '打开命令表' }))
    await user.click(screen.getByRole('option', { name: /调试/ }))
    const closeDebugBtn = await screen.findByRole('button', { name: '关闭 Debug' })
    expect(closeDebugBtn).toHaveClass('is-compact')
    const debugHeader = closeDebugBtn.closest('.chat-space-thread-debug-header')!
    expect(debugHeader).not.toBeNull()
    expect(debugHeader.querySelector('.chat-space-thread-debug-title')).toHaveTextContent('Debug')
    await user.click(closeDebugBtn)
    await waitFor(() => expect(screen.getByRole('textbox')).toBeVisible())

    // Inspect child thread and navigate back
    const childAction = screen.getByRole('button', { name: /Child worker/ })
    expect(childAction).toHaveAttribute('type', 'button')
    expect(childAction).not.toHaveAttribute('href')
    await user.click(childAction)
    const backBtn = await screen.findByRole('button', { name: '回到父 Agent' })
    // Inspecting a descendant uses the same placement for both its read-only heading and its footer.
    expect(screen.getByText('环境：Current environment · 跟随主对话')).toBeVisible()
    expect(within(screen.getByRole('contentinfo', { name: 'Thread 状态' })).getByText('Current environment', { exact: true })).toBeVisible()
    await user.click(backBtn)
    expect(screen.queryByRole('button', { name: '回到父 Agent' })).toBeNull()
    reqSpy.mockRestore()
  })

  it('renders ReadOnlyPane and clears unsent state for non-root or missing threads', async () => {
    const onUnsentChange = vi.fn<(unsent: boolean) => void>()
    vi.spyOn(harnessService, 'getThreadSnapshot').mockRejectedValue(new ApiError('missing', 404, 'NOT_FOUND', undefined, 'NOT_FOUND'))
    vi.spyOn(apiClient, 'request').mockResolvedValue([])

    renderThreadPane({ threadId: 'missing-thread', onUnsentChange, seedSnapshot: false })
    await waitFor(() => expect(onUnsentChange).toHaveBeenCalledWith(false))
    expect(screen.queryByRole('textbox')).toBeNull()
  })

  it('focuses composer on open focusIntent once editable and stays unfocused on plain mount', async () => {
    const onConsume = vi.fn()
    const first = renderThreadPane()
    const editorWithoutIntent = await screen.findByRole('textbox')
    expect(editorWithoutIntent).not.toHaveFocus()
    first.unmount()

    renderThreadPane({ focusIntent: { token: 1 }, onConsumeFocusIntent: onConsume })
    await waitFor(() => expect(screen.getByRole('textbox')).toHaveFocus())
    expect(onConsume).toHaveBeenCalledExactlyOnceWith(1)
  })

  it('consumes focusIntent without stealing modal focus when the thread becomes editable', async () => {
    let release!: (snapshot: HarnessThreadSnapshotDTO) => void
    const pending = new Promise<HarnessThreadSnapshotDTO>((resolve) => { release = resolve })
    vi.mocked(harnessService.getThreadSnapshot).mockReturnValue(pending)
    const onConsume = vi.fn()
    const modal = render(<div role="dialog"><button>Close</button></div>)
    const close = screen.getByRole('button', { name: 'Close' })
    close.focus()
    try {
      renderThreadPane({ seedSnapshot: false, focusIntent: { token: 2 }, onConsumeFocusIntent: onConsume })
      await waitFor(() => expect(harnessService.getThreadSnapshot).toHaveBeenCalled())
      expect(onConsume).not.toHaveBeenCalled()
      modal.rerender(<div role="dialog" aria-modal="true"><button>Close</button></div>)
      expect(close).toHaveFocus()
    } finally {
      release(idleThreadWithSentMessage())
    }
    await waitFor(() => expect(screen.getByRole('textbox')).toHaveAttribute('contenteditable', 'true'))
    expect(onConsume).toHaveBeenCalledExactlyOnceWith(2)
    expect(close).toHaveFocus()
  })

  it('invokes /compact with authoritative expectedHeadEntryId and renders ConflictPresenter on 409', async () => {
    const user = userEvent.setup()
    vi.spyOn(harnessService, 'getCompactionAvailability').mockResolvedValue({
      available: true,
      disabledReason: null,
    })
    const compactSpy = vi.spyOn(harnessService, 'compactThread')
      .mockRejectedValueOnce(new ApiError('stale', 409, 'conflict', undefined, 'TURN_HEAD_CHANGED'))
    const sendSpy = vi.spyOn(harnessService, 'sendThreadTurn')

    renderThreadPane()
    const editor = await screen.findByRole('textbox')
    await user.type(editor, '/compact')

    const option = await screen.findByRole('option', { name: /compact/i })
    expect(option).toBeEnabled()
    await user.click(option)

    await waitFor(() => expect(compactSpy).toHaveBeenCalledWith(THREAD, { expectedHeadEntryId: MESSAGE_ENTRY }))
    expect(sendSpy).not.toHaveBeenCalled()
    // 409 冲突不得静默丢失，必须打开 ConflictPresenter alertdialog。
    const dialog = await screen.findByRole('alertdialog')
    expect(dialog).toHaveTextContent('TURN_HEAD_CHANGED')
  })

  it('disables Builtin compact during a turn and waits for availability for the new idle head', async () => {
    const user = userEvent.setup()
    // Keep the new check pending so the old positive response cannot authorize the new head.
    const availability = vi.spyOn(harnessService, 'getCompactionAvailability')
      .mockResolvedValueOnce({ available: true, disabledReason: null })
      .mockImplementation(() => new Promise(() => {}))
    const compactSpy = vi.spyOn(harnessService, 'compactThread')
    const base = idleThreadWithSentMessage()
    renderThreadPane()
    const editor = await screen.findByRole('textbox')
    await user.type(editor, '/compact')
    const option = screen.getByRole('option', { name: /^compact\b/i })
    await waitFor(() => expect(option).toBeEnabled())

    act(() => queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), {
      ...base, activeControlId: 'turn-running',
      thread: { ...base.thread, version: '2', status: 'RUNNING' },
    } satisfies HarnessThreadSnapshotDTO))
    await waitFor(() => expect(screen.getByRole('option', { name: /^compact\b/i }))
      .toHaveTextContent('请等待当前回合结束'))
    expect(availability).toHaveBeenCalledTimes(1)

    act(() => queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), {
      ...base,
      thread: { ...base.thread, version: '3', headEntryId: TURN_END_ENTRY },
    } satisfies HarnessThreadSnapshotDTO))
    await waitFor(() => expect(availability).toHaveBeenCalledTimes(2))
    const checking = screen.getByRole('option', { name: /^compact\b/i })
    expect(checking).toHaveTextContent('正在检查压缩可用性')
    expect(checking).toBeDisabled()
    await user.keyboard('{Enter}')
    expect(compactSpy).not.toHaveBeenCalled()
  })

  it('/agent selects a shared Local runtime without side effects and sends with its id, restoring text on 409', async () => {
    const user = userEvent.setup()
    vi.mocked(agentService.listAgents).mockResolvedValue([{
      id: 'personal-builtin', name: 'Personal', driver: 'builtin', tools: [], skillIds: [], useProjectSkills: false, allowDelegation: false, subagentIds: [],
      launchArgs: [], sharedSpaceCount: 0, version: '1', createdAt: 0, updatedAt: 0,
    }])
    const reqSpy = vi.spyOn(apiClient, 'request').mockImplementation((async (endpoint: string) => {
      if (endpoint === 'GET /api/chat-spaces/{spaceId}/agents') return [
        { id: 'shared-local', name: 'Local worker', driver: 'local', runtime: 'shell', ownerId: 'other', sharedInSpace: true },
      ]
      return []
    }) as unknown as typeof apiClient.request)
    const treeNodes = [{
      threadId: THREAD, kind: 'USER' as const, parentThreadId: null, name: 'Main',
      agentId: 'agent-assistant', agentName: 'agent', driver: 'builtin', execution: null,
      modelName: 'MiniMax', variant: 'default', status: 'IDLE' as const,
      executionControl: 'RUNNABLE' as const, turnCount: 0, toolCallCount: 0, outcome: null, updatedAt: 0,
    }]
    queryClient.setQueryData(queryKeys.threads.tree(THREAD), treeNodes)
    const sendSpy = vi.spyOn(harnessService, 'sendThreadTurn')
      .mockRejectedValue(new ApiError('agent unavailable', 409, 'conflict', undefined, 'AGENT_UNAVAILABLE'))

    renderThreadPane()
    await waitFor(() => expect(queryClient.isFetching()).toBe(0))
    const requestCount = reqSpy.mock.calls.length
    expect(requestCount).toBeGreaterThan(0)
    expect(reqSpy).toHaveBeenCalledWith('GET /api/chat-spaces/{spaceId}/agents',
      { path: { spaceId: 'space' } }, expect.anything())

    await user.click(await screen.findByRole('button', { name: '打开命令表' }))
    const agentCommand = await screen.findByRole('option', { name: /^agent/i })
    expect(agentCommand).toBeEnabled()
    await user.click(agentCommand)
    expect(await screen.findByRole('option', { name: 'Personal' })).toBeInTheDocument()
    const localOption = await screen.findByRole('option', { name: 'Local worker' })
    await user.click(localOption)

    expect(reqSpy).toHaveBeenCalledTimes(requestCount)
    expect(sendSpy).not.toHaveBeenCalled()
    expect(screen.getByRole('button', { name: 'Local worker' })).toBeInTheDocument()

    const editor = screen.getByRole('textbox')
    await user.type(editor, 'keep after conflict')
    await user.click(screen.getByRole('button', { name: '发送消息' }))
    await waitFor(() => expect(sendSpy).toHaveBeenCalledTimes(1))
    expect(sendSpy.mock.calls[0]?.[0]).toBe(THREAD)
    expect(sendSpy.mock.calls[0]?.[1]).toEqual({
      expectedHeadEntryId: MESSAGE_ENTRY,
      agentId: 'shared-local',
      contents: [{ type: 'TEXT', text: 'keep after conflict' }],
    })
    expect(await screen.findByRole('alertdialog')).toHaveTextContent('原因：AGENT_UNAVAILABLE')
    await waitFor(() => expect(screen.getByRole('textbox')).toHaveTextContent('keep after conflict'))
  })

  it.each([
    { ownerId: 'u-test', sharedInSpace: false, label: 'owner', message: '此环境需要升级 Daemon 才能使用本地 Agent。', uploadMessage: '此环境需要升级 Daemon 才能上传附件' },
    { ownerId: 'other-user', sharedInSpace: true, label: 'shared user', message: '请联系 Environment 所有者升级 Daemon 以使用本地 Agent。', uploadMessage: '请联系 Environment 所有者升级 Daemon 以上传附件' },
  ])('gates attachments and Local Agent sends for $label on explicit capability absence', async ({ ownerId, sharedInSpace, message, uploadMessage }) => {
    const user = userEvent.setup()
    const localAgent = {
      id: 'personal-local', name: 'Personal Local', driver: 'local', runtime: 'shell', tools: [], skillIds: [], useProjectSkills: false, allowDelegation: false, subagentIds: [],
      launchArgs: [], sharedSpaceCount: 0, version: '1', createdAt: 0, updatedAt: 0,
    }
    vi.mocked(agentService.listAgents).mockResolvedValue([localAgent])
    const ownerEnvironment: ChatSpaceEnvironmentDTO = {
      id: 'owner-env', name: 'Owner environment', ownerId, sharedInSpace,
      status: 'READY', statusExpiresAt: null,
      capabilities: [{ name: 'file', enabled: false }, { name: 'local-agent', enabled: false }],
    }
    queryClient.setQueryData(chatSpaceKeys.tree('space'), {
      groups: [], sessions: [{ workspaceMode: 'EXISTING', id: SESSION, position: 0, title: 'My Session',
        threads: [], environmentId: ownerEnvironment.id, cwd: '/workspace', createdByUserId: 'u-test' }],
    } satisfies ChatSpaceTreeDTO)
    vi.spyOn(apiClient, 'request').mockImplementation((async (endpoint: string) => {
      if (endpoint === 'GET /api/chat-spaces/{spaceId}/environments/{environmentId}/workspace-capability') return { available: true }
      if (endpoint === 'GET /api/chat-spaces/{spaceId}/environments') return [ownerEnvironment]
      if (endpoint === 'GET /api/chat-spaces/{spaceId}/agents') return []
      return []
    }) as unknown as typeof apiClient.request)

    renderThreadPane()
    const editor = await screen.findByRole('textbox')
    await user.click(await screen.findByRole('button', { name: '打开命令表' }))
    const uploadCommand = await screen.findByRole('option', { name: /^upload\b/i })
    expect(uploadCommand).toBeDisabled()
    expect(uploadCommand).toHaveTextContent(uploadMessage)
    const input = document.querySelector<HTMLInputElement>('input[type="file"]')!
    await user.upload(input, new File(['blocked'], 'blocked.txt', { type: 'text/plain' }))
    expect(document.querySelector('[data-filename="blocked.txt"]')).toBeNull()
    await user.keyboard('{Escape}')

    await user.click(screen.getByRole('button', { name: '打开命令表' }))
    await user.click(await screen.findByRole('option', { name: /^agent\b/i }))
    await user.click(await screen.findByRole('option', { name: 'Personal Local' }))
    await user.type(editor, 'blocked local turn')
    expect(screen.getByRole('button', { name: '发送消息' })).toBeDisabled()
    expect(screen.getByRole('status')).toHaveTextContent(message)
  })

  it('leaves shared Environment composer capabilities unknown when the capability list is empty', async () => {
    const user = userEvent.setup()
    vi.mocked(agentService.listAgents).mockResolvedValue([{
      id: 'personal-local', name: 'Personal Local', driver: 'local', runtime: 'shell', tools: [], skillIds: [], useProjectSkills: false, allowDelegation: false, subagentIds: [],
      launchArgs: [], sharedSpaceCount: 0, version: '1', createdAt: 0, updatedAt: 0,
    }])
    const sharedEnvironment: ChatSpaceEnvironmentDTO = {
      id: 'shared-env', name: 'Shared environment', ownerId: 'other-user', sharedInSpace: true,
      status: 'READY', statusExpiresAt: null, capabilities: [],
    }
    queryClient.setQueryData(chatSpaceKeys.tree('space'), {
      groups: [], sessions: [{ workspaceMode: 'EXISTING', id: SESSION, position: 0, title: 'My Session',
        threads: [], environmentId: sharedEnvironment.id, cwd: '/workspace', createdByUserId: 'u-test' }],
    } satisfies ChatSpaceTreeDTO)
    vi.spyOn(apiClient, 'request').mockImplementation((async (endpoint: string) => {
      if (endpoint === 'GET /api/chat-spaces/{spaceId}/environments/{environmentId}/workspace-capability') return { available: true }
      if (endpoint === 'GET /api/chat-spaces/{spaceId}/environments') return [sharedEnvironment]
      if (endpoint === 'GET /api/chat-spaces/{spaceId}/agents') return []
      return []
    }) as unknown as typeof apiClient.request)

    renderThreadPane()
    const editor = await screen.findByRole('textbox')
    await user.click(await screen.findByRole('button', { name: '打开命令表' }))
    expect(await screen.findByRole('option', { name: /^upload\b/i })).toBeEnabled()
    await user.keyboard('{Escape}')
    await user.click(await screen.findByRole('button', { name: '打开命令表' }))
    await user.click(await screen.findByRole('option', { name: /^agent\b/i }))
    await user.click(await screen.findByRole('option', { name: 'Personal Local' }))
    await user.type(editor, 'send without a capability report')
    expect(screen.getByRole('button', { name: '发送消息' })).toBeEnabled()
    expect(screen.queryByText(/Environment 所有者升级/)).toBeNull()
  })

  it('enables Builtin controls and the image count warning when switching from Local', async () => {
    const user = userEvent.setup()
    const base = idleThreadWithSentMessage()
    const idleLocal: HarnessThreadSnapshotDTO = {
      ...base,
      localRuntimeCapabilities: { runtime: 'claude', steer: true, answer: true, approvals: false, compact: true, nativeAgent: false },
      thread: {
        ...base.thread,
        branchSettings: {
          agentId: 'personal-local', agentName: 'Personal Local', driver: 'local', execution: null,
          modelName: 'sonnet', variant: 'high',
        },
      },
    }
    queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), idleLocal)
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(idleLocal)
    const common = { tools: [], skillIds: [], useProjectSkills: false, allowDelegation: false, subagentIds: [], launchArgs: [], sharedSpaceCount: 0, version: '1', createdAt: 0, updatedAt: 0 }
    vi.mocked(agentService.listAgents).mockResolvedValue([
      { ...common, id: 'personal-local', name: 'Personal Local', driver: 'local', runtime: 'claude' },
      { ...common, id: 'personal-builtin', name: 'Personal', driver: 'builtin' },
    ])
    await saveThreadDraftParts('u-test', THREAD, [
      createResourcePart('00000000-0000-0000-0000-000000000001', 'first.png', undefined, 'ORIGINAL'),
      createResourcePart('00000000-0000-0000-0000-000000000002', 'second.png', undefined, '720P'),
    ], [])
    const imageSettings = 'GET /api/platform/settings/image-input'
    const request = vi.spyOn(apiClient, 'request').mockImplementation(async endpoint =>
      endpoint === imageSettings ? { maxImagesPerRequest: 1 } : [],
    )
    const compactAvailability = vi.spyOn(harnessService, 'getCompactionAvailability')
      .mockResolvedValue({ available: true, disabledReason: null })

    renderThreadPane({ seedSnapshot: false })
    await waitFor(() => expect(compactAvailability).toHaveBeenCalledWith(THREAD, expect.anything()))
    expect(screen.queryByRole('button', { name: '权限模式' })).toBeNull()

    await waitFor(() => expect(screen.getByRole('button', { name: 'Personal Local' })).toBeEnabled())
    await waitFor(() => expect(screen.getByRole('textbox')).toHaveTextContent('second.png'))
    expect(request).not.toHaveBeenCalledWith(imageSettings, {})
    await user.click(screen.getByRole('button', { name: 'Personal Local' }))
    await user.click(await screen.findByRole('option', { name: 'Personal' }))
    expect(await screen.findByText('这条消息最多可包含 1 张图片。发送时将省略超出的图片。')).toHaveAttribute('role', 'status')
    expect(await screen.findByRole('button', { name: '权限模式' })).toBeEnabled()
    // Compaction still targets the thread's Local session, not the unsent Agent choice.
    await user.click(screen.getByRole('button', { name: '打开命令表' }))
    expect(await screen.findByRole('option', { name: /^compact\b/iu })).toBeEnabled()
  })

  it('disables /agent and an open picker when a turn starts, showing the running Agent instead of the draft', async () => {
    const user = userEvent.setup()
    vi.mocked(agentService.listAgents).mockResolvedValue([{
      id: 'agent-assistant', name: 'agent', driver: 'builtin', tools: [], skillIds: [], useProjectSkills: false, allowDelegation: false, subagentIds: [],
      launchArgs: [], sharedSpaceCount: 0, version: '1', createdAt: 0, updatedAt: 0,
    }])
    vi.spyOn(apiClient, 'request').mockResolvedValue([])
    renderThreadPane()
    const footer = screen.getByRole('contentinfo')
    const permission = within(footer).getByRole('button', { name: '权限模式' })
    expect(permission).toBeEnabled()
    const agent = await screen.findByRole('button', { name: /^agent$/ })
    await waitFor(() => expect(agent).toBeEnabled())
    await user.click(agent)
    expect(screen.getByRole('option', { name: 'agent' })).toBeVisible()

    // Another pane starts a turn with a different Agent while this picker is open.
    const base = idleThreadWithSentMessage()
    const running: HarnessThreadSnapshotDTO = {
      ...base, activeControlId: 'turn-running',
      thread: { ...base.thread, version: '2', status: 'RUNNING',
        branchSettings: { ...base.thread.branchSettings, agentName: 'Running Agent' } },
    }
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(running)
    act(() => queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), running))

    expect(await screen.findByRole('button', { name: 'Running Agent' })).toBeDisabled()
    expect(permission).toBeEnabled()
    await user.click(permission)
    expect(within(footer).getByRole('option', { name: 'YOLO' })).toBeVisible()
    await user.keyboard('{Escape}')
    expect(screen.queryByRole('option', { name: 'agent' })).not.toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: '打开命令表' }))
    const command = screen.getByRole('option', { name: /^agent/i })
    expect(command).toHaveAttribute('aria-disabled', 'true')
    expect(command).toHaveTextContent('Thread 空闲时可切换 Agent。')
  })

  it('offers personal Agent settings when both Agent catalogs are empty', async () => {
    vi.spyOn(apiClient, 'request').mockResolvedValue([])
    renderThreadPane()

    // A resolved empty catalog disables sending but offers a way to set up an Agent.
    expect(await screen.findByRole('link', { name: '打开 Agent 设置' })).toHaveAttribute('href', '/settings/agents')
    expect(screen.getByText('没有可用的 Agent。')).toBeVisible()
    expect(screen.getByRole('button', { name: '发送消息' })).toBeDisabled()
  })

  it.each([undefined, false, true])('shows Local append and native question controls based on capability evidence (%s)', async (supported) => {
    const user = userEvent.setup()
    const base = idleThreadWithSentMessage()
    const running: HarnessThreadSnapshotDTO = {
      ...base,
      activeControlId: 'turn-running',
      localRuntimeCapabilities: supported === undefined ? undefined
        : { runtime: 'claude', steer: supported, answer: supported, approvals: supported, compact: true, nativeAgent: false },
      thread: {
        ...base.thread,
        status: 'RUNNING',
        branchSettings: {
          agentId: 'shared-local',
          agentName: 'Local worker',
          driver: 'local',
          execution: { driver: 'local', settings: { model: 'shell' }, modelName: 'shell' },
          modelName: 'shell',
          variant: null,
        },
      },
    }
    queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), running)
    vi.spyOn(harnessService, 'getThreadSnapshot').mockResolvedValue(running)
    vi.mocked(agentService.listAgents).mockResolvedValue([{
      id: 'personal-builtin', name: 'Personal', driver: 'builtin', tools: [], skillIds: [], useProjectSkills: false, allowDelegation: false, subagentIds: [],
      launchArgs: [], sharedSpaceCount: 0, version: '1', createdAt: 0, updatedAt: 0,
    }])
    const reqSpy = vi.spyOn(apiClient, 'request').mockImplementation((async (endpoint: string) => {
      if (endpoint === 'GET /api/chat-spaces/{spaceId}/agents') return [
        { id: 'shared-local', name: 'Local worker', driver: 'local', runtime: 'shell', ownerId: 'other', sharedInSpace: true },
      ]
      return []
    }) as unknown as typeof apiClient.request)
    const treeNodes = [{
      threadId: THREAD, kind: 'USER' as const, parentThreadId: null, name: 'Main',
      agentId: 'shared-local', agentName: 'Local worker', driver: 'local', execution: null,
      modelName: 'shell', variant: null, status: 'RUNNING' as const,
      executionControl: 'RUNNABLE' as const, turnCount: 1, toolCallCount: 0, outcome: null, updatedAt: 0,
    }]
    queryClient.setQueryData(queryKeys.threads.tree(THREAD), treeNodes)
    const compactAvailability = vi.spyOn(harnessService, 'getCompactionAvailability')
    const question = {
      type: 'LOCAL_QUESTION' as const, threadId: THREAD, rootThreadId: THREAD, sessionId: SESSION,
      interactionId: 'native-interaction', controlId: 'turn-running', runId: 'native-run', questionId: 'native-question',
      answerStatus: 'UNANSWERED' as const, answerRequestId: null, createdAt: 1,
      spaceId: SESSION,
      argumentsJson: JSON.stringify({ questions: [{ id: 'choice', question: 'Pick one', options: [{ label: 'Yes' }] }] }),
    }
    vi.spyOn(interactionService, 'listInteractions').mockResolvedValue({
      items: [question, { ...question, interactionId: 'stale-interaction', controlId: 'earlier-turn',
        argumentsJson: JSON.stringify({ questions: [{ id: 'old-choice', question: 'Earlier question', options: [{ label: 'No' }] }] }) }],
      nextCursor: null, freshnessAt: null,
    })
    const sendSpy = vi.spyOn(harnessService, 'sendThreadTurn').mockResolvedValue({} as never)

    const { setArchived } = renderThreadPane({ seedSnapshot: false })
    await waitFor(() => expect(queryClient.isFetching()).toBe(0))
    expect(screen.queryAllByRole('button', { name: '权限模式' })).toHaveLength(supported === false ? 0 : 1)
    expect(screen.getByRole('button', { name: /模型与推理强度/ })).toBeDisabled()
    if (supported) {
      expect(await screen.findByRole('button', { name: '提交回答' })).toBeVisible()
      expect(screen.getByRole('button', { name: '拒绝回答' })).toBeVisible()
      setArchived(true)
      expect(screen.queryByRole('button', { name: '提交回答' })).toBeNull()
      expect(screen.queryByRole('button', { name: '拒绝回答' })).toBeNull()
      setArchived(false)
    } else {
      expect(screen.queryByRole('button', { name: '拒绝回答' })).toBeNull()
    }
    expect(screen.queryByText('Earlier question')).toBeNull()
    const editor = screen.getByRole('textbox', { name: '给 AI 发送消息' })
    await user.type(editor, '/compact')
    expect(screen.queryByRole('option', { name: /^compact\b/iu })).toBeNull()
    expect(compactAvailability).not.toHaveBeenCalled()
    expect(reqSpy).toHaveBeenCalledWith('GET /api/chat-spaces/{spaceId}/agents',
      { path: { spaceId: 'space' } }, expect.anything())
    await user.clear(editor)
    await user.type(editor, 'queue this next turn')
    await user.click(screen.getByRole('button', { name: '发送消息' }))
    await waitFor(() => expect(sendSpy).toHaveBeenCalledTimes(1))
    expect(sendSpy.mock.calls[0]?.[1]).toEqual({
      controlId: 'turn-running',
      contents: [{ type: 'TEXT', text: 'queue this next turn' }],
    })
  })

  it.each([
    {
      action: 'current-head command',
      expectedCut: { expectedHeadEntryId: HEAD_TURN_END_ENTRY },
    },
    {
      action: 'historical turn footer',
      expectedCut: { turnEndEntryId: TURN_END_ENTRY },
    },
  ])('wires the $action into branch creation', async ({ action, expectedCut }) => {
    const user = userEvent.setup()
    const base = idleThreadWithSentMessage()
    const snapshot: HarnessThreadSnapshotDTO = {
      ...base,
      thread: {
        ...base.thread,
        headEntryId: HEAD_TURN_END_ENTRY,
        branchSettings: { ...base.thread.branchSettings, agentId: BRANCH_AGENT_ID },
      },
      entries: [
        ...base.entries,
        {
          ...base.entries[1]!,
          entryId: HEAD_MESSAGE_ENTRY,
          parentEntryId: TURN_END_ENTRY,
          payload: { message: { role: 'USER', contents: [{ type: 'text', text: 'latest message' }] } },
        },
        {
          ...base.entries[2]!,
          entryId: HEAD_TURN_END_ENTRY,
          parentEntryId: HEAD_MESSAGE_ENTRY,
        },
      ],
    }
    queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), snapshot)
    vi.spyOn(harnessService, 'getThreadSnapshot').mockResolvedValue(snapshot)
    vi.mocked(agentService.listAgents).mockResolvedValue([{
      id: BRANCH_AGENT_ID, name: 'agent', driver: 'builtin', tools: [], skillIds: [], useProjectSkills: false, allowDelegation: false, subagentIds: [],
      launchArgs: [], sharedSpaceCount: 0, version: '1', createdAt: 0, updatedAt: 0,
    }])
    queryClient.setQueryData(chatSpaceKeys.tree('space'), {
      groups: [], sessions: [{ workspaceMode: 'EXISTING', id: SESSION, position: 0, title: 'My Session', threads: [],
        environmentId: 'env-current', cwd: '/workspace', createdByUserId: 'u-test' }],
    } satisfies ChatSpaceTreeDTO)
    const requestSpy = vi.spyOn(apiClient, 'request').mockImplementation((async (endpoint: string) => {
      if (endpoint === 'POST /api/chat-spaces/{spaceId}/threads/{sourceId}/branches') {
        return { threadId: BRANCHED_THREAD_ID }
      }
      return []
    }) as unknown as typeof apiClient.request)
    const openBeside = vi.fn()

    renderThreadPane({ seedSnapshot: false, openBeside })
    await waitFor(() => expect(queryClient.isFetching()).toBe(0))

    if (action === 'current-head command') {
      await user.click(screen.getByRole('button', { name: '打开命令表' }))
      await user.click(await screen.findByRole('option', { name: /从当前位置分支/ }))
    } else {
      const historicalFooter = document.querySelector(`[data-turn-end="${TURN_END_ENTRY}"]`)
      expect(historicalFooter).not.toBeNull()
      await user.click(within(historicalFooter as HTMLElement).getByRole('button', { name: '从此处分支' }))
    }

    const branchDialog = await screen.findByRole('dialog')
    await user.type(within(branchDialog).getByRole('textbox', { name: '首条消息' }), 'start from cut')
    await user.click(within(branchDialog).getByRole('button', { name: '创建' }))

    await waitFor(() => expect(requestSpy).toHaveBeenCalledWith(
      'POST /api/chat-spaces/{spaceId}/threads/{sourceId}/branches',
      {
        path: { spaceId: 'space', sourceId: THREAD },
        body: {
          title: 'Thread · 分支',
          ...expectedCut,
          agentId: BRANCH_AGENT_ID,
          contents: [{ type: 'TEXT', text: 'start from cut' }],
          useCurrentFiles: false,
        },
      },
      { idempotencyKey: expect.any(String) },
    ))
    await waitFor(() => expect(openBeside).toHaveBeenCalledWith({ kind: 'thread', threadId: BRANCHED_THREAD_ID }))
  })

  it('runs /tree to focus directory without sending a message or clearing existing drafts', async () => {
    const user = userEvent.setup()
    const focusTree = vi.fn()
    const treeTarget = document.createElement('button')
    treeTarget.textContent = 'Tree row'
    document.body.appendChild(treeTarget)
    focusTree.mockImplementation(() => treeTarget.focus())
    const sendSpy = vi.spyOn(harnessService, 'sendThreadTurn')

    try {
      await saveThreadDraftParts('u-test', THREAD, [createTextPart('keep this draft')], [])
      renderThreadPane({ focusTree })
      const editor = await screen.findByRole('textbox')
      await waitFor(() => expect(editor).toHaveTextContent('keep this draft'))

      await user.click(screen.getByRole('button', { name: '打开命令表' }))
      await user.click(await screen.findByRole('option', { name: /tree/i }))

      expect(focusTree).toHaveBeenCalledTimes(1)
      expect(sendSpy).not.toHaveBeenCalled()
      expect(editor).toHaveTextContent('keep this draft')
      await waitFor(() => expect(treeTarget).toHaveFocus())
    } finally {
      treeTarget.remove()
    }
  })

  it('keeps Stop non-flashable while waiting for snapshot and allows retrying persisted unknown Stop', async () => {
    const user = userEvent.setup()
    const baseSnapshot = idleThreadWithSentMessage()
    const runningSnapshot: HarnessThreadSnapshotDTO = {
      ...baseSnapshot,
      activeControlId: 'turn-running',
      thread: {
        ...baseSnapshot.thread,
        headEntryId: TURN_END_ENTRY,
        version: '4',
        status: 'EXIT_PENDING',
        executionControl: 'RUNNABLE',
      },
      unconfirmedExecutions: [
        { executionId: 'exec-1', controlId: 'turn-running', actorId: 'u-test', expectedVersion: '4', kind: 'LOCAL_EXECUTION', registeredAt: 0 },
      ],
    }
    const stoppedExitSnapshot: HarnessThreadSnapshotDTO = {
      ...runningSnapshot,
      unconfirmedExecutions: runningSnapshot.unconfirmedExecutions.map(exit => ({ ...exit, expectedVersion: '5' })),
      thread: {
        ...runningSnapshot.thread,
        headEntryId: TURN_END_ENTRY,
        version: '5',
        status: 'EXIT_PENDING',
        executionControl: 'STOPPED',
      },
    }
    queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), runningSnapshot)
    const getSnapshotSpy = vi.spyOn(harnessService, 'getThreadSnapshot').mockResolvedValue(runningSnapshot)
    const stopSpy = vi.spyOn(harnessService, 'stopThread')
      .mockRejectedValueOnce(new Error('network drop'))
      .mockResolvedValueOnce({
        status: 'STOPPED',
        thread: stoppedExitSnapshot.thread,
        stoppedThreads: [],
      })

    renderThreadPane({ seedSnapshot: false })
    const stopAndHandle = await screen.findByRole('button', { name: '停止并处理' })
    expect(stopAndHandle).toBeEnabled()

    // 第一次 Stop 结果未知：持久保留原 stopRequestId，且按钮仍可按原键重试。
    await user.click(stopAndHandle)
    await waitFor(() => expect(stopSpy).toHaveBeenCalledTimes(1))
    const firstBody = stopSpy.mock.calls[0]?.[1]
    expect(await screen.findByText('network drop')).toBeVisible()
    expect(stopAndHandle).toBeEnabled()

    // 第二次重试使用完全相同的原键与版本，受理 v5 后在快照尚未更新前保持禁用且展示等待快照文案。
    await user.click(stopAndHandle)
    await waitFor(() => expect(stopSpy).toHaveBeenCalledTimes(2))
    expect(stopSpy.mock.calls[1]?.[1]).toEqual(firstBody)
    expect(stopAndHandle).toBeDisabled()
    expect(screen.getByText('已受理停止，等待权威快照…')).toBeVisible()

    // 权威快照 v5 到达后收束为“已停止执行，仍有进程退出待确认”并可逐项放弃等待。
    getSnapshotSpy.mockResolvedValue(stoppedExitSnapshot)
    act(() => {
      queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), stoppedExitSnapshot)
    })
    await waitFor(() => expect(screen.getByText('已停止执行，仍有进程退出待确认')).toBeVisible())
    const abandonButton = screen.getByRole('button', { name: /放弃等待/ })
    expect(abandonButton).toBeEnabled()
    const abandonSpy = vi.spyOn(harnessService, 'abandonExecution').mockResolvedValue(stoppedExitSnapshot)
    await user.click(abandonButton)
    const abandonDialog = await screen.findByRole('alertdialog')
    await user.click(within(abandonDialog).getByRole('button', { name: '放弃等待' }))
    await waitFor(() => expect(abandonSpy).toHaveBeenCalledWith(THREAD, 'exec-1', { expectedVersion: '5' }))

    // A freshly mounted pane needs only the authoritative snapshot, not a local Stop receipt.
    cleanup()
    queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), stoppedExitSnapshot)
    vi.spyOn(harnessService, 'getThreadSnapshot').mockResolvedValue(stoppedExitSnapshot)
    renderThreadPane({ seedSnapshot: false })
    expect(await screen.findByText('已停止执行，仍有进程退出待确认')).toBeVisible()
    expect(screen.getByRole('button', { name: /放弃等待/ })).toBeEnabled()
  })

  it('keeps the footer visible alongside Stop and errors while exit-pending interactions stay hidden', async () => {
    const user = userEvent.setup()
    const baseSnapshot = idleThreadWithSentMessage()
    const runningSnapshot: HarnessThreadSnapshotDTO = {
      ...baseSnapshot,
      activeControlId: 'turn-running',
      thread: {
        ...baseSnapshot.thread,
        headEntryId: TURN_END_ENTRY,
        version: '4',
        status: 'EXIT_PENDING',
        executionControl: 'RUNNABLE',
      },
      unconfirmedExecutions: [
        { executionId: 'exec-1', controlId: 'turn-running', actorId: 'user-1', expectedVersion: '4', kind: 'TOOL', registeredAt: 0 },
      ],
    }
    queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), runningSnapshot)
    vi.spyOn(harnessService, 'getThreadSnapshot').mockResolvedValue(runningSnapshot)
    vi.spyOn(harnessService, 'stopThread').mockRejectedValueOnce(new Error('stop error visible'))

    renderThreadPane({ seedSnapshot: false })
    const stopAndHandle = await screen.findByRole('button', { name: '停止并处理' })
    await user.click(stopAndHandle)
    expect(await screen.findByText('stop error visible')).toBeVisible()

    expect(screen.getByLabelText('Thread 状态').querySelector('.thread-status-line')).toBeVisible()
    expect(stopAndHandle).toBeVisible()
    expect(screen.getByText('stop error visible')).toBeVisible()
    expect(screen.queryByRole('region', { name: '待处理事项' })).toBeNull()
  })
  it('asks for another Agent after deletion and sends once one is chosen', async () => {
    const user = userEvent.setup()
    const base = idleThreadWithSentMessage()
    const deleted: HarnessThreadSnapshotDTO = {
      ...base,
      thread: {
        ...base.thread,
        branchSettings: {
          agentId: 'deleted-agent',
          agentName: null,
          driver: null,
          execution: null,
          modelName: null,
          variant: null,
        },
      },
    }
    queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), deleted)
    vi.spyOn(harnessService, 'getThreadSnapshot').mockResolvedValue(deleted)
    vi.mocked(agentService.listAgents).mockResolvedValue([{
      id: 'other-agent', name: 'Other', driver: 'builtin', tools: [], skillIds: [], useProjectSkills: false, allowDelegation: false, subagentIds: [],
      launchArgs: [], sharedSpaceCount: 0, version: '1', createdAt: 0, updatedAt: 0,
    }])
    vi.spyOn(apiClient, 'request').mockResolvedValue([])
    const sendSpy = vi.spyOn(harnessService, 'sendThreadTurn').mockResolvedValue({} as never)
    renderThreadPane({ seedSnapshot: false })

    expect(await screen.findByText('该 Agent 已删除，请选择其他 Agent 继续。')).toBeVisible()
    expect(screen.queryByRole('button', { name: /模型与预设/ })).toBeNull()
    await user.type(screen.getByRole('textbox'), 'hello')
    expect(screen.getByRole('button', { name: '发送消息' })).toBeDisabled()

    await user.click(screen.getByRole('button', { name: '已删除的 Agent' }))
    await user.click(await screen.findByRole('option', { name: 'Other' }))
    expect(screen.queryByText('该 Agent 已删除，请选择其他 Agent 继续。')).toBeNull()
    await user.click(screen.getByRole('button', { name: '发送消息' }))
    await waitFor(() => expect(sendSpy).toHaveBeenCalledTimes(1))
    expect(sendSpy.mock.calls[0]?.[1]).toMatchObject({ agentId: 'other-agent', contents: [{ type: 'TEXT', text: 'hello' }] })
  })

  it('shows Agent default instead of a shared Agent thread override', async () => {
    const base = idleThreadWithSentMessage()
    const shared: HarnessThreadSnapshotDTO = {
      ...base,
      thread: {
        ...base.thread,
        branchSettings: {
          agentId: 'shared-agent',
          agentName: 'Shared Agent',
          driver: 'builtin',
          execution: {
            driver: 'builtin',
            settings: { modelId: '286349917998447377', variant: 'high' },
            modelName: 'Shared model',
          },
          modelName: 'Shared model',
          variant: 'high',
        },
      },
    }
    queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), shared)
    vi.spyOn(harnessService, 'getThreadSnapshot').mockResolvedValue(shared)
    vi.mocked(agentService.listAgents).mockResolvedValue([])
    vi.spyOn(apiClient, 'request').mockImplementation((async (endpoint: string) => {
      if (endpoint === 'GET /api/chat-spaces/{spaceId}/agents') {
        return [{ id: 'shared-agent', name: 'Shared Agent', driver: 'builtin', ownerId: 'other', sharedInSpace: true }]
      }
      return []
    }) as unknown as typeof apiClient.request)
    renderThreadPane({ seedSnapshot: false })

    const model = await screen.findByRole('button', { name: '模型与预设: Agent 默认值' })
    expect(model).toBeDisabled()
  })

  const OTHER_ROOT = '536870912000000013'
  function setupMergePane(threadId: string) {
    const base = idleThreadWithSentMessage()
    const waiting: HarnessThreadSnapshotDTO = {
      ...base,
      activeControlId: 'turn-running',
      currentActorId: 'u-test',
      thread: { ...base.thread, status: 'WAITING', version: '2' },
    }
    const snapshot = threadId === THREAD ? waiting : {
      ...base, thread: { ...base.thread, threadId, rootThreadId: threadId, headEntryId: TURN_END_ENTRY },
    }
    queryClient.setQueryData(queryKeys.threads.snapshot(threadId), snapshot)
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(snapshot)
    const compactSpy = vi.spyOn(harnessService, 'getCompactionAvailability')
    vi.spyOn(interactionService, 'listInteractions').mockResolvedValue({
      items: threadId === THREAD ? [{
        type: 'APPROVAL', toolInvocationId: '536870912000000015', threadId: THREAD, sessionId: SESSION,
        rootThreadId: THREAD, spaceId: 'space', toolCallId: 'call-merge-1', toolName: 'shell',
        argumentsJson: '{"command":"ls"}', approval: { required: true }, queuedSameFileCount: 0, createdAt: 1,
      }] : [],
      nextCursor: null, freshnessAt: null,
    })
    const runningMerge = {
      id: '536870912000000014', sourceThreadId: OTHER_ROOT, targetThreadId: THREAD,
      status: 'EXECUTING' as const, sourceCommit: 's', targetBefore: 'b', targetAfter: null, reason: null,
    }
    let mergeState: { active: ChatSpaceMergeDTO | null; last: ChatSpaceMergeDTO | null } = { active: runningMerge, last: null }
    queryClient.setQueryData(chatSpaceKeys.tree('space'), {
      groups: [], sessions: [{
        id: SESSION, position: 0, title: 'Managed Session',
        threads: [{ id: THREAD, title: '主线 A', cwd: '/workspace/a' }, { id: OTHER_ROOT, title: '实验 B', cwd: '/workspace/b' }],
        workspaceMode: 'MANAGED' as const, environmentId: 'env', cwd: null, createdByUserId: 'u-test',
      }],
    } satisfies ChatSpaceTreeDTO)
    vi.spyOn(apiClient, 'request').mockImplementation((async (endpoint: string) => {
      if (endpoint === 'GET /api/chat-spaces/{spaceId}/threads/{threadId}/workspace/merge') return mergeState
      return []
    }) as unknown as typeof apiClient.request)

    // The idle source already knows about the merge from the shared receipt cache.
    if (threadId === OTHER_ROOT) queryClient.setQueryData(chatSpaceKeys.threadMerge('space', threadId), mergeState)
    renderThreadPane({ threadId, seedSnapshot: false })
    return {
      compactSpy,
      complete() {
        mergeState = { active: null, last: { ...runningMerge, status: 'COMPLETED', targetAfter: 'after' } }
        act(() => { queryClient.setQueryData(chatSpaceKeys.threadMerge('space', threadId), mergeState) })
      },
    }
  }

  it.each([THREAD, OTHER_ROOT])('keeps merge direction, active locks and terminal result outside execution status for %s', async threadId => {
    const { compactSpy, complete } = setupMergePane(threadId)
    expect(await screen.findByText('实验 B → 主线 A')).toBeVisible()
    await waitFor(() => expect(screen.getByRole('textbox', { name: '给 AI 发送消息' })).toHaveAttribute('contenteditable', 'false'))
    expect(compactSpy).not.toHaveBeenCalled()
    expect(screen.queryByRole('button', { name: '从此处分支' })).toBeNull()
    expect(screen.queryByRole('button', { name: '复制会话' })).toBeNull()
    expect(screen.queryByRole('button', { name: '合并其他 Thread…' })).toBeNull()
    expect(screen.getByText('sent earlier')).toBeInTheDocument()
    if (threadId === THREAD) {
      expect(await screen.findByRole('button', { name: '允许' })).toBeEnabled()
      expect(screen.getByRole('button', { name: '停止全部' })).toBeEnabled()
    }

    complete()
    await waitFor(() => expect(screen.getByRole('textbox', { name: '给 AI 发送消息' })).toHaveAttribute('contenteditable', 'true'))
    expect(screen.getByText('实验 B → 主线 A · 执行完成')).toBeVisible()
    expect(screen.getByText('仅表示执行结局，不代表全部采纳。')).toBeVisible()
    expect(await screen.findByRole('button', { name: '合并其他 Thread…' })).toBeVisible()
    if (threadId === OTHER_ROOT) expect(await screen.findByRole('button', { name: '从此处分支' })).toBeEnabled()
  })

  it.each(['notice', 'stop conflict', 'retained turn conflict'])('binds retry to the saved turn while merge locks new input: %s', async entry => {
    const user = userEvent.setup()
    const pending = {
      threadId: THREAD, idempotencyKey: '12121212-2222-4333-8444-555555555555', unknownOutcome: true,
      turnRequest: { expectedHeadEntryId: MESSAGE_ENTRY, agentId: BRANCH_AGENT_ID, contents: [{ type: 'TEXT' as const, text: 'saved turn' }] },
      localDraft: [createTextPart('saved turn')],
    }
    const send = vi.spyOn(harnessService, 'sendThreadTurn').mockResolvedValue({
      sessionId: SESSION, threadId: THREAD, commandSequence: '1', controlId: 'turn-running',
    })
    const stop = vi.spyOn(harnessService, 'stopThread').mockRejectedValue(new ApiError('stale', 409, 'conflict', undefined, 'STALE_VERSION'))
    const original = [THREAD, pending.turnRequest, pending.idempotencyKey]
    if (entry === 'retained turn conflict') {
      send.mockImplementationOnce(async () => {
        // Another pane claims the same key before this attempt receives its conflict.
        await retryBoundPendingMessage('u-test', THREAD, pending.idempotencyKey)
        throw new ApiError('busy', 409, 'conflict', undefined, 'TURN_BUSY')
      })
    }
    await saveBoundPendingMessage('u-test', THREAD, pending)
    try {
      setupMergePane(THREAD)
      expect(await screen.findByText('实验 B → 主线 A')).toBeVisible()
      const retry = await screen.findByRole('button', { name: '重试' })
      const editor = screen.getByRole('textbox', { name: '给 AI 发送消息' })
      expect(editor).toHaveAttribute('contenteditable', 'false')
      if (entry === 'stop conflict') {
        await user.click(screen.getByRole('button', { name: '停止全部' }))
        const dialog = await screen.findByRole('alertdialog')
        expect(dialog).toHaveTextContent('STALE_VERSION')
        expect(within(dialog).queryByRole('button', { name: '重试' })).toBeNull()
        await user.click(within(dialog).getByRole('button', { name: '刷新' }))
        expect(stop).toHaveBeenCalledTimes(1)
        expect((await loadBoundPendingMessage('u-test', THREAD)).pending).toEqual(pending)
      }
      expect(send).not.toHaveBeenCalled()
      await user.click(retry)
      if (entry === 'retained turn conflict') {
        const dialog = await screen.findByRole('alertdialog')
        expect(dialog).toHaveTextContent('TURN_BUSY')
        expect(send.mock.calls).toEqual([original])
        await user.click(await within(dialog).findByRole('button', { name: '重试' }))
      }
      await waitFor(() => expect(screen.queryByRole('button', { name: '重试' })).toBeNull())
      expect(send.mock.calls).toEqual(entry === 'retained turn conflict' ? [original, original] : [original])
      expect((await loadBoundPendingMessage('u-test', THREAD)).pending).toBeNull()
      expect(screen.getByRole('textbox', { name: '给 AI 发送消息' })).toHaveAttribute('contenteditable', 'false')
    } finally {
      await clearBoundPendingMessage('u-test', THREAD, pending.idempotencyKey)
    }
  })
})
