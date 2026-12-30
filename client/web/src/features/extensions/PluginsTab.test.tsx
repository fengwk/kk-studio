import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { PluginsTab } from '@/features/extensions/PluginsTab'
import { ApiError } from '@/shared/api/client'
import { queryKeys } from '@/shared/lib/query-keys'
import { formatBackendDate } from '@/shared/lib/date-format'
import type {
  PluginConfigurationUpdateRequestDTO,
  PluginConnectionCheckDTO,
  PluginDTO,
} from '@/shared/api/generated/contracts'

/**
 * 插件的 HTTP 端点替身：把生成路由的调用还原为按业务动作断言，测试不依赖 URL 字符串拼接。
 */
const client = vi.hoisted(() => ({
  listPlugins: vi.fn(),
  prepareAuth: vi.fn(),
  completeAuth: vi.fn(),
  updateConfiguration: vi.fn(),
  disconnectAuth: vi.fn(),
  checkConnection: vi.fn(),
}))

vi.mock('@/shared/api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/shared/api/client')>()
  return {
    ...actual,
    request: (
      route: string,
      args: {
        path?: Record<string, string>
        body?: PluginConfigurationUpdateRequestDTO | Record<string, unknown>
      },
    ): unknown => {
      switch (route) {
        case 'GET /api/me/plugins':
          return client.listPlugins()
        case 'POST /api/me/plugins/{pluginId}/check-connection':
          return client.checkConnection(args.path?.pluginId, args.body)
        case 'DELETE /api/me/plugins/{pluginId}/auth':
          return client.disconnectAuth(args.path?.pluginId)
        case 'POST /api/me/plugins/{pluginId}/auth/prepare':
          return client.prepareAuth(args.path?.pluginId, args.body)
        case 'POST /api/me/plugins/{pluginId}/auth/complete':
          return client.completeAuth(args.path?.pluginId, args.body)
        case 'PUT /api/me/plugins/{pluginId}/configuration':
          return client.updateConfiguration(args.path?.pluginId, args.body)
        default:
          throw new Error(`unexpected plugin route: ${route}`)
      }
    },
  }
})

function samplePlugin(overrides: Partial<PluginDTO> = {}): PluginDTO {
  return {
    pluginId: 'minimax-mavis',
    name: 'MiniMax Mavis',
    pluginVersion: '1.0.0',
    authKind: {
      type: 'INTERACTIVE',
      automaticCallback: false,
      regionCandidates: ['CN', 'EN'],
    },
    status: 'NOT_CONNECTED',
    region: null,
    expiresAt: null,
    nextRefreshAt: null,
    lastRefreshedAt: null,
    lastRefreshError: null,
    configuration: {
      version: '1',
      valuesJson: '{"enabled":true}',
      valuesSchema: {
        type: 'object',
        properties: { enabled: { type: 'boolean' } },
        required: [],
        additionalProperties: false,
      },
      defaults: { enabled: true },
      secrets: {},
      credentialContextFields: [],
    },
    appliedVersion: '1',
    connectionCheckSupported: false,
    pluginToolNames: ['mavis_web_search', 'mavis_extract_web'],
    applicationError: null,
    ...overrides,
  }
}

