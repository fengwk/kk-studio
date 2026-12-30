import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { EnvironmentConfigModal } from './EnvironmentConfigModal'
import { environmentService } from '@/features/environment/environment-service'
import { mcpServersQuery, skillPackagesQuery } from '@/shared/api/catalog-queries'
import { ApiError } from '@/shared/api/client'
import {
  testDaemonConfig,
  testEnvironment,
} from '@/test-support/environment-test-fixtures'

vi.mock('@/shared/api/mcp-service', () => ({ mcpService: {
  list: vi.fn(async () => [{ id: '1', name: 'local' }, { id: '2', name: 'remote' }]),
} }))
vi.mock('@/shared/api/skill-package-service', () => ({ skillPackageService: {
  list: vi.fn(async () => [{ id: '3', name: 'docs' }, { id: '4', name: 'tools' }]),
} }))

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
      name: data.name,
      note: data.note,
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
    expect(screen.getByText('~/.agents/AGENTS.md')).toBeInTheDocument()
    await user.type(screen.getByRole('textbox', { name: '环境名称' }), ' new-host ')
    await user.type(screen.getByRole('textbox', { name: '备注' }), '  my note  ')
    expect(screen.queryByRole('checkbox', { name: '仅使用中继' })).not.toBeInTheDocument()
    await user.click(createButton())
    await waitFor(() =>
      expect(environmentService.createEnvironment).toHaveBeenCalledWith({
        name: 'new-host',
        note: 'my note',
        mcpServerIds: [],
        skillPackageIds: [],
        daemonConfig: {
          localAgent: null,
          bashExecutable: null,
          builtinAgentsMdPaths: ['~/.agents/AGENTS.md'],
          proxyUrl: null,
        },
      }),
    )
    await waitFor(() => expect(created).toHaveBeenCalledTimes(1))
    expect(created.mock.calls[0]![0]).toMatchObject({ name: 'new-host' })
  })

  it('keeps selection order, supports reordering and removes unchecked assets', async () => {
    const user = userEvent.setup()
    const { queryClient } = open({ ...card, mcpServerIds: ['2', '1'], skillPackageIds: ['3'] })
    expect(await screen.findByRole('checkbox', { name: 'remote' })).toBeChecked()
    expect(queryClient.getQueryData(mcpServersQuery.queryKey)).toContainEqual(expect.objectContaining({ name: 'remote' }))
    expect(queryClient.getQueryData(skillPackagesQuery.queryKey)).toContainEqual(expect.objectContaining({ name: 'docs' }))
    expect(screen.queryByRole('button', { name: '添加 MCP 服务器' })).toBeNull()
    await user.click(screen.getByRole('button', { name: '上移 local' }))
    await user.click(screen.getByRole('checkbox', { name: 'docs' }))
    await user.click(screen.getByRole('checkbox', { name: 'tools' }))
    await user.click(screen.getByRole('checkbox', { name: 'docs' }))
    await user.click(saveButton())
    await waitFor(() => expect(environmentService.updateEnvironment).toHaveBeenCalledWith(card.id,
      expect.objectContaining({ mcpServerIds: ['1', '2'], skillPackageIds: ['4', '3'] })))
  })

  it('sends only changed variables and rejects duplicate names before saving', async () => {
    const user = userEvent.setup()
    open({ ...card, variables: { KEEP: true, EDIT: true, OLD: true } })
    const values = screen.getAllByLabelText('变量值')
    expect(values[1]).toHaveAttribute('type', 'password')
    expect(values[1]).toHaveValue('')
    await user.type(values[1]!, 'changed')
    await user.click(screen.getAllByRole('button', { name: '移除' })[2]!)
    await user.click(screen.getByRole('button', { name: '添加环境变量' }))
    const key = screen.getAllByLabelText('变量名')[2]!
    await user.type(key, 'KEEP')
    await user.click(saveButton())
    expect(await screen.findByRole('alert')).toHaveTextContent('不重复')
    expect(environmentService.updateEnvironment).not.toHaveBeenCalled()
    await user.clear(key)
    await user.type(key, '__proto__')
    await user.type(screen.getAllByLabelText('变量值')[2]!, 'added')
    await user.click(saveButton())
    await waitFor(() => expect(environmentService.updateEnvironment).toHaveBeenCalled())
    expect(vi.mocked(environmentService.updateEnvironment).mock.calls[0]![1].variables).toEqual({
      EDIT: { operation: 'SET', value: 'changed' }, OLD: { operation: 'CLEAR' },
      ['__proto__']: { operation: 'SET', value: 'added' },
    })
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
        mcpServerIds: [],
        skillPackageIds: [],
        daemonConfig: {
          localAgent: null,
          bashExecutable: '/bin/bash',
          builtinAgentsMdPaths: ['~/.agents/AGENTS.md'],
          proxyUrl: 'http://proxy.example.com:8080',
        },
      }),
    )
    await waitFor(() => expect(close).toHaveBeenCalled())
  })

  it('edits host rules and concurrency', async () => {
    const user = userEvent.setup()
    const environmentWithNewFields: typeof card = {
      ...card,
      daemonConfig: {
        ...card.daemonConfig,
        builtinAgentsMdPaths: ['/etc/kk/agents.md'],
        localAgent: { maxConcurrentSessions: 9 },
      },
    }
    open(environmentWithNewFields)
    await user.type(screen.getByRole('textbox', { name: '全局 AGENTS.md 路径' }), '/opt/kk/AGENTS.md{Enter}')
    fireEvent.change(screen.getByLabelText('本地 Agent 并发上限'), { target: { value: '6' } })
    await user.click(saveButton())
    await waitFor(() => expect(environmentService.updateEnvironment).toHaveBeenCalled())
    const data = vi.mocked(environmentService.updateEnvironment).mock.calls[0]![1]
    expect(data.daemonConfig).toMatchObject({
      builtinAgentsMdPaths: ['/etc/kk/agents.md', '/opt/kk/AGENTS.md'],
      localAgent: { maxConcurrentSessions: 6 },
    })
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
    const remote = {
      note: 'remote note', relayOnly: true, mcpServerIds: ['2'],
      daemonConfig: {
        ...card.daemonConfig, bashExecutable: null, builtinAgentsMdPaths: ['/etc/AGENTS.md'],
        localAgent: { maxConcurrentSessions: 8 },
      },
    }
    vi.mocked(environmentService.getEnvironment).mockResolvedValue({ ...card, ...remote, version: '12' })
    await user.click(within(conflict).getByRole('button', { name: '刷新' }))
    await waitFor(() => expect(screen.queryByRole('alertdialog')).toBeNull())
    expect(screen.getByRole('textbox', { name: 'Daemon 代理' })).toHaveValue('http://draft.example.com:8081')
    expect(screen.getByRole('textbox', { name: '备注' })).toHaveValue(remote.note)
    expect(environmentService.updateEnvironment).toHaveBeenCalledTimes(1)
    await user.click(saveButton())
    await waitFor(() =>
      expect(vi.mocked(environmentService.updateEnvironment).mock.calls[1]![1].expectedVersion).toBe('12'),
    )
    expect(vi.mocked(environmentService.updateEnvironment).mock.calls[1]![1]).toMatchObject({
      ...remote, daemonConfig: { ...remote.daemonConfig, proxyUrl: 'http://draft.example.com:8081' },
    })
  })

  it('requires explicit review of divergent edits after a CAS conflict', async () => {
    const user = userEvent.setup()
    vi.mocked(environmentService.updateEnvironment).mockRejectedValueOnce(new ApiError('conflict', 409, 'version_conflict'))
    vi.mocked(environmentService.getEnvironment).mockResolvedValue({
      ...card, note: 'remote', version: '8', variables: { HOST: true, PORT: true }, skillPackageIds: ['4'],
    })
    open({ ...card, variables: { HOST: true } })
    await user.type(screen.getByLabelText('变量值'), 'draft')
    await user.click(await screen.findByRole('checkbox', { name: 'docs' }))
    const note = screen.getByRole('textbox', { name: '备注' })
    fireEvent.change(note, { target: { value: 'mine' } })
    await user.click(saveButton())
    await user.click(await screen.findByRole('button', { name: '刷新' }))
    expect(note).toHaveValue('mine')
    expect(saveButton()).toBeDisabled()
    fireEvent.submit(note.closest('form')!)
    expect(environmentService.updateEnvironment).toHaveBeenCalledTimes(1)
    expect(screen.getByDisplayValue('PORT')).toBeInTheDocument()
    await user.click(screen.getByRole('checkbox', { name: /已核对.*备注.*技能包.*环境变量/ }))
    expect(environmentService.updateEnvironment).toHaveBeenCalledTimes(1)
    await user.click(saveButton())
    await waitFor(() => expect(environmentService.updateEnvironment).toHaveBeenLastCalledWith(card.id,
      expect.objectContaining({ expectedVersion: '8', note: 'mine', skillPackageIds: ['3'],
        variables: { HOST: { operation: 'SET', value: 'draft' } } })))
  })

  it('keeps draft and original version when CAS conflict refresh fails', async () => {
    const user = userEvent.setup()
    vi.mocked(environmentService.updateEnvironment).mockRejectedValueOnce(new ApiError('conflict', 409, 'version_conflict'))
    vi.mocked(environmentService.getEnvironment).mockRejectedValueOnce(new Error('refresh failed'))
    open(card)
    const note = screen.getByRole('textbox', { name: '备注' })
    fireEvent.change(note, { target: { value: 'mine' } })
    await user.click(saveButton())
    await user.click(await screen.findByRole('button', { name: '刷新' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('refresh failed')
    expect(note).toHaveValue('mine')
    expect(environmentService.updateEnvironment).toHaveBeenCalledTimes(1)
    await user.click(saveButton())
    await waitFor(() => expect(environmentService.updateEnvironment).toHaveBeenCalledTimes(2))
    expect(vi.mocked(environmentService.updateEnvironment).mock.calls[1]![1]).toMatchObject({ expectedVersion: '7', note: 'mine' })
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

  it('validates name before lower fields, then proxy and note before calling the API', async () => {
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
        { capability: 'mcp', version: '8', code: 'INVALID_MCP_SERVER', field: 'mcpServers.search.url' },
        { capability: 'local-agent', version: '8', code: 'INVALID_LOCAL_AGENT', field: 'localAgent.maxConcurrentSessions' },
      ],
    })

    const notices = screen.getAllByRole('status')
    expect(notices).toHaveLength(2)
    expect(notices[0]).toHaveTextContent('本地 Agent')
    expect(notices[0]).toHaveTextContent('localAgent.maxConcurrentSessions')
    expect(notices[1]).toHaveTextContent('MCP')
    expect(notices[1]).toHaveTextContent('mcpServers.search.url')
    expect(notices.every((notice) => notice.textContent?.includes('仍在使用之前的配置。'))).toBe(true)
    expect(screen.getByRole('textbox', { name: '本地 Agent 并发上限' })).toHaveValue('4')
    expect(notices.map((notice) => notice.textContent).join(' ')).not.toContain('INVALID_MCP_SERVER')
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
