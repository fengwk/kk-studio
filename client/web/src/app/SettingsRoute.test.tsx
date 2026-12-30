import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { MemoryRouter, Route, Routes } from 'react-router'
import { makeSettingsDto, makeSettingsSchema } from '@/test-support/settings-test-fixtures'
import { setLocale } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import type { ConfigSyncImportCheckDTO } from '@/shared/api/generated/contracts'
import { SettingsRoute } from '@/app/SettingsRoute'
import { AccountContext } from '@/features/account/account-context'

const mocks = vi.hoisted(() => ({ get: vi.fn(), getSchema: vi.fn(), update: vi.fn() }))

vi.mock('@/features/settings/system-settings-service', () => ({
  systemSettingsService: { get: mocks.get, getSchema: mocks.getSchema, update: mocks.update },
}))

vi.mock('@/shared/api/agent-service', () => ({
  agentService: {
    listTools: vi.fn(async () => []),
    listModels: vi.fn(async () => []),
    listProviders: vi.fn(async () => []),
    listAgents: vi.fn(async () => []),
  },
}))

const syncMocks = vi.hoisted(() => ({
  getInventory: vi.fn(),
  exportConfig: vi.fn(),
  checkImport: vi.fn<(yaml: string) => Promise<ConfigSyncImportCheckDTO>>(),
  importConfig: vi.fn(),
}))

vi.mock('@/features/settings/config-sync-service', () => ({
  configSyncService: {
    getInventory: syncMocks.getInventory,
    exportConfig: syncMocks.exportConfig,
    checkImport: syncMocks.checkImport,
    importConfig: syncMocks.importConfig,
  },
}))

beforeEach(() => {
  mocks.get.mockReset()
  mocks.getSchema.mockReset()
  mocks.update.mockReset()
  localStorage.clear()
  // 清空存储会连带清掉测试基座写入的 locale；恢复默认测试语言。
  setLocale('zh-CN')
  mocks.get.mockResolvedValue(makeSettingsDto())
  mocks.getSchema.mockResolvedValue(makeSettingsSchema())
  syncMocks.getInventory.mockResolvedValue({ items: [] })
})

function renderSettings(role: 'ADMIN' | 'USER' = 'ADMIN', path = '/settings/preferences') {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const view = render(
    <QueryClientProvider client={queryClient}>
      <AccountContext.Provider value={{ user: { id: 'account', username: 'tester', role }, refresh: async () => {}, signOut: async () => {} }}>
        <MemoryRouter initialEntries={[path]}>
          <Routes><Route path="/settings/:section" element={<SettingsRoute />} /></Routes>
        </MemoryRouter>
      </AccountContext.Provider>
    </QueryClientProvider>,
  )
  return { ...view, queryClient }
}

async function tabByName(name: string) {
  return await screen.findByRole('link', { name })
}

