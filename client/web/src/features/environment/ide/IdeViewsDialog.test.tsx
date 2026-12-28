import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '@/shared/api/client'
import type { ChatSpaceEnvironmentDTO } from '@/shared/api/generated/contracts'
import { setLocale } from '@/shared/i18n'
import { chooseSelectOption } from '@/test-support/chooseSelectOption'
import { IdeViewsDialog } from './IdeViewsDialog'
import { useIdeWorkspace } from './ide-workspace-context'
import type { IdeViewState } from './ide-view-state'
import type { EnvironmentIdeManagedWindowDTO } from '@/shared/api/generated/contracts'
import { listEnvironmentIdeViews } from './ide-views-inventory'

vi.mock('./ide-workspace-context', () => ({ useIdeWorkspace: vi.fn() }))
vi.mock('./ide-views-inventory', async (importOriginal) => {
  const actual = await importOriginal<typeof import('./ide-views-inventory')>()
  return {
    ...actual,
    listEnvironmentIdeViews: vi.fn(),
  }
})

const listViewsMock = vi.mocked(listEnvironmentIdeViews)
const useIdeWorkspaceMock = vi.mocked(useIdeWorkspace)

const env = (id: string, name: string, overrides: Partial<ChatSpaceEnvironmentDTO> = {}): ChatSpaceEnvironmentDTO => ({
  id,
  name,
  ownerId: 'u-test',
  sharedInSpace: false,
  status: 'READY',
  capabilities: [],
  ...overrides,
})

const CHAT_SPACE = 'aa000000-0000-4000-8000-000000000001'
const localView = (overrides: Partial<IdeViewState> = {}): IdeViewState => ({
  environmentId: 'env-1',
  viewId: 'view-local',
  chatSpaceId: CHAT_SPACE,
  mode: 'resume',
  status: 'ready',
  claimId: 'claim-1',
  attempt: 1,
  daemonInstanceId: 'daemon-1',
  bindingEpoch: '7',
  iframeLoaded: true,
  workbenchReady: true,
  cookieStatus: 'idle',
  ...overrides,
})

function mockWorkspace(overrides: Record<string, unknown> = {}) {
  const value = {
    environments: [env('env-1', 'Dev Box'), env('env-2', 'Build Node')],
    views: {},
    resolveTarget: vi.fn(),
    retryClaim: vi.fn(),
    closeEnvironment: vi.fn(async () => ({ ok: true, requiresForceConfirmation: false })),
    dismissCloseError: vi.fn(),
    ...overrides,
  }
  useIdeWorkspaceMock.mockReturnValue(value as never)
  return value
}

