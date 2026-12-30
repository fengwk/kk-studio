import { mkdirSync } from 'node:fs'
import { join } from 'node:path'
import type { Page, Route } from '@playwright/test'
import { testEnvironment, testRuntimeStatus } from '@/test-support/environment-test-fixtures'
import { SKILL_IDS, testSkillRepository } from '@/test-support/skill-fixtures'
import type { AgentDTO, SkillPackageSaveRequestDTO } from '@/shared/api/generated/contracts'
import { expect, test } from './fixture'

const shotsDir = process.env.KK_SKILLS_SHOTS_DIR
const MODEL_UUID = '769'
const COMMIT = 'bbbbbbb2222222222222222222222222222222bb'

const copy = {
  'zh-CN': {
    add: '添加技能包', address: /仓库地址/, token: '访问令牌', preview: '预览', update: '保存技能包',
    check: '检查更新：tools', remove: '删除技能包：tools', name: /包名/, confirm: '确认删除',
    installed: '已安装技能', sync: '同步', manage: '管理 build-host',
    sharing: '管理共享：Coder', sharingHint: '它及其子 Agent 选用的技能，会按需安装到空间成员运行它时使用的环境中，包括未共享到此空间的环境。',
    invalidRepository: '请输入 GitHub 的 owner/repo、不含凭据的 HTTPS 地址、git@host:owner/repo.git 或 ssh://git@host/owner/repo.git。', turn: '回合',
    skills: '技能', project: '使用项目技能', turnSkills: '本轮技能', forbidden: '无权查看',
  },
  'en-US': {
    add: 'Add skill package', address: /Repository/, token: 'Access token', preview: 'Preview', update: 'Save package',
    check: 'Check for updates: tools', remove: 'Delete skill package: tools', name: /Package name/, confirm: 'Confirm deletion',
    installed: 'Installed skills', sync: 'Sync', manage: 'Manage build-host',
    sharing: 'Sharing: Coder', sharingHint: 'Skills selected by it or its sub-Agents will be installed as needed on the environments space members use to run it, including environments not shared in this space.',
    invalidRepository: 'Enter GitHub owner/repo, an HTTPS Git URL without credentials, git@host:owner/repo.git or ssh://git@host/owner/repo.git.', turn: 'Turn',
    skills: 'Skills', project: 'Use project skills', turnSkills: 'Skills in this turn', forbidden: 'Not authorized',
  },
} as const

const tools = {
  id: '12', name: 'tools', repository: 'https://github.com/acme/tools', description: '', branch: 'main',
  commitId: 'a'.repeat(40), version: '3', accessToken: { configured: true }, includePatterns: ['*'], envKeys: ['KEY'],
}

const agent = {
  id: 'coder', name: 'Coder', driver: 'builtin', description: 'Writes code', tools: [], subagentIds: [], launchArgs: [],
  skillIds: [SKILL_IDS.review, SKILL_IDS.release], useProjectSkills: false, allowDelegation: false, sharedSpaceCount: 0, version: '1', createdAt: 0, updatedAt: 0,
} satisfies AgentDTO

async function expectContained(page: Page, width: number) {
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width)
  expect(await page.locator('.modal-body').evaluateAll(bodies => bodies.every(body => body.scrollWidth <= body.clientWidth))).toBe(true)
}

test('closes an existing repository dialog while its preview is still pending', async ({ page }) => {
  await page.route('**/api/platform/skill-packages', route => route.fulfill({ json: [tools] }))
  let finishPreview!: () => void
  const preview = new Promise<void>(resolve => { finishPreview = resolve })
  await page.route('**/api/platform/skill-packages/preview', async route => {
    await preview
    await route.abort()
  })
  try {
    await page.goto('/browser-tests/skills-harness.html?locale=en-US')
    await page.getByRole('button', { name: 'Check for updates: tools' }).click()
    const dialog = page.getByRole('dialog', { name: 'Check for updates: tools' })
    await expect(dialog.getByText('Reading repository')).toBeVisible()
    await dialog.getByRole('button', { name: 'Cancel', exact: true }).click()
    await expect(dialog).toHaveCount(0)
  } finally {
    finishPreview()
  }
})

