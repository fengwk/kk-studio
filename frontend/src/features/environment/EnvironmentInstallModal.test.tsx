import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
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

const card = testEnvironment({ id: 'env-1', name: 'box', version: '7', status: 'OFFLINE', ready: false })
const copyInstall = () => screen.getByRole('button', { name: '复制安装命令' })
const issueBindCode = () => screen.getByRole('button', { name: '签发绑定码' })
const copyUninstall = () => screen.getByRole('button', { name: '复制卸载命令' })

function open(options: { uninstall?: boolean; environment?: typeof card } = {}) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const close = vi.fn()
  const view = render(
    <QueryClientProvider client={queryClient}>
      <EnvironmentInstallModal environment={options.environment ?? card} uninstall={options.uninstall} onClose={close} />
    </QueryClientProvider>,
  )
  return { ...view, close }
}

function installCommandUrl(os: 'linux' | 'macos' | 'windows', origin = window.location.origin) {
  return `${origin}${url('GET /api/platform/environments/{environmentId}/install-script', {
    path: { environmentId: 'env-1' }, query: { os },
  })}`
}

describe('EnvironmentInstallModal', () => {
  beforeEach(() => {
    vi.resetAllMocks()
    vi.mocked(environmentService.createBindCode).mockResolvedValue({ code: 'bind-secret', expiresAt: Date.now() + 300_000 })
    vi.mocked(environmentService.getEnvironment).mockResolvedValue(card)
    vi.mocked(copyTextToClipboard).mockResolvedValue(true)
  })

  it('copies a credential-free installer command without issuing a bind code', async () => {
    const user = userEvent.setup()
    open()
    await chooseSelectOption(user, '操作系统', 'macOS')
    await user.click(copyInstall())
    expect(vi.mocked(copyTextToClipboard).mock.calls[0]![0]).toBe(
      `(set -o pipefail; curl -fsSL $'${installCommandUrl('macos')}' | bash)`,
    )
    expect(vi.mocked(copyTextToClipboard).mock.calls[0]![0]).not.toContain('code=')
    expect(environmentService.createBindCode).not.toHaveBeenCalled()
  })

  // The install-to-bind flow and uninstall must all work from the same Studio-host terminal.
  it.each([
    {
      locale: 'en-US',
      os: 'Operating system',
      https: 'For other hosts, open Studio over HTTPS',
      install: 'Copy installation command for Studio host',
      bind: 'Copy bind command for Studio host',
      uninstall: 'Copy uninstall command for Studio host',
    },
    {
      locale: 'zh-CN',
      os: '操作系统',
      https: '如需在其他主机上运行，请通过 HTTPS 打开 Studio',
      install: '复制用于 Studio 主机的安装命令',
      bind: '复制用于 Studio 主机的绑定命令',
      uninstall: '复制用于 Studio 主机的卸载命令',
    },
  ] as const)('copies all commands for the Studio host on untrusted HTTP ($locale)', async (copy) => {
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
      const bindCommand = `kk-cli daemon bind --studio ${origin} --env env-1`
      expect(dialog).toHaveTextContent(bindCommand)
      expect(dialog).not.toHaveTextContent('untrusted.example')
      await chooseSelectOption(user, copy.os, 'macOS')
      await user.click(within(dialog).getByRole('button', { name: copy.install }))
      await user.click(within(dialog).getByRole('button', { name: copy.bind }))
      installView.unmount()

      open({ uninstall: true })
      expect(screen.getByRole('alert')).toHaveTextContent(copy.https)
      await chooseSelectOption(user, copy.os, 'Linux')
      await user.click(screen.getByRole('button', { name: copy.uninstall }))
      const uninstallUrl = `${origin}${url('GET /api/platform/environments/{environmentId}/uninstall-script', {
        path: { environmentId: 'env-1' }, query: { os: 'linux' },
      })}`
      expect(vi.mocked(copyTextToClipboard).mock.calls).toEqual([
        [`(set -o pipefail; curl -fsSL $'${installCommandUrl('macos', origin)}' | bash)`],
        [bindCommand],
        [`(set -o pipefail; curl -fsSL $'${uninstallUrl}' | bash)`],
      ])
      expect(environmentService.createBindCode).not.toHaveBeenCalled()
    } finally {
      vi.unstubAllGlobals()
      setLocale('zh-CN')
    }
  })

  it('issues and displays a one-time code separately from the bind command', async () => {
    const user = userEvent.setup()
    open()
    await user.click(issueBindCode())
    expect(environmentService.createBindCode).toHaveBeenCalledWith('env-1', '7')
    const dialog = screen.getByRole('dialog')
    expect(await within(dialog).findByText('bind-secret')).toBeInTheDocument()
    expect(dialog).toHaveTextContent('kk-cli daemon bind --studio')
    expect(dialog).toHaveTextContent('--env env-1')
    expect(vi.mocked(copyTextToClipboard)).not.toHaveBeenCalled()
    await user.click(within(dialog).getByRole('button', { name: '复制绑定命令' }))
    expect(vi.mocked(copyTextToClipboard).mock.calls[0]![0]).toBe(
      `kk-cli daemon bind --studio ${window.location.origin} --env env-1`,
    )
    expect(await screen.findByText('绑定命令已复制。')).toBeInTheDocument()
  })

  // The code is ephemeral: the clock removes it without affecting the credential-free command.
  it('counts down and removes the expired code', async () => {
    vi.useFakeTimers()
    try {
      vi.mocked(environmentService.createBindCode).mockResolvedValueOnce({ code: 'one-time', expiresAt: Date.now() + 2000 })
      open()
      await act(async () => { fireEvent.click(issueBindCode()) })
      expect(screen.getByRole('timer')).toHaveTextContent('2 秒后过期')
      await act(async () => { await vi.advanceTimersByTimeAsync(1000) })
      expect(screen.getByRole('timer')).toHaveTextContent('1 秒后过期')
      await act(async () => { await vi.advanceTimersByTimeAsync(1000) })
      expect(screen.queryByText('one-time')).not.toBeInTheDocument()
      expect(screen.getByText('绑定码已过期，请签发新码。')).toBeInTheDocument()
      expect(screen.getByRole('button', { name: '复制绑定命令' })).toBeInTheDocument()
    } finally {
      vi.useRealTimers()
    }
  })

  it('refreshes the expected version after a bind-code conflict', async () => {
    const user = userEvent.setup()
    vi.mocked(environmentService.createBindCode).mockRejectedValueOnce(
      new ApiError('conflict', 409, 'version_conflict', undefined, undefined, 'environment changed'),
    )
    open()
    await user.click(issueBindCode())
    const conflict = await screen.findByRole('alertdialog', { name: '数据已发生变化' })
    vi.mocked(environmentService.getEnvironment).mockResolvedValue({ ...card, version: '12' })
    await user.click(within(conflict).getByRole('button', { name: '刷新' }))
    await waitFor(() => expect(screen.queryByRole('alertdialog')).toBeNull())
    await user.click(issueBindCode())
    expect(environmentService.createBindCode).toHaveBeenLastCalledWith('env-1', '12')
  })

  it('copies an uninstall command without credentials or API calls', async () => {
    const user = userEvent.setup()
    open({ uninstall: true })
    await user.click(copyUninstall())
    expect(await screen.findByText('卸载命令已复制。')).toBeInTheDocument()
    expect(environmentService.createBindCode).not.toHaveBeenCalled()
    expect(vi.mocked(copyTextToClipboard).mock.calls[0]![0]).not.toContain('code=')
  })

  it('keeps the bind workflow and labels localized', () => {
    setLocale('en-US')
    try {
      open()
      const dialog = screen.getByRole('dialog', { name: 'Install / Overwrite' })
      expect(within(dialog).getByRole('button', { name: 'Issue bind code' })).toBeInTheDocument()
      expect(dialog).toHaveTextContent('Install the daemon first, then issue a one-time bind code')
    } finally {
      setLocale('zh-CN')
    }
  })
})
