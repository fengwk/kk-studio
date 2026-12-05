import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AccountContext } from '@/features/account/account-context'
import { createTextPart, partsToText } from '@/features/thread/composer/composer-parts'
import { loadThreadDraft, saveThreadDraftParts } from '@/features/thread/runtime/state/thread-draft-store'
import { ThreadPaneRenderer } from '@/features/thread/workspace'
import type { PaneFocusIntent, PaneOpenTarget } from '@/features/workspace/pane-target'
import { workspaceKeys } from '@/features/workspace/queries'
import { agentService } from '@/shared/api/agent-service'
import { ApiError } from '@/shared/api/client'
import * as apiClient from '@/shared/api/client'
import type { ChatSpaceTreeDTO, HarnessThreadSnapshotDTO, WorkspaceTreeDTO } from '@/shared/api/generated/contracts'
import { harnessService } from '@/shared/api/harness-service'
import { ApplicationEventProvider } from '@/shared/app-events'
import { queryKeys } from '@/shared/lib/query-keys'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'

const THREAD = '11111111-2222-4333-8444-555555555555'
const CHILD_THREAD = '77777777-2222-4333-8444-555555555555'
const SESSION = '22222222-2222-4333-8444-555555555555'
const ROOT_ENTRY = '33333333-2222-4333-8444-555555555555'
const MESSAGE_ENTRY = '66666666-2222-4333-8444-555555555555'
const TURN_END_ENTRY = '88888888-2222-4333-8444-555555555555'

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
    version: '1',
    activeTurnId: null,
    thread: {
      threadId: THREAD,
      name: 'Thread',
      sessionId: SESSION,
      headEntryId: MESSAGE_ENTRY,
      parentThreadId: null,
      rootThreadId: THREAD,
      yoloEnabled: false,
      nextCommandSequence: '1',
      version: '1',
      status: 'IDLE',
      executionControl: 'RUNNABLE',
      branchSettings: {
        agentName: 'agent',
        execution: { driver: 'builtin', settings: {} },
      },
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
}: {
  threadId?: string
  replace?: (next: PaneOpenTarget) => void
  onUnsentChange?: (unsent: boolean) => void
  seedSnapshot?: boolean
  active?: boolean
  focusIntent?: PaneFocusIntent
  onConsumeFocusIntent?: (token: number) => void
  focusTree?: () => void
} = {}) {
  const noop = () => {}
  if (seedSnapshot) {
    queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), idleThreadWithSentMessage())
  }
  const utils = render(
    <QueryClientProvider client={queryClient}>
      <AccountContext.Provider value={{
        user: { id: 'u-test', username: 'tester', role: 'USER' },
        refresh: async () => {},
        signOut: async () => {},
      }}>
        <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
          <MemoryRouter>
            <ThreadPaneRenderer
              space={{ id: 'space', title: 'Workspace', version: '1', treeVersion: '1', defaultYoloEnabled: false }}
              target={{ kind: 'thread', threadId }}
              active={active}
              replace={replace}
              open={noop}
              openBeside={noop}
              onUnsentChange={onUnsentChange}
              focusIntent={focusIntent}
              onConsumeFocusIntent={onConsumeFocusIntent}
              focusTree={focusTree}
            />
          </MemoryRouter>
        </ApplicationEventProvider>
      </AccountContext.Provider>
    </QueryClientProvider>,
  )
  return { ...utils, replace, onUnsentChange }
}

function placeCaretAtStart(editor: HTMLElement) {
  const range = document.createRange()
  range.selectNodeContents(editor)
  range.collapse(true)
  window.getSelection()?.removeAllRanges()
  window.getSelection()?.addRange(range)
}

