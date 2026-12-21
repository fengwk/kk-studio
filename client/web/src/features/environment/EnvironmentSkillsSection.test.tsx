import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { EnvironmentSkillsSection } from '@/features/environment/EnvironmentSkillsSection'
import * as localResources from '@/features/environment/local-resources'
import type { SkillItem } from '@/features/environment/local-resources'
import { ApiError } from '@/shared/api/client'
import { testEnvironment } from '@/test-support/environment-test-fixtures'
import type { EnvironmentDTO } from '@/shared/api/generated/contracts'

vi.mock('@/features/environment/local-resources', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/features/environment/local-resources')>()
  return {
    ...actual,
    listEnvironmentSkills: vi.fn(),
    discoverEnvironmentSkills: vi.fn(),
    addEnvironmentSkills: vi.fn(),
    checkEnvironmentSkills: vi.fn(),
    updateEnvironmentSkill: vi.fn(),
    removeEnvironmentSkill: vi.fn(),
  }
})

const listSkills = vi.mocked(localResources.listEnvironmentSkills)
const discoverSkills = vi.mocked(localResources.discoverEnvironmentSkills)
const addSkills = vi.mocked(localResources.addEnvironmentSkills)
const checkSkills = vi.mocked(localResources.checkEnvironmentSkills)
const updateSkill = vi.mocked(localResources.updateEnvironmentSkill)
const removeSkill = vi.mocked(localResources.removeEnvironmentSkill)

function renderSkills(environment: EnvironmentDTO = testEnvironment()) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  return render(
    <QueryClientProvider client={queryClient}>
      <EnvironmentSkillsSection environment={environment} />
    </QueryClientProvider>,
  )
}

const managedSkill: SkillItem = {
  name: 'review',
  description: 'Code review helper',
  repository: 'https://github.com/acme/skills.git',
  ref: 'refs/heads/main',
  path: 'skills/review',
  commit: 'abcdef1234567890',
  contentHash: 'sha256:1',
  status: 'installed',
}

beforeEach(() => {
  vi.clearAllMocks()
})