describe('IdeViewsDialog', () => {
  beforeEach(() => {
    setLocale('zh-CN')
    listViewsMock.mockReset()
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  it('updates cached environment labels without restarting the inventory request', async () => {
    mockWorkspace({ environments: [env('env-1', 'Dev Box', { status: 'OFFLINE' })] })
    listViewsMock.mockResolvedValue([])
    await act(async () => {
      render(<IdeViewsDialog onResumeView={vi.fn()} onClose={vi.fn()} />)
    })
    expect(screen.getByText('Dev Box (离线)')).toBeVisible()
    act(() => setLocale('en-US'))
    expect(screen.getByText('Dev Box (Offline)')).toBeVisible()
    expect(listViewsMock).toHaveBeenCalledOnce()
  })

  // 意图：验证打开弹窗只主动读取一次清单、不轮询且不调用 resolveTarget 创建新窗口；按字段渲染本人 ID/目录末段/状态/保留草稿原因。
  it('fetches once on open without polling or opening replacement views and renders server fields', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    const workspace = mockWorkspace({
      views: {
        'view-current': localView({ viewId: 'view-current', status: 'ready' }),
        'view-detached': localView({ viewId: 'view-detached', status: 'detached' }),
      },
    })
    const serverItems: EnvironmentIdeManagedWindowDTO[] = [
      { viewId: 'view-current', directoryName: 'kk-studio', state: 'OPEN', releaseDeferred: false },
      { viewId: 'view-other', directoryName: null, state: 'CLOSING', releaseDeferred: true },
      { viewId: 'view-detached', directoryName: 'notes', state: 'OPEN', releaseDeferred: false },
    ]
    listViewsMock.mockResolvedValueOnce(serverItems)

    render(<IdeViewsDialog onResumeView={vi.fn()} onClose={vi.fn()} />)

    await waitFor(() => expect(listViewsMock).toHaveBeenCalledTimes(1))
    expect(listViewsMock).toHaveBeenCalledWith('env-1', expect.any(AbortSignal))

    const currentItem = (await screen.findByText('view-current')).closest('li')!
    expect(within(currentItem).getByText('kk-studio')).toBeInTheDocument()
    expect(within(currentItem).getByText('已打开')).toBeInTheDocument()
    expect(within(currentItem).getByText('当前标签页')).toBeInTheDocument()
    expect(within(currentItem).queryByText('保留草稿')).toBeNull()

    const otherItem = screen.getByText('view-other').closest('li')!
    expect(within(otherItem).getByText('未打开目录')).toBeInTheDocument()
    expect(within(otherItem).getByText('关闭中')).toBeInTheDocument()
    expect(within(otherItem).getByText('其他标签页')).toBeInTheDocument()
    expect(within(otherItem).getByText('保留草稿')).toBeInTheDocument()
    expect(within(otherItem).getByText(/存在未保存草稿/)).toBeInTheDocument()
    expect(within(otherItem).getByText(/请回到原标签页操作/)).toBeInTheDocument()
    expect(within(otherItem).queryByRole('button')).toBeNull()

    // Detached view has lost local connection proof -> must also stay read-only without action buttons
    const detachedItem = screen.getByText('view-detached').closest('li')!
    expect(within(detachedItem).getByText('其他标签页')).toBeInTheDocument()
    expect(within(detachedItem).getByText(/请回到原标签页操作/)).toBeInTheDocument()
    expect(within(detachedItem).queryByRole('button')).toBeNull()

    // Advance timers to verify no polling interval exists
    await act(async () => {
      vi.advanceTimersByTime(60_000)
    })
    expect(listViewsMock).toHaveBeenCalledTimes(1)
    expect(workspace.resolveTarget).not.toHaveBeenCalled()
  })

  // 意图：已在当前窗格显示的视图不提供恢复；在本页其他窗格时提供“定位到窗格”；本页没有对应窗格时才提供“恢复”。
  it('offers focus or resume according to where the view is shown on this page', async () => {
    const onResumeView = vi.fn()
    mockWorkspace({
      views: {
        'view-focused': localView({ viewId: 'view-focused' }),
        'view-beside': localView({ viewId: 'view-beside' }),
        'view-hidden': localView({ viewId: 'view-hidden' }),
      },
    })
    listViewsMock.mockResolvedValueOnce([
      { viewId: 'view-focused', directoryName: 'a', state: 'OPEN', releaseDeferred: false },
      { viewId: 'view-beside', directoryName: 'b', state: 'OPEN', releaseDeferred: false },
      { viewId: 'view-hidden', directoryName: 'c', state: 'OPEN', releaseDeferred: false },
    ])
    const paneLocation = (_environmentId: string, viewId: string) =>
      viewId === 'view-focused' ? 'current' as const : viewId === 'view-beside' ? 'other' as const : undefined

    render(<IdeViewsDialog paneLocation={paneLocation} onResumeView={onResumeView} onClose={vi.fn()} />)

    const focusedRow = (await screen.findByText('view-focused')).closest('li')!
    expect(within(focusedRow).queryByRole('button', { name: '恢复' })).toBeNull()
    expect(within(focusedRow).queryByRole('button', { name: '定位到窗格' })).toBeNull()
    expect(within(focusedRow).getByRole('button', { name: '正常关闭' })).toBeInTheDocument()

    const besideRow = screen.getByText('view-beside').closest('li')!
    expect(within(besideRow).queryByRole('button', { name: '恢复' })).toBeNull()
    const locate = within(besideRow).getByRole('button', { name: '定位到窗格' })
    fireEvent.click(locate)
    expect(onResumeView).toHaveBeenCalledWith('env-1', 'view-beside', locate)

    const hiddenRow = screen.getByText('view-hidden').closest('li')!
    expect(within(hiddenRow).getByRole('button', { name: '恢复' })).toBeInTheDocument()
  })

  // 意图：验证当前标签页视图可触发重试、恢复与正常关闭（discard=false），并在关闭失败时展示可忽略的错误反馈。
  it('supports retry, resume, and normal close on current-tab views without discard bypass', async () => {
    const closeEnvironment = vi
      .fn()
      .mockResolvedValueOnce({
        ok: false,
        requiresForceConfirmation: true,
        message: 'close-control-unavailable',
      })
      .mockResolvedValueOnce({ ok: true, requiresForceConfirmation: false })
    const retryClaim = vi.fn()
    const dismissCloseError = vi.fn()
    const onResumeView = vi.fn()

    mockWorkspace({
      views: {
        'view-err': localView({ viewId: 'view-err', status: 'error', errorMessage: 'other-error' }),
        'view-ready': localView({ viewId: 'view-ready', status: 'ready' }),
      },
      retryClaim,
      closeEnvironment,
      dismissCloseError,
    })

    listViewsMock
      .mockResolvedValueOnce([
        { viewId: 'view-err', directoryName: 'repo-err', state: 'OPEN', releaseDeferred: false },
        { viewId: 'view-ready', directoryName: 'repo-ok', state: 'OPEN', releaseDeferred: false },
      ])
      .mockResolvedValueOnce([
        { viewId: 'view-err', directoryName: 'repo-err', state: 'OPEN', releaseDeferred: false },
      ])

    render(<IdeViewsDialog onResumeView={onResumeView} onClose={vi.fn()} />)

    const errRow = (await screen.findByText('view-err')).closest('li')!
    expect(within(errRow).getByText('other-error')).toBeInTheDocument()

    fireEvent.click(within(errRow).getByRole('button', { name: '对账' }))
    expect(retryClaim).toHaveBeenCalledWith('view-err')

    const resumeBtn = within(errRow).getByRole('button', { name: '恢复' })
    fireEvent.click(resumeBtn)
    expect(onResumeView).toHaveBeenCalledWith('env-1', 'view-err', resumeBtn)

    const readyRow = screen.getByText('view-ready').closest('li')!
    await act(async () => {
      fireEvent.click(within(readyRow).getByRole('button', { name: '正常关闭' }))
    })
    expect(closeEnvironment).toHaveBeenNthCalledWith(1, 'view-ready', false)
    expect(within(readyRow).getByText('IDE 控制通道不可用，关闭请求未发送。')).toBeInTheDocument()

    fireEvent.click(within(readyRow).getByRole('button', { name: '忽略' }))
    expect(dismissCloseError).toHaveBeenCalledWith('view-ready')
    expect(within(readyRow).queryByText('IDE 控制通道不可用，关闭请求未发送。')).toBeNull()

    // Second close succeeds and refreshes inventory from server
    await act(async () => {
      fireEvent.click(within(readyRow).getByRole('button', { name: '正常关闭' }))
    })
    expect(closeEnvironment).toHaveBeenNthCalledWith(2, 'view-ready', false)
    await waitFor(() => expect(listViewsMock).toHaveBeenCalledTimes(2))
    await waitFor(() => expect(screen.queryByText('view-ready')).toBeNull())
  })

  // 意图：验证通过共享 Select 切换环境会中止旧请求、读取目标环境清单，并遵循 Dialog+Select 的 Escape 优先级。
  it('switches environments via Select, aborts stale requests, retries errors, and keeps Select Escape priority', async () => {
    const user = userEvent.setup()
    const onClose = vi.fn()
    mockWorkspace()

    let firstSignal!: AbortSignal
    let rejectFirst!: (reason?: unknown) => void
    listViewsMock
      .mockImplementationOnce((_envId, signal) => {
        firstSignal = signal!
        return new Promise((_resolve, reject) => {
          rejectFirst = reject
        })
      })
      .mockRejectedValueOnce(new ApiError('Unavailable', 503, 'unavailable', undefined, 'DAEMON_NOT_READY'))
      .mockResolvedValueOnce([])

    render(<IdeViewsDialog onResumeView={vi.fn()} onClose={onClose} />)
    await waitFor(() => expect(listViewsMock).toHaveBeenCalledTimes(1))

    await chooseSelectOption(user, '选择环境', 'Build Node')
    expect(firstSignal.aborted).toBe(true)
    rejectFirst(new DOMException('Aborted', 'AbortError'))

    await waitFor(() => expect(listViewsMock).toHaveBeenNthCalledWith(2, 'env-2', expect.any(AbortSignal)))
    expect(await screen.findByText('正在等待环境与事件连接就绪。')).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: '重试' }))
    await waitFor(() => expect(listViewsMock).toHaveBeenNthCalledWith(3, 'env-2', expect.any(AbortSignal)))
    expect(await screen.findByText('该环境当前没有 IDE 窗口')).toBeInTheDocument()

    // First Escape closes Select listbox without closing Dialog; second Escape closes Dialog
    await user.click(screen.getByLabelText('选择环境'))
    expect(screen.getByRole('listbox')).toBeInTheDocument()
    await user.keyboard('{Escape}')
    expect(screen.queryByRole('listbox')).toBeNull()
    expect(onClose).not.toHaveBeenCalled()

    await user.keyboard('{Escape}')
    expect(onClose).toHaveBeenCalledOnce()
  })
})