describe('ThreadPaneRenderer', () => {
  it('hides the fork entry when the source session has no current placement', async () => {
    renderThreadPane()
    expect(await screen.findByRole('button', { name: '从此处分支' })).toBeVisible()
    expect(screen.queryByRole('button', { name: '从此处新建会话' })).toBeNull()
  })

  it('keeps the stored Thread draft when the user browses sent messages with ArrowUp', async () => {
    // 浏览历史只改变编辑区显示；刷新后应恢复的是用户自己写的草稿，而不是召回的旧消息。
    await saveThreadDraftParts('u-test', THREAD, [createTextPart('my unsent draft')], [])
    renderThreadPane()
    const editor = screen.getByRole('textbox')
    await waitFor(() => expect(editor).toHaveTextContent('my unsent draft'))

    placeCaretAtStart(editor)
    fireEvent.keyDown(editor, { key: 'ArrowUp' })

    await waitFor(() => expect(editor).toHaveTextContent('sent earlier'))
    await waitFor(async () =>
      expect(partsToText((await loadThreadDraft('u-test', THREAD))?.parts ?? [])).toBe('my unsent draft'),
    )
  })

  it('leaves Debug on Escape and hands focus back to the composer', async () => {
    // 没有选中事件时，Debug 里的 Esc 直接回到对话并可以立即继续输入；内层已处理的 Esc 不退出。
    const user = userEvent.setup()
    renderThreadPane()
    await user.click(await screen.findByRole('button', { name: '打开命令表' }))
    await user.click(screen.getByRole('option', { name: /调试/ }))
    const close = await screen.findByRole('button', { name: '关闭 Debug' })

    const consumed = new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true })
    consumed.preventDefault()
    close.dispatchEvent(consumed)
    expect(screen.getByRole('button', { name: '关闭 Debug' })).toBeInTheDocument()

    fireEvent.keyDown(close, { key: 'Escape' })
    await waitFor(() => expect(screen.queryByRole('button', { name: '关闭 Debug' })).toBeNull())
    await waitFor(() => expect(screen.getByRole('textbox')).toHaveFocus())
  })

  it('opens branch and fork TurnCutDialog from TURN_END, toggles debug view, and inspects child thread', async () => {
    const user = userEvent.setup()
    const treeData: WorkspaceTreeDTO = {
      treeVersion: '1',
      folders: [{
        id: 'f1',
        name: 'Root',
        children: [],
        resources: [{
          kind: 'SESSION',
          id: SESSION,
          title: 'My Session',
          threads: [
            { id: THREAD, title: '分支 1', state: 'IDLE', version: '0', lastActivityAt: 0 },
          ],
        }],
      }],
    }
    queryClient.setQueryData(workspaceKeys.tree('space'), treeData)
    queryClient.setQueryData([...workspaceKeys.tree('space'), 'temp-placement'], {
      treeVersion: '1', groups: [], items: [{ id: SESSION, position: 0, kind: 'SESSION', harnessSessionId: SESSION,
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
        agentName: 'agent',
        execution: { driver: 'builtin', settings: {} },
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
        agentName: 'agent',
        execution: { driver: 'builtin', settings: {} },
        status: 'RUNNING' as const,
        executionControl: 'RUNNABLE' as const,
        turnCount: 1,
        toolCallCount: 0,
        outcome: null,
        updatedAt: 0,
      },
    ]
    queryClient.setQueryData(queryKeys.threads.tree(THREAD), treeNodes)
    vi.spyOn(harnessService, 'getThreadTree').mockResolvedValue(treeNodes)
    const reqSpy = vi.spyOn(apiClient, 'request').mockImplementation((async (endpoint: string) => {
      if (endpoint === 'GET /api/platform/environment-summaries') return []
      if (endpoint === 'GET /api/platform/model-summaries') return [{ name: 'm1', type: 'MODEL', variantIds: ['fast'], defaultVariant: 'fast' }]
      if (endpoint === 'GET /api/chat-spaces/{spaceId}/tree') return {
        treeVersion: '1', groups: [], items: [{ id: SESSION, position: 0, kind: 'SESSION', harnessSessionId: SESSION,
          environmentId: 'env-current', cwd: '/workspace', createdByUserId: 'u-test' }],
      }
      if (endpoint === 'POST /api/workspaces/{workspaceId}/sessions/{id}/branches') return { sessionId: SESSION, threadId: 'new-branch' }
      if (endpoint === 'POST /api/chat-spaces/{spaceId}/forks') return { sessionId: 'fork-session', threadId: 'fork-thread', treeVersion: '2' }
      return {}
    }) as unknown as typeof apiClient.request)

    const replace = vi.fn()
    renderThreadPane({ replace })

    // Open branch dialog -> suggested title increments to 分支 2
    await user.click(await screen.findByRole('button', { name: '从此处分支' }))
    expect(screen.getByLabelText('分支名称')).toHaveValue('分支 2')
    await user.click(screen.getByRole('button', { name: '创建' }))
    await waitFor(() => expect(replace).toHaveBeenCalledWith({ kind: 'thread', threadId: 'new-branch' }))
    await user.click(screen.getByRole('button', { name: '取消' }))

    // Open fork dialog -> suggested title uses session title
    await user.click(screen.getByRole('button', { name: '从此处新建会话' }))
    expect(screen.getByLabelText('会话名称')).toHaveValue('My Session · 分叉')
    await user.click(screen.getByRole('button', { name: '创建' }))
    await waitFor(() => expect(replace).toHaveBeenCalledWith({ kind: 'thread', threadId: 'fork-thread' }))
    expect(reqSpy).toHaveBeenCalledWith('POST /api/chat-spaces/{spaceId}/forks', {
      path: { spaceId: 'space' },
      body: {
        sourceSessionId: SESSION, sourceThreadId: THREAD, turnEndEntryId: TURN_END_ENTRY,
        title: 'My Session · 分叉', environmentId: 'env-current', cwd: '/workspace',
      },
    }, { idempotencyKey: expect.any(String) })
    await user.click(screen.getByRole('button', { name: '取消' }))

    // Switch to debug mode via command palette button and close debug mode
    await user.click(screen.getByRole('button', { name: '打开命令表' }))
    await user.click(screen.getByRole('option', { name: /调试/ }))
    const closeDebugBtn = await screen.findByRole('button', { name: '关闭 Debug' })
    expect(closeDebugBtn).toHaveClass('is-compact')
    const debugHeader = closeDebugBtn.closest('.workspace-thread-debug-header')!
    expect(debugHeader).not.toBeNull()
    expect(debugHeader.querySelector('.workspace-thread-debug-title')).toHaveTextContent('Debug')
    await user.click(closeDebugBtn)
    await waitFor(() => expect(screen.getByRole('textbox')).toBeVisible())

    // Inspect child thread and navigate back
    const childAction = screen.getByRole('button', { name: /Child worker/ })
    expect(childAction).toHaveAttribute('type', 'button')
    expect(childAction).not.toHaveAttribute('href')
    await user.click(childAction)
    const backBtn = await screen.findByRole('button', { name: '回到父 Agent' })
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

  it('focuses composer on open/send focusIntent once editable, and stays unfocused on plain mount or external focus', async () => {
    const onConsume = vi.fn()
    const first = renderThreadPane()
    const editorWithoutIntent = await screen.findByRole('textbox')
    expect(editorWithoutIntent).not.toHaveFocus()
    first.unmount()

    renderThreadPane({ focusIntent: { token: 1, source: 'open' }, onConsumeFocusIntent: onConsume })
    await waitFor(() => expect(onConsume).toHaveBeenCalledWith(1))
    await waitFor(() => expect(screen.getByRole('textbox')).toHaveFocus())
  })

  it('drops send focusIntent when an external control holds focus at ready time', async () => {
    const onConsume = vi.fn()
    const outside = document.createElement('button')
    outside.textContent = 'External control'
    document.body.appendChild(outside)
    outside.focus()
    try {
      renderThreadPane({ focusIntent: { token: 2, source: 'send' }, onConsumeFocusIntent: onConsume })
      await waitFor(() => expect(onConsume).toHaveBeenCalledWith(2))
      expect(outside).toHaveFocus()
      expect(screen.getByRole('textbox')).not.toHaveFocus()
    } finally {
      outside.remove()
    }
  })

  it('invokes /compact with authoritative expectedVersion and renders ConflictPresenter on 409', async () => {
    const user = userEvent.setup()
    vi.spyOn(harnessService, 'getCompactionAvailability').mockResolvedValue({
      available: true,
      disabledReason: null,
    })
    const compactSpy = vi.spyOn(harnessService, 'compactThread')
      .mockRejectedValueOnce(new ApiError('stale', 409, 'conflict', undefined, 'STALE_VERSION'))
    const sendSpy = vi.spyOn(harnessService, 'sendThreadTurn')

    renderThreadPane()
    const editor = await screen.findByRole('textbox')
    await user.type(editor, '/compact')

    const option = await screen.findByRole('option', { name: /compact/i })
    expect(option).toBeEnabled()
    await user.click(option)

    await waitFor(() => expect(compactSpy).toHaveBeenCalledWith(THREAD, { expectedVersion: '1' }))
    expect(sendSpy).not.toHaveBeenCalled()
    // 409 冲突不得静默丢失，必须打开 ConflictPresenter alertdialog。
    const dialog = await screen.findByRole('alertdialog')
    expect(dialog).toHaveTextContent('STALE_VERSION')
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
      version: '4',
      activeTurnId: 'turn-running',
      thread: {
        ...baseSnapshot.thread,
        headEntryId: TURN_END_ENTRY,
        version: '4',
        status: 'EXIT_PENDING',
        executionControl: 'RUNNABLE',
      },
      unconfirmedExecutions: [
        { executionId: 'exec-1', invocationId: 'inv-1', kind: 'TOOL', attempt: 1, registeredAt: 0 },
      ],
    }
    const stoppedExitSnapshot: HarnessThreadSnapshotDTO = {
      ...runningSnapshot,
      version: '5',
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
    expect(screen.getByRole('button', { name: /放弃等待/ })).toBeEnabled()
  })

  it('collapsing Footer affects only readonly status text and never hides Stop, errors, or pending interactions', async () => {
    const user = userEvent.setup()
    const baseSnapshot = idleThreadWithSentMessage()
    const runningSnapshot: HarnessThreadSnapshotDTO = {
      ...baseSnapshot,
      version: '4',
      activeTurnId: 'turn-running',
      thread: {
        ...baseSnapshot.thread,
        headEntryId: TURN_END_ENTRY,
        version: '4',
        status: 'EXIT_PENDING',
        executionControl: 'RUNNABLE',
      },
      unconfirmedExecutions: [
        { executionId: 'exec-1', invocationId: 'inv-1', kind: 'TOOL', attempt: 1, registeredAt: 0 },
      ],
    }
    queryClient.setQueryData(queryKeys.threads.snapshot(THREAD), runningSnapshot)
    vi.spyOn(harnessService, 'getThreadSnapshot').mockResolvedValue(runningSnapshot)
    vi.spyOn(harnessService, 'stopThread').mockRejectedValueOnce(new Error('stop error visible'))

    renderThreadPane({ seedSnapshot: false })
    const stopAndHandle = await screen.findByRole('button', { name: '停止并处理' })
    await user.click(stopAndHandle)
    expect(await screen.findByText('stop error visible')).toBeVisible()

    const footerToggle = screen.getByRole('button', { name: '折叠状态栏' })
    await user.click(footerToggle)
    expect(footerToggle).toHaveAttribute('aria-expanded', 'false')
    expect(screen.getByLabelText('Thread 状态').querySelector('.thread-status-line')).not.toBeVisible()
    // 折叠 Footer 绝不隐藏 Stop、错误横幅或待处理交互区。
    expect(stopAndHandle).toBeVisible()
    expect(screen.getByText('stop error visible')).toBeVisible()
    expect(screen.getByRole('region', { name: '待处理事项' })).toBeVisible()
  })
})
