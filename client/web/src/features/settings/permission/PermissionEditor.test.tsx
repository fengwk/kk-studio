import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { useState } from 'react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { PermissionEditor } from '@/features/settings/permission/PermissionEditor'
import type { PermissionGroupDraft } from '@/features/settings/system-settings-draft'
import { agentService } from '@/shared/api/agent-service'
import { queryKeys } from '@/shared/lib/query-keys'
import { chooseSelectOption } from '@/test-support/chooseSelectOption'
import type {
  SystemSettingsSchemaOptionDTO,
  ToolCatalogEntryDTO,
} from '@/shared/api/generated/contracts'

vi.mock('@/shared/api/agent-service', () => ({
  agentService: {
    listTools: vi.fn(),
    listModels: vi.fn(),
  },
}))

const PERMISSION_OPTIONS: SystemSettingsSchemaOptionDTO[] = [
  { value: 'allow', labelKey: 'settings.permission.action.allow' },
  { value: 'ask', labelKey: 'settings.permission.action.ask' },
  { value: 'deny', labelKey: 'settings.permission.action.deny' },
]

function tool(name: string): ToolCatalogEntryDTO {
  return {
    name,
    description: `${name} tool`,
  }
}

function Harness({ initial }: { initial: PermissionGroupDraft[] }) {
  const [groups, setGroups] = useState(initial)
  return <PermissionEditor groups={groups} onChange={setGroups} options={PERMISSION_OPTIONS} />
}

function renderEditor(initial: PermissionGroupDraft[]) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const view = render(
    <QueryClientProvider client={queryClient}>
      <Harness initial={initial} />
    </QueryClientProvider>,
  )
  return { ...view, queryClient }
}

function patternInputs(scope: HTMLElement = document.body) {
  return within(scope).getAllByLabelText(/第 \d+ 条规则的模式/)
}