describe('EnvironmentSkillsSection', () => {
  it('lists managed, local and problem skills with details and no managed actions for local skills', async () => {
    const user = userEvent.setup()
    listSkills.mockResolvedValue([
      managedSkill,
      { name: 'local-tool', description: 'Manual helper', status: 'local' },
      { name: 'missing-one', status: 'missing' },
      { name: 'edited-one', status: 'modified' },
      { name: 'broken-one', status: 'invalid' },
    ])
    renderSkills()

    const region = screen.getByRole('region', { name: '技能' })
    expect(await within(region).findByText('review')).toBeInTheDocument()
    expect(listSkills).toHaveBeenCalledWith('env-1', expect.any(AbortSignal))
    expect(within(region).getByText('Code review helper')).toBeInTheDocument()
    expect(within(region).getByText('abcdef1')).toBeInTheDocument()
    expect(within(region).getByText('已安装')).toBeInTheDocument()
    expect(within(region).getByText('本地')).toBeInTheDocument()
    expect(within(region).getByText('文件缺失')).toBeInTheDocument()
    expect(within(region).getByText('本地已修改')).toBeInTheDocument()
    expect(within(region).getByText('格式无效')).toBeInTheDocument()
    expect(within(region).getByRole('button', { name: 'review 的操作' })).toBeInTheDocument()
    expect(within(region).queryByRole('button', { name: 'local-tool 的操作' })).toBeNull()

    await user.click(within(region).getByRole('button', { name: '展开 review 的详情' }))
    expect(within(region).getByText('https://github.com/acme/skills.git')).toBeInTheDocument()
    expect(within(region).getByText('skills/review')).toBeInTheDocument()
    expect(within(region).getByText('refs/heads/main')).toBeInTheDocument()
    expect(within(region).getByText('abcdef1234567890')).toBeInTheDocument()
    expect(within(region).getByText('本地状态')).toBeInTheDocument()

    await user.click(within(region).getByRole('button', { name: '收起 review 的详情' }))
    expect(within(region).queryByText('https://github.com/acme/skills.git')).toBeNull()
  })

  it('distinguishes empty skills, local search misses and an offline environment', async () => {
    const user = userEvent.setup()
    listSkills.mockResolvedValueOnce([managedSkill])
    const { unmount } = renderSkills()
    await screen.findByText('review')

    await user.type(screen.getByLabelText('搜索技能'), 'no-such-skill')
    expect(screen.getByText('没有匹配的技能')).toBeInTheDocument()
    unmount()

    listSkills.mockResolvedValueOnce([])
    const empty = renderSkills()
    expect(await screen.findByText('当前环境没有技能')).toBeInTheDocument()
    empty.unmount()

    listSkills.mockClear()
    renderSkills(testEnvironment({ status: 'OFFLINE', ready: false }))
    expect(screen.getByText('环境离线，无法查询技能')).toBeInTheDocument()
    expect(screen.queryByText('当前环境没有技能')).toBeNull()
    expect(screen.getByRole('button', { name: '安装' })).toBeDisabled()
    expect(listSkills).not.toHaveBeenCalled()
  })

  it('reports a failed list and recovers through the in-place retry', async () => {
    const user = userEvent.setup()
    listSkills
      .mockRejectedValueOnce(new ApiError('boom', 500, 'internal'))
      .mockResolvedValueOnce([managedSkill])
    renderSkills()

    expect(await screen.findByText('技能列表读取失败')).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '重试' }))
    expect(await screen.findByText('review')).toBeInTheDocument()
    expect(listSkills).toHaveBeenCalledTimes(2)
  })

  it('previews a fixed commit, blocks conflicting names and installs only selected candidates', async () => {
    const user = userEvent.setup()
    listSkills.mockResolvedValue([
      {
        name: 'taken',
        description: 'Existing skill',
        status: 'installed',
        repository: 'https://github.com/acme/skills.git',
        commit: 'oldcommit1234567890',
        contentHash: 'sha256:old',
      },
    ])
    discoverSkills.mockResolvedValue([
      {
        name: 'taken',
        description: 'Candidate with conflicting name',
        status: 'available',
        repository: 'https://github.com/acme/skills.git',
        ref: 'refs/heads/main',
        path: 'skills/taken',
        commit: 'newcommit1234567890',
      },
      {
        name: 'fresh',
        description: 'Fresh candidate',
        status: 'available',
        repository: 'https://github.com/acme/skills.git',
        ref: 'refs/heads/main',
        path: 'skills/fresh',
        commit: 'newcommit1234567890',
      },
    ])
    addSkills.mockResolvedValue([{ name: 'fresh', status: 'installed' }])
    renderSkills()
    await screen.findByText('taken')

    await user.click(screen.getByRole('button', { name: '安装' }))
    const dialog = await screen.findByRole('dialog', { name: '安装技能到 env' })
    await user.type(
      within(dialog).getByLabelText(/仓库地址/),
      'https://github.com/acme/skills.git',
    )
    await user.type(within(dialog).getByLabelText('分支或 Tag（可选）'), 'main')
    await user.click(within(dialog).getByRole('button', { name: '预览' }))

    expect(discoverSkills).toHaveBeenCalledWith(
      'env-1',
      {
        repository: 'https://github.com/acme/skills.git',
        ref: 'main',
        patterns: ['*'],
      },
      expect.any(AbortSignal),
    )
    expect(await within(dialog).findByText('newcommit1234567890')).toBeInTheDocument()
    expect(within(dialog).getByText('env')).toBeInTheDocument()
    expect(within(dialog).getByText('refs/heads/main')).toBeInTheDocument()

    const takenCheckbox = within(dialog).getByRole('checkbox', { name: /taken/ })
    expect(takenCheckbox).toBeDisabled()
    expect(within(dialog).getByText('同名冲突')).toBeInTheDocument()
    const freshCheckbox = within(dialog).getByRole('checkbox', { name: /fresh/ })
    expect(freshCheckbox).not.toBeChecked()

    await user.click(within(dialog).getByRole('checkbox', { name: '全选可安装项' }))
    expect(freshCheckbox).toBeChecked()
    expect(takenCheckbox).not.toBeChecked()
    expect(within(dialog).getByText('已选择 1 项')).toBeInTheDocument()
    expect(within(dialog).getByText('将写入：fresh')).toBeInTheDocument()

    await user.click(within(dialog).getByRole('button', { name: '安装所选（1）' }))
    expect(addSkills).toHaveBeenCalledWith(
      'env-1',
      {
        repository: 'https://github.com/acme/skills.git',
        ref: 'refs/heads/main',
        commit: 'newcommit1234567890',
        names: ['fresh'],
      },
      expect.any(AbortSignal),
    )
    expect(await within(dialog).findByText('安装结果')).toBeInTheDocument()
    expect(within(dialog).getByText('已安装')).toBeInTheDocument()
    await waitFor(() => expect(listSkills).toHaveBeenCalledTimes(2))

    await user.click(within(dialog).getByRole('button', { name: '完成' }))
    expect(screen.queryByRole('dialog', { name: '安装技能到 env' })).toBeNull()
  })

  it('shows a conflict in the install flow and refreshes the list without overwriting', async () => {
    const user = userEvent.setup()
    listSkills.mockResolvedValue([])
    discoverSkills.mockResolvedValue([
      {
        name: 'fresh',
        description: 'Fresh candidate',
        status: 'available',
        repository: 'https://github.com/acme/skills.git',
        ref: 'refs/heads/main',
        path: 'skills/fresh',
        commit: 'newcommit1234567890',
      },
    ])
    addSkills.mockRejectedValue(
      new ApiError('Conflict', 409, 'conflict', undefined, 'SOURCE_CHANGED', 'branch moved'),
    )
    renderSkills()
    await screen.findByText('当前环境没有技能')

    await user.click(screen.getByRole('button', { name: '安装' }))
    const dialog = await screen.findByRole('dialog', { name: '安装技能到 env' })
    await user.type(
      within(dialog).getByLabelText(/仓库地址/),
      'https://github.com/acme/skills.git',
    )
    await user.click(within(dialog).getByRole('button', { name: '预览' }))
    await user.click(await within(dialog).findByRole('checkbox', { name: /fresh/ }))
    await user.click(within(dialog).getByRole('button', { name: '安装所选（1）' }))

    expect(await within(dialog).findByText('数据已发生变化')).toBeInTheDocument()
    expect(within(dialog).getByText('原因：SOURCE_CHANGED')).toBeInTheDocument()
    expect(within(dialog).getByText('branch moved')).toBeInTheDocument()
    await waitFor(() => expect(listSkills).toHaveBeenCalledTimes(2))

    await user.click(within(dialog).getByRole('button', { name: '重新预览' }))
    expect(discoverSkills).toHaveBeenCalledTimes(2)
  })

  it('checks updates, confirms current and target commits, then updates one skill with its hash', async () => {
    const user = userEvent.setup()
    listSkills.mockResolvedValue([managedSkill])
    checkSkills.mockResolvedValue([
      {
        name: 'review',
        status: 'update',
        commit: 'abcdef1234567890',
        targetCommit: '1234567890abcdef',
        contentHash: 'sha256:1',
      },
    ])
    updateSkill.mockResolvedValue([{ name: 'review', status: 'current' }])
    renderSkills()
    await screen.findByText('review')

    await user.click(screen.getByRole('button', { name: 'review 的操作' }))
    await user.click(screen.getByRole('menuitem', { name: '检查更新' }))
    expect(checkSkills).toHaveBeenCalledWith(
      'env-1',
      { names: ['review'] },
      expect.any(AbortSignal),
    )
    expect(await screen.findByText('可更新')).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: '展开 review 的详情' }))
    expect(screen.getByText('1234567890abcdef')).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'review 的操作' }))
    await user.click(screen.getByRole('menuitem', { name: '更新' }))

    const dialog = await screen.findByRole('alertdialog', { name: '更新 review' })
    expect(within(dialog).getByText(/abcdef1234567890/)).toBeInTheDocument()
    expect(within(dialog).getByText(/1234567890abcdef/)).toBeInTheDocument()
    await user.click(within(dialog).getByRole('button', { name: '更新' }))

    expect(updateSkill).toHaveBeenCalledWith(
      'env-1',
      { name: 'review', commit: '1234567890abcdef', contentHash: 'sha256:1' },
      expect.any(AbortSignal),
    )
    expect(await screen.findByText('已更新 review')).toBeInTheDocument()
    await waitFor(() => expect(listSkills).toHaveBeenCalledTimes(2))
  })

  it('surfaces an update conflict with reason and detail and reconciles the list', async () => {
    const user = userEvent.setup()
    listSkills.mockResolvedValue([managedSkill])
    checkSkills.mockResolvedValue([
      {
        name: 'review',
        status: 'update',
        targetCommit: '1234567890abcdef',
        contentHash: 'sha256:1',
      },
    ])
    updateSkill.mockRejectedValue(
      new ApiError('Conflict', 409, 'conflict', undefined, 'SOURCE_CHANGED', 'branch moved'),
    )
    renderSkills()
    await screen.findByText('review')
    await user.click(screen.getByRole('button', { name: 'review 的操作' }))
    await user.click(screen.getByRole('menuitem', { name: '检查更新' }))
    await screen.findByText('可更新')
    await user.click(screen.getByRole('button', { name: 'review 的操作' }))
    await user.click(screen.getByRole('menuitem', { name: '更新' }))
    const confirm = await screen.findByRole('alertdialog', { name: '更新 review' })
    await user.click(within(confirm).getByRole('button', { name: '更新' }))

    const conflict = await screen.findByRole('alertdialog', { name: '数据已发生变化' })
    expect(within(conflict).getByText('原因：SOURCE_CHANGED')).toBeInTheDocument()
    expect(within(conflict).getByText('branch moved')).toBeInTheDocument()
    await waitFor(() => expect(listSkills).toHaveBeenCalledTimes(2))

    await user.click(within(conflict).getByRole('button', { name: '刷新' }))
    expect(screen.queryByRole('alertdialog', { name: '数据已发生变化' })).toBeNull()
  })

  it.each([
    new ApiError('Request timeout', undefined, 'timeout'),
    new ApiError('Server failure', 503),
  ])('reconciles the list after an uncertain write: %s', async (failure) => {
    const user = userEvent.setup()
    listSkills.mockResolvedValue([managedSkill])
    checkSkills.mockResolvedValue([
      {
        name: 'review',
        status: 'update',
        targetCommit: '1234567890abcdef',
        contentHash: 'sha256:1',
      },
    ])
    updateSkill.mockRejectedValue(failure)
    renderSkills()
    await screen.findByText('review')
    await user.click(screen.getByRole('button', { name: 'review 的操作' }))
    await user.click(screen.getByRole('menuitem', { name: '检查更新' }))
    await screen.findByText('可更新')
    await user.click(screen.getByRole('button', { name: 'review 的操作' }))
    await user.click(screen.getByRole('menuitem', { name: '更新' }))
    const confirm = await screen.findByRole('alertdialog', { name: '更新 review' })
    await user.click(within(confirm).getByRole('button', { name: '更新' }))

    expect(await screen.findByText('操作结果待核对，已重新读取技能列表。')).toBeInTheDocument()
    await waitFor(() => expect(listSkills).toHaveBeenCalledTimes(2))
    expect(screen.queryByRole('alertdialog', { name: '更新 review' })).toBeNull()
  })

  it('removes a managed skill only after confirming the affected environment and skill', async () => {
    const user = userEvent.setup()
    listSkills.mockResolvedValue([managedSkill])
    removeSkill.mockResolvedValue([{ name: 'review', status: 'removed' }])
    renderSkills()
    await screen.findByText('review')

    await user.click(screen.getByRole('button', { name: 'review 的操作' }))
    await user.click(screen.getByRole('menuitem', { name: '删除' }))
    const dialog = await screen.findByRole('alertdialog', { name: '删除 review' })
    expect(
      within(dialog).getByText('将从环境「env」删除技能「review」，此操作不可撤销。'),
    ).toBeInTheDocument()
    await user.click(within(dialog).getByRole('button', { name: '删除' }))

    expect(removeSkill).toHaveBeenCalledWith(
      'env-1',
      { name: 'review', contentHash: 'sha256:1' },
      expect.any(AbortSignal),
    )
    expect(await screen.findByText('已删除 review')).toBeInTheDocument()
    await waitFor(() => expect(listSkills).toHaveBeenCalledTimes(2))
  })
})
