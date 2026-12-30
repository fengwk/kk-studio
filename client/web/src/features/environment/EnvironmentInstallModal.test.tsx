import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
import { EnvironmentInstallModal } from './EnvironmentInstallModal'
import { environmentService } from '@/features/environment/environment-service'
import { copyTextToClipboard } from '@/shared/lib/clipboard'
import { ApiError, url } from '@/shared/api/client'
import { chooseSelectOption } from '@/test-support/chooseSelectOption'
import { testEnvironment } from '@/test-support/environment-test-fixtures'

vi.mock('@/features/environment/environment-service', () => ({
  environmentService: {
    getEnvironment: vi.fn(),
    createBindCode: vi.fn(),
  },
}))
vi.mock('@/shared/lib/clipboard', () => ({ copyTextToClipboard: vi.fn() }))

const card = testEnvironment({ id: '30', name: 'box', version: '7', status: 'OFFLINE' })
const copyInstall = () => screen.getByRole('button', { name: '复制安装命令' })
const copyUninstall = () => screen.getByRole('button', { name: '复制卸载命令' })
const commandLabel = '安装命令'

function open(options: { uninstall?: boolean; environment?: typeof card } = {}) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const close = vi.fn()
  const view = render(
    <QueryClientProvider client={queryClient}>
      <EnvironmentInstallModal environment={options.environment ?? card} uninstall={options.uninstall} onClose={close} />
    </QueryClientProvider>,
  )
  return { ...view, close, queryClient }
}

function installCommandUrl(os: 'linux' | 'macos' | 'windows', origin = window.location.origin) {
  return `${origin}${url('GET /api/platform/environments/{environmentId}/install-script', {
    path: { environmentId: '30' }, query: { os },
  })}`
}

function expectedInstallCommand(os: 'linux' | 'macos', code: string, origin = window.location.origin) {
  return `(set -o pipefail; curl -fsSL $'${installCommandUrl(os, origin)}' | KK_STUDIO_BIND_CODE=$'${code}' bash -s -- --env $'abc00000-0000-4000-8000-000000000001.30')`
}

