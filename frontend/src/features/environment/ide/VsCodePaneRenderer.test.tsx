import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { IdePaneCloseContext } from './ide-pane-close'
import { useIdeWorkspace } from './ide-workspace-context'
import type { IdeViewState } from './ide-view-state'
import { VsCodePaneRenderer } from './VsCodePaneRenderer'

vi.mock('./ide-workspace-context', () => ({ useIdeWorkspace: vi.fn() }))

const ENV_ID = 'a1000000-0000-4000-8000-000000000001'
const VIEW_A = 'c1000000-0000-4000-8000-000000000001'
const VIEW_B = 'c2000000-0000-4000-8000-000000000002'
const DAEMON_ID = 'd1000000-0000-4000-8000-000000000001'
const CLAIM_ID = 'e1000000-0000-4000-8000-000000000001'

function makeView(overrides: Partial<IdeViewState> = {}): IdeViewState {
  return {
    environmentId: ENV_ID,
    viewId: VIEW_A,
    mode: 'create',
    status: 'ready',
    claimId: CLAIM_ID,
    attempt: 1,
    daemonInstanceId: DAEMON_ID,
    bindingEpoch: '7',
    entryUrl: `/ide/${ENV_ID}/${VIEW_A}/__ide/bootstrap?token=t-1`,
    iframeLoaded: false,
    pendingShell: false,
    ...overrides,
  }
}

function mockWorkspace(views: Record<string, IdeViewState>, overrides: Record<string, unknown> = {}) {
  const value = {
    environments: [{ id: ENV_ID, name: 'dev-box', status: 'READY', ready: true, capabilities: [] }],
    sessionStatus: 'ready',
    connectionState: { status: 'connected' },
    storageUnavailable: false,
    recoveryError: false,
    views,
    ensureView: vi.fn(),
    releaseFrame: vi.fn(),
    closeEnvironment: vi.fn(async () => ({ ok: true, requiresForceConfirmation: false })),
    changeDirectory: vi.fn(async () => ({ ok: true })),
    handleIframeLoaded: vi.fn(),
    retryClaim: vi.fn(),
    dismissCloseError: vi.fn(),
    setPendingShell: vi.fn(),
    maybeRunPendingShell: vi.fn(),
    resolveTarget: vi.fn(() => ({ kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_B })),
    canOpenAttachment: vi.fn(() => false),
    openAttachment: vi.fn(async () => {}),
    ...overrides,
  }
  vi.mocked(useIdeWorkspace).mockReturnValue(value as never)
  return value
}

