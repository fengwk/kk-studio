import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AccountMenu } from '@/features/account/AccountMenu'
import { AccountProvider } from '@/features/account/AccountProvider'
import { AppProviders } from '@/app/providers'
import { UsersPage } from '@/features/account/UsersPage'
import { AccountContext, useAccount } from '@/features/account/account-context'
import { interactionDraftStore } from '@/features/thread/runtime/interactions/interaction-draft-store'
import { loadBoundPendingMessage, saveBoundPendingMessage, clearBoundPendingMessage } from '@/features/thread/runtime/state/pending-request-store'
import { daemonConnections } from '@/platform/mux/daemon-connections'
import { ApiError, executeFetch, PageAccountAbortError, request } from '@/shared/api/client'
import type { StudioAccountDTO, StudioUserDTO } from '@/shared/api/generated/contracts'
import { pageIdentity, releasePageAccount, sessionExpiry } from '@/shared/api/session-expiry'
import { chooseSelectOption } from '@/test-support/chooseSelectOption'

vi.mock('@/shared/api/deployment', () => ({ readDeployment: async () => 'abc00000-0000-4000-8000-000000000001' }))

vi.mock('@/shared/api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/shared/api/client')>()
  return { ...actual, request: vi.fn() }
})

const mockedRequest = vi.mocked(request)

const ADMIN_ACCOUNT: StudioAccountDTO = {
  id: '1',
  username: 'admin',
  role: 'ADMIN',
}

const USER_LIST: StudioUserDTO[] = [
  { id: '1', username: 'admin', role: 'ADMIN', enabled: true, createdAt: 0 },
  { id: '2', username: 'bob', role: 'USER', enabled: false, createdAt: 0 },
]

function renderWithQuery(ui: React.ReactElement) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  return {
    queryClient,
    ...render(<QueryClientProvider client={queryClient}>{ui}</QueryClientProvider>),
  }
}