describe('EnvironmentInstallModal', () => {
  beforeEach(() => {
    vi.resetAllMocks()
    vi.mocked(environmentService.createBindCode).mockResolvedValue({ code: 'bind-secret', expiresAt: Date.now() + 1_800_000 })
    vi.mocked(environmentService.getEnvironment).mockResolvedValue(card)
    vi.mocked(copyTextToClipboard).mockResolvedValue(true)
  })

  it('opens without issuing a code or showing an install command', () => {
    open()
    const dialog = screen.getByRole('dialog')
    expect(dialog).toHaveTextContent('请勿分享这条命令。')
    expect(within(dialog).getByRole('button', { name: '复制安装命令' })).toBeEnabled()
    expect(within(dialog).getByRole('status')).toHaveTextContent('正在等待连接')
    expect(within(dialog).queryByRole('textbox', { name: commandLabel })).toBeNull()
    expect(environmentService.createBindCode).not.toHaveBeenCalled()
    expect(copyTextToClipboard).not.toHaveBeenCalled()
  })

  it('keeps the install action pending until a fresh code is issued', async () => {
    let resolveCode!: (value: { code: string; expiresAt: number }) => void
    vi.mocked(environmentService.createBindCode).mockReturnValueOnce(new Promise((resolve) => { resolveCode = resolve }))
    const user = userEvent.setup()
    open()
    await user.click(copyInstall())
    expect(environmentService.createBindCode).toHaveBeenCalledWith('30', '7')
    expect(copyInstall()).toBeDisabled()
    expect(screen.getByRole('button', { name: '操作系统' })).toBeDisabled()
    expect(copyTextToClipboard).not.toHaveBeenCalled()
    await act(async () => { resolveCode({ code: 'fresh-code', expiresAt: Date.now() + 1_800_000 }) })
    expect(await screen.findByRole('textbox', { name: commandLabel })).toHaveValue(
      expectedInstallCommand('linux', 'fresh-code'),
    )
    expect(copyInstall()).toBeEnabled()
  })

  it('does not write to the clipboard if the dialog unmounts during issuance', async () => {
    let resolveCode!: (value: { code: string; expiresAt: number }) => void
    vi.mocked(environmentService.createBindCode).mockReturnValueOnce(new Promise((resolve) => { resolveCode = resolve }))
    const user = userEvent.setup()
    const { unmount } = open()
    await user.click(copyInstall())
    expect(environmentService.createBindCode).toHaveBeenCalledTimes(1)
    unmount()
    await act(async () => { resolveCode({ code: 'fresh-code', expiresAt: Date.now() + 1_800_000 }) })
    expect(copyTextToClipboard).not.toHaveBeenCalled()
  })

  it.each([
    ['zh-CN', '复制安装命令', '安装命令', '关闭通知', '安装命令已复制。绑定码自签发起 30 分钟内有效。'],
    ['en-US', 'Copy install command', 'Install command', 'Dismiss notification', 'Install command copied. The bind code is valid for 30 minutes from issuance.'],
  ] as const)('copies the command containing the newly issued code just before expiry (%s)', async (locale, copy, label, dismiss, message) => {
    setLocale(locale)
    const user = userEvent.setup()
    const expiresAt = Date.now() + 1_800_000
    vi.mocked(environmentService.createBindCode).mockResolvedValueOnce({ code: 'bind-secret', expiresAt })
    let finish!: (copied: boolean) => void
    vi.mocked(copyTextToClipboard).mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
    open()
    await user.click(screen.getByRole('button', { name: copy }))
    const command = expectedInstallCommand('linux', 'bind-secret')
    expect(environmentService.createBindCode).toHaveBeenCalledExactlyOnceWith('30', '7')
    expect(vi.mocked(copyTextToClipboard)).toHaveBeenCalledExactlyOnceWith(command, { shouldFallback: expect.any(Function) })
    const clock = vi.spyOn(Date, 'now').mockReturnValue(expiresAt - 1)
    try {
      await act(async () => { finish(true) })
      expect(screen.getByText(message)).toBeInTheDocument()
      expect(screen.getByRole('textbox', { name: label })).toHaveValue(command)
      await user.click(screen.getByRole('button', { name: dismiss }))
      expect(screen.queryByText(message)).not.toBeInTheDocument()
      expect(screen.getByRole('textbox', { name: label })).toHaveValue(command)
    } finally {
      clock.mockRestore()
    }
  })

  it('keeps the command available for inline retry when automatic copying fails', async () => {
    vi.mocked(copyTextToClipboard).mockResolvedValueOnce(false).mockResolvedValueOnce(true)
    const user = userEvent.setup()
    open()
    await user.click(copyInstall())
    const command = expectedInstallCommand('linux', 'bind-secret')
    expect(await screen.findByRole('alert')).toHaveTextContent('请使用命令旁的复制按钮。')
    expect(screen.getByRole('textbox', { name: commandLabel })).toHaveValue(command)
    await user.click(screen.getByRole('button', { name: '复制命令' }))
    expect(vi.mocked(copyTextToClipboard).mock.calls.map(([value]) => value)).toEqual([command, command])
    expect(environmentService.createBindCode).toHaveBeenCalledExactlyOnceWith('30', '7')
  })

  it('blocks expired copies even before the timer runs and rejects already expired issuance', async () => {
    vi.useFakeTimers({ now: 1_800_000_000_000 })
    try {
      const expiresAt = Date.now() + 1000
      vi.mocked(environmentService.createBindCode).mockResolvedValue({ code: 'first-code', expiresAt })
      open()
      await act(async () => { copyInstall().click() })
      vi.setSystemTime(expiresAt)
      await act(async () => { screen.getByRole('button', { name: '复制命令' }).click() })
      expect(screen.getByRole('alert')).toHaveTextContent('已过期')
      await act(async () => { copyInstall().click() })
      expect(environmentService.createBindCode).toHaveBeenCalledTimes(2)
      expect(copyTextToClipboard).toHaveBeenCalledTimes(1)
      expect(screen.queryByRole('textbox', { name: commandLabel })).toBeNull()
      expect(screen.getByRole('alert')).toHaveTextContent('已过期')
    } finally {
      vi.useRealTimers()
    }
  })

  it('rechecks the deadline before a pending inline copy can fall back', async () => {
    vi.useFakeTimers({ now: 1_800_000_000_000 })
    try {
      const expiresAt = Date.now() + 1000
      vi.mocked(environmentService.createBindCode).mockResolvedValue({ code: 'first-code', expiresAt })
      open()
      await act(async () => { copyInstall().click() })
      let finish!: (copied: boolean) => void
      vi.mocked(copyTextToClipboard).mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
      vi.setSystemTime(expiresAt - 1)
      await act(async () => { screen.getByRole('button', { name: '复制命令' }).click() })
      const shouldFallback = vi.mocked(copyTextToClipboard).mock.calls[1]?.[1]?.shouldFallback
      expect(shouldFallback?.()).toBe(true)
      // 只拨墙钟，不执行撤下命令的定时器。
      vi.setSystemTime(expiresAt)
      expect(shouldFallback?.()).toBe(false)
      await act(async () => { finish(false) })
    } finally {
      vi.useRealTimers()
    }
  })

  it('retires the command at the issued deadline until explicit reissue', async () => {
    vi.useFakeTimers({ now: 1_800_000_000_000 })
    try {
      vi.mocked(environmentService.createBindCode)
        .mockResolvedValueOnce({ code: 'first-code', expiresAt: Date.now() + 5000 })
        .mockResolvedValueOnce({ code: 'second-code', expiresAt: Date.now() + 10000 })
      open()
      await act(async () => { copyInstall().click() })
      await act(async () => { await vi.advanceTimersByTimeAsync(4999) })
      const inline = () => screen.getByRole('button', { name: '复制命令' })
      await act(async () => { inline().click() })
      expect(vi.mocked(copyTextToClipboard).mock.calls[1]?.[0]).toBe(expectedInstallCommand('linux', 'first-code'))
      await act(async () => { await vi.advanceTimersByTimeAsync(1) })
      expect(screen.queryByRole('button', { name: '复制命令' })).toBeNull()
      expect(screen.queryByRole('textbox', { name: commandLabel })).toBeNull()
      expect(screen.getByRole('alert')).toHaveTextContent('已过期')
      expect(environmentService.createBindCode).toHaveBeenCalledTimes(1)
      await act(async () => { copyInstall().click() })
      await act(async () => { inline().click() })
      expect(environmentService.createBindCode).toHaveBeenCalledTimes(2)
      const next = expectedInstallCommand('linux', 'second-code')
      expect(vi.mocked(copyTextToClipboard).mock.calls.slice(2).map(([text]) => text)).toEqual([next, next])
    } finally {
      vi.useRealTimers()
    }
  })

  it('replaces the command with a newly issued code on another main click', async () => {
    vi.mocked(environmentService.createBindCode)
      .mockResolvedValueOnce({ code: 'first-code', expiresAt: Date.now() + 1_800_000 })
      .mockResolvedValueOnce({ code: 'second-code', expiresAt: Date.now() + 1_800_000 })
    const user = userEvent.setup()
    open()
    await user.click(copyInstall())
    expect(screen.getByRole('textbox', { name: commandLabel })).toHaveValue(expectedInstallCommand('linux', 'first-code'))
    await user.click(copyInstall())
    expect(screen.getByRole('textbox', { name: commandLabel })).toHaveValue(expectedInstallCommand('linux', 'second-code'))
    expect(environmentService.createBindCode).toHaveBeenNthCalledWith(1, '30', '7')
    expect(environmentService.createBindCode).toHaveBeenNthCalledWith(2, '30', '7')
    expect(vi.mocked(copyTextToClipboard).mock.calls.map(([value]) => value)).toEqual([
      expectedInstallCommand('linux', 'first-code'), expectedInstallCommand('linux', 'second-code'),
    ])
  })

  // Install and uninstall commands both target the Studio host on LAN HTTP.
  it.each([
    {
      locale: 'en-US',
      os: 'Operating system',
      https: 'To connect another computer, open Studio over HTTPS',
      install: 'Copy install command',
      uninstall: 'Copy uninstall command for Studio host',
    },
    {
      locale: 'zh-CN',
      os: '操作系统',
      https: '要连接其他电脑，请通过 HTTPS 打开 Studio',
      install: '复制安装命令',
      uninstall: '复制用于 Studio 主机的卸载命令',
    },
  ] as const)('uses Studio-host commands on untrusted HTTP ($locale)', async (copy) => {
    setLocale(copy.locale)
    const realWindow = window
    vi.stubGlobal('window', new Proxy(realWindow, {
      get(target, property) {
        if (property === 'location') {
          return { origin: 'http://untrusted.example:5173', port: '5173' }
        }
        const value = Reflect.get(target, property, target)
        return typeof value === 'function' ? value.bind(target) : value
      },
    }))
    try {
      const user = userEvent.setup()
      const origin = 'http://localhost:5173'
      const installView = open()
      const dialog = screen.getByRole('dialog')
      expect(within(dialog).getByRole('alert')).toHaveTextContent(copy.https)
      expect(dialog).not.toHaveTextContent('untrusted.example')
      await chooseSelectOption(user, copy.os, 'macOS')
      await user.click(within(dialog).getByRole('button', { name: copy.install }))
      installView.unmount()

      open({ uninstall: true })
      expect(screen.getByRole('alert')).toHaveTextContent('HTTPS')
      await chooseSelectOption(user, copy.os, 'Linux')
      await user.click(screen.getByRole('button', { name: copy.uninstall }))
      const uninstallUrl = `${origin}${url('GET /api/platform/environments/{environmentId}/uninstall-script', {
        path: { environmentId: '30' }, query: { os: 'linux' },
      })}`
      expect(vi.mocked(copyTextToClipboard).mock.calls).toEqual([
        [expectedInstallCommand('macos', 'bind-secret', origin), { shouldFallback: expect.any(Function) }],
        [`(set -o pipefail; curl -fsSL $'${uninstallUrl}' | bash -s -- --env $'abc00000-0000-4000-8000-000000000001.30')`, { shouldFallback: expect.any(Function) }],
      ])
      expect(environmentService.createBindCode).toHaveBeenCalledExactlyOnceWith('30', '7')
    } finally {
      vi.unstubAllGlobals()
      setLocale('zh-CN')
    }
  })

  it('refreshes the expected version after a conflict and then follows live changes', async () => {
    const user = userEvent.setup()
    vi.mocked(environmentService.createBindCode).mockRejectedValueOnce(
      new ApiError('conflict', 409, 'version_conflict', undefined, undefined, 'environment changed'),
    )
    const { rerender, queryClient, close } = open()
    await user.click(copyInstall())
    const conflict = await screen.findByRole('alertdialog', { name: '数据已发生变化' })
    vi.mocked(environmentService.getEnvironment).mockResolvedValue({ ...card, version: '12' })
    await user.click(within(conflict).getByRole('button', { name: '刷新' }))
    await waitFor(() => expect(screen.queryByRole('alertdialog')).toBeNull())
    await user.click(copyInstall())
    expect(environmentService.createBindCode).toHaveBeenLastCalledWith('30', '12')

    rerender(
      <QueryClientProvider client={queryClient}>
        <EnvironmentInstallModal environment={{ ...card, version: '13' }} onClose={close} />
      </QueryClientProvider>,
    )
    await user.click(copyInstall())
    expect(environmentService.createBindCode).toHaveBeenLastCalledWith('30', '13')
  })

  it('lets the user try again when issuance fails without copying a command', async () => {
    vi.mocked(environmentService.createBindCode).mockRejectedValueOnce(new Error('请求失败'))
    const user = userEvent.setup()
    open()
    await user.click(copyInstall())
    expect(await screen.findByRole('alert')).toHaveTextContent('请求失败')
    expect(screen.queryByRole('textbox', { name: commandLabel })).not.toBeInTheDocument()
    expect(copyTextToClipboard).not.toHaveBeenCalled()
    expect(copyInstall()).toBeEnabled()
  })

  it('reports a failed conflict refresh without leaving the install dialog blocked', async () => {
    vi.mocked(environmentService.createBindCode).mockRejectedValueOnce(
      new ApiError('conflict', 409, 'version_conflict', undefined, undefined, 'environment changed'),
    )
    vi.mocked(environmentService.getEnvironment).mockRejectedValueOnce(new Error('刷新失败'))
    const user = userEvent.setup()
    open()
    await user.click(copyInstall())
    const conflict = await screen.findByRole('alertdialog', { name: '数据已发生变化' })
    await user.click(within(conflict).getByRole('button', { name: '刷新' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('刷新失败')
    expect(screen.queryByRole('alertdialog')).not.toBeInTheDocument()
    expect(copyInstall()).toBeEnabled()
    expect(copyTextToClipboard).not.toHaveBeenCalled()
  })

  it('copies an uninstall command without credentials or API calls and supports optional card data deletion', async () => {
    const user = userEvent.setup()
    open({ uninstall: true })
    const deleteCheckbox = screen.getByRole('checkbox', { name: '同时删除本机卡片目录' })
    expect(deleteCheckbox).not.toBeChecked()
    await user.click(copyUninstall())
    expect(await screen.findByText('卸载命令已复制。')).toBeInTheDocument()
    expect(environmentService.createBindCode).not.toHaveBeenCalled()
    expect(vi.mocked(copyTextToClipboard).mock.calls[0]![0]).not.toContain('code=')
    expect(vi.mocked(copyTextToClipboard).mock.calls[0]![0]).not.toContain('deleteCardData')

    await user.click(deleteCheckbox)
    expect(deleteCheckbox).toBeChecked()
    await user.click(copyUninstall())
    expect(vi.mocked(copyTextToClipboard).mock.calls[1]![0]).toContain('deleteCardData=true')
  })

  it('keeps the uninstall clipboard error instead of offering an install copy button', async () => {
    vi.mocked(copyTextToClipboard).mockResolvedValueOnce(false)
    const user = userEvent.setup()
    open({ uninstall: true })
    await user.click(copyUninstall())
    expect(await screen.findByRole('alert')).toHaveTextContent('复制失败，请检查剪贴板权限后重试。')
    expect(screen.queryByRole('textbox', { name: commandLabel })).not.toBeInTheDocument()
  })

  it('keeps install labels localized', () => {
    setLocale('en-US')
    try {
      open()
      const dialog = screen.getByRole('dialog', { name: 'Install / Overwrite' })
      expect(within(dialog).getByRole('button', { name: 'Copy install command' })).toBeInTheDocument()
      expect(dialog).toHaveTextContent('Run the install command in a terminal on the computer you want to connect. Keep this command private.')
    } finally {
      setLocale('zh-CN')
    }
  })
})