describe('VsCodePaneRenderer', () => {
  // 意图：验证未加载完成的 iframe 隐藏在 loading overlay 之后，并在 onLoad 后标记为已加载。
  it('hides unloaded iframe behind loading overlay and marks it loaded on load event', () => {
    const ide = mockWorkspace({ [VIEW_A]: makeView({ iframeLoaded: false }) })
    const props = {
      space: {} as never,
      target: { kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_A },
      active: true,
      replace: vi.fn(),
      open: vi.fn(),
      openBeside: vi.fn(),
      onUnsentChange: vi.fn(),
      openSpaceSettings: vi.fn(),
    }

    const { container, rerender } = render(<VsCodePaneRenderer {...props} />)
    const workbench = container.querySelector('.vscode-workbench')!
    const iframe = screen.getByTestId('ide-iframe')
    const loading = container.querySelector('.vscode-loading')!

    expect(iframe).not.toHaveAttribute('data-loaded')
    expect(workbench.children[0]).toBe(iframe)
    expect(workbench.children[1]).toBe(loading)

    fireEvent.load(iframe)
    expect(ide.handleIframeLoaded).toHaveBeenCalledWith(VIEW_A, makeView().entryUrl)

    mockWorkspace({ [VIEW_A]: makeView({ iframeLoaded: true }) })
    rerender(<VsCodePaneRenderer {...props} />)
    expect(screen.getByTestId('ide-iframe')).toHaveAttribute('data-loaded', 'true')
    expect(container.querySelector('.vscode-loading')).toBeNull()
  })

  // 意图：验证窗格标题按环境名与目录 basename 汇报，目录变更实时更新，切换 viewId 时清理旧标题数据。
  it('reports pane title with optional basename and clears stale title when viewId changes', () => {
    const onTitleChange = vi.fn()
    const baseProps = {
      space: {} as never,
      active: true,
      replace: vi.fn(),
      open: vi.fn(),
      openBeside: vi.fn(),
      onUnsentChange: vi.fn(),
      onTitleChange,
      openSpaceSettings: vi.fn(),
    }

    mockWorkspace({
      [VIEW_A]: makeView({ viewId: VIEW_A, directory: undefined }),
      [VIEW_B]: makeView({ viewId: VIEW_B, directory: undefined }),
    })
    const { rerender } = render(
      <VsCodePaneRenderer
        {...baseProps}
        target={{ kind: 'vscode', environmentId: ENV_ID, viewId: VIEW_A }}
      />,
    )
    expect(onTitleChange).toHaveBeenLastCalledWith('VS Code · dev-box')

    mockWorkspace({
      [VIEW_A]: makeView({ viewId: VIEW_A, directory: '/home/dev/kk-studio/' }),
      [VIEW_B]: makeView({ viewId: VIEW_B, directory: undefined }),
    })
    rerender(
      <VsCodePaneRenderer
        {...baseProps}
        target={{ kind: 'vscode', environmentId: ENV_ID, viewId: VIEW_A }}
      />,
    )
    expect(onTitleChange).toHaveBeenLastCalledWith('VS Code · dev-box · kk-studio')

    // Switching to VIEW_B clears VIEW_A's stale title and reports VIEW_B's own directory-free title.
    rerender(
      <VsCodePaneRenderer
        {...baseProps}
        target={{ kind: 'vscode', environmentId: ENV_ID, viewId: VIEW_B }}
      />,
    )
    expect(onTitleChange).toHaveBeenCalledWith(undefined)
    expect(onTitleChange).toHaveBeenLastCalledWith('VS Code · dev-box')
  })

  // 意图：验证 New Window 的 postMessage 保留同源/source/epoch 校验，并走统一 open 路径（不再调用 openBeside）。
  it('validates postMessage source/origin/epoch and routes new-window through open instead of openBeside', async () => {
    const open = vi.fn()
    const openBeside = vi.fn()
    const resolveTarget = vi.fn(() => ({ kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_B }))
    mockWorkspace({ [VIEW_A]: makeView({ iframeLoaded: true }) }, { resolveTarget })

    render(
      <IdePaneCloseContext.Provider value={{ register: () => () => {}, remove: vi.fn() }}>
        <VsCodePaneRenderer
          space={{} as never}
          target={{ kind: 'vscode', environmentId: ENV_ID, viewId: VIEW_A }}
          active
          replace={vi.fn()}
          open={open}
          openBeside={openBeside}
          onUnsentChange={vi.fn()}
          openSpaceSettings={vi.fn()}
        />
      </IdePaneCloseContext.Provider>,
    )

    const iframe = screen.getByTestId('ide-iframe') as HTMLIFrameElement
    const fakeSource = {} as Window
    Object.defineProperty(iframe, 'contentWindow', { configurable: true, value: fakeSource })

    await act(async () => {
      // Wrong origin -> ignored
      window.dispatchEvent(new MessageEvent('message', {
        origin: 'https://evil.example',
        source: fakeSource,
        data: { type: 'kk-studio.ide.native-action', viewId: VIEW_A, bindingEpoch: '7', action: 'new-window' },
      }))
      // Wrong source -> ignored
      window.dispatchEvent(new MessageEvent('message', {
        origin: window.location.origin,
        source: window,
        data: { type: 'kk-studio.ide.native-action', viewId: VIEW_A, bindingEpoch: '7', action: 'new-window' },
      }))
      // Wrong epoch -> ignored
      window.dispatchEvent(new MessageEvent('message', {
        origin: window.location.origin,
        source: fakeSource,
        data: { type: 'kk-studio.ide.native-action', viewId: VIEW_A, bindingEpoch: '6', action: 'new-window' },
      }))
      // Extra property -> ignored
      window.dispatchEvent(new MessageEvent('message', {
        origin: window.location.origin,
        source: fakeSource,
        data: { type: 'kk-studio.ide.native-action', viewId: VIEW_A, bindingEpoch: '7', action: 'new-window', extra: 1 },
      }))
    })
    expect(open).not.toHaveBeenCalled()
    expect(openBeside).not.toHaveBeenCalled()

    await act(async () => {
      window.dispatchEvent(new MessageEvent('message', {
        origin: window.location.origin,
        source: fakeSource,
        data: { type: 'kk-studio.ide.native-action', viewId: VIEW_A, bindingEpoch: '7', action: 'new-window' },
      }))
    })
    await waitFor(() => expect(resolveTarget).toHaveBeenCalledWith(ENV_ID))
    expect(open).toHaveBeenCalledWith({ kind: 'vscode', environmentId: ENV_ID, viewId: VIEW_B })
    expect(openBeside).not.toHaveBeenCalled()
  })
})
