import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { AccountContext } from '@/features/account/account-context'
import { CompactionBranchView } from '@/features/thread/runtime/panes/CompactionBranchView'
import { ApplicationEventProvider } from '@/platform/app-events'
import { ApiError } from '@/shared/api/client'
import { setLocale } from '@/shared/i18n'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { harnessService } from '@/shared/api/harness-service'
import type { HarnessSessionEntryDTO, HarnessThreadSnapshotDTO } from '@/shared/api/generated/contracts'

vi.mock('@/shared/api/harness-service', () => ({
  harnessService: {
    getThreadSnapshot: vi.fn(),
    stopThread: vi.fn(),
  },
}))

const CHILD_ID = '10'
const CUT_ID = '11'
const ROOT_ID = '12'
const SESSION_ID = '19'
const ROOT_ENTRY_ID = '20'
const INSTRUCTION_ID = '15'
const FIRST_CALL_ID = '16'
const TOOL_RESULT_ID = '17'
const END_ID = '18'
const ACTIVE_TURN_ID = '19'

const INSTRUCTION = '[Compaction mode]\nSummarize the conversation.'

function entry(
  entryId: string,
  entryType: HarnessSessionEntryDTO['entryType'],
  payload: unknown,
  usageCost: HarnessSessionEntryDTO['usageCost'] = null,
  parentEntryId: string | null = null,
): HarnessSessionEntryDTO {
  return {
    entryId,
    sessionId: SESSION_ID,
    parentEntryId,
    entryType,
    payload,
    createdAt: 1767225600000,
    usageCost,
  }
}

function snapshot(
  status: 'RUNNING' | 'IDLE',
  activeControlId: string | null = status === 'RUNNING' ? ACTIVE_TURN_ID : null,
): HarnessThreadSnapshotDTO {
  return {
    jobs: [],
    activeControlId,
    baseEntryId: null,
    thread: {
      threadId: CHILD_ID,
      parentThreadId: ROOT_ID,
      name: 'main',
      sessionId: SESSION_ID,
      headEntryId: END_ID,
      rootThreadId: ROOT_ID,
      yoloEnabled: false,
      version: '7',
      status,
      executionControl: 'RUNNABLE',
      contextWindow: 128_000,
      branchSettings: {
        agentId: 'agent-coder',
        agentName: 'coder',
        driver: 'builtin',
        execution: {
          driver: 'builtin',
          settings: { modelId: '286349917998447377', variant: 'high' },
          modelName: 'gpt',
        },
        modelName: 'gpt',
        variant: 'high',
      },
      createdAt: 1767225600000,
      updatedAt: 1767225600000,
    },
    entries: [
      entry(ROOT_ENTRY_ID, 'ROOT', {}, null, null),
      entry(CUT_ID, 'TURN_END', { turnStartEntryId: ROOT_ENTRY_ID, outcome: 'COMPLETED', continueModel: false }, null, ROOT_ENTRY_ID),
      entry(INSTRUCTION_ID, 'CUSTOM_MESSAGE', {
        message: { role: 'USER', contents: [{ type: 'text', text: INSTRUCTION }] },
      }, null, CUT_ID),
      entry(FIRST_CALL_ID, 'MESSAGE', {
        message: { role: 'ASSISTANT', contents: [{ type: 'text', text: 'draft' }] },
        assistantMetadata: {
          stopReason: 'COMPLETE',
          usage: {
            inputTokens: 100,
            outputTokens: 20,
            cacheReadTokens: 40,
            cacheWriteTokens: 10,
            reasoningTokens: 5,
            providerTotalTokens: 120,
          },
        },
      }, null, INSTRUCTION_ID),
      entry(TOOL_RESULT_ID, 'MESSAGE', {
        message: {
          role: 'TOOL',
          contents: [{
            type: 'tool_result',
            toolCallId: 'call-1',
            toolName: 'read',
            rendererKey: 'read',
            error: true,
            contents: [{ type: 'text', text: 'Tools are disabled in compaction mode.' }],
          }],
        },
      }, null, FIRST_CALL_ID),
      entry(END_ID, 'TURN_END', { outcome: 'FAILED', continueModel: false, reason: 'TURN_FAILED' }, null, TOOL_RESULT_ID),
    ],
    queuedCommands: [],
    activeAssistantOutput: null,
    generationFailures: [],
    toolInvocations: [],
    stopReceipts: [],
    unconfirmedExecutions: [],
  }
}

function renderBranch(onBack: () => void, { userId = 'u-branch' }: { userId?: string } = {}) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const sockets = new FakeApplicationEventChannelHarness()
  const utils = render(
    <QueryClientProvider client={queryClient}>
      <AccountContext.Provider value={{
        user: { id: userId, username: 'tester', role: 'USER' },
        refresh: async () => {},
        signOut: async () => {},
      }}>
        <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
          <CompactionBranchView threadId={CHILD_ID} afterEntryId={CUT_ID} onBack={onBack} />
        </ApplicationEventProvider>
      </AccountContext.Provider>
    </QueryClientProvider>,
  )
  return { ...utils, queryClient, sockets }
}

