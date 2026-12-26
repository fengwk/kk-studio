import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, render, renderHook, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { MemoryRouter, Route, Routes } from 'react-router'
import { ApiError } from '@/shared/api/client'
import { queryKeys } from '@/shared/lib/query-keys'
import { useSystemSettingsEditor } from '@/features/settings/useSystemSettingsEditor'
import type { PropsWithChildren } from 'react'
import { makeSettingsDto, makeSettingsSchema } from '@/test-support/settings-test-fixtures'
import { SettingsRoute } from '@/app/SettingsRoute'
import { AccountContext } from '@/features/account/account-context'
import { chooseSelectOption } from '@/test-support/chooseSelectOption'
import type { SystemSettingsDTO, SystemSettingsUpdateDTO } from '@/shared/api/generated/contracts'

const mocks = vi.hoisted(() => ({ get: vi.fn(), getSchema: vi.fn(), update: vi.fn() }))

vi.mock('@/features/settings/system-settings-service', () => ({
  systemSettingsService: { get: mocks.get, getSchema: mocks.getSchema, update: mocks.update },
}))

vi.mock('@/shared/api/agent-service', () => ({
  agentService: {
    listTools: vi.fn(async () => [
      {
        name: 'shell',
        description: 'shell command tool',
        environmentRequired: false,
        environmentId: null,
      },
      {
        name: 'write',
        description: 'file write tool',
        environmentRequired: false,
        environmentId: null,
      },
      {
        name: 'edit',
        description: 'file edit tool',
        environmentRequired: false,
        environmentId: null,
      },
    ]),
    listModels: vi.fn(async () => []),
  },
}))

/** 测试级「真实后端」：GET 返回当前状态，PUT 按 expectedVersion CAS 推进版本。 */
function createBackend(initial: SystemSettingsDTO = makeSettingsDto()) {
  let state = initial
  const get = vi.fn(async () => state)
  const update = vi.fn(async (update: SystemSettingsUpdateDTO) => {
    if (update.expectedVersion !== state.version) {
      throw new ApiError('conflict', 409, 'version_conflict', {
        expectedVersion: update.expectedVersion,
        actualVersion: state.version,
      }, 'VERSION_CONFLICT',
      `system settings version conflict: expected=${update.expectedVersion} actual=${state.version}`)
    }
    state = {
      ...makeSettingsDto({ version: String(BigInt(state.version) + 1n) }),
      tool: update.tool,
      aiRuntime: update.aiRuntime,
      environment: update.environment,
      backendNetwork: update.backendNetwork,
      mux: update.mux,
      storageMedia: update.storageMedia,
      advanced: update.advanced,
    }
    return state
  })
  const setState = (next: SystemSettingsDTO) => {
    state = next
  }
  return { get, update, setState }
}

function renderSettings(reloadPage?: () => void, cached?: SystemSettingsDTO) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  if (cached) {
    queryClient.setQueryData(queryKeys.systemSettings.all, cached)
  }
  const result = render(
    <QueryClientProvider client={queryClient}>
      <AccountContext.Provider value={{ user: { id: 'admin', username: 'admin', role: 'ADMIN' }, refresh: async () => {}, signOut: async () => {} }}>
        <MemoryRouter initialEntries={['/settings/preferences']}>
          <Routes><Route path="/settings/:section" element={<SettingsRoute reloadPage={reloadPage} />} /></Routes>
        </MemoryRouter>
      </AccountContext.Provider>
    </QueryClientProvider>,
  )
  return { queryClient, ...result }
}

function deferredUpdate() {
  let reject!: (error: Error) => void
  const promise = new Promise<SystemSettingsDTO>((_, rejectPromise) => {
    reject = rejectPromise
  })
  return { promise, reject }
}

async function serverTab(name: string) {
  return await screen.findByRole('link', { name })
}

// 服务端 environment 页签按 labelKey 显示「环境」，与个人「环境」入口同名，按目标路由区分。
async function environmentServerTab() {
  await waitFor(() => expect(document.querySelector('a[href="/settings/environment"]')).not.toBeNull())
  return document.querySelector('a[href="/settings/environment"]') as HTMLElement
}

