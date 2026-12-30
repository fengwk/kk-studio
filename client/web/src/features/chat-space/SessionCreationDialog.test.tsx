import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError, PageAccountAbortError } from '@/shared/api/client'
import { agentService } from '@/shared/api/agent-service'
import type { AgentDTO } from '@/shared/api/generated/contracts'
import { queryKeys } from '@/shared/lib/query-keys'
import { SessionCreationDialog } from './SessionCreationDialog'
import * as api from './chat-space-api'
import { chatSpaceKeys } from './queries'

const environment = { id: 'env', name: 'Build', ownerId: 'me', sharedInSpace: false, status: 'READY' as const, capabilities: [] }

const personal: AgentDTO = {
  id: 'agent', name: 'Coder', driver: 'builtin', sharedSpaceCount: 0,
  tools: [], skillIds: [], useProjectSkills: false, allowDelegation: false, subagentIds: [], launchArgs: [], version: '1', createdAt: 0, updatedAt: 0,
}

beforeEach(() => {
  vi.spyOn(agentService, 'listAgents').mockResolvedValue([personal])
  vi.spyOn(api, 'listChatSpaceAgents').mockResolvedValue([])
  vi.spyOn(api, 'listChatSpaceEnvironments').mockResolvedValue([environment])
  vi.stubGlobal('fetch', vi.fn(async () => Response.json({ available: true })))
})
afterEach(() => { cleanup(); vi.restoreAllMocks(); vi.unstubAllGlobals() })

type CreateSession = Parameters<typeof SessionCreationDialog>[0]['onCreate']

async function chooseExistingMode() {
  await waitFor(() => expect(screen.getByRole('button', { name: '目录方式' })).toBeEnabled())
  fireEvent.click(screen.getByRole('button', { name: '目录方式' }))
  fireEvent.click(await screen.findByRole('option', { name: '使用已有目录' }))
}

function setup(onCreate: CreateSession = vi.fn()) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  render(<MemoryRouter><QueryClientProvider client={client}>
    <SessionCreationDialog spaceId="room" userId="me" onCreate={onCreate} onCancel={vi.fn()} />
  </QueryClientProvider></MemoryRouter>)
  return client
}

const localA: AgentDTO = { ...personal, driver: 'local', runtime: 'claude', environmentId: 'env' }
const localB = { ...localA, id: 'second', name: 'Second', environmentId: 'other' }

async function confirmPlacement(create: CreateSession) {
  vi.mocked(agentService.listAgents).mockResolvedValue([localA, localB])
  vi.mocked(api.listChatSpaceEnvironments).mockResolvedValue([environment, { ...environment, id: 'other', name: 'Other' }])
  vi.spyOn(api, 'browseHostDirectories').mockImplementation(async (_, env) => ({
    path: env === 'env' ? '/only-a' : '/only-b', parent: '/', roots: ['/'], directories: [], hasMore: false,
  }))
  const client = setup(create)
  await chooseExistingMode()
  fireEvent.change(screen.getByLabelText('标题'), { target: { value: 'Draft' } })
  await waitFor(() => expect(screen.getByRole('combobox')).toBeEnabled())
  fireEvent.focus(screen.getByRole('combobox'))
  fireEvent.click(await screen.findByRole('option', { name: '/only-a' }))
  const button = screen.getByRole('button', { name: '创建会话' })
  await waitFor(() => expect(button).toBeEnabled())
  return { client, button, agent: screen.getByRole('button', { name: 'Agent' }) }
}

