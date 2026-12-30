import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { queryKeys } from '@/shared/lib/query-keys'
import type {
  SkillRemovalDTO, SkillRepositoryDTO, SkillRepositoryPreviewDTO, SkillRepositorySaveRequestDTO,
} from '@/shared/api/generated/contracts'
import { SKILL_IDS, testSkillRepository } from '@/test-support/skill-fixtures'
import { SkillsPage } from './SkillsPage'

const COMMIT = 'bbbbbbb2222222222222222222222222222222bb'
const ROUTE = '/api/platform/skill-repositories'
const coder = { id: 'agent-coder', name: 'Coder' }
const writer = { id: 'agent-writer', name: 'Writer' }

let repositories: SkillRepositoryDTO[]
let preview: (signal: AbortSignal) => Response | Promise<Response>
let save: (body: SkillRepositorySaveRequestDTO) => Response
const previews: unknown[] = []
const saves: SkillRepositorySaveRequestDTO[] = []

function problem(status: number, body: Record<string, unknown>) {
  return Response.json(body, { status, headers: { 'Content-Type': 'application/problem+json' } })
}

function removalConflict(removals: SkillRemovalDTO[]) {
  return problem(409, { code: 'conflict', reason: 'SKILL_REMOVAL_NOT_CONFIRMED', errors: { removals } })
}

function updatePreview(overrides: Partial<SkillRepositoryPreviewDTO> = {}): SkillRepositoryPreviewDTO {
  const repository = testSkillRepository()
  return {
    repositoryId: repository.id, repository: repository.repository, branch: 'main', commitId: COMMIT, version: '3',
    skills: [
      { skillId: SKILL_IDS.review, path: 'skills/review', name: 'review', description: 'Review code changes', change: 'CHANGED', agents: [coder] },
      { skillId: SKILL_IDS.release, path: 'skills/release', name: 'release', description: 'Prepare a release', change: 'REMOVED', agents: [writer] },
      { skillId: null, path: 'skills/docs', name: 'docs', description: 'Write documents', change: 'AVAILABLE', agents: [] },
    ],
    ...overrides,
  }
}

beforeEach(() => {
  repositories = [testSkillRepository()]
  previews.length = 0
  saves.length = 0
  preview = () => Response.json(updatePreview())
  save = () => Response.json(testSkillRepository())
  vi.stubGlobal('fetch', async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input)
    if (path === ROUTE && init?.method === 'GET') return Response.json(repositories)
    const body = JSON.parse(String(init?.body))
    if (path === `${ROUTE}/preview`) {
      if (!init?.signal) throw new Error('Preview request must be abortable')
      previews.push(body)
      return preview(init.signal)
    }
    if (path === ROUTE) {
      saves.push(body)
      return save(body)
    }
    throw new Error(`Unexpected request: ${path}`)
  })
})
afterEach(() => vi.unstubAllGlobals())

function renderPage() {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  client.setQueryData(queryKeys.agents.list, [])
  render(<QueryClientProvider client={client}><SkillsPage /></QueryClientProvider>)
  return client
}

it('adds selected skills from a private repository without keeping the token', async () => {
  const user = userEvent.setup()
  repositories = []
  preview = () => Response.json(updatePreview({
    repositoryId: null, version: null,
    skills: updatePreview().skills.map(skill => ({ ...skill, skillId: null, change: 'AVAILABLE', agents: [] })),
  }))
  const client = renderPage()
  await user.click(await screen.findByRole('button', { name: '添加仓库' }))
  const dialog = within(screen.getByRole('dialog', { name: '添加仓库' }))
  await user.click(dialog.getByRole('button', { name: '预览' }))
  expect(dialog.getByRole('alert')).toHaveTextContent('请输入仓库地址')
  expect(previews).toEqual([])

  await user.type(dialog.getByLabelText(/仓库地址/), 'https://github.com/acme/skills')
  const token = dialog.getByLabelText('访问令牌')
  expect(token).toHaveAttribute('type', 'password')
  await user.type(token, 'fixture-token')
  await user.click(dialog.getByRole('button', { name: '预览' }))
  await user.click(await dialog.findByRole('checkbox', { name: 'review' }))
  repositories = [testSkillRepository()]
  await user.click(dialog.getByRole('button', { name: '添加仓库' }))

  await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  const accessToken = { operation: 'SET', value: 'fixture-token' }
  expect(previews).toEqual([{ repository: 'https://github.com/acme/skills', branch: null, accessToken }])
  expect(saves).toEqual([{
    repository: 'https://github.com/acme/skills', branch: 'main', accessToken, commitId: COMMIT,
    expectedVersion: null, selectedPaths: ['skills/review'], confirmedRemovals: [],
  }])
  expect(await screen.findByText('acme/skills')).toBeInTheDocument()
  expect(document.body.innerHTML).not.toContain('fixture-token')
  const cached = [...client.getQueryCache().getAll(), ...client.getMutationCache().getAll()].map(entry => entry.state)
  expect(JSON.stringify(cached)).not.toContain('fixture-token')
  expect(JSON.stringify([{ ...localStorage }, { ...sessionStorage }])).not.toContain('fixture-token')
})

