import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { EnvironmentConfigModal } from './EnvironmentConfigModal'
import { environmentService } from '@/features/environment/environment-service'
import { ApiError } from '@/shared/api/client'
import { chooseSelectOption } from '@/test-support/chooseSelectOption'
import {
  testDaemonConfig,
  testEnvironment,
} from '@/test-support/environment-test-fixtures'

vi.mock('@/features/environment/environment-service', () => ({
  environmentService: {
    getEnvironment: vi.fn(),
    createEnvironment: vi.fn(),
    updateEnvironment: vi.fn(),
  },
}))

const card = {
  ...testEnvironment({
    id: 'env-1',
    name: 'host-one',
    note: 'saved note',
    version: '7',
    daemonConfig: testDaemonConfig({
      bashExecutable: '/bin/bash',
      proxyUrl: 'http://127.0.0.1:7890',
      lsp: {
        servers: {
          ts: { command: ['ts-server'], extensions: ['.ts'], rootMarkers: ['pom.xml'] },
        },
      },
    }),
  }),
  relayOnly: false,
}

function open(environment?: typeof card) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const close = vi.fn()
  const created = vi.fn()
  const view = render(
    <QueryClientProvider client={queryClient}>
      <EnvironmentConfigModal environment={environment} onClose={close} onCreated={created} />
    </QueryClientProvider>,
  )
  return { ...view, queryClient, close, created }
}

const saveButton = () => screen.getByRole('button', { name: '保存配置' })
const createButton = () => screen.getByRole('button', { name: '创建' })

