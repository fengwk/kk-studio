import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes } from 'react-router'
import { afterEach, expect, it, vi } from 'vitest'
import { AccountContext } from '@/features/account/account-context'
import type { HarnessThreadSnapshotDTO, HarnessToolInputResultDTO, InteractionInput, InteractionPageDTO } from '@/shared/api/generated/contracts'
import { ApplicationEventProvider } from '@/shared/app-events'
import { queryKeys } from '@/shared/lib/query-keys'
import { makeSettingsDto, makeSettingsSchema } from '@/test-support/settings-test-fixtures'
import { SettingsRoute } from './SettingsRoute'

vi.mock('@/features/settings/system-settings-service', () => ({
  systemSettingsService: { get: async () => makeSettingsDto(), getSchema: async () => makeSettingsSchema() },
}))
vi.mock('@/features/environment/environment-service', () => ({
  environmentService: { listEnvironments: vi.fn().mockResolvedValue([]) },
}))

afterEach(() => vi.unstubAllGlobals())

function mount(role: 'ADMIN' | 'USER' = 'ADMIN', section = 'plugins') {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  render(<QueryClientProvider client={queryClient}>
    <ApplicationEventProvider enabled={false}>
      <AccountContext.Provider value={{ user: { id: 'account', username: 'account', role }, refresh: async () => {}, signOut: async () => {} }}>
        <MemoryRouter initialEntries={[`/settings/${section}`]}>
          <Routes><Route path="/settings/:section" element={<SettingsRoute />} /></Routes>
        </MemoryRouter>
      </AccountContext.Provider>
    </ApplicationEventProvider>
  </QueryClientProvider>)
  return { queryClient, user: userEvent.setup() }
}

const questionnaire = (question: string) => JSON.stringify({ questions: [{ question, options: [{ label: '确认方案' }] }] })
const pluginInput: InteractionInput = {
  type: 'INPUT', rootThreadId: 'plugin-root', threadId: 'plugin-child', sessionId: 'plugin-session',
  toolInvocationId: 'plugin-invocation', toolCallId: 'plugin-call', toolName: 'ask_user',
  createdAt: 1_780_000_000_000, source: { kind: 'AGENT_TASK', id: 'plugin-root', title: '后台插件任务' },
  argumentsJson: questionnaire('确认插件操作？'),
}
const workspaceInput: InteractionInput = {
  ...pluginInput, rootThreadId: 'workspace-root', threadId: 'workspace-root', sessionId: 'workspace-session',
  toolInvocationId: 'workspace-invocation', toolCallId: 'workspace-call', createdAt: pluginInput.createdAt - 1,
  source: { kind: 'WORKSPACE', id: 'workspace', title: '空间事项', link: '/workspaces/workspace' },
  argumentsJson: questionnaire('不应显示的空间正文'),
}
const firstPagePath = '/api/harness/interactions?limit=20'
const nextPagePath = '/api/harness/interactions?cursor=more&limit=20'
const snapshotPath = `/api/harness/threads/${pluginInput.threadId}`
const inputPath = `${snapshotPath}/tool-invocations/${pluginInput.toolInvocationId}/input`
const pluginTurnId = '47900000-0000-4000-8000-000000000001'
const pluginSnapshot: HarnessThreadSnapshotDTO = {
  version: '1',
  thread: {
    threadId: pluginInput.threadId, parentThreadId: pluginInput.rootThreadId, name: '插件子任务',
    sessionId: pluginInput.sessionId, rootThreadId: pluginInput.rootThreadId, headEntryId: 'head',
    status: 'WAITING', executionControl: 'RUNNABLE', yoloEnabled: false,
    branchSettings: { agentName: 'plugin-agent', execution: { driver: 'builtin', settings: { modelName: 'plugin-model' } } },
    nextCommandSequence: '1', version: '1', createdAt: pluginInput.createdAt, updatedAt: pluginInput.createdAt,
  },
  activeTurnId: pluginTurnId,
  baseEntryId: null, entries: [], queuedCommands: [], activeAssistantOutput: null, generationFailures: [],
  toolInvocations: [], stopReceipts: [], unconfirmedExecutions: [],
}
const page = (response: InteractionPageDTO) => Response.json(response)