it('keeps the draft and preview until the user confirms discard, then aborts the preview', async () => {
  const user = userEvent.setup()
  let previewSignal: AbortSignal | undefined
  preview = signal => new Promise((_, reject) => {
    previewSignal = signal
    signal.addEventListener('abort', () => reject(signal.reason), { once: true })
  })
  renderPage()
  await user.click(await screen.findByRole('button', { name: '添加仓库' }))
  const editor = screen.getByRole('dialog', { name: '添加仓库' })
  const address = within(editor).getByLabelText(/仓库地址/)
  await user.type(address, 'https://example.test/acme/skills')
  await user.click(within(editor).getByRole('button', { name: '预览' }))
  expect(previewSignal?.aborted).toBe(false)

  const cancel = within(editor).getByRole('button', { name: '取消' })
  await user.click(cancel)
  const confirmation = () => within(screen.getByRole('alertdialog', { name: '放弃未保存的修改？' }))
  await user.click(confirmation().getByRole('button', { name: '继续编辑' }))
  expect(address).toHaveValue('https://example.test/acme/skills')
  expect(previewSignal?.aborted).toBe(false)

  await user.click(cancel)
  await user.click(confirmation().getByRole('button', { name: '放弃修改' }))
  expect(editor).not.toBeInTheDocument()
  expect(previewSignal?.aborted).toBe(true)
  expect(saves).toEqual([])
})

it('checks a saved repository and updates it only after the removed skills are confirmed', async () => {
  const user = userEvent.setup()
  const client = renderPage()
  await user.click(await screen.findByRole('button', { name: '检查更新：acme/skills' }))
  const dialog = within(screen.getByRole('dialog', { name: '检查更新：acme/skills' }))
  expect(await dialog.findByText('有更新')).toBeInTheDocument()
  expect(dialog.getByText('上游已移除')).toBeInTheDocument()
  expect(previews).toEqual([{ repositoryId: repositories[0]!.id, branch: 'main', accessToken: { operation: 'KEEP' } }])
  expect(dialog.getByRole('checkbox', { name: 'review' })).toBeChecked()
  expect(dialog.getByRole('checkbox', { name: 'release' })).toBeDisabled()
  expect(dialog.getByRole('checkbox', { name: 'docs' })).not.toBeChecked()

  await user.click(dialog.getByRole('button', { name: '更新仓库' }))
  expect(saves).toEqual([])
  const confirm = within(screen.getByRole('alertdialog', { name: '删除技能' }))
  expect(confirm.getByText('Writer')).toBeInTheDocument()
  expect(confirm.queryByText('Coder')).not.toBeInTheDocument()

  // 确认期间又有 Agent 选用了该技能：展示最新清单，再次确认才写入。
  save = () => removalConflict([{ skillId: SKILL_IDS.release, name: 'release', agents: [writer, coder] }])
  await user.click(confirm.getByRole('button', { name: '确认删除' }))
  const again = within(screen.getByRole('alertdialog', { name: '删除技能' }))
  expect(await again.findByRole('alert')).toHaveTextContent('受影响的 Agent 已变化')
  expect(again.getByText('Coder')).toBeInTheDocument()
  save = () => Response.json(testSkillRepository({ version: '4' }))
  await user.click(again.getByRole('button', { name: '确认删除' }))

  await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  expect(saves.map(body => body.confirmedRemovals)).toEqual([
    [{ skillId: SKILL_IDS.release, agentIds: [writer.id] }],
    [{ skillId: SKILL_IDS.release, agentIds: [writer.id, coder.id] }],
  ])
  expect(saves[1]).toMatchObject({ expectedVersion: '3', commitId: COMMIT, selectedPaths: ['skills/review'] })
  expect(client.getQueryState(queryKeys.agents.list)?.isInvalidated).toBe(true)
})

