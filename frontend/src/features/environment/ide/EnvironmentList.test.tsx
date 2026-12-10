import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { EnvironmentList } from './EnvironmentList'
import { useIdeWorkspace } from './ide-workspace-context'
import { listEnvironmentIdeViews } from './ide-views-inventory'
import type { ChatSpaceEnvironmentDTO } from '@/shared/api/generated/contracts'

vi.mock('./ide-workspace-context', () => ({ useIdeWorkspace: vi.fn() }))
vi.mock('./ide-views-inventory', async (importOriginal) => {
  const actual = await importOriginal<typeof import('./ide-views-inventory')>()
  return {
    ...actual,
    listEnvironmentIdeViews: vi.fn(),
  }
})

const environment = (overrides: Partial<ChatSpaceEnvironmentDTO> = {}): ChatSpaceEnvironmentDTO => ({
  id: 'env-1', name: 'Dev', status: 'READY', ready: true, ownerId: 'me', sharedInSpace: false, ...overrides,
})

describe('EnvironmentList', () => {
  beforeEach(() => {
    vi.mocked(listEnvironmentIdeViews).mockReset()
  })

  it('opens a resolved independent target when the server says ready even after the client deadline', () => {
    const target = { kind: 'vscode', environmentId: 'env-1', viewId: 'view-1' } as const
    const resolveTarget = vi.fn(() => target)
    vi.mocked(useIdeWorkspace).mockReturnValue({ resolveTarget } as never)
    const open = vi.fn()
    render(<EnvironmentList userId="me" environments={[environment({ statusExpiresAt: 1 })]} open={open}
      transfers={[{ spaceId: 'space', environmentId: 'env-1', route: 'p2p' }, { spaceId: 'space', environmentId: 'other', route: 'relay' }]} />)
    expect(screen.getByText('文件 · P2P 直连')).toBeVisible()
    expect(screen.queryByText('文件 · Studio 转发')).toBeNull()
    expect(screen.queryByText(/文件 · 空闲/)).toBeNull()
    const button = screen.getByRole('button', { name: '在 Dev 打开 VS Code' })
    expect(screen.getByText('IDE · Studio 转发')).toBeVisible()
    fireEvent.click(button)
    expect(resolveTarget).toHaveBeenCalledWith('env-1')
    expect(open).toHaveBeenCalledWith(target, button)
  })

  // 没有文件传输时也标明文件路线尚未建立，不让用户把 IDE 转发误认为文件路线。
  it('labels the file route as idle when no transfer is active', () => {
    render(<EnvironmentList userId="me" environments={[environment()]} open={vi.fn()} transfers={[]} />)
    expect(screen.getByText('文件 · 空闲（传输时显示 P2P 或转发）')).toBeVisible()
    expect(screen.getByText('IDE · Studio 转发')).toBeVisible()
  })

  it('shows a shared warning spinner while the environment is connecting', () => {
    render(<EnvironmentList userId="me" environments={[environment({ status: 'CONNECTING', ready: false })]} open={vi.fn()} />)
    const status = screen.getByRole('img', { name: '连接中' })
    expect(status).toHaveClass('ui-list-row-running')
    expect(status.querySelector('.ui-loading-spinner-icon')).toBeInTheDocument()
  })

  it('does not offer opening when environment is offline', () => {
    render(<EnvironmentList userId="me" environments={[environment({ status: 'OFFLINE', ready: false })]} open={vi.fn()} />)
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

    render(<EnvironmentList userId="me" environments={[environment()]} open={open} />)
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