// The mixed account feed may start with only Workspace items; keep its cursor but never render those cards.
it('filters Workspace interactions across pages and submits the plugin questionnaire to the original invocation', async () => {
  let answered = false
  const workspacePage = Array.from({ length: 20 }, (_, index) => ({
    ...workspaceInput, toolInvocationId: `workspace-invocation-${index}`, toolCallId: `workspace-call-${index}`,
    createdAt: workspaceInput.createdAt - 20 + index,
  }))
  const fetch = vi.fn(async (path: string, init: RequestInit) => {
    if (path === '/api/me/plugins') return Response.json([])
    if (path === firstPagePath) return page({ items: workspacePage, total: answered ? 21 : 22, nextCursor: 'more' })
    if (path === nextPagePath) return page({ items: answered ? [workspaceInput] : [workspaceInput, pluginInput], total: answered ? 21 : 22 })
    if (path === snapshotPath && init.method === 'GET') return Response.json(pluginSnapshot)
    if (path === inputPath && init.method === 'POST') {
      answered = true
      const { submissionId } = JSON.parse(String(init.body))
      return Response.json({ threadId: pluginInput.threadId, toolInvocationId: pluginInput.toolInvocationId,
        submissionId, actor: 'account', acceptedAt: pluginInput.createdAt + 1, materialized: false } satisfies HarnessToolInputResultDTO)
    }
    throw new Error(`Unexpected request: ${path}`)
  })
  vi.stubGlobal('fetch', fetch)
  const { user, queryClient } = mount()
  await screen.findByText('未安装任何插件')
  expect(fetch.mock.calls.map(([path]) => path)).toEqual(['/api/me/plugins'])
  await user.click(screen.getByRole('button', { name: '插件待办' }))
  const dialog = within(screen.getByRole('dialog', { name: '插件待办' }))
  const more = await dialog.findByRole('button', { name: '加载更多' })
  expect(dialog.queryByText('不应显示的空间正文')).not.toBeInTheDocument()
  expect(dialog.queryByText('空间事项')).not.toBeInTheDocument()
  await user.click(more)
  expect(await dialog.findByText('确认插件操作？')).toBeVisible()
  expect(dialog.queryByText('不应显示的空间正文')).not.toBeInTheDocument()
  expect(dialog.getAllByRole('button', { name: '提交回答' })).toHaveLength(1)
  await user.click(dialog.getByRole('radio', { name: '确认方案' }))
  await user.click(dialog.getByRole('button', { name: '提交回答' }))
  await waitFor(() => expect(dialog.queryByText('确认插件操作？')).not.toBeInTheDocument())
  expect(fetch).toHaveBeenCalledWith(snapshotPath, expect.objectContaining({ method: 'GET' }))
  const posts = fetch.mock.calls.filter(([, init]) => init.method === 'POST')
  expect(posts.map(([path, init]) => [path, JSON.parse(String(init.body))])).toEqual([
    [inputPath, {
      type: 'ANSWER', submissionId: expect.any(String), turnId: pluginTurnId,
      questionId: pluginInput.toolInvocationId, answers: [['确认方案']],
    }],
  ])
  expect(queryClient.getQueryCache().findAll({ queryKey: queryKeys.interactions.all })).toEqual([])
  expect(fetch.mock.calls.every(([path]) => !path.startsWith('/api/workspaces'))).toBe(true)
})

it('exposes Environment settings to signed-in non-admin users', async () => {
  mount('USER', 'environments')
  expect(await screen.findByRole('link', { name: '环境' })).toHaveAttribute('aria-current', 'page')
  expect(await screen.findByRole('button', { name: '新建环境' })).toBeVisible()
  expect(screen.queryByRole('link', { name: '智能体' })).not.toBeInTheDocument()
})

// No workspace context is required. A new open must not render the prior dialog's protected response.
it('opens a plugin-only feed independently of Workspaces and discards visible content on close', async () => {
  let finishRead: (response: Response) => void = () => {}
  const reopenedPage = new Promise<Response>(resolve => { finishRead = resolve })
  const read = vi.fn<() => Response | Promise<Response>>()
    .mockImplementationOnce(() => page({ items: [pluginInput], total: 1 }))
    .mockImplementationOnce(() => reopenedPage)
    .mockImplementation(() => page({ items: [], total: 0 }))
  const fetch = vi.fn(async (path: string) => {
    if (path === '/api/me/plugins') return Response.json([])
    if (path === firstPagePath) return read()
    throw new Error(`Unexpected request: ${path}`)
  })
  vi.stubGlobal('fetch', fetch)
  const { user } = mount()
  const trigger = screen.getByRole('button', { name: '插件待办' })
  await user.click(trigger)
  expect(await screen.findByText('确认插件操作？')).toBeVisible()
  await user.keyboard('{Escape}')
  expect(screen.queryByRole('dialog', { name: '插件待办' })).not.toBeInTheDocument()
  expect(screen.queryByText('确认插件操作？')).not.toBeInTheDocument()
  await user.click(trigger)
  await waitFor(() => expect(read).toHaveBeenCalledTimes(2))
  const dialog = within(screen.getByRole('dialog', { name: '插件待办' }))
  expect(dialog.queryByText('确认插件操作？')).not.toBeInTheDocument()
  finishRead(page({ items: [pluginInput], total: 1 }))
  expect(await dialog.findByText('确认插件操作？')).toBeVisible()
  await user.click(dialog.getByRole('button', { name: '刷新' }))
  expect(await dialog.findByText('暂无插件待办')).toBeVisible()
  expect(fetch.mock.calls.every(([path]) => path === firstPagePath || path === '/api/me/plugins')).toBe(true)
})

it('exposes personal plugins but not the admin inbox to a non-admin', async () => {
  const fetch = vi.fn(async (path: string) => {
    if (path === '/api/me/plugins') return Response.json([])
    throw new Error(`Unexpected request: ${path}`)
  })
  vi.stubGlobal('fetch', fetch)
  mount('USER')
  expect(await screen.findByRole('link', { name: '插件' })).toHaveAttribute('aria-current', 'page')
  expect(await screen.findByText('未安装任何插件')).toBeVisible()
  expect(screen.queryByRole('button', { name: '插件待办' })).not.toBeInTheDocument()
  expect(fetch.mock.calls.map(([path]) => path)).toEqual(['/api/me/plugins'])
})
