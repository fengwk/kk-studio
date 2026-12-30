import { fireEvent, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { EnvironmentList } from './EnvironmentList'
import { useOptionalIdeWorkspace } from './ide-workspace-context'
import type { ChatSpaceEnvironmentDTO } from '@/shared/api/generated/contracts'

const connectionRoutes = vi.hoisted(() => {
  let route: 'Idle' | 'Connecting' | 'Relay' | 'P2P' = 'Idle'
  const listeners = new Set<() => void>()
  return {
    getRoute: () => route,
    setRoute: (next: 'Idle' | 'Connecting' | 'Relay' | 'P2P') => {
      route = next
      for (const listener of listeners) listener()
    },
    subscribe: (listener: () => void) => { listeners.add(listener); return () => { listeners.delete(listener) } },
  }
})

vi.mock('@/platform/mux/daemon-connections', () => ({ daemonConnections: connectionRoutes }))
vi.mock('./ide-workspace-context', () => ({ useOptionalIdeWorkspace: vi.fn() }))

const environment = (overrides: Partial<ChatSpaceEnvironmentDTO> = {}): ChatSpaceEnvironmentDTO => ({
  id: '301', name: 'Dev', status: 'READY', ownerId: '101', sharedInSpace: false, capabilities: [], ...overrides,
})

beforeEach(() => {
  connectionRoutes.setRoute('Idle')
  vi.mocked(useOptionalIdeWorkspace).mockReturnValue(null)
})
afterEach(() => vi.restoreAllMocks())

describe('EnvironmentList', () => {
  it('opens independent targets and passes only the environment in an opener-free browser tab', () => {
    const env = environment({ statusExpiresAt: 1 })
    const target = { kind: 'vscode', environmentId: env.id, viewId: 'a1000000-0000-4000-8000-000000000001' } as const
    const second = { ...target, viewId: 'a1000000-0000-4000-8000-000000000002' } as const
    const resolveTarget = vi.fn().mockReturnValueOnce(target).mockReturnValueOnce(second)
    vi.mocked(useOptionalIdeWorkspace).mockReturnValue({ environments: [env], resolveTarget } as never)
    const open = vi.fn()
    const openWindow = vi.spyOn(window, 'open').mockImplementation(() => null)
    render(<EnvironmentList spaceId="201" userId="101" environments={[env]} open={open} />)
    expect(screen.getByText('连接 · 空闲')).toBeVisible()
    const button = screen.getByRole('button', { name: '在 Dev 打开 VS Code' })
    fireEvent.click(button)
    expect(open).toHaveBeenCalledWith(target, button)
    const beside = screen.getByRole('button', { name: '在新窗格打开' })
    fireEvent.click(beside)
    expect(open).toHaveBeenLastCalledWith(second, beside, 'beside')
    fireEvent.click(screen.getByRole('button', { name: '在新浏览器标签页打开' }))
    expect(openWindow).toHaveBeenCalledWith(`/spaces/201#ide=${env.id}`, '_blank', 'noopener,noreferrer')
    expect(resolveTarget.mock.calls).toEqual([[env.id, undefined], [env.id, undefined]])
    expect(screen.queryByRole('button', { name: 'IDE 窗口' })).toBeNull()
  })

  it('shows and updates the environment connection route', async () => {
    render(<EnvironmentList spaceId="201" userId="101" environments={[environment()]} />)
    expect(screen.getByText('连接 · 空闲')).toBeVisible()
    connectionRoutes.setRoute('Connecting')
    expect(await screen.findByText('连接 · 连接中')).toBeVisible()
    connectionRoutes.setRoute('P2P')
    expect(await screen.findByText('连接 · P2P')).toBeVisible()
  })

  it('shows a shared warning spinner while the environment is connecting', () => {
    render(<EnvironmentList spaceId="201" userId="101" environments={[environment({ status: 'CONNECTING' })]} open={vi.fn()} />)
    const status = screen.getByRole('img', { name: '连接中' })
    expect(status).toHaveClass('ui-list-row-running')
    expect(status.querySelector('.ui-loading-spinner-icon')).toBeInTheDocument()
  })

  it('shows no connection route when the environment is offline', () => {
    render(<EnvironmentList spaceId="201" userId="101" environments={[environment({ status: 'OFFLINE' })]} open={vi.fn()} />)
    expect(screen.queryByRole('button')).toBeNull()
    expect(screen.queryByTestId('environment-connection-route')).toBeNull()
  })
})
