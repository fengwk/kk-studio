import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, it, vi } from 'vitest'
import type { SkillPackageDTO } from '@/shared/api/generated/contracts'
import { SkillsPage } from './SkillsPage'

const route = '/api/platform/skill-packages'
const item: SkillPackageDTO = {
  createdAt: 0, updatedAt: 0,
  id: '12', name: 'tools', description: 'Utilities', repository: 'https://github.com/acme/tools', branch: 'main',
  commitId: 'a'.repeat(40), version: '3', includePatterns: ['*'], accessToken: { configured: true }, envKeys: ['ONE', 'TWO'],
}
const conflict = (reason: string) => Response.json({ code: 'conflict', reason }, {
  status: 409, headers: { 'Content-Type': 'application/problem+json' },
})
function setup(failure?: string, version = item.version) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const previews: unknown[] = []
  const saves: unknown[] = []
  const deletes: string[] = []
  vi.stubGlobal('fetch', async (path: string, init: RequestInit) => {
    if (init.method === 'GET' && path === route) return Response.json([item])
    if (init.method === 'DELETE') {
      deletes.push(path)
      return conflict('SKILL_PACKAGE_IN_USE')
    }
    const body = JSON.parse(String(init.body))
    if (path === `${route}/preview`) {
      previews.push(body)
      return Response.json({ repository: body.repository ?? item.repository, branch: 'main', version: body.packageId ? version : null,
        includePatterns: body.includePatterns,
        commitId: 'b'.repeat(40), skills: [
          { path: 'a', name: 'review', selected: body.includePatterns[0] !== 'none', description: 'Review code' },
          { path: 'b', name: 'docs', selected: body.includePatterns[0] === '*', description: 'Write docs' },
        ] })
    }
    if (path !== route) throw new Error(path)
    saves.push(body)
    return failure ? conflict(failure) : Response.json(item)
  })
  render(<QueryClientProvider client={client}><SkillsPage /></QueryClientProvider>)
  const user = userEvent.setup()
  const click = async (name: string) => user.click(await screen.findByRole('button', { name }))
  return { client, previews, saves, deletes, user, click }
}
afterEach(() => vi.unstubAllGlobals())

it('pins the previewed commit and keeps package variables out of preview and cache', async () => {
  const { user, click, saves, previews, client } = setup()
  await screen.findByText('tools')
  await click('添加技能包')
  await user.type(screen.getByLabelText(/包名/), 'extra')
  await user.type(screen.getByLabelText(/仓库地址/), 'acme/extra')
  await user.type(screen.getByLabelText('访问令牌'), 'fixture-token')
  await click('添加变量')
  await user.type(screen.getByLabelText('变量名'), 'KEY')
  await user.type(screen.getByLabelText('变量值'), 'fixture-value')
  await click('预览')
  await screen.findByText('review')
  expect(previews).toEqual([{ repository: 'acme/extra', branch: null, includePatterns: ['*'], accessToken: { operation: 'SET', value: 'fixture-token' } }])
  const patterns = screen.getByLabelText('匹配规则')
  await user.clear(patterns)
  await user.type(patterns, 'review{Enter}build-?*')
  expect(screen.queryByText('review')).toBeNull()
  await click('预览')
  await screen.findByText('未匹配')
  await click('保存技能包')
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
  expect(saves).toEqual([{ ...previews[1] as object, name: 'extra', description: '', branch: 'main', commitId: 'b'.repeat(40),
    includePatterns: ['review', 'build-?*'], env: { KEY: { operation: 'SET', value: 'fixture-value' } } }])
  expect(JSON.stringify(client.getQueryCache().getAll().map(q => q.state))).not.toContain('fixture-')
  expect(client.getMutationCache().getAll()).toHaveLength(0)
})

it('checks manually, patches secrets and invalidates a drifted commit', async () => {
  const { user, click, saves, previews } = setup('SKILL_REPOSITORY_CHANGED')
  await click('检查更新：tools')
  await screen.findByText('review')
  expect(saves).toEqual([])
  expect(previews[0]).toMatchObject({ packageId: '12', accessToken: { operation: 'KEEP' } })
  await user.click(screen.getByLabelText('清除访问令牌'))
  await user.click(screen.getByLabelText('清除 ONE'))
  await user.type(screen.getByLabelText('TWO'), 'replacement')
  await click('预览')
  await screen.findByText('review')
  await click('保存技能包')
  await screen.findByText(/仓库内容已变化/)
  expect(saves[0]).toMatchObject({ packageId: '12', expectedVersion: '3', commitId: 'b'.repeat(40), accessToken: { operation: 'CLEAR' },
    env: { ONE: { operation: 'CLEAR' }, TWO: { operation: 'SET', value: 'replacement' } } })
  expect(screen.getByRole('button', { name: '保存技能包' })).toBeDisabled()
})

it('rejects a mask instead of overwriting a stored variable and keeps it when emptied', async () => {
  const { user, click, saves } = setup()
  await click('检查更新：tools')
  await screen.findByText('review')
  const field = screen.getByLabelText('ONE')
  await user.type(field, '••••')
  await click('保存技能包')
  expect(saves).toEqual([])
  expect(screen.getByRole('alert')).toBeInTheDocument()
  await user.clear(field)
  await click('保存技能包')
  expect(saves[0]).toMatchObject({ env: { ONE: { operation: 'KEEP' } } })
})

it('does not overwrite newer settings with a stale editor', async () => {
  const { click, saves } = setup(undefined, '4')
  await click('检查更新：tools')
  await screen.findByText(/请重新打开编辑器/)
  expect(screen.getByRole('button', { name: '保存技能包' })).toBeDisabled()
  expect(saves).toEqual([])
})

it('rejects an empty match and duplicate variable keys before saving', async () => {
  const { user, click, saves } = setup()
  await click('编辑技能包：tools')
  const patterns = screen.getByLabelText('匹配规则')
  await user.clear(patterns)
  await user.type(patterns, 'none')
  await click('预览')
  await screen.findByText('至少保留一个技能')
  expect(screen.getByRole('button', { name: '保存技能包' })).toBeDisabled()
  await user.clear(patterns)
  await click('预览')
  await screen.findByText('review')
  await click('添加变量')
  await user.type(screen.getByLabelText('变量名'), 'ONE')
  await user.type(screen.getByLabelText('变量值'), 'duplicate')
  await click('保存技能包')
  await screen.findByText(/合法且不重复/)
  expect(saves).toEqual([])
})

it('confirms versioned deletion and reports active bindings', async () => {
  const { click, deletes } = setup()
  await click('删除技能包：tools')
  expect(deletes).toEqual([])
  await click('确认删除')
  await screen.findByText(/请先在环境配置中解除关联/)
  expect(deletes).toEqual([`${route}/12?expectedVersion=3`])
})