it('reports an unchanged repository and blocks an empty selection', async () => {
  const user = userEvent.setup()
  const saved = testSkillRepository()
  preview = () => Response.json(updatePreview({
    commitId: saved.commitId,
    skills: saved.skills.map(({ id, ...skill }) => ({ ...skill, skillId: id, change: 'UNCHANGED', agents: [] })),
  }))
  renderPage()
  await user.click(await screen.findByRole('button', { name: '检查更新：acme/skills' }))
  const dialog = within(screen.getByRole('dialog'))
  expect(await dialog.findByText('已是最新')).toBeInTheDocument()
  expect(dialog.getByRole('button', { name: '更新仓库' })).toBeDisabled()
  await user.click(dialog.getByRole('checkbox', { name: '全选' }))
  expect(dialog.getByText('至少保留一个技能')).toBeInTheDocument()
  expect(dialog.getByRole('button', { name: '更新仓库' })).toBeDisabled()
})

it.each([
  ['SKILL_REPOSITORY_CHANGED', { code: 'conflict', reason: 'SKILL_REPOSITORY_CHANGED' }, '仓库内容已变化'],
  ['a version conflict', { code: 'version_conflict' }, '此仓库已在别处修改'],
])('requires a new preview after %s', async (_name, body, message) => {
  const user = userEvent.setup()
  preview = () => Response.json(updatePreview({ skills: updatePreview().skills.filter(skill => skill.change !== 'REMOVED') }))
  save = () => problem(409, body)
  renderPage()
  await user.click(await screen.findByRole('button', { name: '检查更新：acme/skills' }))
  const dialog = within(screen.getByRole('dialog'))
  await dialog.findByText('有更新')
  await user.click(dialog.getByRole('button', { name: '更新仓库' }))
  expect(await dialog.findByRole('alert')).toHaveTextContent(message)
  expect(dialog.queryByRole('checkbox', { name: 'review' })).not.toBeInTheDocument()
  expect(dialog.getByRole('button', { name: '更新仓库' })).toBeDisabled()
})

it('replaces or clears a saved token explicitly and never shows the saved one', async () => {
  const user = userEvent.setup()
  renderPage()
  await user.click(await screen.findByRole('button', { name: '编辑仓库：acme/skills' }))
  const dialog = within(screen.getByRole('dialog', { name: '编辑仓库：acme/skills' }))
  expect(previews).toEqual([])
  expect(dialog.getByLabelText(/仓库地址/)).toHaveAttribute('readonly')
  expect(dialog.getByLabelText('访问令牌')).toHaveValue('')
  await user.click(dialog.getByRole('checkbox', { name: '清除访问令牌' }))
  expect(dialog.getByLabelText('访问令牌')).toBeDisabled()
  await user.click(dialog.getByRole('button', { name: '预览' }))
  await dialog.findByText('有更新')
  expect(previews).toEqual([expect.objectContaining({ accessToken: { operation: 'CLEAR' } })])
})

it('deletes a repository only after the server lists every affected Agent', async () => {
  const user = userEvent.setup()
  const removals = [
    { skillId: SKILL_IDS.review, name: 'review', agents: [coder] },
    { skillId: SKILL_IDS.release, name: 'release', agents: [] },
  ]
  save = body => body.confirmedRemovals ? new Response(null, { status: 204 }) : removalConflict(removals)
  renderPage()
  await user.click(await screen.findByRole('button', { name: '删除仓库：acme/skills' }))
  const confirm = within(await screen.findByRole('alertdialog', { name: '删除仓库：acme/skills' }))
  expect(confirm.getByText('Coder')).toBeInTheDocument()
  expect(confirm.getByText('没有 Agent 使用')).toBeInTheDocument()
  repositories = []
  await user.click(confirm.getByRole('button', { name: '确认删除' }))
  expect(await screen.findByText('还没有技能仓库')).toBeInTheDocument()
  expect(saves[1]).toEqual({
    repositoryId: testSkillRepository().id, expectedVersion: '3', selectedPaths: [],
    confirmedRemovals: [
      { skillId: SKILL_IDS.review, agentIds: [coder.id] },
      { skillId: SKILL_IDS.release, agentIds: [] },
    ],
  })
})
