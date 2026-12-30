import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { PluginConnectModal } from './PluginConnectModal'
import { setLocale } from '@/shared/i18n'
import type { PluginAuthStatusDTO, PluginDTO } from '@/shared/api/generated/contracts'

/** 认证端点的替身：路由参数按业务动作还原，断言不依赖 URL 拼接。 */
const api = vi.hoisted(() => ({ prepareAuth: vi.fn(), completeAuth: vi.fn(), status: vi.fn() }))

vi.mock('@/shared/api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/shared/api/client')>()
  return {
    ...actual,
    request: (route: string, args: { path?: Record<string, string>; body?: unknown }): unknown => {
      switch (route) {
        case 'POST /api/me/plugins/{pluginId}/auth/prepare':
          return api.prepareAuth(args.path?.pluginId, args.body)
        case 'POST /api/me/plugins/{pluginId}/auth/complete':
          return api.completeAuth(args.path?.pluginId, args.body)
        case 'POST /api/me/plugins/{pluginId}/auth/status':
          return api.status(args.path?.pluginId, args.body)
        default:
          throw new Error(`unexpected plugin route: ${route}`)
      }
    },
  }
})

const plugin: PluginDTO = {
  pluginId: 'demo',
  name: 'Demo',
  pluginVersion: '1',
  status: 'NOT_CONNECTED',
  authKind: { type: 'INTERACTIVE', automaticCallback: false, regionCandidates: ['CN', 'EN'] },
  region: null,
  expiresAt: null,
  nextRefreshAt: null,
  lastRefreshedAt: null,
  lastRefreshError: null,
  configuration: {
    version: '1',
    valuesJson: '{}',
    valuesSchema: { type: 'object', properties: {} },
    defaults: {},
    secrets: {},
    credentialContextFields: [],
  },
  appliedVersion: '1',
  connectionCheckSupported: false,
  pluginToolNames: [],
  applicationError: null,
}

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (error: unknown) => void
  const promise = new Promise<T>((yes, no) => {
    resolve = yes
    reject = no
  })
  return { promise, resolve, reject }
}

