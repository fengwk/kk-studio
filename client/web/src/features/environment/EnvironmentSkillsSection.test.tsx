import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, expect, it, vi } from 'vitest'
import { ApiError } from '@/shared/api/client'
import type { EnvironmentDTO } from '@/shared/api/generated/contracts'
import { testEnvironment } from '@/test-support/environment-test-fixtures'
import { EnvironmentSkillsSection } from './EnvironmentSkillsSection'
import { listInstalledSkills, syncInstalledSkills } from './local-resources'

vi.mock('./local-resources', async importOriginal => ({
  ...await importOriginal<typeof import('./local-resources')>(),
  listInstalledSkills: vi.fn(),
  syncInstalledSkills: vi.fn(),
}))

const list = vi.mocked(listInstalledSkills)
const sync = vi.mocked(syncInstalledSkills)
const review = { id: 'skill-1', name: 'review', sha256: 'a'.repeat(64) }

beforeEach(() => {
  list.mockReset().mockResolvedValue([review])
  sync.mockReset()
})

function renderSection(environment: EnvironmentDTO = testEnvironment()) {
  render(<QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
    <EnvironmentSkillsSection environment={environment} />
  </QueryClientProvider>)
  return within(screen.getByRole('region', { name: '已安装技能' }))
}

it('lists installed skills read-only and replaces the list with the sync result', async () => {
  const user = userEvent.setup()
  sync.mockResolvedValue([{ ...review, sha256: 'b'.repeat(64) }])
  const section = renderSection()
  expect(await section.findByText('review')).toBeInTheDocument()
  expect(section.getByText('a'.repeat(12))).toBeInTheDocument()
  expect(section.getAllByRole('button')).toHaveLength(1)

  await user.click(section.getByRole('button', { name: '同步' }))
  expect(await section.findByText('b'.repeat(12))).toBeInTheDocument()
  expect(list).toHaveBeenCalledTimes(1)
})

it('reports a failed sync and rereads what is actually installed', async () => {
  const user = userEvent.setup()
  sync.mockRejectedValue(new ApiError('Conflict', 409, 'conflict', undefined, 'SKILL_INSTALL_FAILED', 'review could not be installed'))
  const section = renderSection()
  await section.findByText('review')
  list.mockResolvedValue([])
  await user.click(section.getByRole('button', { name: '同步' }))
  expect(await section.findByRole('alert')).toHaveTextContent('review could not be installed')
  expect(await section.findByText('暂无已安装技能')).toBeInTheDocument()
})

it('does not present the previous list as current when rereading after a failed sync also fails', async () => {
  const user = userEvent.setup()
  sync.mockRejectedValue(new ApiError('Conflict', 409, 'conflict', undefined, 'SKILL_INSTALL_FAILED', 'review could not be installed'))
  const section = renderSection()
  await section.findByText('review')
  list.mockRejectedValueOnce(new Error('offline'))
  await user.click(section.getByRole('button', { name: '同步' }))
  expect(await section.findByText('技能列表读取失败')).toBeInTheDocument()
  expect(section.queryByText('review')).not.toBeInTheDocument()

  await user.click(section.getByRole('button', { name: '重试' }))
  expect(await section.findByText('review')).toBeInTheDocument()
})

it('does not contact an offline Environment', () => {
  const section = renderSection(testEnvironment({ status: 'OFFLINE', ready: false }))
  expect(section.getByText('环境离线')).toBeInTheDocument()
  expect(section.getByRole('button', { name: '同步' })).toBeDisabled()
  expect(list).not.toHaveBeenCalled()
})

it('offers retry when the installed list cannot be read', async () => {
  const user = userEvent.setup()
  list.mockRejectedValueOnce(new Error('offline'))
  const section = renderSection()
  expect(await section.findByRole('alert')).toHaveTextContent('技能列表读取失败')
  await user.click(section.getByRole('button', { name: '重试' }))
  await waitFor(() => expect(section.getByText('review')).toBeInTheDocument())
})
