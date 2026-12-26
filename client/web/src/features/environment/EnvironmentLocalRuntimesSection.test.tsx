import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { EnvironmentLocalRuntimesSection } from '@/features/environment/EnvironmentLocalRuntimesSection'
import * as localResources from '@/features/environment/local-resources'
import type { LocalRuntime } from '@/features/environment/local-resources'
import { ApiError } from '@/shared/api/client'
import { chooseSelectOption } from '@/test-support/chooseSelectOption'
import { testEnvironment } from '@/test-support/environment-test-fixtures'
import type { EnvironmentDTO } from '@/shared/api/generated/contracts'

vi.mock('@/features/environment/local-resources', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/features/environment/local-resources')>()
  return {
    ...actual,
    listLocalRuntimes: vi.fn(),
    getLocalRuntimeInventory: vi.fn(),
  }
})

const listRuntimes = vi.mocked(localResources.listLocalRuntimes)
const getInventory = vi.mocked(localResources.getLocalRuntimeInventory)

function renderRuntimes(environment: EnvironmentDTO = testEnvironment()) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  return render(
    <QueryClientProvider client={queryClient}>
      <EnvironmentLocalRuntimesSection environment={environment} />
    </QueryClientProvider>,
  )
}

const claudeRuntime: LocalRuntime = {
  runtime: 'claude',
  version: '1.2.3',
  installed: true,
  supported: true,
  nativeAgent: true,
  probeFailed: false,
}

beforeEach(() => {
  vi.clearAllMocks()
})

