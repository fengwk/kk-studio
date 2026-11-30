import { focusManager, QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes } from 'react-router'
import { afterEach, expect, it, vi } from 'vitest'
import { SettingsRoute } from '@/app/SettingsRoute'
import { AccountContext } from '@/features/account/account-context'
import type { WorkspaceDTO, WorkspaceMemberDTO, WorkspacePatchDTO } from '@/shared/api/generated/contracts'
import { makeSettingsDto, makeSettingsSchema } from '@/test-support/settings-test-fixtures'

vi.mock('@/features/settings/system-settings-service', () => ({
  systemSettingsService: { get: async () => makeSettingsDto(), getSchema: async () => makeSettingsSchema() },
}))

const adminPath = '/api/admin/workspaces'
const workspace: WorkspaceDTO = {
  id: '00000000-0000-4000-8000-000000000001', title: '研发', version: '0', defaultYoloEnabled: false,
}
const workspacePath = `${adminPath}/${workspace.id}`
const membersPath = `${workspacePath}/members`
const admin = { id: '00000000-0000-4000-8000-000000000002', username: 'admin', enabled: true, role: 'ADMIN', profile: {} } as const
const alice = { id: '00000000-0000-4000-8000-000000000003', username: 'alice', enabled: true, role: 'USER' } as const
const disabled = { id: '00000000-0000-4000-8000-000000000004', username: 'disabled', enabled: false, role: 'USER' } as const
const member: WorkspaceMemberDTO = { userId: alice.id, username: alice.username, enabled: true }
const environmentId = '00000000-0000-4000-8000-000000000005'
const json = (body: unknown) => Response.json(body)
const problem = (status: number, code: string, reason?: string) => new Response(JSON.stringify({ status, code, reason }), {
  status, headers: { 'Content-Type': 'application/problem+json' },
})

type Handler = (init: RequestInit) => Response | Promise<Response>

function mount(handlers: Record<string, Handler>, role: 'ADMIN' | 'USER' = 'ADMIN') {
  const fetch = vi.fn(async (path: string, init: RequestInit) => {
    const key = `${init.method} ${path}`
    const handle = handlers[key]
    if (!handle) throw new Error(`Unexpected request: ${key}`)
    return handle(init)
  })
  vi.stubGlobal('fetch', fetch)
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, refetchOnWindowFocus: false } } })
  render(<QueryClientProvider client={queryClient}>
    <AccountContext.Provider value={{ user: { ...admin, role }, refresh: async () => {}, signOut: async () => {} }}>
      <MemoryRouter initialEntries={['/settings/workspaces']}>
        <Routes><Route path="/settings/:section" element={<SettingsRoute />} /></Routes>
      </MemoryRouter>
    </AccountContext.Provider>
  </QueryClientProvider>)
  return { fetch, user: userEvent.setup() }
}

const writes = (fetch: ReturnType<typeof mount>['fetch']) => fetch.mock.calls
  .filter(([, init]) => init.method !== 'GET')
  .map(([path, init]) => [init.method, path, init.body && JSON.parse(String(init.body))])

afterEach(() => {
  vi.unstubAllGlobals()
  focusManager.setFocused(undefined)
})

it('does not expose the Workspace section or fetch its admin data for a regular user', async () => {
  const { fetch } = mount({}, 'USER')
  expect(await screen.findByRole('link', { name: '偏好' })).toHaveAttribute('aria-current', 'page')
  expect(screen.queryByRole('link', { name: '工作空间' })).not.toBeInTheDocument()
  expect(fetch).not.toHaveBeenCalled()
})

// Losing the creation response must not add the administrator or navigate to the workspace.
it('creates and manages a zero-member workspace, replaying the same creation key if needed', async () => {
  let created = false
  const post = vi.fn<Handler>().mockImplementationOnce(() => {
    created = true
    throw new TypeError('connection lost after commit')
  }).mockImplementation(() => json(workspace))
  const { fetch, user } = mount({
    [`GET ${adminPath}`]: () => json(created ? [workspace] : []),
    [`POST ${adminPath}`]: post,
    [`GET ${membersPath}`]: () => json([]),
    'GET /api/users': () => json([admin]),
  })
  await screen.findByText('暂无工作空间')
  await user.click(screen.getByRole('button', { name: '新建工作空间' }))
  const dialog = within(screen.getByRole('dialog', { name: '新建工作空间' }))
  await user.type(dialog.getByRole('textbox'), ' 研发 ')
  await user.click(dialog.getByRole('button', { name: '确认' }))
  expect(await dialog.findByRole('alert')).toHaveTextContent('未收到创建回执')
  await user.click(dialog.getByRole('button', { name: '确认' }))
  const members = await screen.findByRole('button', { name: '研发的成员' })
  await waitFor(() => expect(screen.queryByRole('dialog', { name: '新建工作空间' })).not.toBeInTheDocument())
  await user.click(members)
  expect(await within(screen.getByRole('dialog', { name: '研发的成员' })).findByText('尚未分配成员')).toBeVisible()
  expect(screen.getByRole('link', { name: '工作空间' })).toHaveAttribute('aria-current', 'page')
  expect(writes(fetch)).toEqual([
    ['POST', adminPath, { title: workspace.title, rootFolderName: '默认' }],
    ['POST', adminPath, { title: workspace.title, rootFolderName: '默认' }],
  ])
  const keys = post.mock.calls.map(([init]) => new Headers(init.headers).get('Idempotency-Key'))
  expect(keys[0]).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/)
  expect(keys[1]).toBe(keys[0])
  expect(fetch.mock.calls.every(([path]) => path.startsWith(adminPath) || path === '/api/users')).toBe(true)
})

