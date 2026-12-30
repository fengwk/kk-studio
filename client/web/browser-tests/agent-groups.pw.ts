import { expect, test } from '@playwright/test'

test('limits automatic directory requests and confirms a later match on the host', async ({ page }) => {
  const spaceId = '101'
  const userId = '102'
  const environmentId = '103'
  const agentId = '104'
  const folders = Array.from({ length: 640 }, (_, i) => `job-${String(i).padStart(3, '0')}`).concat('project')
  const cursors: (string | undefined)[] = []
  await page.route('**/api/**', route => {
    const path = new URL(route.request().url()).pathname
    if (path.endsWith('/environments')) return route.fulfill({ json: [{ id: environmentId, name: 'Build', ownerId: userId, status: 'READY', capabilities: [] }] })
    if (path.endsWith('/agents')) return route.fulfill({ json: [{ id: agentId, name: 'Builtin', ownerId: userId, driver: 'builtin' }] })
    if (path.endsWith('/workspace-capability')) return route.fulfill({ json: { available: true } })
    if (!path.endsWith('/directories')) return route.abort()
    const query = route.request().postDataJSON() as { path?: string; after?: string }
    const paged = query.path === '/srv'
    if (paged) cursors.push(query.after)
    const start = query.after == null ? 0 : folders.indexOf(query.after) + 1
    return route.fulfill({ json: {
      path: query.path ?? '/srv/fixture', parent: '/', roots: ['/'],
      directories: paged ? folders.slice(start, start + 64) : [],
      hasMore: paged && start + 64 < folders.length,
    } })
  })

  await page.goto(`/browser-tests/agent-groups-harness.html?flow=session&locale=en-US&spaceId=${spaceId}&userId=${userId}`)
  await page.getByRole('textbox', { name: 'Title' }).fill('Design')
  await page.getByRole('button', { name: 'Directory type' }).click()
  await page.getByRole('option', { name: 'Use existing directory' }).click()
  const field = page.getByRole('combobox', { name: 'Working directory' })
  const submit = page.getByRole('button', { name: 'Create session' })
  const more = page.getByRole('button', { name: 'More folders' })
  const match = page.getByRole('option', { name: 'project', exact: true })
  await field.fill('/srv/pro')
  await expect(more.or(match)).toBeVisible()
  expect(cursors).toHaveLength(10)
  await expect(field).toHaveValue('/srv/pro')
  await expect(submit).toBeDisabled()

  await more.click()
  await match.click()
  expect(cursors.at(-1)).toBe('job-639')
  await expect(field).toHaveValue('/srv/project/')
  await expect(submit).toBeEnabled()
})

for (const width of [1440, 390]) for (const scheme of ['light', 'dark'] as const) for (const locale of ['en-US', 'zh-CN']) {
  test(`Agent groups ${width} ${scheme} ${locale}`, async ({ browser }) => {
    const context = await browser.newContext({ viewport: { width, height: 1000 }, colorScheme: scheme, hasTouch: width === 390 })
    const page = await context.newPage()
    page.on('pageerror', error => { throw error })
    const environments = [{ id: 'arch', name: 'archlinux', status: 'READY' }, { id: 'debian', name: 'debian-offline', status: 'OFFLINE' }]
    const agents = [
      { id: 'builtin', name: 'Builtin', driver: 'builtin' },
      { id: 'arch-pi', name: 'pi', driver: 'local', environmentId: 'arch', environmentName: 'archlinux' },
      { id: 'debian-pi', name: 'pi', driver: 'local', environmentId: 'debian', environmentName: 'debian-offline' },
      { id: 'long', name: 'very-long-agent-name-'.repeat(8), driver: 'local', environmentId: 'arch', environmentName: 'archlinux' },
    ]
    await page.route('**/api/**', route => {
      const path = new URL(route.request().url()).pathname
      return route.fulfill({ json: path.endsWith('/environments') ? environments : path === '/api/platform/agents' ? agents : [] })
    })
    for (const flow of ['session', 'schedule', 'switch', 'branch']) {
      await page.goto(`/browser-tests/agent-groups-harness.html?flow=${flow}&locale=${locale}`)
      const trigger = flow === 'switch' ? page.locator('.thread-composer-agent-control') : page.getByRole('button', { name: flow === 'branch' ? (locale === 'en-US' ? 'Session Agent' : '会话 Agent') : 'Agent', exact: true })
      await expect(trigger).toBeEnabled()
      await trigger.click()
      await expect(page.getByRole('group', { name: /archlinux/ })).toBeVisible()
      await expect(page.getByRole('group', { name: /debian-offline/ })).toBeVisible()
      await expect(page.getByRole('option', { name: 'pi', exact: true })).toHaveCount(2)
      await page.screenshot({ path: `/tmp/rt110-${flow}-${width}-${scheme}-${locale}.png`, fullPage: true })
      if (flow === 'switch') {
        await page.getByRole('searchbox').fill('debian')
        await expect(page.getByRole('option', { name: 'pi', exact: true })).toHaveCount(1)
      }
      await page.keyboard.press('ArrowDown')
      await page.keyboard.press('ArrowUp')
      await page.keyboard.press('Enter')
      await expect(page.getByRole('listbox')).toHaveCount(0)
      await trigger.click()
      if (flow === 'switch') await page.getByRole('searchbox').fill('archlinux')
      await page.getByRole('option', { name: 'pi', exact: true }).first().click()
      await expect(trigger).toContainText('pi · archlinux')
    }
    await context.close()
  })
}
