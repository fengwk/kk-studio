import { Activity } from 'react'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { getLocale, setLocale } from '@/shared/i18n'
import type { MuxStream } from '@/platform/mux'
import { testChatSpaceEnvironment } from '@/test-support/environment-test-fixtures'
import { fromBinary } from '@bufbuild/protobuf'
import { EndToEndOpenSchema } from '@/shared/api/generated/control_pb'
import { IdeDataOpenSchema } from '@/shared/api/generated/ide_pb'
import { IdePaneCloseContext } from './ide-pane-close'
import { useIdeWorkspace } from './ide-workspace-context'
import type { IdeViewState } from './ide-view-state'
import { VsCodePaneRenderer } from './VsCodePaneRenderer'

const connectionMock = vi.hoisted(() => {
  let route: 'Idle' | 'Connecting' | 'Relay' | 'P2P' = 'Idle'
  const listeners = new Set<() => void>()
  return {
    openStream: vi.fn(),
    getRoute: () => route,
    subscribe: (listener: () => void) => { listeners.add(listener); return () => { listeners.delete(listener) } },
    setRoute: (next: 'Idle' | 'Connecting' | 'Relay' | 'P2P') => {
      route = next
      for (const listener of listeners) listener()
    },
  }
})
const eventsMock = vi.hoisted(() => ({ openRelayStream: vi.fn(), exchangeP2pOffer: vi.fn() }))

vi.mock('@/platform/mux/daemon-connections', async importOriginal => ({
  ...await importOriginal<typeof import('@/platform/mux/daemon-connections')>(), daemonConnections: connectionMock,
}))
vi.mock('@/platform/app-events', async (importOriginal) => ({
  ...await importOriginal<typeof import('@/platform/app-events')>(),
  useApplicationEvents: () => eventsMock,
}))
vi.mock('./ide-workspace-context', () => ({ useIdeWorkspace: vi.fn() }))
vi.mock('@/features/account/account-context', () => ({ useAccount: () => ({ user: { id: '101' } }) }))
vi.mock('@/features/environment/DaemonUpgradeButton', () => ({
  DaemonUpgradeButton: ({ environmentId }: { environmentId: string }) => <button data-testid="daemon-upgrade">Upgrade {environmentId}</button>,
}))

const ENV_ID = '2701131776000000001'
const VIEW_A = 'c1000000-0000-4000-8000-000000000001'
const VIEW_B = 'c2000000-0000-4000-8000-000000000002'
const DAEMON_ID = 'd1000000-0000-4000-8000-000000000001'
const CLAIM_ID = 'e1000000-0000-4000-8000-000000000001'
const IDE_ORIGIN = `${new URL(window.location.origin).protocol}//ide.example.test:8443`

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
    entryUrl: `${IDE_ORIGIN}/ide/${ENV_ID}/${VIEW_A}/__ide/bootstrap?token=t-1`,
    iframeLoaded: false,
    workbenchReady: false,
    cookieStatus: 'idle',
    ...overrides,
  }
}

function mockWorkspace(
  views: Record<string, IdeViewState>,
  overrides: Partial<ReturnType<typeof useIdeWorkspace>> = {},
) {
  const value: ReturnType<typeof useIdeWorkspace> = {
    environments: [testChatSpaceEnvironment({ id: ENV_ID, name: 'dev-box', ownerId: '101' })],
    sessionStatus: 'ready',
    connectionState: { status: 'ready', reason: null },
    storageUnavailable: false,
    recoveryError: false,
    views,
    ensureTarget: vi.fn(),
    ensureView: vi.fn(),
    releaseFrame: vi.fn(),
    closeEnvironment: vi.fn(async () => ({ ok: true, requiresForceConfirmation: false })),
    changeDirectory: vi.fn(async () => ({ ok: true })),
    handleIframeLoaded: vi.fn(),
    handleIframeError: vi.fn(),
    handleWorkbenchReady: vi.fn(),
    reprobeSession: vi.fn(),
    retryClaim: vi.fn(),
    dismissCloseError: vi.fn(),
    resolveTarget: vi.fn(() => ({ kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_B })),
    ...overrides,
  }
  vi.mocked(useIdeWorkspace).mockReturnValue(value)
  return value
}

class BridgePort extends EventTarget {
  readonly messages: unknown[] = []
  closed = false
  start() {}
  postMessage(message: unknown) { this.messages.push(message) }
  close() { this.closed = true; this.dispatchEvent(new Event('close')) }
}

function bridgeStream() {
  let release!: () => void
  const waiting = new Promise<void>(resolve => { release = resolve })
  const stream = {
    id: 1,
    type: 'ide-data',
    priority: 1,
    accepted: Promise.resolve(new Uint8Array()),
    write: vi.fn(async () => {}),
    closeWrite: vi.fn(async () => {}),
    reset: vi.fn(() => release()),
    async *[Symbol.asyncIterator]() { await waiting; yield new Uint8Array() },
  } satisfies MuxStream
  return stream
}