describe('PluginConnectModal lifecycle', () => {
  let client: QueryClient
  const onClose = vi.fn()
  const onSuccess = vi.fn()

  beforeEach(() => {
    vi.resetAllMocks()
    vi.stubGlobal('open', vi.fn())
    client = new QueryClient({
      defaultOptions: { mutations: { retry: false } },
    })
    setLocale('zh-CN')
  })

  afterEach(() => {
    client.clear()
    vi.useRealTimers()
    vi.unstubAllGlobals()
    setLocale('zh-CN')
  })

  function view(target = plugin) {
    return (
      <QueryClientProvider client={client}>
        <PluginConnectModal plugin={target} onClose={onClose} onSuccess={onSuccess} />
      </QueryClientProvider>
    )
  }

  const input = () => screen.getByTestId('plugin-callback-input')
  const login = () => screen.getByRole('button', { name: '打开官方登录页面' })
  const complete = () => screen.getByRole('button', { name: '完成连接' })

  it('reopens the prepared login without preparing again until region changes', async () => {
    const user = userEvent.setup()
    const prepare = deferred<{ authAttemptId: string; loginUrl: string }>()
    vi.mocked(api.prepareAuth).mockReturnValue(prepare.promise)
    vi.mocked(window.open).mockReturnValue(null)
    render(view())
    await user.click(login())
    const loginUrl = 'https://example.invalid/login'
    await act(async () => prepare.resolve({ authAttemptId: 'local', loginUrl }))
    expect(window.open).toHaveBeenCalledTimes(1)
    const reopen = { name: '重新打开本次登录页面' }
    await user.click(screen.getByRole('button', reopen))
    expect(window.open).toHaveBeenNthCalledWith(2, loginUrl, '_blank', 'noopener,noreferrer')
    expect(api.prepareAuth).toHaveBeenCalledTimes(1)
    await user.click(screen.getByRole('button', { name: '区域' }))
    await user.click(screen.getByRole('option', { name: 'EN' }))
    expect(screen.queryByRole('button', reopen)).not.toBeInTheDocument()
  })

  it.each(['prepare', 'complete'] as const)(
    'blocks all close paths and cross-stage submissions while %s is pending',
    async (stage) => {
      const user = userEvent.setup()
      const prepare = deferred<{ authAttemptId: string; loginUrl: string }>()
      const finish = deferred<PluginAuthStatusDTO>()
      vi.mocked(api.prepareAuth).mockReturnValue(prepare.promise)
      vi.mocked(api.completeAuth).mockReturnValue(finish.promise)

      render(view())
      const form = input().closest('form')!
      const loginButton = login()

      if (stage === 'prepare') {
        fireEvent.change(input(), { target: { value: 'callback' } })
        fireEvent.click(loginButton)
        fireEvent.click(loginButton)
      } else {
        // Complete stage requires an attemptId obtained from prepare first
        vi.mocked(api.prepareAuth).mockResolvedValueOnce({
          authAttemptId: 'attempt-nonce-1',
          loginUrl: 'https://auth.example.com',
        })
        fireEvent.click(loginButton)
        await waitFor(() =>
          expect(
            screen.getByText('先打开登录页面，再将回调链接粘贴到这里。'),
          ).toBeInTheDocument(),
        )
        fireEvent.change(input(), { target: { value: 'callback' } })
        fireEvent.submit(form)
        fireEvent.submit(form)
        expect(input()).toHaveValue('')
      }

      await waitFor(() => expect(input()).toBeDisabled())
      expect(screen.getByRole('button', { name: '区域' })).toBeDisabled()
      expect(screen.getByRole('button', { name: '取消' })).toBeDisabled()
      expect(screen.getByRole('button', { name: '关闭' })).toBeDisabled()
      fireEvent.click(loginButton)
      fireEvent.submit(form)
      fireEvent.change(input(), { target: { value: 'ignored' } })
      await user.keyboard('{Escape}')
      fireEvent.mouseDown(screen.getByRole('presentation'))
      fireEvent.click(screen.getByRole('button', { name: '关闭' }))
      fireEvent.click(screen.getByRole('button', { name: '取消' }))
      expect(onClose).not.toHaveBeenCalled()

      await waitFor(() =>
        expect(
          stage === 'prepare' ? api.prepareAuth : api.completeAuth,
        ).toHaveBeenCalledTimes(1),
      )

      await act(async () => {
        if (stage === 'prepare') {
          prepare.resolve({ authAttemptId: 'attempt-1', loginUrl: '' })
        } else {
          finish.resolve({ status: 'FAILED' })
        }
      })

      await waitFor(() => expect(input()).not.toBeDisabled())
      if (stage === 'complete') {
        expect(input()).toHaveValue('')
        expect(screen.getByRole('alert')).toHaveTextContent('本次登录未完成')
      }
      await user.keyboard('{Escape}')
      fireEvent.mouseDown(screen.getByRole('presentation'))
      await user.click(screen.getByRole('button', { name: '关闭' }))
      await user.click(screen.getByRole('button', { name: '取消' }))
      expect(onClose).toHaveBeenCalledTimes(4)

      // 断言全局 ReactQuery mutationCache 没有任何 secret / callback / nonce 数据
      expect(client.getMutationCache().getAll()).toHaveLength(0)
    },
  )

  it.each(['prepare', 'complete'] as const)(
    'never retries a failed %s request and permits an explicit retry',
    async (stage) => {
      vi.mocked(api.prepareAuth).mockRejectedValue(new Error('Prepare failed'))
      vi.mocked(api.completeAuth).mockResolvedValue({ status: 'FAILED' })
      render(view())

      if (stage === 'prepare') {
        fireEvent.click(login())
      } else {
        // Prepare must succeed before complete can be attempted
        vi.mocked(api.prepareAuth).mockResolvedValueOnce({
          authAttemptId: 'attempt-1',
          loginUrl: 'https://example.com',
        })
        fireEvent.click(login())
        await waitFor(() => expect(api.prepareAuth).toHaveBeenCalledTimes(1))
        fireEvent.change(input(), { target: { value: 'callback' } })
        fireEvent.submit(input().closest('form')!)
      }

      expect(await screen.findByRole('alert')).toHaveTextContent(
        stage === 'prepare' ? 'Prepare failed' : '本次登录未完成',
      )
      const service =
        stage === 'prepare' ? api.prepareAuth : api.completeAuth
      expect(service).toHaveBeenCalledTimes(1)

      if (stage === 'prepare') {
        fireEvent.click(login())
      } else {
        expect(input()).toHaveValue('')
        // 因为 nonce 已消费，重新输入后 complete 按钮应为 disabled 直到重新 prepare
        expect(complete()).toBeDisabled()
      }

      // 断言全局 mutationCache 为空
      expect(client.getMutationCache().getAll()).toHaveLength(0)
    },
  )

  it('blocks complete submission without an active prepare attempt handle', async () => {
    render(view())
    fireEvent.change(input(), { target: { value: 'callback-url' } })
    expect(complete()).toBeDisabled()
    fireEvent.submit(input().closest('form')!)
    expect(api.completeAuth).not.toHaveBeenCalled()
  })

  it('uses shared secure input, trims callback, clears immediately and sends attempt handle with callback', async () => {
    const user = userEvent.setup()
    vi.mocked(api.completeAuth).mockResolvedValue({ status: 'SUCCEEDED' })
    vi.mocked(api.prepareAuth).mockResolvedValue({
      authAttemptId: 'nonce-handle-xyz',
      loginUrl: 'https://example.invalid',
    })
    render(view())
    expect(input()).toHaveClass('ui-text-input')
    expect(input()).toHaveAttribute('type', 'password')
    expect(input()).toHaveAttribute('autocomplete', 'off')
    expect(input()).toHaveAccessibleName('2. 粘贴回调链接')

    // Step 1: select region EN and open login
    await user.click(screen.getByRole('button', { name: '区域' }))
    await user.click(screen.getByRole('option', { name: 'EN' }))
    fireEvent.click(login())

    await waitFor(() =>
      expect(window.open).toHaveBeenCalledWith(
        'https://example.invalid',
        '_blank',
        'noopener,noreferrer',
      ),
    )
    expect(api.prepareAuth).toHaveBeenCalledWith('demo', { region: 'EN' })

    // Step 2: complete with attemptId and callback
    await waitFor(() => expect(input()).not.toBeDisabled())
    fireEvent.change(input(), { target: { value: '  callback  ' } })
    expect(complete()).not.toBeDisabled()
    fireEvent.click(complete())

    expect(input()).toHaveValue('')
    await waitFor(() => expect(onSuccess).toHaveBeenCalledTimes(1))
    expect(api.completeAuth).toHaveBeenCalledWith('demo', {
      authAttemptId: 'nonce-handle-xyz',
      callbackUrl: 'callback',
    })

    // 断言全局 mutationCache 为空
    expect(client.getMutationCache().getAll()).toHaveLength(0)
  })

  it('automatically observes the same regionless OAuth attempt', async () => {
    vi.useFakeTimers()
    api.prepareAuth.mockResolvedValue({ authAttemptId: 'oauth-attempt', loginUrl: 'https://login.example.invalid' })
    api.status.mockResolvedValueOnce({ status: 'PENDING' }).mockResolvedValueOnce({ status: 'SUCCEEDED' })
    render(view({ ...plugin, authKind: { type: 'INTERACTIVE', automaticCallback: true, regionCandidates: [] } }))
    await act(async () => fireEvent.click(login()))
    expect(api.prepareAuth).toHaveBeenCalledWith('demo', {})
    expect(screen.queryByRole('button', { name: '区域' })).not.toBeInTheDocument()
    await act(async () => vi.advanceTimersByTimeAsync(1500))
    expect(onSuccess).not.toHaveBeenCalled()
    await act(async () => vi.advanceTimersByTimeAsync(1500))
    expect(api.status).toHaveBeenLastCalledWith('demo', { authAttemptId: 'oauth-attempt' })
    expect(api.completeAuth).not.toHaveBeenCalled()
    expect(onSuccess).toHaveBeenCalledTimes(1)
  })

  it('checks the receipt after a lost response without resubmitting the pasted URL', async () => {
    vi.useFakeTimers()
    api.prepareAuth.mockResolvedValue({ authAttemptId: 'manual-attempt', loginUrl: 'https://login.example.invalid' })
    api.completeAuth.mockRejectedValue(new Error('synthetic network failure'))
    api.status.mockResolvedValue({ status: 'SUCCEEDED' })
    render(view())
    await act(async () => fireEvent.click(login()))
    fireEvent.change(input(), { target: { value: 'app://callback' } })
    await act(async () => fireEvent.click(complete()))
    expect(input()).toHaveValue('')
    expect(complete()).toBeDisabled()
    fireEvent.submit(input().closest('form')!)
    await act(async () => vi.advanceTimersByTimeAsync(1500))
    expect(api.completeAuth).toHaveBeenCalledTimes(1)
    expect(api.status).toHaveBeenCalledWith('demo', { authAttemptId: 'manual-attempt' })
    expect(onSuccess).toHaveBeenCalledTimes(1)
  })
})