for (const locale of ['zh-CN', 'en-US'] as const) for (const width of [1440, 390]) {
  const text = copy[locale]
  const shot = async (page: Page, name: string) => {
    if (!shotsDir) return
    mkdirSync(shotsDir, { recursive: true })
    await page.screenshot({ path: join(shotsDir, `${name}-${locale}-${width}.png`), animations: 'disabled' })
  }

  test.describe(`skills ${locale} ${width}`, () => {
    test.beforeEach(({ page }) => page.setViewportSize({ width, height: 900 }))

    test('creates, updates and deletes a pinned skill package', async ({ page }) => {
      let packages = [tools]
      const saves: SkillPackageSaveRequestDTO[] = []
      await page.route('**/api/platform/skill-packages**', (route: Route) => {
        const request = route.request()
        if (request.method() === 'GET') return route.fulfill({ json: packages })
        if (request.method() === 'DELETE') {
          expect(request.url()).toContain('/12?expectedVersion=4')
          packages = packages.filter(item => item.id !== '12')
          return route.fulfill({ status: 204 })
        }
        const body = request.postDataJSON() as SkillPackageSaveRequestDTO
        if (request.url().endsWith('/preview')) {
          return route.fulfill({ json: {
            repository: body.repository ?? tools.repository, branch: 'main', commitId: COMMIT, version: body.packageId ? '3' : null,
            includePatterns: body.includePatterns, skills: [{ path: 'skills/docs', name: 'docs', description: 'Write docs', selected: true }],
          } })
        }
        saves.push(body)
        const saved = body.packageId ? { ...tools, version: '4', commitId: COMMIT }
          : { ...tools, id: '13', version: '0', name: body.name, repository: body.repository!, commitId: COMMIT, envKeys: [] }
        packages = [...packages.filter(item => item.id !== saved.id), saved]
        return route.fulfill({ json: saved })
      })
      await page.goto(`/browser-tests/skills-harness.html?locale=${locale}`)
      await expect(page.getByRole('heading', { name: 'tools' })).toBeVisible()
      await expectContained(page, width)
      await shot(page, 'library')

      await page.getByRole('button', { name: text.add, exact: true }).click()
      const add = page.getByRole('dialog', { name: text.add })
      await add.getByLabel(text.name).fill('extra')
      await add.getByLabel(text.address).fill('https://github.com/acme/extra')
      await add.getByLabel(text.token, { exact: true }).fill('fixture-token')
      await add.getByRole('button', { name: text.preview, exact: true }).click()
      await expect(add.getByText('docs', { exact: true })).toBeVisible()
      await expectContained(page, width)
      await shot(page, 'add')
      await add.getByRole('button', { name: text.update, exact: true }).click()
      await expect(add).toHaveCount(0)
      expect(saves[0]).toMatchObject({ commitId: COMMIT, includePatterns: ['*'], accessToken: { operation: 'SET', value: 'fixture-token' } })
      expect(await page.content()).not.toContain('fixture-token')

      await page.getByRole('button', { name: text.check, exact: true }).click()
      const update = page.getByRole('dialog', { name: text.check })
      await expect(update.getByText('docs', { exact: true })).toBeVisible()
      expect(saves).toHaveLength(1)
      await expectContained(page, width)
      await shot(page, 'update')
      await update.getByRole('button', { name: text.update, exact: true }).click()
      await expect(update).toHaveCount(0)

      await page.getByRole('button', { name: text.remove, exact: true }).click()
      const deletion = page.getByRole('alertdialog', { name: text.remove })
      expect(saves[1]).toMatchObject({ expectedVersion: '3', packageId: '12', commitId: COMMIT, env: { KEY: { operation: 'KEEP' } } })
      await expectContained(page, width)
      await shot(page, 'delete')
      await deletion.getByRole('button', { name: text.confirm }).click()
      await expect(page.getByRole('heading', { name: 'tools' })).toHaveCount(0)
      await shot(page, 'deleted')
    })

    test('warns about installed skills when sharing an Agent', async ({ page }) => {
      await page.route('**/api/**', route => {
        const path = new URL(route.request().url()).pathname
        if (path === '/api/platform/agents') return route.fulfill({ json: [agent] })
        if (path === '/api/platform/skill-repositories') return route.fulfill({ json: [testSkillRepository()] })
        if (path === '/api/chat-spaces') return route.fulfill({ json: [{ id: 'space', title: 'Research' }] })
        return route.fulfill({ json: [] })
      })
      await page.goto(`/browser-tests/skills-harness.html?locale=${locale}&section=agents`)
      await expect(page.getByText('review', { exact: true })).toBeVisible()
      await page.getByRole('button', { name: text.sharing }).click()
      await expect(page.getByRole('alertdialog', { name: text.sharing }).getByText(text.sharingHint)).toBeVisible()
      await expectContained(page, width)
      await shot(page, 'sharing')
    })

    test('states the accepted repository forms when the address is rejected', async ({ page }) => {
      await page.route('**/api/**', route => route.request().method() === 'GET'
        ? route.fulfill({ json: [] })
        : route.fulfill({ status: 400, contentType: 'application/problem+json', body: JSON.stringify({ code: 'validation_error', reason: 'SKILL_REPOSITORY_INVALID' }) }))
      await page.goto(`/browser-tests/skills-harness.html?locale=${locale}`)
      await page.getByRole('button', { name: text.add, exact: true }).first().click()
      const add = page.getByRole('dialog', { name: text.add })
      await add.getByLabel(text.address).fill('not a repository')
      await add.getByRole('button', { name: text.preview, exact: true }).click()
      await expect(add.getByText(text.invalidRepository)).toBeVisible()
      await expectContained(page, width)
      await shot(page, 'repository-invalid')
    })

    test('keeps internal ids off Agent cards while catalogs load', async ({ page }) => {
      await page.route('**/api/**', route => {
        const path = new URL(route.request().url()).pathname
        // Model and skill catalogs stay pending for the whole test.
        if (path === '/api/platform/models' || path === '/api/platform/skill-repositories') return
        return route.fulfill({ json: path === '/api/platform/agents' ? [{ ...agent, defaultModelId: MODEL_UUID }] : [] })
      })
      await page.goto(`/browser-tests/skills-harness.html?locale=${locale}&section=agents`)
      await expect(page.getByText('…', { exact: true })).toHaveCount(2)
      await expect(page.getByText(SKILL_IDS.review)).toHaveCount(0)
      await expect(page.getByText(MODEL_UUID)).toHaveCount(0)
      await expectContained(page, width)
      await shot(page, 'catalog-loading')
    })

    test('lists and syncs installed Environment skills', async ({ page }) => {
      const environment = testEnvironment({ id: 'env', name: 'build-host', status: 'READY' })
      const installed = [{ id: SKILL_IDS.review, name: 'review', sha256: 'a'.repeat(64) }, { id: SKILL_IDS.release, name: 'release', sha256: 'c'.repeat(64) }]
      await page.route('**/api/platform/environments**', route => {
        const path = new URL(route.request().url()).pathname
        if (path.endsWith('/installed-skills')) return route.fulfill({ json: installed })
        if (path.endsWith('/sync-skills')) return route.fulfill({ json: [{ ...installed[0], sha256: 'b'.repeat(64) }] })
        if (path.endsWith('/runtime')) return route.fulfill({ json: testRuntimeStatus() })
        if (path.endsWith('/events') || path.endsWith('/local-runtimes')) return route.fulfill({ json: [] })
        return route.fulfill({ json: path.endsWith('/env') ? environment : [environment] })
      })
      await page.goto(`/browser-tests/skills-harness.html?locale=${locale}&section=environments`)
      await page.getByRole('button', { name: text.manage, exact: true }).click()
      const section = page.getByRole('region', { name: text.installed })
      await expect(section.getByText('release', { exact: true })).toBeVisible()
      await section.scrollIntoViewIfNeeded()
      await expectContained(page, width)
      await shot(page, 'environment')
      await section.getByRole('button', { name: text.sync, exact: true }).click()
      await expect(section.getByText('b'.repeat(12))).toBeVisible()
      await expect(section.getByText('release', { exact: true })).toHaveCount(0)
    })

    test('selects ordered library skills for an Agent', async ({ page }) => {
      await page.goto(`/browser-tests/catalog-editor-harness.html?scenario=agent&locale=${locale}`)
      const input = page.getByRole('combobox', { name: text.skills, exact: true })
      await input.click()
      await page.getByRole('option', { name: /^release/ }).click()
      await page.getByRole('option', { name: /^review/ }).click()
      const names = page.locator('.ui-tag-item > span')
      await expect(names).toHaveText(['release', 'review'])
      await expect(input).toHaveAttribute('aria-expanded', 'false')
      await expect(page.locator('.ui-tag-candidate-status')).toHaveCount(0)
      const project = page.getByRole('checkbox', { name: text.project })
      await expect(project).not.toBeChecked()
      await project.locator('..').scrollIntoViewIfNeeded()
      await expectContained(page, width)
      await shot(page, 'agent')
    })

    test('shows the next turn and its skills for a SYSTEM entry written between turns', async ({ page }) => {
      await page.goto(`/browser-tests/debug-harness.html?locale=${locale}&betweenTurns=1`)
      if (width === 390) await page.getByRole('tab').nth(1).click()
      await page.locator('.thread-event').nth(5).click()
      await expect(page.getByRole('region', { name: text.turnSkills })).toBeVisible()
      await expect(page.locator('.thread-event-detail')).toContainText(new RegExp(`${text.turn}\\s*2`))
      expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width)
      await shot(page, 'debug-between-turns')
    })

    test('shows the skills section of the selected turn and hides private text', async ({ page }) => {
      let forbidden = false
      await page.route('**/api/harness/sessions/*/entries/*/system/4-skills', route => forbidden
        ? route.fulfill({ status: 403, contentType: 'application/problem+json', body: JSON.stringify({ code: 'forbidden', reason: 'SYSTEM_SECTION_PRIVATE' }) })
        : route.fulfill({ json: { text: '[4-skills]\n<available_skills>\n  <skill>\n    <name>review</name>\n    <description>Review code changes</description>\n    <location>/home/dev/.kk/environment/skills/513/SKILL.md</location>\n  </skill>\n</available_skills>' } }))
      const open = async () => {
        await page.goto(`/browser-tests/debug-harness.html?locale=${locale}`)
        if (width === 390) await page.getByRole('tab').nth(1).click()
        await page.locator('.thread-event').nth(4).click()
        const section = page.getByRole('region', { name: text.turnSkills })
        await section.locator('summary').click()
        return section
      }
      const allowed = await open()
      await expect(allowed.getByText(/<name>review<\/name>/)).toBeVisible()
      expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width)
      await shot(page, 'debug')
      forbidden = true
      const denied = await open()
      await expect(denied.getByText(text.forbidden)).toBeVisible()
      await expect(denied.locator('pre')).toHaveCount(0)
      await shot(page, 'debug-private')
    })
  })
}
