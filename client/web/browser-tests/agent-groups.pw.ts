import { expect, test } from '@playwright/test'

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