describe('SessionCreationDialog', () => {
  it.each(['rebind', 'remove', 'manual'])('requires directory confirmation on a new host: %s', async mode => {
    const create = vi.fn()
    const { client, button, agent } = await confirmPlacement(create)
    if (mode !== 'manual') {
      act(() => { client.setQueryData(queryKeys.agents.list, mode === 'remove' ? [localB] : [{ ...localA, environmentId: 'other' }]) })
      await waitFor(() => expect(agent).toHaveAttribute('data-value', ''))
      expect(screen.getByRole('combobox')).toBeDisabled()
      expect(button).toBeDisabled()
      fireEvent.submit(button.closest('form')!)
      expect(create).not.toHaveBeenCalled()
    }
    fireEvent.click(agent)
    fireEvent.click(screen.getByRole('option', { name: mode === 'rebind' ? 'Coder' : 'Second' }))
    expect(screen.getByLabelText('环境')).toHaveAttribute('data-value', 'other')
    expect(screen.getByRole('combobox')).toHaveValue('')
    expect(button).toBeDisabled()
    fireEvent.focus(screen.getByRole('combobox'))
    fireEvent.click(await screen.findByRole('option', { name: '/only-b' }))
    await waitFor(() => expect(button).toBeEnabled())
    fireEvent.click(button)
    expect(create).toHaveBeenCalledWith(expect.objectContaining({ workspaceMode: 'EXISTING', cwd: '/only-b', environmentId: 'other' }), expect.any(String))
  })

  it('keeps the original target through unknown retries and requires reselection after rejection', async () => {
    const create = vi.fn().mockRejectedValueOnce(new PageAccountAbortError('locked', true))
      .mockRejectedValueOnce(new PageAccountAbortError('sent', false))
      .mockRejectedValueOnce(new PageAccountAbortError('locked', true))
      .mockRejectedValueOnce(new ApiError('expired', 401)).mockRejectedValueOnce(new ApiError('timeout', 408))
      .mockRejectedValueOnce(new ApiError('limited', 429)).mockRejectedValueOnce(new ApiError('conflict', 409))
    const { client, button, agent } = await confirmPlacement(create)
    fireEvent.click(button)
    await screen.findByRole('alert')
    expect(agent).toBeEnabled()
    fireEvent.click(button)
    await screen.findByRole('button', { name: '重试创建' })
    act(() => { client.setQueryData(queryKeys.agents.list, [localB]) })
    await waitFor(() => expect(agent).not.toHaveTextContent('Coder'))
    for (let index = 0; index < 5; index++) {
      expect(agent).toBeDisabled()
      fireEvent.click(screen.getByRole('button', { name: '重试创建' }))
      await screen.findByRole('alert')
    }
    expect(create.mock.calls[1]?.[1]).not.toBe(create.mock.calls[0]?.[1])
    expect(create.mock.calls.slice(2)).toEqual(Array(5).fill(create.mock.calls[1]))
    expect(agent).toBeEnabled()
    act(() => { client.setQueryData(queryKeys.agents.list, [localA]) })
    fireEvent.click(agent)
    const restored = await screen.findByRole('option', { name: 'Coder' })
    expect(button).toBeDisabled()
    expect(screen.getByRole('combobox')).toBeDisabled()
    fireEvent.click(restored)
    expect(button).toBeDisabled()
    expect(screen.getByRole('combobox')).toHaveValue('')
    fireEvent.focus(screen.getByRole('combobox'))
    fireEvent.click(await screen.findByRole('option', { name: '/only-a' }))
    await waitFor(() => expect(button).toBeEnabled())
    fireEvent.click(button)
    expect(create).toHaveBeenCalledTimes(8)
    expect(create.mock.calls[7]?.[1]).not.toBe(create.mock.calls[1]?.[1])
  })

  it('links to missing prerequisites and leaves the first message and attachments to the composer', async () => {
    vi.mocked(agentService.listAgents).mockResolvedValue([])
    vi.mocked(api.listChatSpaceEnvironments).mockResolvedValue([])
    setup()
    expect(await screen.findByRole('link', { name: '打开 Agent 设置' })).toHaveAttribute('href','/settings/agents')
    expect(screen.getByRole('link', { name: '打开环境设置' })).toHaveAttribute('href','/settings/environments')
    expect(screen.queryByRole('combobox', { name: '工作目录' })).toBeNull()
    expect(screen.getByRole('button', { name: '目录方式' })).toBeDisabled()
    expect(screen.getByRole('button', { name: '创建会话' })).toBeDisabled()
    expect(screen.getByRole('dialog').querySelector('input[type=file]')).toBeNull()
    expect(screen.getAllByRole('textbox')).toHaveLength(1)
  })

  it('offers personal Agents first, deduplicates shares, and excludes archived Agents and offline hosts', async () => {
    let finish!: (agents: AgentDTO[]) => void
    vi.mocked(agentService.listAgents).mockReturnValue(new Promise(resolve => { finish = resolve }))
    vi.mocked(api.listChatSpaceAgents).mockResolvedValue([
      { id: 'shared', name: 'Reviewer', driver: 'local', ownerId: 'sam', sharedInSpace: true },
      { id: 'both', name: 'Planner', driver: 'builtin', ownerId: 'me', sharedInSpace: true }])
    vi.mocked(api.listChatSpaceEnvironments).mockResolvedValue([
      { ...environment, id: 'offline', status: 'OFFLINE' }, environment])
    setup()
    const selector = screen.getByRole('button', { name: 'Agent' })
    await waitFor(() => expect(screen.getByRole('button', { name: '环境' })).toHaveTextContent('Build (自有)'))
    expect(selector).toBeDisabled()
    expect(selector).toHaveAttribute('data-value', '')
    finish([personal,
      { ...personal, id: 'both', name: 'Planner', sharedSpaceCount: 1 }])
    await waitFor(() => expect(selector).toHaveTextContent('Coder'))
    fireEvent.click(selector)
    expect(screen.getAllByRole('option').map(option => option.textContent))
      .toEqual(['Coder', 'Planner', 'Reviewer'])
    fireEvent.click(screen.getByRole('option', { name: 'Reviewer' }))
    fireEvent.click(screen.getByRole('button', { name: '环境' }))
    expect(screen.getAllByRole('option').map(option => option.textContent)).toEqual(['Build (自有)'])
  })

  it('preserves a selected Agent and an in-progress host path through catalog reorder and removal', async () => {
    const otherAgent = { ...personal, id: 'other-agent', name: 'Reviewer' }
    const otherHost = { ...environment, id: 'other-host', name: 'Other' }
    vi.mocked(agentService.listAgents).mockResolvedValue([personal, otherAgent])
    vi.mocked(api.listChatSpaceEnvironments).mockResolvedValue([environment, otherHost])
    vi.spyOn(api, 'browseHostDirectories').mockResolvedValue({ path: '/work', parent: '/', roots: ['/'], directories: ['project'], hasMore: false })
    const client = setup()
    await chooseExistingMode()
    const agent = screen.getByRole('button', { name: 'Agent' })
    await waitFor(() => expect(agent).toBeEnabled())
    fireEvent.click(agent)
    fireEvent.click(screen.getByRole('option', { name: 'Coder' }))
    const cwd = screen.getByRole('combobox', { name: '工作目录' })
    fireEvent.change(cwd, { target: { value: '/work/proj' } })
    await screen.findByRole('option', { name: 'project' })
    fireEvent.keyDown(cwd, { key: 'Escape' })
    const environmentsKey = chatSpaceKeys.environments('room')
    act(() => {
      client.setQueryData(queryKeys.agents.list, [otherAgent, personal])
      client.setQueryData(environmentsKey, [otherHost, environment])
    })
    fireEvent.click(agent)
    await waitFor(() => expect(screen.getAllByRole('option').map(option => option.textContent))
      .toEqual(['Coder', 'Reviewer']))
    fireEvent.keyDown(agent, { key: 'Escape' })
    expect(agent).toHaveTextContent('Coder')
    expect(screen.getByRole('button', { name: '环境' })).toHaveTextContent('Build (自有)')

    act(() => { client.setQueryData(environmentsKey, [otherHost]) })
    await waitFor(() => expect(cwd).toBeDisabled())
    expect(cwd).toHaveValue('/work/proj')
    expect(screen.getByRole('button', { name: '创建会话' })).toBeDisabled()
  })

  it('browses pages on the selected host and freezes only the placement on an unknown create outcome', async () => {
    const browse = vi.spyOn(api, 'browseHostDirectories').mockImplementation(async (_space, _env, query) => {
      const path = query.path ?? 'D:/home'
      return { path, parent: 'D:/', roots: ['C:/','D:/'], directories: query.after ? ['项目 A'] : path === 'D:/home' ? ['a'] : [], hasMore: !query.after && path === 'D:/home' }
    })
    const create = vi.fn().mockRejectedValueOnce(new Error('unknown')).mockResolvedValue(undefined)
    setup(create)
    await chooseExistingMode()
    fireEvent.change(screen.getByRole('textbox', { name: '标题' }), { target: { value: 'Design' } })
    await waitFor(() => expect(screen.getByRole('combobox', { name: '工作目录' })).toBeEnabled())
    const field = screen.getByRole('combobox', { name: '工作目录' })
    fireEvent.focus(field)
    fireEvent.click(await screen.findByRole('button', { name: '更多目录' }))
    await screen.findByRole('option', { name: '项目 A' })
    fireEvent.change(field, { target: { value: '项' } })
    expect(screen.getAllByRole('dialog')).toHaveLength(1)
    expect(screen.getAllByRole('option')).toHaveLength(1)
    expect(screen.getByRole('button', { name: '创建会话' })).toBeDisabled()
    fireEvent.keyDown(field, { key: 'ArrowDown' })
    fireEvent.keyDown(field, { key: 'Enter' })
    await screen.findByText('没有子目录')
    fireEvent.keyDown(field, { key: 'Escape' })
    expect(screen.queryByRole('listbox')).not.toBeInTheDocument()
    expect(browse).toHaveBeenCalledWith('room','env', { path: 'D:/home', after:'a' },expect.any(AbortSignal))
    fireEvent.click(screen.getByRole('button', { name: '创建会话' }))
    fireEvent.click(await screen.findByRole('button', { name: '重试创建' }))
    await waitFor(() => expect(create).toHaveBeenCalledTimes(2))
    expect(create.mock.calls[0]).toEqual([{ title:'Design', groupId:null, environmentId:'env', workspaceMode:'EXISTING', agentId:'agent', cwd:'D:/home/项目 A' },expect.any(String)])
    expect(create.mock.calls[1]).toEqual(create.mock.calls[0])
  })

  // Hosts list names in byte order, so a home directory's dot folders can fill the first page.
  it('loads further pages until a typed prefix matches a folder', async () => {
    const browse = vi.spyOn(api, 'browseHostDirectories').mockImplementation(async (_space, _env, query) => ({
      path: '/srv', parent: '/', roots: ['/'],
      directories: query.after ? ['proj', 'work'] : ['.cache', '.config'], hasMore: !query.after,
    }))
    setup()
    await chooseExistingMode()
    fireEvent.change(screen.getByRole('textbox', { name: '标题' }), { target: { value: 'Design' } })
    await waitFor(() => expect(screen.getByRole('combobox', { name: '工作目录' })).toBeEnabled())
    fireEvent.change(screen.getByRole('combobox', { name: '工作目录' }), { target: { value: '/srv/pro' } })
    expect(await screen.findByRole('option', { name: 'proj' })).toBeVisible()
    expect(screen.queryByRole('button', { name: '更多目录' })).not.toBeInTheDocument()
    expect(browse).toHaveBeenCalledWith('room', 'env', { path: '/srv', after: '.config' }, expect.any(AbortSignal))
  })

  it('prefers an exact host name and completes a unique prefix with Tab', async () => {
    vi.spyOn(api, 'browseHostDirectories').mockImplementation(async (_space, _env, query) => {
      const path = query.path ?? '/work'
      return { path, parent: '/', roots: ['/'], hasMore: false,
        directories: path === '/work' ? ['Demo', 'demo'] : path === '/work/demo' ? ['src'] : [] }
    })
    const create = vi.fn().mockResolvedValue(undefined)
    setup(create)
    await chooseExistingMode()
    fireEvent.change(screen.getByRole('textbox', { name: '标题' }), { target: { value: 'Review' } })
    await waitFor(() => expect(screen.getByRole('combobox', { name: '工作目录' })).toBeEnabled())
    const field = screen.getByRole('combobox', { name: '工作目录' })
    fireEvent.change(field, { target: { value: '/work/demo' } })
    await screen.findByRole('option', { name: 'Demo' })
    fireEvent.keyDown(field, { key: 'Enter' })
    expect(field).toHaveValue('/work/demo/')
    await screen.findByRole('option', { name: 'src' })
    fireEvent.change(field, { target: { value: '/work/demo/s' } })
    fireEvent.keyDown(field, { key: 'Tab' })
    await waitFor(() => expect(screen.getByRole('button', { name: '创建会话' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: '创建会话' }))
    expect(create).toHaveBeenCalledWith(expect.objectContaining({ cwd: '/work/demo/src' }), expect.any(String))
  })

  it('pins a Local Agent to its bound Environment and blocks creation when that host is unavailable', async () => {
    const local: AgentDTO = {
      ...personal, id: 'local', name: 'Local', driver: 'local', environmentId: 'other', runtime: 'claude',
    }
    const other = { ...environment, id: 'other', name: 'Other' }
    vi.mocked(agentService.listAgents).mockResolvedValue([local])
    vi.mocked(api.listChatSpaceEnvironments).mockResolvedValue([environment, other])
    vi.spyOn(api, 'browseHostDirectories').mockResolvedValue({ path: '/work', parent: '/', roots: ['/'], directories: [], hasMore: false })
    const create = vi.fn().mockResolvedValue(undefined)
    setup(create)
    await chooseExistingMode()
    await waitFor(() => expect(screen.getByRole('button', { name: '环境' })).toHaveTextContent('Other (自有)'))
    expect(screen.getByRole('button', { name: '环境' })).toBeDisabled()
    fireEvent.change(screen.getByRole('textbox', { name: '标题' }), { target: { value: 'Bound' } })
    const cwd = screen.getByRole('combobox', { name: '工作目录' })
    await waitFor(() => expect(cwd).toBeEnabled())
    fireEvent.change(cwd, { target: { value: '/work' } })
    fireEvent.keyDown(cwd, { key: 'Enter' })
    await waitFor(() => expect(screen.getByRole('button', { name: '创建会话' })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: '创建会话' }))
    expect(create).toHaveBeenCalledWith(expect.objectContaining({ environmentId: 'other', agentId: 'local', cwd: '/work' }), expect.any(String))
  })

  it('shows an unavailable binding instead of substituting another Environment', async () => {
    const local: AgentDTO = {
      ...personal, id: 'local', name: 'Local', driver: 'local', environmentId: 'gone', runtime: 'claude',
    }
    vi.mocked(agentService.listAgents).mockResolvedValue([local])
    setup()
    await waitFor(() => expect(screen.getByText('此 Agent 绑定的环境不可用：gone')).toBeInTheDocument())
    expect(screen.getByRole('button', { name: '环境' })).toBeDisabled()
    expect(screen.getByRole('button', { name: '环境' })).toHaveTextContent('gone')
    expect(screen.getByRole('button', { name: '创建会话' })).toBeDisabled()
  })

  it('does not reuse a selected path after changing environments or select a failed listing', async () => {
    vi.mocked(api.listChatSpaceEnvironments).mockResolvedValue([environment, { ...environment,id:'other',name:'Other' }])
    vi.spyOn(api, 'browseHostDirectories').mockImplementation(async (_space, env) => {
      if (env === 'other') throw new Error('unavailable')
      return { path: '/home', parent: '/', roots: ['/'], directories: [], hasMore: false }
    })
    setup()
    await chooseExistingMode()
    fireEvent.change(screen.getByRole('textbox', { name: '标题' }), { target: { value: 'Design' } })
    await waitFor(() => expect(screen.getByRole('combobox', { name: '工作目录' })).toBeEnabled())
    fireEvent.focus(screen.getByRole('combobox', { name: '工作目录' }))
    fireEvent.click(await screen.findByRole('option', { name: '/home' }))
    expect(screen.getByRole('combobox', { name: '工作目录' })).toHaveValue('/home/')
    await waitFor(() => expect(screen.getByRole('button', { name: '创建会话' })).toBeEnabled())
    fireEvent.click(screen.getByLabelText('环境'))
    fireEvent.click(screen.getByRole('option', { name:/Other/ }))
    expect(screen.getByRole('combobox', { name: '工作目录' })).toHaveValue('')
    fireEvent.click(screen.getByRole('combobox', { name: '工作目录' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('无法浏览此目录')
    expect(screen.queryByRole('option')).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: '创建会话' })).toBeDisabled()
  })

  it('defaults to a managed directory, omits cwd, and falls back to existing when capability is unavailable', async () => {
    const create = vi.fn().mockResolvedValue(undefined)
    setup(create)
    fireEvent.change(screen.getByRole('textbox', { name: '标题' }), { target: { value: 'Managed' } })
    expect(screen.queryByRole('combobox', { name: '工作目录' })).toBeNull()
    const managedButton = screen.getByRole('button', { name: '创建会话' })
    await waitFor(() => expect(managedButton).toBeEnabled())
    fireEvent.click(managedButton)
    expect(create).toHaveBeenCalledWith({
      title: 'Managed', groupId: null, environmentId: 'env', workspaceMode: 'MANAGED', agentId: 'agent',
    }, expect.any(String))

    cleanup()
    vi.stubGlobal('fetch', vi.fn(async () => Response.json({ available: false })))
    vi.spyOn(api, 'browseHostDirectories').mockResolvedValue({ path: '/work', parent: '/', roots: ['/'], directories: [], hasMore: false })
    const fallbackCreate = vi.fn().mockResolvedValue(undefined)
    setup(fallbackCreate)
    expect(await screen.findByText('此环境不支持托管目录（需要 Git），请使用已有目录。')).toBeInTheDocument()
    // Capability failure never silently switches mode: user explicitly chooses EXISTING.
    expect(screen.getByRole('button', { name: '目录方式' })).toHaveAttribute('data-value', 'MANAGED')
    expect(screen.getByRole('button', { name: '创建会话' })).toBeDisabled()
    expect(screen.queryByRole('combobox', { name: '工作目录' })).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: '目录方式' }))
    fireEvent.click(await screen.findByRole('option', { name: '使用已有目录' }))
    const cwd = screen.getByRole('combobox', { name: '工作目录' })
    fireEvent.change(cwd, { target: { value: '/work/' } })
    fireEvent.keyDown(cwd, { key: 'Enter' })
    fireEvent.change(screen.getByRole('textbox', { name: '标题' }), { target: { value: 'Existing' } })
    const existingButton = screen.getByRole('button', { name: '创建会话' })
    await waitFor(() => expect(existingButton).toBeEnabled())
    fireEvent.click(existingButton)
    expect(fallbackCreate).toHaveBeenCalledWith(expect.objectContaining({ workspaceMode: 'EXISTING', cwd: '/work' }), expect.any(String))
  })

  it('never changes a frozen managed request when capability turns unavailable during retry', async () => {
    const create = vi.fn().mockRejectedValueOnce(new Error('response lost')).mockResolvedValueOnce(undefined)
    const client = setup(create)
    fireEvent.change(screen.getByRole('textbox', { name: '标题' }), { target: { value: 'Keep managed' } })
    const button = screen.getByRole('button', { name: '创建会话' })
    await waitFor(() => expect(button).toBeEnabled())
    fireEvent.click(button)
    const retry = await screen.findByRole('button', { name: '重试创建' })
    act(() => { client.setQueryData(chatSpaceKeys.workspaceCapability('room', 'env'), { available: false }) })
    expect(screen.getByRole('button', { name: '目录方式' })).toHaveAttribute('data-value', 'MANAGED')
    expect(screen.getByRole('button', { name: '目录方式' })).toBeDisabled()
    fireEvent.click(retry)
    await waitFor(() => expect(create).toHaveBeenCalledTimes(2))
    expect(create.mock.calls[1]).toEqual(create.mock.calls[0])
    expect(create.mock.calls[1]?.[0]).toEqual({
      title: 'Keep managed', groupId: null, environmentId: 'env', workspaceMode: 'MANAGED', agentId: 'agent',
    })
  })
})
