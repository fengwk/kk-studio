import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { EnvironmentConfigModal } from './EnvironmentConfigModal'
import { environmentService } from '@/features/environment/environment-service'
import { ApiError } from '@/shared/api/client'
import type { DaemonMcpServerConfiguration } from '@/shared/api/generated/contracts'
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

function mcpServer(fields: Pick<DaemonMcpServerConfiguration, 'type' | 'url' | 'command' | 'args'>): DaemonMcpServerConfiguration {
  return { enabled: true, description: null, timeoutSeconds: null, cwd: null, includeTools: [], excludeTools: [], ...fields }
}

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
          ts: { command: ['ts-server'], extensions: ['.ts'], rootMarkers: ['pom.xml'], enabled: true, env: {} },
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

  it('turns LSP off when its servers are cleared, like MCP', async () => {
    const user = userEvent.setup()
    open(card)
    await user.click(screen.getByRole('button', { name: '删除 ts' }))
    await user.click(saveButton())
    await waitFor(() => expect(environmentService.updateEnvironment).toHaveBeenCalled())
    expect(vi.mocked(environmentService.updateEnvironment).mock.calls[0]![1].daemonConfig.lsp).toBeNull()
  })

  it('creates a card with name, note, full daemon config and null direct proxy', async () => {
    const user = userEvent.setup()
    const { created } = open()
    expect(screen.getByRole('dialog', { name: '新建环境' })).toBeInTheDocument()
    expect(screen.queryByRole('textbox', { name: 'Studio 地址' })).not.toBeInTheDocument()
    expect(screen.getByText('~/.agents/AGENTS.md')).toBeInTheDocument()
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
          builtinAgentsMdPaths: ['~/.agents/AGENTS.md'],
          lsp: null,
          proxyUrl: null,
        },
      }),
    )
    await waitFor(() => expect(created).toHaveBeenCalledTimes(1))
    expect(created.mock.calls[0]![0]).toMatchObject({ name: 'new-host' })
  })

  it('saves an empty global rules list when all paths are removed', async () => {
    const user = userEvent.setup()
    open(card)
    await user.click(screen.getByRole('button', { name: '移除 ~/.agents/AGENTS.md' }))
    await user.click(saveButton())
    await waitFor(() => expect(environmentService.updateEnvironment).toHaveBeenCalled())
    expect(vi.mocked(environmentService.updateEnvironment).mock.calls[0]![1].daemonConfig.builtinAgentsMdPaths).toEqual([])
  })

  it.each([
    ['123', '不是绝对路径或主目录相对路径'],
    ['~/.agents/AGENTS.md', '已存在'],
  ])('keeps a rejected path editable on blur and prevents submit: %s', async (entry, reason) => {
    const user = userEvent.setup()
    open(card)
    const paths = screen.getByRole('textbox', { name: '全局 AGENTS.md 路径' })
    await user.type(paths, entry)
    expect(screen.queryByRole('alert')).toBeNull()
    await user.tab()
    expect(paths).toHaveValue(entry)
    expect(paths).toHaveAccessibleDescription(expect.stringContaining(`“${entry}” ${reason}`))
    await user.click(saveButton())
    expect(paths).toHaveAttribute('aria-invalid', 'true')
    expect(paths).toHaveFocus()
    expect(environmentService.updateEnvironment).not.toHaveBeenCalled()
    await user.clear(paths)
    expect(screen.queryByRole('alert')).toBeNull()
  })

  it('allows the path list to be corrected after the sixteenth entry', async () => {
    const user = userEvent.setup()
    const existing = Array.from({ length: 16 }, (_, i) => `/rules/${i}.md`)
    open({ ...card, daemonConfig: { ...card.daemonConfig, builtinAgentsMdPaths: existing } })
    const paths = screen.getByRole('textbox', { name: '全局 AGENTS.md 路径' })
    await user.type(paths, '/new.md,')
    expect(paths).toHaveValue('/new.md')
    expect(screen.getByRole('alert')).toHaveTextContent('最多可填写 16 条路径')
    await user.click(screen.getByRole('button', { name: '移除 /rules/0.md' }))
    expect(screen.queryByRole('alert')).toBeNull()
    await user.click(saveButton())
    await waitFor(() => expect(environmentService.updateEnvironment).toHaveBeenCalledOnce())
    expect(vi.mocked(environmentService.updateEnvironment).mock.calls[0]![1].daemonConfig.builtinAgentsMdPaths)
      .toEqual([...existing.slice(1), '/new.md'])
  })

  it('corrects an invalid AGENTS path and saves the corrected value', async () => {
    const user = userEvent.setup()
    open(card)
    const paths = screen.getByRole('textbox', { name: '全局 AGENTS.md 路径' })
    await user.type(paths, '123{Enter}')
    await user.click(saveButton())
    expect(await screen.findByRole('alert')).toHaveTextContent('不是绝对路径或主目录相对路径')
    expect(paths).toHaveFocus()
    expect(environmentService.updateEnvironment).not.toHaveBeenCalled()

    await user.clear(paths)
    await user.type(paths, '~/.config/AGENTS.md{Enter}')
    await user.click(saveButton())
    await waitFor(() => expect(environmentService.updateEnvironment).toHaveBeenCalled())
    expect(vi.mocked(environmentService.updateEnvironment).mock.calls[0]![1].daemonConfig.builtinAgentsMdPaths)
      .toEqual(['~/.agents/AGENTS.md', '~/.config/AGENTS.md'])
  })

  it('keeps LSP extensions editable when an invalid value is submitted', async () => {
    const user = userEvent.setup()
    open(card)
    const lsp = within(screen.getByRole('group', { name: 'LSP 服务器 ts' }))
    const extensions = lsp.getByRole('textbox', { name: '文件后缀' })
    await user.type(extensions, 'invalid extension{Enter}')
    expect(extensions).toHaveValue('invalid extension')
    expect(lsp.queryByText('invalid extension', { exact: true })).not.toBeInTheDocument()
    await user.click(saveButton())
    expect(await lsp.findByRole('alert')).toHaveTextContent('请输入有效的文件后缀，例如 .java。')
    expect(extensions).toHaveFocus()
    expect(extensions).toHaveAttribute('aria-invalid', 'true')
    expect(environmentService.updateEnvironment).not.toHaveBeenCalled()
  })

  it('shows LSP environment variables as fields instead of asking for JSON', async () => {
    const user = userEvent.setup()
    open(card)
    const server = screen.getByRole('group', { name: 'LSP 服务器 ts' })
    expect(server.querySelector('textarea')).toBeNull()
    await user.click(within(server).getByRole('button', { name: '添加环境变量' }))
    await user.type(within(server).getByRole('textbox', { name: '键名' }), 'JAVA_HOME')
    await user.type(within(server).getByRole('textbox', { name: '值' }), '/opt/jdk')
    await user.click(saveButton())
    await waitFor(() => expect(environmentService.updateEnvironment).toHaveBeenCalledOnce())
    expect(vi.mocked(environmentService.updateEnvironment).mock.calls[0]![1].daemonConfig.lsp?.servers.ts).toEqual({
      enabled: true, command: ['ts-server'], extensions: ['.ts'], rootMarkers: ['pom.xml'], firstMatchMarkers: [],
      env: { JAVA_HOME: '/opt/jdk' },
    })
  })

  it('points command argument errors to the single MCP command input', async () => {
    const user = userEvent.setup()
    open({ ...card, daemonConfig: { ...card.daemonConfig, mcpServers: {
      local: mcpServer({ type: 'stdio', command: 'node', args: [] }),
    } } })
    const server = within(screen.getByRole('group', { name: 'MCP 服务器 local' }))
    const command = server.getByRole('textbox', { name: '启动命令' })
    await user.type(command, ' ""')
    await user.click(saveButton())
    expect(command).toHaveFocus()
    expect(command).toHaveAccessibleDescription(server.getByRole('alert').textContent!)
    expect(environmentService.updateEnvironment).not.toHaveBeenCalled()
  })

  it('routes a malformed command to its field even with an invalid draft MCP name', async () => {
    const user = userEvent.setup()
    open(card)
    await user.click(screen.getByRole('button', { name: '添加 MCP 服务器' }))
    const added = within(screen.getByRole('group', { name: /^MCP 服务器 \d+$/u }))
    await user.type(added.getByRole('textbox', { name: '名称' }), '测试 server')
    const command = screen.getByRole('group', { name: 'MCP 服务器 测试 server' })
    const input = within(command).getByRole('textbox', { name: '启动命令' })
    await user.type(input, 'node "')
    await user.click(saveButton())
    expect(input).toHaveAttribute('aria-invalid', 'true')
    expect(within(command).getByRole('alert')).toBeVisible()
    expect(environmentService.updateEnvironment).not.toHaveBeenCalled()
  })

  it('focuses the editable value rather than a saved credential key', async () => {
    const user = userEvent.setup()
    open({ ...card, daemonConfig: { ...card.daemonConfig, mcpServers: {
      remote: { ...mcpServer({ type: 'http', url: 'https://mcp.example.com' }), secretConfigured: { 'headers.Authorization': true } },
    } } })
    const server = within(screen.getByRole('group', { name: 'MCP 服务器 remote' }))
    const value = server.getByLabelText('新凭据值')
    await user.type(value, ' ')
    await user.click(saveButton())
    expect(value).toHaveFocus()
    expect(server.getByDisplayValue('Authorization')).not.toHaveAttribute('aria-invalid', 'true')
    expect(value).toHaveAccessibleDescription(server.getByRole('alert').textContent!)
    expect(environmentService.updateEnvironment).not.toHaveBeenCalled()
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
    const lsp = screen.getByRole('group', { name: 'LSP 服务器 ts' })
    expect(within(lsp).getByRole('textbox', { name: '名称' })).toHaveValue('ts')
    expect(within(lsp).getByRole('textbox', { name: '启动命令' })).toHaveValue('ts-server')
    expect(within(lsp).getByText('.ts', { exact: true })).toBeInTheDocument()
    expect(within(lsp).getByRole('switch', { name: '启用 ts' })).toBeChecked()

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
          builtinAgentsMdPaths: ['~/.agents/AGENTS.md'],
          lsp: {
            servers: {
              ts: {
                enabled: true,
                command: ['ts-server'],
                extensions: ['.ts'],
                rootMarkers: ['pom.xml'],
                firstMatchMarkers: [],
                env: {},
              },
            },
          },
          proxyUrl: 'http://proxy.example.com:8080',
        },
      }),
    )
    await waitFor(() => expect(close).toHaveBeenCalled())
  })

  it('maps URL validation to invalidUrl for dotted MCP server ids', async () => {
    const user = userEvent.setup()
    open({
      ...card,
      daemonConfig: {
        ...card.daemonConfig,
        mcpServers: { 'my.server': mcpServer({ type: 'http', url: 'https://mcp.example.com/mcp' }) },
      },
    })
    const group = within(screen.getByRole('group', { name: 'MCP 服务器 my.server' }))
    await user.clear(group.getByRole('textbox', { name: 'URL' }))
    await user.type(group.getByRole('textbox', { name: 'URL' }), 'https://mcp.example.com/mcp?bad=1')
    await user.click(saveButton())

    await waitFor(() => expect(group.getByText('请输入不超过 2048 字符的有效 HTTP(S) URL，且不含凭据、查询参数或片段。')).toBeInTheDocument())
    expect(environmentService.updateEnvironment).not.toHaveBeenCalled()
  })

  it('shows MCP secret keys and status without copying status into editable or saved configuration', async () => {
    const user = userEvent.setup()
    const publicServers = {
      remote: mcpServer({ type: 'http', url: 'https://mcp.example.com/mcp' }),
      local: mcpServer({ type: 'stdio', command: 'mcp-server', args: [] }),
    }
    const mcpServers = {
      remote: { ...publicServers.remote, secretConfigured: { 'headers.Authorization': true } },
      local: { ...publicServers.local, secretConfigured: { 'env.API_TOKEN': false } },
    }
    open({
      ...card,
      daemonConfig: { ...card.daemonConfig, mcpServers },
    })

    const remote = within(screen.getByRole('group', { name: 'MCP 服务器 remote' }))
    expect(remote.getByRole('textbox', { name: '名称' })).toHaveAttribute('readonly')
    expect(remote.getByRole('textbox', { name: 'URL' })).toHaveValue(publicServers.remote.url)
    expect(remote.getByRole('switch', { name: '启用 remote' })).toBeChecked()
    expect(remote.getByDisplayValue('Authorization')).toHaveAttribute('readonly')
    expect(remote.getByPlaceholderText('已保存，留空保持不变')).toHaveValue('')
    const local = within(screen.getByRole('group', { name: 'MCP 服务器 local' }))
    expect(local.getByDisplayValue('API_TOKEN')).toHaveAttribute('readonly')
    expect(local.getByPlaceholderText('未设置')).toHaveValue('')

    expect(remote.queryByRole('textbox', { name: '工作目录' })).toBeNull()
    await user.type(local.getByRole('textbox', { name: '工作目录' }), '/opt/mcp')
    await user.type(remote.getByRole('textbox', { name: '说明' }), 'Remote tools')
    await user.type(remote.getByRole('textbox', { name: '超时（秒）' }), '45')
    await user.click(remote.getByRole('switch', { name: '启用 remote' }))
    await user.type(remote.getByRole('textbox', { name: '可用工具' }), 'search')
    await user.type(remote.getByRole('textbox', { name: '禁用工具' }), 'dangerous')

    await user.click(saveButton())
    await waitFor(() => expect(environmentService.updateEnvironment).toHaveBeenCalled())
    expect(screen.queryByRole('alertdialog')).toBeNull()
    const data = vi.mocked(environmentService.updateEnvironment).mock.calls[0]![1]
    expect(data.daemonConfig.mcpServers).toEqual({
      local: { ...publicServers.local, cwd: '/opt/mcp' },
      remote: {
        ...publicServers.remote,
        description: 'Remote tools',
        timeoutSeconds: 45,
        enabled: false,
        includeTools: ['search'],
        excludeTools: ['dangerous'],
      },
    })
    expect(data.mcpSecretPatch).toBeUndefined()
    expect(JSON.stringify(data)).not.toContain('secretConfigured')
  })

  it('edits host rules and concurrency and sends MCP credentials only as explicit operations', async () => {
    const user = userEvent.setup()
    const mcpServers = {
      local: mcpServer({ type: 'stdio', command: 'node', args: ['server.js'] }),
    } satisfies typeof card.daemonConfig.mcpServers
    const configuredMcpServers = {
      local: { ...mcpServers.local, secretConfigured: { 'env.OLD': true } },
    }
    const environmentWithNewFields: typeof card = {
      ...card,
      daemonConfig: {
        ...card.daemonConfig,
        builtinAgentsMdPaths: ['/etc/kk/agents.md'],
        localAgent: { maxConcurrentSessions: 9 },
        mcpServers: configuredMcpServers,
      },
    }
    open(environmentWithNewFields)
    await user.type(screen.getByRole('textbox', { name: '全局 AGENTS.md 路径' }), '/opt/kk/AGENTS.md{Enter}')
    fireEvent.change(screen.getByLabelText('本地 Agent 并发上限'), { target: { value: '6' } })
    const mcp = within(screen.getByRole('group', { name: 'MCP 服务器 local' }))
    expect(mcp.getByRole('textbox', { name: '启动命令' })).toHaveValue('node server.js')
    await user.click(mcp.getByRole('button', { name: '删除 OLD' }))
    expect(mcp.queryByDisplayValue('OLD')).toBeNull()
    await user.click(mcp.getByRole('button', { name: '添加环境变量' }))
    const field = mcp.getByLabelText('新凭据值')
    expect(field).toHaveValue('')
    expect(field).toHaveAttribute('type', 'password')
    expect(field).toHaveAttribute('autocomplete', 'new-password')
    await user.type(mcp.getByLabelText('键名'), 'CURRENT')
    await user.type(field, 'test-value')

    await user.click(saveButton())
    const confirmation = screen.getByRole('alertdialog', { name: '保存 MCP 更改？' })
    expect(environmentService.updateEnvironment).not.toHaveBeenCalled()
    await user.click(within(confirmation).getByRole('button', { name: '保存配置' }))
    await waitFor(() => expect(environmentService.updateEnvironment).toHaveBeenCalled())
    const data = vi.mocked(environmentService.updateEnvironment).mock.calls[0]![1]
    expect(data.daemonConfig).toMatchObject({
      builtinAgentsMdPaths: ['/etc/kk/agents.md', '/opt/kk/AGENTS.md'],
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
    const concurrency = screen.getByRole('textbox', { name: '本地 Agent 并发上限' })
    await user.click(screen.getByRole('button', { name: '帮助：本地 Agent 并发上限' }))
    expect(screen.getAllByText(/达到上限后，新任务会被拒绝。空闲会话不占名额/).length).toBeGreaterThan(0)
    await user.type(concurrency, '4e')
    expect(concurrency).toHaveValue('4')
    fireEvent.change(concurrency, { target: { value: '129' } })
    await user.type(screen.getByRole('textbox', { name: '环境名称' }), 'valid-env')
    fireEvent.submit(concurrency.closest('form')!)
    expect(await screen.findByRole('alert')).toHaveTextContent('请输入 1 到 128 之间的整数。')
    expect(environmentService.createEnvironment).not.toHaveBeenCalled()
  })

  it('validates name before lower fields, then proxy, LSP fields and note before calling the API', async () => {
    const user = userEvent.setup()
    open()
    const proxy = screen.getByRole('textbox', { name: 'Daemon 代理' })
    await user.type(proxy, 'https://host:8080')
    await user.click(createButton())
    expect(await screen.findByRole('alert')).toHaveTextContent('名称必须非空')
    expect(environmentService.createEnvironment).not.toHaveBeenCalled()

    await user.type(screen.getByRole('textbox', { name: '环境名称' }), 'valid-name')
    await user.click(createButton())
    expect(await screen.findByRole('alert')).toHaveTextContent('Daemon 代理无效')
    expect(environmentService.createEnvironment).not.toHaveBeenCalled()

    await user.clear(proxy)
    await user.type(proxy, 'http://host:8080')
    await user.click(screen.getByRole('button', { name: '添加 LSP 服务器' }))
    const draft = screen.getByRole('group', { name: 'LSP 服务器 1' })
    await user.type(within(draft).getByRole('textbox', { name: '名称' }), 'ts')
    const lsp = screen.getByRole('group', { name: 'LSP 服务器 ts' })
    await user.type(within(lsp).getByRole('textbox', { name: '启动命令' }), 'ts-server')
    const extensions = within(lsp).getByRole('textbox', { name: '文件后缀' })
    await user.type(extensions, 'invalid extension')
    await user.click(createButton())
    expect(await screen.findByRole('alert')).toHaveTextContent('请输入有效的文件后缀，例如 .java。')
    expect(extensions).toHaveAttribute('aria-invalid', 'true')
    expect(environmentService.createEnvironment).not.toHaveBeenCalled()

    await user.click(screen.getByRole('button', { name: '删除 ts' }))
    fireEvent.change(screen.getByRole('textbox', { name: '备注' }), { target: { value: 'x\u2028y' } })
    await user.click(createButton())
    expect(await screen.findByRole('alert')).toHaveTextContent('备注必须为单行')
    expect(environmentService.createEnvironment).not.toHaveBeenCalled()
  })

  it('shows the proxy help hint without an apply notice', async () => {
    const user = userEvent.setup()
    open()
    expect(screen.getByRole('textbox', { name: 'Daemon 代理' })).toHaveAttribute(
      'placeholder',
      'http://127.0.0.1:7890',
    )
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
    const lsp = screen.getByRole('group', { name: 'LSP 服务器 ts' })
    expect(within(lsp).getByRole('textbox', { name: '启动命令' })).toHaveValue('ts-server')
    expect(screen.getByRole('textbox', { name: '本地 Agent 并发上限' })).toHaveValue('4')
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

  it('classifies command errors on LSP server IDs named env without mistaking them for env vars', async () => {
    const user = userEvent.setup()
    open()
    await user.type(screen.getByRole('textbox', { name: '环境名称' }), 'env-id-test')
    await user.click(screen.getByRole('button', { name: '添加 LSP 服务器' }))
    const draft = within(screen.getByRole('group', { name: 'LSP 服务器 1' }))
    await user.type(draft.getByRole('textbox', { name: '名称' }), 'foo.env')
    await user.type(draft.getByRole('textbox', { name: '文件后缀' }), '.go{Enter}')
    await user.click(createButton())
    expect(await screen.findByRole('alert')).toHaveTextContent('LSP 服务器配置无效')

    await user.type(draft.getByRole('textbox', { name: '名称' }), '.bad!')
    await user.type(draft.getByRole('textbox', { name: '启动命令' }), 'gopls')
    await user.click(createButton())
    expect(await screen.findByRole('alert')).toHaveTextContent('LSP 服务器配置无效')

    await user.clear(draft.getByRole('textbox', { name: '名称' }))
    await user.type(draft.getByRole('textbox', { name: '名称' }), 'foo.env')
    await user.click(draft.getByRole('button', { name: '添加环境变量' }))
    await user.type(draft.getByLabelText('键名'), '9BAD')
    await user.click(createButton())
    expect(await screen.findByRole('alert')).toHaveTextContent('请检查环境变量的名称和值')
  })

  it('rejects duplicate MCP tool names inline and strips non-digits from timeout', async () => {
    const user = userEvent.setup()
    open()
    await user.type(screen.getByRole('textbox', { name: '环境名称' }), 'mcp-inline-test')
    await user.click(screen.getByRole('button', { name: '添加 MCP 服务器' }))
    const draft = within(screen.getByRole('group', { name: 'MCP 服务器 1' }))
    const timeout = draft.getByRole('textbox', { name: '超时（秒）' })
    await user.type(timeout, '30e-')
    expect(timeout).toHaveValue('30')

    const include = draft.getByRole('textbox', { name: '可用工具' })
    await user.type(include, 'search{Enter}')
    await user.type(include, 'search{Enter}')
    expect(screen.getByRole('alert')).toHaveTextContent('工具名「search」重复。')
  })
})