describe('AccountProvider, AccountMenu and UsersPage', () => {
  beforeEach(() => {
    vi.resetAllMocks()
  })

  afterEach(() => {
    cleanup()
  })

  it('AccountProvider handles signed-out, load error retry, sign-in, session expiry relogin, and sign-out', async () => {
    const user = userEvent.setup()
    let phase: 'error' | 'signed-out' | 'signed-in' = 'error'
    mockedRequest.mockImplementation(async (endpoint: string) => {
      if (endpoint === 'GET /api/auth/me') {
        if (phase === 'error') throw new Error('network down')
        if (phase === 'signed-out') throw new ApiError('unauthorized', 401, 'NOT_AUTHENTICATED', undefined, 'NOT_AUTHENTICATED')
        return ADMIN_ACCOUNT
      }
      if (endpoint === 'POST /api/auth/login') {
        phase = 'signed-in'
        return undefined
      }
      if (endpoint === 'POST /api/auth/logout') {
        phase = 'signed-out'
        return undefined
      }
      throw new Error(`Unexpected: ${endpoint}`)
    })

    function Probe() {
      const { user: account, signOut, refresh } = useAccount()
      return (
        <div>
          <span data-testid="who">{account?.username}</span>
          <button type="button" onClick={() => void refresh()}>refresh</button>
          <button type="button" onClick={() => void signOut()}>logout</button>
        </div>
      )
    }

    renderWithQuery(<AccountProvider><Probe /></AccountProvider>)

    // Initial load error -> retry -> signed-out form
    expect(await screen.findByRole('alert')).toHaveTextContent('network down')
    phase = 'signed-out'
    await user.click(screen.getByRole('button', { name: '重试' }))
    expect(await screen.findByRole('button', { name: '登录' })).toBeInTheDocument()

    // Replacing the suggested username signs in with the configured account.
    expect(screen.getByText('KK Studio', { exact: true })).toBeInTheDocument()
    expect(screen.getByRole('heading', { level: 1, name: 'Chat Space' })).toBeVisible()
    expect(screen.getByRole('form', { name: '登录' })).toBeInTheDocument()
    const username = screen.getByLabelText('用户名')
    expect(username).toHaveValue('kkstudio')
    await user.clear(username)
    await user.type(username, 'admin')
    await user.type(screen.getByLabelText('密码'), 'password123')
    await user.click(screen.getByRole('button', { name: '登录' }))
    expect(await screen.findByTestId('who')).toHaveTextContent('admin')
    expect(mockedRequest).toHaveBeenCalledWith('POST /api/auth/login', { body: { username: 'admin', password: 'password123' } })

    // Session expiry event opens locked relogin dialog
    act(() => { sessionExpiry.dispatchEvent(new Event('expired')) })
    const relogin = within(await screen.findByRole('dialog', { name: '登录已失效' }))
    expect(relogin.getByLabelText('用户名')).toHaveValue('admin')
    expect(relogin.queryByText('KK Studio', { exact: true })).not.toBeInTheDocument()
    await user.type(relogin.getByLabelText('密码'), 'password123')
    await user.click(relogin.getByRole('button', { name: '登录' }))
    await waitFor(() => expect(screen.queryByRole('dialog', { name: '登录已失效' })).toBeNull())

    // Refresh when 401 signs out
    phase = 'signed-out'
    await user.click(screen.getByRole('button', { name: 'refresh' }))
    expect(await screen.findByRole('button', { name: '登录' })).toBeInTheDocument()

    // Sign back in and test explicit signOut
    await user.clear(screen.getByLabelText('用户名'))
    await user.type(screen.getByLabelText('用户名'), 'admin')
    await user.type(screen.getByLabelText('密码'), 'password123')
    await user.click(screen.getByRole('button', { name: '登录' }))
    expect(await screen.findByTestId('who')).toHaveTextContent('admin')
    await user.click(screen.getByRole('button', { name: 'logout' }))
    expect(await screen.findByRole('button', { name: '登录' })).toBeInTheDocument()
  })

  it.each([
    ['a rejected session', async () => { throw new ApiError('unauthorized', 401, 'NOT_AUTHENTICATED', undefined, 'NOT_AUTHENTICATED') }],
    ['another account', async () => ({ id: '2', username: 'bob', role: 'USER' as const })],
  ])('rechecking a restored page ignores network failures but locks on %s', async (_case, readAccount) => {
    mockedRequest.mockResolvedValueOnce(ADMIN_ACCOUNT)
    renderWithQuery(<AccountProvider><span>content</span></AccountProvider>)
    await screen.findByText('content')

    mockedRequest.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    await act(async () => { window.dispatchEvent(new Event('pageshow')) })
    expect(mockedRequest).toHaveBeenCalledTimes(2)
    expect(screen.queryByRole('dialog', { name: '登录已失效' })).toBeNull()

    mockedRequest.mockImplementationOnce(readAccount)
    await act(async () => { window.dispatchEvent(new Event('pageshow')) })
    expect(await screen.findByRole('dialog', { name: '登录已失效' })).toBeInTheDocument()
  })

  it('refresh while identity is locked rebinds page account so ready UI is not stuck aborting requests', async () => {
    mockedRequest.mockResolvedValueOnce(ADMIN_ACCOUNT)
    const fetchMock = vi.fn().mockResolvedValue(Response.json({ ok: true }))
    vi.stubGlobal('fetch', fetchMock)
    let refresh!: () => Promise<void>
    function Probe() {
      refresh = useAccount().refresh
      return <span>content</span>
    }
    try {
      renderWithQuery(<AccountProvider><Probe /></AccountProvider>)
      expect(await screen.findByText('content')).toBeInTheDocument()
      act(() => { sessionExpiry.dispatchEvent(new Event('expired')) })
      expect(await screen.findByRole('dialog', { name: '登录已失效' })).toBeInTheDocument()
      expect(pageIdentity?.accountId).toBeNull()

      mockedRequest.mockResolvedValueOnce(ADMIN_ACCOUNT)
      await act(async () => { await refresh() })
      expect(screen.queryByRole('dialog', { name: '登录已失效' })).toBeNull()
      expect(pageIdentity?.accountId).toBe(ADMIN_ACCOUNT.id)
      await expect(executeFetch('/api/platform/models', { method: 'POST', body: {} })).resolves.toEqual({ ok: true })
      expect(fetchMock.mock.calls.at(-1)?.[1]?.headers).toMatchObject({ 'X-Studio-Account': ADMIN_ACCOUNT.id })
    } finally {
      vi.unstubAllGlobals()
      releasePageAccount()
    }
  })

  it('refresh ignores an identity-generation abort instead of rejecting to the caller', async () => {
    mockedRequest.mockResolvedValueOnce(ADMIN_ACCOUNT)
    let refresh!: () => Promise<void>
    function Probe() {
      refresh = useAccount().refresh
      return <span>content</span>
    }
    try {
      renderWithQuery(<AccountProvider><Probe /></AccountProvider>)
      expect(await screen.findByText('content')).toBeInTheDocument()
      mockedRequest.mockRejectedValueOnce(new PageAccountAbortError('Page account changed', false))
      await act(async () => { await expect(refresh()).resolves.toBeUndefined() })
      expect(screen.getByText('content')).toBeInTheDocument()
      expect(pageIdentity?.accountId).toBe(ADMIN_ACCOUNT.id)
    } finally {
      releasePageAccount()
    }
  })

  it('AccountProvider reloads the page when Account A signs out and Account B signs in on the same tab', async () => {
    const user = userEvent.setup()
    const reload = vi.fn()
    const originalLocation = window.location
    Object.defineProperty(window, 'location', {
      configurable: true,
      value: { ...originalLocation, reload },
    })

    const BOB_ACCOUNT: StudioAccountDTO = {
      id: '2',
      username: 'bob',
      role: 'USER',
    }
    let currentAccount: StudioAccountDTO | null = ADMIN_ACCOUNT
    mockedRequest.mockImplementation(async (endpoint: string, options?: unknown) => {
      if (endpoint === 'GET /api/auth/me') {
        if (!currentAccount) {
          throw new ApiError('unauthorized', 401, 'NOT_AUTHENTICATED', undefined, 'NOT_AUTHENTICATED')
        }
        return currentAccount
      }
      if (endpoint === 'POST /api/auth/logout') {
        currentAccount = null
        return undefined
      }
      if (endpoint === 'POST /api/auth/login') {
        const username = (options as { body?: { username?: string } } | undefined)?.body?.username
        currentAccount = username === 'bob' ? BOB_ACCOUNT : ADMIN_ACCOUNT
        return undefined
      }
      throw new Error(`Unexpected: ${endpoint}`)
    })

    function Probe() {
      const { user: account, signOut } = useAccount()
      return (
        <div>
          <span data-testid="who">{account?.username}</span>
          <button type="button" onClick={() => void signOut()}>logout</button>
        </div>
      )
    }

    try {
      renderWithQuery(<AccountProvider><Probe /></AccountProvider>)
      expect(await screen.findByTestId('who')).toHaveTextContent('admin')

      // Account A signs out -> signed-out form shown
      await user.click(screen.getByRole('button', { name: 'logout' }))
      expect(await screen.findByRole('button', { name: '登录' })).toBeInTheDocument()

      // Account B signs in on the same tab -> must hard reload rather than reusing dirty SPA state
      await user.clear(screen.getByLabelText('用户名'))
      await user.type(screen.getByLabelText('用户名'), 'bob')
      await user.type(screen.getByLabelText('密码'), 'password123')
      await user.click(screen.getByRole('button', { name: '登录' }))

      await waitFor(() => expect(reload).toHaveBeenCalledTimes(1))
      expect(screen.queryByTestId('who')).toBeNull()
    } finally {
      Object.defineProperty(window, 'location', {
        configurable: true,
        value: originalLocation,
      })
    }
  })

  it('AccountMenu validates password change, handles WRONG_PASSWORD/overall errors, and confirms logout when unsent', async () => {
    const user = userEvent.setup()
    const signOut = vi.fn().mockRejectedValueOnce(new Error('logout failed')).mockResolvedValueOnce(undefined)
    mockedRequest
      .mockRejectedValueOnce(new ApiError('wrong', 400, 'WRONG_PASSWORD', undefined, 'WRONG_PASSWORD'))
      .mockRejectedValueOnce(new Error('unexpected failure'))
      .mockResolvedValueOnce(undefined)

    const { rerender } = renderWithQuery(
      <AccountContext.Provider value={{ user: ADMIN_ACCOUNT, refresh: async () => {}, signOut }}>
        <AccountMenu hasUnsentContent={false} />
      </AccountContext.Provider>,
    )

    // Even with no draft, opening or cancelling the confirmation must not sign out.
    await user.click(screen.getByRole('button', { name: 'admin' }))
    await user.click(screen.getByRole('menuitem', { name: '退出登录' }))
    const confirm = screen.getByRole('alertdialog', { name: '退出登录' })
    expect(within(confirm).getByRole('button', { name: '取消' })).toHaveFocus()
    expect(confirm).toHaveAccessibleDescription('要在此浏览器上退出 admin 吗？')
    await user.click(within(confirm).getByRole('button', { name: '取消' }))
    expect(signOut).not.toHaveBeenCalled()
    await user.click(screen.getByRole('button', { name: 'admin' }))
    await user.click(screen.getByRole('menuitem', { name: '退出登录' }))
    const retryDialog = screen.getByRole('alertdialog', { name: '退出登录' })
    await user.click(within(retryDialog).getByRole('button', { name: '退出登录' }))
    expect(await within(retryDialog).findByRole('alert')).toHaveTextContent('logout failed')
    await user.click(within(retryDialog).getByRole('button', { name: '取消' }))

    // Change password validations and server error handling
    await user.click(screen.getByRole('button', { name: 'admin' }))
    await user.click(screen.getByRole('menuitem', { name: '修改密码' }))
    const dlg = screen.getByRole('dialog', { name: '修改密码' })
    expect(within(dlg).getByRole('button', { name: '取消' })).toHaveClass('btn-secondary')
    expect(within(dlg).getByRole('button', { name: '保存' })).toHaveClass('btn-primary')

    await user.type(screen.getByLabelText('当前密码'), 'oldpass123')
    await user.type(screen.getByLabelText('新密码'), 'short')
    await user.type(screen.getByLabelText('确认新密码'), 'short')
    await user.click(screen.getByRole('button', { name: '保存' }))
    expect(screen.getByText('密码须为 8–128 个字符，且不能全是空白。')).toBeInTheDocument()

    await user.clear(screen.getByLabelText('新密码'))
    await user.type(screen.getByLabelText('新密码'), 'newpassword1')
    await user.click(screen.getByRole('button', { name: '保存' }))
    expect(screen.getByText('两次输入的密码不一致。')).toBeInTheDocument()

    await user.clear(screen.getByLabelText('确认新密码'))
    await user.type(screen.getByLabelText('确认新密码'), 'newpassword1')
    await user.click(screen.getByRole('button', { name: '保存' }))
    expect(await screen.findByText('当前密码错误。')).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: '保存' }))
    expect(await screen.findByText('unexpected failure')).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: '保存' }))
    await waitFor(() => expect(screen.queryByRole('dialog', { name: '修改密码' })).toBeNull())

    // With unsent content, logout opens confirmation dialog
    rerender(
      <QueryClientProvider client={new QueryClient()}>
        <AccountContext.Provider value={{ user: ADMIN_ACCOUNT, refresh: async () => {}, signOut }}>
          <AccountMenu hasUnsentContent />
        </AccountContext.Provider>
      </QueryClientProvider>,
    )
    await user.click(screen.getByRole('button', { name: 'admin' }))
    await user.click(screen.getByRole('menuitem', { name: '退出登录' }))
    const logoutDlg = await screen.findByRole('alertdialog', { name: '退出登录' })
    expect(logoutDlg).toHaveTextContent('尚有未发送的内容')
    expect(signOut).toHaveBeenCalledTimes(1)
    const confirmLogout = within(logoutDlg).getByRole('button', { name: '退出登录' })
    expect(confirmLogout).toHaveClass('btn-primary', 'danger')
    await user.click(confirmLogout)
    expect(signOut).toHaveBeenCalledTimes(2)
  })

  it.each([' '.repeat(8), '\u001c'.repeat(8)])('rejects Java blank passwords locally in both dialogs %#', async (blank) => {
    const user = userEvent.setup()
    mockedRequest.mockImplementation((async (endpoint: string) => {
      if (endpoint === 'GET /api/users') return USER_LIST
      return {}
    }) as unknown as typeof request)
    renderWithQuery(
      <AccountContext.Provider value={{ user: ADMIN_ACCOUNT, refresh: async () => {}, signOut: async () => {} }}>
        <AccountMenu />
        <UsersPage />
      </AccountContext.Provider>,
    )

    await user.click(screen.getByRole('button', { name: 'admin' }))
    await user.click(screen.getByRole('menuitem', { name: '修改密码' }))
    await user.type(screen.getByLabelText('当前密码'), 'oldpass123')
    await user.type(screen.getByLabelText('新密码'), blank)
    await user.type(screen.getByLabelText('确认新密码'), blank)
    await user.click(screen.getByRole('button', { name: '保存' }))
    expect(screen.getByText(/密码.*8–128/)).toBeInTheDocument()
    expect(mockedRequest).not.toHaveBeenCalledWith('PUT /api/auth/password', expect.anything())
    await user.click(within(screen.getByRole('dialog', { name: '修改密码' })).getByRole('button', { name: '取消' }))

    await screen.findByRole('button', { name: '新建用户' })
    await user.click(screen.getByRole('button', { name: '新建用户' }))
    await user.type(screen.getByLabelText('用户名'), 'alice')
    await user.type(screen.getByLabelText('密码'), blank)
    await user.click(screen.getByRole('button', { name: '保存' }))
    expect(mockedRequest).not.toHaveBeenCalledWith('POST /api/users', expect.anything())
  })

  it.each(['\u00a0'.repeat(8), '  middle  '])('submits Java nonblank passwords unchanged %#', async (password) => {
    const user = userEvent.setup()
    mockedRequest.mockImplementation(async (endpoint: string) => endpoint === 'GET /api/users' ? USER_LIST : USER_LIST[1])
    renderWithQuery(
      <AccountContext.Provider value={{ user: ADMIN_ACCOUNT, refresh: async () => {}, signOut: async () => {} }}>
        <UsersPage />
      </AccountContext.Provider>,
    )
    await user.click(screen.getByRole('button', { name: '新建用户' }))
    await user.type(screen.getByLabelText('用户名'), 'alice')
    await user.type(screen.getByLabelText('密码'), password)
    await user.click(screen.getByRole('button', { name: '保存' }))
    expect(mockedRequest).toHaveBeenCalledWith('POST /api/users', { body: { username: 'alice', role: 'USER', password } })
  })

  it('retries only reads after saving self and failing account refresh', async () => {
    const user = userEvent.setup()
    const saved = { ...USER_LIST[0], username: 'renamed' }
    let writes = 0
    let fail = true
    mockedRequest.mockImplementation(async (endpoint: string) => {
      if (endpoint === 'GET /api/users') return writes ? [saved] : USER_LIST
      if (endpoint === 'PATCH /api/users/{id}') {
        writes++
        return saved
      }
      if (endpoint === 'GET /api/auth/me') {
        if (writes && fail) throw new Error('offline')
        return writes ? saved : ADMIN_ACCOUNT
      }
      throw new Error(`Unexpected: ${endpoint}`)
    })
    renderWithQuery(<AccountProvider><AccountMenu /><UsersPage /></AccountProvider>)
    await user.click(await screen.findByRole('button', { name: '编辑 admin' }))
    await user.clear(screen.getByLabelText('用户名'))
    await user.type(screen.getByLabelText('用户名'), saved.username)
    await user.click(screen.getByRole('button', { name: '保存' }))
    expect(screen.queryByRole('dialog')).toBeNull()
    const message = '已保存更改，但未能同步当前账号。'
    expect(await screen.findByText(message)).toBeVisible()
    fail = false
    await user.click(screen.getByRole('button', { name: '重试' }))
    expect(await screen.findByRole('button', { name: 'renamed' })).toBeVisible()
    expect(await screen.findByRole('button', { name: '编辑 renamed' })).toBeVisible()
    expect(screen.queryByText(message)).toBeNull()
    expect(writes).toBe(1)
  })

  it('UsersPage lists users, retries errors, validates/creates user, handles USERNAME_EXISTS/LAST_ADMIN, and confirms disable', async () => {
    const user = userEvent.setup()
    const refresh = vi.fn().mockResolvedValue(undefined)
    let listShouldFail = true
    mockedRequest.mockImplementation((async (endpoint: string) => {
      if (endpoint === 'GET /api/users') {
        if (listShouldFail) throw new Error('users load failed')
        return USER_LIST
      }
      if (endpoint === 'POST /api/users') {
        throw new ApiError('exists', 409, 'USERNAME_EXISTS', undefined, 'USERNAME_EXISTS')
      }
      if (endpoint === 'PATCH /api/users/{id}') {
        throw new ApiError('last admin', 409, 'LAST_ADMIN', undefined, 'LAST_ADMIN')
      }
      return {}
    }) as unknown as typeof request)

    renderWithQuery(
      <AccountContext.Provider value={{ user: ADMIN_ACCOUNT, refresh, signOut: async () => {} }}>
        <UsersPage />
      </AccountContext.Provider>,
    )

    expect(await screen.findByText('users load failed')).toBeInTheDocument()
    listShouldFail = false
    await user.click(screen.getByRole('button', { name: '重试' }))
    expect(await screen.findByText('admin')).toBeInTheDocument()
    expect(screen.getByText('已停用')).toBeInTheDocument()

    // Create user: invalid username & short password validation, then USERNAME_EXISTS
    await user.click(screen.getByRole('button', { name: '新建用户' }))
    await user.type(screen.getByLabelText('用户名'), 'Invalid User!')
    await user.type(screen.getByLabelText('密码'), '123')
    await user.click(screen.getByRole('button', { name: '保存' }))
    expect(screen.getByText(/输入 1–32 个小写字母/)).toBeInTheDocument()
    expect(screen.getByText('密码须为 8–128 个字符，且不能全是空白。')).toBeInTheDocument()

    await user.clear(screen.getByLabelText('用户名'))
    await user.type(screen.getByLabelText('用户名'), 'alice')
    await user.clear(screen.getByLabelText('密码'))
    await user.type(screen.getByLabelText('密码'), 'password123')
    await user.click(screen.getByRole('button', { name: '保存' }))
    expect(await screen.findByText('该用户名已存在。')).toBeInTheDocument()

    // Successful create refreshes list
    mockedRequest.mockImplementation((async (endpoint: string) => {
      if (endpoint === 'POST /api/users') {
        return { id: '3', username: 'alice', role: 'USER', enabled: true, createdAt: 0 }
      }
      if (endpoint === 'GET /api/users') return USER_LIST
      if (endpoint === 'PATCH /api/users/{id}') {
        throw new ApiError('last admin', 409, 'LAST_ADMIN', undefined, 'LAST_ADMIN')
      }
      return {}
    }) as unknown as typeof request)
    await user.click(screen.getByRole('button', { name: '保存' }))
    await waitFor(() => expect(screen.queryByRole('dialog', { name: '新建用户' })).toBeNull())

    // Edit admin user -> disable triggers confirmation dialog -> LAST_ADMIN error
    await user.click(screen.getByRole('button', { name: '编辑 admin' }))
    await chooseSelectOption(user, '账号状态', '停用')
    await user.click(screen.getByRole('button', { name: '保存' }))
    expect(await screen.findByRole('alertdialog', { name: '停用账号' })).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '确认停用' }))
    expect(await screen.findByText('至少保留一名启用的管理员。')).toBeInTheDocument()

    // Successful self-update calls refresh()
    mockedRequest.mockImplementation((async (endpoint: string) => {
      if (endpoint === 'PATCH /api/users/{id}') {
        return { id: '1', username: 'admin', role: 'ADMIN', enabled: true, createdAt: 0 }
      }
      if (endpoint === 'GET /api/users') return USER_LIST
      return {}
    }) as unknown as typeof request)
    await chooseSelectOption(user, '账号状态', '启用')
    await user.click(screen.getByRole('button', { name: '保存' }))
    await waitFor(() => expect(refresh).toHaveBeenCalledTimes(1))
    fireEvent.keyDown(document, { key: 'Escape' })
  })

  it('UsersPage keeps the list through a failed reload and hides it once access is denied', async () => {
    let failure = new ApiError('temporarily unavailable', 503)
    let listed = false
    mockedRequest.mockImplementation((async () => {
      if (listed) throw failure
      listed = true
      return USER_LIST
    }) as unknown as typeof request)
    const { queryClient } = renderWithQuery(
      <AccountContext.Provider value={{ user: ADMIN_ACCOUNT, refresh: async () => {}, signOut: async () => {} }}>
        <UsersPage />
      </AccountContext.Provider>,
    )
    expect(await screen.findByText('bob')).toBeInTheDocument()

    await act(() => queryClient.refetchQueries())
    expect(await screen.findByText('temporarily unavailable')).toBeInTheDocument()
    expect(screen.getByText('bob')).toBeInTheDocument()

    failure = new ApiError('administrators only', 403)
    await act(() => queryClient.refetchQueries())
    expect(await screen.findByText('administrators only')).toBeInTheDocument()
    expect(screen.queryByText('bob')).toBeNull()
  })

  it('closes daemonConnections on session expiry and sign-out while preserving drafts on same-account relogin', async () => {
    const user = userEvent.setup()
    let signedIn = true
    mockedRequest.mockImplementation(async (endpoint: string) => {
      if (endpoint === 'GET /api/auth/me') {
        if (!signedIn) {
          throw new ApiError('unauthorized', 401, 'NOT_AUTHENTICATED', undefined, 'NOT_AUTHENTICATED')
        }
        return ADMIN_ACCOUNT
      }
      if (endpoint === 'POST /api/auth/login') {
        signedIn = true
        return undefined
      }
      if (endpoint === 'POST /api/auth/logout') {
        signedIn = false
        return undefined
      }
      throw new Error(`Unexpected: ${endpoint}`)
    })

    const closeAllSpy = vi.spyOn(daemonConnections, 'closeAll')
    const onClearSession = vi.fn(() => interactionDraftStore.clear())
    const interactionId = 'int-preserve-1'
    const threadId = 'th-preserve-1'
    interactionDraftStore.updateQuestionDraft(interactionId, 0, () => ({
      selectedLabels: ['Option A'],
      customText: 'unsent answer',
    }))
    await saveBoundPendingMessage(ADMIN_ACCOUNT.id, threadId, {
      threadId,
      turnRequest: {
        expectedHeadEntryId: 'entry-1',
        agentId: 'agent-1',
        contents: [{ type: 'TEXT', text: 'pending message' }],
      },
      idempotencyKey: 'idem-1',
      localDraft: [{ partId: 'p-1', type: 'text', text: 'pending message' }],
    })

    function Probe() {
      const { user: account, signOut } = useAccount()
      return (
        <div>
          <span data-testid="who">{account?.username}</span>
          <button type="button" onClick={() => void signOut()}>logout</button>
        </div>
      )
    }

    try {
      renderWithQuery(
        <AccountProvider onClearSession={onClearSession}>
          <Probe />
        </AccountProvider>,
      )
      expect(await screen.findByTestId('who')).toHaveTextContent('admin')
      expect(closeAllSpy).not.toHaveBeenCalled()

      // Session expiry must release daemonConnections immediately without wiping drafts.
      act(() => { sessionExpiry.dispatchEvent(new Event('expired')) })
      const relogin = within(await screen.findByRole('dialog', { name: '登录已失效' }))
      expect(closeAllSpy).toHaveBeenCalledTimes(1)
      expect(onClearSession).not.toHaveBeenCalled()
      expect(interactionDraftStore.getDraft(interactionId)?.questionDrafts[0]?.customText).toBe('unsent answer')
      expect((await loadBoundPendingMessage(ADMIN_ACCOUNT.id, threadId)).pending?.idempotencyKey).toBe('idem-1')

      // Same-account relogin keeps both in-memory and persistent drafts intact.
      await user.type(relogin.getByLabelText('密码'), 'password123')
      await user.click(relogin.getByRole('button', { name: '登录' }))
      await waitFor(() => expect(screen.queryByRole('dialog', { name: '登录已失效' })).toBeNull())
      expect(interactionDraftStore.getDraft(interactionId)?.questionDrafts[0]?.customText).toBe('unsent answer')
      expect((await loadBoundPendingMessage(ADMIN_ACCOUNT.id, threadId)).pending?.idempotencyKey).toBe('idem-1')

      // Explicit sign-out closes daemonConnections and invokes clear-session cleanup (wiping un-scoped memory drafts).
      await user.click(screen.getByRole('button', { name: 'logout' }))
      expect(await screen.findByRole('button', { name: '登录' })).toBeInTheDocument()
      expect(closeAllSpy).toHaveBeenCalledTimes(2)
      expect(onClearSession).toHaveBeenCalledTimes(1)
      expect(interactionDraftStore.getDraft(interactionId)).toBeUndefined()
      // User-scoped persistent pending message remains isolated by userId rather than destroyed.
      expect((await loadBoundPendingMessage(ADMIN_ACCOUNT.id, threadId)).pending?.idempotencyKey).toBe('idem-1')
    } finally {
      closeAllSpy.mockRestore()
      await clearBoundPendingMessage(ADMIN_ACCOUNT.id, threadId, 'idem-1')
      interactionDraftStore.clear()
    }
  })

  it('AppProviders wires clear-session cleanup for 401 refresh and closes daemonConnections before cross-account reload', async () => {
    const user = userEvent.setup()
    const reload = vi.fn()
    const originalLocation = window.location
    Object.defineProperty(window, 'location', {
      configurable: true,
      value: { ...originalLocation, reload },
    })
    const BOB_ACCOUNT: StudioAccountDTO = { id: '2', username: 'bob', role: 'USER' }
    let currentAccount: StudioAccountDTO | null = ADMIN_ACCOUNT
    mockedRequest.mockImplementation(async (endpoint: string) => {
      if (endpoint === 'GET /api/auth/me') {
        if (!currentAccount) {
          throw new ApiError('unauthorized', 401, 'NOT_AUTHENTICATED', undefined, 'NOT_AUTHENTICATED')
        }
        return currentAccount
      }
      if (endpoint === 'POST /api/auth/login') {
        currentAccount = ADMIN_ACCOUNT
        return undefined
      }
      throw new Error(`Unexpected: ${endpoint}`)
    })

    const closeAllSpy = vi.spyOn(daemonConnections, 'closeAll')
    const interactionId = 'int-refresh-1'
    interactionDraftStore.updateQuestionDraft(interactionId, 0, () => ({
      selectedLabels: ['Yes'],
      customText: 'draft before 401',
    }))

    function Probe() {
      const { user: account, refresh } = useAccount()
      return (
        <div>
          <span data-testid="who">{account?.username}</span>
          <button type="button" onClick={() => void refresh()}>refresh</button>
        </div>
      )
    }

    try {
      render(<AppProviders><Probe /></AppProviders>)
      expect(await screen.findByTestId('who')).toHaveTextContent('admin')

      // 401 refresh transitions to signed-out, closes daemonConnections and clears unscoped memory drafts via AppProviders.
      currentAccount = null
      await user.click(screen.getByRole('button', { name: 'refresh' }))
      expect(await screen.findByRole('button', { name: '登录' })).toBeInTheDocument()
      expect(closeAllSpy).toHaveBeenCalledTimes(1)
      expect(interactionDraftStore.getDraft(interactionId)).toBeUndefined()

      // Sign back in as admin, then simulate cross-account cookie switch on refresh -> closeAll before hard reload.
      await user.clear(screen.getByLabelText('用户名'))
      await user.type(screen.getByLabelText('用户名'), 'admin')
      await user.type(screen.getByLabelText('密码'), 'password123')
      await user.click(screen.getByRole('button', { name: '登录' }))
      expect(await screen.findByTestId('who')).toHaveTextContent('admin')

      currentAccount = BOB_ACCOUNT
      await user.click(screen.getByRole('button', { name: 'refresh' }))
      await waitFor(() => expect(reload).toHaveBeenCalledTimes(1))
      expect(closeAllSpy).toHaveBeenCalledTimes(2)
    } finally {
      closeAllSpy.mockRestore()
      interactionDraftStore.clear()
      Object.defineProperty(window, 'location', {
        configurable: true,
        value: originalLocation,
      })
    }
  })
})