describe('EnvironmentLocalRuntimesSection', () => {
  it('lists host runtimes with installation, support and native agent facts', async () => {
    listRuntimes.mockResolvedValue([
      claudeRuntime,
      {
        runtime: 'codex',
        version: '',
        installed: false,
        supported: true,
        nativeAgent: false,
        probeFailed: false,
      },
      {
        runtime: 'opencode',
        version: '',
        installed: false,
        supported: false,
        nativeAgent: false,
        probeFailed: true,
      },
    ])
    renderRuntimes()

    const region = screen.getByRole('region', { name: '本地运行时' })
    expect(await within(region).findByText('claude')).toBeInTheDocument()
    expect(listRuntimes).toHaveBeenCalledWith('env-1', expect.any(AbortSignal))
    expect(within(region).getByText('1.2.3')).toBeInTheDocument()
    expect(within(region).getByText('已安装')).toBeInTheDocument()
    expect(within(region).getAllByText('已支持')).toHaveLength(2)
    expect(within(region).getByText('原生 Agent')).toBeInTheDocument()
    expect(within(region).getByText('codex')).toBeInTheDocument()
    expect(within(region).getByText('未安装')).toBeInTheDocument()
    expect(within(region).getByText('检测失败')).toBeInTheDocument()
    expect(within(region).queryByText('不支持')).toBeNull()
    const failedItem = within(region).getByText('opencode').closest('li')!
    expect(within(failedItem).queryByText('未安装')).toBeNull()
    expect(within(region).queryByRole('checkbox')).toBeNull()
    expect(getInventory).not.toHaveBeenCalled()
  })

  it('distinguishes empty runtimes, offline environments and failed reads with retry', async () => {
    listRuntimes.mockResolvedValueOnce([])
    const empty = renderRuntimes()
    expect(await screen.findByText('未发现本地运行时')).toBeInTheDocument()
    empty.unmount()

    listRuntimes.mockClear()
    renderRuntimes(testEnvironment({ status: 'OFFLINE', ready: false }))
    expect(screen.getByText('环境离线，无法查询本地运行时')).toBeInTheDocument()
    expect(screen.queryByText('未发现本地运行时')).toBeNull()
    expect(listRuntimes).not.toHaveBeenCalled()
  })

  it('reports a failed runtime read and recovers through retry', async () => {
    const user = userEvent.setup()
    listRuntimes
      .mockRejectedValueOnce(new ApiError('boom', 500, 'internal'))
      .mockResolvedValueOnce([claudeRuntime])
    renderRuntimes()

    expect(await screen.findByText('本地运行时读取失败')).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '重试' }))
    expect(await screen.findByText('claude')).toBeInTheDocument()
    expect(listRuntimes).toHaveBeenCalledTimes(2)
  })

  it('queries runtime details only after an explicit click with an absolute cwd', async () => {
    const user = userEvent.setup()
    listRuntimes.mockResolvedValue([claudeRuntime])
    getInventory
      .mockResolvedValueOnce({
        status: 'ok',
        partial: true,
        items: [{ name: 'review', description: 'Review helper' }],
      })
      .mockResolvedValueOnce({ status: 'unsupported', partial: false, items: [] })
    renderRuntimes()
    const region = screen.getByRole('region', { name: '本地运行时' })
    await within(region).findByText('claude')
    expect(getInventory).not.toHaveBeenCalled()

    await user.click(within(region).getByRole('button', { name: '查看 claude 详情' }))
    expect(getInventory).not.toHaveBeenCalled()
    expect(within(region).getByLabelText('工作目录')).toBeInTheDocument()

    await user.click(within(region).getByRole('button', { name: '查询' }))
    expect(within(region).getByText('请输入绝对路径作为工作目录。')).toBeInTheDocument()
    expect(getInventory).not.toHaveBeenCalled()

    const cwdInput = within(region).getByLabelText('工作目录')
    await user.type(cwdInput, 'relative/project')
    await user.click(within(region).getByRole('button', { name: '查询' }))
    expect(getInventory).not.toHaveBeenCalled()

    await user.clear(cwdInput)
    await user.type(cwdInput, '/work/project')
    await user.click(within(region).getByRole('button', { name: '查询' }))
    expect(getInventory).toHaveBeenCalledWith(
      'env-1',
      'claude',
      { cwd: '/work/project', kind: 'skills' },
      expect.any(AbortSignal),
    )
    expect(await within(region).findByText('review')).toBeInTheDocument()
    expect(within(region).getByText('Review helper')).toBeInTheDocument()
    expect(within(region).getByText('部分结果')).toBeInTheDocument()

    await chooseSelectOption(user, '查询类型', '模型', within(region))
    expect(within(region).queryByText('review')).toBeNull()
    expect(getInventory).toHaveBeenCalledTimes(1)
    await user.click(within(region).getByRole('button', { name: '查询' }))
    expect(getInventory).toHaveBeenLastCalledWith(
      'env-1',
      'claude',
      { cwd: '/work/project', kind: 'models' },
      expect.any(AbortSignal),
    )
    expect(
      await within(region).findByText('当前运行时不支持该查询'),
    ).toBeInTheDocument()
  })

  it('shows explicit query failures and unavailable native query status', async () => {
    const user = userEvent.setup()
    listRuntimes.mockResolvedValue([claudeRuntime])
    getInventory
      .mockRejectedValueOnce(new ApiError('failed', 500, 'internal', undefined, undefined, 'probe timed out'))
      .mockResolvedValueOnce({ status: 'unavailable', partial: false, items: [] })
    renderRuntimes()
    const region = screen.getByRole('region', { name: '本地运行时' })
    await within(region).findByText('claude')
    await user.click(within(region).getByRole('button', { name: '查看 claude 详情' }))
    await user.type(within(region).getByLabelText('工作目录'), '/work/project')
    await user.click(within(region).getByRole('button', { name: '查询' }))

    expect(await within(region).findByText('probe timed out')).toBeInTheDocument()
    expect(within(region).getByRole('alert')).toHaveTextContent('probe timed out')

    await user.click(within(region).getByRole('button', { name: '查询' }))
    expect(await within(region).findByText('原生查询不可用')).toBeInTheDocument()
    expect(getInventory).toHaveBeenCalledTimes(2)
  })
})