describe('PermissionEditor UI', () => {
  beforeEach(() => {
    vi.mocked(agentService.listTools).mockResolvedValue([
      tool('shell'),
      tool('write'),
      tool('edit'),
    ])
  })

  it('renders tool groups with their ordered rules', async () => {
    const user = userEvent.setup()
    renderEditor([
      { tool: 'shell', rules: [{ pattern: '*', action: 'ask' }] },
      { tool: 'write', rules: [{ pattern: 'node_modules/**', action: 'deny' }] },
    ])
    const shellGroup = screen.getByLabelText('权限分组 shell')
    const writeGroup = screen.getByLabelText('权限分组 write')
    await waitFor(() => {
      expect(within(shellGroup).getByLabelText('工具')).toHaveAttribute('data-value', 'shell')
    })
    expect(within(shellGroup).getByDisplayValue('*')).toBeInTheDocument()
    expect(within(writeGroup).getByDisplayValue('node_modules/**')).toBeInTheDocument()
    await user.click(within(shellGroup).getByLabelText('工具'))
    expect(screen.getByRole('option', { name: 'shell' })).toBeInTheDocument()
  })

  it('retains a persisted tool ID missing from the catalog as an unavailable option', async () => {
    const user = userEvent.setup()
    renderEditor([{ tool: 'missing_tool', rules: [{ pattern: '*', action: 'ask' }] }])

    const group = screen.getByLabelText('权限分组 missing_tool')
    const select = within(group).getByLabelText('工具')
    expect(select).toHaveAttribute('data-value', 'missing_tool')
    await user.click(select)
    expect(await screen.findByRole('option', { name: 'missing_tool · 不可用' })).toBeInTheDocument()
  })

  it('selects the global wildcard independently of the catalog and rule pattern', async () => {
    vi.mocked(agentService.listTools).mockReturnValue(new Promise(() => {}))
    const user = userEvent.setup()
    renderEditor([{ tool: '', rules: [{ pattern: 'reports/**', action: 'deny' }] }])

    await chooseSelectOption(user, '工具', '所有工具 (*)')
    const group = screen.getByLabelText('权限分组 *')
    expect(within(group).getByLabelText('工具')).toHaveTextContent('所有工具 (*)')
    expect(within(group).getByDisplayValue('reports/**')).toBeInTheDocument()
    expect(within(group).getByLabelText('第 1 条规则的动作')).toHaveAttribute('data-value', 'deny')
  })

  it('retains a configured tool without an unavailable label while the catalog loads or fails', async () => {
    let rejectCatalog!: (reason: Error) => void
    vi.mocked(agentService.listTools).mockReturnValue(new Promise((_resolve, reject) => {
      rejectCatalog = reject
    }))
    const { queryClient } = renderEditor([{ tool: 'shell', rules: [] }])
    const select = screen.getByLabelText('工具')
    expect(select).toHaveTextContent(/^shell$/)

    rejectCatalog(new Error('catalog offline'))
    await waitFor(() => expect(queryClient.getQueryState(queryKeys.tools.list)?.status).toBe('error'))
    expect(select).toHaveTextContent(/^shell$/)
  })

  it('edits the action of a rule via the select', async () => {
    const user = userEvent.setup()
    renderEditor([{ tool: 'shell', rules: [{ pattern: '*', action: 'ask' }] }])
    const select = screen.getByLabelText('第 1 条规则的动作')
    expect(select).toHaveAttribute('data-value', 'ask')
    await chooseSelectOption(user, '第 1 条规则的动作', '拒绝')
    expect(screen.getByLabelText('第 1 条规则的动作')).toHaveAttribute('data-value', 'deny')
  })

  it('adds and removes rules for a tool', async () => {
    const user = userEvent.setup()
    renderEditor([{ tool: 'shell', rules: [{ pattern: '*', action: 'ask' }] }])
    const group = screen.getByLabelText('权限分组 shell')
    expect(patternInputs(group)).toHaveLength(1)

    await user.click(within(group).getByRole('button', { name: '添加规则' }))
    expect(patternInputs(group)).toHaveLength(2)

    const removeButtons = within(group).getAllByRole('button', { name: '移除第 2 条规则' })
    expect(removeButtons.length).toBe(1)
    await user.click(removeButtons[0]!)
    expect(patternInputs(group)).toHaveLength(1)
  })

  it('moves a rule up/down within the same tool preserving order', async () => {
    const user = userEvent.setup()
    renderEditor([
      {
        tool: 'shell',
        rules: [
          { pattern: 'first', action: 'ask' },
          { pattern: 'second', action: 'allow' },
        ],
      },
    ])
    const group = screen.getByLabelText('权限分组 shell')
    const inputs = patternInputs(group)
    expect(inputs[0]).toHaveValue('first')

    const downButtons = within(group).getAllByRole('button', { name: '下移' })
    const enabledDown = downButtons.find((button) => !(button instanceof HTMLButtonElement && button.disabled))
    await user.click(enabledDown!)

    const afterDown = patternInputs(group)
    expect(afterDown[0]).toHaveValue('second')
    expect(afterDown[1]).toHaveValue('first')

    const upButtons = within(group).getAllByRole('button', { name: '上移' })
    await user.click(upButtons[1]!)
    const afterUp = patternInputs(group)
    expect(afterUp[0]).toHaveValue('first')
    expect(afterUp[1]).toHaveValue('second')
  })

  it('merges rules deterministically when renaming a tool onto an existing tool', async () => {
    const user = userEvent.setup()
    renderEditor([
      { tool: 'shell', rules: [{ pattern: 'scripts/*', action: 'deny' }] },
      { tool: 'write', rules: [{ pattern: '*', action: 'ask' }] },
    ])
    const shellGroup = await screen.findByLabelText('权限分组 shell')
    await waitFor(() => {
      expect(within(shellGroup).getByLabelText('工具')).toHaveAttribute('data-value', 'shell')
    })
    await chooseSelectOption(user, '工具', 'write', within(shellGroup))

    expect(screen.queryByLabelText('权限分组 shell')).not.toBeInTheDocument()
    const writeGroup = screen.getByLabelText('权限分组 write')
    const patterns = patternInputs(writeGroup).map((input) => input.getAttribute('value'))
    expect(patterns).toEqual(['*', 'scripts/*'])
  })

  it('exposes validation-friendly empty states for blank tool names and patterns', () => {
    renderEditor([{ tool: '', rules: [{ pattern: '', action: 'ask' }] }])
    expect(screen.getByText('工具名不能为空。')).toBeInTheDocument()
    expect(screen.getByText('规则模式不能为空。')).toBeInTheDocument()
  })

  it('adds a new empty tool group', async () => {
    const user = userEvent.setup()
    renderEditor([{ tool: 'shell', rules: [] }])
    expect(screen.getAllByLabelText(/^权限分组/)).toHaveLength(1)
    await user.click(screen.getByRole('button', { name: '添加工具' }))
    const groups = screen.getAllByLabelText(/^权限分组/)
    expect(groups).toHaveLength(2)
    expect(within(groups[1]!).getByText('该工具暂无规则。')).toBeInTheDocument()
  })

  it('removes an entire tool group', async () => {
    const user = userEvent.setup()
    renderEditor([{ tool: 'shell', rules: [{ pattern: '*', action: 'ask' }] }])
    await user.click(screen.getByRole('button', { name: '移除工具 shell' }))
    expect(screen.queryByLabelText('权限分组 shell')).not.toBeInTheDocument()
    expect(screen.getByText('尚未配置权限规则。')).toBeInTheDocument()
  })
})
