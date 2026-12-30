import type { McpServerDTO } from '@/shared/api/generated/contracts'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, it, vi } from 'vitest'
import { McpPage } from './McpPage'

const path = '/api/platform/mcp-servers'
const server: McpServerDTO = {
  name: 'local', id: '24', version: '3', secretConfigured: { 'env.KEY': true },
  config: { type: 'stdio', command: 'node', args: [], enabled: true, includeTools: [], excludeTools: [] },
}

function open(fetch: typeof window.fetch) {
  vi.stubGlobal('fetch', fetch)
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  render(<QueryClientProvider client={client}><McpPage /></QueryClientProvider>)
  return client
}

afterEach(() => vi.unstubAllGlobals())

it('creates an individual server with a write-only secret, refetches only its public projection and confirms command changes', async () => {
  const user = userEvent.setup()
  const writes: unknown[] = []
  const client = open(async (url, init) => {
    if (url === path && init?.method === 'GET') return Response.json(writes.length ? [server] : [])
    writes.push([url, init?.method, JSON.parse(String(init?.body))])
    return Response.json(server, { status: init?.method === 'POST' ? 201 : 200 })
  })
  await user.click(await screen.findByRole('button', { name: '添加 MCP 服务器' }))
  const dialog = within(screen.getByRole('dialog'))
  await user.type(dialog.getByLabelText(/名称/), 'local')
  await user.type(dialog.getByLabelText(/启动命令/), 'node')
  await user.click(dialog.getByRole('button', { name: '添加环境变量' }))
  await user.type(dialog.getByLabelText('键名'), 'KEY')
  await user.type(dialog.getByLabelText('新凭据值'), 'example-only')
  await user.click(dialog.getByRole('button', { name: '创建' }))
  await user.click(await screen.findByRole('button', { name: '编辑 local' }))
  const config = { ...server.config, description: null, cwd: null, timeoutSeconds: null }
  expect(writes).toEqual([[path, 'POST', { name: 'local', config, secretPatch: { env: { KEY: { operation: 'SET', value: 'example-only' } } } }]])
  expect(JSON.stringify(client.getQueriesData({}))).not.toContain('example-only')
  const saved = screen.getByPlaceholderText('已保存，留空保持不变')
  expect(saved).toHaveAttribute('type', 'password')
  expect(saved).toHaveValue('')
  await user.type(screen.getByLabelText(/启动命令/), ' run')
  await user.click(screen.getByRole('button', { name: '保存配置' }))
  expect(writes).toHaveLength(1)
  await user.click(within(screen.getByRole('alertdialog')).getByRole('button', { name: '保存配置' }))
  expect(writes[1]).toEqual([`${path}/24`, 'PUT', { expectedVersion: '3', name: 'local', config: { ...config, args: ['run'] } }])
})

it('does not silently rebase a credential removal after a concurrent edit', async () => {
  const user = userEvent.setup()
  const writes: unknown[] = []
  open(async (_, init) => {
    if (init?.method === 'GET') return Response.json([writes.length ? { ...server, name: 'latest', version: '4' } : server])
    writes.push(JSON.parse(String(init?.body)))
    return Response.json({ code: 'version_conflict' }, { status: 409 })
  })
  await user.click(await screen.findByRole('button', { name: '编辑 local' }))
  await user.click(screen.getByRole('button', { name: '删除 KEY' }))
  await user.click(screen.getByRole('button', { name: '保存配置' }))
  expect(writes).toEqual([])
  await user.click(within(screen.getByRole('alertdialog')).getByRole('button', { name: '保存配置' }))
  expect(await screen.findByRole('alert')).toHaveTextContent('重新打开编辑器')
  expect(await screen.findByText('latest')).toBeInTheDocument()
  expect(screen.getByLabelText(/名称/)).toHaveValue('local')
  expect(writes).toEqual([expect.objectContaining({ expectedVersion: '3', secretPatch: { env: { KEY: { operation: 'CLEAR' } } } })])
})

it('confirms versioned deletion and keeps the referenced server visible without echoing error details', async () => {
  const user = userEvent.setup()
  const deletes: unknown[] = []
  open(async (url, init) => {
    if (init?.method === 'GET') return Response.json([server])
    deletes.push([url, init?.method])
    return Response.json({ code: 'conflict', detail: 'private-detail' }, { status: 409 })
  })
  await user.click(await screen.findByRole('button', { name: '删除 local' }))
  expect(deletes).toHaveLength(0)
  await user.click(within(screen.getByRole('alertdialog')).getByRole('button', { name: '删除' }))
  expect(await screen.findByRole('alert')).toHaveTextContent('仍被环境选用')
  expect(screen.queryByText(/private-detail/)).not.toBeInTheDocument()
  expect(deletes).toEqual([[`${path}/24?expectedVersion=3`, 'DELETE']])
  expect(screen.getByText('local')).toBeInTheDocument()
})