// A concurrent rename must not silently rebase the draft onto a newer expectedVersion.
it('reloads the metadata on a version conflict and saves only reviewed changes, including explicit null', async () => {
  let saved: WorkspaceDTO = { ...workspace, defaultAgentName: 'helper' }
  const { fetch, user } = mount({
    [`GET ${adminPath}`]: () => json([saved]),
    [`PATCH ${workspacePath}`]: init => {
      const patch: WorkspacePatchDTO = JSON.parse(String(init.body))
      if (patch.expectedVersion !== saved.version) return problem(409, 'version_conflict')
      saved = {
        ...saved,
        version: String(Number(saved.version) + 1),
        title: patch.title ?? saved.title,
        archivedAt: patch.archived == null ? saved.archivedAt : patch.archived ? Date.UTC(2026, 0, 1) : null,
        defaultAgentName: patch.defaultAgentName === undefined ? saved.defaultAgentName : patch.defaultAgentName,
        defaultEnvironmentId: patch.defaultEnvironmentId === undefined ? saved.defaultEnvironmentId : patch.defaultEnvironmentId,
        defaultYoloEnabled: patch.defaultYoloEnabled ?? saved.defaultYoloEnabled,
      }
      return json(saved)
    },
    'GET /api/platform/agent-summaries': () => json([{ name: 'helper' }]),
    'GET /api/platform/environment-summaries': () => json([{ id: environmentId, name: '容器' }]),
  })
  await user.click(await screen.findByRole('button', { name: '编辑工作空间：研发' }))
  const first = within(screen.getByRole('dialog', { name: '编辑工作空间：研发' }))
  await user.clear(first.getByRole('textbox'))
  await user.type(first.getByRole('textbox'), '本地草稿')
  saved = { ...saved, title: '服务端名称', version: '1' }
  await user.click(first.getByRole('button', { name: '保存' }))
  expect(await first.findByRole('alert')).toHaveTextContent('请关闭并重新打开编辑窗口')
  expect(first.getByRole('textbox')).toHaveValue('本地草稿')
  expect(first.getByRole('button', { name: '保存' })).toBeDisabled()
  const cancel = first.getByRole('button', { name: '取消' })
  await waitFor(() => expect(cancel).toBeEnabled())
  await user.click(cancel)
  await user.click(await screen.findByRole('button', { name: '编辑工作空间：服务端名称' }))
  const second = within(screen.getByRole('dialog', { name: '编辑工作空间：服务端名称' }))
  expect(second.getByRole('textbox')).toHaveValue('服务端名称')
  await user.clear(second.getByRole('textbox'))
  await user.type(second.getByRole('textbox'), '审核后的名称')
  await waitFor(() => expect(second.getByLabelText('默认 Agent')).toBeEnabled())
  await user.click(second.getByLabelText('默认 Agent'))
  await user.click(screen.getByRole('option', { name: '无' }))
  await waitFor(() => expect(second.getByLabelText('默认环境')).toBeEnabled())
  await user.click(second.getByLabelText('默认环境'))
  await user.click(screen.getByRole('option', { name: '容器' }))
  await user.click(second.getByRole('checkbox', { name: '跳过权限确认' }))
  await user.click(second.getByRole('checkbox', { name: '归档工作空间' }))
  await user.click(second.getByRole('button', { name: '保存' }))
  expect(await screen.findByText('已归档')).toBeVisible()
  await waitFor(() => expect(screen.queryByRole('dialog', { name: '编辑工作空间：服务端名称' })).not.toBeInTheDocument())
  await user.click(screen.getByRole('button', { name: '编辑工作空间：审核后的名称' }))
  const archived = within(screen.getByRole('dialog', { name: '编辑工作空间：审核后的名称' }))
  const archive = archived.getByRole('checkbox', { name: '归档工作空间' })
  expect(archive).toBeChecked()
  await user.click(archive)
  await user.click(archived.getByRole('button', { name: '保存' }))
  await waitFor(() => expect(screen.queryByText('已归档')).not.toBeInTheDocument())
  expect(writes(fetch)).toEqual([
    ['PATCH', workspacePath, { expectedVersion: '0', title: '本地草稿' }],
    ['PATCH', workspacePath, { expectedVersion: '1', title: '审核后的名称', archived: true, defaultAgentName: null, defaultEnvironmentId: environmentId, defaultYoloEnabled: true }],
    ['PATCH', workspacePath, { expectedVersion: '2', archived: false }],
  ])
})