describe('SettingsRoute server editor', () => {
  // 完整 CAS mock 验证全局代理保存和清空不丢失其他设置。
  it('edits and clears the global proxy while preserving every other section', async () => {
    const initial = makeSettingsDto()
    const backend = createBackend(initial)
    mocks.get.mockImplementation(backend.get)
    mocks.update.mockImplementation(backend.update)
    renderSettings()

    await userEvent.click(await serverTab('后端网络'))
    const panel = screen.getByRole('region', { name: '设置内容' })
    expect(within(panel).getAllByRole('textbox')).toHaveLength(3)
    expect(within(panel).queryByRole('switch')).not.toBeInTheDocument()
    expect(within(panel).getByLabelText('代理地址')).toHaveAttribute('placeholder', '直连')
    const proxyHelp = within(panel).getByRole('button', { name: '帮助：代理地址' })
    await userEvent.click(proxyHelp)
    expect(proxyHelp).toHaveAttribute('aria-expanded', 'true')
    expect(await screen.findByRole('tooltip')).toHaveTextContent(
      '使用无认证的 http://host:port 代理。保存后只影响新发起的 HTTP 请求。',
    )
    const proxy = within(panel).getByLabelText('代理地址')
    const bypass = within(panel).getByLabelText('代理绕过规则')
    const allowedPrivateDestinations = within(panel).getByLabelText('允许的内网目的地')
    expect(proxy).toHaveValue('')
    expect(proxy).toHaveAttribute('maxlength', '2048')
    expect(bypass).toHaveValue('localhost,127.*,::1')
    expect(bypass).toHaveAttribute('maxlength', '4096')
    expect(allowedPrivateDestinations).toHaveValue('')
    expect(allowedPrivateDestinations).toHaveAttribute('maxlength', '4096')

    await userEvent.type(proxy, 'http://proxy.internal:8080')
    await userEvent.clear(bypass)
    await userEvent.type(bypass, 'localhost,127.*,::1,minio,*.internal')
    await userEvent.type(allowedPrivateDestinations, 'api.internal,10.0.0.0/8')
    await userEvent.click(screen.getByRole('button', { name: '保存' }))
    await waitFor(() => expect(screen.getByText('所有更改已保存')).toBeInTheDocument())
    const sections = {
      tool: initial.tool,
      aiRuntime: initial.aiRuntime,
      environment: initial.environment,
      mux: initial.mux,
      storageMedia: initial.storageMedia,
      advanced: initial.advanced,
    }
    expect(mocks.update.mock.calls[0]![0]).toEqual({
      ...sections,
      backendNetwork: {
        proxyUrl: 'http://proxy.internal:8080',
        noProxyHosts: 'localhost,127.*,::1,minio,*.internal',
        allowedPrivateDestinations: 'api.internal,10.0.0.0/8',
      },
      expectedVersion: initial.version,
    })

    await userEvent.clear(screen.getByLabelText('代理地址'))
    await userEvent.click(screen.getByRole('button', { name: '保存' }))
    await waitFor(() => expect(screen.getByText('所有更改已保存')).toBeInTheDocument())
    expect(mocks.update.mock.calls[1]![0]).toEqual({
      ...sections,
      backendNetwork: {
        proxyUrl: null,
        noProxyHosts: 'localhost,127.*,::1,minio,*.internal',
        allowedPrivateDestinations: 'api.internal,10.0.0.0/8',
      },
      expectedVersion: '1',
    })
    expect(screen.getByLabelText('代理地址')).toHaveValue('')
  })

  it('saves and clears the STUN URL list through the settings editor', async () => {
    const initial = makeSettingsDto()
    const backend = createBackend(initial)
    mocks.get.mockImplementation(backend.get)
    mocks.update.mockImplementation(backend.update)
    renderSettings()

    await userEvent.click(await serverTab('网络穿透'))
    const panel = screen.getByRole('region', { name: '设置内容' })
    const input = within(panel).getByRole('textbox', { name: 'STUN 地址' })
    expect(within(panel).getByText('stun:stun.cloudflare.com:3478')).toBeInTheDocument()

    await userEvent.type(input, '  stun:relay.example.org:3478  ')
    expect(screen.getByRole('button', { name: '保存' })).toBeEnabled()
    await userEvent.click(screen.getByRole('button', { name: '保存' }))
    await waitFor(() => expect(screen.getByText('所有更改已保存')).toBeInTheDocument())
    expect(mocks.update.mock.calls[0]![0].mux.stunUrls).toEqual([
      'stun:stun.cloudflare.com:3478',
      'stun:relay.example.org:3478',
    ])

    await userEvent.click(within(panel).getByRole('button', { name: '移除 stun:stun.cloudflare.com:3478' }))
    await userEvent.click(within(panel).getByRole('button', { name: '移除 stun:relay.example.org:3478' }))
    await userEvent.click(screen.getByRole('button', { name: '保存' }))
    await waitFor(() => expect(screen.getByText('所有更改已保存')).toBeInTheDocument())

    expect(mocks.update.mock.calls[1]![0].mux.stunUrls).toEqual([])
    expect(within(panel).queryByText('stun:stun.cloudflare.com:3478')).not.toBeInTheDocument()
    expect(within(panel).queryByText('stun:relay.example.org:3478')).not.toBeInTheDocument()
  })

  beforeEach(() => {
    mocks.get.mockReset()
    mocks.getSchema.mockReset()
    mocks.getSchema.mockResolvedValue(makeSettingsSchema())
    mocks.update.mockReset()
  })

  // 模拟在途请求：输入和重置保持锁定，失败后仅标记服务端指明的字段。
  it.each([
    ['代理地址', '代理绕过规则', 'backendNetwork.proxyUrl'],
    ['代理绕过规则', '代理地址', 'backendNetwork.noProxyHosts'],
  ])('locks the editor while saving and attaches the error to %s', async (label, otherLabel, path) => {
    const user = userEvent.setup()
    mocks.get.mockResolvedValue(makeSettingsDto())
    const update = deferredUpdate()
    mocks.update.mockReturnValue(update.promise)
    renderSettings()

    await user.click(await serverTab('后端网络'))
    const field = screen.getByLabelText(label)
    const otherField = screen.getByLabelText(otherLabel)
    await user.clear(field)
    await user.type(field, 'invalid')
    await user.click(screen.getByRole('button', { name: '保存' }))
    expect(field).toBeDisabled()
    expect(otherField).toBeDisabled()
    expect(screen.getByRole('button', { name: '重置' })).toBeDisabled()
    await user.type(field, '-late')
    expect(field).toHaveValue('invalid')

    const error = `${path} is invalid`
    await act(async () => {
      update.reject(new ApiError(error, 400, 'validation', { [path]: error }))
    })
    await waitFor(() => expect(field).toBeEnabled())
    expect(field).toHaveValue('invalid')
    expect(field).toBeInvalid()
    expect(field).toHaveAccessibleDescription(error)
    expect(otherField).toBeValid()
    expect(otherField).not.toHaveAttribute('aria-describedby')
    await user.type(field, '-corrected')
    expect(field).toBeValid()
    expect(field).not.toHaveAttribute('aria-describedby')
  })

  // 字段组拦不住旧回调；控制器仍须保护保存期间的草稿。
  it('rejects stale draft changes and reset while saving', async () => {
    mocks.get.mockResolvedValue(makeSettingsDto())
    const update = deferredUpdate()
    mocks.update.mockReturnValue(update.promise)
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const { result } = renderHook(() => useSystemSettingsEditor(), {
      wrapper: ({ children }: PropsWithChildren) => (
        <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
      ),
    })
    await waitFor(() => expect(result.current.draft).not.toBeNull())
    const baseline = result.current.draft!
    const submitted = { ...baseline, backendNetwork: { ...baseline.backendNetwork, proxyUrl: 'http://proxy.test:8080' } }
    act(() => result.current.updateDraft(submitted))
    const { save, updateDraft, reset } = result.current
    let saving!: Promise<void>
    act(() => { saving = save() })
    await waitFor(() => expect(result.current.saving).toBe(true))
    act(() => {
      updateDraft(baseline)
      reset()
    })
    expect(mocks.get).toHaveBeenCalledOnce()
    expect(result.current.draft).toEqual(submitted)
    await act(async () => {
      update.reject(new Error('offline'))
      await saving
    })
    expect(result.current.draft).toEqual(submitted)
  })

  // 真实页面与查询入口：保存过程中后台重新加载权威聚合不会覆盖未保存草稿。
  it('keeps the edited draft when the authoritative query refetches during saving', async () => {
    const user = userEvent.setup()
    const backend = createBackend(makeSettingsDto())
    mocks.get.mockImplementation(backend.get)
    const update = deferredUpdate()
    mocks.update.mockReturnValue(update.promise)
    const { queryClient } = renderSettings()

    await user.click(await serverTab('后端网络'))
    const proxy = await screen.findByLabelText('代理地址')
    await user.clear(proxy)
    await user.type(proxy, 'http://proxy.test:8080')
    await user.click(screen.getByRole('button', { name: '保存' }))
    await waitFor(() => expect(proxy).toBeDisabled())
    expect(screen.getByRole('button', { name: '重置' })).toBeDisabled()

    const refreshed = makeSettingsDto({ version: '9' })
    refreshed.backendNetwork.proxyUrl = 'http://other-writer:8080'
    backend.setState(refreshed)
    await act(async () => {
      await queryClient.refetchQueries({ queryKey: queryKeys.systemSettings.all })
    })

    expect(screen.getByLabelText('代理地址')).toHaveValue('http://proxy.test:8080')
    expect(screen.getByText('有未保存的更改')).toBeInTheDocument()

    await act(async () => {
      update.reject(new Error('offline'))
      await update.promise.catch(() => {})
    })
    await waitFor(() => expect(screen.getByLabelText('代理地址')).toBeEnabled())
    expect(screen.getByLabelText('代理地址')).toHaveValue('http://proxy.test:8080')
  })

  it('hydrates the authoritative GET aggregate into the section editors', async () => {
    mocks.get.mockResolvedValue(makeSettingsDto())
    renderSettings()

    await userEvent.click(await serverTab('AI 运行时'))
    expect(await screen.findByLabelText('最大重试次数')).toHaveValue('3')
    expect(screen.getByLabelText('基础延迟（毫秒）')).toHaveValue('2000')
    expect(screen.getByLabelText('保留最近 token')).toHaveValue('20000')
  })

  it('does not display redundant timing badges', async () => {
    mocks.get.mockResolvedValue(makeSettingsDto())
    renderSettings()

    await userEvent.click(await serverTab('工具与权限'))
    expect(screen.queryByText('下次调用生效')).not.toBeInTheDocument()
  })

  it('does not expose unvalidated server tabs while the aggregate is pending', async () => {
    let resolveGet: (dto: SystemSettingsDTO) => void
    mocks.get.mockImplementation(
      () => new Promise<SystemSettingsDTO>((resolve) => {
        resolveGet = resolve
      }),
    )
    renderSettings()

    expect(await screen.findByRole('link', { name: '常规' })).toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'AI 运行时' })).not.toBeInTheDocument()

    resolveGet!(makeSettingsDto())
    await userEvent.click(await serverTab('AI 运行时'))
    expect(await screen.findByLabelText('最大重试次数')).toHaveValue('3')
  })

  it('shows a load error with retry and recovers on retry', async () => {
    const backend = createBackend()
    mocks.get.mockRejectedValueOnce(new Error('network down')).mockImplementation(backend.get)
    renderSettings()

    expect(await screen.findByText('设置加载失败。')).toBeInTheDocument()

    await userEvent.click(screen.getByRole('button', { name: '重试' }))
    await userEvent.click(await serverTab('AI 运行时'))
    expect(await screen.findByLabelText('最大重试次数')).toHaveValue('3')
  })

  it('does not build any server tab when the schema fails validation', async () => {
    // 让 schema 无效（sections 为空）：SettingsRoute 不得渲染任何 server tab，且只显示 General。
    mocks.get.mockResolvedValue(makeSettingsDto())
    mocks.getSchema.mockResolvedValue({ sections: [] })
    renderSettings()

    expect(await screen.findByRole('link', { name: '常规' })).toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'AI 运行时' })).not.toBeInTheDocument()
    expect(screen.queryByRole('link', { name: '工具与权限' })).not.toBeInTheDocument()
    expect(await screen.findByRole('alert')).toHaveTextContent('无法加载设置表单。')
    expect(screen.getByRole('region', { name: '设置内容' })).toHaveTextContent('键盘快捷键')
  })

  it('saves the complete aggregate with expectedVersion and clears the dirty state on success', async () => {
    const backend = createBackend()
    mocks.get.mockImplementation(backend.get)
    mocks.update.mockImplementation(backend.update)
    renderSettings()

    await userEvent.click(await serverTab('AI 运行时'))
    const field = await screen.findByLabelText('基础延迟（毫秒）')
    await userEvent.clear(field)
    await userEvent.type(field, '3000')

    expect(screen.getByText('有未保存的更改')).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: '保存' }))

    await waitFor(() => expect(screen.getByText('所有更改已保存')).toBeInTheDocument())
    expect(mocks.update).toHaveBeenCalledTimes(1)
    const sent = mocks.update.mock.calls[0]![0] as SystemSettingsUpdateDTO
    expect(sent.expectedVersion).toBe('0')
    expect(sent.aiRuntime.retryBaseDelayMillis).toBe('3000')
    // 完整聚合：七个 section 全部在请求体中。
    expect(sent.tool).toBeDefined()
    expect(sent.aiRuntime).toBeDefined()
    expect(sent.environment).toBeDefined()
    expect(sent.backendNetwork).toBeDefined()
    expect(sent.mux).toBeDefined()
    expect(sent.storageMedia).toBeDefined()
    expect(sent.advanced).toBeDefined()
    // 成功后 refetch：GET 至少被再次调用。
    await waitFor(() => expect(mocks.get.mock.calls.length).toBeGreaterThanOrEqual(2))
  })

  it('sends Long fields as decimal strings and Integer fields as numbers on save', async () => {
    const backend = createBackend()
    mocks.get.mockImplementation(backend.get)
    mocks.update.mockImplementation(backend.update)
    renderSettings()

    await userEvent.click(await serverTab('高级'))
    const lease = await screen.findByLabelText('处理器租约时长（毫秒）')
    await userEvent.clear(lease)
    await userEvent.type(lease, '45000')
    const queue = screen.getByLabelText('事件队列容量')
    await userEvent.clear(queue)
    await userEvent.type(queue, '256')

    await userEvent.click(screen.getByRole('button', { name: '保存' }))
    await waitFor(() => expect(screen.getByText('所有更改已保存')).toBeInTheDocument())
    const sent = mocks.update.mock.calls[0]![0] as SystemSettingsUpdateDTO
    expect(sent.advanced.processorLeaseDurationMillis).toBe('45000')
    expect(sent.advanced.applicationEventQueueCapacity).toBe(256)
  })

  it('shows a conflict dialog on 409 and reloads only after user confirmation', async () => {
    const backend = createBackend()
    mocks.get.mockImplementation(backend.get)
    mocks.update.mockImplementation(backend.update)
    const reloadPage = vi.fn()
    renderSettings(reloadPage)

    await userEvent.click(await serverTab('工具与权限'))
    const retryInput = screen.getByLabelText('模型网关繁忙重试（毫秒）')
    expect(retryInput).toHaveValue('5000')
    await userEvent.clear(retryInput)
    await userEvent.type(retryInput, '8000')
    expect(retryInput).toHaveValue('8000')

    // 页面仍持有 version=0 时，另一个写入者把权威聚合推进到 version=1。
    backend.setState(makeSettingsDto({ version: '1' }))
    await userEvent.click(screen.getByRole('button', { name: '保存' }))

    const dialog = await screen.findByRole('alertdialog')
    expect(dialog).toHaveTextContent('数据已发生变化')
    expect(dialog).toHaveTextContent('原因：VERSION_CONFLICT')
    expect(dialog).toHaveTextContent('expected=0 actual=1')
    // 用户确认前不 refetch、不刷新、不覆盖 draft。
    expect(mocks.get).toHaveBeenCalledTimes(1)
    expect(reloadPage).not.toHaveBeenCalled()
    expect(retryInput).toHaveValue('8000')
    expect(screen.getByText('有未保存的更改')).toBeInTheDocument()

    // 取消只关闭说明，保留本地草稿；再次保存仍会得到冲突弹窗。
    await userEvent.click(within(dialog).getByRole('button', { name: '取消' }))
    expect(screen.queryByRole('alertdialog')).not.toBeInTheDocument()
    expect(retryInput).toHaveValue('8000')
    await userEvent.click(screen.getByRole('button', { name: '保存' }))
    const reopened = await screen.findByRole('alertdialog')
    expect(reopened).toHaveTextContent('原因：VERSION_CONFLICT')

    await userEvent.click(within(reopened).getByRole('button', { name: '刷新' }))
    expect(reloadPage).toHaveBeenCalledOnce()
  })

  it('follows a fresh read from stale cache and bases the first edit on the rendered version', async () => {
    const cached = makeSettingsDto({ version: '0' })
    const fresh = makeSettingsDto({ version: '1' })
    fresh.aiRuntime.retryMaxRetries = 9
    const backend = createBackend(fresh)
    // 控制挂载回读，先让真实页面以缓存的 v0 完成渲染。
    let resolveGet!: (dto: SystemSettingsDTO) => void
    const read = new Promise<SystemSettingsDTO>((resolve) => { resolveGet = resolve })
    mocks.get.mockReturnValueOnce(read).mockImplementation(backend.get)
    mocks.update.mockImplementation(backend.update)
    renderSettings(undefined, cached)

    await userEvent.click(await serverTab('AI 运行时'))
    const retries = screen.getByLabelText('最大重试次数')
    expect(retries).toHaveValue('3')
    expect(screen.getByText('所有更改已保存')).toBeInTheDocument()

    resolveGet(fresh)
    await waitFor(() => expect(retries).toHaveValue('9'))
    expect(screen.getByText('所有更改已保存')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '保存' })).toBeDisabled()
    expect(screen.getByRole('button', { name: '重置' })).toBeDisabled()

    const delay = screen.getByLabelText('基础延迟（毫秒）')
    await userEvent.clear(delay)
    await userEvent.type(delay, '3000')
    await userEvent.click(screen.getByRole('button', { name: '保存' }))
    await waitFor(() => expect(screen.getByText('所有更改已保存')).toBeInTheDocument())
    expect(mocks.update).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
      expectedVersion: '1',
      aiRuntime: { ...fresh.aiRuntime, retryBaseDelayMillis: '3000' },
    }))
  })

  it('resumes following the latest aggregate when an edit is reverted to its original baseline', async () => {
    const backend = createBackend()
    mocks.get.mockImplementation(backend.get)
    const { queryClient } = renderSettings()

    await userEvent.click(await serverTab('AI 运行时'))
    const delay = screen.getByLabelText('基础延迟（毫秒）')
    await userEvent.clear(delay)
    await userEvent.type(delay, '3000')

    // 权威值即使恰好等于草稿，编辑仍以 v0 为基线，不能自动视为已保存。
    const fresh = makeSettingsDto({ version: '1' })
    fresh.aiRuntime.retryBaseDelayMillis = '3000'
    backend.setState(fresh)
    await act(async () => {
      await queryClient.refetchQueries({ queryKey: queryKeys.systemSettings.all })
    })
    expect(screen.getByText('有未保存的更改')).toBeInTheDocument()

    await userEvent.clear(delay)
    await userEvent.type(delay, '2000')
    expect(screen.getByText('所有更改已保存')).toBeInTheDocument()
    expect(delay).toHaveValue('3000')
    expect(mocks.update).not.toHaveBeenCalled()
  })

  it('sends the draft snapshot base version after a background refetch advanced the authoritative version', async () => {
    const backend = createBackend()
    mocks.get.mockImplementation(backend.get)
    mocks.update.mockImplementation(backend.update)
    const { queryClient } = renderSettings()

    // 以 v0 权威 hydration，然后编辑一个字段。
    await userEvent.click(await serverTab('AI 运行时'))
    const delay = await screen.findByLabelText('基础延迟（毫秒）')
    await userEvent.clear(delay)
    await userEvent.type(delay, '3000')

    // 另一写入者把后端推进到 v1，并改动了用户未触碰的字段（最大重试次数 3 -> 9）。
    const concurrent = makeSettingsDto({ version: '1' })
    concurrent.aiRuntime.retryMaxRetries = 9
    backend.setState(concurrent)

    // 后台 refetch：客户端权威变为 v1，但 draft 仍是 v0 快照（未触碰字段仍显示 v0 值）。
    await queryClient.refetchQueries({ queryKey: queryKeys.systemSettings.all })
    await waitFor(() => expect(mocks.get).toHaveBeenCalledTimes(2))
    expect((await backend.get()).version).toBe('1')
    expect(screen.getByLabelText('最大重试次数')).toHaveValue('3')
    expect(delay).toHaveValue('3000')

    // 保存必须携带 draft 快照的 baseVersion=0，而不是权威的 v1，否则会静默覆盖并发修改。
    await userEvent.click(screen.getByRole('button', { name: '保存' }))

    const dialog = await screen.findByRole('alertdialog')
    expect(dialog).toHaveTextContent('数据已发生变化')
    expect(dialog).toHaveTextContent('原因：VERSION_CONFLICT')
    expect(mocks.update).toHaveBeenCalledTimes(1)
    const sent = mocks.update.mock.calls[0]![0] as SystemSettingsUpdateDTO
    expect(sent.expectedVersion).toBe('0')
    // 409 拒绝后后端未被旧 draft 覆盖：并发写入的 v1 字段仍然存在，版本未推进。
    const backendState = await backend.get()
    expect(backendState.aiRuntime.retryMaxRetries).toBe(9)
    expect(backendState.version).toBe('1')
  })

  it('resets the draft to the latest authoritative aggregate after a background read', async () => {
    const backend = createBackend()
    mocks.get.mockImplementation(backend.get)
    const { queryClient } = renderSettings()

    await userEvent.click(await environmentServerTab())
    const field = await screen.findByLabelText('心跳超时（毫秒）')
    await userEvent.clear(field)
    await userEvent.type(field, '99999999')
    expect(screen.getByText('有未保存的更改')).toBeInTheDocument()

    const fresh = makeSettingsDto({ version: '1' })
    fresh.environment.heartbeatTimeoutMillis = '90000'
    backend.setState(fresh)
    await act(async () => {
      await queryClient.refetchQueries({ queryKey: queryKeys.systemSettings.all })
    })
    expect(field).toHaveValue('99999999')

    await userEvent.click(screen.getByRole('button', { name: '重置' }))
    expect(screen.getByText('所有更改已保存')).toBeInTheDocument()
    await waitFor(() => expect(field).toHaveValue('90000'))
    expect(mocks.update).not.toHaveBeenCalled()
  })

  it('blocks saving with a client-side validation error when a required numeric field is empty', async () => {
    const backend = createBackend()
    mocks.get.mockImplementation(backend.get)
    renderSettings()

    await userEvent.click(await environmentServerTab())
    const field = await screen.findByLabelText('心跳超时（毫秒）')
    await userEvent.clear(field)

    await userEvent.click(screen.getByRole('button', { name: '保存' }))
    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('存在为空的必需数值字段')
    expect(mocks.update).not.toHaveBeenCalled()
  })

  it('merges a newly added tool group onto an existing catalog tool instead of duplicating it', async () => {
    const initial = makeSettingsDto()
    initial.tool.permission = {
      'write': [{ pattern: '*', action: 'ask' }],
      'edit': [{ pattern: '*', action: 'ask' }],
      'shell': [{ pattern: '*', action: 'ask' }],
    }
    const backend = createBackend(initial)
    mocks.get.mockImplementation(backend.get)
    renderSettings()

    await userEvent.click(await serverTab('工具与权限'))
    expect(await screen.findAllByLabelText(/^权限分组/)).toHaveLength(3)
    await userEvent.click(screen.getByRole('button', { name: '添加工具' }))
    const groups = screen.getAllByLabelText(/^权限分组/)
    expect(groups).toHaveLength(4)
    await chooseSelectOption(userEvent.setup(), '工具', 'write', within(groups[3]!))
    expect(screen.getAllByLabelText(/^权限分组/)).toHaveLength(3)
    expect(screen.getByLabelText('权限分组 write')).toBeInTheDocument()
  })
})