describe('EnvironmentConfigModal', () => {
  beforeEach(() => {
    vi.resetAllMocks()
    vi.mocked(environmentService.getEnvironment).mockResolvedValue(card)
    vi.mocked(environmentService.createEnvironment).mockImplementation(async (data) => ({
      ...card,
      ...data,
      daemonConfig: data.daemonConfig,
    }))
    vi.mocked(environmentService.updateEnvironment).mockImplementation(async (id, data) => ({
      ...card,
      id,
      note: data.note,
      daemonConfig: data.daemonConfig,
      version: String(Number(data.expectedVersion) + 1),
    }))
  })

  it('creates a card with name, note, full daemon config and null direct proxy', async () => {
    const user = userEvent.setup()
    const { created } = open()
    expect(screen.getByRole('dialog', { name: '新建环境' })).toBeInTheDocument()
    expect(screen.queryByRole('textbox', { name: 'Studio 地址' })).not.toBeInTheDocument()
    await user.type(screen.getByRole('textbox', { name: '环境名称' }), ' new-host ')
    await user.type(screen.getByRole('textbox', { name: '备注' }), '  my note  ')
    expect(screen.queryByRole('checkbox', { name: '仅使用中继' })).not.toBeInTheDocument()
    await user.click(createButton())
    await waitFor(() =>
      expect(environmentService.createEnvironment).toHaveBeenCalledWith({
        name: 'new-host',
        note: 'my note',
        daemonConfig: {
          bashExecutable: null,
          lsp: null,
          proxyUrl: null,
        },
      }),
    )
    await waitFor(() => expect(created).toHaveBeenCalledTimes(1))
    expect(created.mock.calls[0]![0]).toMatchObject({ name: 'new-host' })
  })

  it('edits every configurable property while keeping name immutable', async () => {
    const user = userEvent.setup()
    const { close } = open(card)
    expect(screen.getByRole('dialog', { name: '编辑环境：host-one' })).toBeInTheDocument()
    const name = screen.getByRole('textbox', { name: '环境名称' })
    expect(name).toBeDisabled()
    expect(name).toHaveValue('host-one')
    expect(screen.getByRole('textbox', { name: '备注' })).toHaveValue('saved note')
    expect(screen.getByRole('textbox', { name: 'Bash 可执行文件' })).toHaveValue('/bin/bash')
    expect(screen.getByRole('textbox', { name: 'Daemon 代理' })).toHaveValue('http://127.0.0.1:7890')
    const relayOnlyToggle = screen.getByRole('checkbox', { name: '仅使用中继' })
    expect(relayOnlyToggle).not.toBeChecked()
    expect(screen.getByRole('checkbox', { name: '启用 LSP 服务器' })).toBeChecked()
    expect(screen.getByRole('textbox', { name: 'LSP servers' })).toHaveValue(
      JSON.stringify(card.daemonConfig.lsp!.servers, null, 2),
    )

    await user.clear(screen.getByRole('textbox', { name: '备注' }))
    await user.type(screen.getByRole('textbox', { name: '备注' }), 'updated')
    await user.clear(screen.getByRole('textbox', { name: 'Daemon 代理' }))
    await user.type(screen.getByRole('textbox', { name: 'Daemon 代理' }), ' http://proxy.example.com:8080 ')
    await user.click(relayOnlyToggle)
    await user.click(saveButton())
    await waitFor(() =>
      expect(environmentService.updateEnvironment).toHaveBeenCalledWith('env-1', {
        expectedVersion: '7',
        relayOnly: true,
        note: 'updated',
        daemonConfig: {
          bashExecutable: '/bin/bash',
          lsp: {
            servers: {
              ts: {
                command: ['ts-server'],
                extensions: ['.ts'],
                rootMarkers: ['pom.xml'],
                firstMatchMarkers: [],
              },
            },
          },
          proxyUrl: 'http://proxy.example.com:8080',
        },
      }),
    )
    await waitFor(() => expect(close).toHaveBeenCalled())
  })

  it('shows MCP secret keys and status without copying status into editable or saved configuration', async () => {
    const user = userEvent.setup()
    const publicServers = {
      remote: { type: 'http', url: 'https://mcp.example.com/mcp' },
      local: { type: 'stdio', command: 'mcp-server', args: [] },
    }
    const mcpServers = {
      remote: { ...publicServers.remote, secretConfigured: { 'headers.Authorization': true } },
      local: { ...publicServers.local, secretConfigured: { 'env.API_TOKEN': false } },
    }
    open({
      ...card,
      daemonConfig: { ...card.daemonConfig, mcpServers },
    })

    await user.click(screen.getByText('MCP 服务器'))
    expect(screen.getByRole('textbox', { name: 'MCP 服务器' })).toHaveValue(JSON.stringify(publicServers, null, 2))
    expect(screen.getByText('env.API_TOKEN')).toBeInTheDocument()
    expect(screen.getByText('headers.Authorization')).toBeInTheDocument()
    expect(screen.getByText('已配置')).toBeInTheDocument()
    expect(screen.getByText('未配置')).toBeInTheDocument()

    await user.click(saveButton())
    await waitFor(() => expect(environmentService.updateEnvironment).toHaveBeenCalled())
    const data = vi.mocked(environmentService.updateEnvironment).mock.calls[0]![1]
    expect(data.daemonConfig.mcpServers).toEqual(publicServers)
    expect(data.mcpSecretPatch).toBeUndefined()
    expect(JSON.stringify(data)).not.toContain('secretConfigured')
  })

  it('edits host rules and concurrency and sends MCP credentials only as explicit operations', async () => {
    const user = userEvent.setup()
    const mcpServers = {
      local: { type: 'stdio', command: 'node', args: ['server.js'] },
    } satisfies typeof card.daemonConfig.mcpServers
    const environmentWithNewFields: typeof card = {
      ...card,
      daemonConfig: {
        ...card.daemonConfig,
        builtinAgentsMdPath: '/etc/kk/agents.md',
        localAgent: { maxConcurrentSessions: 9 },
        mcpServers,
      },
    }
    open(environmentWithNewFields)
    fireEvent.change(screen.getByLabelText('全局 AGENTS.md 路径'), { target: { value: '/opt/kk/AGENTS.md' } })
    fireEvent.change(screen.getByLabelText('本地会话并发数'), { target: { value: '6' } })
    await user.click(screen.getByText('MCP 服务器'))
    expect(screen.getByRole('textbox', { name: 'MCP 服务器' })).toHaveValue(JSON.stringify(mcpServers, null, 2))
    await user.click(screen.getByRole('button', { name: '添加凭据更改' }))
    const field = screen.getByLabelText('新凭据值')
    expect(field).toHaveValue('')
    expect(field).toHaveAttribute('type', 'password')
    await user.type(screen.getByLabelText('服务器 ID'), 'local')
    await user.type(screen.getByLabelText('键名'), 'CURRENT')
    await user.type(field, 'test-value')

    await user.click(screen.getByRole('button', { name: '添加凭据更改' }))
    const [, clear] = screen.getAllByRole('group', { name: '凭据更改' })
    await user.type(within(clear!).getByLabelText('服务器 ID'), 'local')
    await user.type(within(clear!).getByLabelText('键名'), 'OLD')
    await chooseSelectOption(user, '操作', '清除已保存的值', within(clear!))
    expect(within(clear!).queryByLabelText('新凭据值')).not.toBeInTheDocument()
    await user.click(saveButton())
    const confirmation = screen.getByRole('alertdialog', { name: '保存 MCP 更改？' })
    expect(environmentService.updateEnvironment).not.toHaveBeenCalled()
    await user.click(within(confirmation).getByRole('button', { name: '保存配置' }))
    await waitFor(() => expect(environmentService.updateEnvironment).toHaveBeenCalled())
    const data = vi.mocked(environmentService.updateEnvironment).mock.calls[0]![1]
    expect(data.daemonConfig).toMatchObject({
      builtinAgentsMdPath: '/opt/kk/AGENTS.md',
      localAgent: { maxConcurrentSessions: 6 },
      mcpServers,
    })
    expect(JSON.stringify(data.daemonConfig)).not.toContain('test-value')
    expect(data.mcpSecretPatch).toEqual({ local: { env: {
      CURRENT: { operation: 'SET', value: 'test-value' }, OLD: { operation: 'CLEAR' },
    } } })
  })

  it('preserves the draft across a CAS conflict and saves again with the refreshed version', async () => {
    const user = userEvent.setup()
    vi.mocked(environmentService.updateEnvironment).mockRejectedValueOnce(
      new ApiError('conflict', 409, 'version_conflict', undefined, undefined, 'card changed'),
    )
    open(card)
    const proxy = screen.getByRole('textbox', { name: 'Daemon 代理' })
    await user.clear(proxy)
    await user.type(proxy, 'http://draft.example.com:8081')
    await user.click(saveButton())
    const conflict = await screen.findByRole('alertdialog', { name: '数据已发生变化' })
    expect(environmentService.getEnvironment).not.toHaveBeenCalled()
    vi.mocked(environmentService.getEnvironment).mockResolvedValue({ ...card, version: '12' })
    await user.click(within(conflict).getByRole('button', { name: '刷新' }))
    await waitFor(() => expect(screen.queryByRole('alertdialog')).toBeNull())
    expect(screen.getByRole('textbox', { name: 'Daemon 代理' })).toHaveValue('http://draft.example.com:8081')
    await user.click(saveButton())
    await waitFor(() =>
      expect(vi.mocked(environmentService.updateEnvironment).mock.calls[1]![1].expectedVersion).toBe('12'),
    )
    expect(vi.mocked(environmentService.updateEnvironment).mock.calls[1]![1].daemonConfig.proxyUrl)
      .toBe('http://draft.example.com:8081')
  })

  it('rejects local session concurrency above the protocol limit before calling the API', async () => {
    const user = userEvent.setup()
    open()
    const concurrency = screen.getByRole('spinbutton', { name: '本地会话并发数' })
    expect(concurrency).toHaveAttribute('min', '1')
    expect(concurrency).toHaveAttribute('max', '128')
    fireEvent.change(concurrency, { target: { value: '129' } })
    await user.type(screen.getByRole('textbox', { name: '环境名称' }), 'valid-env')
    fireEvent.submit(concurrency.closest('form')!)
    expect(await screen.findByRole('alert')).toHaveTextContent('请输入 1 到 128 之间的整数。')
    expect(environmentService.createEnvironment).not.toHaveBeenCalled()
  })

  it('validates proxy, LSP JSON and note before calling the API', async () => {
    const user = userEvent.setup()
    open()
    const proxy = screen.getByRole('textbox', { name: 'Daemon 代理' })
    await user.type(proxy, 'https://host:8080')
    await user.click(createButton())
    expect(await screen.findByRole('alert')).toHaveTextContent('Daemon 代理无效')
    expect(environmentService.createEnvironment).not.toHaveBeenCalled()

    await user.clear(proxy)
    await user.type(proxy, 'http://host:8080')
    await user.click(screen.getByRole('checkbox'))
    await user.type(screen.getByRole('textbox', { name: 'LSP servers' }), 'not JSON')
    await user.click(createButton())
    expect(await screen.findByRole('alert')).toHaveTextContent('LSP 服务器配置无效')
    expect(environmentService.createEnvironment).not.toHaveBeenCalled()

    await user.click(screen.getByRole('checkbox'))
    await user.type(screen.getByRole('textbox', { name: '环境名称' }), 'valid-name')
    fireEvent.change(screen.getByRole('textbox', { name: '备注' }), { target: { value: 'x\u2028y' } })
    await user.click(createButton())
    expect(await screen.findByRole('alert')).toHaveTextContent('备注必须为单行')
    expect(environmentService.createEnvironment).not.toHaveBeenCalled()
  })

  it('shows direct proxy and hot update help hints', async () => {
    const user = userEvent.setup()
    open()
    expect(screen.getByRole('textbox', { name: 'Daemon 代理' })).toHaveAttribute(
      'placeholder',
      'http://127.0.0.1:7890',
    )
    const applyHelp = screen.getByRole('button', { name: /帮助：保存后的配置无需重装 Daemon 即可生效/ })
    await user.click(applyHelp)
    expect(applyHelp).toHaveAttribute('aria-expanded', 'true')
    expect(screen.getByText(/运行中的 Daemon 会立即收到完整配置/)).toBeVisible()
    const proxyHelp = screen.getByRole('button', { name: /帮助：Daemon 代理/ })
    await user.click(proxyHelp)
    expect(screen.getAllByText(/仅支持无认证的 http:\/\/host:port/).length).toBeGreaterThan(0)
  })

  it('shows each failed capability beside its configuration section without replacing saved values', () => {
    open({
      ...card,
      daemonConfig: testDaemonConfig({
        ...card.daemonConfig,
        localAgent: { maxConcurrentSessions: 4 },
      }),
      configurationProblems: [
        { capability: 'lsp', version: '8', code: 'INVALID_LSP_COMMAND', field: 'lsp.servers.ts.command' },
        { capability: 'mcp', version: '8', code: 'INVALID_MCP_SERVER', field: 'mcpServers.search.url' },
        { capability: 'local-agent', version: '8', code: 'INVALID_LOCAL_AGENT', field: 'localAgent.maxConcurrentSessions' },
      ],
    })

    const notices = screen.getAllByRole('status')
    expect(notices).toHaveLength(3)
    expect(notices[0]).toHaveTextContent('LSP')
    expect(notices[0]).toHaveTextContent('lsp.servers.ts.command')
    expect(notices[1]).toHaveTextContent('本地 Agent')
    expect(notices[1]).toHaveTextContent('localAgent.maxConcurrentSessions')
    expect(notices[2]).toHaveTextContent('MCP')
    expect(notices[2]).toHaveTextContent('mcpServers.search.url')
    expect(notices.every((notice) => notice.textContent?.includes('仍在使用之前的配置。'))).toBe(true)
    expect(screen.getByRole('textbox', { name: 'LSP servers' })).toHaveValue(
      JSON.stringify(card.daemonConfig.lsp!.servers, null, 2),
    )
    expect(screen.getByRole('spinbutton', { name: '本地会话并发数' })).toHaveValue(4)
    expect(notices.map((notice) => notice.textContent).join(' ')).not.toContain('INVALID_LSP_COMMAND')
  })

  it('shows a duplicate-name server failure inline instead of dropping the draft', async () => {
    const user = userEvent.setup()
    vi.mocked(environmentService.createEnvironment).mockRejectedValue(
      new ApiError('name exists', 409, 'duplicate', undefined, 'ENVIRONMENT_NAME_TAKEN', 'name exists'),
    )
    open()
    await user.type(screen.getByRole('textbox', { name: '环境名称' }), 'taken')
    await user.click(createButton())
    expect(await screen.findByRole('alert')).toHaveTextContent('name exists')
    expect(screen.getByRole('textbox', { name: '环境名称' })).toHaveValue('taken')
    expect(screen.queryByRole('alertdialog')).toBeNull()
  })
})
