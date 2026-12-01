import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { EnvironmentList } from './EnvironmentList'
import { useIdeWorkspace } from './ide-workspace-context'
import { listEnvironmentIdeViews } from './ide-views-inventory'
import type { EnvironmentSummaryDTO } from '@/shared/api/generated/contracts'

vi.mock('./ide-workspace-context', () => ({ useIdeWorkspace: vi.fn() }))
vi.mock('./ide-views-inventory', async (importOriginal) => {
  const actual = await importOriginal<typeof import('./ide-views-inventory')>()
  return {
    ...actual,
    listEnvironmentIdeViews: vi.fn(),
  }
})

const environment = (overrides: Partial<EnvironmentSummaryDTO> = {}): EnvironmentSummaryDTO => ({
  id: 'env-1', name: 'Dev', status: 'READY', ready: true, capabilities: [], ...overrides,
})

describe('EnvironmentList', () => {
  beforeEach(() => {
    vi.mocked(listEnvironmentIdeViews).mockReset()
  })

  it('opens a resolved independent target when the server says ready even after the client deadline', () => {
    const target = { kind: 'vscode', environmentId: 'env-1', viewId: 'view-1' } as const
    const resolveTarget = vi.fn(() => target)
    vi.mocked(useIdeWorkspace).mockReturnValue({ environments: [environment({ statusExpiresAt: 1 })], resolveTarget } as never)
    const open = vi.fn()
    render(<EnvironmentList open={open} />)
    const button = screen.getByRole('button', { name: '在 Dev 打开 VS Code' })
    fireEvent.click(button)
    expect(resolveTarget).toHaveBeenCalledWith('env-1')
    expect(open).toHaveBeenCalledWith(target, button)
  })

  it('shows a shared warning spinner while the environment is connecting', () => {
    vi.mocked(useIdeWorkspace).mockReturnValue({ environments: [environment({ status: 'CONNECTING', ready: false })], resolveTarget: vi.fn() } as never)
    render(<EnvironmentList open={vi.fn()} />)
    const status = screen.getByRole('img', { name: '连接中' })
    expect(status).toHaveClass('ui-list-row-running')
    expect(status.querySelector('.ui-loading-spinner-icon')).toBeInTheDocument()
  })

  it('does not offer opening when environment is offline', () => {
    vi.mocked(useIdeWorkspace).mockReturnValue({ environments: [environment({ status: 'OFFLINE', ready: false })], resolveTarget: vi.fn() } as never)
    render(<EnvironmentList open={vi.fn()} />)
    expect(screen.queryByRole('button')).toBeNull()
  })

  // 意图：验证挂载 EnvironmentList 不预读窗口清单；仅在点击“IDE 窗口”后读取，且恢复操作复用既有 viewId 而不新建窗口。
  it('reads IDE views only when opened and resumes an existing view without calling resolveTarget', async () => {
    const resolveTarget = vi.fn()
    const open = vi.fn()
    vi.mocked(useIdeWorkspace).mockReturnValue({
      environments: [environment()],
      resolveTarget,
      views: {
        'view-existing': {
          environmentId: 'env-1',
          viewId: 'view-existing',
          mode: 'resume',
          status: 'reconciling',
          claimId: 'claim-1',
          attempt: 0,
          daemonInstanceId: 'daemon-1',
          bindingEpoch: '2',
          iframeLoaded: false,
          pendingShell: false,
        },
      },
    } as never)
    vi.mocked(listEnvironmentIdeViews).mockResolvedValueOnce([
      { viewId: 'view-existing', directoryName: 'my-repo', state: 'OPEN', releaseDeferred: false },
    ])

    render(<EnvironmentList open={open} />)
    expect(listEnvironmentIdeViews).not.toHaveBeenCalled()

    const trigger = screen.getByRole('button', { name: 'IDE 窗口' })
    fireEvent.click(trigger)

    await waitFor(() => expect(listEnvironmentIdeViews).toHaveBeenCalledWith('env-1', expect.any(AbortSignal)))
    expect(await screen.findByText('my-repo')).toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: '恢复' }))
    expect(open).toHaveBeenCalledWith(
      { kind: 'vscode', environmentId: 'env-1', viewId: 'view-existing' },
      trigger,
    )
    expect(resolveTarget).not.toHaveBeenCalled()
    expect(screen.queryByRole('dialog')).toBeNull()
  })
})