describe('SettingsRoute general tab', () => {
  it('switches the Preferences language immediately and persists the selection', async () => {
    const user = userEvent.setup()
    renderSettings()
    const language = await screen.findByRole('button', { name: '语言' })
    expect(language).toHaveTextContent('简体中文')

    await user.click(language)
    await user.click(screen.getByRole('option', { name: 'English' }))

    expect(screen.getByRole('heading', { name: 'Language' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Language' })).toHaveTextContent('English')
    expect(localStorage.getItem('kk-studio.locale')).toBe('en-US')
  })

  // 真实页面使用服务端 schema，完整 PUT 成功后清理脏状态。
  it('saves an updated retry backoff strategy through the schema UI', async () => {
    const user = userEvent.setup()
    const dto = makeSettingsDto()
    mocks.update.mockImplementation(async (update) => {
      const saved = { ...dto, ...update, version: '1' }
      mocks.get.mockResolvedValue(saved)
      return saved
    })
    renderSettings()
    await user.click(await tabByName('AI 运行时'))
    const select = await screen.findByLabelText('退避策略')
    expect(select).toHaveTextContent('指数')
    await user.click(select)
    await user.click(screen.getByRole('option', { name: '固定' }))
    expect(screen.getByText('有未保存的更改')).toBeInTheDocument()
    act(() => setLocale('en-US'))
    expect(screen.getByRole('button', { name: 'Save' })).toBeEnabled()
    act(() => setLocale('zh-CN'))
    expect(screen.getByLabelText('退避策略')).toHaveTextContent('固定')
    expect(mocks.get).toHaveBeenCalledOnce()
    expect(mocks.getSchema).toHaveBeenCalledOnce()
    await user.click(screen.getByRole('button', { name: '保存' }))
    expect(mocks.update).toHaveBeenCalledWith({
      tool: dto.tool,
      aiRuntime: { ...dto.aiRuntime, retryBackoffStrategy: 'FIXED' },
      environment: dto.environment, backendNetwork: dto.backendNetwork,
      mux: dto.mux, storageMedia: dto.storageMedia, advanced: dto.advanced, expectedVersion: dto.version,
    })
    await waitFor(() => expect(screen.getByRole('button', { name: '保存' })).toBeDisabled())
    expect(screen.queryByText('有未保存的更改')).not.toBeInTheDocument()
  })
  // Personal Sync is available to every account, while system settings stay in their own admin group.
  it('renders personal settings before the separate admin System Settings group', async () => {
    renderSettings()
    await tabByName('后端网络')
    expect(within(screen.getByRole('navigation')).getAllByRole('link').map((link) => link.textContent)).toEqual([
      '偏好', 'Agent', '模型', '提供商', '技能包', 'MCP 服务器', '环境', '插件', '同步',
      '常规', '用户', 'AI 运行时', '工具与权限', '环境默认值', '后端网络', '存储与媒体', '网络穿透', '高级',
    ])
  })

  // Navigation follows the account role without treating the UI as an authorization boundary.
  it('shows personal navigation and first-use links without loading system settings for a regular user', async () => {
    const user = userEvent.setup()
    renderSettings('USER', '/settings/users')
    const nav = within(screen.getByRole('navigation'))
    expect(nav.getAllByRole('link').map((link) => link.textContent)).toEqual(['偏好', 'Agent', '模型', '提供商', '技能包', 'MCP 服务器', '环境', '插件', '同步'])
    expect(await screen.findByRole('heading', { name: '配置你的第一个 Agent' })).toBeInTheDocument()
    expect(screen.getByRole('link', { name: '新建提供商' })).toHaveAttribute('href', '/settings/providers')
    expect(screen.getByRole('link', { name: '新建 Agent' })).toHaveAttribute('href', '/settings/agents')
    expect(mocks.get).not.toHaveBeenCalled()
    expect(mocks.getSchema).not.toHaveBeenCalled()
    await user.click(await tabByName('同步'))
    expect(await screen.findByRole('button', { name: '导入' })).toBeInTheDocument()
    expect(await screen.findByRole('button', { name: '导出' })).toBeInTheDocument()
    expect(mocks.get).not.toHaveBeenCalled()
    expect(mocks.getSchema).not.toHaveBeenCalled()
  })

  // A settings snapshot can arrive before the schema; keep the direct URL until both are available.
  it('keeps a direct system section open while the schema is pending', async () => {
    let resolveSchema!: (schema: ReturnType<typeof makeSettingsSchema>) => void
    mocks.getSchema.mockReturnValue(new Promise((resolve) => { resolveSchema = resolve }))
    const { queryClient } = renderSettings('ADMIN', '/settings/mux')
    await waitFor(() => expect(queryClient.getQueryData(queryKeys.systemSettings.all)).toBeDefined())
    await act(async () => { resolveSchema(makeSettingsSchema()) })
    expect(await screen.findByRole('textbox', { name: 'STUN 地址' })).toBeInTheDocument()
  })

  it('renders the keyboard shortcut catalog section without redundant description text', () => {
    renderSettings()
    expect(screen.getByRole('heading', { name: '键盘快捷键' })).toBeInTheDocument()
    // scope 分组与条目来自唯一事实源。
    for (const title of ['应用', 'Thread', '调试']) {
      expect(screen.getByText(title)).toBeInTheDocument()
    }
    expect(screen.getAllByText('Esc').length).toBeGreaterThan(0)
    expect(screen.getByText('Shift+Enter')).toBeInTheDocument()
    expect(screen.queryByRole('searchbox')).not.toBeInTheDocument()
  })
})

it('activates a category from the keyboard and keeps focus on its link', async () => {
  const user = userEvent.setup()
  renderSettings()
  const category = await tabByName('高级')
  category.focus()
  await user.keyboard('{Enter}')
  expect(category).toHaveAttribute('aria-current', 'page')
  expect(category).toHaveFocus()
})

describe('settings sync tab', () => {
  it('uses the personal config sync API without reloading system settings', async () => {
    const user = userEvent.setup()
    syncMocks.checkImport.mockResolvedValue({
      created: [{ kind: 'providers', name: 'openai' }],
      conflicts: [],
      skipped: [],
      credentialsRequired: [],
    })
    syncMocks.importConfig.mockResolvedValue({
      imported: [{ kind: 'providers', name: 'openai' }],
      skipped: [],
      credentialsRequired: [],
    })
    const { container } = renderSettings('USER')
    await user.click(await tabByName('同步'))

    expect(await screen.findByRole('button', { name: '导入' })).toBeInTheDocument()
    expect(await screen.findByRole('button', { name: '导出' })).toBeInTheDocument()
    expect(mocks.get).not.toHaveBeenCalled()
    expect(mocks.getSchema).not.toHaveBeenCalled()
    const fileInput = container.querySelector('input[type="file"]')
    expect(fileInput).not.toBeNull()
    const yaml = 'format: kk-studio-user-config-v1\nproviders: [{name: openai, providerType: openai}]\n'
    await user.upload(fileInput as HTMLInputElement, new File([yaml], 'kk.yaml'))
    const dialog = await screen.findByRole('dialog', { name: '导入配置' })
    await user.click(within(dialog).getByRole('button', { name: '确认导入' }))
    expect(await within(dialog).findByText('已导入')).toBeInTheDocument()
    expect(syncMocks.checkImport).toHaveBeenCalledWith(yaml)
    expect(syncMocks.importConfig).toHaveBeenCalledWith(yaml, false, false, [])
    expect(mocks.get).not.toHaveBeenCalled()
    expect(mocks.getSchema).not.toHaveBeenCalled()
    expect(mocks.update).not.toHaveBeenCalled()
  })
})