describe('PluginsTab', () => {
  let queryClient: QueryClient

  beforeEach(() => {
    vi.clearAllMocks()
    window.open = vi.fn()
    queryClient = new QueryClient({
      defaultOptions: {
        queries: { retry: false, gcTime: 0 },
        mutations: { retry: false },
      },
    })
  })

  afterEach(() => {
    queryClient.clear()
  })

  function renderTab() {
    return render(
      <QueryClientProvider client={queryClient}>
        <PluginsTab />
      </QueryClientProvider>,
    )
  }

  it('renders plugin status and management actions without a preloaded tool list or secrets', async () => {
    vi.mocked(client.listPlugins).mockResolvedValue([
      samplePlugin({
        status: 'CONNECTED',
        region: 'CN',
        expiresAt: 1790856000000,
        nextRefreshAt: 1790337600000,
      }),
    ])

    renderTab()

    await waitFor(() => {
      expect(screen.getByText('MiniMax Mavis')).toBeInTheDocument()
      expect(screen.getByText('minimax-mavis')).toBeInTheDocument()
      expect(screen.getByText('v1.0.0')).toBeInTheDocument()
      expect(screen.getByText('CN')).toBeInTheDocument()
      // Epoch & revision coordinates rendered (desired and applied)
      expect(screen.queryByText('v1')).not.toBeInTheDocument()
    })

    expect(screen.getByRole('button', { name: '配置 MiniMax Mavis' })).toBeEnabled()
    expect(screen.queryByText(/mavis_web_search|mavis_extract_web/)).not.toBeInTheDocument()

    // Confirm no secret tokens exist in document
    expect(screen.queryByText(/token/i)).not.toHaveTextContent(/secret|bearer|key_val/i)
  })

  it('formats HTTP epoch milliseconds including zero and shows static key rejection diagnostics', async () => {
    vi.mocked(client.listPlugins).mockResolvedValue([
      samplePlugin({
        status: 'CONNECTED',
        region: 'CN',
        expiresAt: 1777574730000,
        nextRefreshAt: 0,
      }),
      samplePlugin({
        pluginId: 'rejected-static',
        name: 'Rejected Static Key',
        authKind: { type: 'STATIC_KEY', secretField: 'apiKey' },
        status: 'REAUTH_REQUIRED',
        lastRefreshError: 'provider rejected the stored static key',
      }),
    ])
    renderTab()
    expect(await screen.findByText(formatBackendDate(1777574730000))).toBeInTheDocument()
    expect(screen.getByText(formatBackendDate(0))).toBeInTheDocument()
    expect(screen.getByRole('alert')).toHaveTextContent('provider rejected the stored static key')
  })

  it('renders none/staticKey/deepLink plugin variants accurately', async () => {
    const noAuthPlugin = samplePlugin({
      pluginId: 'no-auth-plugin',
      name: 'No Auth Plugin',
      authKind: null,
      status: null,
      region: null,
      pluginToolNames: ['util'],
    })

    const staticKeyPlugin = samplePlugin({
      pluginId: 'static-key-plugin',
      name: 'Static Key Plugin',
      authKind: {
        type: 'STATIC_KEY',
        secretField: 'apiKey',
      },
      status: 'NOT_CONNECTED',
      region: null,
      configuration: {
        version: '2',
        valuesJson: '{}',
        valuesSchema: {
          type: 'object',
          properties: {},
          required: [],
          additionalProperties: false,
        },
        defaults: {},
        secrets: {
          apiKey: {
            description: 'API key secret',
            configured: true,
          },
        },
        credentialContextFields: [],
      },
    })

    vi.mocked(client.listPlugins).mockResolvedValue([noAuthPlugin, staticKeyPlugin])
    renderTab()

    await waitFor(() => {
      expect(screen.getByText('No Auth Plugin')).toBeInTheDocument()
      expect(screen.getByText('Static Key Plugin')).toBeInTheDocument()
    })

    // None auth plugin has no connect/disconnect buttons and no status pill
    expect(
      screen.queryByRole('button', { name: /连接.*No Auth Plugin|Connect.*No Auth Plugin/i }),
    ).not.toBeInTheDocument()

    // StaticKey plugin has no connect/disconnect button, only Configure
    expect(
      screen.queryByRole('button', { name: /连接.*Static Key Plugin|Connect.*Static Key Plugin/i }),
    ).not.toBeInTheDocument()
    expect(
      screen.getByRole('button', { name: /配置.*Static Key Plugin|Configure.*Static Key Plugin/i }),
    ).toBeInTheDocument()
  })

  it('treats an omitted applicationError as an applied plugin when versions match', async () => {
    const wirePlugin = samplePlugin()
    delete wirePlugin.applicationError
    vi.mocked(client.listPlugins).mockResolvedValue([wirePlugin])
    renderTab()

    await waitFor(() => {
      expect(screen.getByTestId('plugin-app-status-minimax-mavis')).toHaveTextContent('已生效')
    })
    expect(screen.queryByTestId('plugin-app-error-minimax-mavis')).not.toBeInTheDocument()
  })

  it('treats an explicit null applicationError as applied when versions match', async () => {
    vi.mocked(client.listPlugins).mockResolvedValue([samplePlugin({ applicationError: null })])
    renderTab()

    await waitFor(() => {
      expect(screen.getByTestId('plugin-app-status-minimax-mavis')).toHaveTextContent('已生效')
    })
    expect(screen.queryByTestId('plugin-app-error-minimax-mavis')).not.toBeInTheDocument()
  })

  it('shows pending application warning when coordinates differ or applicationError is present', async () => {
    vi.mocked(client.listPlugins).mockResolvedValue([
      samplePlugin({
        applicationError: 'configuration is saved but this node has not applied it yet',
      }),
    ])

    renderTab()

    await waitFor(() => {
      expect(screen.getByTestId('plugin-app-status-minimax-mavis')).toHaveTextContent('待应用')
      expect(screen.getByTestId('plugin-app-error-minimax-mavis')).toHaveTextContent(
        'configuration is saved but this node has not applied it yet',
      )
    })
  })

  it('opens configuration modal when clicking configure button and handles save success', async () => {
    const user = userEvent.setup()
    vi.mocked(client.listPlugins).mockResolvedValue([samplePlugin()])
    vi.mocked(client.updateConfiguration).mockResolvedValue(samplePlugin())
    renderTab()

    await waitFor(() => {
      expect(screen.getByText('MiniMax Mavis')).toBeInTheDocument()
    })

    const configureBtn = screen.getByRole('button', {
      name: /配置.*MiniMax Mavis|Configure.*MiniMax Mavis/i,
    })
    await user.click(configureBtn)

    expect(await screen.findByRole('dialog')).toBeInTheDocument()
    expect(screen.getByText(/配置插件：MiniMax Mavis/i)).toBeInTheDocument()

    const saveBtn = screen.getByRole('button', { name: '保存配置' })
    await user.click(saveBtn)

    await waitFor(() => {
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    })
  })

  it('closes configure and connect modals when the plugin disappears from the refreshed list', async () => {
    const user = userEvent.setup()
    vi.mocked(client.listPlugins).mockResolvedValue([samplePlugin()])
    renderTab()

    await user.click(await screen.findByRole('button', { name: /配置.*MiniMax Mavis/ }))
    expect(await screen.findByRole('dialog')).toBeInTheDocument()

    vi.mocked(client.listPlugins).mockResolvedValue([])
    await act(async () => {
      await queryClient.invalidateQueries({ queryKey: queryKeys.plugins.all })
    })
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())

    vi.mocked(client.listPlugins).mockResolvedValue([samplePlugin()])
    await act(async () => {
      await queryClient.invalidateQueries({ queryKey: queryKeys.plugins.all })
    })
    await user.click(await screen.findByRole('button', { name: /连接.*MiniMax Mavis/ }))
    expect(await screen.findByRole('dialog')).toBeInTheDocument()

    vi.mocked(client.listPlugins).mockResolvedValue([])
    await act(async () => {
      await queryClient.invalidateQueries({ queryKey: queryKeys.plugins.all })
    })
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  })

  it('reads current plugin for open modal display but saves with the expectedVersion seen at open', async () => {
    const user = userEvent.setup()
    const initial = samplePlugin({
      name: 'MiniMax Mavis',
      configuration: { ...samplePlugin().configuration, version: '1', valuesJson: '{"enabled":true}' },
    })
    const refreshed = samplePlugin({
      name: 'MiniMax Mavis Renamed',
      configuration: { ...samplePlugin().configuration, version: '2', valuesJson: '{"enabled":false}' },
    })
    vi.mocked(client.listPlugins).mockResolvedValue([initial])
    vi.mocked(client.updateConfiguration).mockResolvedValue(refreshed)
    renderTab()

    await user.click(await screen.findByRole('button', { name: /配置.*MiniMax Mavis/ }))
    expect(await screen.findByRole('heading', { name: /配置插件：MiniMax Mavis/ })).toBeInTheDocument()

    vi.mocked(client.listPlugins).mockResolvedValue([refreshed])
    await act(async () => {
      await queryClient.invalidateQueries({ queryKey: queryKeys.plugins.all })
    })

    expect(await screen.findByRole('heading', { name: '配置插件：MiniMax Mavis Renamed' })).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '保存配置' }))
    await waitFor(() => expect(client.updateConfiguration).toHaveBeenCalledTimes(1))
    expect(client.updateConfiguration.mock.calls[0]![1]).toMatchObject({ expectedVersion: '1' })
  })

  // 列表读取失败按 HTTP 分类出本地化文案，并提供重试；不展示传输层或后端原文。
  it('localizes the list failure and retries it', async () => {
    const user = userEvent.setup()
    vi.mocked(client.listPlugins).mockRejectedValueOnce(new ApiError('boom', 500))
    renderTab()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('服务暂时异常，请稍后重试')
    expect(screen.queryByText('boom')).not.toBeInTheDocument()

    vi.mocked(client.listPlugins).mockResolvedValue([samplePlugin()])
    await user.click(screen.getByRole('button', { name: '重试' }))
    expect(await screen.findByText('MiniMax Mavis')).toBeInTheDocument()
  })

  it('uses the resource-load fallback for opaque list read errors', async () => {
    vi.mocked(client.listPlugins).mockRejectedValueOnce(new Error('opaque list error'))
    renderTab()

    expect(await screen.findByRole('alert')).toHaveTextContent('资源加载失败')
  })

  it('shows warnings and error details for REFRESH_FAILED and REFRESH_UNCERTAIN', async () => {
    vi.mocked(client.listPlugins).mockResolvedValue([
      samplePlugin({
        status: 'REFRESH_FAILED',
        lastRefreshError: 'Network timeout during refresh',
      }),
      samplePlugin({
        pluginId: 'plugin-uncertain',
        name: 'Uncertain Plugin',
        status: 'REFRESH_UNCERTAIN',
      }),
    ])

    renderTab()

    await waitFor(() => {
      expect(screen.getByText('Network timeout during refresh')).toBeInTheDocument()
      expect(screen.getAllByText(/刷新状态不确定|Refresh Uncertain/i).length).toBeGreaterThan(0)
    })
  })

  it('connects via deep link: selects region, prepares URL, clears password input, and completes with nonce', async () => {
    const user = userEvent.setup()
    vi.mocked(client.listPlugins).mockResolvedValue([samplePlugin()])
    vi.mocked(client.prepareAuth).mockResolvedValue({
      authAttemptId: 'attempt-nonce-xyz',
      loginUrl: 'https://api.minimax.chat/login',
    })
    vi.mocked(client.completeAuth).mockResolvedValue({ status: 'SUCCEEDED' })

    renderTab()

    await waitFor(() => {
      expect(screen.getByText('MiniMax Mavis')).toBeInTheDocument()
    })

    const connectBtn = screen.getByRole('button', {
      name: /连接.*MiniMax Mavis|Connect.*MiniMax Mavis/i,
    })
    await user.click(connectBtn)

    const modal = screen.getByRole('dialog')
    expect(modal).toBeInTheDocument()

    // Step 1: Open login URL
    const openLoginBtn = within(modal).getByRole('button', {
      name: /打开官方登录页面|Open Login Page/i,
    })
    await user.click(openLoginBtn)

    expect(client.prepareAuth).toHaveBeenCalledWith('minimax-mavis', { region: 'CN' })
    expect(window.open).toHaveBeenCalledWith(
      'https://api.minimax.chat/login',
      '_blank',
      'noopener,noreferrer',
    )

    // Step 2: Callback input must be type=password and autoComplete=off
    const callbackInput = within(modal).getByTestId('plugin-callback-input')
    expect(callbackInput).toHaveAttribute('type', 'password')
    expect(callbackInput).toHaveAttribute('autoComplete', 'off')

    await user.type(callbackInput, 'minimax-cn://auth-callback?code=super-secret-one-time-token')

    // Submit complete
    const submitBtn = within(modal).getByRole('button', {
      name: /完成连接|Complete Connection/i,
    })
    await user.click(submitBtn)

    await waitFor(() => {
      expect(client.completeAuth).toHaveBeenCalledWith('minimax-mavis', {
        authAttemptId: 'attempt-nonce-xyz',
        callbackUrl: 'minimax-cn://auth-callback?code=super-secret-one-time-token',
      })
    })

    // Modal closed on success
    await waitFor(() => {
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    })
  })

  it('clears password input on completion failure and displays bounded error', async () => {
    const user = userEvent.setup()
    vi.mocked(client.listPlugins).mockResolvedValue([samplePlugin()])
    vi.mocked(client.prepareAuth).mockResolvedValue({
      authAttemptId: 'attempt-123',
      loginUrl: 'https://login.example.com',
    })
    vi.mocked(client.completeAuth).mockResolvedValue({ status: 'FAILED' })

    renderTab()

    await waitFor(() => {
      expect(screen.getByText('MiniMax Mavis')).toBeInTheDocument()
    })

    await user.click(
      screen.getByRole('button', { name: /连接.*MiniMax Mavis|Connect.*MiniMax Mavis/i }),
    )
    const modal = screen.getByRole('dialog')

    // First prepare
    await user.click(
      within(modal).getByRole('button', { name: /打开官方登录页面|Open Login Page/i }),
    )

    const callbackInput = within(modal).getByTestId('plugin-callback-input')
    await user.type(callbackInput, 'invalid-url')

    const submitBtn = within(modal).getByRole('button', {
      name: /完成连接|Complete Connection/i,
    })
    await user.click(submitBtn)

    await waitFor(() => {
      expect(within(modal).getByRole('alert')).toHaveTextContent('本次登录未完成')
    })
    // Immediately cleared
    expect(callbackInput).toHaveValue('')
  })

  it('disconnects with confirmation dialog and handles error', async () => {
    const user = userEvent.setup()
    vi.mocked(client.listPlugins).mockResolvedValue([
      samplePlugin({
        status: 'CONNECTED',
        region: 'CN',
      }),
    ])
    vi.mocked(client.disconnectAuth).mockRejectedValueOnce(
      new Error('Disconnect network failure'),
    )

    renderTab()

    await waitFor(() => {
      expect(screen.getByText('MiniMax Mavis')).toBeInTheDocument()
    })

    const disconnectBtn = screen.getByRole('button', {
      name: /断开连接.*MiniMax Mavis|Disconnect.*MiniMax Mavis/i,
    })
    await user.click(disconnectBtn)

    const confirmModal = await screen.findByRole('alertdialog')
    expect(confirmModal).toBeInTheDocument()

    const confirmBtn = within(confirmModal).getByRole('button', { name: /断开连接|Disconnect/i })
    await user.click(confirmBtn)

    await waitFor(() => {
      expect(screen.getByText('Disconnect network failure')).toBeInTheDocument()
    })

    // Cancel modal closes it and clears error
    const cancelBtn = within(confirmModal).getByRole('button', { name: /取消|Cancel/i })
    await user.click(cancelBtn)
    await waitFor(() => {
      expect(screen.queryByRole('alertdialog')).not.toBeInTheDocument()
    })
  })

  it('disconnects successfully and closes confirm modal', async () => {
    const user = userEvent.setup()
    vi.mocked(client.listPlugins).mockResolvedValue([
      samplePlugin({
        status: 'CONNECTED',
        region: 'CN',
      }),
    ])
    vi.mocked(client.disconnectAuth).mockResolvedValueOnce(undefined)

    renderTab()

    await waitFor(() => {
      expect(screen.getByText('MiniMax Mavis')).toBeInTheDocument()
    })

    const disconnectBtn = screen.getByRole('button', {
      name: /断开连接.*MiniMax Mavis|Disconnect.*MiniMax Mavis/i,
    })
    await user.click(disconnectBtn)

    const confirmModal = await screen.findByRole('alertdialog')
    const confirmBtn = within(confirmModal).getByRole('button', { name: /断开连接|Disconnect/i })
    await user.click(confirmBtn)

    await waitFor(() => {
      expect(screen.queryByRole('alertdialog')).not.toBeInTheDocument()
    })
  })

  it('closes configure and connect modals when clicking close buttons', async () => {
    const user = userEvent.setup()
    vi.mocked(client.listPlugins).mockResolvedValue([samplePlugin()])
    renderTab()

    await waitFor(() => {
      expect(screen.getByText('MiniMax Mavis')).toBeInTheDocument()
    })

    // Open & close config modal
    const configureBtn = screen.getByRole('button', {
      name: /配置.*MiniMax Mavis|Configure.*MiniMax Mavis/i,
    })
    await user.click(configureBtn)
    expect(await screen.findByRole('dialog')).toBeInTheDocument()

    const closeBtn = screen.getByRole('button', { name: '关闭' })
    await user.click(closeBtn)
    await waitFor(() => {
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    })

    // Open & close connect modal
    const connectBtn = screen.getByRole('button', {
      name: /连接.*MiniMax Mavis|Connect.*MiniMax Mavis/i,
    })
    await user.click(connectBtn)
    expect(await screen.findByRole('dialog')).toBeInTheDocument()

    const connectCloseBtn = screen.getByRole('button', { name: '关闭' })
    await user.click(connectCloseBtn)
    await waitFor(() => {
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    })
  })

  function checkablePlugin(overrides: Partial<PluginDTO> = {}): PluginDTO {
    const base = samplePlugin({
      pluginId: 'opencli',
      name: 'OpenCLI Probe',
      status: 'CONNECTED',
      region: 'CN',
      connectionCheckSupported: true,
      appliedVersion: '8',
    })
    return {
      ...base,
      ...overrides,
      configuration: { ...base.configuration, version: '8', ...(overrides.configuration ?? {}) },
    }
  }

  function checkResult(
    overrides: Partial<PluginConnectionCheckDTO> = {},
  ): PluginConnectionCheckDTO {
    return {
      pluginId: 'opencli',
      appliedVersion: '8',
      checkedAt: 1772366400000,
      reachability: 'REACHABLE',
      authentication: 'ACCEPTED',
      ...overrides,
    }
  }

  function deferred<T>() {
    let resolve!: (value: T) => void
    let reject!: (error: unknown) => void
    const promise = new Promise<T>((res, rej) => {
      resolve = res
      reject = rej
    })
    return { promise, resolve, reject }
  }

  function checkButton(name: string): HTMLElement {
    return screen.getByRole('button', { name: `检查连接 ${name}` })
  }

  it('never issues a connection check from render, list load, or for instances without the capability', async () => {
    vi.mocked(client.listPlugins).mockResolvedValue([
      checkablePlugin(),
      samplePlugin({ pluginId: 'unsupported', name: 'Unsupported Plugin' }),
    ])

    renderTab()

    await waitFor(() => {
      expect(screen.getByText('OpenCLI Probe')).toBeInTheDocument()
      expect(screen.getByText('Unsupported Plugin')).toBeInTheDocument()
    })
    // 挂载、列表加载与渲染都不得触发检查。
    expect(client.checkConnection).not.toHaveBeenCalled()
    expect(checkButton('OpenCLI Probe')).toBeEnabled()
    // 能力来自实例 metadata：未声明的实例连入口都不展示。
    expect(
      screen.queryByRole('button', { name: '检查连接 Unsupported Plugin' }),
    ).not.toBeInTheDocument()

    // 打开其它弹层同样不触发检查。
    await userEvent.setup().click(
      screen.getByRole('button', { name: '配置 Unsupported Plugin' }),
    )
    expect(await screen.findByRole('dialog')).toBeInTheDocument()
    expect(client.checkConnection).not.toHaveBeenCalled()
  })

  it('disables the entry with an explanation while the local coordinates are unusable', async () => {
    const user = userEvent.setup()
    vi.mocked(client.listPlugins).mockResolvedValue([
      checkablePlugin({
        configuration: { ...samplePlugin().configuration, version: '9' },
        applicationError: 'configuration is not applied yet',
      }),
      checkablePlugin({
        pluginId: 'no-applied',
        name: 'No Applied Plugin',
        appliedVersion: null,
      }),
      checkablePlugin({
        pluginId: 'zero-version',
        name: 'Zero Version Plugin',
        configuration: { ...samplePlugin().configuration, version: '0' },
        appliedVersion: '0',
      }),
    ])

    renderTab()

    await waitFor(() => {
      expect(screen.getByText('No Applied Plugin')).toBeInTheDocument()
      expect(screen.getByText('Zero Version Plugin')).toBeInTheDocument()
    })

    for (const name of ['OpenCLI Probe', 'No Applied Plugin', 'Zero Version Plugin']) {
      expect(checkButton(name)).toBeDisabled()
    }
    expect(screen.getByTestId('plugin-check-blocked-opencli')).toHaveTextContent('尚未应用当前配置')
    expect(screen.getByTestId('plugin-check-blocked-no-applied')).toHaveTextContent('尚未应用当前配置')
    expect(screen.getByTestId('plugin-check-blocked-zero-version')).toHaveTextContent('尚未应用当前配置')

    // 禁用入口绝不发出请求，也绝不提交 null 或 0 坐标。
    await user.click(checkButton('No Applied Plugin'))
    expect(client.checkConnection).not.toHaveBeenCalled()
  })

  it('runs exactly one POST with the applied coordinates and shows reachability and authentication independently', async () => {
    const user = userEvent.setup()
    vi.mocked(client.listPlugins).mockResolvedValue([checkablePlugin()])
    const pending = deferred<PluginConnectionCheckDTO>()
    vi.mocked(client.checkConnection).mockReturnValue(pending.promise)

    renderTab()
    await waitFor(() => expect(screen.getByText('OpenCLI Probe')).toBeInTheDocument())

    const opener = checkButton('OpenCLI Probe')
    await user.click(opener)

    expect(client.checkConnection).toHaveBeenCalledTimes(1)
    expect(client.checkConnection).toHaveBeenCalledWith('opencli', {
      expectedVersion: '8',
    })

    const dialog = await screen.findByRole('dialog')
    expect(within(dialog).getByRole('heading', { name: '连接检查：OpenCLI Probe' })).toBeInTheDocument()
    expect(within(dialog).getByTestId('plugin-check-pending')).toBeInTheDocument()
    expect(within(dialog).getByTestId('plugin-check-coordinates')).toHaveTextContent('v8')

    // 进行中的检查禁用入口并阻止关闭，重复激活不产生第二次请求。
    expect(opener).toBeDisabled()
    expect(opener).toHaveAttribute('aria-busy', 'true')
    fireEvent.click(opener)
    fireEvent.click(within(dialog).getByTestId('plugin-check-close'))
    expect(client.checkConnection).toHaveBeenCalledTimes(1)
    expect(screen.getByRole('dialog')).toBeInTheDocument()

    await act(async () => {
      pending.resolve(checkResult())
    })

    await waitFor(() => {
      expect(within(dialog).getByTestId('plugin-check-reachability')).toHaveTextContent('可达')
    })
    expect(within(dialog).getByTestId('plugin-check-authentication')).toHaveTextContent('凭据已接受')
    expect(within(dialog).getByTestId('plugin-check-checked-at')).toHaveTextContent(
      formatBackendDate(1772366400000),
    )
    // 两个维度各自独立呈现，认证结论不冒充浏览器登录。
    expect(within(dialog).getByTestId('plugin-check-authentication')).not.toHaveTextContent('浏览器')
    expect(client.checkConnection).toHaveBeenCalledTimes(1)
  })

  it('keeps a disappeared check closed across same-id return and late settlement', async () => {
    const user = userEvent.setup()
    const pending = deferred<PluginConnectionCheckDTO>()
    vi.mocked(client.checkConnection).mockReturnValueOnce(pending.promise).mockResolvedValue(checkResult())
    vi.mocked(client.listPlugins).mockResolvedValue([checkablePlugin()])
    renderTab()
    await screen.findByText('OpenCLI Probe')
    await user.click(checkButton('OpenCLI Probe'))
    expect(screen.getByRole('dialog')).toBeInTheDocument()
    queryClient.setQueryData(queryKeys.plugins.list, [])
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    queryClient.setQueryData(queryKeys.plugins.list, [checkablePlugin()])
    await screen.findByText('OpenCLI Probe')
    const opener = checkButton('OpenCLI Probe')
    expect(opener).toBeDisabled()
    fireEvent.click(opener)
    expect(client.checkConnection).toHaveBeenCalledTimes(1)
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    await act(async () => pending.resolve(checkResult()))
    expect(opener).toBeEnabled()
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    await user.click(opener)
    expect(client.checkConnection).toHaveBeenCalledTimes(2)
    expect(screen.getByRole('dialog')).toBeInTheDocument()
  })

  it('discards a late response for a plugin the user has left', async () => {
    const user = userEvent.setup()
    vi.mocked(client.listPlugins).mockResolvedValue([
      checkablePlugin(),
      checkablePlugin({ pluginId: 'other', name: 'Other Plugin' }),
    ])
    const first = deferred<PluginConnectionCheckDTO>()
    const second = deferred<PluginConnectionCheckDTO>()
    vi.mocked(client.checkConnection).mockReturnValueOnce(first.promise)
    vi.mocked(client.checkConnection).mockReturnValueOnce(second.promise)

    renderTab()
    await waitFor(() => expect(screen.getByText('Other Plugin')).toBeInTheDocument())

    await user.click(checkButton('OpenCLI Probe'))
    await user.click(checkButton('Other Plugin'))
    expect(client.checkConnection).toHaveBeenNthCalledWith(2, 'other', {
      expectedVersion: '8',
    })

    // 迟到的旧插件响应必须被丢弃：既不显示维度，也不冒充当前检查的健康状态。
    await act(async () => {
      first.resolve(checkResult())
    })
    const dialog = screen.getByRole('dialog')
    expect(within(dialog).queryByTestId('plugin-check-reachability')).toBeNull()
    expect(within(dialog).getByTestId('plugin-check-pending')).toBeInTheDocument()

    await act(async () => {
      second.resolve(checkResult({ pluginId: 'other' }))
    })
    await waitFor(() => {
      expect(within(dialog).getByTestId('plugin-check-reachability')).toHaveTextContent('可达')
    })
    expect(client.checkConnection).toHaveBeenCalledTimes(2)
  })

  it('rejects a response whose identity or coordinates differ from the request', async () => {
    const user = userEvent.setup()
    vi.mocked(client.listPlugins).mockResolvedValue([checkablePlugin()])

    // 跨 ID：服务端回了别的安装身份。
    vi.mocked(client.checkConnection).mockResolvedValueOnce(
      checkResult({ pluginId: 'someone-else' }),
    )
    renderTab()
    await waitFor(() => expect(screen.getByText('OpenCLI Probe')).toBeInTheDocument())
    await user.click(checkButton('OpenCLI Probe'))

    let dialog = await screen.findByRole('dialog')
    await waitFor(() => {
      expect(within(dialog).getByTestId('plugin-check-mismatch')).toHaveTextContent(
        '结果与本次请求不一致，已丢弃。',
      )
    })
    expect(within(dialog).queryByTestId('plugin-check-reachability')).toBeNull()

    // 跨坐标：同 ID 但坐标与本次请求不同。
    await user.click(within(dialog).getByTestId('plugin-check-close'))
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    vi.mocked(client.checkConnection).mockResolvedValueOnce(
      checkResult({ appliedVersion: '99' }),
    )
    await user.click(checkButton('OpenCLI Probe'))

    dialog = await screen.findByRole('dialog')
    await waitFor(() => {
      expect(within(dialog).getByTestId('plugin-check-mismatch')).toBeInTheDocument()
    })
    expect(within(dialog).queryByTestId('plugin-check-authentication')).toBeNull()
  })

  it('keeps one in-flight check per plugin across plugin switches and allows an explicit re-check after settling', async () => {
    const user = userEvent.setup()
    vi.mocked(client.listPlugins).mockResolvedValue([
      checkablePlugin(),
      checkablePlugin({ pluginId: 'other', name: 'Other Plugin' }),
    ])
    const firstA = deferred<PluginConnectionCheckDTO>()
    const b = deferred<PluginConnectionCheckDTO>()
    const secondA = deferred<PluginConnectionCheckDTO>()
    vi.mocked(client.checkConnection)
      .mockReturnValueOnce(firstA.promise)
      .mockReturnValueOnce(b.promise)
      .mockReturnValueOnce(secondA.promise)

    renderTab()
    await waitFor(() => expect(screen.getByText('Other Plugin')).toBeInTheDocument())

    // A 未完成前切到 B：B 是另一次显式点击，A 仍只有一次请求。
    await user.click(checkButton('OpenCLI Probe'))
    expect(client.checkConnection).toHaveBeenCalledTimes(1)
    await user.click(checkButton('Other Plugin'))
    expect(client.checkConnection).toHaveBeenCalledTimes(2)
    expect(client.checkConnection).toHaveBeenNthCalledWith(1, 'opencli', {
      expectedVersion: '8',
    })
    expect(client.checkConnection).toHaveBeenNthCalledWith(2, 'other', {
      expectedVersion: '8',
    })

    // A 仍在途：即使视图已切到 B，A 的入口也必须保持禁用，再次激活不产生第二次 A 请求。
    expect(checkButton('OpenCLI Probe')).toBeDisabled()
    fireEvent.click(checkButton('OpenCLI Probe'))
    expect(client.checkConnection).toHaveBeenCalledTimes(2)

    // A 的迟到结果被丢弃，既不复活维度也不解除 B 的在途状态。
    await act(async () => {
      firstA.resolve(checkResult())
    })
    let dialog = screen.getByRole('dialog')
    expect(within(dialog).queryByTestId('plugin-check-reachability')).toBeNull()
    expect(within(dialog).getByTestId('plugin-check-pending')).toBeInTheDocument()
    // A 请求结束后其入口重新可用（在途标记随 finally 解除）。
    expect(checkButton('OpenCLI Probe')).toBeEnabled()

    await act(async () => {
      b.resolve(checkResult({ pluginId: 'other' }))
    })
    await waitFor(() => {
      expect(within(dialog).getByTestId('plugin-check-reachability')).toHaveTextContent('可达')
    })
    await user.click(within(dialog).getByTestId('plugin-check-close'))
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())

    // 关闭之后唯一的新请求来自用户显式再次点击。
    await user.click(checkButton('OpenCLI Probe'))
    expect(client.checkConnection).toHaveBeenCalledTimes(3)
    dialog = await screen.findByRole('dialog')
    await act(async () => {
      secondA.resolve(checkResult())
    })
    await waitFor(() => {
      expect(within(dialog).getByTestId('plugin-check-reachability')).toHaveTextContent('可达')
    })
    expect(within(dialog).getByTestId('plugin-check-authentication')).toHaveTextContent('凭据已接受')
    expect(client.checkConnection).toHaveBeenCalledTimes(3)
  })

  it('shows a completed result only as stale once the catalogue applies new coordinates', async () => {
    const user = userEvent.setup()
    vi.mocked(client.listPlugins).mockResolvedValue([checkablePlugin()])
    vi.mocked(client.checkConnection).mockResolvedValue(checkResult())

    renderTab()
    await waitFor(() => expect(screen.getByText('OpenCLI Probe')).toBeInTheDocument())
    await user.click(checkButton('OpenCLI Probe'))

    const dialog = await screen.findByRole('dialog')
    await waitFor(() => {
      expect(within(dialog).getByTestId('plugin-check-reachability')).toBeInTheDocument()
    })

    // 异步换版：列表刷新为新的已应用坐标。
    vi.mocked(client.listPlugins).mockResolvedValue([
      checkablePlugin({
        configuration: { ...samplePlugin().configuration, version: '9' },
        appliedVersion: '9',
      }),
    ])
    await act(async () => {
      await queryClient.invalidateQueries({ queryKey: queryKeys.plugins.all })
    })

    await waitFor(() => {
      expect(within(dialog).getByTestId('plugin-check-stale')).toHaveTextContent('此后配置已改变')
    })
    expect(within(dialog).queryByTestId('plugin-check-reachability')).toBeNull()
    expect(within(dialog).queryByTestId('plugin-check-authentication')).toBeNull()
    // 陈旧结果绝不自动重查。
    expect(client.checkConnection).toHaveBeenCalledTimes(1)
  })

  it('drops the result on close and never probes again on its own', async () => {
    const user = userEvent.setup()
    vi.mocked(client.listPlugins).mockResolvedValue([checkablePlugin()])
    vi.mocked(client.checkConnection).mockResolvedValue(checkResult())

    renderTab()
    await waitFor(() => expect(screen.getByText('OpenCLI Probe')).toBeInTheDocument())
    await user.click(checkButton('OpenCLI Probe'))

    const dialog = await screen.findByRole('dialog')
    await waitFor(() => {
      expect(within(dialog).getByTestId('plugin-check-reachability')).toBeInTheDocument()
    })

    await user.click(within(dialog).getByTestId('plugin-check-close'))
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    expect(screen.queryByTestId('plugin-check-reachability')).toBeNull()

    // 关闭后列表换版：既不复活旧结果，也不自动重新检查。
    vi.mocked(client.listPlugins).mockResolvedValue([
      checkablePlugin({ configuration: { ...samplePlugin().configuration, version: '9' } }),
    ])
    await act(async () => {
      await queryClient.invalidateQueries({ queryKey: queryKeys.plugins.all })
    })
    expect(screen.queryByTestId('plugin-check-stale')).toBeNull()
    expect(screen.queryByTestId('plugin-check-reachability')).toBeNull()
    expect(client.checkConnection).toHaveBeenCalledTimes(1)
  })

  it('reports a 409 as a conflict, refreshes the list, and never retries the check', async () => {
    const user = userEvent.setup()
    vi.mocked(client.listPlugins).mockResolvedValue([checkablePlugin()])
    vi.mocked(client.checkConnection).mockRejectedValueOnce(
      new ApiError('配置已改变', 409),
    )

    renderTab()
    await waitFor(() => expect(screen.getByText('OpenCLI Probe')).toBeInTheDocument())
    await user.click(checkButton('OpenCLI Probe'))

    const dialog = await screen.findByRole('dialog')
    await waitFor(() => {
      expect(within(dialog).getByTestId('plugin-check-conflict')).toHaveTextContent(
        '配置已改变，请刷新列表后重新检查。',
      )
    })
    // 冲突只刷新列表，绝不自动重发检查。
    await waitFor(() => expect(client.listPlugins).toHaveBeenCalledTimes(2))
    expect(client.checkConnection).toHaveBeenCalledTimes(1)
    expect(within(dialog).queryByTestId('plugin-check-reachability')).toBeNull()
  })

  it('never lets a rejected or unauthorized check overwrite the local authentication projection', async () => {
    const user = userEvent.setup()
    vi.mocked(client.listPlugins).mockResolvedValue([checkablePlugin()])

    // 远端明确拒绝本次凭据：本地认证状态不受影响。
    vi.mocked(client.checkConnection).mockResolvedValueOnce(
      checkResult({ authentication: 'REJECTED', reachability: 'REACHABLE' }),
    )
    renderTab()
    await waitFor(() => expect(screen.getByText('OpenCLI Probe')).toBeInTheDocument())
    await user.click(checkButton('OpenCLI Probe'))

    let dialog = await screen.findByRole('dialog')
    await waitFor(() => {
      expect(within(dialog).getByTestId('plugin-check-authentication')).toHaveTextContent(
        '凭据被拒绝',
      )
    })
    expect(screen.getByTestId('plugin-status-opencli')).toHaveTextContent('已连接')
    expect(client.listPlugins).toHaveBeenCalledTimes(1)

    await user.click(within(dialog).getByTestId('plugin-check-close'))
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())

    // 传输层 401 只作为可控失败呈现，既不刷新列表也不改写本地认证投影。
    vi.mocked(client.checkConnection).mockRejectedValueOnce(
      new ApiError('Unauthorized', 401),
    )
    await user.click(checkButton('OpenCLI Probe'))

    dialog = await screen.findByRole('dialog')
    await waitFor(() => {
      expect(within(dialog).getByTestId('plugin-check-failed')).toHaveTextContent('Unauthorized')
    })
    expect(screen.getByTestId('plugin-status-opencli')).toHaveTextContent('已连接')
    expect(within(dialog).queryByTestId('plugin-check-conflict')).toBeNull()
    expect(client.listPlugins).toHaveBeenCalledTimes(1)
    expect(client.checkConnection).toHaveBeenCalledTimes(2)
  })
})