describe('VsCodePaneRenderer', () => {
  it('opens ide-data with the application events manager and closes the old-route stream on route change', async () => {
    connectionMock.setRoute('Relay')
    const stream = bridgeStream()
    connectionMock.openStream.mockResolvedValueOnce({ stream, route: 'Relay' })
    const view = makeView({ daemonPublicKey: 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ', p2p: null })
    const workspace = mockWorkspace({ [VIEW_A]: view })
    const props = {
      target: { kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_A },
      active: true,
      replace: vi.fn(),
      open: vi.fn(),
      openBeside: vi.fn(),
      onUnsentChange: vi.fn(),
    }
    render(<VsCodePaneRenderer {...props} />)
    const iframe = screen.getByTestId('ide-iframe') as HTMLIFrameElement
    const port = new BridgePort()
    const request = {
      type: 'kk-studio.ide.connect', viewId: VIEW_A, bindingEpoch: '7',
      reconnectionToken: 'aabbccdd-0123-4567-89ab-0123456789ab', reconnect: true,
    }
    const event = new MessageEvent('message', {
      data: request, source: iframe.contentWindow, origin: IDE_ORIGIN,
    })
    Object.defineProperty(event, 'ports', { value: [port as unknown as MessagePort] })
    window.dispatchEvent(event)

    await waitFor(() => expect(connectionMock.openStream).toHaveBeenCalledOnce())
    expect(connectionMock.openStream).toHaveBeenCalledWith(
      { environmentId: ENV_ID, daemonInstanceId: DAEMON_ID, daemonPublicKey: 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ', p2p: null },
      'ide-data', expect.any(Uint8Array), 1, expect.any(AbortSignal), eventsMock,
    )
    const open = fromBinary(EndToEndOpenSchema, connectionMock.openStream.mock.calls[0]![2] as Uint8Array)
    expect(open.reference).toBe(VIEW_A)
    expect(open.bindingEpoch).toBe(7n)
    expect(fromBinary(IdeDataOpenSchema, open.params)).toMatchObject({ reconnectionToken: request.reconnectionToken, reconnect: true })
    await waitFor(() => expect(port.messages).toEqual([{ type: 'open' }]))
    act(() => connectionMock.setRoute('P2P'))
    await waitFor(() => expect(stream.reset).toHaveBeenCalledOnce())
    expect(port.messages).toEqual([{ type: 'open' }, { type: 'close' }])
    expect(port.closed).toBe(true)

    const { RegrantRequiredError } = await import('@/platform/mux/daemon-connections')
    connectionMock.openStream.mockRejectedValueOnce(new RegrantRequiredError('Daemon instance changed'))
    const replacement = new MessageEvent('message', {
      data: request, source: iframe.contentWindow, origin: IDE_ORIGIN,
    })
    Object.defineProperty(replacement, 'ports', { value: [new BridgePort()] })
    window.dispatchEvent(replacement)
    await waitFor(() => expect(workspace.retryClaim).toHaveBeenCalledWith(VIEW_A))
  })

  // 意图：验证切后台（Activity hidden）不断开已有 ide-data 流且仍受理重连，仅在隐藏态真正卸载 DOM 时立即回收流。
  it('keeps active ide-data streams alive across Activity hidden/visible and tears them down when removed while hidden', async () => {
    connectionMock.openStream.mockReset()
    connectionMock.setRoute('Relay')
    const stream1 = bridgeStream()
    const stream2 = bridgeStream()
    connectionMock.openStream
      .mockResolvedValueOnce({ stream: stream1, route: 'Relay' })
      .mockResolvedValueOnce({ stream: stream2, route: 'Relay' })
    const view = makeView({ daemonPublicKey: 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ', p2p: null, iframeLoaded: true, workbenchReady: true })
    const viewsRef = { current: { [VIEW_A]: view } as Record<string, IdeViewState> }
    mockWorkspace({ [VIEW_A]: view }, { viewsRef })
    const props = {
      target: { kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_A },
      active: true,
      replace: vi.fn(),
      open: vi.fn(),
      openBeside: vi.fn(),
      onUnsentChange: vi.fn(),
    }
    const dispatchConnect = (iframe: HTMLIFrameElement, token: string) => {
      const port = new BridgePort()
      const event = new MessageEvent('message', {
        data: {
          type: 'kk-studio.ide.connect', viewId: VIEW_A, bindingEpoch: '7',
          reconnectionToken: token, reconnect: false,
        },
        source: iframe.contentWindow,
        origin: IDE_ORIGIN,
      })
      Object.defineProperty(event, 'ports', { value: [port as unknown as MessagePort] })
      window.dispatchEvent(event)
      return port
    }

    const { rerender } = render(<Activity mode="visible"><VsCodePaneRenderer {...props} /></Activity>)
    const iframe = screen.getByTestId('ide-iframe') as HTMLIFrameElement
    const port1 = dispatchConnect(iframe, '11111111-0123-4567-89ab-0123456789ab')
    await waitFor(() => expect(port1.messages).toEqual([{ type: 'open' }]))

    // 切后台进入 Activity hidden：活跃流不能被关闭，且新的重连握手仍能受理。
    rerender(<Activity mode="hidden"><VsCodePaneRenderer {...props} /></Activity>)
    expect(stream1.reset).not.toHaveBeenCalled()
    expect(port1.closed).toBe(false)

    const port2 = dispatchConnect(iframe, '22222222-0123-4567-89ab-0123456789ab')
    await waitFor(() => expect(port2.messages).toEqual([{ type: 'open' }]))
    expect(connectionMock.openStream).toHaveBeenCalledTimes(2)

    // 切回前台 Activity visible：两条流持续存活，无多余重启。
    rerender(<Activity mode="visible"><VsCodePaneRenderer {...props} /></Activity>)
    expect(stream1.reset).not.toHaveBeenCalled()
    expect(stream2.reset).not.toHaveBeenCalled()
    expect(port1.closed).toBe(false)
    expect(port2.closed).toBe(false)

    // 隐藏态下 DOM 真正移除（如权限被撤销或窗格删除）：所有活跃流立即关闭。
    rerender(<Activity mode="hidden"><VsCodePaneRenderer {...props} /></Activity>)
    rerender(<Activity mode="hidden">{null}</Activity>)
    await waitFor(() => {
      expect(stream1.reset).toHaveBeenCalledOnce()
      expect(stream2.reset).toHaveBeenCalledOnce()
    })
    expect(port1.closed).toBe(true)
    expect(port2.closed).toBe(true)
  })

  // 意图：验证 p2p 配置对象引用变化但 stunUrls 相同时不重启桥；进入 reconciling 时立刻断流并对 bound iframe 快速回 error。
  it('does not restart the bridge on identical p2p stunUrls and fast-fails bound iframe connects while reconciling', async () => {
    connectionMock.openStream.mockReset()
    connectionMock.setRoute('Relay')
    const stream = bridgeStream()
    connectionMock.openStream.mockResolvedValueOnce({ stream, route: 'Relay' })
    const initialView = makeView({
      daemonPublicKey: 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ',
      p2p: { stunUrls: ['stun:a.example:3478'] },
      iframeLoaded: true,
      workbenchReady: true,
    })
    const viewsRef = { current: { [VIEW_A]: initialView } as Record<string, IdeViewState> }
    mockWorkspace({ [VIEW_A]: initialView }, { viewsRef })
    const props = {
      target: { kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_A },
      active: true,
      replace: vi.fn(),
      open: vi.fn(),
      openBeside: vi.fn(),
      onUnsentChange: vi.fn(),
    }

    const { rerender } = render(<VsCodePaneRenderer {...props} />)
    const iframe = screen.getByTestId('ide-iframe') as HTMLIFrameElement
    const port1 = new BridgePort()
    const connectEvent = (origin: string, token: string, port: BridgePort) => {
      const event = new MessageEvent('message', {
        data: {
          type: 'kk-studio.ide.connect', viewId: VIEW_A, bindingEpoch: '7',
          reconnectionToken: token, reconnect: true,
        },
        source: iframe.contentWindow,
        origin,
      })
      Object.defineProperty(event, 'ports', { value: [port as unknown as MessagePort] })
      window.dispatchEvent(event)
    }
    connectEvent(IDE_ORIGIN, '33333333-0123-4567-89ab-0123456789ab', port1)
    await waitFor(() => expect(port1.messages).toEqual([{ type: 'open' }]))

    // 新的 p2p 对象引用但 stunUrls 值一致 -> 不应断开已有流。
    const sameP2pView = { ...initialView, p2p: { stunUrls: ['stun:a.example:3478'] } }
    viewsRef.current = { [VIEW_A]: sameP2pView }
    mockWorkspace({ [VIEW_A]: sameP2pView }, { viewsRef })
    rerender(<VsCodePaneRenderer {...props} />)
    expect(stream.reset).not.toHaveBeenCalled()
    expect(port1.closed).toBe(false)

    // 进入 reconciling（iframe 仍挂载）：已有流必须立即关闭，bound iframe 重连立即收到 error，伪造源静默忽略。
    const reconcilingView: IdeViewState = { ...sameP2pView, status: 'reconciling' }
    viewsRef.current = { [VIEW_A]: reconcilingView }
    mockWorkspace({ [VIEW_A]: reconcilingView }, { viewsRef })
    rerender(<VsCodePaneRenderer {...props} />)
    await waitFor(() => expect(stream.reset).toHaveBeenCalledOnce())
    expect(port1.messages).toEqual([{ type: 'open' }, { type: 'close' }])

    const retryPort = new BridgePort()
    connectEvent(IDE_ORIGIN, '44444444-0123-4567-89ab-0123456789ab', retryPort)
    expect(retryPort.messages).toEqual([{ type: 'error' }])
    expect(retryPort.closed).toBe(true)

    const spoofedPort = new BridgePort()
    connectEvent('https://evil.example', '55555555-0123-4567-89ab-0123456789ab', spoofedPort)
    expect(spoofedPort.messages).toEqual([])
    expect(spoofedPort.closed).toBe(false)
    expect(connectionMock.openStream).toHaveBeenCalledTimes(1)
  })


  it('shows the owner upgrade banner and does not open a claim when IDE capability is disabled', async () => {
    const originalLocale = getLocale()
    const ide = mockWorkspace({}, {
      environments: [testChatSpaceEnvironment({ id: ENV_ID, name: 'dev-box', ownerId: '101', capabilities: [{ name: 'ide', enabled: false }] })],
    })
    const props = {
      target: { kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_A },
      active: true,
      replace: vi.fn(),
      open: vi.fn(),
      openBeside: vi.fn(),
      onUnsentChange: vi.fn(),
    }

    try {
      act(() => setLocale('en-US'))
      const { rerender } = render(<VsCodePaneRenderer {...props} />)
      expect(await screen.findByTestId('ide-capability-disabled')).toHaveTextContent(
        'This Daemon does not support the IDE. Upgrade it to open this workspace.',
      )
      expect(screen.getByTestId('daemon-upgrade')).toHaveTextContent(`Upgrade ${ENV_ID}`)
      expect(screen.queryByTestId('ide-iframe')).not.toBeInTheDocument()
      await act(async () => { await Promise.resolve() })
      expect(ide.ensureTarget).not.toHaveBeenCalled()

      act(() => setLocale('zh-CN'))
      rerender(<VsCodePaneRenderer {...props} />)
      expect(screen.getByTestId('ide-capability-disabled')).toHaveTextContent('此 Daemon 不支持 IDE，请升级后再打开工作区。')
      expect(ide.ensureTarget).not.toHaveBeenCalled()
    } finally {
      act(() => setLocale(originalLocale))
    }
  })

  it('asks a shared Environment owner to upgrade without an action and does not open a claim', async () => {
    const originalLocale = getLocale()
    const ide = mockWorkspace({}, {
      environments: [testChatSpaceEnvironment({ id: ENV_ID, name: 'shared-box', ownerId: 'u-owner', capabilities: [{ name: 'ide', enabled: false }] })],
    })
    const props = {
      target: { kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_A },
      active: true,
      replace: vi.fn(),
      open: vi.fn(),
      openBeside: vi.fn(),
      onUnsentChange: vi.fn(),
    }

    try {
      act(() => setLocale('en-US'))
      const { rerender } = render(<VsCodePaneRenderer {...props} />)
      expect(await screen.findByTestId('ide-capability-disabled')).toHaveTextContent(
        "This Environment's Daemon does not support the IDE. Ask the Environment owner to upgrade it.",
      )
      expect(screen.queryByTestId('daemon-upgrade')).not.toBeInTheDocument()
      expect(screen.queryByTestId('ide-retry-claim-btn')).not.toBeInTheDocument()
      expect(screen.queryByTestId('ide-iframe')).not.toBeInTheDocument()

      act(() => setLocale('zh-CN'))
      rerender(<VsCodePaneRenderer {...props} />)
      expect(screen.getByTestId('ide-capability-disabled')).toHaveTextContent('此环境的 Daemon 不支持 IDE，请联系环境所有者升级。')
      expect(ide.ensureTarget).not.toHaveBeenCalled()
    } finally {
      act(() => setLocale(originalLocale))
    }
  })

  it('treats an empty READY capability manifest as unknown and opens normally', async () => {
    const ide = mockWorkspace({})
    const props = {
      target: { kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_A },
      active: true,
      replace: vi.fn(),
      open: vi.fn(),
      openBeside: vi.fn(),
      onUnsentChange: vi.fn(),
    }

    render(<VsCodePaneRenderer {...props} />)
    await waitFor(() => expect(ide.ensureTarget).toHaveBeenCalledWith(props.target))
    expect(screen.queryByTestId('ide-capability-disabled')).not.toBeInTheDocument()
  })

  it('shows the secure-context hint only for insecure origins in both locales', () => {
    const secureContextDescriptor = Object.getOwnPropertyDescriptor(window, 'isSecureContext')
    const originalLocale = getLocale()
    mockWorkspace({ [VIEW_A]: makeView() })
    const props = {
      target: { kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_A },
      active: true,
      replace: vi.fn(),
      open: vi.fn(),
      openBeside: vi.fn(),
      onUnsentChange: vi.fn(),
    }

    try {
      Object.defineProperty(window, 'isSecureContext', { configurable: true, value: false })
      act(() => setLocale('en-US'))
      const { rerender } = render(<VsCodePaneRenderer {...props} />)
      expect(screen.getByTestId('ide-insecure-context-hint')).toHaveTextContent(
        'Webview features need trusted HTTPS or localhost; core editing is not affected.',
      )
      expect(screen.getByTestId('ide-iframe')).toBeInTheDocument()

      act(() => setLocale('zh-CN'))
      expect(screen.getByTestId('ide-insecure-context-hint')).toHaveTextContent(
        'Webview 功能需要可信 HTTPS 或 localhost；核心编辑不受影响。',
      )

      Object.defineProperty(window, 'isSecureContext', { configurable: true, value: true })
      rerender(<VsCodePaneRenderer {...props} />)
      expect(screen.queryByTestId('ide-insecure-context-hint')).not.toBeInTheDocument()

      Reflect.deleteProperty(window, 'isSecureContext')
      rerender(<VsCodePaneRenderer {...props} />)
      expect(screen.queryByTestId('ide-insecure-context-hint')).not.toBeInTheDocument()
    } finally {
      act(() => setLocale(originalLocale))
      if (secureContextDescriptor == null) {
        Reflect.deleteProperty(window, 'isSecureContext')
      } else {
        Object.defineProperty(window, 'isSecureContext', secureContextDescriptor)
      }
    }
  })

  it.each([
    [
      'IDE_ORIGIN_UNAVAILABLE',
      'The IDE address is not configured for this Studio. Contact your administrator.',
      '此 Studio 尚未配置 IDE 地址，请联系管理员',
    ],
    [
      'storageUnavailable',
      'Browser storage is unavailable; IDE recovery and last-used state will not persist.',
      '浏览器存储不可用，IDE 恢复信息与最近使用状态将不会保留。',
    ],
    [
      'CLAIM_CONFLICT',
      'Failed to open workspace IDE',
      '打开工作区 IDE 失败',
    ],
  ])('localizes the IDE claim failure %s in both locales', (code, english, chinese) => {
    const originalLocale = getLocale()
    const props = {
      target: { kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_A },
      active: true,
      replace: vi.fn(),
      open: vi.fn(),
      openBeside: vi.fn(),
      onUnsentChange: vi.fn(),
    }
    mockWorkspace({
      [VIEW_A]: makeView({ status: 'error', errorMessage: code }),
    }, { storageUnavailable: code === 'storageUnavailable' })

    try {
      act(() => setLocale('en-US'))
      const { rerender } = render(<VsCodePaneRenderer {...props} />)
      expect(screen.getByTestId('ide-error-banner')).toHaveTextContent(english)
      expect(screen.getByTestId('ide-error-banner')).not.toHaveTextContent(code)
      expect(screen.queryByTestId('ide-storage-unavailable')).not.toBeInTheDocument()

      act(() => setLocale('zh-CN'))
      rerender(<VsCodePaneRenderer {...props} />)
      expect(screen.getByTestId('ide-error-banner')).toHaveTextContent(chinese)
    } finally {
      act(() => setLocale(originalLocale))
    }
  })

  // 意图：区分 T3（document load）与 T4（workbench-ready），在 T4 到达前保留加载遮罩并隐藏 iframe。
  it('keeps iframe hidden after T3 load and reveals it only upon exact T4 workbench-ready message', async () => {
    const ide = mockWorkspace({ [VIEW_A]: makeView({ iframeLoaded: false, workbenchReady: false }) })
    const props = {
      target: { kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_A },
      active: true,
      replace: vi.fn(),
      open: vi.fn(),
      openBeside: vi.fn(),
      onUnsentChange: vi.fn(),
    }

    const { container, rerender } = render(<VsCodePaneRenderer {...props} />)
    const workbench = container.querySelector('.vscode-workbench')!
    const iframe = screen.getByTestId('ide-iframe') as HTMLIFrameElement
    const loading = container.querySelector('.vscode-loading')!

    expect(workbench).toHaveAttribute('data-ide-stage', 'document-loading')
    expect(iframe).toHaveAttribute('src', makeView().entryUrl)
    expect(iframe).toHaveAttribute('sandbox', 'allow-scripts allow-same-origin allow-forms allow-popups allow-downloads allow-modals')
    expect(iframe).not.toHaveAttribute('data-loaded')
    expect(iframe).not.toHaveAttribute('data-ready')
    expect(workbench.children[0]).toBe(iframe)
    expect(workbench.children[1]).toBe(loading)

    fireEvent.load(iframe)
    expect(ide.handleIframeLoaded).toHaveBeenCalledWith(VIEW_A, makeView().entryUrl)
    expect(ide.handleWorkbenchReady).not.toHaveBeenCalled()

    // T3 arrived -> still behind loading overlay, NOT ready
    const t3Ide = mockWorkspace({ [VIEW_A]: makeView({ iframeLoaded: true, workbenchReady: false }) })
    rerender(<VsCodePaneRenderer {...props} />)
    expect(workbench).toHaveAttribute('data-ide-stage', 'workbench-loading')
    expect(screen.getByTestId('ide-iframe')).toHaveAttribute('data-loaded', 'true')
    expect(screen.getByTestId('ide-iframe')).not.toHaveAttribute('data-ready')
    expect(container.querySelector('.vscode-loading')).not.toBeNull()

    const fakeSource = {} as Window
    Object.defineProperty(iframe, 'contentWindow', { configurable: true, value: fakeSource })
    const otherFrame = document.createElement('iframe')
    document.body.append(otherFrame)
    const otherFrameSource = otherFrame.contentWindow!

    await act(async () => {
      // Wrong origin -> rejected
      window.dispatchEvent(new MessageEvent('message', {
        origin: window.location.origin,
        source: fakeSource,
        data: { type: 'kk-studio.ide.workbench-ready', viewId: VIEW_A, bindingEpoch: '7' },
      }))
      // Wrong source -> rejected
      window.dispatchEvent(new MessageEvent('message', {
        origin: IDE_ORIGIN,
        source: otherFrameSource,
        data: { type: 'kk-studio.ide.workbench-ready', viewId: VIEW_A, bindingEpoch: '7' },
      }))
      // Wrong viewId -> rejected
      window.dispatchEvent(new MessageEvent('message', {
        origin: IDE_ORIGIN,
        source: fakeSource,
        data: { type: 'kk-studio.ide.workbench-ready', viewId: VIEW_B, bindingEpoch: '7' },
      }))
      // Wrong epoch -> rejected
      window.dispatchEvent(new MessageEvent('message', {
        origin: IDE_ORIGIN,
        source: fakeSource,
        data: { type: 'kk-studio.ide.workbench-ready', viewId: VIEW_A, bindingEpoch: '6' },
      }))
      // Extra property -> rejected
      window.dispatchEvent(new MessageEvent('message', {
        origin: IDE_ORIGIN,
        source: fakeSource,
        data: { type: 'kk-studio.ide.workbench-ready', viewId: VIEW_A, bindingEpoch: '7', extra: true },
      }))
    })
    expect(t3Ide.handleWorkbenchReady).not.toHaveBeenCalled()
    otherFrame.remove()

    await act(async () => {
      window.dispatchEvent(new MessageEvent('message', {
        origin: IDE_ORIGIN,
        source: fakeSource,
        data: { type: 'kk-studio.ide.workbench-ready', viewId: VIEW_A, bindingEpoch: '7' },
      }))
    })
    expect(t3Ide.handleWorkbenchReady).toHaveBeenCalledWith(VIEW_A, makeView().entryUrl, '7')

    mockWorkspace({ [VIEW_A]: makeView({ iframeLoaded: true, workbenchReady: true }) })
    rerender(<VsCodePaneRenderer {...props} />)
    expect(workbench).toHaveAttribute('data-ide-stage', 'ready')
    expect(screen.getByTestId('ide-iframe')).toHaveAttribute('data-ready', 'true')
    expect(container.querySelector('.vscode-loading')).toBeNull()
  })

  // A pending claim masks but doesn't remove the frame; a hidden Activity still releases a deleted pane.
  it('retains the same inert frame while reconciling and releases it on actual pane removal while hidden', async () => {
    const view = makeView({ iframeLoaded: true, workbenchReady: true })
    const ide = mockWorkspace({ [VIEW_A]: view })
    const pane = () => <VsCodePaneRenderer target={{ kind: 'vscode', environmentId: ENV_ID, viewId: VIEW_A }}
      active replace={vi.fn()} open={vi.fn()} openBeside={vi.fn()} onUnsentChange={vi.fn()} />
    const { rerender } = render(<Activity mode="visible">{pane()}</Activity>)
    const iframe = screen.getByTestId('ide-iframe')
    expect(iframe).not.toHaveAttribute('inert')

    mockWorkspace({ [VIEW_A]: { ...view, status: 'reconciling' } }, { releaseFrame: ide.releaseFrame })
    rerender(<Activity mode="visible">{pane()}</Activity>)
    expect(screen.getByTestId('ide-iframe')).toBe(iframe)
    expect(iframe).toHaveAttribute('inert')
    expect(iframe).not.toHaveAttribute('data-ready')

    rerender(<Activity mode="hidden">{pane()}</Activity>)
    expect(screen.getByTestId('ide-iframe')).toBe(iframe)
    expect(ide.releaseFrame).not.toHaveBeenCalled()
    rerender(<Activity mode="hidden">{null}</Activity>)
    await waitFor(() => expect(ide.releaseFrame).toHaveBeenCalledExactlyOnceWith(VIEW_A))
    expect(iframe).not.toBeInTheDocument()
  })

  it('replaces a detached binding with a fresh view only on explicit open', async () => {
    const ide = mockWorkspace({ [VIEW_A]: makeView({ status: 'detached', entryUrl: undefined }) })
    const replace = vi.fn()
    const target = { kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_A }
    render(<VsCodePaneRenderer target={target} active replace={replace} open={vi.fn()} openBeside={vi.fn()} onUnsentChange={vi.fn()} />)
    await waitFor(() => expect(ide.ensureTarget).toHaveBeenCalledWith(target))
    expect(screen.queryByTestId('ide-iframe')).not.toBeInTheDocument()
    expect(ide.resolveTarget).not.toHaveBeenCalled()
    expect(replace).not.toHaveBeenCalled()
    fireEvent.click(screen.getByTestId('ide-open-new-view-btn'))
    expect(ide.resolveTarget).toHaveBeenCalledWith(ENV_ID, undefined)
    expect(replace).toHaveBeenCalledWith({ ...target, viewId: VIEW_B })
    expect(ide.retryClaim).not.toHaveBeenCalled()
  })

  it('stops spinner on T4 timeout or cookie expiry and allows explicit re-entry without remounting', () => {
    const ide = mockWorkspace({
      [VIEW_A]: makeView({ iframeLoaded: true, workbenchReady: false, workbenchError: 'workbench-timeout' }),
    })
    const props = {
      target: { kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_A },
      active: true,
      replace: vi.fn(),
      open: vi.fn(),
      openBeside: vi.fn(),
      onUnsentChange: vi.fn(),
    }

    const { rerender } = render(<VsCodePaneRenderer {...props} />)
    expect(screen.getByTestId('ide-workbench-error')).toBeVisible()
    fireEvent.click(screen.getByTestId('ide-workbench-retry-btn'))
    expect(ide.retryClaim).toHaveBeenCalledWith(VIEW_A)

    const readyWithExpiredCookie = mockWorkspace({
      [VIEW_A]: makeView({ iframeLoaded: true, workbenchReady: true, cookieStatus: 'expired' }),
    })
    rerender(<VsCodePaneRenderer {...props} />)
    expect(screen.getByTestId('ide-cookie-expired')).toBeVisible()
    fireEvent.click(screen.getByTestId('ide-reenter-btn'))
    expect(readyWithExpiredCookie.retryClaim).toHaveBeenCalledWith(VIEW_A)

    // The event node can recover from a 503 without changing Environment status.
    // Both session failures allow retrying the probe without rebinding the live iframe.
    const iframe = screen.getByTestId('ide-iframe')
    for (const status of ['unavailable', 'probe-error'] as const) {
      const ideWithSessionFailure = mockWorkspace({
        [VIEW_A]: makeView({ iframeLoaded: true, workbenchReady: true, cookieStatus: status }),
      })
      rerender(<VsCodePaneRenderer {...props} />)
      expect(screen.getByTestId(`ide-cookie-${status}`)).toBeVisible()
      fireEvent.click(screen.getByTestId('ide-reprobe-session-btn'))
      expect(ideWithSessionFailure.reprobeSession).toHaveBeenCalledWith(VIEW_A)
      expect(ideWithSessionFailure.retryClaim).not.toHaveBeenCalled()
      expect(screen.getByTestId('ide-iframe')).toBe(iframe)
    }

    const revoked = mockWorkspace({
      [VIEW_A]: makeView({
        status: 'error',
        entryUrl: undefined,
        iframeLoaded: false,
        workbenchReady: false,
        errorMessage: 'ENVIRONMENT_ACCESS_REVOKED',
      }),
    })
    rerender(<VsCodePaneRenderer {...props} />)
    expect(screen.queryByTestId('ide-iframe')).not.toBeInTheDocument()
    expect(screen.getByTestId('ide-error-banner')).toHaveTextContent(
      '此 IDE 视图的访问权限已撤销，请在权限恢复后重试。',
    )
    expect(revoked.retryClaim).not.toHaveBeenCalled()

    const preReadyWithProbeError = mockWorkspace({
      [VIEW_A]: makeView({ iframeLoaded: true, workbenchReady: false, cookieStatus: 'probe-error' }),
    })
    rerender(<VsCodePaneRenderer {...props} />)
    expect(screen.getByTestId('ide-workbench-error')).toBeVisible()
    fireEvent.click(screen.getByTestId('ide-workbench-retry-btn'))
    expect(preReadyWithProbeError.reprobeSession).toHaveBeenCalledWith(VIEW_A)
    expect(preReadyWithProbeError.retryClaim).not.toHaveBeenCalled()

    const resolveTarget = vi.fn(() => ({ kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_B }))
    const replace = vi.fn()
    mockWorkspace({
      [VIEW_A]: makeView({ status: 'waiting-release', entryUrl: undefined, directory: '/srv/existing' }),
    }, { resolveTarget })
    rerender(<VsCodePaneRenderer {...props} replace={replace} />)
    expect(screen.getByTestId('ide-waiting-release')).toHaveTextContent('等待上一窗口释放此视图。')
    expect(screen.getByTestId('ide-open-new-view-btn')).toHaveTextContent('新开视图')
    fireEvent.click(screen.getByTestId('ide-open-new-view-btn'))
    expect(resolveTarget).toHaveBeenCalledWith(ENV_ID, '/srv/existing')
    expect(replace).toHaveBeenCalledWith({ kind: 'vscode', environmentId: ENV_ID, viewId: VIEW_B })

  })

  // 意图：验证窗格标题按环境名与目录 basename 汇报，目录变更实时更新，切换 viewId 时清理旧标题数据。
  it('reports pane title with optional basename and clears stale title when viewId changes', () => {
    const onTitleChange = vi.fn()
    const baseProps = {
      active: true,
      replace: vi.fn(),
      open: vi.fn(),
      openBeside: vi.fn(),
      onUnsentChange: vi.fn(),
      onTitleChange,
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

  // 意图：验证 New Window 的 postMessage 校验同源/source/epoch，并通过 open 路径打开。
  it('validates postMessage source/origin/epoch and routes new-window through open instead of openBeside', async () => {
    const open = vi.fn()
    const openBeside = vi.fn()
    const resolveTarget = vi.fn(() => ({ kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_B }))
    const ensureTarget = vi.fn()
    mockWorkspace({ [VIEW_A]: makeView({ iframeLoaded: true, workbenchReady: true }) }, { resolveTarget, ensureTarget })

    render(
      <IdePaneCloseContext.Provider value={{ register: () => () => {}, remove: vi.fn() }}>
        <VsCodePaneRenderer
          target={{ kind: 'vscode', environmentId: ENV_ID, viewId: VIEW_A }}
          active
          replace={vi.fn()}
          open={open}
          openBeside={openBeside}
          onUnsentChange={vi.fn()}
        />
      </IdePaneCloseContext.Provider>,
    )

    const iframe = screen.getByTestId('ide-iframe') as HTMLIFrameElement
    const fakeSource = {} as Window
    Object.defineProperty(iframe, 'contentWindow', { configurable: true, value: fakeSource })
    const otherFrame = document.createElement('iframe')
    document.body.append(otherFrame)
    const otherFrameSource = otherFrame.contentWindow!

    await act(async () => {
      // Wrong origin -> ignored
      window.dispatchEvent(new MessageEvent('message', {
        origin: window.location.origin,
        source: fakeSource,
        data: { type: 'kk-studio.ide.native-action', viewId: VIEW_A, bindingEpoch: '7', action: 'new-window' },
      }))
      // Wrong source -> ignored
      window.dispatchEvent(new MessageEvent('message', {
        origin: IDE_ORIGIN,
        source: otherFrameSource,
        data: { type: 'kk-studio.ide.native-action', viewId: VIEW_A, bindingEpoch: '7', action: 'new-window' },
      }))
      // Wrong epoch -> ignored
      window.dispatchEvent(new MessageEvent('message', {
        origin: IDE_ORIGIN,
        source: fakeSource,
        data: { type: 'kk-studio.ide.native-action', viewId: VIEW_A, bindingEpoch: '6', action: 'new-window' },
      }))
      // Extra property -> ignored
      window.dispatchEvent(new MessageEvent('message', {
        origin: IDE_ORIGIN,
        source: fakeSource,
        data: { type: 'kk-studio.ide.native-action', viewId: VIEW_A, bindingEpoch: '7', action: 'new-window', extra: 1 },
      }))
    })
    otherFrame.remove()
    expect(open).not.toHaveBeenCalled()
    expect(openBeside).not.toHaveBeenCalled()
    await waitFor(() => expect(ensureTarget).toHaveBeenCalledWith({ kind: 'vscode', environmentId: ENV_ID, viewId: VIEW_A }))

    await act(async () => {
      window.dispatchEvent(new MessageEvent('message', {
        origin: IDE_ORIGIN,
        source: fakeSource,
        data: { type: 'kk-studio.ide.native-action', viewId: VIEW_A, bindingEpoch: '7', action: 'new-window' },
      }))
    })
    await waitFor(() => expect(resolveTarget).toHaveBeenCalledWith(ENV_ID))
    expect(open).toHaveBeenCalledWith({ kind: 'vscode', environmentId: ENV_ID, viewId: VIEW_B })
    expect(openBeside).not.toHaveBeenCalled()
  })

  // 意图：隐藏态 Activity 下 useLayoutEffect 不执行，entryUrl/bindingEpoch 经 viewsRef 更新后收到的 workbench-ready 仍须按最新绑定校验并在恢复显示时回调。
  it('applies workbench-ready received while hidden after entryUrl and bindingEpoch update in viewsRef', async () => {
    const initialView = makeView({ bindingEpoch: '7', iframeLoaded: true, workbenchReady: false })
    const viewsRef = { current: { [VIEW_A]: initialView } as Record<string, IdeViewState> }
    const handleWorkbenchReady = vi.fn()
    mockWorkspace({ [VIEW_A]: initialView }, { viewsRef, handleWorkbenchReady })
    const props = {
      target: { kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_A },
      active: true,
      replace: vi.fn(),
      open: vi.fn(),
      openBeside: vi.fn(),
      onUnsentChange: vi.fn(),
    }

    const { rerender } = render(<Activity mode="visible"><VsCodePaneRenderer {...props} /></Activity>)
    rerender(<Activity mode="hidden"><VsCodePaneRenderer {...props} /></Activity>)

    const updatedUrl = `${IDE_ORIGIN}/ide/${ENV_ID}/${VIEW_A}/__ide/bootstrap?token=t-2`
    const updatedView = makeView({
      entryUrl: updatedUrl,
      bindingEpoch: '8',
      iframeLoaded: true,
      workbenchReady: false,
    })
    viewsRef.current = { [VIEW_A]: updatedView }
    mockWorkspace({ [VIEW_A]: updatedView }, { viewsRef, handleWorkbenchReady })
    rerender(<Activity mode="hidden"><VsCodePaneRenderer {...props} /></Activity>)

    const iframe = screen.getByTestId('ide-iframe') as HTMLIFrameElement
    expect(iframe).toHaveAttribute('src', updatedUrl)
    const fakeSource = {} as Window
    Object.defineProperty(iframe, 'contentWindow', { configurable: true, value: fakeSource })

    await act(async () => {
      // Wrong origin must be ignored
      window.dispatchEvent(new MessageEvent('message', {
        origin: window.location.origin,
        source: fakeSource,
        data: { type: 'kk-studio.ide.workbench-ready', viewId: VIEW_A, bindingEpoch: '8' },
      }))
      // Valid signal matching latest viewsRef while hidden
      window.dispatchEvent(new MessageEvent('message', {
        origin: IDE_ORIGIN,
        source: fakeSource,
        data: { type: 'kk-studio.ide.workbench-ready', viewId: VIEW_A, bindingEpoch: '8' },
      }))
      // A subsequent stale-epoch signal must not overwrite the queued deferred ready callback
      window.dispatchEvent(new MessageEvent('message', {
        origin: IDE_ORIGIN,
        source: fakeSource,
        data: { type: 'kk-studio.ide.workbench-ready', viewId: VIEW_A, bindingEpoch: '7' },
      }))
    })
    // Still hidden: deferred until Activity becomes visible again
    expect(handleWorkbenchReady).not.toHaveBeenCalled()

    rerender(<Activity mode="visible"><VsCodePaneRenderer {...props} /></Activity>)
    expect(handleWorkbenchReady).toHaveBeenCalledExactlyOnceWith(VIEW_A, updatedUrl, '8')
  })

  // 意图：隐藏态排队的 workbench-ready 在恢复显示前若视图已进入 closeInFlight 或 reconciling，恢复显示后不得再误触发就绪回调。
  it('drops deferred hidden workbench-ready when binding becomes invalid before reveal', async () => {
    const initialView = makeView({ bindingEpoch: '7', iframeLoaded: true, workbenchReady: false })
    const viewsRef = { current: { [VIEW_A]: initialView } as Record<string, IdeViewState> }
    const handleWorkbenchReady = vi.fn()
    mockWorkspace({ [VIEW_A]: initialView }, { viewsRef, handleWorkbenchReady })
    const props = {
      target: { kind: 'vscode' as const, environmentId: ENV_ID, viewId: VIEW_A },
      active: true,
      replace: vi.fn(),
      open: vi.fn(),
      openBeside: vi.fn(),
      onUnsentChange: vi.fn(),
    }

    const { rerender } = render(<Activity mode="visible"><VsCodePaneRenderer {...props} /></Activity>)
    rerender(<Activity mode="hidden"><VsCodePaneRenderer {...props} /></Activity>)

    const updatedUrl = `${IDE_ORIGIN}/ide/${ENV_ID}/${VIEW_A}/__ide/bootstrap?token=t-3`
    const updatedView = makeView({ entryUrl: updatedUrl, bindingEpoch: '9', iframeLoaded: true, workbenchReady: false })
    viewsRef.current = { [VIEW_A]: updatedView }
    mockWorkspace({ [VIEW_A]: updatedView }, { viewsRef, handleWorkbenchReady })
    rerender(<Activity mode="hidden"><VsCodePaneRenderer {...props} /></Activity>)

    const iframe = screen.getByTestId('ide-iframe') as HTMLIFrameElement
    const fakeSource = {} as Window
    Object.defineProperty(iframe, 'contentWindow', { configurable: true, value: fakeSource })
    await act(async () => {
      window.dispatchEvent(new MessageEvent('message', {
        origin: IDE_ORIGIN,
        source: fakeSource,
        data: { type: 'kk-studio.ide.workbench-ready', viewId: VIEW_A, bindingEpoch: '9' },
      }))
    })

    const closingView = { ...updatedView, closeInFlight: true }
    viewsRef.current = { [VIEW_A]: closingView }
    mockWorkspace({ [VIEW_A]: closingView }, { viewsRef, handleWorkbenchReady })
    rerender(<Activity mode="visible"><VsCodePaneRenderer {...props} /></Activity>)
    expect(handleWorkbenchReady).not.toHaveBeenCalled()
  })
})