// A membership update changes only one user's assignment and is followed by an authoritative read.
it('adds an eligible user and removes that member after confirmation', async () => {
  let members: WorkspaceMemberDTO[] = []
  const { fetch, user } = mount({
    [`GET ${adminPath}`]: () => json([workspace]),
    [`GET ${membersPath}`]: () => json(members),
    [`PUT ${membersPath}/${alice.id}`]: () => { members = [member]; return new Response(null, { status: 204 }) },
    [`DELETE ${membersPath}/${alice.id}`]: () => { members = []; return new Response(null, { status: 204 }) },
    'GET /api/users': () => json([alice, disabled]),
  })
  await user.click(await screen.findByRole('button', { name: '研发的成员' }))
  const dialog = within(screen.getByRole('dialog', { name: '研发的成员' }))
  expect(await dialog.findByText('尚未分配成员')).toBeVisible()
  const select = await dialog.findByRole('button', { name: '选择要添加的用户' })
  await user.click(select)
  expect(screen.queryByRole('option', { name: 'disabled' })).not.toBeInTheDocument()
  await user.click(screen.getByRole('option', { name: 'alice' }))
  await user.click(dialog.getByRole('button', { name: '添加成员' }))
  const remove = await dialog.findByRole('button', { name: '移除 alice' })
  await waitFor(() => expect(remove).toBeEnabled())
  await user.click(remove)
  const confirm = within(screen.getByRole('alertdialog', { name: '移除 alice' }))
  expect(writes(fetch)).toHaveLength(1)
  await user.click(confirm.getByRole('button', { name: '移除' }))
  expect(await dialog.findByText('尚未分配成员')).toBeVisible()
  expect(writes(fetch)).toEqual([
    ['PUT', `${membersPath}/${alice.id}`, undefined],
    ['DELETE', `${membersPath}/${alice.id}`, undefined],
  ])
  expect(fetch.mock.calls.filter(([path, init]) => path === membersPath && init.method === 'GET')).toHaveLength(3)
})

it('rereads the member list after an uncertain result without replaying or reversing the write', async () => {
  let committed = false
  const { fetch, user } = mount({
    [`GET ${adminPath}`]: () => json([workspace]),
    [`GET ${membersPath}`]: () => json(committed ? [member] : []),
    [`PUT ${membersPath}/${alice.id}`]: () => { committed = true; throw new TypeError('connection lost after commit') },
    'GET /api/users': () => json([alice]),
  })
  await user.click(await screen.findByRole('button', { name: '研发的成员' }))
  const dialog = within(screen.getByRole('dialog', { name: '研发的成员' }))
  await user.click(await dialog.findByRole('button', { name: '选择要添加的用户' }))
  await user.click(screen.getByRole('option', { name: 'alice' }))
  await user.click(dialog.getByRole('button', { name: '添加成员' }))
  expect(await dialog.findByRole('alert')).toHaveTextContent('请核对成员名单后再试')
  expect(dialog.getByRole('button', { name: '移除 alice' })).toBeEnabled()
  expect(writes(fetch)).toEqual([['PUT', `${membersPath}/${alice.id}`, undefined]])
})

it('offers retry on a failed admin list read and rereads when the window regains focus', async () => {
  const get = vi.fn<Handler>().mockImplementationOnce(() => problem(503, 'unavailable'))
    .mockImplementationOnce(() => json([workspace]))
    .mockImplementation(() => json([{ ...workspace, title: '其他管理员的改名', version: '1' }]))
  const { user } = mount({ [`GET ${adminPath}`]: get })
  const alert = within(await screen.findByRole('alert'))
  expect(alert.getByText('无法加载工作空间。')).toBeVisible()
  await user.click(alert.getByRole('button', { name: '重试' }))
  expect(await screen.findByRole('heading', { name: '研发' })).toBeVisible()
  act(() => focusManager.setFocused(false))
  act(() => focusManager.setFocused(true))
  expect(await screen.findByRole('heading', { name: '其他管理员的改名' })).toBeVisible()
})
