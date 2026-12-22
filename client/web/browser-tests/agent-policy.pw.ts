import { expect, test } from '@playwright/test'

for (const width of [1440, 390]) for (const locale of ['zh-CN', 'en-US']) {
  test(`Agent policies ${width} ${locale}`, async ({ page }) => {
    await page.setViewportSize({ width, height: 1000 })
    await page.route('**/api/**', route => route.fulfill({ json: route.request().url().includes('/local-runtimes') ? [
      { runtime: 'claude', installed: true, supported: true, version: '1', permissionMode: 'bypass' },
      { runtime: 'pi', installed: true, supported: true, version: '1', permissionMode: 'prompts_denied' },
      { runtime: 'codex', installed: true, supported: true, version: '1', permissionMode: 'native' },
    ] : [] }))
    await page.goto(`/browser-tests/agent-policy-harness.html?locale=${locale}`)
    await expect(page.getByRole('checkbox', { name: /gone/ })).toBeChecked()
    const duplicate = page.getByRole('checkbox', { name: 'ＰＩ', exact: true })
    await expect(duplicate).toBeDisabled()
    await expect(duplicate).toHaveAccessibleDescription(locale === 'zh-CN' ? '已选择同名 Agent' : 'An Agent with this name is already selected')
    await expect(page.getByRole('checkbox', { name: 'Parent', exact: true })).toBeDisabled()
    await expect(page.getByRole('checkbox', { name: 'worker', exact: true })).toBeEnabled()
    const search = page.getByRole('searchbox', { name: locale === 'zh-CN' ? '搜索子 Agent' : 'Search subagents' })
    await search.fill('debian')
    await expect(page.getByText('worker', { exact: true })).toBeVisible()
    await expect(duplicate).toHaveCount(0)
    await search.fill('')
    const selected = page.getByRole('checkbox', { name: 'pi', exact: true })
    await selected.focus()
    await page.keyboard.press('Space')
    await expect(duplicate).toBeEnabled()
    await selected.locator('..').click()
    await page.getByRole('group', { name: locale === 'zh-CN' ? '子 Agent' : 'Subagents', exact: true }).screenshot({ path: `/home/fengwk/proj/kk-studio/.workspace/rt110-agents/screens/subagents-${width}-${locale}.png` })
    await page.getByRole('button', { name: locale === 'zh-CN' ? '驱动' : 'Driver', exact: true }).click()
    await page.getByRole('option', { name: locale === 'zh-CN' ? '本地运行时' : 'Local runtime', exact: true }).click()
    await expect(search).toHaveCount(0)
    for (const text of locale === 'zh-CN' ? ['直接执行，不询问', '需要确认的操作会被拒绝', '沿用本机设置'] : ['Runs directly, without asking', 'Operations requiring confirmation are denied', 'Uses local settings']) await expect(page.getByText(text, { exact: true })).toBeVisible()
    await page.getByRole('button', { name: locale === 'zh-CN' ? '环境' : 'Environment', exact: true }).click()
    await page.getByRole('option', { name: 'archlinux', exact: true }).click()
    await page.getByRole('button', { name: locale === 'zh-CN' ? '运行时' : 'Runtime', exact: true }).click()
    await page.getByRole('option', { name: /pi/ }).click()
    await expect(page.locator('.agent-permission-note').filter({ hasText: locale === 'zh-CN' ? '需要确认的操作会被拒绝' : 'Operations requiring confirmation are denied' })).toHaveCount(2)
    await page.setViewportSize({ width, height: 1900 })
    await page.locator('main').screenshot({ path: `/home/fengwk/proj/kk-studio/.workspace/rt110-agents/screens/permissions-${width}-${locale}.png` })
  })
}