describe('CompactionBranchView', () => {
  beforeEach(() => {
    localStorage.clear()
    setLocale('zh-CN')
    vi.mocked(harnessService.getThreadSnapshot).mockReset()
    vi.mocked(harnessService.stopThread).mockReset()
  })

  it('shows no sending instructions when the branch ends at the cut', async () => {
    const branch = snapshot('IDLE')
    branch.entries = branch.entries.slice(0, 2)
    branch.thread.headEntryId = CUT_ID
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(branch)
    renderBranch(vi.fn(), { userId: '81' })
    expect(await screen.findByText('暂无摘要输出')).toBeVisible()
    expect(screen.getByRole('log')).not.toHaveTextContent(/发送消息|Enter/)
  })

  it('projects entries after the cut from the shared full Thread snapshot', async () => {
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(snapshot('IDLE'))

    const { container } = renderBranch(vi.fn())

    expect(await screen.findByText('draft')).toBeVisible()
    expect(screen.getByRole('status')).toHaveTextContent('上下文压缩失败 · 候选摘要')
    const [, options] = vi.mocked(harnessService.getThreadSnapshot).mock.calls[0] ?? []
    expect(options?.afterEntryId).toBeUndefined()
    // 诊断默认折叠，只有助手正文属于对话。
    const diagnostics = screen.getByText('诊断').closest('details')!
    expect(diagnostics).not.toHaveAttribute('open')
    expect(screen.getByRole('log')).not.toHaveTextContent(INSTRUCTION)
    expect(screen.getByTestId('compaction-branch-inherited')).toHaveTextContent('继承的上下文：150 tokens')
    expect(container.querySelector('.compaction-branch-instruction')?.textContent).toBe(INSTRUCTION)
    expect(container.querySelector('.compaction-branch-call')).not.toBeNull()
    expect(screen.getByText('read')).toBeInTheDocument()
    expect(screen.getByText('Tools are disabled in compaction mode.')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '停止' })).toBeNull()
  })

  it('offers Stop only while the branch is running and sends the snapshot version', async () => {
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(snapshot('RUNNING'))
    vi.mocked(harnessService.stopThread).mockResolvedValue({
      status: 'STOPPED',
      thread: snapshot('IDLE').thread,
      stoppedThreads: [],
    })

    renderBranch(vi.fn())

    const stop = await screen.findByRole('button', { name: '停止' })
    fireEvent.click(stop)

    await waitFor(() => expect(harnessService.stopThread).toHaveBeenCalledTimes(1))
    expect(harnessService.stopThread).toHaveBeenCalledWith(
      CHILD_ID,
      expect.objectContaining({ expectedVersion: '7', controlId: ACTIVE_TURN_ID }),
    )
  })

  it('returns to the previous pane layer without loading a parent link', async () => {
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(snapshot('IDLE'))
    const onBack = vi.fn()

    renderBranch(onBack)

    fireEvent.click(await screen.findByRole('button', { name: '返回主对话' }))
    expect(onBack).toHaveBeenCalledTimes(1)
  })

  it('keeps the running branch readable but rejects Stop when its active turn identity is unavailable', async () => {
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(snapshot('RUNNING', null))

    renderBranch(vi.fn())

    const stopButton = await screen.findByRole('button', { name: '停止' })
    fireEvent.click(stopButton)

    expect(await screen.findByRole('alert')).toHaveTextContent('Thread 尚未加载')
    expect(stopButton).toBeEnabled()
    expect(harnessService.stopThread).not.toHaveBeenCalled()
  })

  it('keeps accepted Stop non-flashable until authoritative snapshot arrives and replays unknown failures with the same stopRequestId', async () => {
    const user = userEvent.setup()
    const initialRunning = snapshot('RUNNING')
    const exitPendingStopped: HarnessThreadSnapshotDTO = {
      ...initialRunning,
      thread: {
        ...initialRunning.thread,
        version: '8',
        status: 'EXIT_PENDING',
        executionControl: 'STOPPED',
      },
    }
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(initialRunning)
    vi.mocked(harnessService.stopThread)
      .mockRejectedValueOnce(new Error('network timeout'))
      .mockResolvedValueOnce({
        status: 'STOPPED',
        thread: exitPendingStopped.thread,
        stoppedThreads: [],
      })

    const { queryClient } = renderBranch(vi.fn())

    const stopBtn = await screen.findByRole('button', { name: '停止' })
    await user.click(stopBtn)
    await waitFor(() => expect(harnessService.stopThread).toHaveBeenCalledTimes(1))
    const firstBody = vi.mocked(harnessService.stopThread).mock.calls[0]?.[1]
    expect(await screen.findByText('network timeout')).toBeVisible()
    // 持久未知结果仍保留原请求且按钮可继续点击重放。
    expect(stopBtn).toBeEnabled()

    await user.click(stopBtn)
    await waitFor(() => expect(harnessService.stopThread).toHaveBeenCalledTimes(2))
    expect(vi.mocked(harnessService.stopThread).mock.calls[1]?.[1]).toEqual(firstBody)
    // 服务端返回 v8 后、快照尚未更新前：Stop 按钮保持禁用且显示等待快照状态，绝不闪回可再次停止。
    expect(screen.getByRole('button', { name: '正在停止…' })).toBeDisabled()
    expect(screen.getByRole('status')).toHaveTextContent('已受理停止，等待权威快照…')

    act(() => {
      queryClient.setQueryData(queryKeysFixture(CHILD_ID), exitPendingStopped)
    })
    await waitFor(() => expect(screen.getByRole('status')).toHaveTextContent('已停止执行，仍有进程退出待确认'))
    expect(screen.queryByRole('button', { name: /停止/ })).toBeNull()
  })

  it('surfaces 409 STALE_VERSION in ConflictPresenter on compaction branch Stop', async () => {
    vi.mocked(harnessService.getThreadSnapshot).mockResolvedValue(snapshot('RUNNING'))
    vi.mocked(harnessService.stopThread).mockRejectedValueOnce(
      new ApiError('stale branch version', 409, 'conflict', undefined, 'STALE_VERSION'),
    )

    renderBranch(vi.fn())
    await userEvent.click(await screen.findByRole('button', { name: '停止' }))

    const dialog = await screen.findByRole('alertdialog')
    expect(dialog).toHaveTextContent('STALE_VERSION')
  })
})

function queryKeysFixture(threadId: string) {
  return ['threads', 'snapshot', threadId] as const
}
